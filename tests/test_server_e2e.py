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
    # 0.2.0 round-3 layout: gear/Settings tab replaces MCP tab; logo removed; Viewer default + Saved files live in Settings.
    assert b'data-tab="settingswrap"' in raw and b'data-tab="mcpwrap"' not in raw and b'aria-label="Settings"' in raw
    assert b'class="brand"' not in raw and b"Bob 3D" in raw  # title only, no header logo
    assert raw.count(b'id="settingswrap"') == 1 and raw.count(b'id="set-rendcam"') == 1 and raw.count(b'id="files-list"') == 1
    assert raw.count(b'id="exp-rendcam"') == 0 and raw.count(b'id="files-refresh"') == 1
    sheet_part = raw[raw.index(b'id="sheet"'):raw.index(b'id="ask-modal"')]
    assert b"Viewer default" not in sheet_part and b"Saved files" not in sheet_part and b"files-list" not in sheet_part
    settings_part = raw[raw.index(b'id="settingswrap"'):raw.index(b'id="sheet"')]
    assert b"Viewer default" in settings_part and b"Saved files" in settings_part and b"MCP Server" in settings_part
    assert b"set-haptics" not in raw and b"About &amp; Licenses" not in raw
    assert b"bob: 'view'" in raw and b"pendingRender" in raw
    st, hdrs, raw = http_req(f"{base_url}/view?k={key}")
    assert st == 200 and b"model.glb" in raw and "text/html" in hdrs.get("Content-Type", "")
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

    # 4. MCP protocol: initialize, ping, tools/list, server/discover
    init = mcp_call(base_url, key, "initialize", {"protocolVersion": "2025-11-25"}, 1)
    assert init["result"]["serverInfo"]["name"] == "bob"
    assert init["result"]["serverInfo"]["version"] == "0.2.0", init["result"]["serverInfo"]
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
        {"format": "y4m", "script": export_script, "size": "48x32", "spp": 1, "frames": 2, "fps": 8, "fast": True}
    )
    assert st == 200 and y4m[:9] == b"YUV4MPEG2" and b"W48 H32" in y4m[:80], f"Y4M export failed: {st} {y4m[:100]!r}"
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
    print("[PASS] Error line/col for jump-to-error + animation hints + part defs")

    # 13. Settings: defaults, patch round-trip, unknown keys dropped
    st, _, raw = http_req(f"{base_url}/settings?k={key}")
    assert st == 200, f"GET /settings -> {st}"
    first = json.loads(raw.decode())
    assert "settings" in first and "mcp" in first, first
    assert first["settings"].get("autoRun") is True, first["settings"]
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
    print("[PASS] /settings GET/POST round-trip with validation")

    # 14. MCP on/off switch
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

    print("\nALL 18 END-TO-END TESTS PASSED!")


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--url", required=True)
    p.add_argument("--key", required=True)
    args = p.parse_args()
    run_tests(args.url, args.key)
