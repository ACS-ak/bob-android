#!/usr/bin/env python3
"""Build Bob natively for Android (arm64-v8a and/or x86_64) using Rust + Android NDK.

Translates upstream bndrwe/bob sources via its own tools/metal/compat.py and
compiles with rustc -Zbuild-std targeting Android API 29+ (Android 10+) with
16 KiB ELF page-size alignment for Android 15+ compatibility.

Usage:
    python3 scripts/build_android.py                        # builds arm64-v8a CLI binary
    python3 scripts/build_android.py --abi arm64-v8a x86_64 # builds both ABIs
    python3 scripts/build_android.py --mode server          # builds standalone HTTP/MCP server
"""
from __future__ import annotations

import argparse
import importlib.util
import os
import platform
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parent
DEFAULT_OUT = REPO_ROOT / "dist"

ANDROID_TARGETS = {
    "arm64-v8a": ("aarch64-linux-android", "aarch64-linux-android29-clang", "bob-android-arm64"),
    "x86_64": ("x86_64-linux-android", "x86_64-linux-android29-clang", "bob-android-x86_64"),
}

CARGO_TOML = """[package]
name = "bob"
edition = "2021"

[[bin]]
name = "bob"
path = "main.rs"

[profile.release]
opt-level = 3
codegen-units = 1
lto = "fat"
panic = "abort"
strip = "symbols"

[workspace]
"""


def find_bob_dir(explicit: str | None) -> Path:
    candidates = []
    if explicit:
        candidates.append(Path(explicit))
    if os.environ.get("BOB_SRC"):
        candidates.append(Path(os.environ["BOB_SRC"]))
    candidates.extend([
        REPO_ROOT / "third_party" / "bob",
        REPO_ROOT.parent / "upstream" / "bob",
        REPO_ROOT.parent / "bob",
    ])
    for cand in candidates:
        if (cand / "tools" / "metal" / "compat.py").is_file():
            return cand.resolve()
    raise SystemExit(
        "Could not find bndrwe/bob checkout (expected tools/metal/compat.py).\n"
        "Clone https://github.com/bndrwe/bob.git and pass --bob-dir /path/to/bob or set BOB_SRC."
    )


def find_android_ndk(explicit: str | None) -> Path:
    candidates: list[Path] = []
    if explicit:
        candidates.append(Path(explicit))
    for var in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "NDK_HOME"):
        if os.environ.get(var):
            candidates.append(Path(os.environ[var]))
    for sdk_var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk = os.environ.get(sdk_var)
        if sdk:
            candidates.extend(_ndk_under(Path(sdk)))
    # Common default locations
    home = Path.home()
    for sdk in (
        home / "Android" / "Sdk",
        home / "android",
        home / "Library" / "Android" / "sdk",
    ):
        candidates.extend(_ndk_under(sdk))
    if platform.system() == "Windows":
        for drive in ("C:/", "D:/", "E:/"):
            candidates.extend(_ndk_under(Path(drive) / "AndroidSDK"))
            candidates.extend(_ndk_under(Path(drive) / "Android" / "Sdk"))

    for cand in candidates:
        if (cand / "toolchains" / "llvm").is_dir():
            return cand.resolve()
    raise SystemExit(
        "Could not locate Android NDK.\n"
        "Set ANDROID_NDK_HOME or ANDROID_HOME, or pass --ndk /path/to/ndk."
    )


def _ndk_under(sdk: Path) -> list[Path]:
    found: list[Path] = []
    if (sdk / "toolchains" / "llvm").is_dir():
        found.append(sdk)
    ndk_dir = sdk / "ndk"
    if ndk_dir.is_dir():
        versions = sorted(
            (p for p in ndk_dir.iterdir() if p.is_dir() and (p / "toolchains" / "llvm").is_dir()),
            reverse=True,
        )
        found.extend(versions)
    return found


def ndk_prebuilt_bin(ndk: Path) -> Path:
    host_os = platform.system()
    if host_os == "Windows":
        tag = "windows-x86_64"
    elif host_os == "Darwin":
        tag = "darwin-x86_64"
    else:
        tag = "linux-x86_64"
    prebuilt = ndk / "toolchains" / "llvm" / "prebuilt" / tag / "bin"
    if not prebuilt.is_dir():
        raise SystemExit(f"Unsupported host or missing NDK prebuilt bin directory: {prebuilt}")
    return prebuilt


def find_ndk_tool(bin_dir: Path, stem: str) -> Path:
    is_win = platform.system() == "Windows"
    names = [f"{stem}.cmd", f"{stem}.exe", stem] if is_win else [stem]
    for name in names:
        p = bin_dir / name
        if p.is_file():
            return p
    raise SystemExit(f"Could not find NDK tool {stem!r} in {bin_dir}")


def load_bob_helpers(bob_dir: Path):
    sys.path.insert(0, str(bob_dir / "tools" / "metal"))
    compat_spec = importlib.util.spec_from_file_location("bob_compat", bob_dir / "tools" / "metal" / "compat.py")
    compat = importlib.util.module_from_spec(compat_spec)
    compat_spec.loader.exec_module(compat)

    native_spec = importlib.util.spec_from_file_location("bob_native_build", bob_dir / "tools" / "native" / "build.py")
    native = importlib.util.module_from_spec(native_spec)
    native_spec.loader.exec_module(native)
    return compat, native


def apply_android_patches(work: Path, native, mode: str, bob_dir: Path) -> None:
    """Apply minimal Android-specific patches on top of Bob's translated Rust crate."""
    # Use Rust's OS error formatting (Bionic strerror) just like Windows/macOS targets.
    native.words(work)
    if mode == "server":
        server_dir = REPO_ROOT / "server"
        # Assets the server embeds via include_str!
        shutil.copy(server_dir / "serve.rs", work / "serve.rs")
        shutil.copy(server_dir / "index.html", work / "index.html")
        # Android-tuned fork of upstream bob-live.html, kept in this repo.
        shutil.copy(server_dir / "bob-live.html", work / "bob-live.html")
        # Dispatch: `bob serve ...` -> server, anything else -> upstream CLI.
        main_rs = work / "main.rs"
        s = main_rs.read_text(encoding="utf-8")
        old_main = "    host::start(cli::run);"
        if old_main not in s:
            raise ValueError("main.rs: expected the host::start(cli::run) call after host() patching")
        s = s.replace(old_main, "    host::start(dispatch);")
        s = s.replace("mod uv;", "mod uv;\nmod serve;", 1)
        s += """
fn dispatch() {
    let args: Vec<String> = std::env::args().collect();
    if args.len() > 1 && args[1] == "serve" {
        serve::run(&args[2..]);
    } else {
        cli::run();
    }
}
"""
        main_rs.write_text(s, encoding="utf-8", newline="\n")


def compile_for_android(
    bob_dir: Path,
    ndk_bin: Path,
    abi: str,
    out_path: Path,
    api: int,
    mode: str,
    use_build_std: bool,
) -> None:
    rust_target, clang_stem, _ = ANDROID_TARGETS[abi]
    clang_stem = clang_stem.replace("android29", f"android{api}")
    linker = find_ndk_tool(ndk_bin, clang_stem)
    ar = find_ndk_tool(ndk_bin, "llvm-ar")
    ranlib = find_ndk_tool(ndk_bin, "llvm-ranlib")

    compat, native = load_bob_helpers(bob_dir)

    with tempfile.TemporaryDirectory(prefix=f"bob-android-{abi}-") as tmp:
        work = Path(tmp)
        compat.translate(work)
        (work / "render").mkdir()
        shutil.copy(bob_dir / "tools" / "metal" / "lanes.rs", work / "render")
        native.host(work)
        apply_android_patches(work, native, mode, bob_dir)

        rustc = os.environ.get("RUSTC") or shutil.which("rustc")
        cargo = os.environ.get("CARGO") or shutil.which("cargo")
        if not rustc or not cargo:
            raise SystemExit("rustc / cargo not found on PATH. Install Rust 1.97+ with rustup.")
        sysroot = os.environ.get("BOB_SYSROOT") or subprocess.check_output(
            [rustc, "--print", "sysroot"], text=True
        ).strip()

        flags = [
            f"--sysroot={sysroot}",
            "-Awarnings",
            "-Clink-arg=-Wl,-z,max-page-size=16384",
            # Size-only link passes: drop unreachable sections and fold provably identical code (safe ICF).
            "-Clink-arg=-Wl,--gc-sections",
            "-Clink-arg=-Wl,--icf=safe",
        ]

        env = dict(os.environ)
        target_upper = rust_target.replace("-", "_")
        env[f"CARGO_TARGET_{target_upper.upper()}_LINKER"] = str(linker)
        env[f"CC_{target_upper}"] = str(linker)
        env[f"CC_{target_upper.replace('_', '-')}"] = str(linker)
        env[f"AR_{target_upper}"] = str(ar)
        env[f"RANLIB_{target_upper}"] = str(ranlib)

        # Put NDK bin on PATH so clang / llvm-ar helpers invoked by cc-rs / rustc resolve cleanly
        env["PATH"] = f"{ndk_bin}{os.pathsep}{env.get('PATH', '')}"

        if use_build_std:
            if not (Path(sysroot) / "lib/rustlib/src/rust/library/std/Cargo.toml").exists():
                raise SystemExit(
                    "Rust std source not found. Run: rustup component add rust-src"
                )
            (work / "Cargo.toml").write_text(CARGO_TOML, encoding="utf-8", newline="\n")
            if os.environ.get("BOB_SYSROOT"):
                env["__CARGO_TESTS_ONLY_SRC_ROOT"] = str(Path(sysroot) / "lib/rustlib/src/rust/library")
            target_dir = REPO_ROOT / ".cargo-target" / abi
            env.update(
                RUSTC=rustc,
                RUSTC_BOOTSTRAP="1",
                CARGO_ENCODED_RUSTFLAGS="\x1f".join(flags),
                # Persistent per-target cache: -Zbuild-std compiles the whole standard library,
                # so keep it across runs (only the `bob` crate itself rebuilds).
                CARGO_TARGET_DIR=str(target_dir),
            )
            cmd = [
                cargo,
                "rustc",
                "--release",
                f"--target={rust_target}",
                "-Zbuild-std=std,panic_abort",
                "-Zbuild-std-features=",
            ]
            print(f"[{abi}] Compiling Bob ({mode}) with -Zbuild-std for {rust_target} (API {api})...")
            subprocess.run(cmd, cwd=work, check=True, env=env)
            built = target_dir / rust_target / "release" / "bob"
        else:
            built = work / "bob"
            cmd = [
                rustc,
                "--edition=2021",
                f"--target={rust_target}",
                *flags,
                "-Copt-level=3",
                "-Ccodegen-units=1",
                "-Clto=fat",
                "-Cpanic=abort",
                "-Cstrip=symbols",
                "main.rs",
                "-o",
                str(built),
            ]
            print(f"[{abi}] Compiling Bob ({mode}) with rustc for {rust_target} (API {api})...")
            subprocess.run(cmd, cwd=work, check=True, env=env)

        out_path.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(built, out_path)
        if platform.system() != "Windows":
            out_path.chmod(0o755)

        # Verify ELF binary with llvm-readelf
        readelf = ndk_bin / ("llvm-readelf.exe" if platform.system() == "Windows" else "llvm-readelf")
        if readelf.is_file():
            print(f"[{abi}] ELF summary ({out_path.stat().st_size:,} bytes):")
            hdr = subprocess.check_output([readelf, "-h", "-l", "-d", str(out_path)], text=True)
            for line in hdr.splitlines():
                if any(
                    k in line
                    for k in (
                        "Class:",
                        "Type:",
                        "Machine:",
                        "INTERP",
                        "interpreter:",
                        "LOAD",
                        "NEEDED",
                    )
                ):
                    print("  " + line.strip())


def main() -> None:
    parser = argparse.ArgumentParser(description="Build Bob natively for Android (ARM64 / x86_64).")
    parser.add_argument("--bob-dir", help="Path to bndrwe/bob git checkout")
    parser.add_argument("--ndk", help="Path to Android NDK (auto-detected if omitted)")
    parser.add_argument("--abi", nargs="+", choices=list(ANDROID_TARGETS), default=["arm64-v8a"], help="Target ABIs")
    parser.add_argument("--api", type=int, default=29, help="Minimum Android API level (default: 29 = Android 10)")
    parser.add_argument("--mode", choices=["cli", "server"], default="cli", help="cli: upstream-compatible CLI; server: CLI + `bob serve` HTTP/MCP server")
    parser.add_argument("--out", type=Path, help="Explicit output binary path (single --abi only)")
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT, help="Output directory")
    parser.add_argument("--no-build-std", action="store_true", help="Skip -Zbuild-std (use prebuilt std)")
    args = parser.parse_args()

    bob_dir = find_bob_dir(args.bob_dir)
    ndk = find_android_ndk(args.ndk)
    ndk_bin = ndk_prebuilt_bin(ndk)
    print(f"Using Bob source: {bob_dir}")
    print(f"Using Android NDK: {ndk}")

    for abi in args.abi:
        _, _, default_name = ANDROID_TARGETS[abi]
        if args.mode == "server":
            default_name = default_name.replace("bob-android-", "bob-server-")
        out_path = args.out if (args.out and len(args.abi) == 1) else (args.out_dir / default_name)
        compile_for_android(
            bob_dir=bob_dir,
            ndk_bin=ndk_bin,
            abi=abi,
            out_path=out_path,
            api=args.api,
            mode=args.mode,
            use_build_std=not args.no_build_std,
        )
        print(f"Built: {out_path} ({out_path.stat().st_size:,} bytes)")


if __name__ == "__main__":
    main()
