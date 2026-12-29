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
    print("\nALL 10 END-TO-END TESTS PASSED!")


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--url", required=True)
    p.add_argument("--key", required=True)
    args = p.parse_args()
    run_tests(args.url, args.key)
