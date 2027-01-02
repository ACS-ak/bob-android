# Contributing to Bob 3D for Android

Thanks for your interest in contributing. This document covers the build, test and review workflow.

## Prerequisites

- Python 3.9+
- Rust 1.97+ with the Android targets and `rust-src`:
  ```bash
  rustup toolchain install 1.97.0 --profile minimal --component rust-src \
    --target aarch64-linux-android --target x86_64-linux-android
  ```
- Java 17+
- Android SDK with `build-tools;36.0.0` and `platforms;android-36`
- Android NDK `28.2.13676358`
- Upstream [Bndrwe/bob](https://github.com/Bndrwe/bob) checked out at commit `59e8bde13b324a676246b1bc1ca6f25852b2ec04`

## Build commands

### Native server binaries (CLI + embedded HTTP/MCP server)

```bash
export JAVA_HOME=/path/to/jdk-17+
python3 scripts/build_android.py \
  --bob-dir ../upstream/bob \
  --mode server \
  --abi arm64-v8a x86_64 \
  --api 29
```

Output: `dist/bob-server-arm64` and `dist/bob-server-x86_64` (PIE ELF, 16 KiB page alignment, stripped, LTO + `-Zbuild-std`, `--gc-sections`, safe ICF).

### APK packaging

Keep the release keystore outside the repository and pass its password through the `KEYSTORE_PASS` environment variable (never commit keys or passwords).

```bash
# arm64-v8a (phones)
python3 scripts/build_apk.py \
  --bin arm64-v8a=dist/bob-server-arm64 \
  --out dist/bob-android-arm64-v8a.apk \
  --version 0.4.0 --code 4 \
  --keystore /path/outside/repo/bob-release.keystore --key-alias bob-release

# x86_64 (emulators)
python3 scripts/build_apk.py \
  --bin x86_64=dist/bob-server-x86_64 \
  --out dist/bob-android-x86_64.apk \
  --version 0.4.0 --code 4 \
  --keystore /path/outside/repo/bob-release.keystore --key-alias bob-release

# Universal (ARM64 + x86_64)
python3 scripts/build_apk.py \
  --bin arm64-v8a=dist/bob-server-arm64 \
  --bin x86_64=dist/bob-server-x86_64 \
  --out dist/bob-android-universal.apk \
  --version 0.4.0 --code 4 \
  --keystore /path/outside/repo/bob-release.keystore --key-alias bob-release
```

Add `--debuggable` to build a locally testable debug variant with the same signing key.

### Checksums and artifact tests

```bash
cd dist
sha256sum \
  bob-android-arm64-v8a.apk bob-android-x86_64.apk bob-android-universal.apk \
  bob-android-arm64 bob-android-x86_64 bob-server-arm64 bob-server-x86_64 > SHA256SUMS.txt

cd ..
python3 -m unittest tests.test_artifacts -v
```

## Test commands

### Host end-to-end suite

`tests/test_server_e2e.py` runs against a running server and needs a Bob binary for the child engine calls (`BOB_EXE` when using a desktop server build).

```bash
./bob serve --port 18420 --dir /tmp/bob-work
# use the session URL printed by the server: http://127.0.0.1:18420/?k=<session_token>
python3 tests/test_server_e2e.py --url http://127.0.0.1:18420 --key <session_token>
```

On Windows, `E:\bob\wsl-bob.exe` can be used as the Bob engine via `BOB_EXE` (see the local `run_host_e2e.py` harness).

### Emulator end-to-end suite

```bash
adb install -r dist/bob-android-x86_64.apk
adb shell pm clear dev.bobdroid.bob
adb shell am start -n dev.bobdroid.bob/.MainActivity
# read the port and session token from logcat ("serve: viewer http://127.0.0.1:<port>/?k=<token>")
adb forward tcp:<port> tcp:<port>
python3 tests/test_server_e2e.py --url http://127.0.0.1:<port> --key <token>
```

Chat/provider regression suites use a local mock Gemini/OpenAI-compatible server via `adb reverse tcp:18080 tcp:18080` (mock scripts are kept in the local test workspace, not in the repository).

## Minimal-APK rules

**No AndroidX, no Kotlin stdlib, no third-party SDKs.**

- Platform Android APIs only (`HttpURLConnection`, `org.json`, `SharedPreferences`, `SpeechRecognizer`, `DocumentsContract`, `BitmapFactory`, `Base64`, `Service`, `Notification.Builder`/`NotificationChannel`, `MediaStore`, `MediaCodec`, `MediaMuxer`)
- Plain HTML/CSS/JS in a single WebView page: no frameworks, no bundlers, no third-party JS
- Native Rust engine compiled with `-Zbuild-std`, 16 KiB ELF page alignment, stripped symbols, `lto = "fat"`, `panic = "abort"`
- Native libraries stay uncompressed in the APK; `classes.dex` is deflated to save space; `resources.arsc` stays uncompressed
- No new runtime permissions without a matching feature and a clear user-facing prompt

## Code style

- Java: 4-space indent, no wildcard imports, keep long-running work off the UI thread
- Rust: `rustfmt` defaults, keep the server single-file (`server/serve.rs`)
- HTML/CSS/JS: 2-space indent, small self-contained functions, no external requests from the UI page
- Commit messages: imperative mood, reference the issue when applicable

## Pull requests

1. Fork the repository and create a branch (`git checkout -b fix/description` or `feature/description`)
2. Keep changes focused; update `CHANGELOG.md` and `docs/VERIFICATION.md` when behaviour changes
3. Run `python3 -m unittest tests.test_artifacts -v` and the relevant end-to-end suites
4. Verify the APK builds and installs on the target ABI(s)
5. Open the pull request with test evidence

## Release process

1. Update version defaults in `scripts/build_apk.py` / `android/AndroidManifest.xml` and the release notes
2. Rebuild the server binaries and all three APK variants with the release keystore
3. Run artifact tests, host E2E, emulator E2E and the mock-LLM chat/UI regression suites
4. Update `SHA256SUMS.txt`, `dist/SHA256SUMS.txt`, `README.md`, `release-notes-vX.Y.Z.md`, and `docs/VERIFICATION.md`
5. Capture fresh screenshots from the release APK on a clean install
6. Commit, tag `vX.Y.Z`, push, and publish the GitHub Release

## License

Dual-licensed under MIT and Apache-2.0. See `LICENSE` and `LICENSE-APACHE-2.0`.

Upstream Bob engine is MIT licensed. `MainActivity.java` and the rattle-windows Android host pattern are Apache-2.0.
