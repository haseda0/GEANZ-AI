import asyncio
import os
import sys
from pathlib import Path

os.environ.setdefault("JARVIS_TESTING", "1")

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from fastapi.testclient import TestClient  # noqa: E402

import server.config as cfg_mod  # noqa: E402
import server.learning_engine as le_mod  # noqa: E402
import server.llm_gateway as lg_mod  # noqa: E402
import server.main as main_mod  # noqa: E402
import server.semantic_memory as sm_mod  # noqa: E402
import server.storage as st_mod  # noqa: E402


def _isolate_temp_db(tmp_path: Path, monkeypatch) -> Path:
    db_path = tmp_path / "test_geanz_upgrade.db"
    monkeypatch.setattr(st_mod, "DB_PATH", db_path)
    st_mod.init_db(force=True)
    return db_path


def test_config_path_isolated_under_jarvis_testing():
    assert cfg_mod.CONFIG_PATH.name == "config_test.json"
    assert cfg_mod.HUD_TOKEN_PATH.name == ".local_hud_token_test"


def test_extract_user_facts_zero_llm_and_profile_export(tmp_path, monkeypatch):
    _isolate_temp_db(tmp_path, monkeypatch)
    facts = st_mod.extract_and_save_user_facts("namaku Lan, pakai browser Brave ya")
    keys = {f[0]: f[1] for f in facts}
    assert keys.get("user_name") == "Lan"

    exported = st_mod.export_profile_map()
    assert exported["user_name"]["value"] == "Lan"
    assert any(row["key"] == "user_name" and row["value"] == "Lan" for row in st_mod.list_profile_facts(limit=10))

    profane = st_mod.extract_and_save_user_facts("namaku Haseda bangsattt")
    assert {f[0]: f[1] for f in profane}.get("user_name") == "Haseda"
    pure_insult = st_mod.extract_and_save_user_facts("namaku anjing bangsat")
    assert pure_insult == []


def test_fts5_memory_search_and_punctuation_safety(tmp_path, monkeypatch):
    _isolate_temp_db(tmp_path, monkeypatch)
    st_mod.add_memory("Nama panggilan user adalah Lan dan suka kopi hitam", "profile")
    st_mod.add_memory("Jadwal meeting senin jam 9 pagi", "work")

    hits = st_mod.list_memories(query="Lan", limit=10)
    assert any("Lan" in h["content"] for h in hits)

    safe_hits = st_mod.list_memories(query="Lan?! * (OR)", limit=10)
    assert any("Lan" in h["content"] for h in safe_hits)


def test_profile_api_roundtrip_and_sync(tmp_path, monkeypatch):
    _isolate_temp_db(tmp_path, monkeypatch)
    with TestClient(main_mod.app) as client:
        r_post = client.post(
            "/api/profile",
            json={"facts": {"user_name": {"value": "Lan", "importance": 3}}},
            headers={"Host": "127.0.0.1:8795"},
        )
        assert r_post.status_code == 200, r_post.text
        assert r_post.json()["profile"]["user_name"]["value"] == "Lan"

        r_get = client.get("/api/profile", headers={"Host": "127.0.0.1:8795"})
        assert r_get.status_code == 200
        assert r_get.json()["profile"]["user_name"]["value"] == "Lan"

        r_ping = client.get("/api/ping", headers={"Host": "127.0.0.1:8795"})
        assert r_ping.status_code == 200
        assert "tls_spki_pin" in r_ping.json()


def test_rust_geanz_core_bm25_and_decay_wired(tmp_path, monkeypatch):
    _isolate_temp_db(tmp_path, monkeypatch)
    sid = st_mod.upsert_learned_skill(
        trigger_phrase="buka browser favorit",
        canonical_intent="buka brave",
        steps=[{"tool": "open", "arg": "brave"}],
        category="taught",
        confidence=0.9,
        success_delta=2,
    )
    st_mod.touch_learned_skill(sid, success=False)
    updated = [s for s in st_mod.list_learned_skills(limit=10) if s["id"] == sid][0]
    assert updated["fail_count"] == 1
    assert updated["confidence"] < 0.9

    st_mod.record_failure_lesson(
        command_pattern="gagal buka chrome karena path salah",
        tool_name="open",
        error_summary="Aplikasi tidak ditemukan",
        avoidance_hint="Pakai brave atau search_all_drives",
    )
    ctx = le_mod.build_adaptive_context("gagal buka chrome")
    assert "Pakai brave" in ctx


def test_purge_poisoned_semantic_episodes_removes_error_boilerplate(tmp_path, monkeypatch):
    vec_db = tmp_path / "test_vec_purge.db"
    monkeypatch.setattr(sm_mod, "VEC_DB_PATH", vec_db)
    monkeypatch.setattr(sm_mod, "_INITIALIZED_VEC_PATH", None)
    sm_mod.init_vec_db(force=True)
    with sm_mod._vec_tx() as conn:
        conn.execute(
            "INSERT INTO vec_docs (kind, ref_id, text, meta_json, created_at) VALUES (?, ?, ?, '{}', '2026-01-01T00:00:00')",
            ("episode", "bad1", "namaku lan | aksi=status | hasil=jam sekarang"),
        )
        conn.execute(
            "INSERT INTO vec_docs (kind, ref_id, text, meta_json, created_at) VALUES (?, ?, ?, '{}', '2026-01-01T00:00:01')",
            ("episode", "good1", "Nama panggilan user adalah Lan dan suka kopi hitam"),
        )
        conn.execute(
            "INSERT INTO vec_docs (kind, ref_id, text, meta_json, created_at) VALUES (?, ?, ?, '{}', '2026-01-01T00:00:02')",
            ("episode", "bad2", "siapa namaku | aksi=chat | hasil=Maaf, model AI sedang sibuk sementara"),
        )
    removed = sm_mod.purge_poisoned_semantic_episodes()
    assert removed == 2
    with sm_mod._vec_tx() as conn:
        remaining = [r["ref_id"] for r in conn.execute("SELECT ref_id FROM vec_docs WHERE kind = 'episode'").fetchall()]
    assert remaining == ["good1"]


def test_generate_chat_reply_includes_multiturn_history(tmp_path, monkeypatch):
    _isolate_temp_db(tmp_path, monkeypatch)
    st_mod.extract_and_save_user_facts("namaku Lan")
    st_mod.log_command(
        source="chat",
        command_text="besok ingatkan aku olahraga jam 7",
        plan=[{"tool": "chat", "arg": ""}],
        result_text="Siap Lan, besok olahraga jam 7 ya!",
        status="ok",
    )

    captured = {}

    async def _fake_post_gemini(cfg, models, body_builder, timeout_sec=12.0):
        captured["payload"] = body_builder(models[0])
        return {"candidates": [{"content": {"parts": [{"text": "Namamu Lan!"}]}}]}, models[0], "ok"

    import server.ufo_bridge as ufo_mod

    monkeypatch.setattr(ufo_mod, "collect_gemini_keys", lambda _cfg: ["AIzaFakeTestKey12345"])
    monkeypatch.setattr(ufo_mod, "post_gemini_with_rotation", _fake_post_gemini)

    reply = asyncio.run(lg_mod.generate_chat_reply("siapa namaku?", cfg_mod.load_config()))
    assert "Lan" in reply
    assert len(captured["payload"]["contents"]) >= 3
    assert "Lan" in captured["payload"]["systemInstruction"]["parts"][0]["text"]
