from __future__ import annotations

import asyncio
import json
import re
import time
from typing import Any, Dict, List, Optional
from urllib.parse import urlparse

import httpx

from .config import AppConfig
from .learning_engine import build_adaptive_context
from .semantic_memory import semantic_recall_context
from .storage import list_command_logs, list_memories
from .system_tools import (
    get_active_window_title,
    get_last_opened_target,
    list_open_windows,
    web_answer,
)

# Shared fail-fast circuit-breaker state across voice STT, planner, chat, & Edge-TTS
_GEMINI_COOLDOWN_UNTIL: float = 0.0
_OPENAI_COOLDOWN_UNTIL: float = 0.0
_EDGE_COOLDOWN_UNTIL: float = 0.0


def is_gemini_cooling() -> bool:
    return time.time() < _GEMINI_COOLDOWN_UNTIL


def trip_gemini_cooldown(seconds: float = 90.0) -> None:
    global _GEMINI_COOLDOWN_UNTIL
    _GEMINI_COOLDOWN_UNTIL = max(_GEMINI_COOLDOWN_UNTIL, time.time() + seconds)


def is_openai_cooling() -> bool:
    return time.time() < _OPENAI_COOLDOWN_UNTIL


def trip_openai_cooldown(seconds: float = 90.0) -> None:
    global _OPENAI_COOLDOWN_UNTIL
    _OPENAI_COOLDOWN_UNTIL = max(_OPENAI_COOLDOWN_UNTIL, time.time() + seconds)


def is_edge_cooling() -> bool:
    return time.time() < _EDGE_COOLDOWN_UNTIL


def trip_edge_cooldown(seconds: float = 90.0) -> None:
    global _EDGE_COOLDOWN_UNTIL
    _EDGE_COOLDOWN_UNTIL = max(_EDGE_COOLDOWN_UNTIL, time.time() + seconds)


def _extract_json_plan(txt: str) -> Optional[List[Dict[str, Any]]]:
    s = (txt or "").strip()
    if not s:
        return None
    s = re.sub(r"^```(?:json)?\s*|\s*```$", "", s, flags=re.I | re.S).strip()
    candidates = [s]
    m_arr = re.search(r"\[.*\]", s, flags=re.S)
    if m_arr:
        candidates.append(m_arr.group(0))
    m_obj = re.search(r"\{.*\}", s, flags=re.S)
    if m_obj:
        candidates.append(m_obj.group(0))
    for cand in candidates:
        try:
            parsed = json.loads(cand)
        except Exception:
            continue
        if isinstance(parsed, dict) and isinstance(parsed.get("steps"), list):
            parsed = parsed["steps"]
        if isinstance(parsed, list) and parsed:
            steps = [{"tool": str(x.get("tool", "chat")), "arg": str(x.get("arg", ""))} for x in parsed if isinstance(x, dict)]
            if steps:
                return steps
    return None


def _build_brain_context(command_text: str = "") -> str:
    """Builds compact live desktop context + semantic memory + sanitized recent logs for LLM calls."""
    parts: List[str] = []
    try:
        fg = get_active_window_title()
        if fg:
            parts.append(f"Jendela aktif saat ini: {fg}")
        wins = list_open_windows()
        if wins and "Tidak ada" not in wins:
            parts.append(wins.replace("\n", " ")[:360])
        last_op = get_last_opened_target()
        if last_op and last_op.get("name"):
            parts.append(f"Terakhir dibuka GEANZ: {last_op['name']} ({last_op.get('kind', '')})")
    except Exception:
        pass
    try:
        adaptive = build_adaptive_context(command_text)
        if adaptive:
            parts.append(adaptive)
    except Exception:
        pass
    try:
        if command_text and len(command_text.strip()) >= 4:
            sem_ctx = semantic_recall_context(command_text, limit=3)
            if sem_ctx:
                parts.append(sem_ctx)
        mems = list_memories(limit=6)
        if mems:
            parts.append("Catatan diingat: " + " | ".join(m["content"][:80] for m in mems))
    except Exception:
        pass
    try:
        logs = list_command_logs(limit=10)
        safe_hist: List[str] = []
        for x in reversed(logs):
            if x.get("status") != "ok":
                continue
            p_tools = {str(st.get("tool", "")) for st in (x.get("plan") or []) if isinstance(st, dict)}
            if p_tools & {"gen_password", "read_clipboard", "set_profile"}:
                continue
            res_s = str(x.get("result_text") or "")
            if "password acak" in res_s.lower() or "isi clipboard:" in res_s.lower():
                continue
            safe_hist.append(f"- User: {str(x.get('command_text', ''))[:90]} -> GEANZ: {res_s[:160]}")
        if safe_hist:
            parts.append("Riwayat percakapan terakhir:\n" + "\n".join(safe_hist[-6:]))
    except Exception:
        pass
    return "\n".join(parts)


async def _resolve_openai_compat(cfg: AppConfig) -> Optional[tuple[str, str, str]]:
    key = (cfg.openai_compat_key or "").strip()
    if not key:
        return None
    base = (cfg.openai_compat_base_url or "https://api.groq.com/openai/v1").rstrip("/")
    model = (cfg.openai_compat_model or "llama-3.3-70b-versatile").strip()
    host = (urlparse(base).hostname or "").lower()
    if key.startswith("sk-or-") and (host == "groq.com" or host.endswith(".groq.com")):
        base = "https://openrouter.ai/api/v1"
        model = "nvidia/nemotron-3.5-lightning:free"
    return key, base, model


_PLANNER_TOOLS_SPEC = (
    "Tool tersedia persis: status, full_diagnostics, battery_status, ocr_screen, screenshot, camera_photo (foto webcam asli), "
    "resend_last (kirim ulang foto/ss terakhir), open_in_browser (situs|||browser), vision_screen, clean_ram, empty_recycle_bin, "
    "top_processes, wifi_status, speedtest, disk_usage, uptime, news_brief, "
    "web_research (riset web/berita live & ringkas langsung dibaca), search_all_drives (cari file/folder di C:\\ D:\\ O:\\), "
    "read_any_file (baca pdf/docx/xlsx/pptx/kode|||pertanyaan), "
    "create_rich_document (nama_atau_path|||isi_atau_topik Word/Excel/PPTX/HTML/MD), "
    "file_operation (list/copy/move/rename/mkdir/unzip|src|dst), "
    "power_system_control (dark/light mode, high performance/hemat, Settings, uninstall apps settings, drives), "
    "uninstall_app (tutup & copot aplikasi + bersihkan folder sisa), "
    "geanz_control (mute_voice/unmute_voice/hands_free_off/hands_free_on/shutdown_geanz), "
    "teach_skill (pemicu|||aksi), set_profile (key|||value), list_learned, forget_skill, switch_voice, "
    "open, open_folder, organize_downloads, find_large_files, zip_file, focus, close, manage_window (aksi|||target), "
    "type_text, type_in_app (app|||teks), clear_app_text, hotkey, scroll_screen, ui_inspect, ui_click, "
    "google_search, youtube_search, weather, play_music, media, create_file (nama|||isi), read_clipboard, copy_clipboard, gen_password, "
    "volume, volume_delta, mute, brightness, lock, sleep_pc, restart_pc, shutdown, cancel_shutdown, "
    "search_file, remember, recall, ask_doc, away_on, away_off, send_wa_to (nomor|||pesan), run_powershell, "
    "browser_task, agent_loop (ReAct Super Agent multi-langkah), godmode (orkestrasi paralel + verifikasi & kritik lintas-model), ufo3, chat."
)


def _clean_llm_text(txt: str) -> str:
    s = re.sub(r"<think>.*?</think>", "", txt or "", flags=re.S | re.I)
    return s.strip()


async def plan_with_gemini(command_text: str, cfg: AppConfig) -> Optional[List[Dict[str, Any]]]:
    from .ufo_bridge import GEMINI_MODELS, collect_gemini_keys, extract_gemini_text, gemini_gen_config, post_gemini_with_rotation

    if not collect_gemini_keys(cfg) or is_gemini_cooling():
        return None
    ctx_block = await asyncio.to_thread(_build_brain_context, command_text)
    prompt = (
        "Kamu adalah perencana aksi untuk GEANZ Super AI Assistant di Windows dengan akses penuh laptop (C:, D:, O:). "
        "Ubah perintah user menjadi JSON array berisi langkah berurutan: "
        '[{"tool": "<nama_tool>", "arg": "<argumen_string>"}]. '
        + _PLANNER_TOOLS_SPEC
        + "\nAturan penting: "
        "1) Untuk berita terkini/update/fakta/kurs/riset web -> 'web_research'. JANGAN pakai 'web_research' untuk karangan kreatif/cerita fiksi/horor/puisi -> pakai 'chat'. "
        "2) Untuk 'matikan suara/mic/hai geanz/geanz' -> 'geanz_control'. Untuk 'matikan/tutup <app>' -> 'close'. Untuk 'uninstall/hapus aplikasi' -> 'uninstall_app'. "
        "3) Untuk 'rangkum isi layar/halaman ke notepad' -> pakai 'vision_screen' lalu 'open: notepad' lalu 'type_in_app: notepad|||{{PREV}}'. "
        "3) Untuk putar musik/video -> 'play_music'. Untuk buka situs di browser tertentu -> 'open_in_browser' ('situs|||browser'). "
        "4) Untuk buat Word/Excel/PPTX/HTML -> 'create_rich_document'; kelanjutan langkah sebelumnya pakai '{{PREV}}'. "
        "5) Buka aplikasi lalu ketik teks -> pecah 'open' lalu 'type_text'. Perintah 'tulis status baterai/wifi/laptop' -> pecah [tool_info, 'type_text': '{{PREV}}']. "
        "6) Jika ngobrol/bertanya/minta cerita/diskusi -> 'chat' dengan 'arg' = PERTANYAAN ASLI USER PERSIS.\n"
        + (f"\nKONTEKS & MEMORI ADAPTIF:\n{ctx_block}\n" if ctx_block else "")
        + f"\nPerintah user: {command_text}"
    )
    from .ufo_bridge import GEMINI_MODELS, extract_gemini_text, gemini_gen_config, post_gemini_with_rotation

    data, _model, kind = await post_gemini_with_rotation(
        cfg,
        GEMINI_MODELS[:3],
        lambda model: {
            "contents": [{"parts": [{"text": prompt}]}],
            "generationConfig": gemini_gen_config(
                model, temperature=0.1, responseMimeType="application/json"
            ),
        },
        timeout_sec=10.0,
    )
    if data:
        txt = extract_gemini_text(data)
        steps = _extract_json_plan(txt)
        if steps:
            return steps
    elif kind in ("auth", "rate_limit"):
        trip_gemini_cooldown(15.0 if kind == "rate_limit" else 180.0)
    elif kind == "network":
        trip_gemini_cooldown(45.0)
    return None


async def plan_with_openai_compat(command_text: str, cfg: AppConfig) -> Optional[List[Dict[str, Any]]]:
    if is_openai_cooling():
        return None
    resolved = await _resolve_openai_compat(cfg)
    if not resolved:
        return None
    key, base, model = resolved
    ctx_block = await asyncio.to_thread(_build_brain_context, command_text)
    prompt = (
        "Kamu adalah perencana aksi untuk GEANZ Super AI Assistant di Windows. "
        "Keluarkan STRICT JSON array: "
        '[{"tool": "<nama_tool>", "arg": "<argumen_string>"}]. '
        + _PLANNER_TOOLS_SPEC
        + "\nPakai 'web_research' untuk berita/fakta, 'create_rich_document' untuk docx/xlsx/pptx, "
        "'chat' untuk obrolan bebas.\n"
        + (f"\nKONTEKS & MEMORI ADAPTIF:\n{ctx_block}\n" if ctx_block else "")
        + f"\nPerintah user: {command_text}"
    )
    candidates = [model]
    if "openrouter.ai" in base:
        for fb in ("openrouter/free", "nvidia/nemotron-3.5-lightning:free", "meta-llama/llama-3.3-70b-instruct:free"):
            if fb not in candidates:
                candidates.append(fb)
    all_429 = True
    net_fails = 0
    for cand_model in candidates:
        try:
            async with httpx.AsyncClient(timeout=14.0) as client:
                r = await client.post(
                    f"{base}/chat/completions",
                    headers={"Authorization": f"Bearer {key}", "Content-Type": "application/json"},
                    json={
                        "model": cand_model,
                        "temperature": 0.1,
                        "max_tokens": 550,
                        "messages": [{"role": "user", "content": prompt}],
                    },
                )
                r.raise_for_status()
                msg_obj = (r.json().get("choices") or [{}])[0].get("message") or {}
                txt = str(msg_obj.get("content") or "").strip()
                steps = _extract_json_plan(txt)
                if steps:
                    return steps
                all_429 = False
        except httpx.HTTPStatusError as exc:
            if exc.response.status_code != 429:
                all_429 = False
            continue
        except (httpx.ConnectError, httpx.TimeoutException, OSError):
            all_429 = False
            net_fails += 1
            if net_fails >= 2:
                trip_openai_cooldown(60.0)
                return None
        except Exception:
            all_429 = False
            continue
    if all_429:
        trip_openai_cooldown(300.0)
    return None


async def _pick_ollama_model(cfg: AppConfig) -> Optional[str]:
    base = (cfg.ollama_url or "http://localhost:11434").rstrip("/")
    if cfg.ollama_model.strip():
        return cfg.ollama_model.strip()
    try:
        async with httpx.AsyncClient(timeout=1.2) as client:
            r = await client.get(f"{base}/api/tags")
            r.raise_for_status()
            models = r.json().get("models") or []
            if models:
                return str(models[0].get("name") or "")
    except Exception:
        return None
    return None


async def plan_with_ollama(command_text: str, cfg: AppConfig) -> Optional[List[Dict[str, Any]]]:
    model = await _pick_ollama_model(cfg)
    if not model:
        return None
    base = (cfg.ollama_url or "http://localhost:11434").rstrip("/")
    ctx_block = await asyncio.to_thread(_build_brain_context, command_text)
    prompt = (
        "Ubah perintah user menjadi STRICT JSON array langkah: "
        '[{"tool": "<nama_tool>", "arg": "<argumen>"}]. '
        + _PLANNER_TOOLS_SPEC
        + (f"\nKonterks: {ctx_block[:500]}\n" if ctx_block else "\n")
        + f"Perintah user: {command_text}"
    )
    try:
        async with httpx.AsyncClient(timeout=20.0) as client:
            r = await client.post(
                f"{base}/api/generate",
                json={"model": model, "prompt": prompt, "format": "json", "stream": False},
            )
            r.raise_for_status()
            txt = r.json().get("response", "").strip()
            return _extract_json_plan(txt)
    except Exception:
        return None


async def generate_chat_reply(arg: str, cfg: AppConfig, mode: str = "auto") -> str:
    low_arg = (arg or "").strip().lower()

    def _collect_chat_state() -> tuple[str, List[Dict[str, str]]]:
        ctx = _build_brain_context(arg)
        turns: List[Dict[str, str]] = []
        try:
            from .storage import list_command_logs, list_profile_facts

            facts = list_profile_facts(limit=12)
            if facts:
                fact_lines = [
                    f"- {f.get('key') or f.get('fact_key')}: {f.get('value') or f.get('fact_value')}"
                    for f in facts
                    if (f.get("value") or f.get("fact_value"))
                ]
                if fact_lines:
                    ctx = "[IDENTITAS & PREFERENSI USER WAJIB]\n" + "\n".join(fact_lines) + "\n\n" + ctx
            logs = list_command_logs(limit=6)
            for row in reversed(logs):
                u_txt = str(row.get("command_text") or "").strip()
                a_txt = str(row.get("result_text") or "").strip()
                st = str(row.get("status") or "").lower()
                if not u_txt or not a_txt or st == "error":
                    continue
                if u_txt.strip().lower() == low_arg:
                    continue
                if a_txt.startswith("Maaf, model AI sedang sibuk"):
                    continue
                turns.append({"user": u_txt[:240], "assistant": a_txt[:420]})
        except Exception:
            pass
        return ctx, turns[-4:]

    ctx_block, history_turns = await asyncio.to_thread(_collect_chat_state)
    from .cognitive_skills import analyze_skill, build_chat_system_prompt
    from .godmode import select_model_tier

    eff_mode = (mode or "auto").strip().lower() or "auto"
    skill_act = analyze_skill(arg, mode=eff_mode)
    tier_cfg = select_model_tier(arg, skill_name=skill_act["skill_name"], mode=eff_mode)
    smart_sys = build_chat_system_prompt(arg, ctx_block=ctx_block, mode=eff_mode)
    skill_temp = float(skill_act.get("temperature", 0.55))

    gemini_contents: List[Dict[str, Any]] = []
    openai_messages: List[Dict[str, str]] = [{"role": "system", "content": smart_sys}]
    for t in history_turns:
        gemini_contents.append({"role": "user", "parts": [{"text": t["user"]}]})
        gemini_contents.append({"role": "model", "parts": [{"text": t["assistant"]}]})
        openai_messages.append({"role": "user", "content": t["user"]})
        openai_messages.append({"role": "assistant", "content": t["assistant"]})
    gemini_contents.append({"role": "user", "parts": [{"text": arg}]})
    openai_messages.append({"role": "user", "content": arg})

    from .ufo_bridge import collect_gemini_keys, extract_gemini_text, gemini_gen_config, post_gemini_with_rotation

    if collect_gemini_keys(cfg) and not is_gemini_cooling():
        data, _model, kind = await post_gemini_with_rotation(
            cfg,
            tier_cfg["gemini_models"],
            lambda model: {
                "contents": gemini_contents,
                "systemInstruction": {"parts": [{"text": smart_sys}]},
                "generationConfig": gemini_gen_config(
                    model, temperature=skill_temp, maxOutputTokens=int(tier_cfg["max_tokens"])
                ),
            },
            timeout_sec=14.0 if tier_cfg["tier"] == "frontier" else 12.0,
        )
        if data:
            ans = _clean_llm_text(extract_gemini_text(data))
            if ans:
                return ans
        elif kind in ("auth", "rate_limit"):
            trip_gemini_cooldown(15.0 if kind == "rate_limit" else 180.0)
        elif kind == "network":
            trip_gemini_cooldown(45.0)

    resolved = await _resolve_openai_compat(cfg) if not is_openai_cooling() else None
    if resolved:
        key, base, model = resolved
        chat_cands = [model]
        if "openrouter.ai" in base:
            for fb in tier_cfg["openrouter_models"]:
                if fb not in chat_cands:
                    chat_cands.append(fb)
        all_429 = True
        net_fails = 0
        for cand_m in chat_cands:
            try:
                async with httpx.AsyncClient(timeout=15.0) as client:
                    r = await client.post(
                        f"{base}/chat/completions",
                        headers={"Authorization": f"Bearer {key}", "Content-Type": "application/json"},
                        json={
                            "model": cand_m,
                            "temperature": round(skill_temp, 2),
                            "max_tokens": min(int(tier_cfg["max_tokens"]), 1100),
                            "messages": openai_messages,
                        },
                    )
                    r.raise_for_status()
                    msg_obj = (r.json().get("choices") or [{}])[0].get("message") or {}
                    ans = _clean_llm_text(str(msg_obj.get("content") or ""))
                    if ans:
                        return ans
                    all_429 = False
            except httpx.HTTPStatusError as exc:
                if exc.response.status_code != 429:
                    all_429 = False
                continue
            except (httpx.ConnectError, httpx.TimeoutException, OSError):
                all_429 = False
                net_fails += 1
                if net_fails >= 2:
                    trip_openai_cooldown(60.0)
                    break
            except Exception:
                all_429 = False
                continue
        if all_429:
            trip_openai_cooldown(300.0)

    ollama_model = await _pick_ollama_model(cfg)
    if ollama_model:
        base = (cfg.ollama_url or "http://localhost:11434").rstrip("/")
        try:
            async with httpx.AsyncClient(timeout=20.0) as client:
                r = await client.post(
                    f"{base}/api/generate",
                    json={
                        "model": ollama_model,
                        "prompt": f"Kamu adalah Jarvis, asisten pribadi santai & cerdas berbahasa Indonesia. Jawab singkat dan membantu: {arg}",
                        "stream": False,
                    },
                )
                r.raise_for_status()
                ans = r.json().get("response", "").strip()
                if ans:
                    return ans
        except Exception:
            pass

    is_info_query = (
        "?" in low_arg
        or any(
            low_arg.startswith(p)
            for p in ("apa ", "siapa ", "kapan ", "dimana ", "mengapa ", "bagaimana ", "berapa ", "harga ", "kurs ", "berita ", "info ", "arti ")
        )
    )
    if is_info_query:
        web_res = await asyncio.to_thread(web_answer, arg)
        if web_res and not web_res.startswith("Tidak ditemukan") and not web_res.startswith("Gagal"):
            return web_res

    return (
        "Maaf, model AI sedang sibuk sementara. Coba ulangi sekali lagi, atau langsung beri perintah sistem seperti buka/tutup aplikasi, screenshot, atau riset web."
    )
