#!/usr/bin/env python3
"""Package native Android Bob binary(ies) into a signed, 16 KiB page-aligned APK (and optional AAB).

Cross-platform Python 3.9+ (Windows, Linux, macOS) — no Gradle, Android Studio, or Unix `zip` required.
Requires Java 17+ (`java`, `javac`, `keytool`) and Android SDK (`build-tools` + `platforms`).

Usage:
    python3 scripts/build_apk.py --bin arm64-v8a=dist/bob-android-arm64 --out dist/bob-android.apk
    python3 scripts/build_apk.py --bin arm64-v8a=dist/bob-android-arm64 --bin x86_64=dist/bob-android-x86_64 --out dist/bob-android.apk
    python3 scripts/build_apk.py --keystore /path/to/release.keystore --key-alias bob-release --version 0.4.0 --code 4 -o dist/bob-android-arm64-v8a.apk ...
"""
from __future__ import annotations

import argparse
import os
import platform
import re
import shutil
import subprocess
import tempfile
import xml.sax.saxutils as saxutils
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parent
ANDROID_DIR = REPO_ROOT / "android"


def find_sdk(explicit: str | None) -> Path:
    candidates: list[Path] = []
    if explicit:
        candidates.append(Path(explicit))
    for var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if os.environ.get(var):
            candidates.append(Path(os.environ[var]))
    home = Path.home()
    for p in (home / "Android" / "Sdk", home / "android", home / "Library" / "Android" / "sdk"):
        candidates.append(p)
    if platform.system() == "Windows":
        for drive in ("C:/", "D:/", "E:/"):
            candidates.append(Path(drive) / "AndroidSDK")
            candidates.append(Path(drive) / "Android" / "Sdk")

    for cand in candidates:
        if (cand / "build-tools").is_dir() and (cand / "platforms").is_dir():
            return cand.resolve()
    raise SystemExit(
        "Could not find Android SDK (with build-tools/ and platforms/).\n"
        "Set ANDROID_HOME or pass --sdk /path/to/sdk."
    )


def latest_subdir(parent: Path, prefix: str = "") -> Path:
    items = [p for p in parent.iterdir() if p.is_dir() and p.name.startswith(prefix)]
    if not items:
        raise SystemExit(f"No subdirectories matching {prefix!r} in {parent}")

    def ver_key(p: Path):
        nums = [int(x) for x in re.findall(r"\d+", p.name)]
        return nums or [0]

    return sorted(items, key=ver_key)[-1]


def tool_path(directory: Path, name: str, extra_dirs: list[Path] | None = None) -> Path:
    exts = [".exe", ".bat", ".cmd", ""] if platform.system() == "Windows" else [""]
    search_dirs = [directory]
    if extra_dirs:
        search_dirs.extend(extra_dirs)
    for d in search_dirs:
        for ext in exts:
            p = d / f"{name}{ext}"
            if p.is_file():
                return p
    found = shutil.which(name)
    if found:
        return Path(found)
    raise SystemExit(f"Required tool not found: {name} (checked {search_dirs} and PATH)")


def jdk_bin_dirs() -> list[Path]:
    dirs: list[Path] = []
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        dirs.append(Path(java_home) / "bin")
    # Also check next to `java` / `javac` on PATH (resolving symlinks)
    for name in ("javac", "java"):
        found = shutil.which(name)
        if found:
            p = Path(found).resolve().parent
            if p not in dirs:
                dirs.append(p)
            if p.parent not in dirs:
                dirs.append(p.parent)
    if platform.system() == "Windows":
        for base in (Path("E:/java"), Path("C:/Program Files/Java"), Path("C:/Program Files/Eclipse Adoptium")):
            if base.is_dir():
                for sub in sorted(base.iterdir(), reverse=True):
                    if (sub / "bin").is_dir():
                        dirs.append(sub / "bin")
    return dirs


def add_file_to_zip(
    zf: zipfile.ZipFile,
    src: Path,
    arcname: str,
    executable: bool = False,
    compress: int = zipfile.ZIP_STORED,
) -> None:
    info = zipfile.ZipInfo(arcname)
    info.compress_type = compress
    mode = 0o100755 if executable else 0o100644
    info.external_attr = mode << 16
    zf.writestr(info, src.read_bytes())


def add_dir_to_zip(zf: zipfile.ZipFile, root: Path) -> None:
    for p in sorted(root.rglob("*")):
        if p.is_file():
            rel = p.relative_to(root).as_posix()
            # Native libs and resources.arsc must stay uncompressed for zipalign / extractNativeLibs
            add_file_to_zip(zf, p, rel, executable=False)


def parse_bins(specs: list[str]) -> dict[str, Path]:
    out: dict[str, Path] = {}
    for spec in specs:
        if "=" in spec:
            abi, path_str = spec.split("=", 1)
            p = Path(path_str)
        else:
            p = Path(spec)
            abi = "x86_64" if "x86_64" in p.name else "arm64-v8a"
        if abi not in ("arm64-v8a", "x86_64"):
            raise SystemExit(f"Unsupported ABI {abi!r}; expected arm64-v8a or x86_64")
        if not p.is_file():
            raise SystemExit(f"Binary not found for {abi}: {p}")
        out[abi] = p.resolve()
    if not out:
        raise SystemExit("Provide at least one --bin [abi=]path")
    return out


def build_apk(
    sdk: Path,
    bins: dict[str, Path],
    out_apk: Path,
    package: str,
    label: str,
    version: str,
    version_code: int,
    keystore: Path | None,
    key_alias: str,
    keystore_pass: str,
    debuggable: bool = False,
) -> None:
    if not re.match(r"^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$", package):
        raise SystemExit(f"Invalid Android package name: {package}")

    tools = latest_subdir(sdk / "build-tools")
    # Prefer android-36 (matching targetSdkVersion="36" in AndroidManifest.xml), else latest available.
    preferred = sdk / "platforms" / "android-36"
    platform_dir = preferred if (preferred / "android.jar").is_file() else latest_subdir(sdk / "platforms", "android-")
    android_jar = platform_dir / "android.jar"
    if not android_jar.is_file():
        raise SystemExit(f"Missing android.jar in {platform_dir}")

    aapt2 = tool_path(tools, "aapt2")
    d8 = tool_path(tools, "d8")
    zipalign = tool_path(tools, "zipalign")
    apksigner = tool_path(tools, "apksigner")
    jdk_dirs = jdk_bin_dirs()
    javac = tool_path(tools, "javac", jdk_dirs)
    keytool = tool_path(tools, "keytool", jdk_dirs)

    out_apk = out_apk.resolve()
    out_apk.parent.mkdir(parents=True, exist_ok=True)

    with tempfile.TemporaryDirectory(prefix="bob-apk-") as tmp_str:
        tmp = Path(tmp_str)

        # 1. Stage AndroidManifest.xml
        manifest_xml = (ANDROID_DIR / "AndroidManifest.xml").read_text(encoding="utf-8")
        manifest_xml = (
            manifest_xml.replace("@PACKAGE@", package)
            .replace("@LABEL@", saxutils.escape(label))
            .replace("@VERSION@", version)
            .replace("@CODE@", str(version_code))
        )
        if debuggable:
            manifest_xml = re.sub(r"<application\b", '<application android:debuggable="true"', manifest_xml, count=1)
        staged_manifest = tmp / "AndroidManifest.xml"
        staged_manifest.write_text(manifest_xml, encoding="utf-8", newline="\n")

        # 2. Compile & link resources with aapt2 (also emit R.java for the host Java code)
        res_zip = tmp / "res.zip"
        base_apk = tmp / "base.apk"
        gen_dir = tmp / "gen"
        gen_dir.mkdir()
        subprocess.run([str(aapt2), "compile", "--dir", str(ANDROID_DIR / "res"), "-o", str(res_zip)], check=True)
        subprocess.run(
            [
                str(aapt2), "link", "-o", str(base_apk), "-I", str(android_jar),
                "--manifest", str(staged_manifest), "--java", str(gen_dir), str(res_zip),
            ],
            check=True,
        )

        # 3. Compile Java host app -> classes.dex
        classes_dir = tmp / "classes"
        classes_dir.mkdir()
        java_srcs = [str(p) for p in sorted((ANDROID_DIR / "src").rglob("*.java"))]
        java_srcs += [str(p) for p in sorted(gen_dir.rglob("*.java"))]
        subprocess.run(
            [str(javac), "-nowarn", "-encoding", "UTF-8", "--release", "17", "-cp", str(android_jar), "-d", str(classes_dir), *java_srcs],
            check=True,
        )
        class_files = [str(p) for p in sorted(classes_dir.rglob("*.class"))]
        dex_dir = tmp / "dex"
        dex_dir.mkdir()
        subprocess.run(
            [str(d8), "--release", "--min-api", "29", "--lib", str(android_jar), "--output", str(dex_dir), *class_files],
            check=True,
        )

        # 4. Assemble APK entries (classes.dex + lib/<abi>/libmain.so) onto base.apk
        with zipfile.ZipFile(base_apk, "a") as zf:
            for dex in sorted(dex_dir.glob("*.dex")):
                # classes.dex is compressed (saves ~80 KB per APK); native libs and resources.arsc stay stored.
                add_file_to_zip(zf, dex, dex.name, compress=zipfile.ZIP_DEFLATED)
            for abi, bin_path in sorted(bins.items()):
                add_file_to_zip(zf, bin_path, f"lib/{abi}/libmain.so", executable=True)

        # 5. Align APK (16 KiB page alignment for Android 15+ 16 KiB devices)
        aligned_apk = tmp / "aligned.apk"
        align = subprocess.run(
            [str(zipalign), "-f", "-P", "16", "4", str(base_apk), str(aligned_apk)],
            capture_output=True,
            text=True,
        )
        if align.returncode != 0:
            # Fallback for older build-tools without -P
            subprocess.run([str(zipalign), "-f", "4", str(base_apk), str(aligned_apk)], check=True)

        # 6. Prepare signing keystore if none provided
        if keystore is None:
            ks_path = tmp / "dev.keystore"
            ks_alias = "dev"
            ks_pass = "android"
            subprocess.run(
                [
                    str(keytool),
                    "-genkeypair",
                    "-keystore",
                    str(ks_path),
                    "-storepass",
                    ks_pass,
                    "-alias",
                    ks_alias,
                    "-keyalg",
                    "RSA",
                    "-keysize",
                    "2048",
                    "-validity",
                    "10000",
                    "-dname",
                    "CN=Bob Android Dev",
                ],
                check=True,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
        else:
            ks_path = keystore.resolve()
            ks_alias = key_alias
            ks_pass = keystore_pass
            if not ks_path.is_file():
                raise SystemExit(f"Keystore not found: {ks_path}")

        # 7. Sign & verify APK
        sign_env = dict(os.environ)
        sign_env["BOB_APK_STORE_PASS"] = ks_pass
        subprocess.run(
            [
                str(apksigner),
                "sign",
                "--ks",
                str(ks_path),
                "--ks-key-alias",
                ks_alias,
                "--ks-pass",
                "env:BOB_APK_STORE_PASS",
                "--out",
                str(out_apk),
                str(aligned_apk),
            ],
            check=True,
            env=sign_env,
        )
        idsig = Path(f"{out_apk}.idsig")
        if idsig.exists():
            idsig.unlink()

        print("Verifying APK signature and alignment...")
        subprocess.run([str(apksigner), "verify", "--verbose", str(out_apk)], check=True)
        subprocess.run([str(zipalign), "-c", "-v", "4", str(out_apk)], check=True, stdout=subprocess.DEVNULL)
        badging = subprocess.check_output([str(aapt2), "dump", "badging", str(out_apk)], text=True)
        for line in badging.splitlines():
            if line.startswith(("package:", "sdkVersion:", "targetSdkVersion:", "application-label:", "native-code:")):
                print("  " + line)
        print(f"Built APK: {out_apk} ({out_apk.stat().st_size:,} bytes)")


def main() -> None:
    parser = argparse.ArgumentParser(description="Package Bob native binaries into a signed Android APK.")
    parser.add_argument("--sdk", help="Path to Android SDK (auto-detected if omitted)")
    parser.add_argument("--bin", action="append", required=True, help="Native binary as [abi=]path (e.g. arm64-v8a=dist/bob-android-arm64)")
    parser.add_argument("--out", type=Path, default=REPO_ROOT / "dist" / "bob-android.apk", help="Output APK path")
    parser.add_argument("--package", default="dev.bobdroid.bob", help="Android package ID")
    parser.add_argument("--label", default="Bob 3D", help="App display name")
    parser.add_argument("--version", default="0.4.0", help="versionName")
    parser.add_argument("--code", type=int, default=4, help="versionCode")
    parser.add_argument("--keystore", type=Path, help="Signing keystore (uses temporary dev key if omitted)")
    parser.add_argument("--key-alias", default=os.environ.get("KEY_ALIAS", "release"), help="Key alias")
    parser.add_argument("--keystore-pass", default=os.environ.get("KEYSTORE_PASS", ""), help="Keystore password")
    parser.add_argument("--debuggable", action="store_true", help="Mark APK android:debuggable=true (for local testing)")
    args = parser.parse_args()

    sdk = find_sdk(args.sdk)
    bins = parse_bins(args.bin)
    build_apk(
        sdk=sdk,
        bins=bins,
        out_apk=args.out,
        package=args.package,
        label=args.label,
        version=args.version,
        version_code=args.code,
        keystore=args.keystore,
        key_alias=args.key_alias,
        keystore_pass=args.keystore_pass,
        debuggable=args.debuggable,
    )


if __name__ == "__main__":
    main()
