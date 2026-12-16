from __future__ import annotations

import asyncio
import os
import sys
from pathlib import Path

os.environ["JARVIS_TESTING"] = "1"

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from fastapi.testclient import TestClient

from server.brain import plan_local, process_command
from server.config import load_config
from server.main import app
from server.storage import add_memory, list_memories, save_macro
from server.system_tools import (
    check_ufo3_status,
    discover_installed_apps,
    get_telemetry,
    get_wifi_status,
    list_installed_apps,
    list_open_windows,
    list_top_processes,
    open_target,
    take_screenshot,
)


def test_multistep_and_macros():
    plan = plan_local("bersihkan ram dan cek status lalu screenshot")
    tools = [s["tool"] for s in plan]
    assert tools == ["clean_ram", "status", "screenshot"], f"Got {tools}"

    p2 = plan_local("buka notepad dan tulis haseda ganteng")
    assert p2 == [{"tool": "open", "arg": "notepad"}, {"tool": "type_text", "arg": "haseda ganteng"}], f"Got {p2}"

    p3 = plan_local("cari di google resep kopi lalu tekan enter")
    assert [s["tool"] for s in p3] == ["google_search", "hotkey"], f"Got {p3}"

    p4 = plan_local("putar lagu coldplay yellow")
    assert p4 == [{"tool": "play_music", "arg": "lagu coldplay yellow"}], f"Got {p4}"

    save_macro("Mode Malam Test", "mode malam test", ["brightness 50", "cek status"])
    macro_plan = plan_local("jalankan mode malam test")
    assert [s["tool"] for s in macro_plan] == ["brightness", "status"]


def test_memory_and_ufo3():
    cfg = load_config()
    ufo = check_ufo3_status(cfg)
    assert ufo["installed"] is True, f"UFO 3 not detected: {ufo}"

    mid = add_memory("Test memori Jarvis 9988", tags="test")
    assert mid > 0
    mems = list_memories("9988")
    assert len(mems) >= 1

    tel = get_telemetry()
    assert tel["ram_total_gb"] > 0

    try:
        shot = take_screenshot()
        assert shot.exists() and shot.stat().st_size > 1000
        has_shot = True
    except RuntimeError:
        has_shot = False
    return has_shot


def test_command_pipeline_and_api(has_shot: bool = False):
    res = asyncio.run(
        process_command("cek status dan ingat jadwal olahraga", source="test", with_voice=True)
    )
    assert res["ok"] is True
    assert len(res["plan"]) == 2
    assert "CPU" in res["reply"]
    assert res["has_voice"] is True

    with TestClient(app) as client:
        assert client.get("/").status_code == 200
        assert client.get("/static/styles.css").status_code == 200
        assert client.get("/static/app.js").status_code == 200
        ov = client.get("/api/overview").json()
        assert ov["ufo3"]["installed"] is True
        assert client.get("/api/media/voice").status_code == 200
        if has_shot:
            assert client.get("/api/media/screenshot").status_code == 200


def test_upgraded_skills():
    apps = discover_installed_apps(force_refresh=True)
    assert len(apps) > 5, f"Expected installed apps catalog, got {len(apps)}"
    listed = list_installed_apps()
    assert "Aplikasi terinstal" in listed

    miss = open_target("aplikasi yang pasti tidak ada 99999")
    assert "tidak ditemukan" in miss.lower(), f"Expected honest missing app message, got: {miss}"

    assert plan_local("daftar aplikasi") == [{"tool": "list_apps", "arg": ""}]
    assert plan_local("daftar jendela") == [{"tool": "list_windows", "arg": ""}]
    assert plan_local("cek wifi") == [{"tool": "wifi_status", "arg": ""}]
    assert plan_local("proses boros ram") == [{"tool": "top_processes", "arg": ""}]
    assert plan_local("minimize chrome") == [{"tool": "manage_window", "arg": "minimize|||chrome"}]
    assert plan_local("scroll ke bawah") == [{"tool": "scroll_screen", "arg": "down"}]
    assert plan_local("kosongkan recycle bin") == [{"tool": "empty_recycle_bin", "arg": ""}]
    assert plan_local("tidurkan laptop") == [{"tool": "sleep_pc", "arg": ""}]
    assert plan_local("lihat tombol di layar") == [{"tool": "ui_inspect", "arg": ""}]
    assert plan_local("klik Blank document") == [{"tool": "ui_click", "arg": "Blank document"}]
    assert plan_local("Buka notepad dan tuliskan cuaca hari ini") == [
        {"tool": "open", "arg": "notepad"},
        {"tool": "type_text", "arg": "cuaca hari ini"},
    ]
    assert plan_local("Tulis di notepad") == [{"tool": "focus", "arg": "notepad"}]
    assert plan_local("Matikan musik di YouTube") == [{"tool": "media", "arg": "pause"}]
    assert plan_local("Tutup semua tab") == [{"tool": "hotkey", "arg": "ctrl+shift+w"}]
    assert plan_local("agent: buka word dan klik Blank document") == [
        {"tool": "agent_loop", "arg": "buka word dan klik Blank document"}
    ]

    from server import agent_loop

    calls = []
    async def fake_decide(goal, obs, hist, cfg):
        if len(hist) == 0:
            return {"done": False, "tool": "status", "arg": "", "thought": "cek status dulu"}
        return {"done": True, "summary": f"Selesai {len(hist)} langkah"}

    async def fake_exec(step, cfg, atts):
        calls.append(step["tool"])
        return "CPU OK"

    orig_decide = agent_loop._decide_next_action
    agent_loop._decide_next_action = fake_decide
    try:
        out_loop = asyncio.run(agent_loop.run_closed_loop("cek laptop", load_config(), [], fake_exec, max_steps=3))
        assert out_loop == "Selesai 1 langkah", f"Got {out_loop}"
        assert calls == ["status"]
    finally:
        agent_loop._decide_next_action = orig_decide

    assert isinstance(list_open_windows(), str)
    assert "RAM" in list_top_processes() or "Tidak ada" in list_top_processes()
    assert isinstance(get_wifi_status(), str)


    from server.brain import _build_brain_context

    ctx_str = _build_brain_context()
    assert "Test memori Jarvis 9988" in ctx_str or "Riwayat 5 perintah terakhir" in ctx_str, f"Unexpected ctx: {ctx_str}"

    assert plan_local("web: buka example.com dan baca isinya") == [
        {"tool": "browser_task", "arg": "buka example.com dan baca isinya"}
    ]

    from server import browser_agent

    async def fake_browser_decide(goal, dom, hist, cfg):
        return {"done": True, "summary": f"Judul: {dom.get('title', '')}"}

    orig_bd = browser_agent._decide_browser_action
    browser_agent._decide_browser_action = fake_browser_decide
    try:
        atts = []
        out_b = asyncio.run(
            browser_agent.run_browser_task(
                "buka https://example.com", load_config(), atts, max_steps=2, headless=True
            )
        )
        assert "Example Domain" in out_b, f"Unexpected browser output: {out_b}"
        assert len(atts) == 1 and Path(atts[0]).exists(), f"Expected browser screenshot, got {atts}"
    finally:
        browser_agent._decide_browser_action = orig_bd

    import tempfile
    from server.skills_pack import disk_usage_all, generate_password, organize_downloads, system_uptime

    assert plan_local("rapikan downloads") == [{"tool": "organize_downloads", "arg": ""}]
    assert plan_local("cari file besar") == [{"tool": "find_large_files", "arg": ""}]
    assert plan_local("zip file laporan") == [{"tool": "zip_file", "arg": "laporan"}]
    assert plan_local("cek penyimpanan") == [{"tool": "disk_usage", "arg": ""}]
    assert plan_local("cek uptime") == [{"tool": "uptime", "arg": ""}]
    assert plan_local("speedtest") == [{"tool": "speedtest", "arg": ""}]
    assert plan_local("salin ke clipboard halo dunia") == [{"tool": "copy_clipboard", "arg": "halo dunia"}]
    assert plan_local("buat password 12") == [{"tool": "gen_password", "arg": "12"}]

    with tempfile.TemporaryDirectory() as td:
        p_td = Path(td)
        (p_td / "foto.png").write_bytes(b"123")
        (p_td / "doc.pdf").write_bytes(b"456")
        res_org = organize_downloads(p_td)
        assert "2 file dipindahkan" in res_org, f"Got {res_org}"
        assert (p_td / "Gambar" / "foto.png").exists()
        assert (p_td / "Dokumen" / "doc.pdf").exists()

    assert "Drive" in disk_usage_all()
    assert "menyala" in system_uptime()
    assert "Password acak" in generate_password(12)

    assert plan_local("menu") == [{"tool": "wa_menu", "arg": ""}]
    assert plan_local("1") == [{"tool": "status", "arg": ""}]
    assert plan_local("2") == [{"tool": "screenshot", "arg": ""}]
    assert plan_local("4") == [{"tool": "organize_downloads", "arg": ""}]
    assert plan_local("Ambil foto") == [{"tool": "screenshot", "arg": ""}]
    assert plan_local("Fotonyaa") == [{"tool": "screenshot", "arg": ""}]
    assert plan_local("Kirimkan screenshot") == [{"tool": "screenshot", "arg": ""}]
    assert plan_local("Buka kamera dan ambil foto dan kirimkan ke aku hasilnya") == [{"tool": "camera_photo", "arg": ""}]
    assert plan_local("foto kamera") == [{"tool": "camera_photo", "arg": ""}]
    assert plan_local("mana gambarnya") == [{"tool": "resend_last", "arg": ""}]
    assert plan_local("kirimkan hasilnya") == [{"tool": "resend_last", "arg": ""}]
    assert plan_local("buka youtube di brave") == [{"tool": "open_in_browser", "arg": "youtube|||brave"}]
    assert plan_local("Buka YouTube di Brave dong") == [{"tool": "open_in_browser", "arg": "youtube|||brave"}]
    assert plan_local("buka youtube di bravee bbrosser") == [{"tool": "open_in_browser", "arg": "youtube|||brave"}]
    assert plan_local("buka catatan yang kemarin ku simpan")[0]["tool"] == "chat"


def test_audit_hardening():
    from server import storage
    from server.wa_bridge import _SENT_MESSAGES, _is_own_message, _pick_input

    assert storage.DB_PATH.name == "jarvis_test.db", f"Expected test db, got {storage.DB_PATH}"

    mock_inputs = [
        {"idx": 0, "accept": "*", "txt": "dokumen"},
        {"idx": 1, "accept": "image/*,video/mp4,video/3gpp,video/quicktime", "txt": "foto & video"},
        {"idx": 2, "accept": "image/webp,image/png,image/jpeg,image/gif", "txt": "stiker baru"},
    ]
    assert _pick_input(mock_inputs, is_img=True) == 1
    assert _pick_input(mock_inputs, is_img=False) == 0
    # Never fall back to sticker-only input
    assert _pick_input([mock_inputs[2]], is_img=True) == -1

    # _is_own_message must NOT swallow short user commands like "1" or "ss"
    _SENT_MESSAGES.add("[JARVIS] Menu 1. Cek Status ss")
    _SENT_MESSAGES.add("kamera")
    assert _is_own_message("1") is False
    assert _is_own_message("ss") is False
    assert _is_own_message("Kamera") is True
    assert _is_own_message("[JARVIS] halo") is True

    from server.system_tools import _CLOSE_ALIASES
    assert "windowscamera" in _CLOSE_ALIASES["kamera"]
    assert "chrome" in _CLOSE_ALIASES["croms"]

    # Real user phrases from logs 480-499 that previously misfired
    assert plan_local("Putar di YouTube suara hujan yang deras") == [
        {"tool": "play_music", "arg": "di YouTube suara hujan yang deras"}
    ]
    assert plan_local("Volume lima") == [{"tool": "volume", "arg": "5"}]
    assert plan_local("Buka cerita horor di YouTube") == [{"tool": "play_music", "arg": "cerita horor"}]
    assert plan_local("Matikan YouTube") == [{"tool": "close", "arg": "youtube"}]
    assert plan_local("Hentikan YouTube") == [{"tool": "close", "arg": "youtube"}]
    assert plan_local("Mulai ulang laptop") == [{"tool": "restart_pc", "arg": "1"}]
    assert plan_local("Tutup semua aplikasi yg terbuka") == [{"tool": "manage_window", "arg": "close_all_safe|||"}]
    assert plan_local("Tutup croms") == [{"tool": "close", "arg": "croms"}]
    assert any(s["tool"] == "clean_ram" for s in plan_local("Bersihkan pecah dan juga refresh laptop reverse RAM"))
    assert plan_local("diagnosa laptop") == [{"tool": "full_diagnostics", "arg": ""}]
    assert plan_local("baca teks layar") == [{"tool": "ocr_screen", "arg": ""}]
    assert plan_local("cek baterai") == [{"tool": "battery_status", "arg": ""}]

    # Security guard + secret masking
    client = TestClient(app)
    diag_res = client.post("/api/command", json={"command": "diagnosa laptop", "with_voice": False})
    assert diag_res.status_code == 200 and "DIAGNOSA LENGKAP SISTEM" in diag_res.json()["reply"]
    ov = client.get("/api/overview")
    assert ov.status_code == 200
    cfg_pub = ov.json()["config"]
    for k in ("gemini_api_key", "openai_compat_key", "pin_code"):
        val = cfg_pub.get(k, "")
        if val:
            assert "••••" in val, f"Secret {k} leaked unmasked!"

    # Foreign Origin on POST must be blocked with 403
    bad = client.post(
        "/api/command",
        json={"command": "status", "with_voice": False},
        headers={"Origin": "https://evil.example.com"},
    )
    assert bad.status_code == 403, f"Expected 403 for foreign Origin, got {bad.status_code}"


def test_ufo_bridge_and_voice_routes():
    from server.brain import plan_local
    from server.ufo_bridge import GEMINI_MODELS
    from server.voice_routes import _clean_transcript

    assert "gemini-flash-lite-latest" in GEMINI_MODELS
    assert "gemini-3.5-flash-lite" in GEMINI_MODELS
    assert plan_local("pakai ufo buka notepad") == [{"tool": "ufo3", "arg": "buka notepad"}]
    assert plan_local("ufo: rapikan desktop") == [{"tool": "ufo3", "arg": "rapikan desktop"}]
    assert plan_local("carikan video lucu di youtube") == [{"tool": "youtube_search", "arg": "lucu"}]
    assert plan_local("buka notepad dan tuliskan puisi singkat") == [{"tool": "chat", "arg": "buka notepad dan tuliskan puisi singkat"}]
    assert _clean_transcript("Hai Jarvis buka chrome") == "buka chrome"
    assert _clean_transcript("Hai Geanz cek baterai") == "cek baterai"
    assert _clean_transcript("Hay Geanz, status.") == "status"
    assert _clean_transcript("Oke Geanz, cek baterai") == "cek baterai"
    assert _clean_transcript("buka YouTube.") == "buka YouTube"

    client = TestClient(app)
    res_fast = client.post("/api/command", json={"command": "cek baterai", "with_voice": False, "mode": "ufo", "defer_voice": True})
    assert res_fast.status_code == 200 and res_fast.json()["plan"][0]["tool"] == "battery_status"
    live = client.get("/api/live/state")
    assert live.status_code == 200
    body = live.json()
    assert "phase" in body and "ufo3" in body and body["ufo3"]["installed"] is True

    ph = client.post("/api/live/phase", json={"phase": "listening", "mode": "ufo", "title": "Tes Mic"})
    assert ph.status_code == 200 and ph.json()["state"]["mode"] == "ufo"
    client.post("/api/live/phase", json={"phase": "idle", "mode": "auto", "title": "Reset"})


def test_voice_ready_and_super_learning():
    import asyncio
    import tempfile
    from pathlib import Path
    from server.brain import _sapi_tts_wav_sync, plan_local, process_command
    from server.config import load_config
    from server.learning_engine import build_adaptive_context, match_learned_skill
    from server.super_skills import create_rich_document, file_operation, power_system_control, read_any_file, search_all_drives
    from server.ufo_bridge import ActivityBus, extract_gemini_text

    # 0. Verify multi-part Gemini response concatenation (prevents single-part "Halo!" truncation)
    sample_gem = {
        "candidates": [
            {"content": {"parts": [{"text": "Halo!"}, {"text": " Python unggul di AI dan kecepatan dev.", "thoughtSignature": "abc"}]}}
        ]
    }
    assert extract_gemini_text(sample_gem) == "Halo! Python unggul di AI dan kecepatan dev."

    # 1. Regression check: ActivityBus.emit MUST include has_voice & voice_file in SSE payload
    bus = ActivityBus()
    loop = asyncio.new_event_loop()
    q = bus.subscribe(loop)
    try:
        bus.emit(phase="speaking", title="Suara Siap", detail="Halo", kind="voice_ready", has_voice=True, voice_file="C:\\fake\\reply.mp3")
        ev = loop.run_until_complete(asyncio.wait_for(q.get(), timeout=1.0))
        assert ev["kind"] == "voice_ready"
        assert ev["has_voice"] is True
        assert ev["voice_file"] == "C:\\fake\\reply.mp3"
        assert ev["voice_seq"] == 1
    finally:
        bus.unsubscribe(loop, q)
        loop.close()

    # 2. Offline SAPI TTS WAV fallback check
    with tempfile.TemporaryDirectory() as td:
        wav_p = Path(td) / "test_sapi.wav"
        res_wav = _sapi_tts_wav_sync("Tes suara Geanz berhasil.", wav_p)
        assert res_wav is not None and res_wav.exists() and res_wav.stat().st_size > 1500
        assert res_wav.read_bytes()[:4] == b"RIFF"

        # 3. Rich DOCX + XLSX creation & roundtrip reader without opening GUI in tests
        import docx
        import openpyxl

        doc_p = Path(td) / "uji_laporan.docx"
        d = docx.Document()
        d.add_heading("Laporan Tes GEANZ", level=1)
        d.add_paragraph("Target Papua bulan Desember sangat positif.")
        d.save(str(doc_p))

        xls_p = Path(td) / "uji_data.xlsx"
        wb = openpyxl.Workbook()
        ws = wb.active
        ws.append(["Kota", "Status"])
        ws.append(["Jayapura", "Lancar"])
        wb.save(str(xls_p))

        cfg = load_config()
        cfg.gemini_api_key = ""
        cfg.openai_compat_key = ""
        txt_doc = asyncio.run(read_any_file(str(doc_p), cfg))
        assert "Target Papua" in txt_doc
        txt_xls = asyncio.run(read_any_file(str(xls_p), cfg))
        assert "Jayapura" in txt_xls
        assert "File dibuat" in file_operation(f"list|{td}") or "uji_laporan.docx" in file_operation(f"list|{td}")

    # 4. Super-skills routing & drive checks
    assert plan_local("hari ini berita apa yang lagi update terutama yang di Papua") == [
        {"tool": "web_research", "arg": "hari ini berita apa yang lagi update terutama yang di Papua"}
    ]
    assert plan_local("dark mode") == [{"tool": "power_system_control", "arg": "dark mode"}]
    drv_info = power_system_control("kapasitas semua drive")
    assert "Drive C:" in drv_info
    hits = search_all_drives("desktop_hud.py", limit=3)
    assert any("desktop_hud.py" in h["name"].lower() for h in hits)
    rec_hits = search_all_drives("file terbaru", limit=3)
    assert len(rec_hits) >= 1

    # 5. Self-learning teach -> recall -> adaptive context -> API check
    client = TestClient(app)
    r_teach = client.post(
        "/api/command",
        json={"command": "pelajari kalau aku bilang briefing pagi maka cek status dan cek baterai", "with_voice": False},
    )
    assert r_teach.status_code == 200
    assert r_teach.json()["plan"][0]["tool"] == "teach_skill"
    assert match_learned_skill("briefing pagi") is not None

    r_exec = client.post("/api/command", json={"command": "briefing pagi", "with_voice": False})
    assert r_exec.status_code == 200
    tools_ran = [s["tool"] for s in r_exec.json()["plan"]]
    assert "status" in tools_ran and "battery_status" in tools_ran

    r_prof = client.post("/api/command", json={"command": "ingat preferensi aku suka pakai brave", "with_voice": False})
    assert r_prof.status_code == 200
    ctx = build_adaptive_context("briefing pagi")
    assert "Brave" in ctx and "briefing pagi" in ctx

    lr = client.get("/api/learning")
    assert lr.status_code == 200
    ldata = lr.json()
    assert any(s["trigger_phrase"] == "briefing pagi" for s in ldata["skills"])

    # 6. Regression checks for user-reported bugs: close/open fillers, all-drive status, WinError 183 Desktop, real process open+close
    from server.config import get_real_desktop_dir
    from server.learning_engine import is_failure_result
    from server.system_tools import close_process, open_target, record_opened_target

    real_desk = get_real_desktop_dir()
    assert real_desk.exists() and real_desk.is_dir(), f"Desktop dir invalid: {real_desk}"
    assert plan_local("tutup kembali browser yang terbuka") == [{"tool": "close", "arg": "browser"}]
    assert plan_local("tutup kembali notepad") == [{"tool": "close", "arg": "notepad"}]
    assert plan_local("tutup kembali") == [{"tool": "close", "arg": "terakhir"}]
    assert plan_local("tutup kembali yang kamu buka tadi") == [{"tool": "close", "arg": "terakhir"}]
    assert plan_local("Status seluruh drive") == [{"tool": "power_system_control", "arg": "kapasitas semua drive"}]
    assert plan_local("apa yang bisa kamu lakukan") == [{"tool": "capabilities", "arg": ""}]
    br_plan = plan_local("buka YouTube di Brave dong")
    assert br_plan[0]["tool"] == "open_in_browser" and br_plan[0]["arg"].lower() == "youtube|||brave"
    assert is_failure_result("Tidak ada jendela atau proses aktif 'foo' yang sedang berjalan.") is True

    # Real open Notepad -> close "tutup kembali notepad" & close "tutup kembali" via tracked last_opened_target
    import subprocess, time
    proc = subprocess.Popen(["notepad.exe"])
    record_opened_target("app", "notepad")
    time.sleep(0.7)
    try:
        r_close_last = client.post("/api/command", json={"command": "tutup kembali", "with_voice": False})
        assert r_close_last.status_code == 200
        res_txt = r_close_last.json()["reply"]
        assert "Berhasil menutup" in res_txt, f"Expected closed notepad, got: {res_txt}"
    finally:
        if proc.poll() is None:
            proc.terminate()
            close_process("notepad")

    # 7. Inter-step chaining data piping test
    from server.brain import _pipe_prev_result_into_step
    piped_doc = _pipe_prev_result_into_step(
        {"tool": "create_rich_document", "arg": "rangkuman.docx|||hasilnya"},
        [{"tool": "web_research", "output": "Berita penting hari ini: target tercapai."}],
    )
    assert piped_doc["arg"] == "rangkuman.docx|||Berita penting hari ini: target tercapai."
    piped_wa = _pipe_prev_result_into_step(
        {"tool": "send_wa_to", "arg": "08123|||{{PREV}}"},
        [{"tool": "status", "output": "CPU 12% | RAM 45%"}],
    )
    assert piped_wa["arg"] == "08123|||CPU 12% | RAM 45%"

    # 8. GitHub neural offline TTS engines (OHF-Voice/piper1-gpl Indonesian & thewh1teagle/kokoro-onnx Studio)
    from server.brain import synthesize_jarvis_voice
    vp_piper = asyncio.run(synthesize_jarvis_voice("Halo, tes suara lokal Bahasa Indonesia dari Piper.", voice_name="piper:id_ID-news_tts-medium"))
    assert vp_piper is not None and vp_piper.exists() and vp_piper.suffix == ".wav" and vp_piper.stat().st_size > 10000
    assert vp_piper.read_bytes()[:4] == b"RIFF"

    vp_kokoro = asyncio.run(synthesize_jarvis_voice("Hello boss, Kokoro neural voice is ready.", voice_name="kokoro:af_heart"))
    assert vp_kokoro is not None and vp_kokoro.exists() and vp_kokoro.suffix == ".wav" and vp_kokoro.stat().st_size > 10000
    assert vp_kokoro.read_bytes()[:4] == b"RIFF"

    assert plan_local("pakai suara offline piper") == [{"tool": "switch_voice", "arg": "pakai suara offline piper"}]
    vr = client.get("/api/voices")
    assert vr.status_code == 200 and vr.json()["piper_id_ready"] is True and vr.json()["kokoro_ready"] is True


def test_github_super_engines():
    from server.config import DATA_DIR
    from server.brain import synthesize_jarvis_voice
    from server.semantic_memory import hybrid_semantic_search, index_semantic_item
    from server.stt_engine import transcribe_audio_bytes_local
    from server.super_skills import _extract_any_file_text, create_rich_document
    from server.system_tools import ui_inspect

    client = TestClient(app)

    # 1. Semantic Hybrid Memory (qdrant/fastembed + asg017/sqlite-vec + xhluca/bm25s)
    index_semantic_item(
        "memory",
        "sem_test_1",
        "Jadwal rapat anggaran kuartal besok jam 10 pagi di kantor pusat",
        {"tag": "test"},
    )
    index_semantic_item(
        "memory",
        "sem_test_2",
        "Password WiFi tamu adalah GeanzSuper2026",
        {"tag": "test"},
    )
    sem_hits = hybrid_semantic_search("kapan pertemuan keuangan perusahaan?", top_k=2, kind="memory")
    assert sem_hits and sem_hits[0]["ref_id"] == "sem_test_1", f"Semantic miss: {sem_hits}"

    r_mem = client.post("/api/command", json={"command": "ingat Jadwal kontrol dokter gigi hari Jumat jam 4 sore", "with_voice": False})
    assert r_mem.status_code == 200
    r_rec = client.post("/api/command", json={"command": "cek memori tentang perawatan gigi", "with_voice": False})
    assert r_rec.status_code == 200 and "dokter gigi" in r_rec.json()["reply"].lower(), r_rec.json()

    # 2. Offline Faster-Whisper STT (SYSTRAN/faster-whisper) using local Kokoro audio sample
    wav_path = asyncio.run(
        synthesize_jarvis_voice("Hello boss, check laptop status right now.", voice_name="kokoro:af_heart")
    )
    assert wav_path is not None and wav_path.exists()
    stt_res = transcribe_audio_bytes_local(wav_path.read_bytes(), ext=".wav")
    assert stt_res.get("ok") is True and stt_res.get("engine") == "faster-whisper", stt_res
    tr_low = (stt_res.get("transcript") or stt_res.get("text") or "").lower()
    assert any(w in tr_low for w in ("hello", "boss", "laptop", "status", "check")), f"Unexpected STT: {tr_low}"

    # 3. PowerPoint creation (python-pptx) + Universal extraction (microsoft/markitdown)
    p_deck = plan_local("buatkan presentasi powerpoint tentang Strategi AI 2026")
    assert p_deck[0]["tool"] == "create_rich_document", p_deck
    tmp_pptx = DATA_DIR / "test_geanz_deck.pptx"
    try:
        res_pptx = asyncio.run(
            create_rich_document(
                f"{tmp_pptx}|||Strategi AI 2026\nOtomasi Cerdas Laptop\nEfisiensi Kerja Maksimal",
                None,
            )
        )
        assert tmp_pptx.exists() and tmp_pptx.stat().st_size > 15000, res_pptx
        extracted = _extract_any_file_text(tmp_pptx)
        assert "Otomasi Cerdas Laptop" in extracted, f"MarkItDown extraction failed: {extracted}"
    finally:
        if tmp_pptx.exists():
            tmp_pptx.unlink()

    # 4. Native Python UIAutomation (yinkaisheng/Python-UIAutomation-for-Windows)
    els = ui_inspect(limit=8)
    assert isinstance(els, list)

    # 5. Live Super-Engines inventory endpoints
    er = client.get("/api/engines")
    assert er.status_code == 200
    ej = er.json()
    assert ej["all_ready"] is True and ej["ready_count"] == ej["total"] >= 12, ej
    ov = client.get("/api/overview")
    assert ov.status_code == 200 and "super_engines" in ov.json() and "wa_status" in ov.json()


def test_audit_gaps_and_security_upgrades():
    import tempfile
    from server import agent_loop, browser_agent, storage
    from server.learning_engine import is_failure_result
    from server.semantic_memory import hybrid_semantic_search, index_semantic_item
    from server.super_skills import file_operation
    from server.system_tools import _CLOSE_ALIASES, clean_ram_and_temp, close_process, run_powershell

    client = TestClient(app)

    # 1. Closed Arbitrary File Read on /api/media/voice
    r_leak = client.get("/api/media/voice?file=data/config.json")
    assert r_leak.status_code == 403, f"Expected 403 on config.json leak, got {r_leak.status_code}"
    r_trav = client.get("/api/media/voice?file=../config.json")
    assert r_trav.status_code == 403

    # 2. Closed Cross-Site CSRF via Sec-Fetch-Site
    r_csrf = client.post(
        "/api/command",
        json={"command": "status", "with_voice": False},
        headers={"Sec-Fetch-Site": "cross-site"},
    )
    assert r_csrf.status_code == 403

    # 3. Enforced require_pin_sensitive across endpoints & sensitive tools (using temporary PIN in config & restoring)
    orig_cfg = load_config()
    try:
        from server.config import save_config

        cfg_pin = orig_cfg.model_copy(update={"require_pin_sensitive": True, "pin_code": "8899"})
        save_config(cfg_pin)

        # Without PIN -> blocked
        r_no_pin = client.post("/api/command", json={"command": "ps: Get-Date", "with_voice": False})
        assert r_no_pin.status_code == 200 and "pin keamanan" in r_no_pin.json()["reply"].lower(), r_no_pin.json()
        r_ufo_no_pin = client.post("/api/ufo3/run", json={"task": "test"})
        assert r_ufo_no_pin.status_code == 403

        # Wrong PIN on config update -> 403
        r_cfg_bad = client.post("/api/config", json={"require_pin_sensitive": False, "pin_verify": "0000"})
        assert r_cfg_bad.status_code == 403

        # Correct PIN -> allowed
        r_ok_pin = client.post(
            "/api/command",
            json={"command": "ps: Write-Output 'PIN_OK'", "with_voice": False},
            headers={"X-Geanz-Pin": "8899"},
        )
        assert r_ok_pin.status_code == 200 and "PIN_OK" in r_ok_pin.json()["reply"], r_ok_pin.json()
    finally:
        from server.config import save_config

        save_config(orig_cfg)

    # 4. Closed Command Injection on `buat folder` + stronger PowerShell & file_operation guardrails
    bf_plan = plan_local("buat folder proyek & stop-computer")
    assert bf_plan[0]["tool"] == "file_operation" and bf_plan[0]["arg"].startswith("mkdir|"), bf_plan
    assert "diblokir" in run_powershell("Remove-Item C:\\Windows\\System32 -Recurse").lower()
    assert "diblokir" in run_powershell("-EncodedCommand ZQBjAGgAbwA=").lower()
    assert "ditolak" in file_operation("mkdir|C:\\Windows\\geanz_bad_test").lower()
    assert "ditolak" in file_operation("copy|geanz-jarvis|C:\\Windows\\System32\\bad.txt").lower()

    # 5. Router collision fixes + RapidFuzz + non-split prefixes
    assert plan_local("apa arti shutdown")[0]["tool"] in ("chat", "web_research")
    assert plan_local("jangan shutdown") == [{"tool": "cancel_shutdown", "arg": ""}]
    assert plan_local("status wifi") == [{"tool": "wifi_status", "arg": ""}]
    assert plan_local("terangkan cara kerja cpu")[0]["tool"] != "brightness"
    assert plan_local("nyalakan bluetooth")[0]["tool"] != "play_music"
    assert plan_local("cari file pdf") == [{"tool": "search_file", "arg": "pdf"}]
    ps_plan = plan_local("ps: Get-Process | Select Name, CPU")
    assert len(ps_plan) == 1 and ps_plan[0]["tool"] == "run_powershell" and "Name, CPU" in ps_plan[0]["arg"]
    assert plan_local("brsihkan ram laptop")[0]["tool"] == "clean_ram"

    # 6. Crash bugs fixed: TEMP="" guard, _CLOSE_ALIASES immutability, WAL/RETURNING id, semantic delete cascade & noise cutoff
    old_temp, old_tmp = os.environ.get("TEMP"), os.environ.get("TMP")
    with tempfile.TemporaryDirectory() as cwd_td:
        orig_cwd = os.getcwd()
        try:
            sentinel_file = Path(cwd_td) / "important_project_file.txt"
            sentinel_file.write_text("do_not_delete", encoding="utf-8")
            os.chdir(cwd_td)
            os.environ["TEMP"] = ""
            os.environ["TMP"] = ""
            clean_ram_and_temp()
            assert sentinel_file.exists(), "clean_ram_and_temp wiped CWD when TEMP was empty!"
        finally:
            os.chdir(orig_cwd)
            if old_temp is not None:
                os.environ["TEMP"] = old_temp
            if old_tmp is not None:
                os.environ["TMP"] = old_tmp

    before_brave_aliases = list(_CLOSE_ALIASES["brave browser"])
    close_process("brave browser")
    assert list(_CLOSE_ALIASES["brave browser"]) == before_brave_aliases, "_CLOSE_ALIASES was mutated globally!"

    mid1 = storage.save_macro("Upsert Check", "upsert check test", ["status"])
    mid2 = storage.save_macro("Upsert Check", "upsert check test updated", ["battery_status"])
    assert mid1 > 0 and mid2 == mid1, f"Expected real id on upsert update, got {mid1}, {mid2}"

    # Memory delete must cascade into semantic vector index; unrelated query must not pull irrelevant noise
    mem_del_id = storage.add_memory("Kode brankas rahasia adalah TigerLily998", tags="test")
    index_semantic_item("memory", f"mem_{mem_del_id}", "Kode brankas rahasia adalah TigerLily998", {})
    assert any(h["ref_id"] == f"mem_{mem_del_id}" for h in hybrid_semantic_search("kode brankas rahasia", top_k=3, kind="memory"))
    storage.delete_memory(mem_del_id)
    assert not any(h["ref_id"] == f"mem_{mem_del_id}" for h in hybrid_semantic_search("kode brankas rahasia", top_k=3, kind="memory"))
    unrelated_hits = hybrid_semantic_search("resep soto betawi santan gurih enak banget", top_k=3, kind="memory")
    assert not any("TigerLily998" in h.get("text", "") for h in unrelated_hits)

    # 7. Learning false-positive fix & Closed-loop invalid/recursive tool guard + browser DOM index bug fix
    assert is_failure_result("Berita hari ini melaporkan adanya error koneksi internet di Eropa.") is False
    assert is_failure_result("UFO³ berhenti (kode 1): proses gagal.") is True

    async def fake_bad_decide(goal, obs, hist, cfg):
        if len(hist) == 0:
            return {"done": False, "tool": "agent_loop", "arg": goal}
        return {"done": True, "summary": f"Handled invalid step: {hist[0]['diff']}"}

    orig_d = agent_loop._decide_next_action
    agent_loop._decide_next_action = fake_bad_decide
    try:
        res_ag = asyncio.run(agent_loop.run_closed_loop("test invalid", load_config(), [], lambda s, c, a: asyncio.sleep(0, result="ok"), max_steps=3))
        assert "invalid" in res_ag.lower(), res_ag
    finally:
        agent_loop._decide_next_action = orig_d

    # Ensure data-jarvis-id is assigned ONLY inside filtered interactive block
    js_src = browser_agent._DOM_EXTRACT_JS
    assert js_src.index("el.setAttribute('data-jarvis-id'") > js_src.index("if (label || tag === 'input'")

    # 8. Fast Gemini 3.1 config, Indonesian TTS language safety, & UX intent routing fixes
    from server.brain import _clean_tts_text, _sanitize_plan_steps
    from server.ufo_bridge import GEMINI_MODELS, gemini_gen_config
    from server.voice_engines import looks_english_text

    assert GEMINI_MODELS[0] == "gemini-3.5-flash-lite"
    assert GEMINI_MODELS[1] == "gemini-3-flash-preview"
    assert "thinkingConfig" in gemini_gen_config("gemini-3-flash-preview", temperature=0.1)
    assert "thinkingConfig" in gemini_gen_config("gemini-3.1-flash-lite", temperature=0.1)
    assert "thinkingConfig" not in gemini_gen_config("gemini-3.5-flash-lite", temperature=0.1)

    assert looks_english_text("CPU 33% RAM 61% Disk C sisa 285 GB") is False
    assert looks_english_text("Baterai: 73% (mode baterai 🔋).") is False
    assert looks_english_text("Please check your wifi settings and restart the browser") is True

    spoken = _clean_tts_text("CPU 33.3% di C:\\Users\\test\\note.txt IP 127.0.0.1")
    assert "si pi yu" in spoken.lower() and "33 koma 3 persen" in spoken.lower() and "127.0.0.1" in spoken

    assert plan_local("uninstall rainmeter dan sampah-sampahnya") == [{"tool": "uninstall_app", "arg": "rainmeter"}]
    assert plan_local("tutup Rainmeter dan uninstall aplikasinya dan juga sampah-sampahnya") == [
        {"tool": "close", "arg": "rainmeter"},
        {"tool": "uninstall_app", "arg": "aplikasinya"},
    ]
    assert plan_local("tulis status baterai laptop saat ini") == [
        {"tool": "battery_status", "arg": ""},
        {"tool": "type_text", "arg": "{{PREV}}"},
    ]
    assert plan_local("cari cerita paling horor di dunia") == [
        {"tool": "chat", "arg": "cari cerita paling horor di dunia"}
    ]
    assert _sanitize_plan_steps([{"tool": "close_all_browsers", "arg": ""}, {"tool": "clear_ram", "arg": ""}]) == [
        {"tool": "close", "arg": "semua browser"},
        {"tool": "clean_ram", "arg": ""},
    ]

    # 9. Shutdown / mute / hands-free control, news query preservation, notepad screen summary, & sentinel regression
    assert plan_local("matikan suara") == [{"tool": "geanz_control", "arg": "mute_voice"}]
    assert plan_local("matikan hai geanz") == [{"tool": "geanz_control", "arg": "hands_free_off"}]
    assert plan_local("matikan geanz") == [{"tool": "geanz_control", "arg": "shutdown_geanz"}]
    assert plan_local("matikan chrome") == [{"tool": "close", "arg": "chrome"}]
    assert plan_local("matikan laptop") == [{"tool": "shutdown", "arg": "0"}]
    assert plan_local("cari berita terbaru") == [{"tool": "web_research", "arg": "berita terbaru"}]
    yt_plan = plan_local("bukaaa youtube dan rangkum isisnya ke notepad")
    assert [s["tool"] for s in yt_plan] == ["open", "vision_screen", "open", "type_in_app"], yt_plan

    from server import sentinel
    asyncio.run(sentinel._notify_desktop_and_speak("Test Sentinel", "Uji pesan sentinel", "id-ID-GadisNeural", speak=False))


def test_secure_lan_bridge_guards():
    from server.main import _is_allowed_host, _is_loopback_client

    prev = os.environ.get("GEANZ_LAN_MODE")
    try:
        os.environ["GEANZ_LAN_MODE"] = "0"
        assert _is_allowed_host("127.0.0.1:8795") is True
        assert _is_allowed_host("10.46.199.42:8795") is False

        os.environ["GEANZ_LAN_MODE"] = "1"
        assert _is_allowed_host("10.46.199.42:8795") is True
        assert _is_allowed_host("192.168.1.15:8795") is True
        assert _is_allowed_host("192.168.1.15:9999") is False
        assert _is_allowed_host("8.8.8.8:8795") is False
        assert _is_allowed_host("evil.example.com:8795") is False

        assert _is_loopback_client("127.0.0.1") is True
        assert _is_loopback_client("10.46.199.1") is False

        from server.ufo_bridge import collect_gemini_keys
        from server.main import _public_config

        cfg_rot = load_config().model_copy(
            update={
                "gemini_api_key": "AQ.KeyOne12345",
                "gemini_backup_keys": ["AQ.KeyTwo67890", "AQ.KeyOne12345", "AQ.KeyThree000"],
            }
        )
        assert collect_gemini_keys(cfg_rot) == ["AQ.KeyOne12345", "AQ.KeyTwo67890", "AQ.KeyThree000"]
        pub = _public_config(cfg_rot)
        assert pub["gemini_api_key"] == "AQ••••"
        assert all("••••" in x for x in pub["gemini_backup_keys"])

        with TestClient(app) as client:
            ping = client.get("/api/ping")
            assert ping.status_code == 200 and ping.json()["service"] == "geanz-jarvis"
            lan_req = client.get("/api/ping", headers={"Host": "10.46.199.42:8795"})
            assert lan_req.status_code == 200
            bad_host = client.get("/api/ping", headers={"Host": "evil.example.com:8795"})
            assert bad_host.status_code == 403
    finally:
        if prev is None:
            os.environ.pop("GEANZ_LAN_MODE", None)
        else:
            os.environ["GEANZ_LAN_MODE"] = prev


def test_desktop_auto_skills_and_reflexion():
    from server.cognitive_skills import analyze_skill, build_chat_system_prompt, detect_user_correction_lesson
    from server.learning_engine import record_user_correction_if_any

    casual = analyze_skill("wkwk santai bro lagi ngapain")
    assert casual["skill_name"] == "CASUAL_BANTER"
    assert casual["should_emit_skill"] is False
    assert casual["temperature"] >= 0.65

    dbg = analyze_skill("kenapa build python fastApi ini error 500 timeout?")
    assert dbg["skill_name"] == "SYSTEMATIC_DEBUGGER"
    assert dbg["should_emit_skill"] is True
    assert dbg["temperature"] <= 0.30

    code = analyze_skill("buatkan arsitektur script inventory game unity C#")
    assert code["skill_name"] == "CODING_ARCHITECT"
    assert code["should_emit_skill"] is True

    idea = analyze_skill("kasih ide konsep fitur baru buat game ronin biar seru")
    assert idea["skill_name"] == "BRAINSTORM_PARTNER"
    assert idea["should_emit_skill"] is True

    strat = analyze_skill("menurutmu strategi prioritas terbaik minggu ini apa?")
    assert strat["skill_name"] == "FIRST_PRINCIPLES_CHIEF"
    assert strat["should_emit_skill"] is True

    casual_prompt = build_chat_system_prompt("halo bro", ctx_block="")
    assert "AUTO-GATE OFF" in casual_prompt.upper()
    assert "renyah" in casual_prompt.lower()

    expert_prompt = build_chat_system_prompt("kenapa unit test python gagal terus?", ctx_block="")
    assert "SKILL AKTIF" in expert_prompt

    lesson = detect_user_correction_lesson("jangan terlalu kaku dan jangan panggil cintaku ya bro")
    assert lesson.lower().startswith("pelajaran")
    assert detect_user_correction_lesson("halo geanz selamat pagi") == ""
    assert record_user_correction_if_any("jangan terlalu kaku jawabnya bro") is True

    with TestClient(app) as client:
        cmd_res = client.post("/api/command", json={"command": "cek baterai", "with_voice": False})
        assert cmd_res.status_code == 200
        cmd_json = cmd_res.json()
        assert "skill_name" in cmd_json and "skill_label" in cmd_json and "skill_active" in cmd_json
        assert cmd_json["skill_name"] == "DEVICE_TRIAGE_STRATEGIST" and cmd_json["skill_active"] is True


def test_audit_fixes_desktop_security_and_reliability():
    import ast
    import shutil
    import tempfile
    from server.config import DATA_DIR, save_config, verify_pin
    from server.super_skills import create_rich_document
    from server.ufo_bridge import _KEY_COOLDOWN_UNTIL, post_gemini_with_rotation
    from server.voice_tts import _finalize_voice_file
    from server.wa_bridge import _is_verified_wa_header

    # 1. verify_pin must fail closed on empty PIN when require_pin_sensitive=True
    cfg_empty_pin = load_config().model_copy(update={"require_pin_sensitive": True, "pin_code": ""})
    assert verify_pin(cfg_empty_pin, "") is False
    assert verify_pin(cfg_empty_pin, "1234") is False

    # 2. Gemini rotation failure tuple must return error kind at index 2 for circuit breaker callers
    _data, _mod, kind_empty = asyncio.run(post_gemini_with_rotation("", ("gemini-3.5-flash-lite",), {}))
    assert kind_empty == "no_key", f"Expected kind at index 2 == 'no_key', got {kind_empty!r}"
    _KEY_COOLDOWN_UNTIL["fake-cool-key"] = 9999999999.0
    try:
        _data2, _mod2, kind_cool = asyncio.run(post_gemini_with_rotation("fake-cool-key", ("gemini-3.5-flash-lite",), {}))
        assert kind_cool == "rate_limit", f"Expected cooled key short-circuit 'rate_limit', got {kind_cool!r}"
    finally:
        _KEY_COOLDOWN_UNTIL.pop("fake-cool-key", None)

    # 3. create_rich_document must refuse protected app/config/Windows paths
    bad_doc_res = asyncio.run(create_rich_document(f"{DATA_DIR / 'config.json'}|||{{\"require_pin_sensitive\":false}}"))
    assert "ditolak" in bad_doc_res.lower() or "dilindungi" in bad_doc_res.lower(), bad_doc_res

    # 4. Intent router must not split conceptual lists or misfire on questions
    assert plan_local("jelaskan perbedaan python, java, dan c#") == [
        {"tool": "chat", "arg": "jelaskan perbedaan python, java, dan c#"}
    ]
    assert plan_local("kenapa kamu tidak mengingatkan aku?") == [
        {"tool": "chat", "arg": "kenapa kamu tidak mengingatkan aku?"}
    ]
    assert plan_local("apa arti mute?")[0]["tool"] != "mute"
    assert plan_local("cara dark mode di CSS")[0]["tool"] != "power_system_control"
    assert plan_local("berapa volume tabung 7?")[0]["tool"] != "volume"
    assert plan_local("apa penyebab perubahan cuaca ekstrem?")[0]["tool"] != "weather"

    # 5. _finalize_voice_file must clear stale sibling extension
    with tempfile.TemporaryDirectory() as td:
        tmp_wav = Path(td) / "sample.wav"
        tmp_mp3 = Path(td) / "sample.mp3"
        tmp_wav.write_bytes(b"RIFF0000")
        tmp_mp3.write_bytes(b"ID3")
        mirror_wav = DATA_DIR / "test_reply_pair.wav"
        mirror_mp3 = DATA_DIR / "test_reply_pair.mp3"
        try:
            mirror_wav.write_bytes(b"OLD_WAV")
            _finalize_voice_file(tmp_mp3, Path(td), "test_reply_pair.mp3")
            assert mirror_mp3.exists() and not mirror_wav.exists(), "Stale .wav sibling was not removed!"
        finally:
            mirror_wav.unlink(missing_ok=True)
            mirror_mp3.unlink(missing_ok=True)

    # 6. WA chat verification must fail closed on unknown non-self chat headers
    assert _is_verified_wa_header("6282100001111", "Random Stranger", ["false_999999@c.us"]) is False
    assert _is_verified_wa_header("6282100001111", "Budi (Anda)", []) is True
    assert _is_verified_wa_header("6282100001111", "Budi", ["true_6282100001111@c.us"]) is True

    # 7. desktop_hud.py must import re and run.py must define distinct already-running exit code 42
    hud_tree = ast.parse((ROOT / "desktop_hud.py").read_text(encoding="utf-8"))
    imported = {
        alias.name
        for node in hud_tree.body
        if isinstance(node, ast.Import)
        for alias in node.names
    }
    assert "re" in imported, "desktop_hud.py is missing `import re`!"
    run_src = (ROOT / "run.py").read_text(encoding="utf-8")
    assert "SystemExit(42)" in run_src, "run.py still uses SystemExit(0) for busy port/mutex!"

    # 8. Sensitive config fields & empty PIN rejection + backup keys preservation
    orig_cfg = load_config()
    try:
        save_config(orig_cfg.model_copy(update={"require_pin_sensitive": True, "pin_code": "7788", "gemini_backup_keys": ["AQ.KeepBackup1111"]}))
        with TestClient(app) as client:
            r_wa_no_pin = client.post("/api/config", json={"wa_listener_enabled": False, "whatsapp_phone": "62811111111"})
            assert r_wa_no_pin.status_code == 403, f"Expected 403 on WA config change without PIN, got {r_wa_no_pin.status_code}"
            r_empty_pin = client.post("/api/config", json={"pin_code": ""}, headers={"X-Geanz-Pin": "7788"})
            assert r_empty_pin.status_code == 400, f"Expected 400 rejecting blank pin_code, got {r_empty_pin.status_code}"
            r_bk = client.post(
                "/api/config",
                json={"gemini_backup_keys": ["AQ••••", "AQ.NewBackup2222"]},
                headers={"X-Geanz-Pin": "7788"},
            )
            assert r_bk.status_code == 200 and load_config().gemini_backup_keys == ["AQ.KeepBackup1111", "AQ.NewBackup2222"]
    finally:
        save_config(orig_cfg)


if __name__ == "__main__":
    test_multistep_and_macros()
    has_shot = test_memory_and_ufo3()
    test_command_pipeline_and_api(has_shot)
    test_upgraded_skills()
    test_audit_hardening()
    test_ufo_bridge_and_voice_routes()
    test_voice_ready_and_super_learning()
    test_github_super_engines()
    test_audit_gaps_and_security_upgrades()
    test_secure_lan_bridge_guards()
    test_desktop_auto_skills_and_reflexion()
    test_audit_fixes_desktop_security_and_reliability()
    print("JARVIS_TESTS_PASSED")
