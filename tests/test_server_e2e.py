#!/usr/bin/env python3
"""End-to-end integration tests against a running Bob Android HTTP + Streamable HTTP MCP server.

Usage:
    python3 tests/test_server_e2e.py --url http://127.0.0.1:18420 --key <session_key>
"""
from __future__ import annotations

import argparse
import base64
import json
import sys
import time
import urllib.error
import urllib.parse
import urllib.request


def http_req(url: str, method: str = "GET", body: bytes | None = None, headers: dict | None = None):
    req = urllib.request.Request(url, data=body, method=method, headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=60) as resp:
            return resp.status, dict(resp.headers), resp.read()
    except urllib.error.HTTPError as e:
        return e.code, dict(e.headers), e.read()


def mcp_call(base_url: str, key: str, method: str, params: dict | None = None, req_id: int = 1, use_bearer: bool = False):
    payload = {"jsonrpc": "2.0", "id": req_id, "method": method}
    if params is not None:
        payload["params"] = params
    url = f"{base_url}/mcp" if use_bearer else f"{base_url}/mcp?k={key}"
    headers = {"Content-Type": "application/json"}
    if use_bearer:
        headers["Authorization"] = f"Bearer {key}"
    status, _, raw = http_req(url, "POST", json.dumps(payload).encode("utf-8"), headers)
    assert status == 200, f"MCP {method} expected 200, got {status}: {raw!r}"
    return json.loads(raw.decode("utf-8"))


def wait_build(base_url: str, key: str, timeout: float = 30.0) -> dict:
    deadline = time.monotonic() + timeout
    last = {}
    while time.monotonic() < deadline:
        status, _, raw = http_req(f"{base_url}/state?k={key}")
        assert status == 200
        last = json.loads(raw.decode("utf-8"))
        if last.get("status") != "building":
            return last
        time.sleep(0.15)
    raise AssertionError(f"Timed out waiting for build; last state: {last}")


def run_tests(base_url: str, key: str) -> None:
    base_url = base_url.rstrip("/")

    # 1. Security / auth checks
    st, _, _ = http_req(f"{base_url}/state")
    assert st == 403, f"Expected 403 without key, got {st}"
    st, _, _ = http_req(f"{base_url}/state?k=wrong")
    assert st == 403, f"Expected 403 with wrong key, got {st}"
    st, _, _ = http_req(f"{base_url}/mcp?k={key}", "POST", b"{}", {"Origin": "https://evil.example"})
    assert st == 403, f"Expected 403 for cross-origin POST, got {st}"
    print("[PASS] Auth & cross-origin protection")

    # 2. HTML viewer & editor endpoints
    st, hdrs, raw = http_req(f"{base_url}/?k={key}")
    assert st == 200 and b"Bob 3D" in raw and "text/html" in hdrs.get("Content-Type", "")
    assert b"/mcp?k=" in raw and b"url('/mcp') + '?k='" not in raw, "MCP endpoint URL must carry exactly one k= token"
    # 0.3/0.4 layout: Chat | Editor | 3D + gear Settings; Chat is the default tab; settings order
    # Viewer default, Saved files, collapsed MCP Server (off by default), Agent Tools, Advanced.
    assert b'data-tab="chatwrap"' in raw and b'data-tab="editorwrap"' in raw and b'data-tab="viewwrap"' in raw
    assert b'data-tab="settingswrap"' in raw and b'aria-label="Settings"' in raw and b'data-tab="mcpwrap"' not in raw
    assert b'class="pane active" id="chatwrap"' in raw or b'id="chatwrap" class="pane active"' in raw
    assert b'id="mcp-details"' in raw and b'<details class="card mcp-card" id="mcp-details">' in raw  # no open attribute: collapsed
    assert b'id="exp-progress-wrap"' in raw and b'id="exp-prog-render"' in raw and b'id="exp-prog-encode"' in raw and b'id="exp-cancel"' in raw
    assert b'id="exp-duration"' in raw and b'window.__mp4Progress' in raw and b"bob: 'preview'" in raw and b'window.__bobChat' in raw
    assert b'rate_wait' in raw and b'chatRetry' in raw and b'Rate limited' in raw and b'retrying in' in raw
    assert b"__mcpServiceStopped" in raw and b'shareExport' in raw and b'copyText' in raw
    assert b"#gutter" in raw and b"white-space: pre" in raw and b'wrap="off"' in raw
    assert b'class="brand"' not in raw
    assert raw.count(b'id="set-rendcam"') == 1 and raw.count(b'id="files-list"') == 1
    assert raw.count(b'id="exp-rendcam"') == 0 and raw.count(b'id="files-refresh"') == 1
    sheet_part = raw[raw.index(b'id="sheet"'):raw.index(b'id="ask-modal"')]
    assert b"Viewer default" not in sheet_part and b"Saved files" not in sheet_part and b"files-list" not in sheet_part
    settings_part = raw[raw.index(b'id="settingswrap"'):raw.index(b'id="sheet"')]
    assert b"Viewer default" in settings_part and b"Saved files" in settings_part and b"MCP Server" in settings_part
    # v0.4.0 layout: 1 Viewer default, 2 Storage, 3 Chat & Export, 4 Saved files, 5 MCP Server
    assert (settings_part.index(b"Viewer default") < settings_part.index(b"Storage") < settings_part.index(b"Chat &amp; Export")
            < settings_part.index(b"Saved files") < settings_part.index(b"MCP Server")), settings_part[:900]
    assert b"Agent Tools" not in raw and b"Advanced" not in raw and b"Termux" not in raw
    assert b'id="set-enterkey"' in raw and b'id="set-askwarn"' in raw and b'id="set-bgrender"' in raw
    sw = raw[raw.index(b'id="chat-export-card"'):raw.index(b'id="files-where"')]
    assert b'id="set-enterkey"' in sw and b'checked' not in sw.split(b'id="set-enterkey"')[1].split(b'>')[0].split(b'<')[0]
    assert b'id="set-bgrender"' in sw and b'checked' not in sw.split(b'id="set-bgrender"')[1].split(b'>')[0].split(b'<')[0]
    assert b'id="set-askwarn" checked' in sw
    # Storage card + first-launch modal
    assert b'id="storage-label"' in raw and b'id="storage-change"' in raw and b'id="storage-modal"' in raw
    assert b"Where should Bob store your files?" in raw and b"App storage (Recommended)" in raw and b"Choose custom folder" in raw
    assert b"SD card" not in raw and b"sd card" not in raw
    assert b"API keys stay private in internal app storage for security." in raw
    # Storage modal: opaque full-screen backdrop, compact content-sized card, shown only when open
    assert b".modal-backdrop.top {" in raw and b"background: #0d0f12" in raw and b"z-index: 9999" in raw
    assert b".modal-backdrop.top.open { display: flex; }" in raw and b"#storage-modal .modal { width: 100%; max-width: 360px; height: auto;" in raw
    # Provider panel overlays the chat pane with a translucent dark scrim; composer sits underneath and is not clipped
    assert b"rgba(13, 15, 18, 0.78)" in raw and b"#chat-config.open { display: flex; }" in raw
    assert b"cfg.hidden = !chatConfigOpen" in raw and b'id="chat-config" hidden' in raw
    assert b".chat-setup > * { flex: none; }" in raw and b"max-height: 100%; overflow-y: auto" in raw
    # Header: symmetric 36px tabs/gear/status pill
    assert raw.count(b"height: 36px") >= 3
    # Chat features: markdown, top warnings/errors in tool strips, thumbnails, voice dictation
    assert b"function mdFormat" in raw and b"mdEscapeHtml" in raw and b"<strong>$1</strong>" in raw and b"<ul>" in raw
    assert b"splitToolDetail" in raw and b"warnbox" in raw
    assert b"loadChatThumb" in raw and b"saveChatThumb" in raw
    assert b"voiceTranscript" in raw and b"voiceAccept" in raw
    assert b"isNewChat" in raw and b"if (!isNewChat) payload.script = editor.value;" in raw
    # Per-chat History switching: rows open saved chats, outgoing state is saved, Editor/3D/model restore or reset.
    assert b"row.onclick = () => openChatFromHistory(c.id)" in raw and b"e.stopPropagation()" in raw
    assert b"appModel: appModel || chatCfg.appModel" in raw and b"chatApplyModelName" in raw
    assert b"editor.value = typeof c.script === 'string' ? c.script : ''" in raw
    assert b"setViewerPreview(thumbUrl" in raw and b"appModel: appModel || chatCfg.appModel || ''" in raw
    assert b"editor.value = ''; selectedPart = null; renderGutter(); updateCaret();" in raw
    # Default Gemini model is gemini-helium across provider setup and config defaults.
    assert b"gemini-helium" in raw and b"gemini-2.5-flash" not in raw
    # Gemini-style composer, history drawer, model picker
    assert b'class="composer-pill"' in raw and b'id="chat-plus"' in raw and b'id="chat-mic"' in raw and b'id="chat-input"' in raw
    assert b'id="chat-history"' in raw and b'id="history-drawer"' in raw and b'id="hist-list"' in raw
    assert b'id="cfg-gemini-fetch"' in raw and b'id="cfg-openai-fetch"' in raw and b"Loaded " in raw and b"aistudio.google.com/apikey" in raw
    assert b'id="warn-modal"' in raw and b"Export with warnings?" in raw and b"Don't ask again" in raw
    assert b"Export anyway" in raw and b"X-Bob-Warnings" in raw
    # Tooltips
    for tip in (b"64 spp ray trace; cleaner but slower", b"Rebuilds 0.7 s after you stop typing", b"Rebuild 3D model from code",
                b"Ray-traced still of current view", b"Part count and last build time", b"Higher = cleaner, slower",
                b"Quick draw without ray-traced lighting", b"Uncompressed raw video for ffmpeg"):
        assert tip in raw, tip
    assert b"user-select: none" in raw and b"-webkit-touch-callout: none" in raw and b"contextmenu" in raw
    assert b"pointer-events: none" in raw and b"max-width: 220px" in raw
    assert b"set-haptics" not in raw and b"About &amp; Licenses" not in raw
    assert b"bob: 'view'" in raw and b"pendingRender" in raw
    st, hdrs, raw = http_req(f"{base_url}/view?k={key}")
    assert st == 200 and b"model.glb" in raw and "text/html" in hdrs.get("Content-Type", "")
    assert b"<noscript>" in raw and b"JavaScript is required to view this 3D model. Open this file in a browser like Chrome, Brave, or Firefox." in raw
    assert b'id="vtip"' in raw and b'data-tip="Fit the whole model in view"' in raw and b'data-tip="Switch camera view / projection"' in raw
    assert b'data-tip="Toggle wireframe overlay"' in raw and b'data-tip="Inspect or hide individual parts"' in raw
    # Empty scripts / no model: viewer renders an empty scene instead of keeping the previous chat's model.
    assert b"if (r.status === 404)" in raw and b"new ArrayBuffer(0)" in raw and b"shot.clearedId" in raw
    # Clearing a chat without a render also clears the preview caption (no stale note).
    assert b"shot.cleared = true" in raw and b"shot.cleared = false" in raw and b"Render the model to see a path traced picture." in raw
    st, _, raw = http_req(f"{base_url}/script?k={key}")
    assert st == 200 and b"box(" in raw
    print("[PASS] HTML editor, bob-live.html 3D viewer, and /script endpoint")

    # 3. Initial default build + GLB export
    state = wait_build(base_url, key)
    assert state["status"] == "ok", f"Default build failed: {state}"
    assert state["rev"] >= 1 and "plate" in state["parts"], f"Unexpected state: {state}"
    st, hdrs, glb = http_req(f"{base_url}/model.glb?k={key}")
    assert st == 200 and glb[:4] == b"glTF" and len(glb) > 500
    print(f"[PASS] Default scene built in {state.get('ms')} ms, GLB = {len(glb):,} bytes")

    # MCP is off by default now; turn it on for the MCP protocol tests.
    st, _, _ = http_req(f"{base_url}/mcp?k={key}", "POST", b"{}", {"Content-Type": "application/json", "Origin": base_url})
    assert st == 503, f"MCP should be off by default, got {st}"
    st, _, raw = http_req(f"{base_url}/settings?k={key}", "POST", json.dumps({"mcpEnabled": True}).encode(),
                          {"Content-Type": "application/json", "Origin": base_url})
    assert st == 200 and json.loads(raw.decode())["settings"]["mcpEnabled"] is True

    # 4. MCP protocol: initialize, ping, tools/list, server/discover
    init = mcp_call(base_url, key, "initialize", {"protocolVersion": "2025-11-25"}, 1)
    assert init["result"]["serverInfo"]["name"] == "bob"
    assert init["result"]["serverInfo"]["version"] == "0.4.0", init["result"]["serverInfo"]
    ping = mcp_call(base_url, key, "ping", {}, 2, use_bearer=True)
    assert "result" in ping
    tools = mcp_call(base_url, key, "tools/list", {}, 3)
    names = {t["name"] for t in tools["result"]["tools"]}
    assert names == {"spec", "eval", "render", "inspect"}, f"Unexpected tools: {names}"
    print("[PASS] MCP initialize (query key), ping (Bearer auth), tools/list")

    # 5. MCP tool: spec
    spec = mcp_call(base_url, key, "tools/call", {"name": "spec", "arguments": {"topic": "materials"}}, 4)
    spec_text = spec["result"]["content"][0]["text"]
    assert not spec["result"]["isError"] and "mat(" in spec_text
    print(f"[PASS] MCP spec returned {len(spec_text):,} chars")

    # 6. MCP tool: eval (with path + edits + GLB export)
    ev1 = mcp_call(
        base_url,
        key,
        "tools/call",
        {
            "name": "eval",
            "arguments": {
                "path": "mug.pipe",
                "script": "r = 0.35\nbody = cyl(r, 0.9, segs=48) | bevel(all, 0.04) | mat('ceramic', color='#e8e4dc')\n",
                "out": ["mug.glb"],
            },
        },
        5,
    )
    assert not ev1["result"]["isError"], f"eval failed: {ev1}"
    assert "WT=ok" in ev1["result"]["content"][0]["text"]
    ev2 = mcp_call(
        base_url,
        key,
        "tools/call",
        {
            "name": "eval",
            "arguments": {
                "path": "mug.pipe",
                "edits": [["r = 0.35", "r = 0.42"]],
            },
        },
        6,
    )
    assert not ev2["result"]["isError"], f"eval edit failed: {ev2}"
    print("[PASS] MCP eval (path save, GLB export, incremental edits)")

    # 7. MCP tool: batch eval with sets
    batch = mcp_call(
        base_url,
        key,
        "tools/call",
        {
            "name": "eval",
            "arguments": {
                "script": "w = 1.0\nbox(w, 1, 1)\n",
                "sets": [{"w": 1.0}, {"w": 2.0}],
                "out_dir": "out_batch",
                "ext": ["stl"],
            },
        },
        7,
    )
    assert not batch["result"]["isError"], f"batch failed: {batch}"
    assert "2/2 ok" in batch["result"]["content"][0]["text"]
    print("[PASS] MCP batch eval (2/2 variants exported)")

    # 8. MCP tool: render (preview PNG + base64 image block)
    ren = mcp_call(
        base_url,
        key,
        "tools/call",
        {
            "name": "render",
            "arguments": {
                "script": "s = sphere(0.6) | mat('brass', metallic=1, roughness=0.25)\nlight('point', at=(2,-2,3), power=600)\ncamera((2.5,-2.5,1.8), (0,0,0), fov=35)\n",
                "out": "sphere.png",
                "size": "480x270",
                "preview": True,
            },
        },
        8,
    )
    assert not ren["result"]["isError"], f"render failed: {ren}"
    img_blocks = [c for c in ren["result"]["content"] if c.get("type") == "image"]
    assert img_blocks, f"Expected PNG image block in render result: {ren}"
    png_bytes = base64.b64decode(img_blocks[0]["data"])
    assert png_bytes[:8] == b"\x89PNG\r\n\x1a\n"
    print(f"[PASS] MCP render returned valid PNG ({len(png_bytes):,} bytes)")

    # 9. MCP tool: inspect
    insp = mcp_call(
        base_url,
        key,
        "tools/call",
        {"name": "inspect", "arguments": {"path": "mug.glb"}},
        9,
    )
    assert not insp["result"]["isError"] and "body:" in insp["result"]["content"][0]["text"]
    print("[PASS] MCP inspect verified exported mesh")

    # 10. Live viewer script update + render API
    new_script = json.dumps({"script": "c = cone(0.5, 1.2) | mat('copper', metallic=1, roughness=0.3)\nlight('point', at=(2,-3,3), power=800)\n"}).encode()
    st, _, _ = http_req(f"{base_url}/script?k={key}", "POST", new_script, {"Content-Type": "application/json", "Origin": base_url})
    assert st == 202
    st2 = wait_build(base_url, key)
    assert st2["status"] == "ok" and "c" in st2["parts"]
    st, _, _ = http_req(f"{base_url}/render?k={key}", "POST", b'{"aspect":1.5,"fine":false}', {"Content-Type": "application/json", "Origin": base_url})
    assert st == 202
    deadline = time.monotonic() + 30.0
    while time.monotonic() < deadline:
        _, _, raw = http_req(f"{base_url}/state?k={key}")
        cur = json.loads(raw.decode())
        if cur.get("render", {}).get("status") == "ok":
            break
        time.sleep(0.15)
    st, hdrs, png = http_req(f"{base_url}/render.png?k={key}")
    assert st == 200 and png[:8] == b"\x89PNG\r\n\x1a\n"
    print(f"[PASS] Live viewer /script + /render -> /render.png ({len(png):,} bytes)")

    # 11. In-app Export endpoint: mesh + image + video formats and validation
    export_script = (
        "a = box(1, 1, 1) | rot(0, 0, 90 * t) | mat('ember', color='#e06030')\n"
        "camera((3, -3, 2), (0, 0, 0), fov=35)\n"
        "render(size=(160, 120), spp=1)\n"
    )

    def export_req(payload: dict, expect=200, headers: dict | None = None):
        h = {"Content-Type": "application/json", "Origin": base_url}
        if headers:
            h.update(headers)
        return http_req(f"{base_url}/export?k={key}", "POST", json.dumps(payload).encode(), h)

    st, _, _ = export_req({"format": "glb", "script": export_script}, expect=403, headers={"Origin": "https://evil.example"})
    assert st == 403, f"Expected 403 for cross-origin /export, got {st}"
    for fmt, ctype, magic in (
        ("glb", "model/gltf-binary", b"glTF"),
        ("3mf", "model/3mf", b"PK"),
    ):
        st, hdrs, raw = export_req({"format": fmt, "script": export_script})
        assert st == 200, f"Export {fmt} failed: {st} {raw[:200]!r}"
        assert hdrs.get("Content-Type") == ctype, (fmt, hdrs.get("Content-Type"))
        assert raw[:len(magic)] == magic, f"Export {fmt} bad magic: {raw[:8]!r}"
        assert hdrs.get("X-Bob-Filename", "").endswith("." + fmt)
    st, _, stl = export_req({"format": "stl", "script": export_script})
    assert st == 200 and len(stl) > 84
    tri_count = int.from_bytes(stl[80:84], "little")
    assert tri_count > 0 and len(stl) == 84 + 50 * tri_count, "Bad binary STL"
    st, hdrs, obj = export_req({"format": "obj", "script": export_script})
    assert st == 200 and hdrs.get("Content-Type") == "model/obj" and b"\nv " in obj and b"\nf " in obj
    print(f"[PASS] /export mesh formats GLB/STL/OBJ/3MF ({len(stl):,} B STL, {len(obj):,} B OBJ)")

    st, hdrs, png = export_req({"format": "png", "script": export_script, "size": "64x48", "spp": 1, "fast": True})
    assert st == 200 and png[:8] == b"\x89PNG\r\n\x1a\n", f"PNG export failed: {st} {png[:100]!r}"
    w = int.from_bytes(png[16:20], "big")
    h = int.from_bytes(png[20:24], "big")
    assert (w, h) == (64, 48), f"PNG is {w}x{h}, expected 64x48"
    st, hdrs, gif = export_req(
        {"format": "gif", "script": export_script, "size": "48x32", "spp": 1, "frames": 2, "fps": 8, "fast": True}
    )
    assert st == 200 and gif[:6] == b"GIF89a", f"GIF export failed: {st} {gif[:100]!r}"
    st, hdrs, y4m = export_req(
        {"format": "y4m", "script": export_script, "size": "48x32", "spp": 1, "frames": 2, "fps": 8, "fast": True, "job": "job-e2e-1"}
    )
    assert st == 200 and y4m[:9] == b"YUV4MPEG2" and b"W48 H32" in y4m[:80], f"Y4M export failed: {st} {y4m[:100]!r}"
    _, _, st_raw = http_req(f"{base_url}/state?k={key}")
    st_exp = json.loads(st_raw.decode()).get("export", {})
    assert st_exp.get("job") == "job-e2e-1" and st_exp.get("phase") == "done" and st_exp.get("status") == "ok", st_exp
    print(f"[PASS] /export PNG (64x48), GIF ({len(gif):,} B), Y4M ({len(y4m):,} B)")

    # Standalone HTML viewer page: one file with the model and no network access
    st, hdrs, page = export_req({"format": "html", "script": export_script})
    assert st == 200 and "text/html" in hdrs.get("Content-Type", ""), f"HTML export failed: {st} {page[:200]!r}"
    text = page.decode("utf-8")
    assert 'id="saved"' in text and "default-src 'none'" in text and "Bob live preview" in text
    a = text.index('id="saved">') + len('id="saved">')
    saved = json.loads(text[a:text.index("</script>", a)])
    model = base64.b64decode(saved["model"])
    assert model[:4] == b"glTF" and saved["gz"] is False and saved["state"]["status"] == "ok"
    print(f"[PASS] /export standalone HTML viewer ({len(page):,} B, embedded GLB {len(model):,} B)")

    for bad in (
        {"format": "mp4", "script": export_script},
        {"format": "png", "script": export_script, "size": "99999x1"},
        {"format": "png", "script": export_script, "frames": 2},
        {"format": "png", "script": "this is not bob"},
    ):
        st, _, raw = export_req(bad)
        assert st == 400, f"Expected 400 for {bad}, got {st}: {raw[:200]!r}"
    print("[PASS] /export rejects bad format, size, multi-frame PNG, and invalid scripts")

    # 12. Structured script errors: line/col for the editor jump, defs in hints
    st, _, _ = http_req(
        f"{base_url}/script?k={key}", "POST",
        json.dumps({"script": "a = box(1, 1, 1)\nb = sphere(0.5) | mat('red')\nc = (bad syntax here\n"}).encode(),
        {"Content-Type": "application/json", "Origin": base_url},
    )
    assert st == 202
    deadline = time.monotonic() + 30.0
    err_state = {}
    while time.monotonic() < deadline:
        _, _, raw = http_req(f"{base_url}/state?k={key}")
        err_state = json.loads(raw.decode())
        if err_state.get("status") == "error":
            break
        time.sleep(0.15)
    assert err_state.get("status") == "error", f"Expected error state: {err_state}"
    err = err_state.get("error", {})
    assert err.get("line") == 3 and err.get("col", 0) > 0, f"Expected line 3 with a column: {err}"
    st, _, _ = http_req(
        f"{base_url}/script?k={key}", "POST",
        json.dumps({"script": export_script}).encode(),
        {"Content-Type": "application/json", "Origin": base_url},
    )
    state = wait_build(base_url, key)
    assert state["status"] == "ok"
    hints = state.get("hints", {})
    assert hints.get("timed") is True and hints.get("animated") is True, hints
    assert hints.get("defs", {}).get("a", {}).get("line") == 1, hints.get("defs")
    assert hints.get("size") == "160x120" and hints.get("spp") == 1, hints
    print("[PASS] Error line/col for jump-to-error + animation hints + part defs")

    # 13. Settings: defaults, patch round-trip, unknown keys dropped
    st, _, raw = http_req(f"{base_url}/settings?k={key}")
    assert st == 200, f"GET /settings -> {st}"
    first = json.loads(raw.decode())
    assert "settings" in first and "mcp" in first, first
    assert first["settings"].get("autoRun") is True, first["settings"]
    # New defaults: Enter key does NOT send, warnings ask first, background rendering off, default model name
    assert first["settings"].get("enterKeySends") is False, first["settings"]
    assert first["settings"].get("askExportWarnings") is True, first["settings"]
    assert first["settings"].get("backgroundRender") is False, first["settings"]
    assert first["settings"].get("modelName") == "bob-model", first["settings"]
    st, _, raw = http_req(f"{base_url}/state?k={key}")
    assert json.loads(raw.decode()).get("name") == "bob-model.pipe"
    st, _, raw = http_req(
        f"{base_url}/settings?k={key}", "POST",
        json.dumps({"exportSize": "800x600", "autoRun": False, "nonsenseKey": 5, "exportSizeBad": "x"}).encode(),
        {"Content-Type": "application/json", "Origin": base_url},
    )
    assert st == 200, f"POST /settings -> {st} {raw[:200]!r}"
    merged = json.loads(raw.decode())
    assert merged["settings"]["exportSize"] == "800x600", merged
    assert merged["settings"]["autoRun"] is False, merged
    assert "nonsenseKey" not in merged["settings"], merged
    assert "haptics" not in merged["settings"] and "loop" not in merged["settings"], merged
    assert "renderCamera" in merged["settings"] and "exportFast" in merged["settings"], merged
    st, _, raw = http_req(f"{base_url}/settings?k={key}", "POST", json.dumps({"autoRun": True}).encode(),
                          {"Content-Type": "application/json", "Origin": base_url})
    assert st == 200
    # round-trip the new toggles + model name sanitizing
    st, _, raw = http_req(
        f"{base_url}/settings?k={key}", "POST",
        json.dumps({"enterKeySends": True, "askExportWarnings": False, "backgroundRender": True, "modelName": "  My/Mod:el.glb  "}).encode(),
        {"Content-Type": "application/json", "Origin": base_url},
    )
    assert st == 200
    m2 = json.loads(raw.decode())["settings"]
    assert m2["enterKeySends"] is True and m2["askExportWarnings"] is False and m2["backgroundRender"] is True, m2
    assert m2["modelName"] == "MyModel", m2
    st, _, raw = http_req(f"{base_url}/state?k={key}")
    assert json.loads(raw.decode()).get("name") == "MyModel.pipe"
    st, _, raw = http_req(f"{base_url}/settings?k={key}", "POST",
                          json.dumps({"modelName": "/*?<>|"}).encode(),
                          {"Content-Type": "application/json", "Origin": base_url})
    assert st == 200 and json.loads(raw.decode())["settings"]["modelName"] == "bob-model"
    st, _, raw = http_req(f"{base_url}/settings?k={key}", "POST",
                          json.dumps({"modelName": "L" * 100}).encode(),
                          {"Content-Type": "application/json", "Origin": base_url})
    assert st == 200 and len(json.loads(raw.decode())["settings"]["modelName"]) == 60
    st, _, raw = http_req(f"{base_url}/settings?k={key}", "POST", json.dumps(
        {"enterKeySends": False, "askExportWarnings": True, "backgroundRender": False, "modelName": "bob-model"}).encode(),
        {"Content-Type": "application/json", "Origin": base_url})
    assert st == 200
    print("[PASS] /settings GET/POST round-trip with validation")

    # 14. Model name drives .pipe name and the standalone HTML viewer (title, saved state, Save <Name>.glb, noscript)
    st, _, raw = http_req(f"{base_url}/settings?k={key}", "POST", json.dumps({"modelName": "Rocket 9.glb"}).encode(),
                          {"Content-Type": "application/json", "Origin": base_url})
    assert st == 200
    st, _, raw = http_req(f"{base_url}/state?k={key}")
    assert json.loads(raw.decode())["name"] == "Rocket 9.pipe"
    st, hdrs, page = export_req({"format": "html", "script": export_script})
    assert st == 200
    text = page.decode("utf-8")
    assert "<title>Rocket 9 - Bob 3D</title>" in text and "scene.pipe" not in text, text[:400]
    a = text.index('id="saved">') + len('id="saved">')
    saved = json.loads(text[a:text.index("</script>", a)])
    assert saved["state"]["name"] == "Rocket 9", saved["state"].get("name")
    # Save uses a sanitized model name (extension stripped, filesystem-unsafe characters removed)
    assert "String(name || 'Bob').replace(/\\.(pipe|glb)$/i, '')" in text
    assert "replace(/[\\\\/:*?\"<>|]+/g, ' ')" in text
    assert "l.download = base + '.glb'" in text
    assert '<noscript><div id="noscript">JavaScript is required to view this 3D model. Open this file in a browser like Chrome, Brave, or Firefox.</div></noscript>' in text
    # ask.name overrides the setting; & is escaped in the <title>
    st, hdrs, page = export_req({"format": "html", "script": export_script, "name": "A & B.glb"})
    assert st == 200
    text2 = page.decode("utf-8")
    assert "<title>A &amp; B - Bob 3D</title>" in text2
    a = text2.index('id="saved">') + len('id="saved">')
    saved2 = json.loads(text2[a:text2.index("</script>", a)])
    assert saved2["state"]["name"] == "A & B", saved2["state"].get("name")
    st, _, _ = http_req(f"{base_url}/settings?k={key}", "POST", json.dumps({"modelName": "bob-model"}).encode(),
                        {"Content-Type": "application/json", "Origin": base_url})
    assert st == 200
    print("[PASS] model name flows to .pipe state and standalone HTML (title, state name, Save <Name>.glb, noscript)")

    # 15. Non-fatal export warnings: the file is still produced and warnings ride in X-Bob-Warnings
    warn_script = "a = difference(box(1, 1, 1), box(1, 1, 1))\nb = box(0.4, 0.4, 0.4)\n"
    st, hdrs, glbw = export_req({"format": "glb", "script": warn_script})
    assert st == 200 and glbw[:4] == b"glTF", f"warning export must still succeed: {st} {glbw[:120]!r}"
    assert "X-Bob-Warnings" in hdrs and "X-Bob-Warnings" in hdrs.get("Access-Control-Expose-Headers", ""), hdrs
    wl = json.loads(urllib.parse.unquote(hdrs["X-Bob-Warnings"]))
    assert any("empty" in w for w in wl), wl
    # Picture exports (human-readable Bob output + warnings on stderr) must also succeed
    st, hdrs, pngw = export_req({"format": "png", "script": warn_script, "size": "48x32", "spp": 1, "fast": True})
    assert st == 200 and pngw[:8] == b"\x89PNG\r\n\x1a\n", f"warning export must still produce a PNG: {st} {pngw[:160]!r}"
    wlp = json.loads(urllib.parse.unquote(hdrs["X-Bob-Warnings"]))
    assert any("empty" in w for w in wlp), wlp
    st, hdrs, gifw = export_req({"format": "gif", "script": warn_script, "size": "48x32", "spp": 1, "fast": True, "frames": 2, "fps": 8})
    assert st == 200 and gifw[:6] == b"GIF89a", f"warning GIF export failed: {st} {gifw[:160]!r}"
    st, hdrs, pagew = export_req({"format": "html", "script": warn_script})
    assert st == 200
    wl2 = json.loads(urllib.parse.unquote(hdrs["X-Bob-Warnings"]))
    assert any("empty" in w for w in wl2), wl2
    tw = pagew.decode("utf-8")
    a = tw.index('id="saved">') + len('id="saved">')
    sw2 = json.loads(tw[a:tw.index("</script>", a)])
    assert any("empty" in w for w in sw2["state"]["warnings"]), sw2["state"]["warnings"]
    st, hdrs, _ = export_req({"format": "glb", "script": export_script})
    assert st == 200 and json.loads(urllib.parse.unquote(hdrs.get("X-Bob-Warnings", "%5B%5D"))) == []
    print("[PASS] non-fatal export warnings: file produced, X-Bob-Warnings header + HTML state")

    # 16. Multi-frame render progress uses the middle dot separator and frame counts
    import threading
    res_box: dict = {}
    def _slow_export():
        res_box["r"] = export_req({"format": "gif", "script": export_script, "size": "96x64", "spp": 8, "frames": 8, "fps": 6, "job": "job-prog-1"})
    th = threading.Thread(target=_slow_export)
    th.start()
    seen_frame: list[str] = []
    while th.is_alive():
        try:
            _, _, rr = http_req(f"{base_url}/state?k={key}")
            ex = json.loads(rr.decode()).get("export", {})
            tx = ex.get("text", "")
            if ex.get("status") == "busy" and tx.startswith("Rendering frames "):
                seen_frame.append(tx)
        except Exception:
            pass
        time.sleep(0.02)
    th.join(timeout=120)
    st, _, gif2 = res_box["r"]
    assert st == 200 and gif2[:6] == b"GIF89a", f"slow GIF export failed: {st} {gif2[:80]!r}"
    assert seen_frame, "did not observe multi-frame progress text"
    assert all("·" in t and "?" not in t for t in seen_frame), seen_frame[:5]
    assert any(t.startswith("Rendering frames 1/8") or t.startswith("Rendering frames 2/8") or t.startswith("Rendering frames 3/8") for t in seen_frame), seen_frame[:5]
    sample = ascii(seen_frame[0])
    print(f"[PASS] multi-frame progress uses middle dot ({len(seen_frame)} samples, e.g. {sample})")

    # 17. MCP on/off switch
    st, _, raw = http_req(f"{base_url}/settings?k={key}", "POST", json.dumps({"mcpEnabled": False}).encode(),
                          {"Content-Type": "application/json", "Origin": base_url})
    assert st == 200
    st, _, raw = http_req(f"{base_url}/mcp?k={key}", "POST", b"{}",
                          {"Content-Type": "application/json", "Origin": base_url})
    assert st == 503, f"Expected 503 with MCP off, got {st}"
    st, _, raw = http_req(f"{base_url}/settings?k={key}", "POST", json.dumps({"mcpEnabled": True}).encode(),
                          {"Content-Type": "application/json", "Origin": base_url})
    assert st == 200
    ping = mcp_call(base_url, key, "ping", {}, 10)
    assert "result" in ping
    print("[PASS] MCP enable/disable switch (503 when off)")

    # 15. MCP token regeneration: new token works, old session key stops at /mcp
    st, _, raw = http_req(f"{base_url}/mcp/regenerate?k={key}", "POST", b"", {"Origin": base_url})
    assert st == 200, f"regenerate -> {st} {raw[:200]!r}"
    regen = json.loads(raw.decode())
    token = regen["mcp"]["token"]
    assert token and token != key
    ping = mcp_call(base_url, token, "ping", {}, 11)
    assert "result" in ping, f"MCP with new token failed: {ping}"
    st, _, raw = http_req(f"{base_url}/mcp?k={key}", "POST",
                          json.dumps({"jsonrpc": "2.0", "id": 1, "method": "ping"}).encode(),
                          {"Content-Type": "application/json", "Origin": base_url})
    assert st == 403, f"Expected 403 for old key at /mcp after regen, got {st}"
    st, _, raw = http_req(f"{base_url}/state?k={key}")
    assert st == 200, "Session key must still open the UI after token regen"
    print("[PASS] /mcp/regenerate rotates the agent token")

    # 16. Posed model: /model.glb?time=T re-evaluates the animated script
    st, _, glb0 = http_req(f"{base_url}/model.glb?k={key}")
    assert st == 200 and glb0[:4] == b"glTF"
    st, _, glbt = http_req(f"{base_url}/model.glb?time=0.25&k={key}")
    assert st == 200 and glbt[:4] == b"glTF", f"posed model -> {st}"
    st, _, _ = http_req(f"{base_url}/model.glb?time=notanumber&k={key}")
    assert st == 400, f"Expected 400 for bad time, got {st}"
    st, _, glb1 = http_req(f"{base_url}/model.glb?time=0.25&k={key}")
    assert st == 200 and glb1 == glbt, "pose cache should be stable for the same time"
    print(f"[PASS] Posed /model.glb?time=T (base {len(glb0):,} B, at t=0.25 {len(glbt):,} B)")

    # 17. Render at the current time: progress fields + matches the paused moment
    st, _, _ = http_req(
        f"{base_url}/render?k={key}", "POST",
        json.dumps({"aspect": 1.5, "time": 0.25}).encode(),
        {"Content-Type": "application/json", "Origin": base_url},
    )
    assert st == 202
    saw_busy = False
    deadline = time.monotonic() + 60.0
    while time.monotonic() < deadline:
        _, _, raw = http_req(f"{base_url}/state?k={key}")
        cur = json.loads(raw.decode())
        r = cur.get("render", {})
        if r.get("status") == "busy":
            saw_busy = True
            assert 0 <= r.get("pct", -1) <= 100 and r.get("text"), f"Bad render progress: {r}"
        if r.get("status") == "ok":
            break
        time.sleep(0.1)
    r = json.loads(http_req(f"{base_url}/state?k={key}")[2].decode()).get("render", {})
    assert r.get("status") == "ok" and r.get("pct") == 100, f"Render did not finish: {r}"
    assert ", 0.25 s" in r.get("what", ""), f"Render should note the pinned time: {r}"
    print(("[PASS] " if not saw_busy else "[PASS] (busy seen) ") + "render at current scrub time + progress pct/text/phase")
    print(f"Render at t=0.25: {r.get('what')} in {r.get('ms')} ms")

    # 18. Bob 1.4 features through the server: physics drop() produces an animated GLB clip, spec covers drop
    physics = (
        "b = box(0.2, 0.2, 0.2) | mat('plastic', color='#a81820')\n"
        "inst(b, name='brick', at=[(0.1*i, 0, 0.5 + 0.25*i) for i in range(4)])\n"
        "drop('brick')\n"
        "render(frames=4, fps=8)\n"
    )
    st, hdrs, glb = export_req({"format": "glb", "script": physics})
    assert st == 200 and glb[:4] == b"glTF", f"Physics GLB export failed: {st} {glb[:100]!r}"
    n = int.from_bytes(glb[12:16], "little")
    doc = json.loads(glb[20:20 + n].decode("utf-8"))
    anims = doc.get("animations", [])
    assert len(anims) >= 1, f"Bob 1.4 drop() should export an animated GLB clip, got: {doc.get('animations')}"
    spec = mcp_call(base_url, token, "tools/call", {"name": "spec", "arguments": {"topic": "drop"}}, 12)
    drop_text = spec["result"]["content"][0]["text"]
    assert "drop(" in drop_text and "fall" in drop_text, drop_text[:200]
    print(f"[PASS] Bob 1.4 physics: drop() GLB clip ({len(glb):,} B, {len(anims)} animation) + spec drop")

    print("\nALL 22 END-TO-END TESTS PASSED!")


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--url", required=True)
    p.add_argument("--key", required=True)
    args = p.parse_args()
    run_tests(args.url, args.key)
