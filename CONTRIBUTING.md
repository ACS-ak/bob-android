# Contributing to Bob 3D for Android

Thank you for your interest in contributing. This document outlines the build, test, and contribution guidelines.

## Prerequisites

- Python 3.9+
- Rust 1.97+ with `rust-src` and Android targets:
  ```bash
  rustup toolchain install 1.97.0 --profile minimal --component rust-src \
    --target aarch64-linux-android --target x86_64-linux-android
  ```
- Java 17+
- Android SDK with `build-tools;36.0.0`, `platforms;android-36`
- Android NDK `28.2.13676358`
- Upstream [Bndrwe/bob](https://github.com/Bndrwe/bob) checked out at commit `59e8bde13b324a676246b1bc1ca6f25852b2ec04`

## Build Commands

### Native Binaries
```bash
# Build server binaries (CLI + HTTP/MCP server)
python3 scripts/build_android.py \
  --bob-dir ../upstream/bob \
  --mode server \
  --abi arm64-v8a x86_64 \
  --api 29
```

Output: `dist/bob-server-arm64`, `dist/bob-server-x86_64`

### APK Packaging
```bash
# arm64-v8a APK (phones)
python3 scripts/build_apk.py \
  --bin arm64-v8a=dist/bob-server-arm64 \
  --out dist/bob-android-arm64-v8a.apk \
  --version 0.4.0 --code 4 \
  --keystore /path/outside/repo/bob-release.keystore \
  --key-alias bob-release \
  --keystore-pass "$KEYSTORE_PASS"

# x86_64 APK (emulators)
python3 scripts/build_apk.py \
  --bin x86_64=dist/bob-server-x86_64 \
  --out dist/bob-android-x86_64.apk \
  --version 0.4.0 --code 4 \
  --keystore /path/outside/repo/bob-release.keystore \
  --key-alias bob-release \
  --keystore-pass "$KEYSTORE_PASS"

# Universal APK (both ABIs)
python3 scripts/build_apk.py \
  --bin arm64-v8a=dist/bob-server-arm64 \
  --bin x86_64=dist/bob-server-x86_64 \
  --out dist/bob-android-universal.apk \
  --version 0.4.0 --code 4 \
  --keystore /path/outside/repo/bob-release.keystore \
  --key-alias bob-release \
  --keystore-pass "$KEYSTORE_PASS"
```

### Verify Artifacts
```bash
python3 -m unittest discover -s tests -v
```

### Generate Checksums
```bash
cd dist
sha256sum \
  bob-android-arm64-v8a.apk \
  bob-android-x86_64.apk \
  bob-android-universal.apk \
  bob-android-arm64 bob-android-x86_64 \
  bob-server-arm64 bob-server-x86_64 > SHA256SUMS.txt
```

## Test Commands

### Host E2E Tests
```bash
# Start host server
cd hosttest && ./serve-test.exe serve --port 18420 --dir /tmp/bob-work

# Run tests
python3 tests/test_server_e2e.py --url http://127.0.0.1:18420 --key <session_token>
```

### Emulator E2E Tests
```bash
# Install APK on emulator
adb install -r dist/bob-android-x86_64.apk

# Run tests against installed APK
python3 tests/test_server_e2e.py --url http://127.0.0.1:<port> --key <session_token>
```

### Artifact Tests
```bash
python3 -m unittest discover -s tests -v
```

## Strict Minimal-APK Rules

**No AndroidX, no Kotlin stdlib, no third-party HTTP/JSON/LLM SDKs.**

- Android platform APIs only (`HttpURLConnection`, `org.json`, `SharedPreferences`, `SpeechRecognizer`, `DocumentsContract`, `BitmapFactory`, `Base64`, `Service`, `Notification.Builder`/`NotificationChannel`, `MediaStore`, `MediaCodec`, `MediaMuxer`)
- Plain HTML/CSS/JS only in WebView (no frameworks, no bundlers)
- Native Rust engine compiled with `-Zbuild-std`, 16 KiB ELF page alignment
- APK size target: arm64 ~1.8 MB, x86_64 ~2.1 MB, universal ~3.7 MB
- Zero third-party Java/Kotlin dependencies in `android/src/`
- Zero third-party JS libraries in `server/`

## Code Style

- Java: 4-space indent, no wildcard imports, `final` where appropriate
- Rust: `rustfmt` default, `clippy` clean
- HTML/CSS/JS: 2-space indent, semantic class names, CSP-compatible (no inline scripts in production)
- Commit messages: imperative mood, reference issue if applicable

## Pull Request Process

1. Fork the repository
2. Create a feature branch (`git checkout -b feature/description`)
3. Ensure all tests pass (`python3 -m unittest discover -s tests -v`)
4. Verify APK builds and installs on target ABIs
5. Update `CHANGELOG.md` with your changes
6. Submit PR with clear description and test evidence

## Release Process

1. Bump version in `scripts/build_apk.py` defaults and `AndroidManifest.xml`
2. Build all three APK variants with release keystore
3. Run full test suite (artifact + host E2E + emulator E2E)
4. Generate `SHA256SUMS.txt`
5. Create annotated git tag `vX.Y.Z`
6. Push tag and create GitHub Release with artifacts
7. Update repo description, topics, and website URL via `gh repo edit`

## License

This project is dual-licensed under MIT and Apache-2.0. See `LICENSE` and `LICENSE-APACHE-2.0`.

Upstream Bob engine is MIT licensed. `MainActivity.java` and rattle-windows android-kit are Apache-2.0.