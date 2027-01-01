# Bob 3D v0.3.0 for Android

Bob 3D is a complete editor, live 3D viewer, and on-device MCP server for the Bob modelling language and renderer.

This release updates the native engine from **Bob 1.3.3** (commit `7534cf796d80b7f8e25a39d527825c07d521bb35`) to **Bob 1.4** (commit `59e8bde13b324a676246b1bc1ca6f25852b2ec04`) and brings the relevant 1.4 features into the Android app. App version is **0.3.0** (versionCode 3).

## Bob 1.4 engine changes

### New capabilities
- **Physics with `drop()`:** parts fall, hit, bounce, stack and roll. A still shows them at rest; a film or animated GLB shows the fall. Supports up to 1,000 rigid parts; static parts act as holders (bowls, floors). Upstream examples: `falling_apples.pipe`, `wrecking_ball.pipe`, `dominoes.pipe`. Parameters: `speed=`, `spin=`, `bounce=`, `friction=`, `density=`/`mass=`, `gravity=`, `floor=`.
- **Pictures on models:** PNG and JPEG textures in GLB/glTF files now load, with base colour, roughness/metal, normal and glow maps and `MASK`/`BLEND` alpha modes; PNG alpha cuts holes for camera, light and shadows. `texture=` accepts JPEG too.
- **Flat shapes and UVs:** `plane()` and `sheet()` accept `t=0` (one layer, two-sided, UV 0..1), `flip()` turns faces, `mesh(vertices, faces, uvs)` builds polygons with UVs.
- **Films:** parts that stand still are built once and reused across all frames.
- **Language/spec:** new `drop` topic and other 1.4 additions in `bob spec` (the MCP `spec` text grows from 3,252 to 3,314 characters, returned live from the engine).

### Upstream breaking/internal changes and how the port was adapted
- **New engine modules:** `fall.rt` (physics), `jpeg.rt`, plus rewritten `cli.rt`, `lang.rt`, `render.rt`, `export.rt` and others. Upstream's updated `tools/metal/compat.py` handles the new Rattle-to-Rust translations (CLI argument iterator, kernel UTF-8 check, `fall` SIMD/NaN conversions, `lanes::swizzle_two`, `Unconditional` removal); our build script uses that compat module directly and needed no source override.
- **Host patches:** upstream's `tools/native/build.py` changed its substitutions (`cli::run` start, worker-thread loop `while f(next.fetch_add(...))`, `kernel::text` handling for OS errors). `native.host()`/`native.words()` still apply cleanly to the 1.4 sources; the Android `bob serve` dispatch patch (`mod serve;` + `host::start(dispatch)` in `main.rs`) still matches unchanged. `tools/metal/lanes.rs` now ships `swizzle_two` and `pub(crate)` visibility used by `fall.rs`; it is copied into the build as before.
- **CLI/JSON contract:** checked against the 1.4 Linux binary. `eval --json` remains `{ok, parts, elapsed_ms, written, render, error}`; errors keep the `line N col M: ...` format used for jump-to-error; multi-frame progress still prints `frame k/n`; the `time_prefix` (`t`, `frame`, `frames`, `fps`) mechanism still poses clips and live scripts identically (deterministic clip GLB/PNG hashes unchanged). A new optional `log` array appears in some JSON replies and is safely ignored by the server.
- **Server:** `serve.rs` needed no behavioural changes for 1.4. `SERVER_VERSION` is bumped to `0.3.0`. MCP tools, `/export`, `/render`, `/model.glb?time=`, `/view`, `/settings`, and the Android bridge/MP4 encoder keep working unchanged.
- **Live viewer fork (important feature port):** upstream `bob-live.html` 1.4 adds texture rendering and a keyboard/mobile Fly mode. The Android viewer is a custom fork (timeline redesign, twist-orbit, render snapshot, shell messages), so the **1.4 texture pipeline was ported into the fork**: textured vertex attribute `TEXCOORD_0`, material map/cutoff/alpha handling, `g.picture()` embedded-image blobs, `plain` fallback texture, `picture()` with `createImageBitmap` + sRGB uploads, GPU map binding, depth pre-pass alpha cutouts. Textured GLBs now display their pictures in the live Viewer and in standalone HTML viewer exports (which embed the same GLB). **Fly mode and the desktop render-pane aspect tweak were not ported**; the Android touch camera, timeline, and render-snapshot behaviour are preserved.
- **Upstream MCP (`tools/mcp/bob-mcp.py`)**: not used by the app (the server implements its own MCP endpoint); its protocol/tool changes were reviewed for compatibility.
- **CI/docs:** workflow pins bumped to Bob 1.4 commit `59e8bde13b324a676246b1bc1ca6f25852b2ec04`, app version `0.3.0`, versionCode `3`.
- **Local tooling fix:** `scripts/build_apk.py --debuggable` now inserts `android:debuggable="true"` into the multi-line `<application>` tag correctly (regex instead of exact-string replace).

## Verification (measured)

- **Host E2E:** **19/19** passed (`tests/test_server_e2e.py` against the host server running the upstream Bob 1.4 Linux binary; added test #18: `drop()` physics GLB clip + `spec drop`).
- **Android emulator E2E:** **19/19** passed against the server embedded in the installed x86_64 APK (Android 15 / API 35, clean `pm clear`): default scene built in **470 ms**, GLB 35,776 B; MCP `spec` 3,314 chars; render at `t = 0.25 s` in **4.0 s**; Bob 1.4 `drop()` GLB clip 3,104 B with 1 animation.
- **On-device UI verification** (WebView DevTools protocol, clean install; v0.3.0):
  - Header/tabs `Editor`, `Viewer`, gear `Settings`; no logo; status `1 p · 300 ms` fits (`clientWidth == scrollWidth == 65`, single `·`); Settings cards `MCP Server`, `Viewer default`, `Saved files`; Export sheet only `3D Model`, `Share`, `Image & Video`.
  - First Render after launch: queued (`pendingRender: {fine:false}`) until the lazy viewer loaded, panel opened automatically (`display: flex`, active `viewwrap`), finished in **8.3 s** with a new image.
  - Viewer tab: after viewing a render, Editor → Viewer hides the render panel; Wire (`aria-pressed=true`) and Parts stay remembered across tab switches. Second Render opened the panel automatically (**12.1 s**, new image); Editor → Viewer hides it again.
  - Clip timeline: status `2 p · 111 ms · anim`, no loop button, 5 tick marks with zero text, SVG icons, readout `0.00 / 1.00 s`, clip picker.
  - Twist gesture: yaw changed, pitch delta `0.0`, distance ratio `1.0000`, no `roll` camera field.
  - Mid-animation render: at `0.20s · F7/60`, request `this view, 490 x 560, preview, 0.20 s`, playback stopped, readout stayed `0.20s · F7/60`, finished in **9.5 s** with a new image.
  - Animated → static script: timeline `display: none`, single part `plate`, 88 ms build, no error.
  - Exports at 96×72, 6 frames, 12 fps, fast: **MP4 4,538 B vs raw Y4M 62,302 B**; standalone HTML viewer 89,595 B (87.5 KB displayed); PNG 2,641 B; MP4 has `ftyp mp42`, `moov`, `avc1`.
  - Saved files (Settings): 3 files listed; Delete removed PNG (`Deleted bob-render.png · 2 files · 91.9 KB`); Clear all emptied the store.
  - MCP (Settings): ping `200`; new token rotates (24 hex chars) and URL matches; old token `403`, new `200`; off → `503`/`Stopped`, on → `200`/`Running`; hidden token masked `/mcp?k=•••••` without leaking.
  - **Bob 1.4 texture pipeline in the live viewer:** textured `unwrap()` + `texture="tex.png"` script produced a GLB with one embedded `image/png`; the viewer requested three material maps, decoded/uploaded the picture once (`decodedPictureUploads: 1`), `mapsPerBatch: 3`, `mapKeys: ["0_true"]`, model shown with no error.
- **Artifact tests:** `tests/test_artifacts.py` **4/4** (three APK variants with exact ABIs, CLI + server ELF binaries for both ABIs, 16 KiB alignment, 0755 uncompressed libs).
- **APK signing:** all three APKs verified with `apksigner` against the v0.1.0 release certificate SHA-256 `650087d30f5c7c91816e25e9a17cfc713bf5eab15bead9413297000dbca36f2d`; package `dev.bobdroid.bob`, versionName `0.3.0`, versionCode `3`.

### Physical-phone confirmation

- **v0.3.0:** built and verified on the Android 15 x86_64 emulator; physical-phone confirmation is pending before publishing. The `arm64-v8a` APK is built, signed, and ELF/structure-verified.
- **v0.2.0:** was installed and confirmed working on a physical ARM64 Android phone before publishing.
- Hardware H.264 encoders vary by phone; the emulator run used Android's software encoder through the same `MediaCodec`/`MediaMuxer` path.

## APKs

| APK | Size | SHA-256 |
|---|---|---|
| `bob-android-arm64-v8a.apk` | 1,607,200 bytes (1.61 MB) | `b96899bfd8c74f788fe5b9ad829fcee314e3bd3ab14bbb23e814ca30338a82b7` |
| `bob-android-x86_64.apk` | 1,910,301 bytes (1.91 MB) | `afd5fb81b0ff7f07b65d46dbdc78f70265d4cf7dca0e3e4ed371cca6b247f9f7` |
| `bob-android-universal.apk` | 3,417,699 bytes (3.42 MB) | `313fd708d45766facdc1e5bd34d8a3567b6011cdbaa0502be9f5e22baf129b6b` |

All three are signed with the same persistent release key as `v0.1.0`/`v0.2.0`, so `v0.3.0` installs over `v0.2.0`. Checksums are also attached to the release as `SHA256SUMS.txt` (standard `sha256sum -c` format).

### Rebuilt engine binaries

| Binary | Size |
|---|---|
| `bob-android-arm64` (CLI) | 1,042,320 bytes |
| `bob-android-x86_64` (CLI) | 1,296,528 bytes |
| `bob-server-arm64` | 1,491,832 bytes |
| `bob-server-x86_64` | 1,797,216 bytes |

## Compatibility

- **Android 10+** (API 29+).
- **32-bit APKs are not provided** — only `arm64-v8a`, `x86_64`, and `universal`.
- **Versions:** app/server 0.3.0; Bob engine upstream 1.4 (commit `59e8bde13b324a676246b1bc1ca6f25852b2ec04`).
- **Settings/data:** `$HOME/.bob-android-settings.json` format unchanged; existing workspace `scene.pipe` scripts continue to run under Bob 1.4.

## Known limitations

- **Fly mode** from upstream's desktop viewer 1.4 is not included; the Android touch camera (orbit / pan / pinch / twist) and timeline are unchanged. Upstream's render-pane aspect change is not applied (Android keeps its verified render-snapshot framing).
- **Physics on a phone:** `drop()` is rigid-body only (no cloth, ropes, hinges, or liquids), up to 1,000 parts; large piles/walls take seconds even on desktop CPUs, and phones will be slower.
- **Texture formats:** GLB/glTF brings PNG and JPEG textures; WebP, CMYK JPEG, and low-bit/interlaced PNG maps are skipped with a warning. (WebP etc. handled by Bob itself.)
- **No LAN/QR sharing:** the HTTP/MCP server stays loopback-only; sharing the viewer is done by exporting the standalone HTML file.
- **Standalone HTML viewer is read-only:** embeds the model and its pictures, views offline, can save the GLB; it does not run Bob or re-render.
- **MP4 encoding size/speed depend on the device encoder;** the emulator used Android's software encoder.
- **Saved-files manager** covers `Downloads/Bob3D` only.
- **Advanced Bob PC features not integrated:** GPU path tracing (`bob-gpu`), skeletal rigging UI, HDRI/physical sky workflows, `bob-fbx`, `glb_bake.py`.

## Changelog

- **v0.1.0:** Initial release (published Dec 2026).
- **v0.2.0:** Three UI/UX feedback rounds, header redesign with gear Settings page, in-app exports with Android share sheet, on-device H.264 MP4 export, standalone offline HTML viewer export, persistent settings, saved-files manager, redesigned timeline, automatic Render screen, Viewer tab reset behavior, render snapshot fix, animation state fix.
- **v0.3.0:** Bob 1.4 engine update (physics `drop()`, PNG/JPEG textures in GLB/glTF with alpha cutouts, flat shapes/mesh UVs, film static caching, updated MCP spec); upstream compat/host build adaptations; texture pipeline ported to the Android viewer fork; E2E physics test; version 0.3.0 (code 3).
