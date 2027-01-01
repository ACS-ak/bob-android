# Bob 3D v0.4.0 for Android

Bob 3D is a complete editor, live 3D viewer, built-in AI chat agent, and on-device MCP server for the Bob modelling language and renderer. App version **0.4.0** (versionCode 4); engine is upstream Bob 1.4 (commit `59e8bde13b324a676246b1bc1ca6f25852b2ec04`). No third-party libraries or AndroidX: platform APIs and plain HTML/CSS/JS only.

## Highlights

### 1. Chat composer, voice & attachments

- **Gemini-style composer:** a rounded pill with **+** on the left, an auto-growing input (max height 140 px, reset on send), and mic + send on the right. Send is the arrow button; while a turn runs it becomes **■ Stop**.
- **Attachments (`+` → Photo / Video / File via `ACTION_OPEN_DOCUMENT`):**
  - Photos are downscaled to at most 1600 px JPEG (in-app, `BitmapFactory` + `Bitmap`/`ByteArrayOutputStream`) and attached as `inlineData` to Gemini or `image_url` data URIs to OpenAI-compatible providers.
  - `.pipe`, code and text files are read as UTF-8 (binary detected) and sent inline as text for both providers.
  - Inline size is capped at ~15 MB with a clear error; unsupported binaries (e.g. video) stay as an amber `can't send` chip with a clear note that is also sent to the model.
  - Attachments appear as removable chips above the composer and are echoed in the user bubble; files are not stored inside chat history (only names/kinds/notes survive restore).
- **Voice input:** mic button uses Android `SpeechRecognizer` with `EXTRA_PARTIAL_RESULTS` and requests `RECORD_AUDIO` on first use. A pulsing live indicator shows `Listening…`, partial text streams into the input on top of any draft, **■** stops listening, and **↑** sends. A 6 s start timeout produces a friendly error if no recognition service responds.
- **Enter key:** Settings → Chat & Export → `Enter key sends message` is **OFF by default** (Enter adds a newline; `enterkeyhint="enter"`). When ON, Enter sends, Shift+Enter adds a newline (`enterkeyhint="send"`).

### 2. Model picker

- **Fetch models** next to each Model ID:
  - **Gemini:** `GET https://generativelanguage.googleapis.com/v1beta/models` with `x-goog-api-key`; keeps models whose `supportedGenerationMethods` includes `generateContent`, excludes `embedding`, `imagen`, `veo`, `tts` and non-tool `gemma`, strips the `models/` prefix, and defaults to `gemini-2.5-flash` when present.
  - **OpenAI-compatible:** `GET <base_url>/models` with Bearer auth (base normalized if it already ends with `/chat/completions`), returning sorted `data[].id`.
- Loaded models fill a picker; inline status shows `Loaded N models` (green) or e.g. `Invalid API key (401)` (red); the list hides on error. Manual model-ID entry always works; choosing from the list fills the input.
- Saving or typing a Gemini key auto-fetches when no models are loaded. The Gemini settings card includes the helper hint `Get a free API key at aistudio.google.com/apikey` (link).

### 3. Chat robustness, history & model name

- **Gemini history stays verbatim:** the raw `candidates[0].content` (parts with `thoughtSignature`, thought parts, function calls) is stored on the assistant turn and replayed unchanged for tool follow-ups and later messages. Thought summaries (`thought: true`) stay out of the visible answer.
- **Never-truncated provider errors:** the full provider message is shown in the error card; the complete response body is available under an expandable **Full provider response** `<pre>`; **Copy** copies message + body in full. 401/403, 429 (after retries), timeouts, network and protocol errors all flow through the same card with **Provider settings** and **Retry** where applicable.
- **Semantic colors:**
  - Top status dot: green when clean, **amber** with warnings (including a non-watertight part), **red** on an error.
  - Editor output lines colored per line: green part/rendered lines, amber `warning:`/`WT=NO` lines, red errors.
  - Chat tool strips get a status dot (green / amber / red) plus summary and warning count, e.g. `eval · F=6 WT=ok · 2 warn` or `inspect · N parts checked · 1 warn`; expanded detail lines are colored (warnings starting `warning:` amber, errors red, results green).
- **History drawer:** up to 20 chats persisted in `chats.json` in the active storage (id, title = first prompt, timestamp, UI message snapshot, full provider history, model/provider, `.pipe` snapshot, model name). **History** in the Chat header opens a right-side drawer with title/model/date and a per-row **Delete**. Tapping a row restores the conversation, tool strips, error cards, provider/model, Editor script and 3D build. **New chat** saves a non-empty chat first.
- **Model name everywhere:** new `set_model_name(name)` tool and `eval(name=…)` update the app-wide model name (sanitized, extension stripped, max 60 chars, persisted). It drives export default file names, the `/state` `.pipe` name, and the offline viewer badge/`Save <Name>.glb`. It can also be edited in Settings → Chat & Export.
- Rate-limit handling from the previous round is kept: `Retry-After` + Gemini `RetryInfo.retryDelay` hints (1–120 s, default 20 s, up to 3 automatic waits), amber `Rate limited — retrying in Xs…` strip with **Stop** / **Retry** (Retry skips the remaining wait), 6 tool turns per message, and the cached core `bob spec` (~3.4 KB) pre-injected into the system prompt.

### 4. Editor error banner & tooltips

- **Error banner:** tap jumps to the error line; **long-press (~500 ms)** copies the full error text and briefly shows `Copied` without jumping (the following click is suppressed; the next tap jumps again).
- **Compact anchored tooltip pill:** dark pill, `max-width: 220px`, 12 px text, `pointer-events: none`, centered above bottom-bar controls or below top-bar controls, clamped 10 px from screen edges; hides on release, after ~2.5 s, or on a tap outside. Also implemented inside the 3D viewer iframe for its own toolbar.
- Tooltip texts: `Run` → `Rebuild 3D model from code`; `Render` → `Ray-traced still of current view`; `Fine` → `64 spp ray trace; cleaner but slower`; `Auto` → `Rebuilds 0.7 s after you stop typing`; status pill → `Part count and last build time`; `Frame` → `Fit the whole model in view`; `Camera` → `Switch camera view / projection`; `Wire` → `Toggle wireframe overlay`; `Parts` → `Inspect or hide individual parts`; `Detail (spp)` → `Higher = cleaner, slower`; `Fast (draw, no ray tracing)` → `Quick draw without ray-traced lighting`; `Y4M` → `Uncompressed raw video for ffmpeg`.

### 5. Export sheet, warnings & offline HTML viewer

- **Non-fatal warnings never block exports** (server fix for picture exports: exit code 0 + only `warning:` lines on stderr is a success; warnings are collected from stderr, stdout and the JSON report and sent in the `X-Bob-Warnings` header URL-encoded JSON array, with `Access-Control-Expose-Headers`). Warnings are styled amber, never red.
- **`Ask before exporting with warnings` (Settings → Chat & Export, default ON):** when an export has warnings, a dialog `Export with warnings?` shows an amber warning list, `Don't ask again` checkbox (turns the setting OFF), `Cancel` (aborts the export, nothing saved) and `Export anyway`. With the setting **OFF**, the export proceeds immediately and finishes with an amber status (`… · 2 warnings`) and amber toast (`Exported with 2 warnings.`).
- **Progress label:** single line (`white-space: nowrap`, ellipsis, `font-variant-numeric: tabular-nums`), proper `·` separators (`Rendering MP4 (3/24) · 6.2s · ETA 18.1s`, `Encoding MP4 (3/24)`), Cancel stays on the same row.
- **Sheet layout:** bottom padding 16 px + safe-area inset; `Time (for the still image)` select spans the full grid row (`grid-column: 1 / -1`, `width: 100%`); default file name is the current model name.
- **Two-phase MP4 pipeline** (kept): Phase-1 Y4M render with frame-accurate progress, then Phase-2 device `MediaCodec`/`MediaMuxer` encode on a background thread with job/phase guards, Cancel in both phases, temp cleanup, wake lock, and phase-specific progress labels.
- **Offline HTML viewer:** exported as `<Model name>.html` by default (e.g. `Rocket 9.html`); title `<Name> - Bob 3D`; the embedded viewer state carries the real model/project name (never `scene.pipe`); the viewer badge shows that name and `Save` downloads `<Name>.glb` (extension stripped); a `<noscript>` overlay reads `JavaScript is required to view this 3D model. Open this file in a browser like Chrome, Brave, or Firefox.` Saved `.html` files open via `ACTION_VIEW` chooser with `com.android.htmlviewer` (and any resolved variants) excluded via `EXTRA_EXCLUDE_COMPONENTS`, so they render in a real browser.

### 6. Background rendering & MCP notification race

- **Settings → Chat & Export → `Background rendering`** (OFF by default, persisted in `SharedPreferences` and in server settings). On Android 13+ `POST_NOTIFICATIONS` is requested when needed; the foreground service is started only after the permission result (fixes the first-time MCP toggle race too).
- **`BobRenderService`** (`foregroundServiceType="dataSync"`, `FOREGROUND_SERVICE_IMMEDIATE`):
  - Live progress notification updated about once per second with a progress bar, phase title `Rendering MP4 (X/Y)` → `Encoding MP4 (X/Y)` → `Saving MP4`, detail `Elapsed m:ss · ETA m:ss`, and a **Cancel** action.
  - Cancel broadcasts `RENDER_CANCELLED` to the WebView (`window.__renderCancelled`), which cancels the export through the normal path (server `/export/cancel` or `cancelMp4Encode`), cleaning codec/temp files.
  - On completion the service stops the foreground notification and (on success) posts a dismissible **Export ready** notification: `Saved <filename> (<size>) — tap to share`, with a **Share** action; tapping either opens MainActivity, which shows the Android share sheet for that saved file. Failures post an `Export failed` notification.
  - With background rendering OFF, exports run exactly as before (in-app progress, no export notifications).

### 7. Storage: app storage or a SAF folder

- **First-launch modal** `Where should Bob store your files?` with **App storage (Recommended)** and **Choose folder (Internal / SD card)** (`ACTION_OPEN_DOCUMENT_TREE` + `takePersistableUriPermission`), footer `API keys stay private in internal app storage for security.`
- **What lives where:** `.pipe` projects, `chats.json` and exports live in the chosen location — default app storage (`filesDir`, exports in `Downloads/Bob3D` via MediaStore) or the chosen SAF folder (`DocumentsContract` create/read/write/delete; exports directly there). **API keys (`bob_chat` prefs) and the MCP token remain in private internal storage only.** Storage mode/label/tree are kept in `bob_prefs`.
- **Settings → Storage card:** active label + detail, **Change folder** (with an optional `Copy existing files` checkbox that copies chats/project/exports into the newly chosen folder), **Use app storage**, and a note about the storage split.
- **Fallback:** if the chosen folder is unmounted or its persisted permission is revoked, Bob automatically uses app storage, shows an amber banner `Chosen folder is unavailable (<reason>). Using app storage for now — your code is safe.`, keeps the editor code intact, lists exports from app storage, and recovers when the folder returns or the user clicks **Use app storage**.
- **Offline HTML export opening** is handled by the storage layer (`saveFile` → `openHtmlInBrowser` for HTML, share sheet for other formats, with a 350 ms delay so the UI finishes first).

### 8. Settings cleanup

Cards in order: 1) **Viewer default**, 2) **Storage**, 3) **Chat & Export** (`Enter key sends message` OFF, `Ask before exporting with warnings` ON, `Background rendering` OFF, `Model name`), 4) **Saved files** (Share per row, Delete, Refresh, Clear all; files in the active export location), 5) **MCP Server** (collapsible card, collapsed and OFF by default, with its existing foreground-service notification, URL copy, config JSON copy, token rotation/hide). The **Agent Tools** and **Advanced · Termux** sections were removed.

### 9. Chrome & selection rules

- `user-select: none`, `-webkit-user-select: none`, `-webkit-touch-callout: none`, `-webkit-tap-highlight-color: transparent` on the app chrome, and `contextmenu` is blocked outside editable content; `user-select: text` stays only for the Editor, output console, chat log/input and the MCP URL.

## Size & dependency constraint

No third-party libraries or AndroidX were added; new code uses only platform APIs (`HttpURLConnection`, `org.json`, `SharedPreferences`, `SpeechRecognizer`, `RecognizerIntent`, `ACTION_OPEN_DOCUMENT`, `ACTION_OPEN_DOCUMENT_TREE`, `DocumentsContract`, `BitmapFactory`, `Base64`, `Service`, `Notification.Builder`/`NotificationChannel`, `MediaStore`, `MediaCodec`, `MediaMuxer`, plain HTML/CSS/JS). The arm64 APK is **1,824,288 bytes** (1.82 MB); x86_64 **2,131,485 bytes**; universal **3,737,187 bytes**. Embedded server binaries: arm64 1,595,016 bytes, x86_64 1,903,088 bytes.

## Verification (final APK on Android 15 / API 35 x86_64 emulator, clean install)

- **Host E2E:** 22/22 passed (`tests/test_server_e2e.py`, isolated HOME), including new HTML-layout assertions, settings defaults/round-trip, model name → `.pipe` and standalone HTML naming/title/`<noscript>`, non-blocking exporter warnings for GLB/PNG/GIF/HTML (`X-Bob-Warnings`), `·` progress separator, and Bob 1.4 `drop()` physics clip + `spec drop`.
- **Android emulator E2E:** 22/22 passed against the embedded server in the **release x86_64 APK** (clean `pm clear`; render at `t = 0.25 s` in 1.6 s).
- **Artifact tests:** 4/4 passed (`tests/test_artifacts.py`) — three APK variants with exact ABIs, uncompressed 0755 `libmain.so` at 16 KiB alignment, ELF headers, `classes.dex` classes/bridge hooks, binary-manifest permissions/services/queries. All three APKs verified with `apksigner` against release certificate SHA-256 `650087d30f5c7c91816e25e9a17cfc713bf5eab15bead9413297000dbca36f2d`, versionName `0.4.0`, versionCode `4`.
- **New-round device checks (mock Gemini + OpenAI via `adb reverse`):**
  - Gemini picker: `Loaded 4 models` (filtered `gemini-2.0-flash`, `gemini-2.0-flash-lite`, `gemini-2.5-flash` default, `gemini-2.5-pro`), `Invalid API key (401)` on a bad key, auto-fetch on key entry, manual entry + select fill; OpenAI picker: `Loaded 5 models` sorted, 401 on bad key.
  - Gemini turn: thought part + `thoughtSignature`s replayed verbatim on the tool follow-up (`sig_echoed`, `thought_echoed`, both signatures, 2 parts); `set_model_name` synced the model name to `Gem Box` (export placeholder, `/state` `Gem Box.pipe`, server settings).
  - Tool strips: `eval · F=18 WT=ok`, `set_model_name · Gem Box`; warning turn `eval · F=6 WT=ok · 2 warn` with amber dot, amber `warning:` detail lines, amber top dot + 2 amber warning output lines; error dot red; clean dot green.
  - Full provider error: 897-char message through `END-OF-GEMINI-ERROR-BODY` shown untruncated, 974-char full body under `Full provider response` (including `field[11]`), Copy `Copied`.
  - Attachments: image/text/unsupported chips (amber `can't send` + clear note), removal, Gemini `inlineData` + inline text + note received (`Gemini saw inline images: 1, text file: yes.`), OpenAI `image_url` data URI + inline text + note.
  - History drawer: saved chats listed with Delete; restoring one rebuilt 4 user bubbles, 3 assistant replies, 3 tool strips, the error card, the script into Editor (parts `w`/`w2`), model name and title; New chat saved first; Delete removed a chat from `chats.json` (2 → 1).
  - Voice UI: listening indicator `Listening…`, partial `hello wor`, final `hello world`, draft preserved (`draft more`), ■ stop, error notice; real mic click started listening.
  - Enter key: OFF default (no send, hint `enter`); ON persists `enterKeySends`, hint `send`, Enter sends and clears; OFF restores.
  - Error banner: tap jumps to line 3 (`Ln 3, Col 21`); 500 ms long-press copies (`Copied`, auto-hides), suppresses the click, next tap jumps.
  - Tooltips: all listed texts verified, pill above bottom-bar / below top-bar, `max-width 220px`, 12 px, `pointer-events: none`, clamped, hidden on release / outside tap; viewer iframe tooltips inside the 3D frame; contextmenu blocked on chrome and allowed in the editor; selection rules computed.
  - Settings/Storage: 5-section order, removed sections absent, toggles default OFF/ON/OFF and round-trip; Storage card values; simulated fallback banner amber `rgb(254, 243, 199)` with reason and clean reset.
  - Warnings: `Export with warnings?` dialog with amber warning list, Cancel → `Export cancelled.` no file; Export anyway → `warn-test2.png`, status `… · 2 warnings` (`warn` class) + toast `Exported with 2 warnings.`; Don't ask again → setting false, `warn-test3.png`; OFF → no dialog, `warn-test4.png` immediately with amber status + toast.
  - HTML export: `Rocket 9.html` (87.3 KB saved, 89,359 B on disk) opened in Chrome (no `com.android.htmlviewer`), on-disk page had `<title>Rocket 9 - Bob 3D</title>`, state name `Rocket 9`, no `scene.pipe`, `Save` `base + '.glb'`, exact `<noscript>` notice.
  - Background rendering: notifications `Rendering MP4 (7/20)` … `(20/20)` → `Encoding MP4 (0/20)` … `(12/20)` with `Elapsed … · ETA …`, `Export ready` / `Saved bg-test.mp4 (17.4 KB) — tap to share`, Share action, simulated tap opened the share sheet; service stopped after finish; `RENDER_CANCEL` during a 60-frame export cancelled it (`Export cancelled.`, no file, progress hidden, service stopped).
  - MCP first-time race: after revoking `POST_NOTIFICATIONS` and relaunching, toggling MCP ON showed the permission dialog; Allow → service started with notification, state `Running`, server `mcpEnabled: true`; OFF → `Stopped`.
- **Storage SAF checks (real DocumentsUI):** first-launch modal text and App-storage choice; `Change folder` + `Copy existing files` → `Download/Bob3D` → system Allow → `mode: saf, active: saf, label: Bob3D, detail: Folder · Bob3D`; `chats.json`, `scene.pipe.txt` and exports copied into `/sdcard/Download/Bob3D`; PNG export saved `Bob3D/saf-test.png`; simulated revoked tree → `mode: saf, active: app, unavailable: true, reason: Folder permission was revoked`, amber banner `Chosen folder is unavailable (Folder permission was revoked). Using app storage for now — your code is safe.`, editor code intact (38 chars, part `a`, `state: ok`), Saved files from app storage; **Use app storage** → `mode: app, active: app`, banner hidden.
- **Main UI regression (`final_checks.py`, clean install):** header/tabs/status pill; first-launch modal; selection/contextmenu; chat first-run; settings order/toggles; first Render queueing + render panel auto-open; Wire/Parts persistence; timeline pill/readout; two-finger twist (yaw Δ −0.419, pitch Δ 0, no roll); mid-animation render at `0.20 / 2.0s`; animated → static hides timeline; export sheet sticky header, 16 px bottom padding, `nowrap` + `tabular-nums` progress label, tooltips; exports `bob-model.mp4` (4,538 B) / `bob-model.html` (92,105 B) / `bob-model.png` (2,641 B); Saved files Delete + Clear all; MCP rotation (old 403 / new 200), off 503/Stopped, on 200/Running, masked token.
- **Chat regression:** mock OpenAI turn (eval + render + export strips, inline preview, Share, Editor/3D auto-sync, 401/429 cards, Stop, New chat); 429 auto-retry (Retry-After 2 → 1 s, Gemini RetryInfo 25 s + Retry skip, Stop during wait, persistent 429 after 4 requests, 6-turn cap with 6 strips / 7 requests).
- **Two-phase MP4 / cancel (`export_check.py`):** `Rendering MP4 (1/8) · 0.9s · ETA 6.1s … (8/8)` → `Encoding MP4 (0/8) … (8/8)`, bars `RCP → ECP`, phase guard true, `phase-mp4 (4).mp4` 6,119 B; Cancel during render and during encode both produce `Export cancelled.`, hide progress, re-enable buttons, leave no file; a fresh PNG export afterwards succeeds.
- **Release x86_64 APK smoke:** installed over the debug build with the same release key, launched (`versionCode 4`, `versionName 0.4.0`), page ready, state `ok`, green status dot, Settings cards correct.
- **Not live-tested:** Google's Gemini endpoint (verified against a local protocol mock), and physical-phone confirmation for v0.4.0 (v0.2.0 was confirmed on a physical ARM64 phone; v0.3.0/v0.4.0 were tested on the Android 15 x86_64 emulator).
