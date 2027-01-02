# Verification Results — Bob 3D v0.4.0

Final verification of the v0.4.0 artifacts on Android 15 (API 35) x86_64 emulator and host.

## Final artifacts

| Artifact | Size (bytes) | SHA-256 |
|---|---:|---|
| `bob-android-arm64-v8a.apk` | 1,750,560 | `a92ea9a9434590f16a969ab2855a640525204640a94452961e2973dd1dfb879e` |
| `bob-android-x86_64.apk` | 2,057,757 | `91d943f67d4562212e30c84906e7b7e139671816e66eab7ee1c0d4a850d4afc3` |
| `bob-android-universal.apk` | 3,663,459 | `3fbfa88e9e9f889b09f14fc4b137a174ebfdc9f07e10d976c60fd7166abfe5e6` |
| `bob-server-arm64` | 1,601,928 | `f723e3c82ae8c439f6ff7e4f34a3c522ab57f76d5e4b7a3f0f70ad2f4f169edf` |
| `bob-server-x86_64` | 1,910,016 | `a374b23d2ba1f5d798ead0d99bb92e272d1b6859e527482342485fc9a4f72198` |

APK signing certificate (all three APKs): `CN=Bob 3D for Android, OU=Release, O=Bob Android Contributors, C=US`, SHA-256 `650087d30f5c7c91816e25e9a17cfc713bf5eab15bead9413297000dbca36f2d`; versionName `0.4.0`, versionCode `4`, package `dev.bobdroid.bob`.

## 1. Artifact tests — 4/4 passed

Command: `python3 -m unittest tests.test_artifacts -v`

- `test_arm64_cli_elf`, `test_x86_64_cli_elf`, `test_server_elves`: PIE ELF64, correct machine, 16 KiB LOAD alignment, `/system/bin/linker64`.
- `test_apk_variants`: exact ABIs for arm64-v8a / x86_64 / universal, `libmain.so` stored uncompressed with 0755 mode and 16 KiB alignment, `classes.dex` contains `ChatAgent`, `Storage`, `BobRenderService`, `BobMcpService`, `MainActivity` and the storage/render/voice/attachment bridge hooks, binary manifest declares `RECORD_AUDIO`, `POST_NOTIFICATIONS`, `FOREGROUND_SERVICE_DATA_SYNC`, both services and the `text/html` view query.
- `apksigner verify --print-certs` passed for all three APKs against the release certificate above.

## 2. Host end-to-end suite — 22/22 passed

Command: `python3 run_host_e2e.py` (isolated HOME, desktop `serve-test.exe` rebuilt from `server/serve.rs`, `server/index.html`, `server/bob-live.html`; engine `wsl-bob.exe`).

Covers: auth and cross-origin protection; HTML layout (new Settings order, Storage card, composer, history drawer, model picker, warnings dialog, tooltip data); `/view` `<noscript>` and viewer tooltips; default build; MCP initialize/ping/tools/list/spec/eval/batch/render/inspect; live `/script` and `/render`; `/export` GLB/STL/OBJ/3MF/PNG/GIF/Y4M; standalone HTML viewer (title, saved state name, `<noscript>`); invalid export rejection; error line/col and hints; `/settings` defaults and round-trip (`enterKeySends` false, `askExportWarnings` true, `backgroundRender` false, `modelName` sanitizing); non-fatal warnings for GLB/PNG/GIF/HTML bundled in `X-Bob-Warnings`; multi-frame progress using `·`; MCP on/off; token regeneration; posed `/model.glb?time=` and render at current time; Bob 1.4 `drop()` physics clip and `spec drop`.

## 3. Emulator end-to-end suite — 22/22 passed (release `x86_64` APK)

Clean install (`pm clear`) of `dist/bob-android-x86_64.apk`, Android 15 (API 35), `python3 tests/test_server_e2e.py --url http://127.0.0.1:<port> --key <token>`.

All 22 host tests pass on device; default scene built in 112 ms, render at `t = 0.25 s` in 1.9 s, GLB = 35,776 bytes, HTML viewer export 91,025 bytes, embedded GLB 1,844 bytes.

## 4. Phone UI regressions — DOM bounding-box verification (release `x86_64` APK, clean install)

Viewport 360 × 640 CSS px (720 × 1280 px @ 2x, `wm size 720x1280`, `wm density 320`).

### 4.1 First-launch storage modal

- `#storage-modal`: `open`, `display: flex`, `position: fixed`, `z-index: 9999`, `background: rgb(13, 15, 18)`, `padding: 20px`, rect `0,0,360,640` — covers the full viewport (`coversViewport: true`); element at the header centre is the modal (nothing behind it peeks out or receives touches).
- Inner card: 320 × 258 px (`max-width: 360px`, `height: auto`, compact < 60% of viewport height), 16 px radius.
- Text: title `Where should Bob store your files?`, buttons `App storage (Recommended)` and `Choose custom folder`, footer `API keys stay private in internal app storage for security.`; `/sd card/i` does not match anywhere in the page.
- Real mouse click on `App storage (Recommended)` closes it (`display: none`, `storageMode: app`, `needsChoice: false`).

### 4.2 Symmetric top toolbar and unclipped status pill

- Header height 49 px; `Chat`, `Editor`, `3D`, gear button and `.status-pill` are all exactly 36 px tall and top-aligned at `y = 6`.
- Status text tested on all four tabs (`chatwrap`, `editorwrap`, `viewwrap`, `settingswrap`): `1 p · 82 ms`, `1 p · 601 ms`, `4 p · 246 ms`, `4 p · 246 ms · anim`, `12 p · 1234 ms · anim` — for every case `scrollWidth <= clientWidth` (fits), no ellipsis/truncation, pill inside the viewport (`right <= 360`) and `pill.scrollWidth <= pill.clientWidth`.

### 4.3 Provider panel and bottom chat bar

- First-run (`Connect an AI provider`): `#chat-config` covers `#chatwrap` (y = 49…640) with `background: rgba(13, 15, 18, 0.78)`, `z-index: 60`; chat log and `.chat-composer` (`z-index: 1`) remain visible underneath and hit-testing at the composer returns `chat-config` (the scrim blocks touches).
- Form card: 340 × 468 px, `max-height: 100%`, `overflow-y: auto`; `Save & start` rect within viewport and hit-test returns `cfg-save`.
- Short viewport (360 × 360 via CDP device metrics override): form becomes scrollable (`scrollHeight 468 > clientHeight 291`); after scrolling to the bottom, `Save & start` is fully inside the viewport and hit-tests to `cfg-save`.
- Real mouse click on `Save & start` with an OpenAI-compatible mock config: panel closes (`hidden`, `display: none`), `#chat-title` shows `mock-model` (no `Chat · ` prefix), chat log visible, composer visible and hit-testing to `chat-input`, Save label becomes `Save`.
- Reopening Provider from the header: scrim over the chat, `Save` hit-tests to `cfg-save`, composer under the scrim; Cancel closes the panel and the composer is hit-testable again.

### 4.4 Editor gutter and layout

- 80-line script with long lines: gutter has 80 numbers; computed `line-height`, `font-size`, `font-family` and `padding-top` match the editor exactly; gutter `clientWidth = scrollWidth = 37 px` (no clipped numbers; widest tested number 15.6 px within 31 px content width); editor `wrap="off"`, `scrollWidth 1252 > clientWidth 322`.
- Scrolling editor to `scrollLeft = 420`, `scrollTop = 260`: gutter stays at `scrollLeft = 0`, `gutter.scrollTop = 260` (synced); bottom bar rect, editor rect, gutter rect and window scroll are all unchanged; Run, Render, Export, Fine and Auto are fully inside the viewport.

## 5. Chat, composer and voice regression suites

Gemini-protocol and OpenAI-compatible mock servers were used through `adb reverse tcp:18080 tcp:18080`. Gemini tests that point the app at the local mock use the debug build (same sources, debuggable with the hidden `geminiBase` test hook); OpenAI-compatible mock suites run on the release APK.

### 5.1 Gemini model picker, thoughtSignature replay and error cards (debug APK)

- Model picker: valid key → `Loaded 5 models` (`gemini-2.0-flash`, `gemini-2.0-flash-lite`, `gemini-2.5-flash`, `gemini-2.5-pro`, `gemini-helium`; embedding/imagen/veo/tts/gemma filtered), default `gemini-helium`; selecting `gemini-2.5-pro` and switching back to `gemini-helium` both work; saved config and chat title report `gemini-helium`; invalid key → `Invalid API key (401)`; entering a valid key auto-fetches; manual entry and picker selection both work.
- OpenAI picker: `Loaded 5 models` sorted; bad key → `Invalid API key (401)`.
- Gemini turn: tool strips `eval · F=18 WT=ok` and `set_model_name · Gem Box`; mock received a follow-up request containing both `thoughtSignature` values (`SIG-EVAL-1`, `SIG-NAME-1`) and the thought part; `sig_echoed` and `thought_echoed` both true. Model name synced to `Gem Box`: `BobAndroid.getModelName()`, export placeholder, server `/state` name `Gem Box.pipe`, server `settings.modelName = Gem Box`.
- Warning turn: strip `eval · F=6 WT=ok · 2 warn` with amber dot; expanded detail shows a `.warnbox` first (two `warning:` lines) followed by `script:`; top status dot amber; editor output has two amber warning lines and two green part lines.
- Full Gemini error: HTTP 400 mock message of 897 chars through `END-OF-GEMINI-ERROR-BODY` shown untruncated; `Full provider response` detail 974 chars including `field[11]`; Copy shows `Copied`.

### 5.2 Markdown, greetings and new-chat isolation (debug APK)

- With editor script `a = box(7, 7, 7) | mat("steel")` built first, **New chat** + `Hi` produced 1 mock request, zero tool strips, no `[Current editor script]` in the request, and the server `/script` still contained the box script before and after.
- Assistant DOM: 2 `<strong>`, 1 `<em>`, 2 `<code>`, 1 `<ul>` with 3 `<li>`; the injected `<img src=x onerror=...>` was escaped as text (`img` count 0, `window.__xss` undefined).

### 5.3 Tool batching, dedupe and tool-strip behavior (debug APK)

- One model reply with three calls (`eval` twice with identical arguments in different key order + `set_model_name`) produced three strips: `eval · F=18 WT=ok`, `eval · F=18 WT=ok (cached)`, `set_model_name · Dup Box`; the mock saw exactly 2 requests and the follow-up carried all three tool result IDs (`call_dup_1..3`) in one request. Editor updated once, model name became `Dup Box`.
- Tool-strip Copy: on the warning strip, clipboard captured only the two `warning:` lines (no `script:`/`result:`); on a clean strip (`set_model_name · Dup Box`) it captured the full detail `model name set to Dup Box`.

### 5.4 Attachments (debug APK for Gemini; release APK for OpenAI)

- Gemini: chips for `photo.jpg` (image), `note.pipe` (text), `doc.pdf` (amber `can't send` chip + toast note), removal 4 → 3, then sending `gematt` produced `Gemini saw inline images: 1, text file: yes.`; mock received one `inlineData` `image/jpeg` plus inline text and `unsupported_note`; chips cleared.
- Gemini video: video chip labelled `video`; sending `gemvid` produced `Gemini got the video.`; mock received `inlineData` with `mimeType video/mp4`.
- OpenAI: `image_url` data URI `data:image/jpeg;base64,…`, inline text for `main.pipe` (`Attachments received.`), unsupported note.
- OpenAI video: two attempts → 0 chips, 0 chat bubbles, one toast `Video attachments are only supported with Google Gemini.`
- Oversized error `File is too large to send inline (max 15 MB).` → 0 chips, 0 bubbles, toast shown. Oversized video note → toast only. Unsupported PDF chip → amber chip + toast, removable, no chat bubble.

### 5.5 History and thumbnails

- Saved chats listed with title/model/time and Delete.
- A turn with a render preview saved `chat_chat-<id>.jpg` in `files/chat_thumbs/` (valid JPEG, 96 × 72 px for a 96 × 72 render; 480 px downscale helper used for larger previews); the History row displayed a `data:image/jpeg;base64,...` thumbnail (loaded 96 × 72).
- Deleting the chat removed it from the list and `loadChatThumb` returned `ok: false`; creating 21 chats evicted the oldest and deleted its thumbnail (`thumbAfterEvictionLoads: false`), keeping 20 entries.
- Restoring a saved chat rebuilt user/assistant bubbles, tool strips, error card, script into Editor (parts built) and model name; New chat saved the current chat first; deleting a non-active chat reduced the list.
- **Per-chat History switching (final debug APK, real row clicks):** Chat A (`warnflow`, model `Warn Flow`, parts `w w2`) → **New chat** produced an empty Editor, `bob-model`, empty 3D scene (`92`-byte minimal GLB, 0 parts) and the cleared preview caption → Chat B (`batchdup` + render, model `Dup Box`, part `a`, thumbnail `chat_chat-<id>.jpg`) → edited B's Editor script → tapped Chat A's row in the History drawer: drawer closed, outgoing B script/model saved in `chats.json`, A's `.pipe` script restored into Editor and `/script`, `/settings` and `BobAndroid.getModelName()` returned `Warn Flow`, `/model.glb` returned A's 1,640-byte model, 3D view rebuilt `w2` and preview cleared to `Render the model to see a path traced picture.` → tapped Chat B's row: Editor restored with B's edit (`# edited-in-B`), model `Dup Box`, `/model.glb` 3,456 bytes, 3D rebuilt `a`, preview restored to the JPEG thumbnail with caption `Last render in this chat` → opened a legacy chat with an empty script: Editor empty, `/script` empty, `bob-model`, 0 parts, empty 92-byte GLB and cleared caption → edited A and pressed **New chat**: A's edited script persisted in `chats.json`, new chat clean with no bubbles → deleting non-active Chat B in the drawer removed only B (`chats.json` count updated, drawer stayed open, active new chat, Editor and 3D unchanged); deleting the remaining rows left 0 chats and the clean new chat intact.

### 5.6 Continuous voice dictation

JS UI simulation (debug APK):

- Synthetic session: `listening` → indicator `Listening…`, mic hidden, Stop visible, Send disabled while no transcript. `partial` `hello` → textarea `hello`, Send enabled. `final` `hello world` → textarea `hello world`, voice indicator still active (continuous), Send enabled. Combined partial `hello world how are` → final `hello world how are you`; a repeated identical final left the text unchanged (no duplicate words). `idle` → indicator hidden, mic restored, transcript kept and Send enabled.
- Draft preserved: input `draft` + partial `more` → `draft more`; final `more words` → `draft more words`.
- Stop button ends the session and keeps the transcript (`keep this`), Send remains enabled. Error event hides the indicator, shows a toast and adds no chat bubble.
- No `.focus()` call exists in the voice/chat UI code (the only `.focus()` in the page is `editor.focus()` in jump-to-line).

Real microphone button (emulator SpeechRecognizer):

- Before/after clicking mic the active element stayed `BODY` (never the chat input), the keyboard stayed hidden (`mInputShown=false`), the live indicator appeared (`Starting voice input…` → `Listening…`), mic hidden, Stop visible; tapping Stop hid the indicator and restored the mic. Active element stayed `BODY` after Stop.
- Native invariants (source): `VOICE_SILENCE_MS = 5000L` passed to both silence-length extras; `onPause()` calls `stopVoiceForPause()`; `scheduleVoiceRestart()` is called from `onResults` and from the `ERROR_NO_MATCH` / `ERROR_SPEECH_TIMEOUT` branch; committed results accumulate in `pendingVoiceText` with duplicate/overlap removal (`appendCommittedVoice`, `joinVoice`).

### 5.7 Other chat regressions (release `x86_64` APK)

- Chat sub-header: `mock-model` on configure/restore; first-run setup shows `Connect an AI provider` / `Save & start`; `getChatConfig()` returns no secrets.
- Enter key: off by default (`enterkeyhint="enter"`, Enter not prevented, nothing sent); on → setting persists, `enterkeyhint="send"`, Enter prevented and message sent/cleared; off again restores.
- Error banner: single tap jumps to line 3 (`Ln 3, Col 21`); ~500 ms long-press copies the full error (`Copied` shown, auto-hides, click suppressed); next tap jumps.
- Tooltips: Run, Render, Fine, Auto, status pill, export sheet (spp, Fast, Y4M) and viewer toolbar (Frame, Camera, Wire, Parts) show the expected texts in a clamped anchored pill and hide on release; context menu blocked on chrome and allowed in the editor; selection rules (`user-select`) correct.
- Mock OpenAI end-to-end (`chat_check.py`): eval + render + export strips, inline preview, Editor/3D auto-sync, Share row, 401/429 error cards with Copy/Provider settings/Retry, Stop cancels slow turn, New chat clears.
- 429/limits (`chat_limits_check.py`): system prompt 4,746 chars with cached core spec and no spec tool call; `Retry-After: 2` countdown 2 → 1 s then recovery (2 requests); Gemini `RetryInfo` 25 s strip with Retry skipping in 1.0 s; Stop during 30 s wait leaves 1 request; persistent 429 stops after 4 requests with error + Retry; 6-turn cap → 6 strips, 7 requests, `Stopped after 6 tool turns…`.
- Settings / storage UI: card order `Viewer default`, `Storage`, `Chat & Export`, `Saved files`, `MCP Server` (collapsed, off); removed sections absent; Enter/Ask-warnings/Background-rendering toggles round-trip with `enterkeyhint`; first-launch labels use `Choose custom folder`; simulated revoked folder shows the amber fallback banner `rgb(254, 243, 199)` and resets.

### 5.8 Warnings dialog and offline HTML export

- Warning script PNG export: dialog `Export with warnings?` with the two warnings in the amber box; Cancel → `Export cancelled.` and no file; Export anyway → file saved, status with `· 2 warnings` in `warn` class, toast `Exported with 2 warnings.`; Don't ask again → `askExportWarnings=false` persisted; next export with setting off → no dialog, immediate save, amber status + toast; setting restored to on.
- HTML export with model name `Rocket 9` saved `Rocket 9 (n).html` (87.5 KB), launched Chrome directly (no `com.android.htmlviewer`); page on disk had `<title>Rocket 9 - Bob 3D</title>`, saved state name `Rocket 9`, no `scene.pipe`, `Save` uses the sanitized model name + `.glb`, and the exact `<noscript>` notice.

### 5.9 Background rendering and MCP permission flow

- With Background rendering enabled (debug APK): 20-frame 160 × 120 MP4 export produced notification titles `Rendering MP4 (5%)` → `Rendering MP4 (7/20)` … `(18/20)` → `Encoding MP4 (0/20)` … `(15/20)` → `Export ready`, with `Elapsed … · ETA …` details; `BobRenderService` stopped after completion; the done notification had the Share action. Cancel command for an active 60-frame export produced `Export cancelled.`, no new file, progress hidden and the service stopped.
- MCP notification race (debug APK, clean permission revoke + relaunch): toggling MCP ON showed the system permission dialog; tapping Allow granted `POST_NOTIFICATIONS`, started `BobMcpService` (notification `Bob 3D MCP server`, state `Running`, server `mcpEnabled: true`); toggling OFF → `Stopped`.
- Release APK MCP card: default off → rotate token (old 403 / new 200) → off 503/Stopped → on 200/Running, masked token.

## 6. Main UI regression (`final_checks.py`, clean install of the release `x86_64` APK)

Passed with the new layout:

- Tabs `Chat, Editor, 3D, Settings`; default Chat; status pill fits; first-launch storage modal with `Choose custom folder` and security footer; chat log and composer visible under the first-run provider panel.
- Settings cards and collapsible MCP Server; toggle persistence; Storage card values; tooltips; status dot/selection rules.
- First Render auto-opens the render panel (12.8 s preview); Editor → 3D hides the render panel while Wire/Parts persist; second Render opens it again; clip timeline pill `0.00 / 1.0s` with 5 unlabeled ticks and SVG controls; mid-animation render at `0.20 / 2.0s` matches the shown pose; animated → static hides the timeline and shows `plate`.
- Exports: `bob-model.mp4` 4.4 KB, `bob-model.html` 90.1 KB, `bob-model.png` 2.6 KB; Saved files Delete (`Deleted bob-model.png · 2 files · 94.6 KB`) and Clear all.
- Two-finger twist checked separately at the smaller viewport: yaw changed by −0.335 rad, pitch delta 0, distance ratio 1.0, no roll.
- Export sheet: sticky header, `padding-bottom: 16px`, progress label `white-space: nowrap` + `tabular-nums`, tooltips for spp/Fast/Y4M.

## 7. Two-phase MP4 progress and cancel (`export_check.py`, release `x86_64` APK)

- Normal MP4: labels `Rendering MP4 (1/8) · 0.6s · ETA 4.4s` … `(8/8)` → `Encoding MP4 (0/8)` … `(8/8)`; bar states `RCP` → `ECP`; phase guard true; saved `phase-mp4 (5).mp4` 6.0 KB; progress hidden and all export buttons re-enabled.
- Cancel during render at `Rendering Y4M (1/40)` → `Export cancelled.`, no file added, server export state cancelled.
- Cancel during encode at `Encoding MP4 (1/48)` → `Export cancelled.`, no MP4 saved, service/temp cleaned.
- Fresh PNG export after both cancellations succeeds: `after-cancel (5).png` 2.4 KB.

## 8. Not exercised in this environment

- **Live Google Gemini endpoint:** all Gemini behaviour (model filtering, `thoughtSignature` replay, `inlineData`, full error bodies, rate-limit hints) was verified against a local protocol mock through `adb reverse`.
- **Physical phone:** v0.4.0 has been verified on the Android 15 x86_64 emulator; confirmation on a physical ARM64 phone is still pending.
