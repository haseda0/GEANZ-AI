from __future__ import annotations

import asyncio
import base64
import json
import re
import time
from pathlib import Path
from typing import Any, Dict, List, Optional

import httpx
import psutil
from fastapi import APIRouter, File, Form, HTTPException, Request, UploadFile
from fastapi.responses import FileResponse, StreamingResponse
from pydantic import BaseModel

from .brain import _build_brain_context, process_command
from .config import load_config, require_pin_or_403, verify_local_hud_token
from .llm_gateway import is_gemini_cooling, trip_gemini_cooldown
from .system_tools import get_active_window_title, get_last_opened_target, get_telemetry
from .ufo_bridge import (
    ACTIVITY_BUS,
    GEMINI_MODELS,
    check_ufo3_ready,
    extract_gemini_text,
    gemini_gen_config,
    post_gemini_with_rotation,
    start_ufo3_background,
    sync_ufo_api_keys,
)

router = APIRouter()

_WAKE_PREFIX_RE = re.compile(
    r"^(?:(?:hai|halo|hay|hey|hei|oke|ok|hi|tolong|coba)\s+)?(?:jarvis|geanz|gians|gans|jens|genz|jeans|genes|ufo)\b[,:\s\-]*",
    flags=re.I,
)
_WAKE_ONLY_NOISE_RE = re.compile(
    r"^(?:hai|halo|hay|hey|hei|oke|ok|hi|jarvis|geanz|gians|gens|gans|jeans|genes|jens|genz|sama nih)$",
    flags=re.I,
)


class PhaseUpdate(BaseModel):
    phase: Optional[str] = None
    mode: Optional[str] = None
    title: str = ""
    detail: str = ""


class UfoAsyncRequest(BaseModel):
    task: str
    pin: str = ""


def _clean_transcript(text: str) -> str:
    cleaned = (text or "").strip().strip('"').strip("'").rstrip(".!?…,:;").strip()
    for _ in range(2):
        nxt = _WAKE_PREFIX_RE.sub("", cleaned).strip().rstrip(".!?…,:;").strip()
        if nxt == cleaned:
            break
        cleaned = nxt
    return cleaned


async def understand_audio_single_pass(
    audio_bytes: bytes, mime_type: str, api_key: Any, mode: str = "auto"
) -> Dict[str, Any]:
    """Single-pass Gemini Lite audio transcription + planning with multi-key rotation."""
    if not api_key or (isinstance(api_key, str) and not api_key.strip()):
        return {"ok": False, "error": "Gemini API key belum dikonfigurasi."}
    if is_gemini_cooling():
        return {"ok": False, "error": "Gemini STT sedang cooldown; langsung fallback ke STT offline."}
    if not audio_bytes or len(audio_bytes) < 256:
        return {"ok": False, "error": "Rekaman suara terlalu singkat."}

    b64 = base64.b64encode(audio_bytes).decode("ascii")
    last_op = get_last_opened_target()
    last_hint = f"Target terakhir={last_op['name']}. " if last_op and last_op.get("name") else ""
    prompt = (
        "Dengarkan audio perintah Windows GEANZ. Transkripsikan persis (ID/EN) tanpa kata sapaan awal ('hai geanz', 'hai jarvis'), "
        "dan rencanakan JSON array `steps` (`tool`, `arg`).\n"
        "Tools: status, full_diagnostics, battery_status, ocr_screen, screenshot, camera_photo, vision_screen, "
        "web_research, search_all_drives, read_any_file, create_rich_document, file_operation, power_system_control, "
        "uninstall_app, geanz_control (mute_voice/unmute_voice/hands_free_off/hands_free_on/shutdown_geanz), "
        "teach_skill, list_learned, forget_skill, switch_voice, open, open_in_browser, open_folder, focus, "
        "close, manage_window, type_text, type_in_app, hotkey, play_music, youtube_search, google_search, weather, media, "
        "create_file, volume, mute, brightness, clean_ram, empty_recycle_bin, wifi_status, lock, sleep_pc, search_file, "
        "remember, recall, ask_doc, run_powershell, agent_loop, ufo3, chat.\n"
        "Aturan: matikan/tutup browser atau app -> `close`; matikan mic/suara/geanz -> `geanz_control`; "
        "rangkum isi layar ke notepad -> `vision_screen` lalu `open: notepad` lalu `type_in_app: notepad|||{{PREV}}`; "
        "uninstall app -> `uninstall_app`; berita/fakta web -> `web_research`; cerita/ngobrol -> `chat` (`chat_reply` WAJIB selalu sopan, hangat, tidak pernah kasar/judes).\n"
        + f"Mode={mode}. {last_hint}"
        + 'JSON STRICT: {"transcript":"...","has_speech":true,"steps":[{"tool":"...","arg":"..."}],"chat_reply":"..."}'
    )

    data, model, kind = await post_gemini_with_rotation(
        api_key,
        GEMINI_MODELS[:2],
        lambda m: {
            "contents": [
                {
                    "parts": [
                        {"text": prompt},
                        {"inline_data": {"mime_type": mime_type, "data": b64}},
                    ]
                }
            ],
            "generationConfig": gemini_gen_config(
                m, temperature=0.0, responseMimeType="application/json"
            ),
        },
        timeout_sec=10.0,
    )
    if data:
        try:
            raw_txt = extract_gemini_text(data)
            parsed = json.loads(raw_txt)
            transcript = _clean_transcript(str(parsed.get("transcript") or ""))
            has_speech = bool(parsed.get("has_speech", bool(transcript))) and bool(transcript)
            raw_steps = parsed.get("steps") or []
            steps: List[Dict[str, str]] = [
                {"tool": str(s.get("tool", "chat")), "arg": str(s.get("arg", ""))}
                for s in raw_steps
                if isinstance(s, dict) and s.get("tool")
            ]
            chat_reply = str(parsed.get("chat_reply") or "").strip()
            return {
                "ok": True,
                "transcript": transcript,
                "has_speech": has_speech,
                "steps": steps,
                "chat_reply": chat_reply,
                "model": model,
            }
        except Exception:
            pass
    elif kind in ("auth", "rate_limit"):
        trip_gemini_cooldown(15.0 if kind == "rate_limit" else 180.0)
    elif kind == "network":
        trip_gemini_cooldown(45.0)
    return {"ok": False, "error": "Gagal menghubungi layanan transkripsi Gemini."}


_TELE_CACHE: Dict[str, Any] = {"ts": 0.0, "data": {}}
psutil.cpu_percent(interval=None)


def _fast_telemetry() -> Dict[str, Any]:
    now = time.time()
    if now - _TELE_CACHE["ts"] < 2.5 and _TELE_CACHE["data"]:
        return _TELE_CACHE["data"]
    vm = psutil.virtual_memory()
    bat = psutil.sensors_battery()
    data = {
        "cpu_pct": round(psutil.cpu_percent(interval=None), 1),
        "ram_pct": round(vm.percent, 1),
        "battery_pct": round(bat.percent, 0) if bat else None,
        "battery_plugged": bool(bat.power_plugged) if bat else None,
    }
    _TELE_CACHE["ts"] = now
    _TELE_CACHE["data"] = data
    return data


@router.get("/api/live/state")
async def api_live_state():
    cfg = await asyncio.to_thread(load_config)
    snap = ACTIVITY_BUS.snapshot()
    tele, ufo, fg = await asyncio.gather(
        asyncio.to_thread(_fast_telemetry),
        asyncio.to_thread(check_ufo3_ready, cfg),
        asyncio.to_thread(get_active_window_title),
    )
    return {
        **snap,
        "ufo3": ufo,
        "telemetry": tele,
        "active_window": fg,
    }


@router.post("/api/live/phase")
async def api_live_phase(req: PhaseUpdate):
    if req.mode:
        ACTIVITY_BUS.set_mode(req.mode)
    if req.phase is not None or req.title or req.detail:
        ACTIVITY_BUS.emit(phase=req.phase, title=req.title, detail=req.detail, kind="ui")
    return {"ok": True, "state": ACTIVITY_BUS.snapshot()}


@router.get("/api/events")
async def api_events(request: Request):
    loop = asyncio.get_running_loop()
    q = ACTIVITY_BUS.subscribe(loop)

    async def gen():
        try:
            init_payload = json.dumps({"kind": "snapshot", **ACTIVITY_BUS.snapshot()}, ensure_ascii=False)
            yield f"data: {init_payload}\n\n"
            while True:
                if await request.is_disconnected():
                    break
                try:
                    ev = await asyncio.wait_for(q.get(), timeout=12.0)
                    yield f"data: {json.dumps(ev, ensure_ascii=False)}\n\n"
                except asyncio.TimeoutError:
                    yield ": keepalive\n\n"
        finally:
            ACTIVITY_BUS.unsubscribe(loop, q)

    return StreamingResponse(gen(), media_type="text/event-stream")


@router.post("/api/voice/audio")
async def api_voice_audio(
    request: Request,
    file: UploadFile = File(...),
    mode: str = Form("auto"),
    with_voice: bool = Form(True),
    defer_voice: bool = Form(False),
    pin: str = Form(""),
):
    cfg = await asyncio.to_thread(load_config)
    raw = await file.read(15 * 1024 * 1024 + 1)
    if len(raw) > 15 * 1024 * 1024:
        raise HTTPException(status_code=413, detail="Ukuran audio maksimal 15 MB.")
    ctype = (file.content_type or "").lower()
    fname = (file.filename or "").lower()
    if "ogg" in ctype or ("webm" not in ctype and fname.endswith(".ogg")):
        mime = "audio/ogg"
    elif "mp4" in ctype or "m4a" in ctype or ("webm" not in ctype and (fname.endswith(".mp4") or fname.endswith(".m4a"))):
        mime = "audio/mp4"
    elif "mpeg" in ctype or "mp3" in ctype or ("webm" not in ctype and fname.endswith(".mp3")):
        mime = "audio/mp3"
    elif "wav" in ctype or ("webm" not in ctype and fname.endswith(".wav")):
        mime = "audio/wav"
    else:
        mime = "audio/webm"

    ACTIVITY_BUS.emit(phase="transcribing", title="Memahami Suara", detail="Hybrid Gemini + Faster-Whisper STT...", kind="voice")
    stt = await understand_audio_single_pass(raw, mime, cfg, mode=mode)
    if not stt.get("ok"):
        from .stt_engine import transcribe_audio_bytes_local

        ext = ".webm" if "webm" in mime else (".ogg" if "ogg" in mime else (".mp3" if "mp3" in mime else ".wav"))
        ACTIVITY_BUS.emit(phase="transcribing", title="STT Lokal Offline", detail="Faster-Whisper CPU menyimak...", kind="voice")
        local_stt = await asyncio.to_thread(transcribe_audio_bytes_local, raw, ext)
        if local_stt.get("ok"):
            local_txt = _clean_transcript(str(local_stt.get("transcript") or ""))
            stt = {
                "ok": True,
                "transcript": local_txt,
                "has_speech": bool(local_txt),
                "steps": [],
                "chat_reply": "",
                "model": local_stt.get("model", "faster-whisper-base-int8"),
            }
    if not stt.get("ok"):
        ACTIVITY_BUS.emit(phase="idle", title="Suara Gagal", detail=stt.get("error", ""), kind="error")
        return {"ok": False, "error": stt.get("error", "Transkripsi suara gagal."), "transcript": ""}

    transcript = (stt.get("transcript") or "").strip()
    if not transcript or not stt.get("has_speech"):
        ACTIVITY_BUS.emit(phase="idle", title="Hening", detail="Tidak ada perintah suara terdeteksi.", kind="voice")
        return {"ok": False, "error": "Suara tidak terdengar jelas. Coba ucapkan lebih dekat ke mikrofon.", "transcript": ""}

    if _WAKE_ONLY_NOISE_RE.match(transcript.rstrip(".!?…,:;").strip()):
        ACTIVITY_BUS.emit(phase="idle", title="Siap", detail="Menunggu perintah...", kind="voice")
        return {
            "ok": True,
            "command": transcript,
            "transcript": transcript,
            "plan": [{"tool": "chat", "arg": transcript}],
            "reply": "Ya, aku mendengarkan. Ada perintah apa?",
            "attachments": [],
            "has_voice": False,
            "voice_file": "",
            "voice_seq": ACTIVITY_BUS.snapshot().get("voice_seq", 0),
            "voice_pending": False,
            "stt_model": stt.get("model", ""),
        }

    eff_pin = pin or (request.headers.get("x-geanz-pin") or "")
    res = await process_command(
        transcript,
        source="voice",
        with_voice=with_voice,
        mode=mode,
        prebuilt_plan=stt.get("steps"),
        prebuilt_chat_reply=stt.get("chat_reply", ""),
        defer_voice=defer_voice,
        pin=eff_pin,
    )
    return {
        **res,
        "transcript": transcript,
        "stt_model": stt.get("model", ""),
    }


@router.post("/api/ufo3/start")
async def api_ufo3_start(req: UfoAsyncRequest, request: Request):
    task = (req.task or "").strip()
    if not task:
        raise HTTPException(status_code=400, detail="Tugas UFO³ tidak boleh kosong.")
    cfg = await asyncio.to_thread(load_config)
    require_pin_or_403(request, cfg, req.pin, "PIN keamanan diperlukan untuk menjalankan UFO³.")
    return start_ufo3_background(task, cfg)


@router.get("/api/ufo3/jobs/{job_id}")
async def api_ufo3_job(job_id: str):
    job = ACTIVITY_BUS.get_job(job_id)
    if not job:
        raise HTTPException(status_code=404, detail="Job UFO³ tidak ditemukan.")
    return {"ok": True, "job": job}


@router.post("/api/ufo3/cancel")
async def api_ufo3_cancel(job_id: Optional[str] = None):
    ok, detail = await asyncio.to_thread(ACTIVITY_BUS.cancel_job, job_id)
    return {"ok": ok, "detail": detail}


@router.post("/api/ufo3/sync-keys")
async def api_ufo3_sync_keys(request: Request):
    cfg = await asyncio.to_thread(load_config)
    require_pin_or_403(request, cfg, "", "PIN keamanan diperlukan untuk sinkronisasi key.")
    return await asyncio.to_thread(sync_ufo_api_keys, cfg)


@router.get("/api/ufo3/screenshot/{job_id}")
async def api_ufo3_screenshot(job_id: str):
    job = ACTIVITY_BUS.get_job(job_id)
    if not job or not job.get("log_dir"):
        raise HTTPException(status_code=404, detail="Job atau log UFO³ tidak ditemukan.")
    log_dir = Path(job["log_dir"])
    shots = sorted(log_dir.glob("action_step*.png"), key=lambda p: p.stat().st_mtime)
    if not shots:
        raise HTTPException(status_code=404, detail="Belum ada screenshot langkah UFO³.")
    return FileResponse(shots[-1], media_type="image/png")


@router.post("/api/system/shutdown-geanz")
async def api_system_shutdown_geanz(request: Request):
    import os
    from .config import DATA_DIR

    cfg = await asyncio.to_thread(load_config)
    client_host = (request.client.host if request.client else "").strip().lower()
    is_loopback = client_host in ("127.0.0.1", "::1", "localhost", "testclient")
    hud_tok = request.headers.get("x-geanz-hud-token") or ""
    has_hud_tok = is_loopback and verify_local_hud_token(hud_tok)
    if cfg.require_pin_sensitive and not has_hud_tok:
        require_pin_or_403(request, cfg, "", "PIN keamanan diperlukan untuk mematikan GEANZ.")

    DATA_DIR.mkdir(parents=True, exist_ok=True)
    (DATA_DIR / "watchdog.stop").write_text("user_stop", encoding="utf-8")
    ACTIVITY_BUS.emit(phase="idle", title="shutdown_geanz", detail="Mematikan GEANZ.", kind="hud_control")

    async def _delayed_exit():
        # Give WA listener loop a brief grace window to notice stopped/closing state before forced exit
        await asyncio.sleep(0.55)
        os._exit(0)

    asyncio.create_task(_delayed_exit())
    return {"ok": True, "detail": "GEANZ backend & watchdog dihentikan bersih."}
