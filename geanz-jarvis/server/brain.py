from __future__ import annotations

import asyncio
import re
from datetime import datetime, timedelta
from pathlib import Path
from typing import Any, Dict, List, Optional

from .agent_loop import run_closed_loop
from .browser_agent import run_browser_task
from .config import DATA_DIR, AppConfig, load_config, update_config_fields, verify_pin
from .doc_brain import answer_from_documents
from .intent_router import (
    _extract_number_arg,
    _parse_single_clause,
    _strip_casual_wrappers,
    match_macro_for_command,
    plan_local,
    sanitize_plan_steps as _sanitize_plan_steps,
)
from .learning_engine import (
    build_adaptive_context,
    format_learning_report,
    is_failure_result,
    learn_from_outcome,
    match_learned_skill,
    parse_teach_instruction,
    record_user_correction_if_any,
)
from .llm_gateway import (
    _build_brain_context,
    _extract_json_plan,
    _pick_ollama_model,
    _resolve_openai_compat,
    generate_chat_reply,
    plan_with_gemini,
    plan_with_ollama,
    plan_with_openai_compat,
)
from .semantic_memory import (
    delete_semantic_item,
    hybrid_semantic_search,
    index_semantic_item,
    semantic_recall_context,
)
from .skills_pack import (
    copy_to_clipboard,
    disk_usage_all,
    find_large_files,
    generate_password,
    internet_speed_check,
    organize_downloads,
    system_uptime,
    zip_matching_item,
)
from .storage import (
    add_memory,
    delete_learned_skill,
    get_state,
    list_command_logs,
    list_learned_skills,
    list_macros,
    list_memories,
    log_command,
    set_profile_fact,
    set_state,
    upsert_learned_skill,
)
from .super_skills import (
    create_rich_document,
    file_operation,
    power_system_control,
    read_any_file,
    search_all_drives,
    web_research,
)
from .system_tools import (
    _clean_close_target,
    adjust_volume,
    cancel_shutdown,
    capture_webcam,
    clean_ram_and_temp,
    click_focused_window_center,
    close_process,
    create_desktop_file,
    empty_recycle_bin,
    focus_window,
    get_active_window_title,
    get_last_opened_target,
    get_telemetry,
    get_weather,
    get_wifi_status,
    list_installed_apps,
    list_open_windows,
    list_top_processes,
    lock_screen,
    manage_window,
    media_command,
    mute_toggle,
    open_folder,
    open_google_search,
    open_target,
    open_url_in_browser,
    open_youtube_search,
    play_music,
    read_clipboard,
    restart_pc,
    run_powershell,
    run_ufo3_task,
    schedule_shutdown,
    scroll_screen,
    search_files,
    send_hotkey,
    set_brightness,
    set_volume_steps,
    sleep_pc,
    take_screenshot,
    trigger_news_brief,
    type_unicode_text,
    ui_click,
    ui_inspect_summary,
    uninstall_app,
)
from .vision_agent import analyze_image
from .voice_tts import (
    _bg_synthesize_and_notify,
    _clean_tts_text,
    _prune_voice_cache,
    _sapi_tts_wav_sync,
    synthesize_jarvis_voice,
)

__all__ = [
    "_build_brain_context",
    "_extract_json_plan",
    "_parse_single_clause",
    "_pipe_prev_result_into_step",
    "_sanitize_plan_steps",
    "_sapi_tts_wav_sync",
    "execute_step",
    "plan_local",
    "plan_with_gemini",
    "plan_with_ollama",
    "plan_with_openai_compat",
    "process_command",
    "synthesize_jarvis_voice",
]

_PIN_SENSITIVE_TOOLS = {"run_powershell", "shutdown", "restart_pc", "empty_recycle_bin", "uninstall_app", "ufo3", "power_system_control"}


def _requires_pin_block(tool: str, arg: str, source: str, cfg: AppConfig, supplied_pin: str) -> Optional[str]:
    is_sensitive_file_op = False
    if tool == "file_operation":
        op = (arg or "").replace("|||", "|").split("|", 1)[0].strip().lower()
        if op not in ("list", "ls", "dir"):
            is_sensitive_file_op = True
    is_sensitive_control = tool == "geanz_control" and (arg or "").strip().lower() == "shutdown_geanz"
    is_remote_risky = source in ("whatsapp", "lan") and tool in (
        "create_rich_document",
        "create_file",
        "browser_task",
        "send_wa_to",
        "read_any_file",
        "ask_doc",
        "open",
        "type_text",
        "hotkey",
        "press_key",
        "screenshot",
        "ui_click",
        "agent_loop",
        "godmode",
    )

    if source == "whatsapp" and (tool in _PIN_SENSITIVE_TOOLS or is_sensitive_file_op or is_sensitive_control or is_remote_risky) and cfg.require_pin_sensitive:
        return "Aksi sensitif ditolak lewat WhatsApp saat mode PIN keamanan aktif."

    if cfg.require_pin_sensitive and (tool in _PIN_SENSITIVE_TOOLS or is_sensitive_file_op or is_sensitive_control or is_remote_risky):
        if not verify_pin(cfg, supplied_pin):
            return f"Aksi sensitif ({tool}) ditolak: memerlukan PIN keamanan yang valid."
    return None


async def execute_step(
    step: Dict[str, Any],
    cfg: AppConfig,
    attachments: List[str],
    source: str = "web",
    supplied_pin: str = "",
    mode: str = "auto",
) -> str:
    tool = step.get("tool", "chat")
    arg = step.get("arg", "")

    pin_err = _requires_pin_block(tool, arg, source, cfg, supplied_pin)
    if pin_err:
        return pin_err

    if tool == "capabilities":
        return (
            "Aku GEANZ Super AI Assistant — ditenagai GitHub Super-Engines & terhubung ke seluruh Windows laptopmu (C:, D:, O:), browser, dokumen, dan UFO³:\n"
            "• Kontrol Aplikasi, UI & Browser: buka/tutup Chrome, Brave, Edge, Notepad, Word, YouTube, atau inspeksi/klik UI Windows secara native instan.\n"
            "• Riset Web & Berita Live: mesin pencarian multi-sumber (DuckDuckGo) + ekstraksi artikel bersih real-time lalu rangkum & bacakan langsung.\n"
            "• File & Dokumen AI Universal: cari/baca PDF, Word (.docx), Excel (.xlsx), PowerPoint (.pptx) di semua drive serta buat laporan DOCX/XLSX/PPTX/HTML.\n"
            "• Memori Semantik & Suara Neural Hybrid: ingat makna percakapan (FastEmbed + sqlite-vec + BM25s), STT offline Faster-Whisper, & suara Piper ID / Kokoro-82M.\n"
            "• Self-Learning & Otomasi: ajari kebiasaan baru dengan 'Pelajari kalau aku bilang X lakukan Y' atau tugas kompleks via 'agent:' / 'ufo:'."
        )

    if tool == "wa_menu":
        return (
            "📋 *MENU CEPAT JARVIS* (balas dengan angka 1-8):\n"
            "1. 📊 Cek Status Laptop\n"
            "2. 📸 Ambil & Kirim Screenshot\n"
            "3. 🧹 Bersihkan RAM & Temp\n"
            "4. 📁 Rapikan Folder Downloads\n"
            "5. 📶 Cek Status WiFi\n"
            "6. 🪟 Daftar Jendela Terbuka\n"
            "7. ⏯️ Pause/Play Musik\n"
            "8. 🔒 Kunci Layar Laptop\n"
            "💡 Bisa juga langsung ketik: *web: <tugas>*, *agent: <tugas>*, *ufo: <tugas>*, atau kalimat bebas!"
        )

    if tool == "status":
        t = await asyncio.to_thread(get_telemetry)
        bat = f", Baterai {t['battery_pct']}%" if t["battery_pct"] is not None else ""
        return (
            f"CPU {t['cpu_pct']}% | RAM {t['ram_pct']}% ({t['ram_used_gb']}/{t['ram_total_gb']} GB) | "
            f"Disk C: sisa {t['disk_c_free_gb']} GB{bat}."
        )

    if tool == "battery_status":
        import psutil

        bat = await asyncio.to_thread(psutil.sensors_battery)
        if not bat:
            return "Status baterai tidak terdeteksi (PC desktop / tanpa baterai)."
        pct = round(bat.percent, 0)
        plug = "sedang dicas 🔌" if bat.power_plugged else "mode baterai 🔋"
        return f"Baterai: {pct}% ({plug})."

    if tool == "full_diagnostics":
        t, wifi, disk, procs, up = await asyncio.gather(
            asyncio.to_thread(get_telemetry),
            asyncio.to_thread(get_wifi_status),
            asyncio.to_thread(disk_usage_all),
            asyncio.to_thread(list_top_processes, 4),
            asyncio.to_thread(system_uptime),
        )
        bat = f"{t['battery_pct']}%" if t["battery_pct"] is not None else "AC/N/A"
        return (
            "🖥️ **DIAGNOSA LENGKAP SISTEM:**\n"
            f"• CPU: {t['cpu_pct']}% | RAM: {t['ram_pct']}% ({t['ram_used_gb']}/{t['ram_total_gb']} GB) | Baterai: {bat}\n"
            f"• {up}\n"
            f"• {wifi}\n"
            f"• {disk}\n"
            f"• {procs}"
        )

    if tool == "ocr_screen":
        from .vision_agent import _run_windows_ocr

        shot = await asyncio.to_thread(take_screenshot)
        ocr_txt = await asyncio.to_thread(_run_windows_ocr, shot)
        return f"Teks di layar:\n{ocr_txt[:1500]}" if ocr_txt else "Tidak ada teks yang terbaca oleh OCR di layar saat ini."

    if tool == "screenshot":
        p = await asyncio.to_thread(take_screenshot)
        attachments.append(str(p))
        return "Screenshot layar berhasil diambil dan terlampir."

    if tool == "camera_photo":
        p = await asyncio.to_thread(capture_webcam, 0)
        attachments.append(str(p))
        return "Foto dari webcam berhasil diambil dan terlampir."

    if tool == "resend_last":
        last_att = await asyncio.to_thread(get_state, "last_attachment", "")
        cand = Path(last_att) if last_att else None
        if not (cand and cand.exists()):
            for fallback in (DATA_DIR / "last_camera.jpg", DATA_DIR / "last_screenshot.png"):
                if fallback.exists():
                    cand = fallback
                    break
        if cand and cand.exists():
            attachments.append(str(cand))
            return f"Mengirim ulang lampiran terakhir: {cand.name}."
        return "Belum ada foto atau screenshot sebelumnya."

    if tool == "open_in_browser":
        site_arg, _, br_arg = arg.partition("|||")
        return await asyncio.to_thread(open_url_in_browser, site_arg.strip(), br_arg.strip())

    if tool == "vision_screen":
        p = await asyncio.to_thread(take_screenshot)
        attachments.append(str(p))
        return await analyze_image(p, arg, cfg)

    if tool == "clean_ram":
        return await asyncio.to_thread(clean_ram_and_temp)

    if tool == "organize_downloads":
        return await asyncio.to_thread(organize_downloads)

    if tool == "find_large_files":
        return await asyncio.to_thread(find_large_files, cfg.doc_watch_dirs, 100, 8)

    if tool == "zip_file":
        msg, zpath = await asyncio.to_thread(zip_matching_item, arg, cfg.doc_watch_dirs)
        if zpath and Path(zpath).exists():
            attachments.append(zpath)
        return msg

    if tool == "disk_usage":
        return await asyncio.to_thread(disk_usage_all)

    if tool == "uptime":
        return await asyncio.to_thread(system_uptime)

    if tool == "speedtest":
        return await asyncio.to_thread(internet_speed_check)

    if tool == "copy_clipboard":
        return await asyncio.to_thread(copy_to_clipboard, arg)

    if tool == "gen_password":
        ln = int(re.search(r"\d+", arg).group(0)) if re.search(r"\d+", arg) else 16
        return await asyncio.to_thread(generate_password, ln)

    if tool == "news_brief":
        return await asyncio.to_thread(trigger_news_brief, True)

    if tool == "open":
        return await asyncio.to_thread(open_target, arg)

    if tool == "list_apps":
        return await asyncio.to_thread(list_installed_apps, arg)

    if tool == "list_windows":
        return await asyncio.to_thread(list_open_windows)

    if tool == "top_processes":
        return await asyncio.to_thread(list_top_processes)

    if tool == "wifi_status":
        return await asyncio.to_thread(get_wifi_status)

    if tool == "read_clipboard":
        return await asyncio.to_thread(read_clipboard)

    if tool == "empty_recycle_bin":
        return await asyncio.to_thread(empty_recycle_bin)

    if tool == "sleep_pc":
        return await asyncio.to_thread(sleep_pc)

    if tool == "restart_pc":
        mins = int(re.search(r"\d+", arg).group(0)) if re.search(r"\d+", arg) else 1
        return await asyncio.to_thread(restart_pc, mins)

    if tool == "scroll_screen":
        return await asyncio.to_thread(scroll_screen, arg or "down")

    if tool == "ui_inspect":
        return await asyncio.to_thread(ui_inspect_summary)

    if tool == "ui_click":
        return await asyncio.to_thread(ui_click, arg)

    if tool == "manage_window":
        action, _, target = arg.partition("|||")
        return await asyncio.to_thread(manage_window, action, target)

    if tool == "focus":
        return await asyncio.to_thread(focus_window, arg)

    if tool == "type_text":
        return await asyncio.to_thread(type_unicode_text, arg)

    if tool == "type_in_app":
        app_name, _, txt = arg.partition("|||")
        res_f = await asyncio.to_thread(focus_window, app_name)
        if not res_f.startswith("Fokus diarahkan ke:"):
            await asyncio.to_thread(open_target, app_name)
            for _ in range(10):
                await asyncio.sleep(0.4)
                res_f = await asyncio.to_thread(focus_window, app_name)
                if res_f.startswith("Fokus diarahkan ke:"):
                    break
        await asyncio.sleep(0.25)
        await asyncio.to_thread(click_focused_window_center)
        await asyncio.sleep(0.15)
        return await asyncio.to_thread(type_unicode_text, txt)

    if tool == "clear_app_text":
        res_f = await asyncio.to_thread(focus_window, arg)
        if not res_f.startswith("Fokus diarahkan ke:"):
            return res_f
        await asyncio.sleep(0.2)
        await asyncio.to_thread(click_focused_window_center)
        await asyncio.sleep(0.1)
        await asyncio.to_thread(send_hotkey, "ctrl+a")
        await asyncio.sleep(0.08)
        await asyncio.to_thread(send_hotkey, "backspace")
        return f"Semua isi di '{arg}' sudah dihapus."

    if tool == "hotkey":
        return await asyncio.to_thread(send_hotkey, arg)

    if tool == "google_search":
        return await asyncio.to_thread(open_google_search, arg)

    if tool == "youtube_search":
        return await asyncio.to_thread(open_youtube_search, arg)

    if tool == "play_music":
        return await asyncio.to_thread(play_music, arg)

    if tool == "media":
        return await asyncio.to_thread(media_command, arg)

    if tool == "create_file":
        name, _, content = arg.partition("|||")
        return await asyncio.to_thread(create_desktop_file, name, content)

    if tool == "close":
        return await asyncio.to_thread(close_process, arg)

    if tool == "uninstall_app":
        return await asyncio.to_thread(uninstall_app, arg)

    if tool == "geanz_control":
        from .ufo_bridge import ACTIVITY_BUS

        act = (arg or "").strip().lower()
        if act == "mute_voice":
            await asyncio.to_thread(update_config_fields, voice_reply_enabled=False)
            ACTIVITY_BUS.emit(phase="idle", title="mute_voice", detail="Suara dibisukan.", kind="hud_control")
            return "Suara balasan GEANZ dimatikan."
        if act == "unmute_voice":
            await asyncio.to_thread(update_config_fields, voice_reply_enabled=True)
            ACTIVITY_BUS.emit(phase="idle", title="unmute_voice", detail="Suara diaktifkan.", kind="hud_control")
            return "Suara balasan GEANZ diaktifkan kembali."
        if act == "hands_free_off":
            ACTIVITY_BUS.emit(phase="idle", title="hands_free_off", detail="Mic Hai Geanz dimatikan.", kind="hud_control")
            return "Mode senyap aktif — mic always-on 'Hai Geanz' dimatikan. Klik Orb jika ingin berbicara lagi."
        if act == "hands_free_on":
            ACTIVITY_BUS.emit(phase="wake_ready", title="hands_free_on", detail="Mic Hai Geanz aktif.", kind="hud_control")
            return "Mic always-on 'Hai Geanz' diaktifkan kembali."
        if act == "shutdown_geanz":
            import os

            stop_flag = DATA_DIR / "watchdog.stop"
            DATA_DIR.mkdir(parents=True, exist_ok=True)
            stop_flag.write_text("user_stop", encoding="utf-8")
            ACTIVITY_BUS.emit(phase="idle", title="shutdown_geanz", detail="Mematikan GEANZ.", kind="hud_control")
            if os.environ.get("JARVIS_TESTING") != "1":
                async def _exit_soon():
                    await asyncio.sleep(1.4)
                    os._exit(0)
                asyncio.create_task(_exit_soon())
            return "Mematikan GEANZ Assistant sepenuhnya (HUD, server, dan auto-restart dihentikan)."
        return "Kontrol GEANZ dijalankan."

    if tool == "volume":
        val = int(re.search(r"\d+", arg).group(0)) if re.search(r"\d+", arg) else 50
        return await asyncio.to_thread(set_volume_steps, val)

    if tool == "volume_delta":
        delta = int(arg) if re.match(r"^-?\d+$", arg.strip()) else 6
        return await asyncio.to_thread(adjust_volume, delta)

    if tool == "mute":
        return await asyncio.to_thread(mute_toggle)

    if tool == "brightness":
        val = int(re.search(r"\d+", arg).group(0)) if re.search(r"\d+", arg) else 60
        return await asyncio.to_thread(set_brightness, val)

    if tool == "lock":
        return await asyncio.to_thread(lock_screen)

    if tool == "shutdown":
        mins = int(re.search(r"\d+", arg).group(0)) if re.search(r"\d+", arg) else 30
        return await asyncio.to_thread(schedule_shutdown, mins)

    if tool == "cancel_shutdown":
        return await asyncio.to_thread(cancel_shutdown)

    if tool == "search_file":
        files = await asyncio.to_thread(search_files, arg, cfg.doc_watch_dirs, 5)
        if not files:
            files = await asyncio.to_thread(search_all_drives, arg, 6, True)
        if not files:
            return f"File dengan kata kunci '{arg}' tidak ditemukan di seluruh drive."
        if Path(files[0]["path"]).is_file():
            attachments.append(files[0]["path"])
        listed = ", ".join(
            f"{f['name']} ({f.get('size_kb', '?')} KB)" if f.get("type") != "Folder" else f"Folder {f['name']}"
            for f in files[:4]
        )
        return f"Ketemu {len(files)} hasil di laptop: {listed}. Lokasi utama: {files[0]['path']}"

    if tool == "search_all_drives":
        hits = await asyncio.to_thread(search_all_drives, arg, 8, True)
        if not hits:
            return f"Tidak ditemukan file atau folder '{arg}' di drive mana pun (C:, D:, O:)."
        for h in hits:
            if Path(h["path"]).is_file():
                attachments.append(h["path"])
                break
        lines = [f"• [{h['type']}] {h['name']} -> {h['path']}" for h in hits[:5]]
        return f"Hasil pencarian seluruh drive untuk '{arg}':\n" + "\n".join(lines)

    if tool == "read_any_file":
        return await read_any_file(arg, cfg)

    if tool == "create_rich_document":
        return await create_rich_document(arg, cfg)

    if tool == "file_operation":
        return await asyncio.to_thread(file_operation, arg)

    if tool == "power_system_control":
        return await asyncio.to_thread(power_system_control, arg)

    if tool == "teach_skill":
        trig, _, action_txt = arg.partition("|||")
        if not trig.strip() or not action_txt.strip():
            return "Format belajar: bilang 'Pelajari kalau aku bilang <pemicu> lakukan <aksi>'."
        learned_steps = await asyncio.to_thread(plan_local, action_txt.strip())
        if all(s.get("tool") == "chat" for s in learned_steps):
            ai_steps = await plan_with_gemini(action_txt.strip(), cfg)
            if not ai_steps:
                ai_steps = await plan_with_openai_compat(action_txt.strip(), cfg)
            if ai_steps:
                learned_steps = ai_steps
        await asyncio.to_thread(
            upsert_learned_skill, trig.strip(), action_txt.strip(), learned_steps, "taught", 1.0
        )
        try:
            await asyncio.to_thread(
                index_semantic_item,
                "skill",
                trig.strip().lower(),
                f"{trig.strip()} -> {action_txt.strip()}",
                {"source": "taught"},
            )
        except Exception:
            pass
        step_desc = ", ".join(f"{s['tool']}({s.get('arg', '')})" for s in learned_steps)
        return f"Siap, kupelajari! Kalau kamu bilang \"{trig.strip()}\", aku langsung jalankan: {step_desc}."

    if tool == "set_profile":
        k, _, v = arg.partition("|||")
        if k.strip() and v.strip():
            await asyncio.to_thread(set_profile_fact, k.strip(), v.strip(), "explicit", 1.0)
            return f"Preferensi diingat: {k.strip()} = {v.strip()}."
        return "Format preferensi kurang lengkap."

    if tool == "list_learned":
        return await asyncio.to_thread(format_learning_report)

    if tool == "switch_voice":
        from .voice_engines import get_voice_engines_status

        low_v = (arg or "").lower()
        if "daftar" in low_v or "apa saja" in low_v:
            st = get_voice_engines_status()
            opts = ", ".join(v["label"] for v in st["voices"])
            return f"Mesin suara terpasang (Piper ID={'Siap' if st['piper_id_ready'] else 'Tidak'}, Kokoro-82M={'Siap' if st['kokoro_ready'] else 'Tidak'}): {opts}."
        picked = ""
        if "piper" in low_v or "offline" in low_v or "lokal" in low_v:
            picked = "piper:id_ID-news_tts-medium"
            label = "Piper Neural Bahasa Indonesia (Offline)"
        elif "kokoro" in low_v or "studio" in low_v or "bella" in low_v or "adam" in low_v:
            if "adam" in low_v or "pria" in low_v or "cowok" in low_v:
                picked = "kokoro:am_adam"
                label = "Kokoro-82M Adam (Male Studio Offline)"
            elif "bella" in low_v:
                picked = "kokoro:af_bella"
                label = "Kokoro-82M Bella (Warm Offline)"
            else:
                picked = "kokoro:af_heart"
                label = "Kokoro-82M Heart (Studio Offline)"
        elif "ardi" in low_v or "pria" in low_v or "cowok" in low_v:
            picked = "id-ID-ArdiNeural"
            label = "Edge Ardi Neural (Indonesia Pria)"
        elif "gadis" in low_v or "online" in low_v or "cewek" in low_v:
            picked = "id-ID-GadisNeural"
            label = "Edge Gadis Neural (Indonesia)"
        if picked:
            await asyncio.to_thread(update_config_fields, voice_name=picked)
            return f"Suara diubah ke {label}. Mulai balasan ini aku memakai suara baruku!"
        return "Pilih suara yang tersedia: Piper Offline Indonesia, Kokoro Heart/Bella/Adam Studio, Edge Gadis, atau Edge Ardi."

    if tool == "forget_skill":
        tgt = (arg or "").strip().lower()

        def _forget_sync() -> int:
            removed = 0
            for sk in list_learned_skills(limit=60):
                if tgt and tgt in (sk.get("trigger_phrase") or "").lower():
                    delete_learned_skill(int(sk["id"]))
                    removed += 1
            return removed

        removed = await asyncio.to_thread(_forget_sync)
        return f"Berhasil melupakan {removed} skill yang cocok dengan '{arg}'." if removed else f"Tidak ada skill terpelajari yang cocok dengan '{arg}'."

    if tool == "remember":
        remind_at = ""
        m_min = re.search(r"(\d+)\s*menit", arg.lower())
        m_time = re.search(r"jam\s*(\d{1,2})[:.](\d{2})", arg.lower())
        if m_min:
            remind_at = (datetime.now() + timedelta(minutes=int(m_min.group(1)))).isoformat(timespec="seconds")
        elif m_time:
            hh, mm = int(m_time.group(1)), int(m_time.group(2))
            if 0 <= hh <= 23 and 0 <= mm <= 59:
                dt = datetime.now().replace(hour=hh, minute=mm, second=0, microsecond=0)
                if dt <= datetime.now():
                    dt += timedelta(days=1)
                remind_at = dt.isoformat(timespec="seconds")
        mem_id = await asyncio.to_thread(add_memory, arg, "jarvis", remind_at)
        try:
            await asyncio.to_thread(
                index_semantic_item,
                "memory",
                f"mem_{mem_id}",
                arg,
                {"remind_at": remind_at},
            )
        except Exception:
            pass
        extra = f" (pengingat diset ke {remind_at})" if remind_at else ""
        return f"Siap, sudah kuingat: \"{arg}\"{extra}."

    if tool == "recall":
        q_mem = (arg or "").strip()
        if q_mem:
            try:
                sem_hits = await asyncio.to_thread(hybrid_semantic_search, q_mem, 5)
            except Exception:
                sem_hits = []
            if sem_hits:
                return f"Hasil pencarian memori semantik untuk '{q_mem}':\n" + "\n".join(
                    f"• [{h['kind']}] {h['text'][:160]}" for h in sem_hits
                )
        mems = await asyncio.to_thread(list_memories, "", 8)
        if not mems:
            return "Belum ada catatan di memori jangka panjangmu."
        return "Catatan terakhir:\n" + "\n".join(f"• {m['content']}" for m in mems[:5])

    if tool == "ask_doc":
        return await answer_from_documents(arg, cfg)

    if tool == "away_on":
        await asyncio.to_thread(update_config_fields, away_guard_enabled=True)
        return "Away Guard AKTIF. Jika ada yang menggerakkan mouse, aku langsung foto layar dan lapor ke WhatsApp."

    if tool == "away_off":
        await asyncio.to_thread(update_config_fields, away_guard_enabled=False)
        return "Away Guard dinonaktifkan. Selamat datang kembali!"

    if tool == "browser_task":
        return await run_browser_task(arg, cfg, attachments)

    if tool == "agent_loop":
        async def _agent_step(s: Dict[str, Any], c: AppConfig, a: List[str]) -> str:
            return await execute_step(s, c, a, source=source, supplied_pin=supplied_pin)
        return await run_closed_loop(arg, cfg, attachments, _agent_step)

    if tool == "godmode":
        from .godmode import run_godmode_orchestrator

        async def _godmode_step(s: Dict[str, Any], c: AppConfig, a: List[str]) -> str:
            return await execute_step(s, c, a, source=source, supplied_pin=supplied_pin, mode="godmode")
        return await run_godmode_orchestrator(arg, cfg, attachments, _godmode_step, mode="godmode")

    if tool == "ufo3":
        return await asyncio.to_thread(run_ufo3_task, arg, cfg)

    if tool == "run_powershell":
        return await asyncio.to_thread(run_powershell, arg)

    if tool in ("web_answer", "web_research"):
        return await web_research(arg, cfg)

    if tool == "weather":
        return await asyncio.to_thread(get_weather, arg)

    if tool == "open_folder":
        return await asyncio.to_thread(open_folder, arg)

    if tool == "send_wa_to":
        phone_raw, _, msg_txt = arg.partition("|||")
        from .config import normalize_phone
        from .wa_bridge import send_wa_message

        ph = normalize_phone(phone_raw)
        if not ph or not msg_txt.strip():
            return "Format kirim WA: kirim wa ke <nomor> pesan <isi pesan>."
        res_wa = await send_wa_message(ph, msg_txt.strip(), None)
        return res_wa.get("detail", "Selesai.")

    return await generate_chat_reply(arg, cfg, mode=mode)


def _pipe_prev_result_into_step(
    step: Dict[str, Any],
    prev_outputs: List[Dict[str, str]],
) -> Dict[str, Any]:
    """Chains rich output from prior steps into downstream document/typing/messaging steps."""
    if not prev_outputs:
        return step
    rich_tools = {
        "web_research", "web_answer", "read_any_file", "ask_doc", "search_all_drives",
        "file_operation", "status", "full_diagnostics", "battery_status", "read_clipboard",
        "run_powershell", "weather", "vision_screen", "ocr_screen",
    }
    last_rich = next((p["output"] for p in reversed(prev_outputs) if p.get("tool") in rich_tools and p.get("output")), "")
    if not last_rich:
        last_rich = prev_outputs[-1].get("output", "")
    if not last_rich:
        return step

    t = str(step.get("tool") or "chat").strip()
    a = str(step.get("arg") or "").strip()
    if "{{PREV}}" in a:
        return {"tool": t, "arg": a.replace("{{PREV}}", last_rich[:4500])}

    generic_refs = ("hasilnya", "hasil", "rangkumannya", "laporannya", "itu", "barusan", "datanya")
    if t in ("create_rich_document", "create_file"):
        if "|||" in a:
            fname, _, body = a.partition("|||")
            if not body.strip() or body.strip().lower() in generic_refs or len(body.strip()) < 20:
                return {"tool": t, "arg": f"{fname.strip()}|||{last_rich[:4500]}"}
        else:
            return {"tool": t, "arg": f"{a}|||{last_rich[:4500]}"}
    elif t == "type_text" and (not a or a.lower() in generic_refs):
        return {"tool": t, "arg": last_rich[:1800]}
    elif t == "send_wa_to" and "|||" in a:
        ph, _, msg_b = a.partition("|||")
        if not msg_b.strip() or msg_b.strip().lower() in generic_refs:
            return {"tool": t, "arg": f"{ph.strip()}|||{last_rich[:1000]}"}
    elif t == "remember" and (not a or a.lower() in generic_refs):
        return {"tool": t, "arg": last_rich[:500]}
    return step


async def _smart_recover_step(
    command_text: str,
    failed_step: Dict[str, Any],
    fail_result: str,
    cfg: AppConfig,
    attachments: List[str],
    source: str = "web",
    supplied_pin: str = "",
) -> Optional[str]:
    """Autonomous self-healing recovery when a primary step fails or cannot find a target."""
    t = failed_step.get("tool", "")
    arg = str(failed_step.get("arg") or "")

    if t == "close":
        last = await asyncio.to_thread(get_last_opened_target)
        if last and last.get("name") and last["name"].lower() not in arg.lower():
            retry = await asyncio.to_thread(close_process, last["name"])
            if not is_failure_result(retry):
                return retry
        for br in ("browser", "brave", "chrome", "edge", "firefox"):
            if br in (command_text or "").lower() or br in arg.lower():
                retry = await asyncio.to_thread(close_process, "browser" if br == "browser" else br)
                if not is_failure_result(retry):
                    return retry

    if t == "open":
        m_br = re.search(r"(.+?)\s+(?:di|pakai|via)\s+(brave|chrome|edge|firefox)\b", arg, flags=re.I)
        if m_br:
            return await asyncio.to_thread(open_url_in_browser, m_br.group(1).strip(), m_br.group(2).strip())

    from .ufo_bridge import collect_gemini_keys

    if collect_gemini_keys(cfg) or cfg.openai_compat_key.strip():
        from .super_skills import ask_smart_llm

        open_wins, fg, last_op = await asyncio.gather(
            asyncio.to_thread(list_open_windows),
            asyncio.to_thread(get_active_window_title),
            asyncio.to_thread(get_last_opened_target),
        )
        prompt = (
            "Langkah awal GEANZ gagal. Pikirkan solusi alternatif TERBAIK lalu keluarkan JSON array 1-2 langkah.\n"
            f"Perintah asli user: {command_text}\n"
            f"Langkah gagal: {t}({arg}) -> Hasil gagal: {fail_result}\n"
            f"Jendela aktif: {fg}\n"
            f"Jendela terbuka sekarang:\n{open_wins[:500]}\n"
            f"Terakhir dibuka GEANZ: {last_op}\n"
            "Tool: close, manage_window (close|||judul), open, open_in_browser (situs|||browser), "
            "hotkey, search_all_drives, read_any_file, create_rich_document, web_research, file_operation, power_system_control, run_powershell, agent_loop, ufo3, chat.\n"
            "ATURAN: DILARANG memanggil close_all_safe saat gagal menutup satu aplikasi! Balas STRICT JSON array: [{\"tool\":\"...\",\"arg\":\"...\"}]"
        )
        ai_raw = await ask_smart_llm(prompt, cfg, max_tokens=400, temperature=0.1)
        rec_steps = _extract_json_plan(ai_raw or "")
        if rec_steps:
            rec_clean = _sanitize_plan_steps(rec_steps)[:2]
            outs: List[str] = []
            for rs in rec_clean:
                if (rs.get("tool") == t and rs.get("arg") == arg) or (
                    rs.get("tool") == "manage_window" and "close_all_safe" in str(rs.get("arg") or "")
                ):
                    continue
                try:
                    ro = await execute_step(rs, cfg, attachments, source=source, supplied_pin=supplied_pin)
                    if ro and not is_failure_result(ro):
                        outs.append(ro)
                except Exception:
                    continue
            if outs:
                return "\n".join(outs)
    return None


async def process_command(
    command_text: str,
    source: str = "web",
    image_path: Optional[Path] = None,
    with_voice: bool = True,
    mode: str = "auto",
    prebuilt_plan: Optional[List[Dict[str, Any]]] = None,
    prebuilt_chat_reply: str = "",
    defer_voice: bool = False,
    pin: str = "",
) -> Dict[str, Any]:
    from .ufo_bridge import ACTIVITY_BUS

    cfg = await asyncio.to_thread(load_config)
    try:
        from .storage import extract_and_save_user_facts

        await asyncio.to_thread(extract_and_save_user_facts, command_text)
    except Exception:
        pass
    try:
        await asyncio.to_thread(record_user_correction_if_any, command_text)
    except Exception:
        pass
    attachments: List[str] = []
    cmd_seq = ACTIVITY_BUS.emit(
        phase="thinking",
        title="Memahami Perintah",
        detail=(command_text or "")[:140],
        kind="command",
        last_command=command_text,
        active_tool="",
    )

    if image_path and image_path.exists():
        matched_skill_id = None
        plan = [{"tool": "vision_upload", "arg": command_text}]
        reply = await analyze_image(image_path, command_text, cfg)
        results = [reply]
    else:
        low = (command_text or "").lower().strip()
        matched_skill_id: Optional[int] = None
        if any(p in low for p in ("stop ufo", "hentikan ufo", "batalkan ufo", "cancel ufo")):
            _ok_c, msg_c = await asyncio.to_thread(ACTIVITY_BUS.cancel_job)
            plan = [{"tool": "ufo3_cancel", "arg": ""}]
            results = [msg_c]
        else:
            def _plan_precheck():
                macs = list_macros()
                mac_hit = match_macro_for_command(command_text, macs) is not None
                l_hit = None if mac_hit else match_learned_skill(command_text)
                loc_plan = plan_local(command_text)
                return mac_hit, l_hit, loc_plan

            macro_hit, learned_hit, local_plan = await asyncio.to_thread(_plan_precheck)
            local_is_chat = all(s.get("tool") == "chat" for s in local_plan)
            is_explicit_quick = (
                len(local_plan) == 1
                and local_plan[0].get("tool") in ("teach_skill", "set_profile", "forget_skill", "list_learned", "wa_menu", "switch_voice", "capabilities", "geanz_control", "close", "shutdown", "restart_pc")
            )
            if learned_hit and not is_explicit_quick:
                if learned_hit.get("category") == "taught" or local_is_chat:
                    plan = list(learned_hit.get("steps") or []) or local_plan
                    matched_skill_id = int(learned_hit["id"])
                else:
                    plan = local_plan
            elif prebuilt_plan and not macro_hit and not is_explicit_quick and (local_is_chat or len(command_text.split()) >= 5):
                # Prefer rich single-pass Gemini Audio understanding when available on multi-word utterances
                plan = _sanitize_plan_steps(prebuilt_plan)
            elif mode in ("godmode", "council") and not macro_hit and not is_explicit_quick and (local_is_chat or any(s.get("tool") == "godmode" for s in local_plan)):
                plan = [{"tool": "godmode", "arg": command_text}]
            elif mode == "ufo" and not macro_hit and not any(s.get("tool") == "ufo3" for s in local_plan):
                fast_tools = {
                    "status", "full_diagnostics", "battery_status", "volume", "volume_delta", "mute",
                    "brightness", "lock", "screenshot", "camera_photo", "clean_ram", "weather",
                    "cancel_shutdown", "away_on", "away_off", "play_music", "youtube_search",
                    "google_search", "web_answer", "web_research", "media", "open", "open_in_browser",
                    "open_folder", "close", "focus", "manage_window", "type_text", "type_in_app", "hotkey",
                    "remember", "recall", "search_file", "search_all_drives", "read_any_file",
                    "create_rich_document", "file_operation", "power_system_control",
                    "teach_skill", "set_profile", "list_learned", "forget_skill", "capabilities",
                    "list_windows", "list_apps", "ocr_screen",
                    "wa_menu", "top_processes", "wifi_status", "read_clipboard", "empty_recycle_bin",
                }
                if not all(s.get("tool") in fast_tools for s in local_plan):
                    plan = [{"tool": "ufo3", "arg": command_text}]
                else:
                    plan = local_plan
            else:
                needs_llm = (not macro_hit) and any(s.get("tool") == "chat" for s in local_plan)
                plan = None
                if needs_llm:
                    plan = await plan_with_gemini(command_text, cfg)
                    if not plan:
                        plan = await plan_with_openai_compat(command_text, cfg)
                    if not plan:
                        plan = await plan_with_ollama(command_text, cfg)
                if not plan:
                    plan = local_plan
                else:
                    plan = _sanitize_plan_steps(plan)

            results: List[str] = []
            prev_outputs: List[Dict[str, str]] = []
            for idx, raw_step in enumerate(plan):
                step = _pipe_prev_result_into_step(raw_step, prev_outputs)
                plan[idx] = step
                tool_name = str(step.get("tool", "chat"))
                ACTIVITY_BUS.emit(
                    phase="ufo_running" if tool_name == "ufo3" else "executing",
                    title=f"Menjalankan {tool_name}",
                    detail=str(step.get("arg", ""))[:140],
                    kind="step",
                    active_tool=tool_name,
                )
                try:
                    if tool_name == "chat":
                        step_arg_s = str(step.get("arg") or "").strip()
                        if prebuilt_chat_reply and len(prebuilt_chat_reply.strip()) >= 2:
                            out = prebuilt_chat_reply.strip()
                        elif len(step_arg_s) > len(command_text.strip()) + 55 and step_arg_s.lower() != command_text.strip().lower():
                            out = step_arg_s
                        else:
                            out = await execute_step({"tool": "chat", "arg": command_text}, cfg, attachments, source=source, supplied_pin=pin, mode=mode)
                    else:
                        out = await execute_step(step, cfg, attachments, source=source, supplied_pin=pin, mode=mode)
                except Exception as exc:
                    out = f"Gagal menjalankan {step.get('tool', 'aksi')}: {exc}"

                if (
                    is_failure_result(out)
                    and "ditolak:" not in out.lower()
                    and tool_name not in ("chat", "wa_menu", "capabilities", "recall", "list_learned", "godmode", "agent_loop")
                ):
                    recovered = await _smart_recover_step(command_text, step, out, cfg, attachments, source=source, supplied_pin=pin)
                    if recovered:
                        out = recovered
                prev_outputs.append({"tool": tool_name, "output": out})
                results.append(out)
                if step.get("tool") in ("open", "open_in_browser") and idx + 1 < len(plan):
                    nxt_tool = plan[idx + 1].get("tool")
                    if nxt_tool in ("vision_screen", "ocr_screen"):
                        await asyncio.sleep(2.3)
                    elif nxt_tool in ("type_text", "hotkey"):
                        target_win = step.get("arg", "")
                        for _ in range(12):
                            await asyncio.sleep(0.3)
                            res_focus = await asyncio.to_thread(focus_window, target_win)
                            if res_focus.startswith("Fokus diarahkan ke:"):
                                await asyncio.sleep(0.35)
                                if "word" in target_win.lower():
                                    await asyncio.to_thread(send_hotkey, "enter")
                                    await asyncio.sleep(0.5)
                                if nxt_tool == "type_text":
                                    await asyncio.to_thread(click_focused_window_center)
                                    await asyncio.sleep(0.1)
                                break

    results = [r for r in results if r]
    combined_reply = "\n".join(results) or "Siap, perintah sudah diproses."
    if attachments:
        try:
            await asyncio.to_thread(set_state, "last_attachment", attachments[-1])
        except Exception:
            pass
    status = "error" if results and all(is_failure_result(r) for r in results) else "ok"

    voice_path = None
    voice_pending = False
    if with_voice and cfg.voice_reply_enabled:
        if defer_voice:
            voice_pending = True
            asyncio.create_task(_bg_synthesize_and_notify(combined_reply, cfg.voice_name, command_text, target_cmd_seq=cmd_seq))
        else:
            try:
                voice_path = await synthesize_jarvis_voice(combined_reply, cfg.voice_name)
            except Exception:
                voice_path = None

    has_voice = bool(voice_path and voice_path.exists())
    v_file_str = str(voice_path) if has_voice and voice_path else ""
    ACTIVITY_BUS.emit(
        phase="speaking" if (has_voice or voice_pending) else "idle",
        title="Selesai" if status == "ok" else "Terjadi Kendala",
        detail=combined_reply[:200],
        kind="reply",
        last_command=command_text,
        last_reply=combined_reply,
        has_voice=has_voice,
        voice_file=v_file_str,
        active_tool="",
    )
    await asyncio.to_thread(log_command, source, command_text, plan, combined_reply, status)
    try:
        await asyncio.to_thread(
            learn_from_outcome,
            command_text,
            plan,
            combined_reply,
            status,
            matched_skill_id if not (image_path and image_path.exists()) and not any(s.get("tool") == "ufo3_cancel" for s in plan) else None,
        )
    except Exception:
        pass
    from .cognitive_skills import analyze_skill

    skill_act = analyze_skill(command_text, mode=mode)
    return {
        "ok": True,
        "command": command_text,
        "plan": plan,
        "reply": combined_reply,
        "attachments": attachments,
        "has_voice": has_voice,
        "voice_file": v_file_str,
        "voice_seq": ACTIVITY_BUS.snapshot().get("voice_seq", 0),
        "voice_pending": voice_pending,
        "skill_name": skill_act["skill_name"],
        "skill_label": skill_act["skill_label"],
        "skill_active": bool(skill_act["should_emit_skill"]),
    }
