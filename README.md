# Bob 3D for Android

Native Android port of [Bob (`Bndrwe/bob`)](https://github.com/Bndrwe/bob) — the code-first 3D modeling, lighting, and CPU path-tracing engine — packaged as a standalone Android app with a built-in AI chat agent, live 3D viewer, on-device MCP server, in-app exports, and a standalone HTML viewer export.

- **App version:** 0.4.0 (versionCode 4) — [latest release](../../releases/latest)
- **Bob engine:** upstream Bob 1.4 (commit `59e8bde13b324a676246b1bc1ca6f25852b2ec04`)
- **Architecture:** native 64-bit ARM (`arm64-v8a`) ELF compiled with Rust/LLVM and the Android NDK; no emulation layer, no Termux, no Python, no ffmpeg, no third-party or AndroidX libraries required
- **APKs:** `bob-android-arm64-v8a.apk` (phones), `bob-android-x86_64.apk` (emulators), `bob-android-universal.apk` (both)
- **Verified on:** Android 15 (API 35) x86_64 emulator for v0.4.0; physical-phone confirmation for v0.4.0 is pending before publishing (v0.2.0 was confirmed on a physical ARM64 phone)
- **Minimum Android:** Android 10 (API 29+)

## Screenshots

| Edit | 3D View |
|---|---|
| ![Edit tab](screenshots/edit.png) | ![3D View tab](screenshots/3d-view.png) |

| Render | Settings |
|---|---|
| ![Reactor Core path-traced with Bob](screenshots/render.png) | ![Settings tab](screenshots/settings.png) |

`edit.png` and `settings.png` are captured from Bob 3D 0.2.0 running on an Android 15 emulator (0.4.0 adds the Chat tab, the new `Chat | Editor | 3D` top bar, the slim animation pill, and the Settings reorder described below); `render.png` is the demo scene path-traced with Bob. `3d-view.png` is from the 0.1.0 screenshot set.

## Install

Download from the [**v0.4.0 release**](../../releases/latest) page:

| APK | Use | Size |
|---|---|---|
| `bob-android-arm64-v8a.apk` | 64-bit ARM phones (recommended) | 1.82 MB |
| `bob-android-x86_64.apk` | 64-bit x86 emulators / devices | 2.13 MB |
| `bob-android-universal.apk` | ARM64 + x86_64 in one APK | 3.73 MB |

Each release also attaches `SHA256SUMS.txt`; the per-APK SHA-256 hashes are listed in the release notes. Then install on an Android 10+ device:

```bash
adb install -r bob-android-arm64-v8a.apk
```

Or copy the APK to the phone and tap it (allow "Install unknown apps" if prompted).

Release APKs are signed with the same persistent key as v0.1.0 (certificate SHA-256 `650087d30f5c7c91816e25e9a17cfc713bf5eab15bead9413297000dbca36f2d`), so they install over v0.1.0 without uninstalling. Android requires uninstalling an older build signed with a different key before installing a newer one.

## App workflow

### Bob 1.4 engine

The native engine is upstream **Bob 1.4** (commit `59e8bde13b324a676246b1bc1ca6f25852b2ec04`, updated from Bob 1.3.3). New in this engine and available in the app:

- **Physics with `drop()`:** parts fall, hit, bounce, stack and roll; a still shows them at rest, while a film or an animated GLB shows the fall. Up to 1,000 rigid parts; other parts hold them in place (try `falling_apples`, `wrecking_ball`, `dominoes` from upstream's examples).
- **Pictures on models:** PNG and JPEG textures in GLB/glTF files load into renders, `--fast`, and the live viewer, with roughness/metal, normal and glow maps and PNG alpha cutouts. JPEG works for `texture=` as well. The Android viewer fork has the 1.4 texture pipeline ported, so textured GLBs and standalone HTML exports show their pictures.
- **Flat shapes and UVs:** `plane()` and `sheet()` can be zero-thickness, `flip()` turns faces, and `mesh()` takes UVs.
- **Films:** parts that stand still are built once and reused across all frames.
- **MCP `spec`** now includes the `drop` topic and the updated 1.4 language reference (about 3,314 characters).

### Top bar

`Chat` (default launch tab) | `Editor` | `3D`, then the gear **Settings** button, with a compact status pill on the right: `● N p · ms ms [· anim]`. The dot is semantic: **green** when the build is clean, **amber** when there are warnings (including a non-watertight part), **red** on an error; long-press the pill for its tooltip (`Part count and last build time`). Padding is compact so all four buttons and the full status text fit on one row at 360–412 px widths; there is no header logo.

UI chrome disables text selection and the long-press context menu (`user-select: none`, `-webkit-touch-callout: none`, `-webkit-tap-highlight-color: transparent`); text selection stays available only in the editor, output console, chat log/input and the MCP URL. Controls with a tooltip show a compact anchored pill (`max-width: 220px`, 12 px, `pointer-events: none`) centered above bottom-bar controls or below top-bar controls, clamped 10 px from the screen edges; it hides on release, after ~2.5 s, or on a tap outside.

### Chat tab

A built-in AI agent for Bob, configured on first run (and from the collapsible **Provider** panel in the Chat header):

- **Google Gemini** — API key + model ID (default `gemini-2.5-flash`), REST `generateContent` with function calling. A helper link points to `aistudio.google.com/apikey` for a free key.
- **OpenAI-compatible custom** — Base URL + API key + model ID (OpenRouter, DeepSeek, Groq, local OpenAI-style endpoints), `/chat/completions` with tool calling.
- **Model picker:** **Fetch models** next to each Model ID calls `GET https://generativelanguage.googleapis.com/v1beta/models` (header `x-goog-api-key`; keeps models whose `supportedGenerationMethods` includes `generateContent`, excludes `embedding`, `imagen`, `veo`, `tts` and non-tool `gemma`, strips the `models/` prefix, prefers `gemini-2.5-flash` when present) or `GET <base_url>/models` with Bearer auth (sorted `data[].id`). Loaded models fill a picker; inline status shows `Loaded N models` or e.g. `Invalid API key (401)`. Saving/entering a Gemini key auto-fetches when no models are loaded; manual model-ID entry always works.
- Provider settings persist in Android `SharedPreferences` (`bob_chat`). Keys are password fields, never returned to the WebView (only `geminiKeySet`/`openaiKeySet` booleans) and never logged; after saving, the key field shows `•••••••• (saved — leave blank to keep)`.
- **Agent loop** runs in Java with `HttpURLConnection` + `org.json` (no SDKs, no localhost HTTP, no MCP): at most 6 tool turns per message, **Stop** cancels an active turn (even during a rate-limit wait), **New chat** clears the conversation. Tools invoke the packaged native Bob binary directly from the app process for `spec`, `eval`, `set_model_name`, `inspect`, `render`, and `export` (GLB/STL/OBJ/3MF/PNG/GIF/MP4/Y4M).
- **History drawer:** up to 20 chats are stored in `chats.json` inside the active storage (id, title = first prompt, timestamp, messages UI snapshot, full provider history, model, `.pipe` snapshot and model name). **History** in the Chat header opens a right-side drawer listing title/model/date; each row has **Delete**, and tapping a row restores the conversation, model and script into the Editor and 3D view. **New chat** saves a non-empty chat before clearing.
- **Model name everywhere:** `set_model_name(name)` (or `eval(name=…)`) updates the app-wide model name, used for export default file names, the `/state` `.pipe` name, and the offline viewer badge/`Save <Name>.glb`. The name is editable in Settings → Chat & Export and persisted.
- **Gemini history stays verbatim:** the provider's raw `candidates[0].content` parts (including `thoughtSignature` and thought parts) are stored and replayed unchanged on follow-up tool turns and later messages; optional thought summaries are kept out of the visible answer.
- **Attachments (Gemini-style composer):** a rounded pill with **+** on the left (Photo / Video / File via `ACTION_OPEN_DOCUMENT`), an auto-growing input (max 140 px, reset on send), and mic + send on the right. Photos are downscaled to at most 1600 px JPEG; inline files are capped at ~15 MB with a clear error. Gemini receives `inlineData` for images and inline UTF-8 text for `.pipe`/code/text files; OpenAI-compatible providers receive `image_url` data URIs for images plus inline text. Unsupported binaries stay visible as a removable amber chip with a clear note sent to the model. Attached files appear as removable chips above the composer.
- **Voice input:** the mic button uses Android `SpeechRecognizer` with `EXTRA_PARTIAL_RESULTS` (requests `RECORD_AUDIO` on first use); a live indicator shows `Listening…`, partial text streams into the input, **■** stops listening, and **↑** sends.
- **Enter key:** Settings → Chat & Export → `Enter key sends message` is **OFF by default** (Enter adds a newline; `enterkeyhint="enter"`). When ON, Enter sends and Shift+Enter adds a newline (`enterkeyhint="send"`).
- **Fewer round-trips, fewer 429s:** the core `bob spec` reference (~3.4 KB) is fetched once in-process and cached, then injected into the system prompt for both providers; `spec(topic)` stays available only for specialized topics (anim, drop, materials, textures, rig, sculta, cli). The prompt tells the model to write a complete script in one `eval`, fix warnings/errors in at most 2 retries, and keep default mobile renders lightweight (`<= 720p`, `spp <= 32`, or `fast=true` for drafts/animations) unless asked otherwise.
- **Auto-sync:** `eval` updates the Editor script buffer and refreshes the 3D view; `render` shows the PNG/GIF inline in chat and updates the 3D Render pane (tapping Render in 3D shows the chat preview; Again/Finer starts a fresh server render); `export` saves through the active storage pipeline (app storage or chosen folder) and shows an inline **Share** button.
- **Compact messages with semantic colors:** tool calls are single-line expandable strips with a status dot: green clean, amber with warnings, red error, and a warning count such as `eval · F=190 WT=ok · 2 warn`; expanded detail lines are colored (warnings amber, errors red, results green). **Copy** buttons appear on assistant messages, tool strips, and error banners.
- **Rate limits (HTTP 429):** the wait duration is read from the `Retry-After` header (seconds or HTTP-date) and Gemini's JSON `error.details[]` `RetryInfo.retryDelay` (e.g. `"20s"`), using the larger hint (clamped 1–120 s, default 20 s). An amber live strip shows `Rate limited — retrying in Xs…` with **Stop** and **Retry** buttons; the request retries automatically after the wait (up to 3 automatic waits per request). **Retry** skips the remaining wait immediately, **Stop** cancels the turn, and if the limit persists the normal error banner appears.
- **Errors:** HTTP 401/403, 429, timeouts, and network failures show clear messages with **Copy**, **Provider settings**, and **Retry**. Provider errors are never truncated: the full message is shown, the complete response body is available under an expandable **Full provider response**, and **Copy** copies message + body in full.

### Editor tab

- Edit the workspace `scene.pipe` script in the monospace editor. The fixed-width single-column gutter (`white-space: pre`, matching 20 px line-height, scroll-synced, editor `wrap="off"`) shows one line number per code line, plus a `Ln / Col` readout.
- **Run** builds the script and reports status, timing, per-part face counts, and watertight (`WT=ok`) results in the output panel (colored by meaning: green part lines, amber warnings and `WT=NO`, red errors). Errors include a line/column banner: **tap** it to jump to the error line; **long-press (~500 ms)** copies the full error text and briefly shows `Copied` without jumping.
- **Render** switches to the Viewer and path-traces the current view with the native engine; the Viewer opens with the render panel **automatically**, including the very first render after launch (the lazy viewer iframe queues the request until it is ready).
- **Export** opens the export sheet.
- **Fine** — higher-quality render (64 spp for live renders, up to 1100 px wide).
- **Auto** — rebuilds 0.7 s after you stop typing. Auto is saved across launches, Fine is per-session.
- **Tooltips:** long-press shows a compact anchored pill: `Run` → `Rebuild 3D model from code`, `Render` → `Ray-traced still of current view`, `Fine` → `64 spp ray trace; cleaner but slower`, `Auto` → `Rebuilds 0.7 s after you stop typing`, status pill → `Part count and last build time`.

### 3D tab

The 3D view is Bob's interactive WebGL viewer (`bob-live.html`) running locally in Android's WebView, loaded from the GLB produced by the native engine:

- **Orbit / pan / zoom:** one-finger drag turns the view; right-drag or two fingers move it; pinch zooms.
- **Two-finger twist** turns the view exactly like a horizontal one-finger drag (yaw/orbit) — it does not roll the camera.
- **Overlay chip:** the part/scene info card collapses to a tappable chip after about 5 seconds.
- **Textures:** GLB/glTF models with embedded PNG/JPEG pictures render base colour, roughness/metal and glow maps, with PNG alpha cutouts (Bob 1.4 pipeline, ported to the Android viewer fork). The standalone HTML viewer export carries the same embedded pictures.
- **Parts:** selecting a part focuses it; switching to the Editor tab jumps to its definition. The list heading reads `Parts (N)`.
- **Timeline:** a slim single-row floating pill (44 px, same card style as the bottom toolbar) docked directly above `Frame | Camera | Wire | Parts | Render`, with subtle previous/next step buttons, compact Play/Pause, an inline scrubber track (fill + tick marks only), an optional clip picker, and a compact monospace time readout (`4.62 / 12.0s`; frame info in the tooltip). No percentage labels and no loop button (playback always loops). The pill hides for static models.
- **Opening the Viewer** always shows the model with the render panel closed — even after a render was viewed. Your Parts / Wire / Frame / Camera choices persist across tab switches.
- **Paused renders match the screen:** pressing Render (in either the viewer or the editor bar) freezes playback, cancels in-flight pose fetches, and snapshots the rendered camera, aspect, and the pose/time actually shown on screen. In live `t`/`frame` scripts the timeline snaps to that shown pose. Renders no longer compete with animation pose fetches for CPU.
- **Render panel:** shown by a Render request (or the viewer's Render button), shows the path-traced result, Again/Finer buttons, and a 0–100% progress bar with a phase description; switching to the Viewer tab via the tab button hides it again without losing the model camera or selections.
- **Viewer tooltips:** long-press `Frame` → `Fit the whole model in view`, `Camera` → `Switch camera view / projection`, `Wire` → `Toggle wireframe overlay`, `Parts` → `Inspect or hide individual parts` (same anchored pill style).

### Export sheet

All exports are generated locally by the native Bob engine and saved into the active storage location (app storage → **Downloads/Bob3D** via MediaStore, or your chosen SAF folder), then offered through the Android share sheet. The default file name is the current **model name** (Settings → Chat & Export, or `set_model_name`/`eval(name=…)` from chat), e.g. `Rocket 9.glb`.

| Group | Format | Notes |
|---|---|---|
| 3D Model | GLB | Model and animation clips (frame 0 geometry, clips kept) |
| 3D Model | STL | 3D printing, frame 0 |
| 3D Model | OBJ | Mesh and materials |
| 3D Model | 3MF | 3D printing scene |
| Share | HTML viewer | One self-contained, offline `<Model name>.html` with the model embedded — no network access (CSP `default-src 'none'`); title `<Name> - Bob 3D`, viewer badge shows the real model name, `Save` downloads `<Name>.glb`, and a `<noscript>` notice explains JavaScript is required |
| Image & Video | PNG | Still image; optional `Current timeline time`, `Start (t = 0)`, or custom seconds |
| Image & Video | GIF | Looping animation |
| Image & Video | MP4 | H.264 encoded **on the device** with Android `MediaCodec` + `MediaMuxer` (no ffmpeg); much smaller than raw Y4M |
| Image & Video | Y4M | Raw video for ffmpeg |

- Image & Video options: **Size** (`WxH`), **Detail (spp)**, **Frames**, **FPS**, and **Fast (draw, no ray tracing)**. Opening Export pre-fills Size/Detail/Frames/FPS from the current script's `render(...)` call (still editable) and shows the computed clip duration (e.g. `Clip duration: 2.0s (24 frames @ 12 fps)`). Choices persist across launches.
- **Sheet UI:** the Export title + × header is sticky at the top while scrolling; the `Time (for the still image)` dropdown is full-width (`grid-column: 1 / -1`) so labels like `Current (4.62s · F111)` are never truncated; bottom padding is 16 px + the safe-area inset. Tooltips: `Detail (spp)` → `Higher = cleaner, slower`, `Fast (draw, no ray tracing)` → `Quick draw without ray-traced lighting`, `Y4M` → `Uncompressed raw video for ffmpeg`.
- **Filename:** type a name (without extension) or leave it blank for the current model name (`bob-model.glb`, `bob-clip.mp4`, …). If the file exists, choose **Replace**, **Keep both**, or **Cancel**.
- **Non-fatal warnings never block exports:** warning lines from the engine never fail an export; they are styled amber, not red. With Settings → Chat & Export → `Ask before exporting with warnings` (default **ON**), the export response's `X-Bob-Warnings` header opens a dialog `Export with warnings?` with an amber warning list, a `Don't ask again` checkbox (turns the setting OFF), `Cancel` (aborts the export) and `Export anyway`. With the setting **OFF**, the export proceeds immediately and finishes with an amber status/toast (`Exported with N warning(s).`).
- **Progress typography:** the progress text next to Cancel is a single line (`white-space: nowrap`, `text-overflow: ellipsis`, `font-variant-numeric: tabular-nums`) and uses a proper middle dot separator (`Rendering MP4 (3/24) · 6.2s · ETA 18.1s`), never `?`.
- **Two-phase video progress + Cancel:** Phase 1 reports frame-accurate progress from Bob's own frame lines (`Rendering MP4 (X/Y) · elapsed · ETA`, green bar). For MP4, Phase 2 switches to an independent `Encoding MP4 (X/Y)` state with its own blue bar. Updates are guarded by job id + phase so late Phase-1 callbacks can never overwrite Phase-2 text or progress. A **Cancel** button next to the progress bar works during both phases (server render cancellation via `POST /export/cancel`, device encode cancellation via `cancelMp4Encode`); cancelled/failed temp files are deleted.
- **Background rendering (opt-in, default OFF):** Settings → Chat & Export → `Background rendering` (persisted in `SharedPreferences` and settings). On Android 13+ `POST_NOTIFICATIONS` is requested when needed (both for the MCP service and background exports, waiting for the permission result before starting the foreground service). When ON, an export runs in `BobRenderService` (`dataSync`, `FOREGROUND_SERVICE_IMMEDIATE`) showing a live notification updated about once per second with a progress bar, phase title `Rendering MP4 (X/Y)` → `Encoding MP4 (X/Y)` → `Saving MP4`, elapsed/ETA detail, and a **Cancel** action that cleans up codec/temp files and cancels the export. On completion the foreground service stops and a dismissible **Export ready** notification is posted: `Saved <filename> (<size>) — tap to share`, with a **Share** action; tapping either opens the app's share sheet.
- **Offline HTML viewer:** saved `.html` exports open in the default browser / chooser with `com.android.htmlviewer` excluded, so they render in a real browser; the page carries `<title><Name> - Bob 3D</title>`, the actual model/project name (never `scene.pipe`), and the `<noscript>` message `JavaScript is required to view this 3D model. Open this file in a browser like Chrome, Brave, or Firefox.`
- **MP4 details:** the server renders Y4M frames; the Android bridge transcodes them to H.264 `video/avc` with `MediaCodec` (flexible YUV420 input with plane row/pixel stride handling, VBR at ~0.10 bits/pixel/frame clamped 200 kbps–6 Mbps, 1 s keyframe interval) and `MediaMuxer`, on a background thread with progress via `window.__mp4Progress`. The encoder drains all available output buffers while feeding input, queues EOS on the final input buffer, waits for output EOS before stopping, and only starts the muxer/writes samples after `INFO_OUTPUT_FORMAT_CHANGED`; PTS is strictly monotonic. Codec and muxer are always released in `finally`; clear `MP4 phase=encode ...` diagnostics are logged. A partial wake lock (`WAKE_LOCK`) is held during long exports. Plain desktop browsers have no bridge encoder, so MP4 export there asks you to export Y4M instead.

### Settings (gear button)

The gear button opens the Settings page, in this order:

1. **Viewer default** — choose whether the Render button uses *This view (what the screen shows)* or the *Script camera* (persisted).
2. **Storage** — shows the active location (`App storage · Downloads/Bob3D` or `Folder · <name>`), **Change folder** (`ACTION_OPEN_DOCUMENT_TREE` with a persistent read/write grant and an optional **Copy existing files** checkbox), **Use app storage**, and a note that projects, chats and exports live in the chosen location while API keys stay private in internal storage.
3. **Chat & Export** — `Enter key sends message` (**OFF** by default), `Ask before exporting with warnings` (**ON** by default), `Background rendering` (**OFF** by default), and the editable **Model name** used for exports and the offline viewer.
4. **Saved files** — lists the files in the active export location with sizes; each row has **Share** (Android share sheet) and **Delete**, plus Refresh and Clear all.
5. **MCP Server** — a collapsible card, **collapsed and OFF by default** (`Stopped`): agent access switch, URL, Copy URL, Copy config JSON, New token, Hide token.

The **Agent Tools** and **Advanced · Termux** sections were removed, as were About & Licenses and haptic feedback (0.2.0).

#### Storage: app storage or a SAF folder

- **First launch:** a modal asks `Where should Bob store your files?` with **App storage (Recommended)** (private app folder; exports in `Downloads/Bob3D`) and **Choose folder (Internal / SD card)** (`ACTION_OPEN_DOCUMENT_TREE` + `takePersistableUriPermission`), plus the footer `API keys stay private in internal app storage for security.`
- **What moves:** `.pipe` projects, `chats.json`, and exports live in the chosen location. **Keys and the MCP token always stay in private internal storage.**
- **Fallback:** if the chosen folder is unmounted or its permission is revoked, Bob falls back to app storage automatically with an amber banner explaining why — no crash and no loss of editor code; saved files remain reachable through app storage or once the folder returns.
- Changing folders can optionally copy existing chats/projects/exports to the new folder.

#### MCP foreground service

The MCP card's own section below covers the `BobMcpService` foreground notification; on Android 13+ `POST_NOTIFICATIONS` is requested when MCP or Background rendering first needs it, and the service is only started after the permission result arrives (so the first-time toggle never races `startForegroundService`).

Bob runs a local **Streamable HTTP MCP server** bound to `127.0.0.1` on a random free port for the current launch:

```text
http://127.0.0.1:<random-port>/mcp?k=<session-token>
```

- **MCP foreground service:** toggling MCP ON starts `BobMcpService` as an Android foreground service (`NotificationChannel` `bob_mcp`, `Notification.Builder`; `foregroundServiceType="dataSync"`) with a persistent notification `Bob 3D MCP server — Running on 127.0.0.1:<port>` and a **Stop** action. Android 13+ requests `POST_NOTIFICATIONS` when enabling. The bound port and token stay stable while it runs (until stopped or New token); toggling OFF or the notification Stop action stops the service and syncs the UI toggle/server state (`503` when off). UI-requested stops are silent so rapid off→on toggles don't race; notification/system stops disable MCP on the server. If the Activity goes away while the service runs, the embedded server process and stable port/token are kept for the next launch.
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

Measured with upstream Bob 1.4 on this repository's demo scene (4-thread WSL2 desktop):

- **Parts:** 11 part records reported by `bob eval`; all watertight (`WT=ok`)
- **Faces:** 11,032 total
- **Overall bounding box:** 3.30 × 3.30 × 1.825 m (≈ 3.3 × 3.3 × 1.83 m)
- **Materials:** `gunmetal`, `copper`, `plasma` (cyan core), `amber`, `terracotta`
- **Lighting:** 3 area lights
- **Build time:** about 200 ms warm (0.8 s including a fresh process/WSL start)
- **Live preview path trace:** 2.9–4.9 s at 560×404 (`--preview`, 8 spp) on the same desktop
- **Full script render:** 6.6 s at 720×520, 24 spp (trace 6.17 s + denoise 0.39 s) on the same desktop

Render time scales with resolution, samples, and the phone's CPU/thermal state; timing on a physical phone will vary.

## Verification status (v0.4.0)

### Automated suites

- **Host E2E:** 22/22 passed (`tests/test_server_e2e.py` against a host build with isolated HOME). Includes: auth/cross-origin, HTML layout (new Settings order, Storage card, composer, history drawer, model picker, warning dialog, tooltip data), `/view` `<noscript>` + viewer tooltips, MCP, `/export` GLB/STL/OBJ/3MF/PNG/GIF/Y4M (warnings amber and non-blocking, `X-Bob-Warnings` header), settings defaults/round-trip (`enterKeySends` false, `askExportWarnings` true, `backgroundRender` false, `modelName` sanitizing), model name → `.pipe` state + standalone HTML (`<title>Rocket 9 - Bob 3D</title>`, saved state name, `Save <Name>.glb`, `<noscript>`), multi-frame progress `·` separator, Bob 1.4 `drop()` GLB clip + `spec drop`.
- **Android emulator E2E:** 22/22 passed against the server embedded in the **release x86_64 APK** on Android 15 (API 35, clean `pm clear`; render at `t = 0.25 s` in 1.6 s).
- **Artifact tests:** 4/4 passed (`tests/test_artifacts.py` — three APK variants with exact ABIs; CLI + server ELF 16 KiB alignment; 0755 uncompressed `libmain.so`; `classes.dex` contains `ChatAgent`, `Storage`, `BobRenderService`, `BobMcpService`, `MainActivity` and the storage/render/voice/attachment bridge hooks; binary manifest declares `RECORD_AUDIO`, `POST_NOTIFICATIONS`, `FOREGROUND_SERVICE_DATA_SYNC`, both services and `text/html` queries).
- **APK signing:** all three APKs verified with `apksigner` against release certificate SHA-256 `650087d30f5c7c91816e25e9a17cfc713bf5eab15bead9413297000dbca36f2d` (`dev.bobdroid.bob`, versionName `0.4.0`, versionCode `4`).
- **Sizes:** arm64-v8a **1,820,192 B**, x86_64 **2,127,389 B**, universal **3,733,091 B**; embedded server binaries arm64 1,590,600 B / x86_64 1,898,720 B. No third-party libraries or AndroidX.

### New-round chat, composer & model picker (mock Gemini + OpenAI servers via `adb reverse`)

- **Gemini model picker:** valid key → `Loaded 4 models` (`gemini-2.0-flash`, `gemini-2.0-flash-lite`, `gemini-2.5-flash`, `gemini-2.5-pro`; `embedding`, `imagen`, `veo`, `tts`, `gemma` filtered), `gemini-2.5-flash` defaulted; invalid key → `Invalid API key (401)` (select hidden); entering a valid key in the field auto-fetched without pressing Fetch; manual model entry stayed editable and picking from the select filled the input; helper `Get a free API key at aistudio.google.com/apikey`.
- **OpenAI model picker:** `Loaded 5 models` sorted (`alpha-model`, `deepseek-chat`, `gpt-4o-mini`, `mock-model`, `zeta-model`); bad key → `Invalid API key (401)`.
- **Gemini turn + verbatim history:** mock returned a thought summary part (`thought: true`) and two function calls carrying `thoughtSignature` (`SIG-EVAL-1`, `SIG-NAME-1`). The follow-up tool request replayed the model content with both signatures and the thought part intact (`sig_echoed: true`, `thought_echoed: true`, `second_history_sigs: [SIG-EVAL-1, SIG-NAME-1]`, 2 parts); the visible answer omitted the thought text.
- **Model name sync:** `set_model_name` → strips `set_model_name · Gem Box`, `ModelName = Gem Box`, export placeholder `Gem Box`, `/state` name `Gem Box.pipe`, server `settings.modelName = Gem Box`.
- **Tool strips + semantic colors:** strips render a status dot and summary (`eval · F=18 WT=ok`, `set_model_name · Gem Box`); warning turn → `eval · F=6 WT=ok · 2 warn` with amber dot, expanded `warning:` lines colored amber (`dl.warn`), clean lines green; top dot turned amber with 2 warnings and editor output showed 2 amber warning lines + 2 green part lines; error state turned the dot red (`error`) with red editor lines; clean build → green dot + green part line.
- **Untruncated provider errors:** Gemini HTTP 400 with a ~900-char message and 11 detail lines → error card `.emsg` contained the whole message through `END-OF-GEMINI-ERROR-BODY` (897 chars), `Full provider response` details contained the full body (974 chars, including `field[11]`), Copy → `Copied`.
- **Attachments:** chips for `photo.jpg` (image), `note.pipe` (text), `clip.mp4` (amber `can't send` chip with the clear note); removable chip (4 → 3); sending `gematt` → assistant `Gemini saw inline images: 1, text file: yes.`; mock received `inlineData` `image/jpeg` (base64) + inline UTF-8 file text + unsupported note; chips cleared, input height reset to 36 px. OpenAI path: `image_url` data URI `data:image/jpeg;base64,…`, inline text for `main.pipe`, unsupported note, reply `Attachments received.`
- **History drawer:** listed saved chats with title/model/time and per-row Delete; opening `build a gemini box` closed the drawer and restored 4 user bubbles, 3 assistant replies, 3 tool strips (eval, set_model_name, eval warn), the error card, the warn script into the Editor (parts `w`/`w2` built), model name and title; New chat saved the chat first (list count unchanged, log cleared, hint shown); deleting a non-active chat removed it from `chats.json` (2 → 1, list 1 row). Cap 20 chats in `ChatAgent`.
- **Voice UI:** `listening` shows the red pulse indicator `Listening…`, hides the mic, shows ■ Stop + ↑ Send; `partial` streamed `hello wor`; `final` set `hello world` and restored the mic; existing draft preserved (`draft more`); ■ click reset the UI; error event showed the notice. Tapping the real mic button on the emulator started listening (`sawVoice: true`); the native path has a 6 s start timeout and `RECORD_AUDIO` runtime request.
- **Enter key:** default OFF (`enterkeyhint="enter"`, Enter not prevented, nothing sent); turning `Enter key sends message` ON persisted `enterKeySends=true`, hint became `send`, Enter was prevented and sent `hello enter` (cleared input); turning OFF restored `enter`.
- **Error banner:** single tap jumped to line 3 (`Ln 3, Col 21`); long-press (~500 ms) copied the full error (`Copied` shown, removed after 1.2 s), the following click was suppressed (no jump), and the next tap jumped again.
- **Tooltips:** anchored pill text/size/position for Run (`Rebuild 3D model from code`), Render (`Ray-traced still of current view`), Fine (`64 spp ray trace; cleaner but slower`), Auto (`Rebuilds 0.7 s after you stop typing`), status pill (`Part count and last build time`), export sheet `Higher = cleaner, slower`, `Quick draw without ray-traced lighting`, `Uncompressed raw video for ffmpeg`, and viewer iframe `Fit the whole model in view`, `Switch camera view / projection`, `Toggle wireframe overlay`, `Inspect or hide individual parts`. Bottom-bar tips appear above, top-bar tips below; width ≤ 220 px, 12 px font, `pointer-events: none`, clamped inside the 10 px margins; hidden on release and outside tap. Contextmenu blocked on chrome controls, allowed in the editor; computed `user-select` is `text` only for editor/console/chat/MCP URL.
- **Storage UI & fallback:** Settings card order `Viewer default`, `Storage`, `Chat & Export`, `Saved files`, `MCP Server` (collapsed, OFF); Agent Tools/Advanced·Termux gone; toggles default OFF/ON/OFF and round-trip; simulated unavailable folder showed the amber banner (`rgb(254, 243, 199)`) `Chosen folder is unavailable (Folder permission was revoked). Using app storage for now — your code is safe.` and reset cleanly.
- **Warnings dialog:** warning script PNG export opened `Export with warnings?` with amber box listing both warnings, Cancel → `Export cancelled.` and no file; Export anyway → `warn-test2.png`, status `Saved to Downloads/Bob3D/warn-test2.png (2.4 KB). · 2 warnings` (`warn` class), toast `Exported with 2 warnings.`; Don't ask again → setting persisted `askExportWarnings=false`, checkbox off, `warn-test3.png` saved; next export with setting OFF showed no dialog, saved `warn-test4.png` immediately with amber status + toast; restored setting ON.
- **HTML export:** default name `Rocket 9.html`, status `Saved to Downloads/Bob3D/Rocket 9.html (87.3 KB).`; opened Chrome directly (no `com.android.htmlviewer`); on-disk page: `<title>Rocket 9 - Bob 3D</title>`, no `scene.pipe`, saved state name `Rocket 9`, `Save` uses `base + '.glb'`, `<noscript>` notice exact match.
- **Background rendering:** with `Background rendering` ON, the 20-frame 160×120 MP4 export showed notification titles `Rendering MP4 (7/20)` … `(20/20)` → `Encoding MP4 (0/20)` … `(12/20)` with `Elapsed … · ETA …` details and an ongoing progress notification; on finish the service stopped (`BobRenderService` gone), the dismissible notification `Export ready` / `Saved bg-test.mp4 (17.4 KB) — tap to share` carried Share; simulating the notification tap opened the Android share sheet; export saved `bg-test.mp4` (17.4 KB). Cancel action (`RENDER_CANCEL` for the active job) during a 60-frame export cancelled it (`Export cancelled.`, no `bg-cancel` file, progress hidden, service stopped, only the earlier `bg-test.mp4` ready notification remained).
- **MCP first-time permission race:** after revoking `POST_NOTIFICATIONS` and relaunching, toggling MCP ON showed the system permission dialog; tapping Allow granted the permission, then `BobMcpService` started (`Bob 3D MCP server` notification, state `Running`, server `mcpEnabled: true`); turning OFF → `Stopped`.

### Storage: SAF folder, copy & fallback (real DocumentsUI + `adb`)

- First-launch modal on a clean install: `Where should Bob store your files?` with `App storage (Recommended)`, `Choose folder (Internal / SD card)`, footer `API keys stay private in internal app storage for security.`; choosing App storage closed it and reported `mode: app, active: app, label: App storage, detail: App storage · Downloads/Bob3D`.
- `Change folder` with `Copy existing files` checked opened `ACTION_OPEN_DOCUMENT_TREE`; navigating to `Download/Bob3D` and confirming the system `ALLOW` dialog set `mode: saf, active: saf, label: Bob3D, detail: Folder · Bob3D, exportsWhere: Bob3D`; UI updated to `Folder · Bob3D` / `Exports live in your chosen folder Bob3D.`; `chats.json`, `scene.pipe.txt` and existing exports were copied into `/sdcard/Download/Bob3D`.
- A PNG export while SAF was active saved `Bob3D/saf-test.png` (present in `/sdcard/Download/Bob3D/saf-test.png`, listed under Saved files).
- **Fallback:** pointing the stored tree at an unpermitted folder and relaunching → `mode: saf, active: app, unavailable: true, reason: Folder permission was revoked`; amber banner shown with the reason, Storage label `App storage`, Editor code intact (38 chars, part `a` built, `state: ok`), chat config preserved, Saved files listed from app storage. **Use app storage** → `mode: app, active: app`, banner hidden, note `Using app storage · exports in Downloads/Bob3D.`

### Main UI checks (`final_checks.py`, clean install on the final debug build)

- **Header/tabs:** `Chat, Editor, 3D, Settings`; default `Chat`; status pill one row and fits; first-launch storage modal verified; selection/contextmenu rules verified; `s5-ui.js` tooltip (Auto) shows `Rebuilds 0.7 s after you stop typing`, hides on release, click suppressed, outside tap hides.
- **Chat first-run:** config visible, `Connect an AI provider`, provider gemini, helper link, Fetch buttons, password key field, `Save & start`, sender/mic/+ buttons, `enterkeyhint=enter`; `getChatConfig()` exposes no key.
- **Settings:** cards `Viewer default`, `Storage`, `Chat & Export`, `Saved files` + collapsible `MCP Server` (collapsed, OFF by default, `Stopped`); order indices `Viewer default → Storage → Chat & Export → Saved files → MCP Server`; removed sections absent; toggle persistence for Enter key (with `enterkeyhint`), Ask-warnings and Background rendering; Storage card values; MCP URL single `k=` token and selectable; Auto and Render-camera round-trip.
- **Previous rounds unchanged (all re-verified):** first Render auto-opens the render panel; Editor → 3D hides the render panel while Wire/Parts persist; second Render opens it again; clip timeline pill (5 unlabeled ticks, SVG prev/play/next, `0.00 / 1.0s`, readout `0.20 / 2.0s` mid-animation render); two-finger twist yaw Δ −0.419 with pitch Δ 0 and no roll; animated → static hides the timeline (`display: none`, single `plate`); export sheet sticky header, new `padding-bottom: 16px`, progress label `nowrap` + `tabular-nums`; default export names use the model name (`bob-model.mp4` 4,538 B, `bob-model.html` 92,105 B / 89.9 KB, `bob-model.png` 2,641 B); Saved files Delete (`Deleted bob-model.png · 2 files · 94.4 KB`) + Clear all; MCP rotation (old 403 / new 200), off 503/Stopped, on 200/Running, masked token.
- **Chat agent end-to-end (mock OpenAI):** eval + render + export strips with Copy (`Copied`), inline PNG preview, `Saved: Downloads/Bob3D/chat-box (4).glb (3.4 KB)` + inline Share, Editor auto-sync, 3D preview handoff; 401/429 error cards with Copy / Provider settings / Retry; Stop cancels slow turn (`Stopped.`, no late reply); New chat clears.
- **Chat efficiency & 429s:** system prompt 4,428 chars with cached core `bob spec`; no `spec` tool call; `Retry-After: 2` countdown 2 → 1 s then success; Gemini `RetryInfo` 25 s strip + Retry skip (0.7 s); Stop during 30 s wait (1 request); persistent 429 → 4 requests then error with Retry; 6-turn cap → 6 strips, 7 requests, `Stopped after 6 tool turns…`.
- **Two-phase MP4 / cancel (`export_check.py`):** labels `Rendering MP4 (1/8) · 0.9s · ETA 6.1s … (8/8)` → `Encoding MP4 (0/8) … (8/8)`, bars `RCP → ECP`, phase guard true, `phase-mp4 (4).mp4` 6,119 B; Cancel during render at `Rendering Y4M (1/40)` → cancelled, no file; Cancel during encode at `Encoding MP4 (1/48)` → `Cancelling MP4 encode…`, cancelled, no MP4; fresh PNG export after cancels succeeds.
- **Release x86_64 APK smoke:** installed over the debug build, launched (`versionCode 4`, `versionName 0.4.0`), page ready, state `ok`, status dot green, Settings cards correct.

### Not exercised in this environment

- **Live Gemini endpoint:** Gemini request/response, `thoughtSignature`/thought replay, `inlineData`, `/v1beta/models` filtering and full error cards were verified against a local Gemini-protocol mock (`mock_llm.py`) via `adb reverse`, not against Google's live endpoint (needs a real API key).
- **Physical-phone confirmation** for v0.4.0 is pending; v0.2.0 was confirmed on a physical ARM64 phone, and v0.3.0/v0.4.0 were tested on the Android 15 x86_64 emulator (API 35).

## Known limitations

- **CPU path tracing and heat.** Previews are fast, but sustained high-spp or high-resolution renders run on the phone's CPU, heat the device, and may throttle under sustained load. MP4 encoding uses the phone's H.264 encoder, so speed and supported frame sizes depend on the device.
- **No LAN/QR sharing.** The HTTP/MCP server is loopback-only by design; the current viewer's "share" path is the standalone HTML viewer export, which is a single offline file.
- **Standalone HTML viewer is a viewer, not an editor.** It embeds the model and its pictures, opens offline, and can save the GLB back out; it does not run Bob or re-render.
- **Physics on a phone.** `drop()` is rigid-body only (no cloth, ropes, hinges, or liquids), simulates up to 1,000 parts, and large piles/domino walls take seconds even on desktop CPUs; script-moved parts do not push falling ones.
- **Texture formats.** GLB/glTF import brings PNG and JPEG pictures (colour, roughness/metal, normal, glow, alpha cutouts); WebP, CMYK JPEG, and low-bit/interlaced PNG maps are skipped with a warning.
- **Advanced PC Bob features are not integrated:** GPU path tracing (`bob-gpu`), fur/weather/subsurface scattering, skeletal animation/rigging UI, and HDRI/physical sky workflows.
- **Build provenance:** the app is built from upstream Bob's Rattle-to-Rust transpiled sources with `rustc` + Android NDK. The Android host Activity pattern is adapted from the community preview Rattle fork `qubitpage/rattle-windows`. Like upstream's Rust-transpiled builds, this build is "unproved" in Rattle's formal-verification sense; upstream runtime checks and bit-exact elementary math are retained.
- **Single project / random MCP port.** Storage holds one active `.pipe` project (`scene.pipe` in app storage or `scene.pipe.txt` in a chosen SAF folder) plus up to 20 chats and the exports; the MCP URL changes on every launch.
- **File management scope.** Saved files lists/manages exports in the active location (app storage `Downloads/Bob3D` via MediaStore, or the chosen SAF folder). If a chosen folder becomes unavailable (unmounted or permission revoked), Bob falls back to app storage with an amber banner until the folder returns or you pick another one.
- **Voice input.** Uses the platform `SpeechRecognizer`; it needs a recognition service on the device (partial results depend on that service), and a start attempt times out after 6 seconds with a clear error if no service responds.
- **Background rendering notifications.** On Android 13+ notifications require `POST_NOTIFICATIONS`; if you decline, the export still runs but progress/done notifications are not shown.
- **Chat providers.** Chat needs network access and a valid provider key. Custom provider URLs must use `https://`; cleartext HTTP is allowed only for `127.0.0.1` by the network security config (used with `adb reverse` in tests). Gemini (including `/v1beta/models`, `thoughtSignature` replay, `inlineData`, `RetryInfo`) is verified against a local protocol mock, not against Google's live endpoint. The model picker lists only models a provider returns for chat; you can always type a model ID manually.
- **Chat tool execution.** Each agent tool call runs the packaged native Bob binary as a child of the app process (the same mechanism the embedded server uses), not by linking engine functions into the JVM; no localhost HTTP or MCP is involved. The chat render image is an external preview in the 3D Render pane until a fresh Render/Again/Finer starts.
- **MCP foreground service.** Toggling MCP off disables `/mcp` (503) and stops the foreground service/notification, but the embedded server that serves the app UI stays running; Android 14+ may time-limit `dataSync` foreground services while backgrounded.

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
- Upstream [Bndrwe/bob](https://github.com/Bndrwe/bob) checked out at commit `59e8bde13b324a676246b1bc1ca6f25852b2ec04`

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

# Package the three v0.4.0 APKs (signed with the persistent keystore)
python3 scripts/build_apk.py --bin arm64-v8a=dist/bob-server-arm64 \
  --out dist/bob-android-arm64-v8a.apk --version 0.4.0 --code 4 \
  --keystore /path/outside/repo/bob-release.keystore --key-alias bob-release
python3 scripts/build_apk.py --bin x86_64=dist/bob-server-x86_64 \
  --out dist/bob-android-x86_64.apk --version 0.4.0 --code 4 \
  --keystore /path/outside/repo/bob-release.keystore --key-alias bob-release
python3 scripts/build_apk.py \
  --bin arm64-v8a=dist/bob-server-arm64 --bin x86_64=dist/bob-server-x86_64 \
  --out dist/bob-android-universal.apk --version 0.4.0 --code 4 \
  --keystore /path/outside/repo/bob-release.keystore --key-alias bob-release

# Verify artifacts
python3 -m unittest discover -s tests -v
```

By default `build_apk.py` signs with a temporary development key that is discarded after packaging. For updates that install over an existing release, pass the persistent release keystore that you keep outside the repository:

```bash
python3 scripts/build_apk.py --bin arm64-v8a=dist/bob-server-arm64 \
  --out dist/bob-android-arm64-v8a.apk --version 0.4.0 --code 4 \
  --keystore /path/outside/repo/bob-release.keystore --key-alias bob-release
```

(Pass the password via `KEYSTORE_PASS` or `--keystore-pass`; never commit the keystore.)

### End-to-end test against a running server

Start `bob serve --port 18420 --dir /tmp/bob-work` (on device or a host build) and run:

```bash
python3 tests/test_server_e2e.py --url http://127.0.0.1:18420 --key <session-token>
```

### Continuous integration

`.github/workflows/android.yml` builds the CLI and server binaries, packages the three v0.4.0 APKs (`arm64-v8a`, `x86_64`, `universal`), runs artifact tests, verifies 16 KiB ELF alignment, writes `SHA256SUMS.txt`, and uploads build artifacts. It pins upstream Bob to commit `59e8bde13b324a676246b1bc1ca6f25852b2ec04`. To sign with a persistent key in CI, configure repository secrets `ANDROID_KEYSTORE_B64` and `ANDROID_KEYSTORE_PASS` (and optionally `vars.ANDROID_KEY_ALIAS`).

## Credits and licenses

- **Upstream engine:** [Bndrwe/bob](https://github.com/Bndrwe/bob) (Bob 1.4, commit `59e8bde13b324a676246b1bc1ca6f25852b2ec04`) — MIT License, Copyright (c) 2026 Andrew. Bob is written in Rattle and translated to Rust for this port using upstream's `tools/metal/compat.py`.
- **Android host Activity pattern:** [qubitpage/rattle-windows](https://github.com/qubitpage/rattle-windows) (`android-kit`) — Apache License 2.0, Copyright 2026 Qubitpage (QUBIT PAGE LIMITED). `android/src/dev/bobdroid/bob/MainActivity.java` is adapted from that kit and retains its SPDX header. The full Apache-2.0 license is in [`LICENSE-APACHE-2.0`](LICENSE-APACHE-2.0), and the fork's notice is in [`NOTICE`](NOTICE). `rattle-windows` is not used as the build toolchain for this project.
- **Rattle:** [anthropics/rattle](https://github.com/anthropics/rattle) by Anthropic PBC (see the notices in [`NOTICE`](NOTICE)). This project is not affiliated with or endorsed by Anthropic.
- **Android port glue, server, UI wrapper, scripts:** MIT License, Copyright (c) 2026 Bob Android Contributors — see [`LICENSE`](LICENSE).

## License

MIT for this port (see [`LICENSE`](LICENSE)); upstream Bob is MIT; `MainActivity.java` and the referenced rattle-windows notices/license are Apache-2.0 (see [`LICENSE-APACHE-2.0`](LICENSE-APACHE-2.0) and [`NOTICE`](NOTICE)).
