#!/usr/bin/env python3
"""Verification tests for Bob Android ELF binaries and signed APK packaging."""
from __future__ import annotations

import os
import struct
import subprocess
import unittest
import zipfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]
DIST = REPO_ROOT / "dist"


def parse_elf64_program_headers(data: bytes):
    """Minimal pure-Python ELF64 header & PT_LOAD/PT_INTERP inspector."""
    if data[:4] != b"\x7fELF":
        raise AssertionError("Not an ELF binary")
    ei_class, ei_data = data[4], data[5]
    if ei_class != 2 or ei_data != 1:
        raise AssertionError(f"Expected ELF64 little-endian, got class={ei_class} data={ei_data}")
    e_type, e_machine = struct.unpack_from("<HH", data, 16)
    e_phoff = struct.unpack_from("<Q", data, 32)[0]
    e_phentsize, e_phnum = struct.unpack_from("<HH", data, 54)
    loads = []
    interps = []
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, _p_flags, p_offset, _vaddr, _paddr, _filesz, _memsz, p_align = struct.unpack_from("<IIQQQQQQ", data, off)
        if p_type == 1:  # PT_LOAD
            loads.append(p_align)
        elif p_type == 3:  # PT_INTERP
            end = data.index(b"\x00", p_offset)
            interps.append(data[p_offset:end].decode("ascii", "replace"))
    return e_type, e_machine, loads, interps


class TestBobAndroidArtifacts(unittest.TestCase):
    def test_arm64_cli_elf(self):
        path = DIST / "bob-android-arm64"
        self.assertTrue(path.is_file(), f"Missing {path}")
        e_type, e_machine, loads, interps = parse_elf64_program_headers(path.read_bytes())
        self.assertEqual(e_type, 3, "Android executable must be PIE (ET_DYN)")
        self.assertEqual(e_machine, 183, "Expected AArch64 (EM_AARCH64=183)")
        self.assertTrue(loads, "Expected at least one PT_LOAD segment")
        for align in loads:
            self.assertGreaterEqual(align, 0x4000, f"Expected >=16KiB LOAD alignment, got {hex(align)}")
        self.assertIn("/system/bin/linker64", interps)

    def test_x86_64_cli_elf(self):
        path = DIST / "bob-android-x86_64"
        self.assertTrue(path.is_file(), f"Missing {path}")
        e_type, e_machine, loads, interps = parse_elf64_program_headers(path.read_bytes())
        self.assertEqual(e_type, 3, "Android executable must be PIE (ET_DYN)")
        self.assertEqual(e_machine, 62, "Expected x86-64 (EM_X86_64=62)")
        for align in loads:
            self.assertGreaterEqual(align, 0x4000, f"Expected >=16KiB LOAD alignment, got {hex(align)}")
        self.assertIn("/system/bin/linker64", interps)

    def test_server_elves(self):
        for name, machine in (("bob-server-arm64", 183), ("bob-server-x86_64", 62)):
            path = DIST / name
            self.assertTrue(path.is_file(), f"Missing {path}")
            e_type, e_machine, loads, interps = parse_elf64_program_headers(path.read_bytes())
            self.assertEqual(e_type, 3)
            self.assertEqual(e_machine, machine)
            for align in loads:
                self.assertGreaterEqual(align, 0x4000)
            self.assertIn("/system/bin/linker64", interps)

    def test_apk_variants(self):
        machine_for = {"arm64-v8a": 183, "x86_64": 62}
        variants = {
            "bob-android-arm64-v8a.apk": ("arm64-v8a",),
            "bob-android-x86_64.apk": ("x86_64",),
            "bob-android-universal.apk": ("arm64-v8a", "x86_64"),
        }
        for apk_name, expected_abis in variants.items():
            with self.subTest(apk=apk_name):
                apk = DIST / apk_name
                self.assertTrue(apk.is_file(), f"Missing {apk}")
                with zipfile.ZipFile(apk, "r") as zf:
                    names = set(zf.namelist())
                    self.assertIn("AndroidManifest.xml", names)
                    self.assertIn("classes.dex", names)
                    self.assertIn("resources.arsc", names)
                    libs = {n.split("/")[1] for n in names if n.startswith("lib/") and n.endswith("/libmain.so")}
                    self.assertEqual(libs, set(expected_abis), f"{apk_name} ABIs: {sorted(libs)}")
                    for abi in expected_abis:
                        entry = f"lib/{abi}/libmain.so"
                        info = zf.getinfo(entry)
                        self.assertEqual(info.compress_type, zipfile.ZIP_STORED, f"{entry} must be uncompressed")
                        mode = (info.external_attr >> 16) & 0o777
                        self.assertEqual(mode, 0o755, f"{entry} must have 0755 mode, got {oct(mode)}")
                        # Verify embedded binary is valid 16 KiB-aligned Android ELF for this ABI
                        raw = zf.read(entry)
                        e_type, e_machine, loads, interps = parse_elf64_program_headers(raw)
                        self.assertEqual(e_type, 3)
                        self.assertEqual(e_machine, machine_for[abi])
                        self.assertIn("/system/bin/linker64", interps)
                        for align in loads:
                            self.assertGreaterEqual(align, 0x4000)
                    # v0.4.0 host classes: chat agent, SAF storage, background render/MCP services + their permissions
                    dex = zf.read("classes.dex")
                    for cls in (b"Ldev/bobdroid/bob/ChatAgent;", b"Ldev/bobdroid/bob/Storage;", b"Ldev/bobdroid/bob/BobRenderService;",
                                b"Ldev/bobdroid/bob/BobMcpService;", b"Ldev/bobdroid/bob/MainActivity;"):
                        self.assertIn(cls, dex, f"{apk_name}: missing {cls!r} in classes.dex")
                    manifest = zf.read("AndroidManifest.xml")
                    # aapt2 stores manifest strings in a UTF-16LE string pool
                    for token in ("RECORD_AUDIO", "POST_NOTIFICATIONS", "FOREGROUND_SERVICE_DATA_SYNC", "BobRenderService",
                                  "BobMcpService", "foregroundServiceType", "text/html"):
                        self.assertIn(token.encode("utf-16le"), manifest, f"{apk_name}: missing {token!r} in AndroidManifest.xml")
                    for token in (b"com.android.htmlviewer", b"__renderCancelled", b"__bobStorage", b"__bobVoice", b"__bobAttachment"):
                        self.assertIn(token, dex, f"{apk_name}: missing {token!r} in classes.dex")


if __name__ == "__main__":
    unittest.main()
