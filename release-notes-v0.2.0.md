# Bob 3D v0.2.0 for Android

Bob 3D is a complete editor, live 3D viewer, and on-device MCP server for the Bob modelling language and renderer.

This release incorporates three rounds of physical-phone feedback and adds in-app export buttons, an on-device H.264 MP4 encoder (no ffmpeg), and a standalone offline HTML viewer export.

## Highlights

### Export & sharing
- **Export sheet** with three groups and a share flow: every file is written to **Downloads/Bob3D** through Android MediaStore and then offered to the Android share sheet.
  - **3D Model:** GLB (keeps animation clips), STL, OBJ, 3MF.
  - **Share:** **HTML viewer** — one self-contained, offline `bob-viewer.html` with the GLB embedded and a strict CSP (`default-src 'none'`).
  - **Image & Video:** PNG (with `Current timeline time` / `Start (t = 0)` / custom seconds), GIF, **MP4**, Y4M.
- **Direct MP4 export on the device:** the server renders raw Y4M frames; `finishExport()` in `MainActivity.java` transcodes them with Android `MediaCodec` (`video/avc`, flexible YUV420 input, VBR at ~0.10 bits/pixel/frame, clamped 200 kbps–6 Mbps, 1 s keyframe interval) and `MediaMuxer` into an H.264 MP4. No ffmpeg. Measured at 96×72, 6 frames, 12 fps: **MP4 4,538 B vs Y4M 62,302 B (13.7× smaller)**; the MP4 contains `ftyp mp42`, `moov`, and `avc1`.
- Optional **filename**, **Replace / Keep both / Cancel** collision dialog, 0–100% progress with phase text, collapsed animation syntax tip.
- Export options persist across launches (`exportSize`, `exportSpp`, `exportFrames`, `exportFps`, `exportFast`, `exportTimeMode`, `renderCamera`).

### Header & editor
- **Left-aligned tabs:** `Editor`, `Viewer`, and a gear **Settings** button. The Bob 3D logo is gone from the header, so the right-aligned status has the full remaining width and numbers are never squeezed or truncated: `N p · ms ms` plus `· anim` for animated scripts (`building…` / `error` replace it while building or on error). No `ok`, no `Parts`.
- **Action bar:** `Run`, `Render`, `Export`, plus **Fine** and **Auto** toggles. Long-press either toggle for a short explanation. Auto (auto-run) persists across launches; Fine is per-session.
- **Render opens the render screen automatically**, including the very first render after launch: the viewer iframe is loaded lazily, and a first Render request is queued until the viewer is ready rather than being lost.
- Line-number gutter + `Ln / Col`, tap-to-jump error banner, resizable output panel with Copy.

### Viewer & timeline
- **The Viewer tab always opens on the model** with the render panel closed, even after a render was viewed. **Parts / Wire / Frame / Camera** choices persist across tab switches; only the render panel is hidden when re-entering the Viewer.
- **Render panel** is opened by a Render request (Editor bar or the viewer's own Render button), shows the path-traced result with Again/Finer and 0–100% progress with phase text.
- **Redesigned timeline:** rounded control card with circular SVG **previous / play-pause / next** buttons, one time readout, and a scrubber with tick marks only — **no percentage labels and no loop button** (playback always loops). Multiple GLB clips get a clip picker; the timeline hides for static models.
- **Two-finger twist orbits the view like a horizontal one-finger drag** (same yaw direction and pixel-arc sensitivity), instead of rolling the camera. Pitch is untouched; pinch zoom and two-finger midpoint pan still work.
- **Render matches the screen even mid-animation:** pressing Render (or Again in the panel) freezes playback, cancels in-flight pose fetches and scrub timers, takes the camera/aspect from the rendered state (not the moving goal), and sends the pose/time **actually shown**. The timeline snaps to that shown pose. Applies to both GLB clips and live `t`/`frame` scripts.
- **Faster renders after animation:** playback and pose polling no longer compete with the render process for CPU.
- **Animation → normal script fix:** switching from an animated script to a plain model stops playback, aborts pose fetches, invalidates pending pose responses, resets time/param state, and hides the timeline; stale poses can no longer overwrite the new model.
- Overlay info collapses to a chip after ~5 s; `Parts (N)` heading; selecting a part focuses it and Editor jumps to its code.

### Settings (gear button)
- **MCP Server card:** on/off switch (off → `503`), live `Running / Stopped` pill, URL shown with exactly one token parameter (`http://127.0.0.1:<port>/mcp?k=<token>`), **Copy URL**, **Copy config JSON**, **New token** (old token immediately rejected with `403`), **Hide token** (masks as `/mcp?k=•••••`). Fixes the duplicated-token URL bug.
- **Viewer default card:** choose whether the Render button uses *This view (what the screen shows)* or the *Script camera* (persisted).
- **Saved files card:** lists `Downloads/Bob3D` with sizes; Refresh, Delete (per file), Clear all; delete/clear confirmation messages survive the refresh.
- **Agent Tools** and **Advanced · Termux** are collapsible and their text is selectable, as is the URL. General UI chrome stays non-selectable.
- **Removed:** the About & Licenses section, loop/once toggle, percentage tick labels, and **all haptic feedback** (JS, Android bridge, settings).

## Physical-phone feedback fixes

### Round 3 (latest)
1. **Header:** replaced the `MCP` tab with a gear Settings button; removed the Bob 3D logo so the status numbers are fully visible.
2. **First Render after opening the app:** the render screen now opens automatically on the Viewer page; the request waits for the lazily loaded viewer instead of being dropped.
3. **Viewer tab:** always opens without the render screen, even after a render has been viewed; Parts/Wire/Frame/Camera selections are still remembered.
4. **Settings page:** Viewer default and Saved files moved from the Export sheet into Settings (alongside MCP Server, Agent Tools, and Advanced · Termux).

### Round 2
1. **Header:** buttons back on the left; removed `ok` (kept the green dot); renamed `parts` → `p`; status right-aligned and shortened.
2. **"Two sets of numbers":** removed the timeline's percentage labels; only one readout remains above the scrubber.
3. **Toggles & gestures:** long-press summaries on Auto/Fine; two-finger twist turns the view (yaw) like one-finger drag instead of rolling it.
4. **MCP URL:** `/mcp?k=<token>` with a single `k=` parameter, in the UI, copied config JSON, and token masking.
5. **Haptics & selection:** all vibration removed; Agent Tools / Advanced · Termux text and MCP URL selectable.
6. **Timeline:** loop button removed, % numbers below the bar removed, prev/play/next redesigned with SVG icons, section restyled as a rounded card.
7. **Mid-animation Render mismatch:** Render snapshots the on-screen camera and shown pose/time, pauses playback, and cancels pending pose requests.
8. **Settings/About cleanup:** the About & Licenses section and haptics were removed; MCP controls and docs, Render camera, and the saved-files manager now live together in the gear Settings page.
9. **Animation-to-normal-script regression & slow renders:** stale animation state is fully cleared and hidden; playback/pose fetches stop during renders.

## New features added from the pipeline

- **Standalone HTML viewer export** (`format: "html"`, `bob-viewer.html`): built server-side from the viewer page, with the raw GLB embedded as JSON (`gz: false`) and CSP `default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob:; base-uri 'none'; form-action 'none'`. The viewer's `openSaved()` accepts both raw and legacy gzip-embedded GLBs.
- **On-device MP4 export** (see above).
- **Settings persistence and saved-files manager** in the Settings page.

## Verification (measured)

- **Host E2E:** **18/18** tests passed (`tests/test_server_e2e.py` against the host build; includes two-k MCP URL guard, gear Settings tab with no MCP tab/logo, Viewer default + Saved files only in Settings, standalone HTML viewer with embedded GLB + CSP, settings key cleanup, MCP token rotation, posed model, render at current time).
- **Android emulator E2E:** **18/18** tests passed against the server embedded in the installed x86_64 APK (Android 15 / API 35, clean `pm clear`; default scene built in 347 ms, render at `t = 0.25 s` in 1.8 s).
- **On-device UI verification** (WebView DevTools protocol; clean install):
  - Tabs `Editor`, `Viewer`, and gear `Settings` (`title`/`aria-label` = Settings); `.brand`/header logo absent; status `1 p · 230 ms` fits completely (`clientWidth == scrollWidth == 65`, single `·`); panes `editorwrap`, `viewwrap`, `settingswrap`; bridge has no `haptic` (keys: `abortExport`, `appendExport`, `beginExport`, `clearExports`, `deleteExport`, `fileExists`, `finishExport`, `listExports`).
  - Settings page cards: `MCP Server`, `Viewer default`, `Saved files`; collapsible `Agent Tools`, `Advanced · Termux`; MCP URL valid with one token; doc text and URL have `user-select: text`; Auto round-trips `false`/`true`; Render camera round-trips `script`/`view`.
  - Long-press on Auto shows the tooltip, does not flip the toggle, hides on outside tap.
  - Export sheet: only `3D Model`, `Share`, `Image & Video`; no `files-list` or camera select inside the sheet; animation-only time controls are hidden (`display: none`) for static scripts.
  - First Render after launch: viewer iframe was not loaded (`viewReady: false`, `pendingRender: {fine: false}`); once loaded, the render panel opened automatically (`#shot` `display: flex`, active tab `viewwrap`), the render completed in 13.7 s and produced a new image.
  - Viewer tab: with the render panel open, Editor → Viewer via the tab sets the panel to `display: none`. Turning Wire on and opening Parts, then switching tabs again, keeps Wire (`aria-pressed=true`) and Parts open while the panel stays closed. A second Render (viewer ready) opens the panel automatically with Parts closed (13.1 s, new image), and another Editor → Viewer switch hides it again.
  - Clip timeline: status `2 p · 97 ms · anim`, render panel closed, no loop button, 5 tick marks with **zero text**, SVG icons on prev/play/next, single readout `0.00 / 1.00 s`, clip picker present.
  - Twist gesture (two synthetic touch points rotated 30° around their midpoint): `yaw` changed, `pitch` delta `0.0`, distance ratio `1.0000`, no `roll` camera field.
  - Live `t`/`frame` script: played to `0.20s · F7/60`; render request was `this view, 490 x 560, preview, 0.20 s`, render panel opened, playback stopped, readout stayed `0.20s · F7/60`, render completed in 8.3 s with a new image.
  - Animated → static script: timeline `display: none`, render panel closed, single part `plate`, 88 ms build, no error.
  - Exports at 96×72, 6 frames, 12 fps, fast: MP4 saved as 4.4 KB (4,538 B) vs raw Y4M 62,302 B; HTML viewer 84.8 KB (86,814 B); PNG 2.6 KB (2,641 B). Settings saved: `exportSize 96x72`, `exportFrames 6`, `exportFps 12`, `exportFast true`.
  - Saved files (Settings): listed three files; Delete removed the PNG (`Deleted bob-render.png · 2 files · 89.2 KB`); Clear all emptied the store (`Cleared all exported files.`).
  - MCP (Settings): initial `/mcp` ping `200`; new token rotates (24 hex chars) and URL matches; old token `403`, new token `200`; off → `503`/`Stopped`, on → `200`/`Running`; hidden token masked as `/mcp?k=•••••` without leaking it.
  - Render camera: saved as `script`, reloaded, Render produced `the script's camera, 560 x 420, preview, 0.00 s` (`view: false`), then restored to `view`.
- **Artifact tests:** `tests/test_artifacts.py` **4/4** (three APK variants with expected ABIs + both ELF server binaries; 16 KiB alignment; 0755 uncompressed libs).
- **APK signing:** all three APKs verified with `apksigner` against the v0.1.0 release certificate SHA-256 `650087d30f5c7c91816e25e9a17cfc713bf5eab15bead9413297000dbca36f2d`; package `dev.bobdroid.bob`, versionName `0.2.0`, versionCode `2`.

Physical-phone confirmation:
- The `arm64-v8a` APK was installed and confirmed working on a physical ARM64 Android phone before publishing `v0.2.0`. The automated E2E and WebView-DevTools suites ran on the Android 15 x86_64 emulator ABI.
- Hardware H.264 encoders vary by phone; the emulator run used Android's software encoder through the same `MediaCodec`/`MediaMuxer` path.

## APKs

| APK | Size | SHA-256 |
|---|---|---|
| `bob-android-arm64-v8a.apk` | 1,566,240 bytes (1.57 MB) | `5667ea65ccf41aecc4fafa43478ac14031aca54d13007f3d666fad5a484d7814` |
| `bob-android-x86_64.apk` | 1,861,149 bytes (1.86 MB) | `24a1a8534402ef8107935d59923fd724466a8ac9abe33bf3249ee32ae43401a7` |
| `bob-android-universal.apk` | 3,319,395 bytes (3.32 MB) | `fc2035069b1a6e929207a3c21f45ed605399d9ce4b99fc35471204de560705c9` |

All three are signed with the same persistent release key as `v0.1.0`, so `v0.2.0` installs over `v0.1.0`. Checksums are also attached to the release as `SHA256SUMS.txt` (standard `sha256sum -c` format).

## Compatibility

- **Android 10+** (API 29+).
- **32-bit APKs are not provided** — only `arm64-v8a`, `x86_64`, and `universal`.
- **Bob server version:** 0.2.0 (app); Bob engine upstream 1.3.3 (commit `7534cf796d80b7f8e25a39d527825c07d521bb35`).

## Known limitations

- **No LAN/QR sharing:** the HTTP/MCP server stays loopback-only; sharing the viewer is done by exporting the standalone HTML file.
- **Standalone HTML viewer is read-only:** it embeds the model, views it offline, and can save the GLB; it does not run Bob or re-render.
- **MP4 encoding size/speed depend on the device encoder;** very large frames or very long clips are limited by available memory and encoder capabilities.
- **Saved-files manager** covers `Downloads/Bob3D` only.
- **CPU path tracing** heats the phone under sustained high-spp/high-resolution renders; previews use 8 spp and Fine uses 64 spp up to 1100 px wide.
- **Advanced Bob PC features not integrated:** GPU path tracing (`bob-gpu`), fur/weather/subsurface, skeletal rigging UI, HDRI/physical sky.
- **Settings file:** persisted server-side at `$HOME/.bob-android-settings.json`; legacy `haptics`/`loop` keys are dropped on save/load.

## Changelog

- **v0.1.0:** Initial release (published Dec 2026).
- **v0.2.0:** Three UI/UX feedback rounds, header redesign with gear Settings page, in-app exports with Android share sheet, on-device H.264 MP4 export, standalone offline HTML viewer export, persistent settings, saved-files manager, redesigned timeline, automatic Render screen (including first run), Viewer tab reset behavior, render snapshot fix, animation state fix.
