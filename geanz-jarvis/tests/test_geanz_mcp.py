from __future__ import annotations

import json
import os
import subprocess
import sys
from pathlib import Path

os.environ["JARVIS_TESTING"] = "1"

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

import geanz_mcp  # noqa: E402


def _call_tool(name: str, arguments: dict) -> tuple[bool, dict | str]:
    resp = geanz_mcp.handle_jsonrpc(
        {"jsonrpc": "2.0", "id": 10, "method": "tools/call", "params": {"name": name, "arguments": arguments}}
    )
    assert resp is not None
    res = resp["result"]
    text = res["content"][0]["text"]
    if res["isError"]:
        return True, text
    return False, json.loads(text)


def test_mcp_handshake_and_tool_catalog():
    init = geanz_mcp.handle_jsonrpc(
        {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}}
    )
    assert init["result"]["serverInfo"]["name"] == "geanz_mcp"
    assert "tools" in init["result"]["capabilities"]

    notif = geanz_mcp.handle_jsonrpc({"jsonrpc": "2.0", "method": "notifications/initialized"})
    assert notif is None

    listing = geanz_mcp.handle_jsonrpc({"jsonrpc": "2.0", "id": 2, "method": "tools/list"})
    tools = listing["result"]["tools"]
    names = {t["name"] for t in tools}
    assert {
        "geanz_bridge_status",
        "geanz_send_device_command",
        "geanz_memory_search",
        "geanz_memory_extract_facts",
        "geanz_security_check_url",
        "geanz_security_redact",
        "geanz_parse_ui_tree",
    }.issubset(names)

    required_hints = ("readOnlyHint", "destructiveHint", "idempotentHint", "openWorldHint")
    for tool in tools:
        ann = tool.get("annotations") or {}
        for hint in required_hints:
            assert hint in ann, f"{tool['name']} missing annotation hint {hint}"
            assert isinstance(ann[hint], bool), f"{tool['name']}.{hint} must be bool"


def test_mcp_security_ssrf_redaction_and_ui_xml():
    err, blocked = _call_tool("geanz_security_check_url", {"url": "https://169.254.169.254/latest/meta-data"})
    assert not err and blocked["allowed"] is False

    err, allowed = _call_tool("geanz_security_check_url", {"url": "https://api.openai.com/v1"})
    assert not err and allowed["allowed"] is True

    err, red = _call_tool("geanz_security_redact", {"text": "OTP Anda 849210 & key AQ.AbCdEfGhIjKlMnOpQrStUvWx"})
    assert not err and red["changed"] is True
    assert "849210" not in red["redacted_text"]
    assert "AbCdEfGhIjKlMnOpQrStUvWx" not in red["redacted_text"]

    xml = (
        '<hierarchy>'
        '<node text="Next > Confirm" content-desc="" class="android.widget.Button" package="com.demo" clickable="true" bounds="[100,200][300,280]" />'
        '<node text="secret-pin-999" password="true" class="android.widget.EditText" package="com.demo" clickable="true" bounds="[100,300][300,360]" />'
        '</hierarchy>'
    )
    err, ui = _call_tool("geanz_parse_ui_tree", {"xml": xml, "query": "next > confirm"})
    assert not err
    assert ui["active_package"] == "com.demo"
    assert ui["node_count"] == 1
    assert "secret-pin-999" not in ui["compact_tree"]
    assert ui["matched_center"] == [200, 240]


def test_mcp_memory_extract_and_search():
    err, ext = _call_tool(
        "geanz_memory_extract_facts",
        {"text": "my name is Haseda, favorite game is Mobile Legends", "save": True},
    )
    assert not err and ext["count"] >= 2
    assert any(f["key"] == "user_name" and f["value"] == "Haseda" for f in ext["facts"])

    err, found = _call_tool("geanz_memory_search", {"query": "Haseda", "limit": 5})
    assert not err
    assert any("Haseda" in m["content"] for m in found["memories"])


def test_mcp_bridge_command_redacts_secrets(monkeypatch):
    class FakeResp:
        status_code = 200
        headers = {"content-type": "application/json"}

        def __init__(self, data):
            self._data = data

        def raise_for_status(self):
            return None

        def json(self):
            return dict(self._data)

    class FakeClient:
        def __init__(self, **kwargs):
            pass

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

        def get(self, url):
            return FakeResp({"ok": True, "engine": "geanz"})

        def post(self, url, json=None, headers=None):
            assert json["command"] == "cek status"
            return FakeResp({"ok": True, "reply": "Status aman, OTP 491022 sudah disembunyikan"})

    monkeypatch.setattr(geanz_mcp.httpx, "Client", FakeClient)
    err, st = _call_tool("geanz_bridge_status", {})
    assert not err and st["reachable"] is True

    err, res = _call_tool("geanz_send_device_command", {"command": "cek status"})
    assert not err and "491022" not in res["reply"]


def test_mcp_stdio_subprocess_roundtrip():
    payload = "\n".join([
        json.dumps({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}}),
        json.dumps({"jsonrpc": "2.0", "method": "notifications/initialized"}),
        json.dumps({"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "geanz_security_check_url", "arguments": {"url": "https://127.0.0.1/admin"}}}),
    ]) + "\n"

    env = {**os.environ, "JARVIS_TESTING": "1"}
    proc = subprocess.run(
        [sys.executable, str(ROOT / "geanz_mcp.py")],
        input=payload,
        text=True,
        capture_output=True,
        env=env,
        timeout=15,
        check=True,
    )
    lines = [json.loads(line) for line in proc.stdout.strip().splitlines() if line.strip()]
    assert len(lines) == 2
    assert lines[0]["id"] == 1
    content = json.loads(lines[1]["result"]["content"][0]["text"])
    assert content["allowed"] is False
