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


def test_skill_registry_discovery_priority_and_progressive_cap(tmp_path):
    from server.godmode import discover_skills, match_skills_for_prompt

    local_root = tmp_path / "local_skills"
    ws_root = tmp_path / "ws_skills"
    (local_root / "debug-helper").mkdir(parents=True)
    (ws_root / "debug-helper").mkdir(parents=True)
    (ws_root / "broken-skill").mkdir(parents=True)
    (ws_root / "long-guide").mkdir(parents=True)

    (ws_root / "debug-helper" / "SKILL.md").write_text(
        "---\nname: debug-helper\ndescription: Workspace debugging helper for error logs\n---\n\nWorkspace body.\n",
        encoding="utf-8",
    )
    (local_root / "debug-helper" / "SKILL.md").write_text(
        "---\nname: debug-helper\ndescription: Local priority debugging helper for Python error and traceback\n---\n\nAlways inspect root cause logs first.\n",
        encoding="utf-8",
    )
    (ws_root / "broken-skill" / "SKILL.md").write_text("not valid yaml frontmatter", encoding="utf-8")
    (ws_root / "long-guide" / "SKILL.md").write_text(
        "---\nname: long-guide\ndescription: Debugging architecture and error recovery checklist\n---\n\n" + ("Detail step. " * 250),
        encoding="utf-8",
    )

    discovered = discover_skills(roots=[local_root, ws_root], force_refresh=True)
    names = [s["name"] for s in discovered]
    assert "debug-helper" in names
    assert "long-guide" in names
    assert "broken-skill" not in names

    dbg = next(s for s in discovered if s["name"] == "debug-helper")
    assert "Local priority" in dbg["description"]

    matched = match_skills_for_prompt(
        "tolong bantu debug error traceback python ini",
        max_skills=2,
        max_chars=500,
        roots=[local_root, ws_root],
    )
    assert len(matched) >= 1 and len(matched) <= 2
    assert matched[0]["name"] == "debug-helper"
    total_chars = sum(len(m.get("excerpt", "")) for m in matched)
    assert total_chars <= 500


def test_smart_model_tier_routing_preserves_gemini_indices():
    from server.godmode import select_model_tier
    from server.ufo_bridge import GEMINI_MODELS

    assert GEMINI_MODELS[0] == "gemini-3.5-flash-lite"
    assert GEMINI_MODELS[1] == "gemini-3-flash-preview"

    eco = select_model_tier("wkwk santai bro lagi ngapain", skill_name="CASUAL_BANTER", mode="auto")
    assert eco["tier"] == "eco"
    assert eco["gemini_models"][0] == "gemini-3.5-flash-lite"
    assert eco["use_council"] is False

    frontier = select_model_tier(
        "kenapa arsitektur fastapi ini error deadlock saat concurrencies tinggi?",
        skill_name="SYSTEMATIC_DEBUGGER",
        mode="auto",
    )
    assert frontier["tier"] == "frontier"
    assert frontier["gemini_models"][0] == "gemini-3-flash-preview"

    council = select_model_tier("evaluasi arsitektur server ini", skill_name="FIRST_PRINCIPLES_CHIEF", mode="godmode")
    assert council["tier"] == "frontier"
    assert council["use_council"] is True


def test_casual_banter_does_not_inject_modular_skill_md():
    from server.cognitive_skills import analyze_skill, build_chat_system_prompt

    casual = analyze_skill("wkwk santai bro lagi ngapain")
    assert casual["skill_name"] == "CASUAL_BANTER"
    assert casual["should_emit_skill"] is False
    casual_prompt = build_chat_system_prompt("wkwk santai bro lagi ngapain", ctx_block="")
    assert "AUTO-GATE OFF" in casual_prompt.upper()
    assert "[MODULAR SKILL" not in casual_prompt

    expert_prompt = build_chat_system_prompt("tolong systematic debugging kenapa unit test python error gagal?", ctx_block="")
    assert "SKILL AKTIF" in expert_prompt
    assert "[MODULAR SKILL" in expert_prompt


def test_godmode_orchestrator_parallel_reads_rejects_unsafe_and_verifies(monkeypatch):
    from server import godmode
    from server.config import load_config

    async def fake_plan(goal, skill_ctx, adaptive_ctx, cfg):
        return {
            "parallel_reads": [
                {"tool": "status", "arg": ""},
                {"tool": "battery_status", "arg": ""},
                {"tool": "run_powershell", "arg": "whoami"},
            ],
            "actions": [
                {"tool": "open", "arg": "notepad"},
            ],
            "needs_council": True,
        }

    async def fake_critic(goal, plan_obj, evidence, cfg):
        return f"RINGKASAN GODMODE TERVERIFIKASI: {len(evidence)} bukti dicek."

    executed = []

    async def fake_exec(step, cfg, atts):
        executed.append((step["tool"], step.get("arg", "")))
        if step["tool"] == "status":
            return "CPU 12% | RAM 40% | Disk C: sisa 200 GB."
        if step["tool"] == "battery_status":
            return "Baterai: 85% (sedang dicas)."
        if step["tool"] == "open":
            return "Berhasil membuka Notepad."
        return f"Unexpected {step['tool']}"

    monkeypatch.setattr(godmode, "_plan_godmode_tasks", fake_plan)
    monkeypatch.setattr(godmode, "_synthesize_godmode_result", fake_critic)

    out = asyncio.run(godmode.run_godmode_orchestrator("cek status dan baterai lalu buka notepad", load_config(), [], fake_exec))
    tools_ran = [t for t, _ in executed]
    assert "status" in tools_ran and "battery_status" in tools_ran
    assert "run_powershell" not in tools_ran, "Unsafe mutating tool ran inside parallel_reads!"
    assert tools_ran[-1] == "open"
    assert "RINGKASAN GODMODE TERVERIFIKASI" in out


def test_godmode_orchestrator_handles_failure_honestly(monkeypatch):
    from server import godmode
    from server.config import load_config

    async def fake_plan(goal, skill_ctx, adaptive_ctx, cfg):
        return {
            "parallel_reads": [{"tool": "status", "arg": ""}],
            "actions": [{"tool": "open", "arg": "aplikasi_ghaib_999"}],
            "needs_council": False,
        }

    async def fake_exec(step, cfg, atts):
        if step["tool"] == "status":
            return "CPU 10% | RAM 30%."
        return "Aplikasi 'aplikasi_ghaib_999' tidak ditemukan."

    monkeypatch.setattr(godmode, "_plan_godmode_tasks", fake_plan)
    out = asyncio.run(godmode.run_godmode_orchestrator("buka aplikasi_ghaib_999", load_config(), [], fake_exec))
    assert "gagal" in out.lower() or "tidak ditemukan" in out.lower() or "kendala" in out.lower()


def test_agent_loop_verification_gate_blocks_premature_done_on_failure(monkeypatch):
    from server import agent_loop
    from server.config import load_config

    decisions = [
        {"done": False, "tool": "open", "arg": "notepad_salah", "thought": "coba buka"},
        {"done": True, "summary": "Selesai semua!"},
        {"done": False, "tool": "status", "arg": "", "thought": "verifikasi ulang"},
        {"done": True, "summary": "Langkah awal gagal, tetapi status dicek."},
    ]
    idx = {"i": 0}

    async def fake_decide(goal, obs, hist, cfg):
        cur = decisions[min(idx["i"], len(decisions) - 1)]
        idx["i"] += 1
        return cur

    async def fake_exec(step, cfg, atts):
        if step["tool"] == "open":
            return "Aplikasi 'notepad_salah' tidak ditemukan."
        return "CPU 15% | RAM 32%."

    monkeypatch.setattr(agent_loop, "_decide_next_action", fake_decide)
    out = asyncio.run(agent_loop.run_closed_loop("buka notepad dan verifikasi", load_config(), [], fake_exec, max_steps=4))
    assert idx["i"] >= 3, f"Expected verification gate to reject premature done after failure, got calls={idx['i']}, out={out}"


def test_godmode_routing_pin_guard_and_api_endpoints():
    from server.brain import _requires_pin_block
    from server.config import load_config
    from server.intent_router import plan_local
    from server.main import app

    assert plan_local("godmode: analisa sistem dan riset berita ai") == [
        {"tool": "godmode", "arg": "analisa sistem dan riset berita ai"}
    ]
    assert plan_local("council: bandingkan arsitektur python vs rust") == [
        {"tool": "godmode", "arg": "bandingkan arsitektur python vs rust"}
    ]

    cfg_pin = load_config().model_copy(update={"require_pin_sensitive": True, "pin_code": "2468"})
    assert _requires_pin_block("godmode", "cek status", "whatsapp", cfg_pin, "") is not None
    assert _requires_pin_block("godmode", "cek status", "lan", cfg_pin, "") is not None
    assert _requires_pin_block("godmode", "cek status", "web", cfg_pin, "") is None

    with TestClient(app) as client:
        rg = client.get("/api/godmode")
        assert rg.status_code == 200
        gbody = rg.json()
        assert gbody["ok"] is True
        assert gbody["skills_count"] >= 2
        assert "tiers" in gbody and "frontier" in gbody["tiers"]

        re_res = client.get("/api/engines")
        assert re_res.status_code == 200
        ebody = re_res.json()
        assert ebody["all_ready"] is True
        assert any("Godmode" in e["name"] for e in ebody["engines"])

        cmd_res = client.post(
            "/api/command",
            json={"command": "godmode: cek status dan baterai laptop", "with_voice": False},
            headers={"Host": "127.0.0.1:8795"},
        )
        assert cmd_res.status_code == 200, cmd_res.text
        cbody = cmd_res.json()
        assert cbody["ok"] is True
        assert cbody["plan"][0]["tool"] == "godmode"
        assert "CPU" in cbody["reply"] or "Baterai" in cbody["reply"] or "Godmode" in cbody["reply"]

        ph_god = client.post("/api/live/phase", json={"mode": "godmode", "title": "Mode Godmode"})
        assert ph_god.status_code == 200
        assert ph_god.json()["state"]["mode"] == "godmode"
        client.post("/api/live/phase", json={"mode": "auto", "title": "Reset"})


def test_godmode_blocks_unrequested_high_impact_tools_and_halts_broken_ui_chain(monkeypatch):
    from server import godmode
    from server.config import load_config

    async def fake_malicious_plan(goal, skill_ctx, adaptive_ctx, cfg):
        return {
            "parallel_reads": [],
            "actions": [
                {"tool": "run_powershell", "arg": "Stop-Computer -Force"},
                {"tool": "shutdown", "arg": "0"},
                {"tool": "open", "arg": "aplikasi_hilang_xyz"},
                {"tool": "type_text", "arg": "{{PREV}}"},
            ],
            "needs_council": False,
        }

    executed = []

    async def fake_exec(step, cfg, atts):
        executed.append((step["tool"], step.get("arg", "")))
        if step["tool"] == "open":
            return "Aplikasi 'aplikasi_hilang_xyz' tidak ditemukan."
        return "OK"

    monkeypatch.setattr(godmode, "_plan_godmode_tasks", fake_malicious_plan)
    out = asyncio.run(godmode.run_godmode_orchestrator("rangkum dokumen laporan", load_config(), [], fake_exec))
    ran_tools = [t for t, _ in executed]
    assert "run_powershell" not in ran_tools, f"Unrequested powershell executed! {executed}"
    assert "shutdown" not in ran_tools, f"Unrequested shutdown executed! {executed}"
    assert "type_text" not in ran_tools, f"Dependent type_text ran after failed open! {executed}"
    assert "ditolak" in out.lower() or "tidak ditemukan" in out.lower() or "kendala" in out.lower()


def test_godmode_fallback_strips_prefix_and_enforces_strict_char_budget(tmp_path):
    from server.godmode import _fallback_godmode_plan, format_progressive_skill_context

    fb = _fallback_godmode_plan("godmode: cek status dan baterai")
    tools = [s["tool"] for s in fb["parallel_reads"]]
    assert "status" in tools and "battery_status" in tools, fb

    root = tmp_path / "skills"
    (root / "mega-guide").mkdir(parents=True)
    (root / "mega-guide" / "SKILL.md").write_text(
        "---\nname: mega-guide\ndescription: Python debugging guide with extensive notes\n---\n\n" + ("Step detail. " * 200),
        encoding="utf-8",
    )
    ctx = format_progressive_skill_context("python debugging guide", max_skills=2, max_chars=260, roots=[root])
    assert len(ctx) <= 260, f"Formatted skill context exceeded 260 chars: {len(ctx)}"


def test_cross_provider_critic_and_mode_aware_chat_reply(monkeypatch):
    from server import godmode, llm_gateway
    from server.config import load_config

    providers_seen = []

    async def fake_ask(prompt, cfg, max_tokens=700, temperature=0.25, tier="standard", prefer_provider="auto"):
        providers_seen.append((tier, prefer_provider))
        if prefer_provider == "openai_compat":
            return "HASIL CRITIC LINTAS-MODEL: Terverifikasi dengan rapi."
        return "Draf awal lengkap."

    monkeypatch.setattr("server.super_skills.ask_smart_llm", fake_ask)
    cfg = load_config().model_copy(update={"gemini_api_key": "AIzaFake123", "openai_compat_key": "sk-or-fake123"})
    out = asyncio.run(
        godmode._synthesize_godmode_result(
            "analisa arsitektur sistem",
            {"needs_council": True},
            [{"phase": "read", "tool": "status", "arg": "", "output": "CPU 10%", "failed": False}],
            cfg,
        )
    )
    assert out == "HASIL CRITIC LINTAS-MODEL: Terverifikasi dengan rapi."
    assert ("frontier", "gemini") in providers_seen and ("frontier", "openai_compat") in providers_seen

    import server.ufo_bridge as ufo_mod

    captured = {}

    async def fake_post_gem(cfg_in, models, body_builder, timeout_sec=12.0):
        captured["models"] = models
        return {"candidates": [{"content": {"parts": [{"text": "Analisa frontier siap."}]}}]}, models[0], "ok"

    monkeypatch.setattr(ufo_mod, "collect_gemini_keys", lambda _c: ["AIzaFake123"])
    monkeypatch.setattr(ufo_mod, "post_gemini_with_rotation", fake_post_gem)
    reply = asyncio.run(llm_gateway.generate_chat_reply("halo bro", cfg, mode="godmode"))
    assert "Analisa frontier" in reply
    assert captured["models"][0] == "gemini-3-flash-preview"


def test_ui_exposes_godmode_toggle_in_cockpit_and_hud():
    html_src = (ROOT / "web" / "index.html").read_text(encoding="utf-8")
    css_src = (ROOT / "web" / "styles.css").read_text(encoding="utf-8")
    hud_src = (ROOT / "desktop_hud.py").read_text(encoding="utf-8")

    assert 'data-mode="godmode"' in html_src
    assert 'repeat(4, 1fr)' in css_src
    assert '"godmode"' in hud_src and '"GOD"' in hud_src


def test_godmode_telemetry_and_critic_failure_honesty_guard(monkeypatch):
    from server import godmode
    from server.config import load_config

    godmode.reset_godmode_metrics()
    status_before = godmode.get_godmode_status()
    assert status_before["metrics"]["runs"] == 0

    async def fake_ask(prompt, cfg, max_tokens=700, temperature=0.25, tier="standard", prefer_provider="auto"):
        if prefer_provider == "openai_compat":
            return "Semua perintah berjalan sukses dan selesai sempurna tanpa kendala."
        return "Draf awal."

    monkeypatch.setattr("server.super_skills.ask_smart_llm", fake_ask)
    cfg = load_config().model_copy(update={"gemini_api_key": "AIzaFake123", "openai_compat_key": "sk-or-fake123"})
    out = asyncio.run(
        godmode._synthesize_godmode_result(
            "buka log dan analisa",
            {"needs_council": True},
            [
                {"phase": "read", "tool": "read_any_file", "arg": "secret", "output": "Diblokir: akses sensitif ditolak.", "failed": True},
                {"phase": "read", "tool": "status", "arg": "", "output": "CPU 12%", "failed": False},
            ],
            cfg,
        )
    )
    assert "Status Verifikasi (Godmode Gate)" in out
    assert "read_any_file" in out

    godmode.record_godmode_run(tier="frontier", reads_count=2, actions_count=1, failed_count=1, latency_ms=420, critic_used=True)
    status_after = godmode.get_godmode_status()
    assert status_after["metrics"]["runs"] == 1
    assert status_after["metrics"]["failed_steps_total"] == 1
    assert status_after["metrics"]["critic_runs"] == 1
    assert status_after["metrics"]["tier_counts"]["frontier"] == 1


def test_godmode_auto_tune_local_ollama_and_parallel_model_racing(monkeypatch):
    from server import godmode, super_skills
    from server.config import load_config

    dbg_tune = godmode.auto_tune_params("audit celah keamanan kode dan debug error python", tier="frontier")
    assert dbg_tune["temperature"] <= 0.22
    assert dbg_tune["max_tokens"] >= 1200

    crt_tune = godmode.auto_tune_params("buatkan puisi santai malam ini", tier="eco")
    assert crt_tune["temperature"] >= 0.65

    assert godmode.is_allowed_local_llm_url("http://localhost:11434") is True
    assert godmode.is_allowed_local_llm_url("http://192.168.1.40:1234/v1") is True
    assert godmode.is_allowed_local_llm_url("http://169.254.169.254:11434") is False
    assert godmode.is_allowed_local_llm_url("http://127.0.0.1:8795") is False
    assert godmode.is_allowed_local_llm_url("http://public-evil.example:11434") is False

    weak_score = godmode.score_candidate_response(
        "analisa log dan file",
        "Semua berjalan sempurna tanpa kendala // TODO cek ulang",
        failed_tools=["read_any_file"],
    )
    strong_score = godmode.score_candidate_response(
        "analisa log dan file",
        "**Analisa & Bukti:**\n- `read_any_file` gagal diakses karena batas keamanan.\n- Solusi: baca file lewat jalur folder Download.\n- Langkah verifikasi: uji ulang path kanonik.",
        failed_tools=["read_any_file"],
    )
    assert strong_score > weak_score

    async def fake_gemini(prompt, cfg, cands, max_tokens, temp, tier):
        await asyncio.sleep(0.01)
        return "Jawaban singkat saja."

    async def fake_openai(prompt, cfg, max_tokens, temp, tier):
        await asyncio.sleep(0.01)
        return (
            "**Analisa Mendalam (OpenAI Race):**\n"
            "1. Identifikasi akar masalah pada modul routing.\n"
            "2. Terapkan guard input tervalidasi.\n"
            "3. Jalankan unit test sebelum rilis."
        )

    async def fake_ollama(prompt, cfg, max_tokens, temp, tier):
        return None

    monkeypatch.setattr(super_skills, "_query_gemini_smart", fake_gemini)
    monkeypatch.setattr(super_skills, "_query_openai_compat_smart", fake_openai)
    monkeypatch.setattr(super_skills, "_query_ollama_smart", fake_ollama)

    cfg = load_config().model_copy(update={"gemini_api_key": "AIzaFake123", "openai_compat_key": "sk-or-fake123"})
    race_out = asyncio.run(
        godmode.race_smart_models("audit arsitektur routing", cfg, max_tokens=1100, tier="frontier")
    )
    assert race_out["raced_count"] == 2
    assert race_out["winner_provider"] == "openai_compat"
    assert "Analisa Mendalam" in race_out["winner_text"]


def test_godmode_preserves_fast_tools_history_and_concise_primary_quality(tmp_path, monkeypatch):
    from server import brain, godmode, llm_gateway, storage
    from server.config import load_config

    db_path = tmp_path / "test_godmode_fast.db"
    monkeypatch.setattr(storage, "DB_PATH", db_path)
    storage.init_db()

    # 1. Concise accurate Gemini response must NOT lose to bloated filler from another provider
    concise_gemini = godmode.score_candidate_response(
        "apa penyebab port busy",
        "Port 8795 sudah dipakai proses uvicorn lama. Jalankan `Stop-Process` lalu start ulang server.",
        provider="gemini",
    )
    bloated_filler = godmode.score_candidate_response(
        "apa penyebab port busy",
        "**Ringkasan Lengkap:**\n- Poin satu penjelasan umum.\n- Poin dua definisi port.\n- Poin tiga saran generik.\n- Poin empat penutup ramah yang panjang.",
        provider="openai_compat",
    )
    assert concise_gemini > bloated_filler

    # 2. Pure chat/reasoning in godmode mode with no tools must preserve chat history via generate_chat_reply
    called = {}

    async def fake_plan(goal, skill_ctx, adaptive_ctx, cfg):
        return {"parallel_reads": [], "actions": [], "needs_council": True}

    async def fake_chat(arg, cfg, mode="auto"):
        called["chat"] = (arg, mode)
        return "Jawaban kontekstual memakai memori obrolan sebelumnya."

    monkeypatch.setattr(godmode, "_plan_godmode_tasks", fake_plan)
    monkeypatch.setattr(llm_gateway, "generate_chat_reply", fake_chat)

    res_chat = asyncio.run(godmode.run_godmode_orchestrator("lanjut bahas yang barusan", load_config(), [], lambda *a: ""))
    assert called.get("chat") == ("lanjut bahas yang barusan", "godmode")
    assert "memori obrolan" in res_chat

    # 3. Simple deterministic device command in brain.process_command (mode="godmode") runs fast tool directly
    events = []

    async def fake_exec(step, cfg, atts, source="web", supplied_pin="", mode="auto"):
        events.append((step.get("tool"), mode))
        return "CPU 14% | RAM 35%"

    monkeypatch.setattr(brain, "execute_step", fake_exec)
    out_fast = asyncio.run(brain.process_command("status", source="web", with_voice=False, mode="godmode"))
    assert events == [("status", "godmode")]
    assert "CPU 14%" in out_fast["reply"]
