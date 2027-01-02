# Changelog

All notable changes to this project are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.0.0/) and the project uses [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.4.0] - 2027-01-02

### Added

- **Chat composer:** Gemini-style rounded pill (`+`, auto-growing input, mic, send/stop), photo/video/file attachments via the system document picker, voice dictation with partial results, and an Enter-key behaviour setting (off by default).
- **Model picker:** Fetch models for Google Gemini (`/v1beta/models`, filtered to chat-capable models, default `gemini-helium`) and OpenAI-compatible providers (`/models`, sorted), with inline status messages, auto-fetch on key entry, and manual model IDs still supported.
- **Chat history:** Up to 20 conversations persisted in `chats.json` with a History drawer, per-chat thumbnails in `chat_thumbs/`, and per-chat `.pipe` script, model name and thumbnail. Tapping a chat loads its conversation and restores its Editor script, model name, 3D model and last render preview (the outgoing chat is saved first); chats without a script reset cleanly; New chat starts fresh; Delete removes the chat and thumbnail without opening it.
- **Markdown in assistant bubbles:** HTML is escaped first, then `**bold**`, `*italic*`, `` `inline code` `` and bullet lists are rendered.
- **Tool strips:** status dot, warning count, warnings/errors pinned above the script in an amber/red box, and Copy that copies only warnings/errors when present (full detail when clean).
- **Model name everywhere:** `set_model_name` / `eval(name=...)` updates the app-wide model name used by exports, `/state`, and the offline HTML viewer badge and `Save <name>.glb` download.
- **Continuous voice dictation:** 5 s silence thresholds, auto-restart on `onResults`, `ERROR_NO_MATCH` and `ERROR_SPEECH_TIMEOUT` until Stop, Send or `onPause`, accumulated transcript without duplicate text, no input focus calls, and Send enabled whenever partial or committed voice text exists.
- **Video attachments:** videos up to 15 MB are sent to Gemini as `inlineData`; OpenAI-compatible providers and oversized files show one transient toast with no stuck chip or duplicate chat bubbles.
- **ChatAgent efficiency:** all tool calls from one model reply are executed together and sent back in one follow-up request; identical `(tool, canonical_args)` calls are short-circuited and reported as cached. New chats do not attach the previous editor script and the system prompt discourages tool use for greetings.
- **Offline HTML viewer:** viewer badge shows the real model name, `Save` uses the sanitized model name, and `<noscript>` explains that JavaScript is required.
- **Editor:** First-launch storage modal, coloured output lines, error banner long-press copy, tooltips, and Settings cleanup (Storage, Chat & Export, Saved files, MCP Server).
- **Exports:** non-fatal warnings never block exports and appear in amber (`X-Bob-Warnings` header) with an optional `Export with warnings?` confirmation; two-phase MP4 pipeline with progress, cancel and background-rendering notifications.
- **Storage:** app storage or a user-chosen SAF folder for projects, `chats.json`, thumbnails and exports (API keys and MCP token stay in private internal storage); fallback banner when the chosen folder is unavailable.

### Changed

- **Provider panel:** overlays the chat pane on a translucent dark scrim (`rgba(13, 15, 18, 0.78)`) with the chat log and bottom composer visible underneath; the form card is scrollable with `Save & start` always reachable and clickable, and the composer is no longer layered above it.
- **First-launch storage modal:** opaque full-screen dark backdrop (`#0d0f12`, `z-index: 9999`) with a compact content-sized card; `Choose custom folder` wording (no "SD card" wording anywhere).
- **Top toolbar:** symmetric 36 px tabs, gear button and status pill with compact padding so `1 p · 82 ms` and longer states never truncate on a 360 px phone width.
- **Chat sub-header** shows the model name only (no `Chat · ` prefix).
- **Editor gutter** remains fixed-width and scroll-synced; horizontal scrolling happens inside the editor without moving the bottom Run / Render / Export bar.
- **Build:** `classes.dex` is deflated in the APK and the native binaries add `--gc-sections` and safe ICF link flags.
- **Default Gemini model:** `gemini-helium` replaces `gemini-2.5-flash` in the provider setup field and placeholder, the auto-fetch model picker default, and the default config constants. Any fetched model or manually typed model ID still works.

### Fixed

- First-launch storage modal could stay permanently visible (backdrop `display: flex`), and the provider panel was hidden by the `hidden` attribute / could be covered by the composition bar.
- Picture exports with non-fatal warnings were reported as errors (HTTP 400) instead of succeeding with warnings.
- New chat sent the previous editor script with the first message and left the previous script/model in the Editor and 3D view; it now saves the outgoing chat, then starts with an empty Editor, clean 3D view, default model name and no editor script attached.
- Tapping a chat in History did not load the chat; rows now open saved chats, restore each chat's own `.pipe` script, model name, 3D model and thumbnail, reset cleanly for chats without a script, and Delete no longer triggers a row switch.
- Thumbnail filenames were never persisted on chat entries and SAF thumbnail paths were invalid; thumbnails now save in `chat_thumbs/` (app storage and SAF folder) and are removed on delete/eviction.
- Warn/error box in expanded tool strips was cleared while rendering the remaining detail; warnings/errors now show at the top above `script:`.
- Voice results could be lost or duplicated across recognizer restarts; dictation now accumulates committed text and stops cleanly on backgrounding.

## [0.2.0] - 2026-12-31

### Added

- Export sheet with three groups and share flow via Android MediaStore.
- Direct MP4 export on device using MediaCodec/MediaMuxer (no ffmpeg).
- Standalone HTML viewer export (offline, CSP `default-src 'none'`).
- Persistent settings and saved-files manager in the Settings page.
- Redesigned timeline with SVG prev/play/next, single readout, no loop button.
- Two-finger twist orbits the view like a horizontal drag.
- Render matches the screen even mid-animation (pauses playback, snapshots camera).
- Animation to normal script transition fix (stale state cleared).
- Header redesign: left-aligned tabs, gear Settings button, no logo.
- First-render queueing for the lazy viewer iframe.
- Viewer tab always opens on the model, render panel hidden.
- MCP Server card with token rotation and copy actions.
- Removed About & Licenses, loop/once toggle, percentage labels and all haptics.

### Changed

- Export options persist across launches.
- Settings page reorganised: MCP Server, Viewer default, Saved files, Agent Tools, Advanced.
- Timeline hides for static models.
- MCP URL uses a single `k=` parameter.

## [0.1.0] - 2026-12-15

### Added

- Initial release: native Android port of Bob 3D (Bob 1.3.3).
- Three-tab UI: Editor, 3D Viewer, MCP.
- On-device MCP server (Streamable HTTP, loopback only).
- Exports and renders through MCP tools (eval, render, inspect, spec).
- GLB/STL/OBJ/3MF export, PNG/GIF/Y4M render.
- Sci-Fi Reactor Core demo scene.
- ARM64 APK only (x86_64 and universal for emulator testing).

---

For detailed verification results, see [docs/VERIFICATION.md](docs/VERIFICATION.md).
