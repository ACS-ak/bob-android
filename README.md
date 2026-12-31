# Bob 3D for Android

Native Android port of [Bob (`Bndrwe/bob`)](https://github.com/Bndrwe/bob) — the code-first 3D modeling, lighting, and CPU path-tracing engine — packaged as a standalone Android app with an on-device MCP server, in-app exports, and a standalone HTML viewer export.

- **App version:** 0.2.0 (versionCode 2) — [latest release](../../releases/latest)
- **Bob engine:** upstream Bob 1.3.3 (commit `7534cf796d80b7f8e25a39d527825c07d521bb35`)
- **Architecture:** native 64-bit ARM (`arm64-v8a`) ELF compiled with Rust/LLVM and the Android NDK; no emulation layer, no Termux, no Python, no ffmpeg required
- **APKs:** `bob-android-arm64-v8a.apk` (phones), `bob-android-x86_64.apk` (emulators), `bob-android-universal.apk` (both)
- **Verified on:** a physical ARM64 Android phone (v0.2.0) and an Android 15 (API 35) x86_64 emulator
- **Minimum Android:** Android 10 (API 29+)

## Screenshots

| Edit | 3D View |
|---|---|
| ![Edit tab](screenshots/edit.png) | ![3D View tab](screenshots/3d-view.png) |

| Render | Settings |
|---|---|
| ![Reactor Core path-traced with Bob](screenshots/render.png) | ![Settings tab](screenshots/settings.png) |

`edit.png` and `settings.png` are captured from Bob 3D 0.2.0 running on an Android 15 emulator; `render.png` is the demo scene path-traced with Bob. The Settings page uses a fresh random session token on every launch. `3d-view.png` is from the 0.1.0 screenshot set (the 0.2.0 viewer redesign is described below).

## Install

Download from the [**v0.2.0 release**](../../releases/latest) page:

| APK | Use | Size |
|---|---|---|
| `bob-android-arm64-v8a.apk` | 64-bit ARM phones (recommended) | 1.57 MB |
| `bob-android-x86_64.apk` | 64-bit x86 emulators / devices | 1.86 MB |
| `bob-android-universal.apk` | ARM64 + x86_64 in one APK | 3.32 MB |

Each release also attaches `SHA256SUMS.txt`; the per-APK SHA-256 hashes are listed in the release notes. Then install on an Android 10+ device:

```bash
adb install -r bob-android-arm64-v8a.apk
```

Or copy the APK to the phone and tap it (allow "Install unknown apps" if prompted).

Release APKs are signed with the same persistent key as v0.1.0 (certificate SHA-256 `650087d30f5c7c91816e25e9a17cfc713bf5eab15bead9413297000dbca36f2d`), so they install over v0.1.0 without uninstalling. Android requires uninstalling an older build signed with a different key before installing a newer one.

## App workflow

### Top bar

`Editor | Viewer` tabs and a gear **Settings** button sit on the left (no header logo). The rest of the bar is the live status: a green/amber/red dot plus a compact `N p · ms ms [· anim]` readout (`N p` = number of parts, `anim` = the script is animated), or the build/error state. With the logo gone, the numbers have the full remaining width and are never squeezed.

### Editor tab

- Edit the workspace `scene.pipe` script in the monospace editor, with a line-number gutter and a `Ln / Col` readout.
- **Run** builds the script and reports status, timing, per-part face counts, and watertight (`WT=ok`) results in the output panel, which can be resized and copied. Errors include a line/column banner; tap it to jump to the error.
- **Render** switches to the Viewer and path-traces the current view with the native engine; the Viewer opens with the render panel **automatically**, including the very first render after launch (the lazy viewer iframe queues the request until it is ready).
- **Export** opens the export sheet.
- **Fine** — higher-quality render (64 spp for live renders, up to 1100 px wide).
- **Auto** — rebuilds 0.7 s after you stop typing. Long-press either toggle for a short explanation; Auto is saved across launches, Fine is per-session.

### Viewer tab

The viewer is Bob's interactive WebGL viewer (`bob-live.html`) running locally in Android's WebView, loaded from the GLB produced by the native engine:

- **Orbit / pan / zoom:** one-finger drag turns the view; right-drag or two fingers move it; pinch zooms.
- **Two-finger twist** turns the view exactly like a horizontal one-finger drag (yaw/orbit) — it does not roll the camera.
- **Overlay chip:** the part/scene info card collapses to a tappable chip after about 5 seconds.
- **Parts:** selecting a part focuses it; switching to the Editor tab jumps to its definition. The list heading reads `Parts (N)`.
- **Timeline:** a rounded control card shows previous / play-pause / next buttons (SVG icons), one time readout (`0.00 / 1.00 s` for clips or `0.30s · F10/60` for live `t`/`frame` scripts), and a scrubber with tick marks only — no percentage labels and no loop button (playback always loops). Multiple GLB clips get a clip picker. The timeline hides for static models.
- **Opening the Viewer** always shows the model with the render panel closed — even after a render was viewed. Your Parts / Wire / Frame / Camera choices persist across tab switches.
- **Paused renders match the screen:** pressing Render (in either the viewer or the editor bar) freezes playback, cancels in-flight pose fetches, and snapshots the rendered camera, aspect, and the pose/time actually shown on screen. In live `t`/`frame` scripts the timeline snaps to that shown pose. Renders no longer compete with animation pose fetches for CPU.
- **Render panel:** shown by a Render request (or the viewer's Render button), shows the path-traced result, Again/Finer buttons, and a 0–100% progress bar with a phase description; switching to the Viewer tab via the tab button hides it again without losing the model camera or selections.

### Export sheet

All exports are generated locally by the native Bob engine and saved through Android's MediaStore into **Downloads/Bob3D**, then offered through the Android share sheet.

| Group | Format | Notes |
|---|---|---|
| 3D Model | GLB | Model and animation clips (frame 0 geometry, clips kept) |
| 3D Model | STL | 3D printing, frame 0 |
| 3D Model | OBJ | Mesh and materials |
| 3D Model | 3MF | 3D printing scene |
| Share | HTML viewer | One self-contained, offline `bob-viewer.html` with the model embedded — no network access (CSP `default-src 'none'`) |
| Image & Video | PNG | Still image; optional `Current timeline time`, `Start (t = 0)`, or custom seconds |
| Image & Video | GIF | Looping animation |
| Image & Video | MP4 | H.264 encoded **on the device** with Android `MediaCodec` + `MediaMuxer` (no ffmpeg); much smaller than raw Y4M |
| Image & Video | Y4M | Raw video for ffmpeg |

- Image & Video options: **Size** (`WxH`), **Detail (spp)**, **Frames**, **FPS**, and **Fast (draw, no ray tracing)**. These persist across launches.
- **Filename:** type a name (without extension) or leave it blank for the default (`bob-model.glb`, `bob-clip.mp4`, …). If the file exists, choose **Replace**, **Keep both**, or **Cancel**.
- **Progress:** a 0–100% bar with phase text covers building, rendering, encoding, and saving; the viewer's timeline time is shown in the time selector.
- **MP4 details:** the server renders Y4M frames; `finishExport()` in `MainActivity.java` detects the Y4M stream and transcodes it to an H.264 `video/avc` MP4 with `MediaCodec` (flexible YUV420 input, VBR at about 0.10 bits per pixel per frame, clamped 200 kbps–6 Mbps, 1 s keyframe interval) and `MediaMuxer`. Plain desktop browsers have no bridge encoder, so MP4 export there asks you to export Y4M instead.

### Settings (gear button)

The gear button opens the Settings page, which contains:

- **MCP Server** — agent access switch, URL, Copy URL, Copy config JSON, New token, Hide token.
- **Viewer default** — choose whether the Render button uses *This view (what the screen shows)* or the *Script camera* (persisted).
- **Saved files** — lists the files in `Downloads/Bob3D` with sizes, plus Refresh, Delete (per file), and Clear all.
- **Agent Tools** and **Advanced · Termux** — collapsible docs whose text (and the URL) is selectable, while general UI chrome is not.

The About & Licenses section and haptic feedback were removed in 0.2.0.

Bob runs a local **Streamable HTTP MCP server** bound to `127.0.0.1` on a random free port for the current launch:

```text
http://127.0.0.1:<random-port>/mcp?k=<session-token>
```

- The port and 96-bit token change on every launch. The URL is shown with exactly one `k=` parameter; **Copy URL** and **Copy config JSON** copy the working endpoint, and **Hide token** masks it as `/mcp?k=•••••`.
- **Agent access** turns the MCP server on/off (off → `503`).
- **New token** rotates the token immediately; the old token stops working for `/mcp`.
- The server rejects requests without the token (`?k=...` or `Authorization: Bearer ...`) and validates `Host`/`Origin`.

#### Phone-only setup with chatmcp

1. Open **Bob 3D** on the phone and tap the gear **Settings** button.
2. Tap **Copy MCP URL** (or **Copy config JSON**).
3. In **chatmcp** on the same phone, add an HTTP / Streamable HTTP MCP server and paste the copied URL or JSON configuration.
4. Keep Bob 3D running while using the tools. After Bob 3D is restarted, the port and token change, so copy the new URL from Settings and update the chatmcp server entry.

No cloud relay or LAN access is involved; everything stays on `127.0.0.1` on the phone.

#### MCP tools

| Tool | Purpose | Verification status |
|---|---|---|
| `spec` | Bob-Pipe language reference (optionally by topic) | Covered by E2E |
| `eval` | Build a script, report per-part checks (faces, watertight, genus, volume, bbox), save scripts with incremental edits, export `.glb`, `.stl`, `.obj`, `.3mf`, batches (`scripts`, `sets`, `out_dir`, `ext`) | E2E covers path save, incremental edits, GLB export, and batch STL export |
| `render` | Path trace to `.png`, `.gif`, or `.y4m` (optional size, spp, frames, preview/fast, base64 PNG preview block) | E2E covers PNG render |
| `inspect` | Mesh diagnostics (watertight, genus, volume, bbox) for exported meshes | Covered by E2E for GLB |

The MCP server operates inside the app's private workspace directory (`/data/user/0/dev.bobdroid.bob/files/workspace`); paths supplied to tools are relative to that workspace and may not escape it.

## Demo scene: Sci-Fi Reactor Core

[`scene.pipe`](scene.pipe) is the included multi-material demo: gunmetal steel chassis with fused collars, thrusters, fins and mast; copper containment sleeve; cyan plasma core; amber sensor dome; terracotta pedestal base; and three area lights.

To run it on the phone: open the **Editor** tab, replace the default script with the contents of `scene.pipe`, and tap **Run** or **Render**.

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

## Verification status (v0.2.0)

### Automated suites

- **Host E2E:** 18/18 passed (`tests/test_server_e2e.py` against a host build; includes the single-`k=` MCP URL guard, gear Settings tab with no MCP tab/logo, Viewer default + Saved files only in Settings, standalone HTML viewer with embedded GLB + CSP, settings key cleanup, MCP token rotation, posed model, and render at the current time).
- **Android emulator E2E:** 18/18 passed against the server embedded in the installed x86_64 APK on Android 15 (API 35, clean `pm clear`; default scene built in 347 ms, render at `t = 0.25 s` in 1.8 s).
- **Artifact tests:** 4/4 passed (`tests/test_artifacts.py` — three APK variants with exact ABIs, both server ELF binaries, 16 KiB alignment, 0755 uncompressed `libmain.so`).
- **APK signing:** all three APKs verified with `apksigner` against the v0.1.0 release certificate SHA-256 `650087d30f5c7c91816e25e9a17cfc713bf5eab15bead9413297000dbca36f2d` (`dev.bobdroid.bob`, versionName `0.2.0`, versionCode `2`).

### On-device UI verification (WebView DevTools protocol, clean install)

- **Header/tabs:** `Editor`, `Viewer`, and a gear icon button (`title`/`aria-label` = `Settings`); no header logo (`.brand` absent); status `1 p · 230 ms` fits completely (`clientWidth == scrollWidth == 65`, single `·` separator); panes `editorwrap`, `viewwrap`, `settingswrap`; `BobAndroid` bridge exposes only export/file methods (no `haptic`).
- **Settings page:** cards `MCP Server`, `Viewer default`, `Saved files`; collapsible `Agent Tools`, `Advanced · Termux`; MCP URL has exactly one valid `k=` token; doc text and URL are selectable (`user-select: text`); Auto round-trips `false`/`true`; Render camera round-trips `script`/`view`.
- **Export sheet:** only `3D Model`, `Share`, `Image & Video` sections — no Viewer default or Saved files controls remain in the sheet; animation-only time fields are `display: none` for static scripts.
- **First Render after launch:** the viewer iframe loads lazily (`viewReady: false`, `pendingRender: {fine: false}`); when the iframe finishes loading the queued request runs, the render panel opens automatically (`#shot` `display: flex`, active tab `viewwrap`) and the render completes in 13.7 s with a new image.
- **Viewer tab behavior:** with the render panel open, Editor → Viewer via the tab sets the panel to `display: none`. Turning Wire on and opening Parts, then switching tabs, keeps Wire (`aria-pressed=true`) and Parts open while the render panel stays closed. A second Render (viewer already ready) opens the panel automatically with Parts closed (13.1 s, new image); another Editor → Viewer tab switch hides the panel again.
- **Timeline (clip script):** status `2 p · 97 ms · anim`, render panel closed, no loop button, 5 tick marks with zero text, SVG icons on prev/play/next, readout `0.00 / 1.00 s`, clip picker present.
- **Two-finger twist** (synthetic two-point touch rotated 30°): yaw changed, pitch delta `0.0`, distance ratio `1.0000`, and the camera model has no `roll` field.
- **Render mid-animation** (live `t`/`frame` script): at `0.20s · F7/60`, the render request was `this view, 490 x 560, preview, 0.20 s`; the render panel opened automatically, playback stopped, the readout stayed `0.20s · F7/60`, and the render completed in 8.3 s with a new image.
- **Animated → static script:** the timeline becomes `display: none`, the render panel stays closed, the model is the single part `plate`, build 88 ms, no error.
- **Exports** (96×72, 6 frames, 12 fps, fast): MP4 4,538 B vs raw Y4M 62,302 B; HTML viewer 86,814 B (84.8 KB displayed); PNG 2,641 B. Saved settings after export: `exportSize 96x72`, `exportFrames 6`, `exportFps 12`, `exportFast true`.
- **MP4 structure:** `ftyp mp42`, `moov`, `mdat`, `avc1` present; encoded with Android `MediaCodec`/`MediaMuxer` on the device (no ffmpeg).
- **Saved files (Settings):** three files listed; Delete removed the PNG (`Deleted bob-render.png · 2 files · 89.2 KB`); Clear all emptied the store (`Cleared all exported files.`).
- **MCP (Settings):** initial `/mcp` ping `200`; New token rotates (24 hex chars) and the URL matches the new token; old token `403`, new token `200`; switch off → `503` / `Stopped`, on → `200` / `Running`; Hide token shows `/mcp?k=•••••` without the secret.
- **Render camera setting:** round-trips `script`/`view` in Settings; a reload with `renderCamera: "script"` rendered `the script's camera, 560 x 420, preview, 0.00 s` (`view: false`).

### Physical-phone confirmation

- The `arm64-v8a` APK was installed and confirmed working on a physical ARM64 Android phone before publishing `v0.2.0`. The automated E2E and WebView-DevTools suites ran on the Android 15 x86_64 emulator ABI.
- Hardware H.264 encoders vary by phone; the emulator exercised Android's software encoder through the same `MediaCodec`/`MediaMuxer` path.

## Known limitations

- **CPU path tracing and heat.** Previews are fast, but sustained high-spp or high-resolution renders run on the phone's CPU, heat the device, and may throttle under sustained load. MP4 encoding uses the phone's H.264 encoder, so speed and supported frame sizes depend on the device.
- **No LAN/QR sharing.** The HTTP/MCP server is loopback-only by design; the current viewer's "share" path is the standalone HTML viewer export, which is a single offline file.
- **Standalone HTML viewer is a viewer, not an editor.** It embeds the model, opens offline, and can save the GLB back out; it does not run Bob or re-render.
- **Advanced PC Bob features are not integrated:** GPU path tracing (`bob-gpu`), fur/weather/subsurface scattering, skeletal animation/rigging UI, and HDRI/physical sky workflows.
- **Build provenance:** the app is built from upstream Bob's Rattle-to-Rust transpiled sources with `rustc` + Android NDK. The Android host Activity pattern is adapted from the community preview Rattle fork `qubitpage/rattle-windows`. Like upstream's Rust-transpiled builds, this build is "unproved" in Rattle's formal-verification sense; upstream runtime checks and bit-exact elementary math are retained.
- **Single workspace / random MCP port.** The app persists one workspace (`scene.pipe`) in private app storage; the MCP URL changes on every launch.
- **File management scope.** Saved files are listed/managed only inside `Downloads/Bob3D` through MediaStore.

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
- Upstream [Bndrwe/bob](https://github.com/Bndrwe/bob) checked out at commit `7534cf796d80b7f8e25a39d527825c07d521bb35`

### How it builds

1. `scripts/build_android.py` locates the upstream checkout, copies it to a temporary directory, and translates the Rattle sources through upstream Bob's own `tools/metal/compat.py` to Rust 2021.
2. For `--mode server`, it adds `server/serve.rs` (the std-only HTTP/MCP server), `server/index.html`, and `server/bob-live.html`, and patches `main.rs` to dispatch `bob serve`.
3. It compiles with `rustc -Zbuild-std` for the Android target (API 29+) using the NDK clang linker, with 16 KiB page-size alignment (`-Wl,-z,max-page-size=16384`).
4. `scripts/build_apk.py` runs `aapt2`, `javac`, `d8`, `zipalign -P 16 4`, and `apksigner` to package the native ELF as `lib/<abi>/libmain.so` inside a signed APK.
5. `MainActivity.java` hosts the WebView shell and the `BobAndroid` bridge (export file writes through MediaStore, the Y4M→MP4 `MediaCodec`/`MediaMuxer` transcode, saved-file listing/deletion, share sheet).

### Commands

```bash
# Build the native server binaries
python3 scripts/build_android.py --bob-dir ../upstream/bob --mode server --abi arm64-v8a x86_64

# Package the three v0.2.0 APKs (signed with the persistent keystore)
python3 scripts/build_apk.py --bin arm64-v8a=dist/bob-server-arm64 \
  --out dist/bob-android-arm64-v8a.apk --version 0.2.0 --code 2 \
  --keystore /path/outside/repo/bob-release.keystore --key-alias bob-release
python3 scripts/build_apk.py --bin x86_64=dist/bob-server-x86_64 \
  --out dist/bob-android-x86_64.apk --version 0.2.0 --code 2 \
  --keystore /path/outside/repo/bob-release.keystore --key-alias bob-release
python3 scripts/build_apk.py \
  --bin arm64-v8a=dist/bob-server-arm64 --bin x86_64=dist/bob-server-x86_64 \
  --out dist/bob-android-universal.apk --version 0.2.0 --code 2 \
  --keystore /path/outside/repo/bob-release.keystore --key-alias bob-release

# Verify artifacts
python3 -m unittest discover -s tests -v
```

By default `build_apk.py` signs with a temporary development key that is discarded after packaging. For updates that install over an existing release, pass the persistent release keystore that you keep outside the repository:

```bash
python3 scripts/build_apk.py --bin arm64-v8a=dist/bob-server-arm64 \
  --out dist/bob-android-arm64-v8a.apk --version 0.2.0 --code 2 \
  --keystore /path/outside/repo/bob-release.keystore --key-alias bob-release
```

(Pass the password via `KEYSTORE_PASS` or `--keystore-pass`; never commit the keystore.)

### End-to-end test against a running server

Start `bob serve --port 18420 --dir /tmp/bob-work` (on device or a host build) and run:

```bash
python3 tests/test_server_e2e.py --url http://127.0.0.1:18420 --key <session-token>
```

### Continuous integration

`.github/workflows/android.yml` builds the CLI and server binaries, packages the three v0.2.0 APKs (`arm64-v8a`, `x86_64`, `universal`), runs artifact tests, verifies 16 KiB ELF alignment, writes `SHA256SUMS.txt`, and uploads build artifacts. It pins upstream Bob to commit `7534cf796d80b7f8e25a39d527825c07d521bb35`. To sign with a persistent key in CI, configure repository secrets `ANDROID_KEYSTORE_B64` and `ANDROID_KEYSTORE_PASS` (and optionally `vars.ANDROID_KEY_ALIAS`).

## Credits and licenses

- **Upstream engine:** [Bndrwe/bob](https://github.com/Bndrwe/bob) (Bob 1.3.3, commit `7534cf796d80b7f8e25a39d527825c07d521bb35`) — MIT License, Copyright (c) 2026 Andrew. Bob is written in Rattle and translated to Rust for this port using upstream's `tools/metal/compat.py`.
- **Android host Activity pattern:** [qubitpage/rattle-windows](https://github.com/qubitpage/rattle-windows) (`android-kit`) — Apache License 2.0, Copyright 2026 Qubitpage (QUBIT PAGE LIMITED). `android/src/dev/bobdroid/bob/MainActivity.java` is adapted from that kit and retains its SPDX header. The full Apache-2.0 license is in [`LICENSE-APACHE-2.0`](LICENSE-APACHE-2.0), and the fork's notice is in [`NOTICE`](NOTICE). `rattle-windows` is not used as the build toolchain for this project.
- **Rattle:** [anthropics/rattle](https://github.com/anthropics/rattle) by Anthropic PBC (see the notices in [`NOTICE`](NOTICE)). This project is not affiliated with or endorsed by Anthropic.
- **Android port glue, server, UI wrapper, scripts:** MIT License, Copyright (c) 2026 Bob Android Contributors — see [`LICENSE`](LICENSE).

## License

MIT for this port (see [`LICENSE`](LICENSE)); upstream Bob is MIT; `MainActivity.java` and the referenced rattle-windows notices/license are Apache-2.0 (see [`LICENSE-APACHE-2.0`](LICENSE-APACHE-2.0) and [`NOTICE`](NOTICE)).
