# Bob 3D v0.4.0 for Android

Bob 3D is a complete code-first 3D editor, live 3D viewer, built-in AI chat agent and on-device MCP server for the Bob modelling language and renderer. App version **0.4.0** (versionCode 4); engine is upstream Bob 1.4 (commit `59e8bde13b324a676246b1bc1ca6f25852b2ec04`). No AndroidX, Kotlin, third-party SDKs, ffmpeg or Termux: Android platform APIs and plain HTML/CSS/JS only.

## Which file should I download?

| File | Best for | Size | SHA-256 |
|---|---|---|---|
| **`bob-android-arm64-v8a.apk`** | **Phones (64-bit ARM). Installs directly over v0.2.0** (same signing key, versionCode 4). | **1,750,560 bytes (1.67 MB)** | `a92ea9a9434590f16a969ab2855a640525204640a94452961e2973dd1dfb879e` |
| `bob-android-x86_64.apk` | 64-bit x86 emulators and devices | 2,057,757 bytes (1.96 MB) | `91d943f67d4562212e30c84906e7b7e139671816e66eab7ee1c0d4a850d4afc3` |
| `bob-android-universal.apk` | ARM64 + x86_64 in one file | 3,663,459 bytes (3.49 MB) | `3fbfa88e9e9f889b09f14fc4b137a174ebfdc9f07e10d976c60fd7166abfe5e6` |

All three APKs are signed with the persistent release certificate (SHA-256 `650087d30f5c7c91816e25e9a17cfc713bf5eab15bead9413297000dbca36f2d`). Checksums are also in `SHA256SUMS.txt` and `dist/SHA256SUMS.txt`. Embedded server binaries: `bob-server-arm64` 1,601,928 bytes (`f723e3c82ae8c439f6ff7e4f34a3c522ab57f76d5e4b7a3f0f70ad2f4f169edf`), `bob-server-x86_64` 1,910,016 bytes (`a374b23d2ba1f5d798ead0d99bb92e272d1b6859e527482342485fc9a4f72198`).

Install on Android 10+ with `adb install -r bob-android-arm64-v8a.apk`, or copy the APK to the phone and tap it.

## Highlights

### 1. Chat: composer, voice, attachments and model picker

- **Gemini-style composer:** rounded pill with **+** (Photo / Video / File via the system document picker), an auto-growing input (max 140 px, reset on send), voice mic, and send (up/down arrow) that turns into **Stop** during a turn.
- **Attachments:** photos are downscaled to JPEG (max 1600 px) and sent as Gemini `inlineData` or OpenAI `image_url` data URIs; `.pipe`, code and text files are sent inline as UTF-8; videos up to 15 MB are sent to Gemini as `inlineData`. OpenAI-compatible providers and oversized files show one transient toast, with no stuck chip and no duplicate chat bubbles. Unsupported binaries stay as a removable amber chip with a note.
- **Continuous voice dictation:** uses Android `SpeechRecognizer` with partial results and 5-second silence thresholds. It restarts automatically after results, no-match or speech-timeout events until Stop, Send or `onPause`; keeps the transcript across restarts without duplicating words; never calls `.focus()` (the keyboard never pops up); and keeps Send enabled whenever partial or committed voice text exists.
- **Model picker:** **Fetch models** lists chat-capable Gemini models (`/v1beta/models`, filtered; excludes embedding, imagen, veo, tts and non-tool gemma; prefers `gemini-helium`, the default model) or OpenAI-compatible models (`/models`, sorted). Inline status shows `Loaded N models` or `Invalid API key (401)`. Keys auto-fetch when entered; manual model IDs always work.
- **Markdown replies:** assistant bubbles escape HTML first, then render `**bold**`, `*italic*`, `` `inline code` `` and bullet lists.
- **Tool strips:** each call has a status dot and warning count. Expanding a strip pins warnings/errors at the top above the script; **Copy** copies only warnings/errors when present (full detail when clean).
- **History drawer with per-chat state:** up to 20 chats in `chats.json` with render thumbnails in `chat_thumbs/` (app storage or SAF folder). Each chat stores its own `.pipe` script, model name and render thumbnail. Tapping a saved chat immediately loads its conversation, restores its script into the Editor, syncs its model name, rebuilds its 3D model and shows its last render thumbnail; the outgoing chat's latest Editor script and model name are saved first. Chats without a script reset the Editor, 3D view and model name cleanly. Delete removes the chat and its thumbnail without switching to it. **New chat** saves the current chat and starts with a fresh, empty Editor, 3D view and default model name.
- **New chat and efficiency:** new chats no longer attach the previous editor script, the prompt discourages tools for greetings, identical `(tool, canonical_args)` calls in one turn are short-circuited as cached, and all tool calls from one model reply are sent back together in one follow-up request.
- **Model name everywhere:** `set_model_name` or `eval(name=...)` updates the model name used by export file names, the `.pipe` name, the offline viewer badge and `Save <name>.glb`.
- **Robustness:** untruncated provider errors with an expandable full response body and full Copy, Gemini `thoughtSignature` and thought parts replayed verbatim, and 429 retry handling honouring `Retry-After` and Gemini `RetryInfo.retryDelay`.

### 2. Phone UI polish

- **First-launch storage modal:** full-screen opaque dark backdrop (`#0d0f12`, `z-index 9999`) with a compact content-sized card, `App storage (Recommended)` and `Choose custom folder`, plus the security footer. No "SD card" wording anywhere.
- **Provider panel:** opens over the chat pane with a translucent dark scrim (`rgba(13, 15, 18, 0.78)`), the chat and bottom composer visible and dimmed underneath. The form card is scrollable and `Save & start` is always reachable and clickable (even on short viewports); the composer is no longer layered above it.
- **Symmetric top bar:** the four nav buttons and the status pill share a 36 px height with compact padding. `1 p · 82 ms` and longer states (including `· anim`) fit without truncation at 360 px on every tab.
- **Editor:** fixed-width gutter aligned with code lines, horizontal scrolling contained inside the editor so the bottom Run / Render / Export bar never moves, coloured output lines, tap-to-jump error banner with long-press copy, and anchored tooltips.
- **Chat sub-header** shows the model name only (no `Chat · ` prefix).
- **Settings order:** 1) Viewer default, 2) Storage, 3) Chat & Export (`Enter key sends message` off, `Ask before exporting with warnings` on, `Background rendering` off), 4) Saved files, 5) MCP Server (collapsed, off). The old Agent Tools and Advanced sections are gone.

### 3. Exports, offline HTML viewer and background rendering

- **Local exports:** GLB, STL, OBJ, 3MF, PNG, GIF, MP4, Y4M, plus a single-file offline HTML viewer.
- **On-device MP4:** two-phase pipeline (Bob renders Y4M frames, then `MediaCodec` + `MediaMuxer` encode H.264). Frame-accurate progress, Cancel during render or encode, temp cleanup, and phase guards so stale updates never overwrite newer progress.
- **Non-fatal warnings never block exports:** warnings are returned in `X-Bob-Warnings`. With `Ask before exporting with warnings` on, a dialog lists the warnings with `Don't ask again` / `Cancel` / `Export anyway`; when off, export completes immediately with an amber status and toast.
- **Background rendering (opt-in):** `BobRenderService` (`dataSync`, `FOREGROUND_SERVICE_IMMEDIATE`) shows live progress in the notification (`Rendering MP4 (x/y)` → `Encoding MP4 (x/y)` → `Saving MP4`, elapsed/ETA, Cancel) and posts a dismissible **Export ready** notification (`Saved <file> (<size>) — tap to share`) with a Share action. If notification permission is declined or the export finishes while the permission dialog is open, the service is not left running.
- **Offline HTML viewer:** saved as `<Model name>.html`; opens in a real browser chooser with `com.android.htmlviewer` excluded; shows the real model name in the viewer badge, downloads `<sanitized model name>.glb` on Save, and includes a `<noscript>` notice explaining JavaScript is required.

### 4. Storage

- **App storage or SAF folder:** projects, `chats.json`, thumbnails and exports live in app storage (`Downloads/Bob3D` for exports) or a folder chosen via Storage Access Framework with persistent permissions. `Change folder` can copy existing files.
- **Fallback:** if the chosen folder is unmounted or its permission revoked, Bob falls back to app storage with an amber banner, keeps the editor code intact and lists exports from app storage.
- **Secrets stay private:** API keys and the MCP token remain in private internal app storage no matter where files are stored.

## Size and dependency constraint

The arm64 APK is **1,750,560 bytes (1.67 MB)**, about 75 KB smaller than the initial v0.4.0 build thanks to `classes.dex` compression and safe link-time size flags (`--gc-sections`, `--icf=safe`) on the native binaries. Native libraries stay uncompressed and 16 KiB aligned; `resources.arsc` stays uncompressed. No third-party libraries, AndroidX or Kotlin were added.

## Verification

Full results are in [docs/VERIFICATION.md](docs/VERIFICATION.md). Summary for the final artifacts:

- **Artifact tests:** 4/4 passed; `apksigner` confirms the release certificate on all three APKs; versionName `0.4.0`, versionCode `4`.
- **Host end-to-end suite:** 22/22 passed.
- **Emulator end-to-end suite:** 22/22 passed against the release `x86_64` APK on Android 15 (API 35, clean `pm clear`).
- **DOM bounding-box layout verification (release `x86_64` APK, clean install, 360 × 640 CSS viewport):**
  - Storage modal backdrop is fixed, `z-index 9999`, `rgb(13, 15, 18)`, covers the full viewport, and its card is 320 × 258 px (max-width 360 px, height auto); no "SD card" text.
  - Tabs, gear button and status pill are all 36 px tall and top-aligned; the status text fits without truncation on all four tabs for `1 p · 82 ms`, `4 p · 246 ms · anim` and longer states.
  - Provider panel: scrim `rgba(13, 15, 18, 0.78)`, `Save & start` inside the viewport and hit-testing to `#cfg-save`, composer visible and under the scrim; at 360 × 360 px the form scrolls and `Save & start` becomes visible and clickable; a real mouse click on `Save & start` closes the panel, shows the model-only title and leaves the composer usable; reopening and Cancel also restores the composer.
  - Editor: 80 gutter line numbers, matching font/line-height/padding, gutter `scrollWidth == clientWidth` (no clipped numbers), horizontal overflow scrolled to 420 px with the bottom bar, editor, gutter and window rects unchanged; gutter vertical scroll synced; Run / Render / Export and Fine / Auto all visible.
- **Chat, voice and UI regression suites:** Gemini/OpenAI model pickers, thoughtSignature/thought replay, full Gemini error body (897 chars + 974-char detail via `field[11]`), attachments (image, text, video to Gemini `inlineData`, OpenAI `image_url`, oversized/OpenAI video toasts with zero stuck chips or bubbles), Markdown and HTML escaping, tool-strip warning box above `script:` and Copy behaviour, history restore/delete/eviction with thumbnails, continuous voice dictation JS + real-mic keyboard check, Enter-key toggle, error-banner long-press copy, all tooltips, warnings dialog flows, HTML export naming/Chrome launch, background rendering notifications and cancel, MCP permission race, chat 429/retry/cap checks, two-phase MP4/cancel checks and main UI regressions all passed.
- **Not live-tested:** Google's Gemini endpoint (covered with a local Gemini-protocol mock) and confirmation on a physical phone.
