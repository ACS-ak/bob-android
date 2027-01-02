<div align="center">

# Bob 3D for Android

**Code-first 3D modeling, path tracing, and an AI assistant — fully on your phone.**

[![Release](https://img.shields.io/github/v/release/Dabidebyal/bob-android?color=0f766e&label=release)](https://github.com/Dabidebyal/bob-android/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/Dabidebyal/bob-android/total?label=downloads)](https://github.com/Dabidebyal/bob-android/releases)
![arm64 APK](https://img.shields.io/badge/arm64%20APK-1.67%20MB%20(1%2C746%2C464%20bytes)-blue)
![Android](https://img.shields.io/badge/Android-10%2B-3ddc84?logo=android&logoColor=white)
[![License](https://img.shields.io/badge/license-MIT%20OR%20Apache--2.0-blue)](LICENSE)

[**Download Latest APK**](https://github.com/Dabidebyal/bob-android/releases/latest/download/bob-android-arm64-v8a.apk) · [Verification](docs/VERIFICATION.md) · [Changelog](CHANGELOG.md) · [Contributing](CONTRIBUTING.md)

</div>

Bob 3D for Android is a native Android port of [Bob](https://github.com/Bndrwe/bob) — the code-first 3D modeling, lighting, and CPU path-tracing engine — packaged as one small app with a built-in AI chat agent, a live 3D viewer, an on-device MCP server, local exports, and an offline HTML viewer. It uses only Android platform APIs and plain HTML/CSS/JS: no AndroidX, no Kotlin, no third-party SDKs, no ffmpeg, and no Termux.

- **App version:** 0.4.0 (versionCode 4)
- **Bob engine:** upstream Bob 1.4 (commit `59e8bde13b324a676246b1bc1ca6f25852b2ec04`)
- **Architecture:** 64-bit native ELF (`arm64-v8a`, `x86_64`) built with Rust + Android NDK, 16 KiB page aligned
- **Minimum Android:** Android 10 (API 29+)

## Screenshots

Captured from Bob 3D v0.4.0 on Android 15 (720 × 1280, light theme):

<p align="center">
  <img src="screenshots/chat.png" width="32%" alt="Chat tab with tool strips, preview and composer">
  <img src="screenshots/editor.png" width="32%" alt="Editor tab with line-number gutter and colored build output">
  <img src="screenshots/render.png" width="32%" alt="3D viewer with path-traced render panel">
  <br>
  <img src="screenshots/3d.png" width="32%" alt="3D viewer showing the Sci-Fi Reactor Core demo scene">
  <img src="screenshots/settings.png" width="32%" alt="Settings tab: Viewer default, Storage, Chat &amp; Export">
</p>

## Quick Start

1. **Install:** download [`bob-android-arm64-v8a.apk`](https://github.com/Dabidebyal/bob-android/releases/latest/download/bob-android-arm64-v8a.apk) on your phone and tap it (allow "Install unknown apps" if prompted), or run `adb install -r bob-android-arm64-v8a.apk`. It installs directly over v0.2.0 (same signing key).
2. **Choose storage:** on first launch pick **App storage (Recommended)** or **Choose custom folder** for a folder on internal storage or an SD card. API keys always stay in private internal app storage.
3. **Create:** open **Editor** and tap **Run** / **Render**, or open **Chat**, add a Gemini key (or an OpenAI-compatible base URL + key), and ask Bob to build something.

## Feature Highlights

### Chat assistant with attachments, voice and history

- **Two provider families:** Google Gemini (`generateContent` REST API with `x-goog-api-key`) and any OpenAI-compatible chat endpoint (`/chat/completions`). API keys are stored only in private app storage and are never returned to the WebView or logged.
- **Model picker:** **Fetch models** lists chat-capable Gemini models (default `gemini-helium`) or OpenAI-compatible models; you can always type a model ID manually.
- **Gemini-style composer:** one rounded pill with **+** (photo, video or file), an auto-growing text field, voice dictation and send/stop. Images are downscaled to JPEG; text files (`.pipe`, code, logs) are sent inline; videos up to 15 MB go to Gemini as `inlineData`. Unsupported or oversized files show one clear toast instead of a stuck chip.
- **Continuous voice dictation:** uses Android's `SpeechRecognizer` with partial results and 5-second silence thresholds, keeps listening across pauses, accumulates text without duplicates, never opens the keyboard, and stops on Stop, Send or when the app goes to the background.
- **Rich, safe replies:** assistant messages render Markdown (bold, italic, inline code, bullet lists) after escaping HTML first.
- **Transparent tool use:** every tool call is a compact strip with a status dot and warning count. Expanding a strip pins warnings/errors at the top above the script, and **Copy** copies only the warnings/errors when present (or the full detail when clean).
- **History drawer with per-chat state:** up to 20 chats are saved in `chats.json` with optional render thumbnails in `chat_thumbs/`. Each chat keeps its own `.pipe` script, model name and thumbnail. Tapping a chat loads its conversation and restores its Editor script, model name, 3D model and last render preview; the outgoing chat is saved first. Chats without a script reset the Editor, 3D view and model name cleanly, **New chat** starts fresh, and Delete removes a chat and its thumbnail without switching to it.
- **Think-first safety:** new chats do not silently attach the previous project script, the prompt discourages tool calls for plain greetings, identical tool calls in one turn are short-circuited, and all calls from one model reply are completed together in a single follow-up request.
- **Model name everywhere:** `set_model_name` or `eval(name=...)` updates the app-wide model name used by export file names, the `.pipe` project name, and the offline viewer's badge and `Save <name>.glb` button.
- **Resilient networking:** 429 responses honour `Retry-After` and Gemini `RetryInfo.retryDelay` (with a live countdown and Stop/Retry), provider errors are never truncated and expose the full response body, and Gemini `thoughtSignature` / thought parts are replayed verbatim.

### Editor and 3D viewer

- **Editor:** monospace script editor with a fixed-width synced line-number gutter, horizontal scrolling that never moves the bottom toolbar, coloured output lines (green parts, amber warnings, red errors), tap-to-jump error banner with long-press copy, and Run / Render / Export / Fine / Auto controls.
- **Live 3D viewer:** orbit, pan, zoom and two-finger twist; a slim animation player pill for `t`/`frame` clips; Parts, Wire, Frame and Camera tools; and a path-traced Render panel that snapshots exactly the pose shown on screen.
- **Tooltips:** long-press any supported control for a compact anchored hint pill.

### Exports, background rendering and offline viewing

- **Local exports:** GLB, STL, OBJ, 3MF, PNG, GIF, MP4 and Y4M, plus a single-file offline HTML viewer.
- **On-device MP4:** two-phase pipeline — Bob renders raw Y4M frames, then Android's `MediaCodec` + `MediaMuxer` encode H.264 on the phone. Progress is frame-accurate, cancellable in both phases, and guarded against stale updates.
- **Warnings do not block exports:** non-fatal warnings travel in the `X-Bob-Warnings` header. By default a confirmation shows the warning list (with "Don't ask again"); disabling it exports immediately with an amber notice.
- **Background rendering (opt-in):** a `dataSync` foreground service shows live progress in the notification shade (`Rendering MP4 (x/y)` → `Encoding MP4 (x/y)` → `Saving MP4`, elapsed/ETA, Cancel) and posts a dismissible **Export ready** notification with a Share action.
- **Offline HTML viewer:** opens in a real browser (the bare AOSP HTML viewer is excluded), shows the real model name, downloads `<name>.glb` on **Save**, and displays a `<noscript>` notice when scripts are blocked.

### Storage, settings and privacy

- **Storage choice:** app storage (projects and chats in private files, exports in `Downloads/Bob3D` via MediaStore) or a user-chosen folder through the Storage Access Framework, with optional copying of existing files. If the chosen folder becomes unavailable (unmounted or permission revoked), Bob falls back to app storage with an amber banner and keeps the editor intact.
- **Private secrets:** API keys and the MCP token always stay in private internal storage, regardless of the selected file location.
- **Settings layout:** 1) Viewer default, 2) Storage, 3) Chat & Export (Enter key sends message, Ask before exporting with warnings, Background rendering), 4) Saved files (Share, Delete, Clear all), 5) MCP Server (collapsed, off by default).
- **First-launch storage dialog:** full-screen opaque backdrop with a compact card and two clear choices (`App storage (Recommended)` / `Choose custom folder`).

### On-device MCP server

Bob embeds a loopback-only Streamable HTTP MCP server (`127.0.0.1`, random port, per-launch token). Enable it under **Settings → MCP Server** to let local agents call `spec`, `eval`, `render` and `inspect`; the foreground notification has a Stop action, and **New token** rotates access immediately.

## Architecture

```mermaid
flowchart LR
  UI["WebView UI<br/>Chat · Editor · 3D · Settings<br/>(plain HTML/CSS/JS)"] -->|JavaScript bridge| Host["MainActivity (Java)<br/>platform APIs only"]
  Host --> Engine["libmain.so<br/>Rust + Bob 1.4 engine<br/>CLI + embedded HTTP/MCP server"]
  Host --> Chat["ChatAgent.java<br/>Gemini / OpenAI-compatible<br/>tool loop, history, thumbnails"]
  Host --> Storage["Storage.java<br/>app storage or SAF folder"]
  Host --> Services["Foreground services<br/>BobMcpService · BobRenderService"]
  Chat -->|HttpURLConnection| Providers["Gemini / OpenAI-compatible APIs"]
  Chat -->|ProcessBuilder| Engine
  Engine -->|GLB · PNG · GIF · Y4M · MP4 · HTML| Storage
  Storage --> Exports["Downloads/Bob3D or chosen folder"]
  UI -->|postMessage| Viewer["bob-live.html<br/>WebGL viewer"]
```

The Android app packages one native binary (`lib/<abi>/libmain.so`) that serves both as the Bob command-line engine and as the embedded HTTP/MCP server. Chat tools and the editor call that binary directly as a child process of the app; there is no localhost HTTP hop for chat.

## Install

Download the APK from the [**v0.4.0 release**](https://github.com/Dabidebyal/bob-android/releases/latest) or use the direct links below.

| APK | Best for | Size | SHA-256 |
|---|---|---|---|
| [`bob-android-arm64-v8a.apk`](https://github.com/Dabidebyal/bob-android/releases/latest/download/bob-android-arm64-v8a.apk) | 64-bit ARM phones (recommended) | 1,750,560 bytes (1.67 MB) | `a92ea9a9434590f16a969ab2855a640525204640a94452961e2973dd1dfb879e` |
| [`bob-android-x86_64.apk`](https://github.com/Dabidebyal/bob-android/releases/latest/download/bob-android-x86_64.apk) | 64-bit x86 emulators and devices | 2,057,757 bytes (1.96 MB) | `91d943f67d4562212e30c84906e7b7e139671816e66eab7ee1c0d4a850d4afc3` |
| [`bob-android-universal.apk`](https://github.com/Dabidebyal/bob-android/releases/latest/download/bob-android-universal.apk) | ARM64 + x86_64 in one file | 3,663,459 bytes (3.49 MB) | `3fbfa88e9e9f889b09f14fc4b137a174ebfdc9f07e10d976c60fd7166abfe5e6` |

```bash
adb install -r bob-android-arm64-v8a.apk
```

All release APKs are signed with the same persistent release key (certificate SHA-256 `650087d30f5c7c91816e25e9a17cfc713bf5eab15bead9413297000dbca36f2d`), versionName `0.4.0`, versionCode `4`, so `bob-android-arm64-v8a.apk` installs directly over v0.2.0 without uninstalling. The same checksums are in [`SHA256SUMS.txt`](SHA256SUMS.txt) and [`dist/SHA256SUMS.txt`](dist/SHA256SUMS.txt).

## Verification

Detailed results live in [docs/VERIFICATION.md](docs/VERIFICATION.md). Summary for the final v0.4.0 artifacts:

- **Artifact tests:** 4/4 passed; all three APKs verified with `apksigner` against the release certificate.
- **Host end-to-end suite:** 22/22 passed.
- **Emulator end-to-end suite:** 22/22 passed against the release `x86_64` APK on Android 15 (API 35, clean install).
- **Phone UI layout checks (DOM bounds on the release APK):** first-launch storage modal covers the viewport with a compact card; provider panel uses a translucent dark scrim with `Save & start` scrollable and clickable; the composer is visible underneath and usable after closing; the status pill fits on every tab without truncation at 360 px; the editor gutter stays aligned while horizontal scrolling leaves the bottom bar fixed.
- **Mock LLM and regression suites:** Gemini and OpenAI-compatible model pickers, Gemini `thoughtSignature` replay, attachments (images, text, videos, oversized toasts), continuous voice dictation, Markdown rendering, tool-strip warnings/copy, chat history and thumbnails, warnings/HTML exports, background rendering notifications, MCP permission flow, chat 429/retry/cap checks, two-phase MP4 cancel checks, and full main-UI regressions all passed.

## Build from source

Prerequisites: Python 3.9+, Rust 1.97+ with `rust-src` and the Android targets, JDK 17+, Android SDK `build-tools;36.0.0` / `platforms;android-36`, NDK `28.2.13676358`, and upstream Bob checked out at commit `59e8bde13b324a676246b1bc1ca6f25852b2ec04`.

```bash
# Native server binaries (arm64 + x86_64)
python3 scripts/build_android.py --bob-dir ../upstream/bob --mode cli --abi arm64-v8a x86_64
python3 scripts/build_android.py --bob-dir ../upstream/bob --mode server --abi arm64-v8a x86_64

# Signed APKs (password via KEYSTORE_PASS; keep the keystore outside the repo)
python3 scripts/build_apk.py --bin arm64-v8a=dist/bob-server-arm64 \
  --out dist/bob-android-arm64-v8a.apk --version 0.4.0 --code 4 \
  --keystore /path/outside/repo/bob-release.keystore --key-alias bob-release

# Tests
python3 -m unittest tests.test_artifacts -v
python3 tests/test_server_e2e.py --url http://127.0.0.1:<port> --key <session_token>
```

See [CONTRIBUTING.md](CONTRIBUTING.md) for the full test matrix and release process.

## Known Limitations

- **Live Gemini endpoint:** Gemini request/response handling, model filtering, `thoughtSignature` replay, `inlineData` and full error bodies were verified against a local Gemini-protocol mock, not against Google's live service.
- **Physical-phone confirmation:** v0.2.0 was confirmed on a physical ARM64 phone; v0.4.0 has been verified on the Android 15 x86_64 emulator and awaits confirmation on a physical phone.
- **Voice recognition** uses the platform `SpeechRecognizer` and therefore needs a recognition service on the device.
- **Background rendering notifications** on Android 13+ need the notification permission; if it is declined, exports still run in-app without export notifications.
- **CPU path tracing** runs on the phone's CPU; sustained high-spp or high-resolution renders heat the device and may throttle.
- **No LAN sharing:** the built-in HTTP/MCP server is loopback-only. Use the standalone HTML export or the Android share sheet to move files.
- **Single active project:** storage holds one active `.pipe` project, up to 20 chats and the exported files.
- **Custom provider URLs** must use `https://`, except `127.0.0.1` cleartext for local mock testing.

## Credits and License

Dual-licensed under MIT and Apache-2.0. See [LICENSE](LICENSE) and [LICENSE-APACHE-2.0](LICENSE-APACHE-2.0).

Upstream Bob is MIT licensed. The Android host Activity pattern is adapted from the community Rattle fork `qubitpage/rattle-windows` (Apache-2.0).
