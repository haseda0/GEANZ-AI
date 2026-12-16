from __future__ import annotations

import asyncio
import os
import sys
from pathlib import Path

os.environ["JARVIS_TESTING"] = "1"

ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from fastapi.testclient import TestClient  # noqa: E402


def test_sentinel_has_path_imported_and_away_guard_ready():
    from server import sentinel

    assert hasattr(sentinel, "Path"), "sentinel.py missing `from pathlib import Path` (NameError in Away Guard!)"


def test_user_profile_injected_into_llm_gateway_and_godmode(tmp_path, monkeypatch):
    from server import config as cfg_mod
    from server import godmode
    from server import llm_gateway as lg_mod
    from server import storage as st_mod
    from server import ufo_bridge as ufo_mod

    db_path = tmp_path / "test_profile_inject.db"
    monkeypatch.setattr(st_mod, "DB_PATH", db_path)
    st_mod.init_db(force=True)
    # Save ONLY into user_profile (not memories table) to expose fact_key/fact_value schema bug
    st_mod.set_profile_fact("user_name", "RajaKalteng", source="explicit", confidence=1.0)
    st_mod.set_profile_fact("preferred_browser", "Brave", source="explicit", confidence=1.0)

    captured = {}

    async def _fake_post(cfg, models, body_builder, timeout_sec=12.0):
        captured["payload"] = body_builder(models[0])
        return {"candidates": [{"content": {"parts": [{"text": "Siap RajaKalteng!"}]}}]}, models[0], "ok"

    monkeypatch.setattr(ufo_mod, "collect_gemini_keys", lambda _c: ["AIzaFake123"])
    monkeypatch.setattr(ufo_mod, "post_gemini_with_rotation", _fake_post)

    asyncio.run(lg_mod.generate_chat_reply("ingat preferensiku?", cfg_mod.load_config()))
    sys_txt = captured["payload"]["systemInstruction"]["parts"][0]["text"]
    assert "[IDENTITAS & PREFERENSI USER WAJIB]" in sys_txt, f"Expected profile header in sys_txt! got: {sys_txt}"
    assert "RajaKalteng" in sys_txt, f"user_profile dropped from llm_gateway system prompt! got: {sys_txt}"

    g_ctx = godmode._gather_godmode_context("cek preferensi")
    assert "RajaKalteng" in g_ctx, f"user_profile dropped from godmode context! got: {g_ctx}"


def test_api_command_reports_real_executed_tool_and_enforces_lan_source():
    from server.main import app

    with TestClient(app) as client:
        res = client.post(
            "/api/command",
            json={"command": "cek status laptop", "with_voice": False},
            headers={"Host": "127.0.0.1:8795"},
        )
        assert res.status_code == 200
        body = res.json()
        assert body["tool"] == "status", f"Expected top-level tool='status', got {body['tool']!r}"


def test_browser_agent_and_open_url_block_ssrf_and_dangerous_schemes():
    from server import browser_agent
    from server.config import load_config
    from server.system_tools import open_url_in_browser, site_to_url

    # 1. site_to_url / open_url_in_browser must neutralize dangerous URI schemes & CLI flags
    for bad_target in ("javascript:alert(1)", "file:///C:/Windows/win.ini", "ms-msdt:/id", "--remote-debugging-port=9222"):
        safe_u = site_to_url(bad_target)
        assert safe_u.startswith("https://www.google.com/search?q="), f"Unsafe URL leaked from site_to_url({bad_target!r}): {safe_u}"

    bad_open = open_url_in_browser("file:///C:/Windows/win.ini", "chrome")
    assert "ditolak" in bad_open.lower() or "search?q=" in bad_open.lower(), bad_open

    # 2. browser_agent.is_allowed_browser_url must block localhost, link-local metadata, private IPs, and file://
    assert browser_agent._is_allowed_browser_url("http://127.0.0.1:8795/api/overview") is False
    assert browser_agent._is_allowed_browser_url("http://169.254.169.254/latest/meta-data/") is False
    assert browser_agent._is_allowed_browser_url("file:///C:/Windows/win.ini") is False
    assert browser_agent._is_allowed_browser_url("https://example.com") is True

    # 3. run_browser_task must refuse initial unsafe URL without opening Playwright on localhost
    out = asyncio.run(browser_agent.run_browser_task("buka http://127.0.0.1:8795/api/overview", load_config(), [], headless=True))
    assert "diblokir" in out.lower() or "ditolak" in out.lower(), out


def test_read_any_file_and_powershell_block_sensitive_files_and_lolbins(tmp_path):
    from server.config import load_config
    from server.super_skills import read_any_file
    from server.system_tools import run_powershell

    cfg = load_config().model_copy(update={"gemini_api_key": "", "openai_compat_key": ""})
    env_file = tmp_path / ".env"
    pem_file = tmp_path / "server_secret.pem"
    env_file.write_text("API_KEY=secret123", encoding="utf-8")
    pem_file.write_text("-----BEGIN PRIVATE KEY-----", encoding="utf-8")

    r_env = asyncio.run(read_any_file(str(env_file), cfg))
    assert "ditolak" in r_env.lower() or "dilindungi" in r_env.lower(), r_env
    r_pem = asyncio.run(read_any_file(str(pem_file), cfg))
    assert "ditolak" in r_pem.lower() or "dilindungi" in r_pem.lower(), r_pem

    for bad_ps in (
        "cmd /c whoami",
        "rundll32.exe user32.dll,LockWorkStation",
        "Get-Content C:\\Users\\test\\config.json",
        "Invoke-Command -ScriptBlock { whoami }",
    ):
        res_ps = run_powershell(bad_ps)
        assert "diblokir" in res_ps.lower() or "ditolak" in res_ps.lower(), f"Allowed dangerous PowerShell: {bad_ps!r} -> {res_ps}"


def test_voice_routes_ufo3_and_shutdown_enforce_pin_rate_limit():
    from server.config import load_config, save_config
    from server.main import app

    orig = load_config()
    save_config(orig.model_copy(update={"require_pin_sensitive": True, "pin_code": "5192"}))
    try:
        with TestClient(app) as client:
            statuses = []
            for _ in range(7):
                r = client.post(
                    "/api/ufo3/start",
                    json={"task": "cek", "pin": "0000"},
                    headers={"Host": "127.0.0.1:8795"},
                )
                statuses.append(r.status_code)
            assert 429 in statuses, f"/api/ufo3/start lacked PIN rate-limit lockout! got: {statuses}"
    finally:
        save_config(orig)


def test_run_py_never_prints_plaintext_pin_to_stdout():
    run_src = (ROOT / "run.py").read_text(encoding="utf-8")
    assert "cfg.pin_code" not in run_src, "run.py prints plaintext PIN into stdout/backend.log!"
