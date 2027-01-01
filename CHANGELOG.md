# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.4.0] - 2027-01-01

### Added
- Chat composer with Gemini-style pill UI (+, mic, send), auto-growing input, voice input with partial results
- Model picker with auto-fetch for Gemini and OpenAI-compatible providers
- Chat history drawer with thumbnails (chat_thumbs/), up to 20 chats persisted
- Lightweight Markdown rendering in assistant bubbles (bold, italic, inline code, bullet lists)
- Tool strips: Copy copies only warnings/errors when present; warnings/errors shown at top
- New chat no longer auto-attaches previous editor script; system prompt reinforced against tool use on greetings
- Video attachments for Gemini (inlineData, up to 15 MB); OpenAI shows toast; no duplicate error bubbles
- Offline HTML viewer badge shows real model name; Save button uses sanitized model name
- Continuous voice dictation: auto-restart on silence/no-match/timeout, Send commits+stops+send
- Provider panel: full-height scrollable with bottom safe-area padding, translucent dark scrim
- Top nav buttons: increased height/tap-target; Chat sub-header shows model name only
- Settings Storage: "Choose custom folder" (no "SD card" wording)
- Storage: SAF folder with chat_thumbs/ for thumbnails; fallback banner
- ChatAgent: multi-tool batching + duplicate short-circuiting in same turn
- Exports: MP4 two-phase with progress, background rendering notifications, wake lock
- Bob 1.4 engine: drop() physics, textures in GLB/HTML, static-part animation caching

### Changed
- Storage modal: full-screen opaque dark backdrop matching app background
- Top nav bar: increased height and tap-target padding (48px min-height)
- Chat sub-header: removed "Chat · " prefix, shows model name only
- Settings -> Storage: "Choose custom folder" (removed "SD card" wording)
- Provider panel: full-height scrollable with bottom safe-area padding, translucent scrim
- Tool strip Copy: copies only warnings/errors when present; warnings/errors at top
- New chat: no auto-attach of previous editor script; reinforced system prompt for greetings
- Video attachments: Gemini inlineData (<=15 MB); OpenAI shows transient toast
- Offline HTML viewer: badge shows real model name; Save downloads sanitized model name
- Continuous voice dictation: no auto-focus; Send button enabled with voice text

### Fixed
- First-launch Storage modal backdrop visibility
- Provider panel clipping Save & start button
- Duplicate error bubbles on video attachment failure
- Chat history thumbnail persistence and cleanup
- ChatAgent multi-tool batching and duplicate short-circuiting

## [0.2.0] - 2026-12-31

### Added
- Export sheet with three groups and share flow via Android MediaStore
- Direct MP4 export on device using MediaCodec/MediaMuxer (no ffmpeg)
- Standalone HTML viewer export (offline, CSP default-src 'none')
- Persistent settings and saved-files manager in Settings page
- Redesigned timeline with SVG prev/play/next, single readout, no loop button
- Two-finger twist orbits view like horizontal drag
- Render matches screen even mid-animation (pauses playback, snapshots camera)
- Animation to normal script transition fix (stale state cleared)
- Header redesign: left-aligned tabs, gear Settings button, no logo
- First-render queueing for lazy viewer iframe
- Viewer tab always opens on model, render panel hidden
- MCP Server card with token rotation and copy actions
- Removed About & Licenses, loop/once toggle, percentage labels, all haptics

### Changed
- Export options persist across launches
- Settings page reorganized: MCP Server, Viewer default, Saved files, Agent Tools, Advanced
- Timeline hides for static models
- MCP URL uses single k= parameter

## [0.1.0] - 2026-12-15

### Added
- Initial release: native Android port of Bob 3D (Bob 1.3.3)
- Three-tab UI: Editor, 3D Viewer, MCP
- On-device MCP server (Streamable HTTP, loopback only)
- Exports and renders through MCP tools (eval, render, inspect, spec)
- GLB/STL/OBJ/3MF export, PNG/GIF/Y4M render
- Sci-Fi Reactor Core demo scene
- ARM64 APK only (x86_64 and universal for emulator testing)

---

For detailed verification results, see [docs/VERIFICATION.md](docs/VERIFICATION.md).