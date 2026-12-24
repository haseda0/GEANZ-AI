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
    assert init["result"]["serverInfo"]["version"] == "7.4.1"
    assert "tools" in init["result"]["capabilities"]
    assert "resources" in init["result"]["capabilities"]
    assert "prompts" in init["result"]["capabilities"]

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


def test_mcp_fastmcp_sdk_bindings_and_annotations():
    import asyncio

    assert hasattr(geanz_mcp, "mcp"), "FastMCP instance must be exposed on geanz_mcp.mcp"
    tools = asyncio.run(geanz_mcp.mcp.list_tools())
    by_name = {t.name: t for t in tools}
    assert {
        "geanz_bridge_status",
        "geanz_send_device_command",
        "geanz_memory_search",
        "geanz_memory_extract_facts",
        "geanz_security_check_url",
        "geanz_security_redact",
        "geanz_parse_ui_tree",
    }.issubset(by_name.keys())
    for name, tool in by_name.items():
        ann = tool.annotations
        assert ann is not None, f"{name} missing FastMCP ToolAnnotations"
        for hint in ("readOnlyHint", "destructiveHint", "idempotentHint", "openWorldHint"):
            assert isinstance(getattr(ann, hint), bool), f"{name}.{hint} must be bool"
    assert by_name["geanz_send_device_command"].annotations.readOnlyHint is False
    assert by_name["geanz_send_device_command"].annotations.destructiveHint is True


def test_mcp_bridge_url_guard_and_single_conn_tls_pinning(tmp_path, monkeypatch):
    import http.server
    import ssl
    import threading
    from server.local_tls import ensure_local_tls_cert, get_cert_spki_sha256_pin

    # 1. Non-loopback plaintext HTTP and userinfo URLs must be rejected without network I/O
    monkeypatch.setenv("GEANZ_BRIDGE_URL", "http://192.168.18.42:8787")
    monkeypatch.setenv("GEANZ_BRIDGE_PIN", "secretpin9988")
    err, st = _call_tool("geanz_bridge_status", {})
    assert not err and st["reachable"] is False
    assert "https" in st["error"].lower()

    err, cmd = _call_tool("geanz_send_device_command", {"command": "halo"})
    assert err and "secretpin9988" not in cmd

    monkeypatch.setenv("GEANZ_BRIDGE_URL", "https://user:pass123@127.0.0.1:8787")
    err, st2 = _call_tool("geanz_bridge_status", {})
    assert not err and st2["reachable"] is False
    assert "pass123" not in json.dumps(st2)

    # 2. Non-loopback HTTPS without TLS pin & remote command without bridge PIN must fail closed
    monkeypatch.setenv("GEANZ_BRIDGE_URL", "https://192.168.18.42:8787")
    monkeypatch.delenv("GEANZ_BRIDGE_TLS_PIN", raising=False)
    monkeypatch.setenv("GEANZ_BRIDGE_PIN", "9753")
    err, cmd2 = _call_tool("geanz_send_device_command", {"command": "halo"})
    assert err and "tls" in cmd2.lower()

    monkeypatch.setenv("GEANZ_BRIDGE_TLS_PIN", "a" * 64)
    monkeypatch.delenv("GEANZ_BRIDGE_PIN", raising=False)
    err, cmd3 = _call_tool("geanz_send_device_command", {"command": "halo"})
    assert err and "pin" in cmd3.lower()

    # 3. Live single-connection TLS pinning test (Leaf SHA-256 + SPKI SHA-256 + mismatch fail-before-send)
    cert_path, key_path, leaf_fp = ensure_local_tls_cert(tmp_path, lan_ips=["127.0.0.1"])
    spki_fp = get_cert_spki_sha256_pin(cert_path)
    received_headers = []

    class _Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, format, *args):
            return

        def do_GET(self):
            body = json.dumps({"ok": True, "tls": "pinned"}).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_POST(self):
            received_headers.append(dict(self.headers))
            length = int(self.headers.get("Content-Length", "0"))
            _ = self.rfile.read(length)
            body = json.dumps({"ok": True, "reply": "Command ok OTP 742910"}).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    srv = http.server.HTTPServer(("127.0.0.1", 0), _Handler)
    srv_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    srv_ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    srv_ctx.load_cert_chain(certfile=str(cert_path), keyfile=str(key_path))
    srv.socket = srv_ctx.wrap_socket(srv.socket, server_side=True)
    port = srv.server_address[1]
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    try:
        monkeypatch.setenv("GEANZ_BRIDGE_URL", f"https://127.0.0.1:{port}")
        monkeypatch.setenv("GEANZ_BRIDGE_PIN", "9753")

        # Leaf SHA-256 succeeds
        monkeypatch.setenv("GEANZ_BRIDGE_TLS_PIN", f"sha256:{leaf_fp}")
        err, ping_ok = _call_tool("geanz_bridge_status", {"timeout_sec": 3.0})
        assert not err and ping_ok["reachable"] is True

        # SPKI SHA-256 succeeds and redacts OTP in reply
        monkeypatch.setenv("GEANZ_BRIDGE_TLS_PIN", f"sha256:{spki_fp}")
        err, cmd_ok = _call_tool("geanz_send_device_command", {"command": "cek"})
        assert not err and "742910" not in cmd_ok["reply"]

        # Mismatched TLS pin must abort handshake BEFORE transmitting x-geanz-pin
        received_headers.clear()
        monkeypatch.setenv("GEANZ_BRIDGE_TLS_PIN", "0" * 64)
        err, cmd_bad = _call_tool("geanz_send_device_command", {"command": "cek"})
        assert err
        assert received_headers == [], f"Header leaked over untrusted TLS connection: {received_headers}"
    finally:
        srv.shutdown()
        srv.server_close()


def test_mcp_zero_leak_memory_bridge_and_error_redaction(monkeypatch):
    import base64
    from server.storage import add_memory, set_profile_fact

    jwt_hdr = base64.urlsafe_b64encode(b'{"alg":"HS256"}').decode("ascii").rstrip("=")
    jwt_fixture_one = f"{jwt_hdr}.secretpayload.sig123456"
    jwt_fixture_two = f"{jwt_hdr}.abc123.xyz987"

    add_memory("Catatan rahasia sk-proj-SecretMemory987654321 & OTP 882194", tags="test")
    set_profile_fact("api_note", f"Bearer {jwt_fixture_one}")

    err, found = _call_tool("geanz_memory_search", {"query": "SecretMemory", "limit": 10})
    assert not err
    raw_found = json.dumps(found)
    assert "SecretMemory987654321" not in raw_found
    assert "882194" not in raw_found
    assert "secretpayload" not in raw_found

    err, ext = _call_tool(
        "geanz_memory_extract_facts",
        {"text": "my name is sk-ant-api03-LeakedFactToken9988, favorite game is chess", "save": True},
    )
    assert not err
    assert not any("LeakedFactToken9988" in json.dumps(f) for f in ext["facts"])

    err, red = _call_tool(
        "geanz_security_redact",
        {
            "text": (
                f"Bearer supersecret_bearer_token_12345 jwt {jwt_fixture_two} "
                "https://admin:hunter222@api.geanz.test/v1 github_pat_11ABCDEFGH1234567890"
            )
        },
    )
    assert not err and red["changed"] is True
    for leaked in ("supersecret_bearer_token_12345", "abc123.xyz987", "hunter222", "11ABCDEFGH1234567890"):
        assert leaked not in red["redacted_text"]

    # Non-JSON bridge error/payload & exceptions must be redacted
    class LeakyFakeClient:
        def __init__(self, **kwargs):
            pass

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

        def get(self, url):
            class R:
                status_code = 502
                headers = {"content-type": "text/plain"}
                text = "Upstream error Bearer token_leaked_in_html_999999 and sk-liveKey123456789012"

            return R()

        def post(self, url, json=None, headers=None):
            raise RuntimeError("connect fail x-geanz-pin=774411 sk-errKey123456789012")

    monkeypatch.setenv("GEANZ_BRIDGE_URL", "http://127.0.0.1:8787")
    monkeypatch.setattr(geanz_mcp.httpx, "Client", LeakyFakeClient)
    err, st = _call_tool("geanz_bridge_status", {})
    assert not err
    assert "token_leaked_in_html_999999" not in str(st["payload"])
    assert "liveKey123456789012" not in str(st["payload"])

    err, cmd_err = _call_tool("geanz_send_device_command", {"command": "ping"})
    assert err
    assert "774411" not in cmd_err
    assert "errKey123456789012" not in cmd_err


def test_mcp_dual_engine_pure_python_fallback_parity(monkeypatch):
    monkeypatch.setattr(geanz_mcp, "_rust", None)

    for bad_url in (
        "https://[::ffff:127.0.0.1]/secret",
        "https://[::ffff:169.254.169.254]/latest",
        "https://[fc00::1]/api",
        "https://100.64.0.1/cgnat",
        "https://localhost/health",
        "https://host.internal/v1",
        "http://api.openai.com/v1",
    ):
        err, res = _call_tool("geanz_security_check_url", {"url": bad_url})
        assert not err and res["allowed"] is False, f"Fallback failed to block {bad_url}"

    err, ok_res = _call_tool("geanz_security_check_url", {"url": "https://api.openai.com/v1"})
    assert not err and ok_res["allowed"] is True

    err, red = _call_tool("geanz_security_redact", {"text": "OTP 849210 key AQ.AbCdEfGhIjKlMnOpQrStUvWx"})
    assert not err and "849210" not in red["redacted_text"] and "AbCdEfGhIjKlMnOpQrStUvWx" not in red["redacted_text"]

    xml = (
        '<hierarchy>'
        '<node text="Next > Confirm" content-desc="" class="android.widget.Button" package="com.demo" clickable="true" bounds="[100,200][300,280]" />'
        '<node text="secret-pin-999" password="true" class="android.widget.EditText" package="com.demo" clickable="true" bounds="[100,300][300,360]" />'
        '</hierarchy>'
    )
    err, ui = _call_tool("geanz_parse_ui_tree", {"xml": xml, "query": "next > confirm"})
    assert not err and ui["active_package"] == "com.demo" and ui["node_count"] == 1
    assert "secret-pin-999" not in ui["compact_tree"] and ui["matched_center"] == [200, 240]

    # Subprocess with GEANZ_DISABLE_RUST=1 must run cleanly with zero Rust dependency
    payload = "\n".join([
        json.dumps({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}}),
        json.dumps({"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "geanz_security_check_url", "arguments": {"url": "https://10.0.0.1/internal"}}}),
    ]) + "\n"
    proc = subprocess.run(
        [sys.executable, str(ROOT / "geanz_mcp.py")],
        input=payload,
        text=True,
        capture_output=True,
        env={**os.environ, "JARVIS_TESTING": "1", "GEANZ_DISABLE_RUST": "1"},
        timeout=15,
        check=True,
    )
    out_lines = [json.loads(line) for line in proc.stdout.strip().splitlines() if line.strip()]
    assert len(out_lines) == 2
    assert json.loads(out_lines[1]["result"]["content"][0]["text"])["allowed"] is False


def test_mcp_auth_read_only_scope_and_rate_limit(monkeypatch):
    # Read-only mode blocks mutations while permitting read-only tools
    monkeypatch.setenv("GEANZ_MCP_READ_ONLY", "1")
    err, blocked_cmd = _call_tool("geanz_send_device_command", {"command": "buka spotify"})
    assert err and "read-only" in blocked_cmd.lower()

    err, blocked_save = _call_tool("geanz_memory_extract_facts", {"text": "my name is Haseda", "save": True})
    assert err and "read-only" in blocked_save.lower()

    err, ok_ro = _call_tool("geanz_security_check_url", {"url": "https://api.openai.com/v1"})
    assert not err and ok_ro["allowed"] is True
    monkeypatch.delenv("GEANZ_MCP_READ_ONLY", raising=False)

    # Optional strict MCP token auth
    monkeypatch.setenv("GEANZ_MCP_AUTH_TOKEN", "strong-mcp-token-xyz")
    resp_unauth = geanz_mcp.handle_jsonrpc(
        {"jsonrpc": "2.0", "id": 31, "method": "tools/call", "params": {"name": "geanz_security_check_url", "arguments": {"url": "https://api.openai.com/v1"}}}
    )
    assert resp_unauth["result"]["isError"] is True
    assert "unauthorized" in resp_unauth["result"]["content"][0]["text"].lower()

    resp_auth = geanz_mcp.handle_jsonrpc(
        {
            "jsonrpc": "2.0",
            "id": 32,
            "method": "tools/call",
            "params": {
                "name": "geanz_security_check_url",
                "arguments": {"url": "https://api.openai.com/v1"},
                "_meta": {"auth_token": "strong-mcp-token-xyz"},
            },
        }
    )
    assert resp_auth["result"]["isError"] is False
    monkeypatch.delenv("GEANZ_MCP_AUTH_TOKEN", raising=False)

    # Non-finite timeout_sec must be rejected & rate limit must engage
    err, bad_timeout = _call_tool("geanz_bridge_status", {"timeout_sec": float("nan")})
    assert err

    geanz_mcp.reset_rate_limits()


def test_mcp_memory_search_is_strictly_readonly_when_fallback_db_missing(tmp_path, monkeypatch):
    # Even when server.storage is bypassed and no DB exists yet, geanz_memory_search must NOT create/mutate SQLite files.
    fake_db = tmp_path / "nonexistent_jarvis.db"
    monkeypatch.setattr(geanz_mcp, "_HAS_SERVER_STORAGE", False)
    monkeypatch.setattr(geanz_mcp, "_fallback_db_path", lambda: fake_db)
    err, res = _call_tool("geanz_memory_search", {"query": "anything", "limit": 5})
    assert not err
    assert res["memories"] == []
    assert res["profile_facts"] == []
    assert not fake_db.exists(), "Read-only geanz_memory_search created/mutated SQLite DB file!"


def test_mcp_readonly_site_packages_fallback_and_client_session(tmp_path, monkeypatch):
    import asyncio
    from mcp import ClientSession, StdioServerParameters
    from mcp.client.stdio import stdio_client

    # Non-writable ROOT_DIR (e.g. non-root container site-packages) must fall back to writable temp/data dir
    monkeypatch.delenv("GEANZ_MCP_DATA_DIR", raising=False)
    monkeypatch.setattr(geanz_mcp.os, "access", lambda *_a: False)
    db_p = geanz_mcp._fallback_db_path()
    assert str(geanz_mcp.ROOT_DIR) not in str(db_p)

    # Explicit GEANZ_MCP_DATA_DIR override must be respected
    custom_dir = tmp_path / "custom_data"
    monkeypatch.setenv("GEANZ_MCP_DATA_DIR", str(custom_dir))
    assert geanz_mcp._fallback_db_path().parent == custom_dir

    # Official mcp.ClientSession over stdio without Rust extension
    async def _roundtrip():
        params = StdioServerParameters(
            command=sys.executable,
            args=[str(ROOT / "geanz_mcp.py")],
            env={**os.environ, "JARVIS_TESTING": "1", "GEANZ_DISABLE_RUST": "1"},
        )
        async with stdio_client(params) as (read, write):
            async with ClientSession(read, write) as session:
                init = await session.initialize()
                assert init.serverInfo.name == "geanz_mcp"
                tools = await session.list_tools()
                assert len(tools.tools) == 7
                call_res = await session.call_tool("geanz_security_redact", {"text": "Bearer TokSecret123456"})
                assert "TokSecret123456" not in call_res.content[0].text
                resources = await session.list_resources()
                assert len(resources.resources) == 2
                res_read = await session.read_resource("geanz://server/capabilities")
                assert '"version": "7.4.1"' in res_read.contents[0].text
                prompts = await session.list_prompts()
                assert len(prompts.prompts) == 2
                prm = await session.get_prompt("geanz_android_bridge_workflow", {"task_goal": "cek baterai"})
                assert "geanz_bridge_status" in prm.messages[0].content.text

    asyncio.run(_roundtrip())
    monkeypatch.setenv("GEANZ_MCP_READ_RPM", "2")
    assert not _call_tool("geanz_security_check_url", {"url": "https://api.openai.com/v1"})[0]
    assert not _call_tool("geanz_security_check_url", {"url": "https://api.openai.com/v1"})[0]
    err3, rl_msg = _call_tool("geanz_security_check_url", {"url": "https://api.openai.com/v1"})
    assert err3 and "rate limit" in rl_msg.lower()
    geanz_mcp.reset_rate_limits()


def test_server_config_resolves_writable_data_dir(tmp_path, monkeypatch):
    from server import config as srv_config

    monkeypatch.delenv("GEANZ_MCP_DATA_DIR", raising=False)
    monkeypatch.setattr(srv_config.os, "access", lambda *_a: False)
    ro_dir = srv_config.resolve_data_dir(base_dir=tmp_path)
    assert str(tmp_path) not in str(ro_dir)
    assert ro_dir.name == "geanz_mcp_data"

    monkeypatch.setattr(srv_config.os, "access", lambda *_a: True)
    rw_dir = srv_config.resolve_data_dir(base_dir=tmp_path)
    assert rw_dir == tmp_path / "data"

    custom = tmp_path / "override_mcp"
    monkeypatch.setenv("GEANZ_MCP_DATA_DIR", str(custom))
    assert srv_config.resolve_data_dir(base_dir=tmp_path) == custom


def test_mcp_all_tools_expose_output_schema_and_routing_guidance():
    import asyncio

    fastmcp_tools = asyncio.run(geanz_mcp.mcp.list_tools())
    assert len(fastmcp_tools) == 7
    for t in fastmcp_tools:
        out_schema = t.outputSchema or {}
        assert out_schema.get("type") == "object", f"{t.name} missing FastMCP outputSchema"
        props = out_schema.get("properties") or {}
        assert props, f"{t.name} outputSchema must declare properties"
        for prop_name, prop_spec in props.items():
            assert prop_spec.get("description"), f"{t.name}.{prop_name} output field missing description"

    listing = geanz_mcp.handle_jsonrpc({"jsonrpc": "2.0", "id": 22, "method": "tools/list"})
    tools = listing["result"]["tools"]
    assert len(tools) == 7
    for t in tools:
        assert t.get("outputSchema", {}).get("type") == "object"

    resp = geanz_mcp.handle_jsonrpc(
        {
            "jsonrpc": "2.0",
            "id": 23,
            "method": "tools/call",
            "params": {"name": "geanz_security_check_url", "arguments": {"url": "https://api.openai.com/v1"}},
        }
    )
    assert resp is not None and not resp["result"]["isError"]
    assert resp["result"]["structuredContent"]["allowed"] is True


def test_mcp_resources_and_prompts_validation():
    import asyncio

    fastmcp_res = asyncio.run(geanz_mcp.mcp.list_resources())
    assert len(fastmcp_res) == 2
    fastmcp_prm = asyncio.run(geanz_mcp.mcp.list_prompts())
    assert len(fastmcp_prm) == 2

    res_list = geanz_mcp.handle_jsonrpc({"jsonrpc": "2.0", "id": 30, "method": "resources/list"})
    uris = {r["uri"] for r in res_list["result"]["resources"]}
    assert {"geanz://server/capabilities", "geanz://security/policy"}.issubset(uris)

    cap = geanz_mcp.handle_jsonrpc(
        {"jsonrpc": "2.0", "id": 31, "method": "resources/read", "params": {"uri": "geanz://server/capabilities"}}
    )
    assert cap["result"]["contents"][0]["mimeType"] == "application/json"
    assert '"7.4.1"' in cap["result"]["contents"][0]["text"]

    pol = geanz_mcp.handle_jsonrpc(
        {"jsonrpc": "2.0", "id": 32, "method": "resources/read", "params": {"uri": "geanz://security/policy"}}
    )
    assert "GEANZ_MCP_READ_ONLY" in pol["result"]["contents"][0]["text"]

    bad_res = geanz_mcp.handle_jsonrpc(
        {"jsonrpc": "2.0", "id": 33, "method": "resources/read", "params": {"uri": "file:///etc/passwd"}}
    )
    assert bad_res["error"]["code"] == -32602

    prm_list = geanz_mcp.handle_jsonrpc({"jsonrpc": "2.0", "id": 34, "method": "prompts/list"})
    pnames = {p["name"] for p in prm_list["result"]["prompts"]}
    assert {"geanz_security_audit_workflow", "geanz_android_bridge_workflow"}.issubset(pnames)

    audit = geanz_mcp.handle_jsonrpc(
        {
            "jsonrpc": "2.0",
            "id": 35,
            "method": "prompts/get",
            "params": {
                "name": "geanz_security_audit_workflow",
                "arguments": {"target_url": "https://user:secretpass@example.com/hook", "sample_text": "tok=abc"},
            },
        }
    )
    audit_txt = audit["result"]["messages"][0]["content"]["text"]
    assert "secretpass" not in audit_txt
    assert "geanz_security_check_url" in audit_txt

    missing_req = geanz_mcp.handle_jsonrpc(
        {"jsonrpc": "2.0", "id": 36, "method": "prompts/get", "params": {"name": "geanz_android_bridge_workflow", "arguments": {}}}
    )
    assert missing_req["error"]["code"] == -32602

    bad_kw = geanz_mcp.handle_jsonrpc(
        {"jsonrpc": "2.0", "id": 37, "method": "prompts/get", "params": {"name": "geanz_android_bridge_workflow", "arguments": {"task_goal": "ok", "evil": "x"}}}
    )
    assert bad_kw["error"]["code"] == -32602


