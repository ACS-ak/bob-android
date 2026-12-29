# Bob 3D for Android

Native Android port of [Bob (`Bndrwe/bob`)](https://github.com/Bndrwe/bob) — the code-first 3D modeling, lighting, and CPU path-tracing engine — packaged as a standalone Android app with an on-device MCP server.

- **Bob engine:** 1.3.3 (upstream commit `7534cf796d80b7f8e25a39d527825c07d521bb35`)
- **Architecture:** native 64-bit ARM (`arm64-v8a`) ELF compiled with Rust/LLVM and the Android NDK; no emulation layer, no Termux, no Python required
- **APK:** `bob-android-arm64-v8a.apk`, about 1.3 MB
- **Minimum Android:** Android 10 (API 29+)

## Screenshots

| Edit | 3D View |
|---|---|
| ![Edit tab](screenshots/edit.png) | ![3D View tab](screenshots/3d-view.png) |

| Render | MCP |
|---|---|
| ![Reactor Core path-traced with Bob 1.3.3](screenshots/render.png) | ![MCP tab](screenshots/mcp.png) |

The Edit, 3D View, and MCP screenshots are captured from Bob 3D running on Android 15; `render.png` is the demo scene path-traced with Bob 1.3.3 (720×520, 24 spp). The MCP tab uses a fresh random session token on every launch; the token in `screenshots/mcp.png` has been redacted.

## Install

1. Download `bob-android-arm64-v8a.apk` from the [Releases](../../releases) page.
2. Install it on an Android 10+ 64-bit ARM phone:

   ```bash
   adb install -r bob-android-arm64-v8a.apk
   ```

   Or copy the APK to the phone and tap it (allow "Install unknown apps" if prompted).

The release APK is self-signed. Android requires uninstalling an older build signed with a different key before installing a newer one.

## App workflow

### Edit tab

- Edit the workspace `scene.pipe` script in the embedded monospace editor.
- **Run & Check** builds the script and reports status, timing, per-part face counts, and watertight (`WT=ok`) results.
- **Path Trace** renders the current script using the `render(...)` and `camera(...)` lines in the script, then switches to the 3D View tab.
- **fine** asks for a higher-quality/finer render (64 spp for live renders where supported).

### 3D View tab

The 3D view is Bob's interactive WebGL viewer (`bob-live.html`) running locally in Android's WebView. It loads the GLB produced by the native engine and provides:

- **Frame** — frame the whole model
- **Camera** — return to the camera defined in the script
- **Wire** — toggle wireframe edges
- **Parts** — show/hide the parts list
- **Render / Again / Finer** — path-trace the current viewport camera (or script camera) with the native Bob engine
- **Close** — dismiss the render panel

The viewer HTML and controls come from upstream Bob. The live-render bridge (`POST /render` with `view`, `aspect`, and `fine`) is implemented in `server/serve.rs`; the automated E2E suite verifies the render API with the script camera, while the per-button UI interactions are not automated.

### MCP tab

Bob runs a local **Streamable HTTP MCP server** bound to `127.0.0.1` on a random free port for the current launch:

```text
http://127.0.0.1:<random-port>/mcp?k=<session-token>
```

The port and 96-bit token change on every launch. The MCP tab displays the current URL and provides **Copy MCP URL** and **Copy MCP JSON** buttons. The server rejects requests without the token (`?k=...` or `Authorization: Bearer ...`) and validates `Host`/`Origin`.

#### Phone-only setup with chatmcp

1. Open **Bob 3D** on the phone and switch to the **MCP** tab.
2. Tap **Copy MCP URL** (or **Copy MCP JSON**).
3. In **chatmcp** on the same phone, add an HTTP / Streamable HTTP MCP server and paste the copied URL or JSON configuration.
4. Keep Bob 3D running while using the tools. After Bob 3D is restarted, the port and token change, so copy the new URL from the MCP tab and update the chatmcp server entry.

No cloud relay or LAN access is involved; everything stays on `127.0.0.1` on the phone.

#### MCP tools

| Tool | Purpose | Verification status |
|---|---|---|
| `spec` | Bob-Pipe language reference (optionally by topic) | Covered by E2E |
| `eval` | Build a script, report per-part checks (faces, watertight, genus, volume, bbox), save scripts with incremental edits, export `.glb`, `.stl`, `.obj`, `.3mf`, batches (`scripts`, `sets`, `out_dir`, `ext`) | E2E covers path save, incremental edits, GLB export, and batch STL export; OBJ/3MF are implemented via the upstream CLI but not covered by the automated suite |
| `render` | Path trace to `.png`, `.gif`, or `.y4m` (with optional size, spp, frames, preview/fast, and base64 PNG preview block) | E2E covers PNG render; GIF/Y4M are supported by the upstream CLI but not covered by the automated suite |
| `inspect` | Mesh diagnostics (watertight, genus, volume, bbox) for exported meshes | Covered by E2E for GLB |

The MCP server operates inside the app's private workspace directory (`/data/user/0/dev.bobdroid.bob/files/workspace`); paths supplied to tools are relative to that workspace and may not escape it.

## Demo scene: Sci-Fi Reactor Core

[`scene.pipe`](scene.pipe) is the included multi-material demo: gunmetal steel chassis with fused collars, thrusters, fins and mast; copper containment sleeve; cyan plasma core; amber sensor dome; terracotta pedestal base; and three area lights.

To run it on the phone: open the **Edit** tab, replace the default script with the contents of `scene.pipe`, and tap **Run & Check** or **Path Trace**.

### Verified demo results

Measured with upstream Bob 1.3.3 on this repository's demo scene:

- **Parts:** 11 part records reported by `bob eval`; all watertight (`WT=ok`)
- **Faces:** 11,032 total
- **Overall bounding box:** 3.30 × 3.30 × 1.825 m (≈ 3.3 × 3.3 × 1.83 m)
- **Materials:** `gunmetal`, `copper`, `plasma` (cyan core), `amber`, `terracotta`
- **Lighting:** 3 area lights
- **Build time:** 186–254 ms warm (first cold run 1,082 ms) on a 4-thread WSL2 desktop
- **Live preview path trace:** 2.25–3.05 s at 523×560 and 560×404 (`--preview`, 8 spp) on the same desktop
- **Full script render:** 5.7–7.2 s at 720×520, 24 spp on the same desktop

Render time scales with resolution, samples, and the phone's CPU/thermal state; timing on a physical phone will vary.

## Verified functionality and test status

What has been exercised:

- **Native Android execution:** the app launches `libmain.so serve` natively from the APK's native library directory and opens the local UI in the WebView. The arm64-v8a build was installed and run on a physical ARM64 phone. The final v0.1.0 universal APK (same code, x86_64 ABI) was installed on an Android 15 (API 35) x86_64 emulator; the server logged `serve: Bob 0.1.0` and the WebView logged `page shown: Bob 3D`.
- **Automated E2E suite:** all 10 checks in `tests/test_server_e2e.py` passed on the Android 15 emulator against both the standalone final x86_64 server binary and the server embedded in the installed final v0.1.0 APK: auth/cross-origin protection; HTML editor/viewer/script endpoints; default scene build and GLB export; MCP initialize/ping/tools/list (server reports version `0.1.0`); `spec`; MCP `eval` with path save, incremental edits and GLB export; batch `eval` with 2 variants and STL export; `render` returning a valid PNG image block; `inspect`; and live `/script` + `/render` + `/render.png`.
- **Artifact unit tests:** `tests/test_artifacts.py` (4/4) verifies ELF machine type, PIE interpreter, 16 KiB LOAD alignment, and APK structure/permissions.
- **Bob-Pipe syntax used by the demo:** `bevel(selector, width, segs=N)` with `vertical` and `sharp` selectors; `at=[...]` inside `add()`/`cut()`; standalone `move(x, y, z)`; separate parts for distinct materials (because `add()` keeps the base part's material); `mat("name", color=(r,g,b), metallic=..., roughness=...)`; `light("area", ...)`; `camera(...)`; `render(size=(W,H), spp=N)`.

Not claimed / not yet automated:

- Per-button UI interaction tests
- Correctness of GIF/Y4M animation output, OBJ/3MF exports, and high-resolution/long renders on-device
- Live viewport camera render specifically (the HTTP path is implemented and the script-camera render is tested)

## Known limitations

- **No GUI export/share buttons yet.** GLB/STL/OBJ/3MF/PNG/GIF/Y4M exports are currently exposed only through the MCP tools (`eval`/`render`).
- **CPU path tracing and heat.** Previews are fast, but sustained high-spp or high-resolution renders run on the phone's CPU, will heat the device, and may throttle under sustained load.
- **PC bob-live extras are not integrated:** hot reload, standalone HTML viewer export, and LAN QR sharing are not available.
- **Advanced PC features are not integrated:** GPU path tracing (`bob-gpu`), fur/weather/subsurface scattering, skeletal animation/rigging, and HDRI/physical sky workflows.
- **Build provenance:** the app is built from upstream Bob's Rattle-to-Rust transpiled sources with `rustc` + Android NDK. The Android host Activity pattern is adapted from the community preview Rattle fork `qubitpage/rattle-windows`. Like upstream's Rust-transpiled builds, this build is "unproved" in Rattle's formal-verification sense; upstream runtime checks and bit-exact elementary math are retained.
- **Single workspace / random MCP port.** The app persists one workspace (`scene.pipe`) in private app storage, and the MCP URL changes on every launch.
- **arm64-v8a only for the release APK.** The universal APK and x86_64 server build exist for emulator testing but are not the recommended phone download.

## Roadmap (v0.2.0+)

- In-app export buttons for GLB/STL/OBJ/3MF/PNG/GIF/Y4M + Android share sheet
- Standalone HTML viewer export
- Hot reload
- LAN QR sharing
- Animation/rigging UI
- Advanced rendering: GPU path tracing, fur/weather/subsurface, HDRI/physical sky

## Build from source

### Prerequisites

- Python 3.9+
- Rust 1.97.0 with `rust-src` and Android targets:

  ```bash
  rustup toolchain install 1.97.0 --profile minimal --component rust-src \
    --target aarch64-linux-android --target x86_64-linux-android
  ```

- Java 17+
- Android SDK with `build-tools;36.0.0`, `platforms;android-36`, and Android NDK `28.2.13676358`
- Upstream [Bndrwe/bob](https://github.com/Bndrwe/bob) checked out at commit `7534cf796d80b7f8e25a39d527825c07d521bb35` (Bob 1.3.3)

### How it builds

1. `scripts/build_android.py` locates the upstream checkout, copies it to a temporary directory, and translates the Rattle sources through upstream Bob's own `tools/metal/compat.py` to Rust 2021.
2. For `--mode server`, it adds `server/serve.rs` (the std-only HTTP/MCP server), `server/index.html`, and the upstream `bob-live.html`, and patches `main.rs` to dispatch `bob serve`.
3. It compiles with `rustc -Zbuild-std` for the Android target (API 29+) using the NDK clang linker, with 16 KiB page-size alignment (`-Wl,-z,max-page-size=16384`).
4. `scripts/build_apk.py` runs `aapt2`, `javac`, `d8`, `zipalign -P 16 4`, and `apksigner` to package the native ELF as `lib/<abi>/libmain.so` inside a signed APK.

No Rattle compiler bootstrap is required, and `qubitpage/rattle-windows` is **not** used as the build toolchain; it is the source of the Android host Activity pattern in `MainActivity.java`.

### Commands

```bash
# Build the native server binary for a physical ARM64 phone
python3 scripts/build_android.py --bob-dir ../upstream/bob --mode server --abi arm64-v8a

# Package the arm64-v8a release APK (versionName 0.1.0, versionCode 1)
python3 scripts/build_apk.py \
  --bin arm64-v8a=dist/bob-server-arm64 \
  --out dist/bob-android-arm64-v8a.apk \
  --version 0.1.0 --code 1

# Optional: universal emulator + phone APK (x86_64 + arm64-v8a)
python3 scripts/build_android.py --bob-dir ../upstream/bob --mode server --abi x86_64
python3 scripts/build_apk.py \
  --bin arm64-v8a=dist/bob-server-arm64 \
  --bin x86_64=dist/bob-server-x86_64 \
  --out dist/bob-android.apk \
  --version 0.1.0 --code 1

# Optional: native CLI binaries for Termux / adb shell
python3 scripts/build_android.py --bob-dir ../upstream/bob --mode cli --abi arm64-v8a x86_64

# Verify artifacts
python3 -m unittest discover -s tests -v
```

By default `build_apk.py` signs with a temporary development key that is discarded after packaging. For updates that install over an existing release, pass a persistent keystore that you keep outside the repository:

```bash
python3 scripts/build_apk.py --bin arm64-v8a=dist/bob-server-arm64 \
  --out dist/bob-android-arm64-v8a.apk --version 0.1.0 --code 1 \
  --keystore /path/outside/repo/bob-release.keystore --key-alias release
```

(Pass the password via `KEYSTORE_PASS` or `--keystore-pass`; never commit the keystore.)

### End-to-end test against a running server

Start `bob serve --port 18420 --dir /tmp/bob-work` (on device or on a host build) and run:

```bash
python3 tests/test_server_e2e.py --url http://127.0.0.1:18420 --key <session-token>
```

### Continuous integration

`.github/workflows/android.yml` builds both CLI binaries, both server binaries, the universal APK, runs artifact tests, verifies 16 KiB ELF alignment, and uploads build artifacts. It pins upstream Bob to commit `7534cf796d80b7f8e25a39d527825c07d521bb35`. To sign with a persistent key in CI, configure repository secrets `ANDROID_KEYSTORE_B64` and `ANDROID_KEYSTORE_PASS`.

## Credits and licenses

- **Upstream engine:** [Bndrwe/bob](https://github.com/Bndrwe/bob) (Bob 1.3.3, commit `7534cf796d80b7f8e25a39d527825c07d521bb35`) — MIT License, Copyright (c) 2026 Andrew. Bob is written in Rattle and translated to Rust for this port using upstream's `tools/metal/compat.py`.
- **Android host Activity pattern:** [qubitpage/rattle-windows](https://github.com/qubitpage/rattle-windows) (`android-kit`) — Apache License 2.0, Copyright 2026 Qubitpage (QUBIT PAGE LIMITED). `android/src/dev/bobdroid/bob/MainActivity.java` is adapted from that kit and retains its SPDX header. The full Apache-2.0 license is in [`LICENSE-APACHE-2.0`](LICENSE-APACHE-2.0), and the fork's notice is in [`NOTICE`](NOTICE). `rattle-windows` is not used as the build toolchain for this project.
- **Rattle:** [anthropics/rattle](https://github.com/anthropics/rattle) by Anthropic PBC (see the notices in [`NOTICE`](NOTICE)). This project is not affiliated with or endorsed by Anthropic.
- **Android port glue, server, UI wrapper, scripts:** MIT License, Copyright (c) 2026 Bob Android Contributors — see [`LICENSE`](LICENSE).

## License

MIT for this port (see [`LICENSE`](LICENSE)); upstream Bob is MIT; `MainActivity.java` and the referenced rattle-windows notices/license are Apache-2.0 (see [`LICENSE-APACHE-2.0`](LICENSE-APACHE-2.0) and [`NOTICE`](NOTICE)).
