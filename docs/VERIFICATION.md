# Verification Results (v0.4.0)

This document contains detailed verification results for Bob 3D for Android v0.4.0.

## Test Suites

### 1. Artifact Tests (`tests/test_artifacts.py`)

**4/4 tests passed:**

- `test_arm64_cli_elf`: ARM64 CLI binary - PIE, AArch64, 16 KiB LOAD alignment, linker64
- `test_x86_64_cli_elf`: x86_64 CLI binary - PIE, x86-64, 16 KiB LOAD alignment, linker64
- `test_server_elves`: ARM64 and x86_64 server binaries - same checks
- `test_apk_variants`: Three APK variants with correct ABIs, uncompressed 0755 libmain.so, 16 KiB ELF alignment, required classes in classes.dex, manifest permissions/services/queries

### 2. Host E2E Tests (`tests/test_server_e2e.py`)

**22/22 tests passed** against host build with isolated HOME:

| Test | Description |
|------|-------------|
| 1 | Auth & cross-origin protection (403 without key, wrong key, cross-origin POST) |
| 2 | HTML editor, bob-live.html 3D viewer, /script endpoint |
| 3 | Default scene build + GLB export |
| 4 | MCP initialize (query key), ping (Bearer auth), tools/list |
| 5 | MCP spec (materials topic) |
| 6 | MCP eval (path save, GLB export, incremental edits) |
| 7 | MCP batch eval (2/2 variants exported) |
| 8 | MCP render (preview PNG + base64 image block) |
| 9 | MCP inspect (exported mesh) |
| 10 | Live viewer /script + /render -> /render.png |
| 11 | /export mesh formats GLB/STL/OBJ/3MF |
| 12 | /export PNG/GIF/Y4M |
| 13 | /export standalone HTML viewer |
| 14 | /export rejects bad format, size, multi-frame PNG, invalid scripts |
| 15 | Error line/col for jump-to-error + animation hints + part defs |
| 16 | /settings GET/POST round-trip with validation |
| 17 | Model name -> .pipe state + standalone HTML (title, state name, Save <Name>.glb, noscript) |
| 18 | Non-fatal export warnings: file produced, X-Bob-Warnings header + HTML state |
| 19 | Multi-frame progress uses middle dot separator |
| 20 | MCP enable/disable switch (503 when off) |
| 21 | /mcp/regenerate rotates agent token |
| 22 | Posed /model.glb?time=T + render at current scrub time |
| 23 | Bob 1.4 drop() physics GLB clip + spec drop |

### 3. Android Emulator E2E Tests

**22/22 tests passed** against release x86_64 APK on Android 15 (API 35, clean `pm clear`):

- All host E2E tests reproduced on device
- Render at `t = 0.25 s` in 1.6 s
- Clean install verified

### 4. Mock LLM & Regression Suites

**All passed** (Gemini + OpenAI mock servers via `adb reverse`):

- Gemini model picker: Loaded 4 models (filtered), Invalid API key (401), auto-fetch on key entry, manual entry + select fill
- OpenAI model picker: Loaded 5 models sorted, 401 on bad key
- Gemini turn: Thought part + thoughtSignature replay verbatim on tool follow-up
- Model name sync: set_model_name -> export placeholder, /state name, server settings
- Tool strips: Semantic colors (green/amber/red), warning/error detail lines colored
- Full provider error: 897-char message untruncated, 974-char full body under expandable section
- Attachments: Image/text/unsupported chips, removal, Gemini inlineData + inline text + note received
- History drawer: Saved chats with Delete, restore rebuilds conversation + tool strips + error card
- Voice UI: Listening indicator, partial streaming, final commit, draft preserved, stop/error handling
- Enter key: OFF default (no send), ON persists enterKeySends, hint send, Enter sends and clears
- Error banner: Tap jumps to line, 500ms long-press copies (Copied, auto-hides), click suppressed
- Tooltips: All texts verified, pill positioning, hidden on release/outside tap
- Settings/Storage: 5-section order, toggles default OFF/ON/OFF, round-trip, fallback banner
- Warnings dialog: Amber warning list, Cancel/Export anyway/Don't ask again, toast
- HTML export: Title, state name, Save <Name>.glb, noscript, Chrome chooser
- Background rendering: Notifications with progress, Export ready with Share, service stop, RENDER_CANCEL
- MCP first-time race: Permission dialog -> service start after Allow, OFF -> Stopped

### 5. Storage SAF Checks (real DocumentsUI + adb)

- First-launch modal: Text and choices verified
- Change folder + Copy existing files -> Download/Bob3D -> system ALLOW -> SAF active
- PNG export in SAF saved to chosen folder
- Fallback: Revoked permission -> amber banner, editor code intact, chat config preserved
- Use app storage -> mode: app, banner hidden

### 6. Main UI Regression (`final_checks.py`, clean install)

- Header/tabs/status pill; first-launch modal; selection/contextmenu rules
- Chat first-run: Config visible, Provider panel, Save & start, enterkeyhint=enter
- Settings: 5 cards in correct order, removed sections absent, toggle persistence
- First Render: Queue until viewer ready, panel auto-opens
- Wire/Parts persistence across tab switches
- Timeline pill: 5 unlabeled ticks, SVG prev/play/next, readout
- Two-finger twist: Yaw delta ~0.419, pitch delta 0, no roll
- Mid-animation render at `0.20 / 2.0s`
- Animated -> static hides timeline
- Export sheet: Sticky header, 16px bottom padding, nowrap + tabular-nums progress
- Default export names use model name
- Saved files: Delete + Clear all
- MCP rotation: Old 403 / new 200, off 503/Stopped, on 200/Running, masked token

### 7. Chat Agent Regression (mock OpenAI)

- Eval + render + export strips with Copy, inline preview, Share, Editor/3D auto-sync
- 401/429 error cards with Copy / Provider settings / Retry
- Stop cancels slow turn (Stopped., no late reply)
- New chat clears

### 8. Chat Efficiency & 429s

- System prompt 4,428 chars with cached core bob spec
- No spec tool call
- Retry-After: 2 countdown 2 -> 1 s then success
- Gemini RetryInfo 25 s strip + Retry skip (0.7 s)
- Stop during 30 s wait (1 request)
- Persistent 429 -> 4 requests then error with Retry
- 6-turn cap -> 6 strips, 7 requests, "Stopped after 6 tool turns..."

### 9. Two-Phase MP4 / Cancel (`export_check.py`)

- Labels: Rendering MP4 (1/8) ... (8/8) -> Encoding MP4 (0/8) ... (8/8)
- Bars: RCP -> ECP, phase guard true
- Cancel during render: Export cancelled., no file
- Cancel during encode: Cancelling MP4 encode..., cancelled, no MP4
- Fresh PNG export after cancels succeeds

### 10. Release x86_64 APK Smoke

- Installed over debug build, launched (versionCode 4, versionName 0.4.0)
- Page ready, state ok, green status dot, Settings cards correct

## APK Signing Verification

All three APKs verified with `apksigner` against release certificate:
- SHA-256: `650087d30f5c7c91816e25e9a17cfc713bf5eab15bead9413297000dbca36f2d`
- Package: `dev.bobdroid.bob`
- versionName: `0.4.0`
- versionCode: `4`

## APK Sizes

| APK | Size | SHA-256 |
|-----|------|---------|
| bob-android-arm64-v8a.apk | 1,824,288 bytes | e5c75d9fdba06f1566f2140cbddcea869ecd17ba760a87a40b0878d725403af6 |
| bob-android-x86_64.apk | 2,131,485 bytes | 05419bfb15b78f754a94f6e5979b273700c1a820fc225ca9ba5ffabdc4d48a12 |
| bob-android-universal.apk | 3,737,187 bytes | ebd22f3048652e572da7ab8eba89a23dd44a6d12a550ecc63f19945f38f581a3 |

## ELF Binary Verification

All binaries: PIE (ET_DYN), correct machine (AArch64=183, x86-64=62), 16 KiB LOAD alignment (0x4000), interpreter `/system/bin/linker64`, NEEDED: libc, libm, libdl only.

## Not Exercised in This Environment

- Live Google Gemini endpoint (verified against local protocol mock)
- Physical-phone confirmation for v0.4.0 (v0.2.0 confirmed on physical ARM64 phone; v0.3.0/v0.4.0 tested on Android 15 x86_64 emulator)