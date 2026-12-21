from __future__ import annotations

import asyncio
import contextlib
import importlib.util
import ipaddress
import os
import threading
import uuid
import io
from datetime import datetime
from pathlib import Path
from typing import Any, List, Optional

from fastapi import FastAPI, File, Form, HTTPException, Request, UploadFile
from fastapi.responses import FileResponse, JSONResponse, Response
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, model_validator

try:
    import geanz_core as _rs_core
except Exception:
    _rs_core = None

from .brain import process_command
from .config import (
    BASE_DIR,
    DATA_DIR,
    get_or_create_local_hud_token,
    is_weak_pin,
    load_config,
    record_pin_check,
    require_pin_or_403,
    save_config,
    update_config_fields,
    verify_pin,
)
from .doc_brain import answer_from_documents
from .learning_engine import purge_stale_learned_skills, sync_pretrained_arena_skills
from .semantic_memory import get_semantic_stats, prewarm_semantic_model, purge_poisoned_semantic_episodes
from .sentinel import sentinel_loop
from .storage import (
    add_memory,
    delete_learned_skill,
    delete_macro,
    delete_memory,
    export_profile_map,
    get_learning_summary,
    get_state,
    init_db,
    list_command_logs,
    list_macros,
    list_memories,
    merge_profile_map,
    save_macro,
)
from .stt_engine import get_stt_status, prewarm_stt_model
from .system_tools import check_ufo3_status, get_telemetry, run_ufo3_task, take_screenshot
from .ufo_bridge import ACTIVITY_BUS
from .voice_engines import get_voice_engines_status, prewarm_voice_engines
from .wa_bridge import connect_whatsapp, get_wa_status, send_wa_alert, wa_listener_loop

WEB_DIR = BASE_DIR / "web"
VOICE_CACHE_DIR = DATA_DIR / "voice_cache"
VISION_UPLOADS_DIR = DATA_DIR / "vision_uploads"
_MAX_VISION_UPLOAD_BYTES = 12 * 1024 * 1024


def _prewarm_engines_bg() -> None:
    for fn in (prewarm_voice_engines, prewarm_semantic_model, prewarm_stt_model):
        try:
            fn()
        except Exception:
            pass


@contextlib.asynccontextmanager
async def lifespan(_app: FastAPI):
    init_db()
    purge_stale_learned_skills()
    try:
        sync_pretrained_arena_skills()
    except Exception:
        pass
    get_or_create_local_hud_token()
    tasks = []
    if os.environ.get("JARVIS_TESTING") != "1":
        try:
            purge_poisoned_semantic_episodes()
        except Exception:
            pass
        tasks.append(asyncio.create_task(sentinel_loop()))
        tasks.append(asyncio.create_task(wa_listener_loop()))
        threading.Thread(target=_prewarm_engines_bg, name="geanz-engine-prewarm", daemon=True).start()
    try:
        yield
    finally:
        for t in tasks:
            t.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await t


app = FastAPI(title="GEANZ Jarvis × UFO³ Assistant", version="2.0.0", lifespan=lifespan)
app.mount("/static", StaticFiles(directory=str(WEB_DIR)), name="static")
from .voice_routes import router as voice_router  # noqa: E402
app.include_router(voice_router)

_ALLOWED_HOSTS = {"127.0.0.1:8795", "localhost:8795", "127.0.0.1", "localhost"}
if os.environ.get("JARVIS_TESTING") == "1":
    _ALLOWED_HOSTS.add("testserver")


def _extract_hostname_and_port(host_header: str) -> tuple[str, str]:
    raw = (host_header or "").strip().lower()
    if not raw:
        return "", ""
    if raw.startswith("[") and "]" in raw:
        end = raw.index("]")
        return raw[1:end], raw[end + 1 :].lstrip(":")
    if ":" in raw:
        h, p = raw.rsplit(":", 1)
        return h, p
    return raw, ""


def _is_private_lan_host(host_header: str) -> bool:
    hostname, port = _extract_hostname_and_port(host_header)
    if port and port != "8795":
        return False
    if not hostname:
        return False
    if hostname.endswith(".local"):
        return port == "8795"
    try:
        ip = ipaddress.ip_address(hostname)
        return ip.is_private and not ip.is_unspecified
    except ValueError:
        return False


def _is_allowed_host(host_header: str) -> bool:
    h = (host_header or "").strip().lower()
    if h in _ALLOWED_HOSTS:
        return True
    if os.environ.get("GEANZ_LAN_MODE") == "1":
        return _is_private_lan_host(h)
    return False


def _is_loopback_client(client_host: str) -> bool:
    return (client_host or "").strip().lower() in ("127.0.0.1", "::1", "localhost", "testclient")


_SECRET_FIELDS = ("gemini_api_key", "openai_compat_key", "pin_code")
_SENSITIVE_CONFIG_FIELDS = {
    "gemini_api_key",
    "gemini_backup_keys",
    "openai_compat_key",
    "openai_compat_base_url",
    "openai_compat_model",
    "ufo3_dir",
    "pin_code",
    "require_pin_sensitive",
    "whatsapp_phone",
    "wa_listener_enabled",
    "sentinel_enabled",
    "away_guard_enabled",
}
_MASK = "••••"


def _mask_secret(val: str, is_pin: bool = False) -> str:
    s = str(val or "")
    if not s:
        return ""
    if is_pin or len(s) <= 8:
        return _MASK
    return f"{s[:2]}{_MASK}"


def _resolve_masked_key_list(incoming: List[str], existing: List[str]) -> List[str]:
    """Reconciles incoming backup keys list while restoring untouched masked items without hash collisions."""
    clean_existing = [str(x).strip() for x in existing if str(x or "").strip()]
    used_indices: set[int] = set()
    out: List[str] = []
    for idx, raw_item in enumerate(incoming):
        item = str(raw_item or "").strip()
        if not item:
            continue
        if _MASK in item:
            restored: Optional[str] = None
            if (
                idx < len(clean_existing)
                and idx not in used_indices
                and (item == _MASK or _mask_secret(clean_existing[idx]) == item)
            ):
                restored = clean_existing[idx]
                used_indices.add(idx)
            else:
                for cand_idx, cand in enumerate(clean_existing):
                    if cand_idx not in used_indices and _mask_secret(cand) == item:
                        restored = cand
                        used_indices.add(cand_idx)
                        break
            if restored and restored not in out:
                out.append(restored)
        elif item not in out:
            out.append(item)
    return out


@app.middleware("http")
async def local_only_guard(request: Request, call_next):
    """Blocks wrong Hosts, cross-site requests, and enforces mandatory PIN for remote LAN clients."""
    host = (request.headers.get("host") or "").lower()
    if not _is_allowed_host(host):
        return JSONResponse({"ok": False, "detail": "Host tidak diizinkan."}, status_code=403)
    if request.method not in ("GET", "HEAD", "OPTIONS"):
        origin = request.headers.get("origin")
        if origin:
            norm_orig = origin.lower().rstrip("/")
            allowed_local = norm_orig in (
                "http://127.0.0.1:8795",
                "http://localhost:8795",
                "https://127.0.0.1:8795",
                "https://localhost:8795",
            )
            allowed_same_lan = os.environ.get("GEANZ_LAN_MODE") == "1" and norm_orig in (
                f"http://{host}",
                f"https://{host}",
            )
            if not (allowed_local or allowed_same_lan):
                return JSONResponse({"ok": False, "detail": "Origin tidak diizinkan."}, status_code=403)
        sec_site = (request.headers.get("sec-fetch-site") or "").lower()
        if sec_site in ("cross-site", "same-site"):
            return JSONResponse({"ok": False, "detail": "Cross-site request ditolak."}, status_code=403)

    client_host = request.client.host if request.client else ""
    if not _is_loopback_client(client_host):
        if os.environ.get("GEANZ_LAN_MODE") != "1":
            return JSONResponse({"ok": False, "detail": "Akses jaringan eksternal nonaktif."}, status_code=403)
        path = request.url.path or "/"
        if path.startswith("/api/") and path != "/api/ping":
            cfg = await asyncio.to_thread(load_config)
            if not cfg.require_pin_sensitive:
                return JSONResponse({"ok": False, "detail": "PIN wajib diaktifkan untuk akses LAN."}, status_code=403)
            if is_weak_pin(cfg.pin_code):
                return JSONResponse(
                    {"ok": False, "detail": "PIN LAN masih lemah/default. Ganti PIN terlebih dahulu di pengaturan lokal."},
                    status_code=403,
                )
            supplied_pin = (request.headers.get("x-geanz-pin") or request.query_params.get("pin") or "").strip()
            pin_client_key = (request.client.host if request.client else "") or host or "lan"
            ok_pin = verify_pin(cfg, supplied_pin)
            retry_after = _record_pin_check(pin_client_key, ok_pin)
            if retry_after > 0:
                return JSONResponse(
                    {"ok": False, "detail": f"Terlalu banyak percobaan PIN salah. Coba lagi dalam {retry_after} detik."},
                    status_code=429,
                    headers={"Retry-After": str(retry_after)},
                )
            if not ok_pin:
                return JSONResponse({"ok": False, "detail": "PIN akses LAN salah atau tidak disertakan."}, status_code=403)

    return await call_next(request)


def _public_config(cfg) -> dict:
    data = cfg.model_dump()
    for k in _SECRET_FIELDS:
        data[k] = _mask_secret(str(data.get(k) or ""), is_pin=(k == "pin_code"))
    backups = data.get("gemini_backup_keys")
    if isinstance(backups, list):
        data["gemini_backup_keys"] = [
            _mask_secret(str(x))
            for x in backups
            if str(x).strip()
        ]
    return data


_record_pin_check = record_pin_check
_require_pin_or_403 = require_pin_or_403


class CommandRequest(BaseModel):
    command: str = ""
    text: str = ""
    source: str = "web"
    with_voice: bool = True
    mode: str = "auto"
    defer_voice: bool = False
    pin: str = ""

    @model_validator(mode="after")
    def _normalize_command(self) -> "CommandRequest":
        if not (self.command or "").strip() and (self.text or "").strip():
            self.command = self.text.strip()
        if not (self.command or "").strip():
            raise ValueError("Field 'command' atau 'text' wajib diisi.")
        return self


class MemoryRequest(BaseModel):
    content: str
    tags: str = ""
    remind_at: str = ""


class MacroRequest(BaseModel):
    name: str
    trigger_phrase: str
    steps: List[str]


class DocQuestionRequest(BaseModel):
    question: str


class UfoRequest(BaseModel):
    task: str
    pin: str = ""


class ConfigUpdate(BaseModel):
    jarvis_name: Optional[str] = None
    whatsapp_phone: Optional[str] = None
    wa_listener_enabled: Optional[bool] = None
    gemini_api_key: Optional[str] = None
    gemini_backup_keys: Optional[List[str]] = None
    openai_compat_key: Optional[str] = None
    openai_compat_base_url: Optional[str] = None
    openai_compat_model: Optional[str] = None
    ufo3_dir: Optional[str] = None
    voice_name: Optional[str] = None
    voice_reply_enabled: Optional[bool] = None
    wa_voice_reply: Optional[bool] = None
    sentinel_enabled: Optional[bool] = None
    away_guard_enabled: Optional[bool] = None
    require_pin_sensitive: Optional[bool] = None
    pin_code: Optional[str] = None
    pin_verify: Optional[str] = None


@app.get("/")
def index():
    return FileResponse(WEB_DIR / "index.html")


@app.get("/favicon.ico")
def favicon():
    ico = DATA_DIR / "geanz_assistant.ico"
    if ico.exists():
        return FileResponse(ico, media_type="image/x-icon")
    return Response(status_code=204)


def _get_super_engines_status() -> dict:
    def _has_mod(mod: str) -> bool:
        return importlib.util.find_spec(mod) is not None

    sem = get_semantic_stats()
    stt = get_stt_status()
    ve = get_voice_engines_status()
    engines = [
        {"name": "FastEmbed Multilingual", "repo": "qdrant/fastembed", "role": "Semantic Embedding 384-dim", "ready": _has_mod("fastembed")},
        {"name": "sqlite-vec", "repo": "asg017/sqlite-vec", "role": "Local Vector KNN Search", "ready": _has_mod("sqlite_vec")},
        {"name": "BM25s", "repo": "xhluca/bm25s", "role": "Lexical Hybrid Reranker", "ready": _has_mod("bm25s")},
        {"name": "Faster-Whisper", "repo": "SYSTRAN/faster-whisper", "role": f"Offline STT ({stt.get('model_size', 'base')})", "ready": bool(stt.get("available"))},
        {"name": "Piper TTS ID", "repo": "OHF-Voice/piper1-gpl", "role": "Offline Neural Voice ID", "ready": bool(ve.get("piper_id_ready"))},
        {"name": "Kokoro-82M", "repo": "thewh1teagle/kokoro-onnx", "role": "Offline Studio Neural Voice", "ready": bool(ve.get("kokoro_ready"))},
        {"name": "MarkItDown + PPTX", "repo": "microsoft/markitdown", "role": "Universal Doc & PowerPoint", "ready": _has_mod("markitdown") and _has_mod("pptx")},
        {"name": "DDGS Meta-Search", "repo": "deedy5/ddgs", "role": "Live Multi-Engine Web Search", "ready": _has_mod("ddgs")},
        {"name": "Trafilatura", "repo": "adbar/trafilatura", "role": "Clean Article Web Extractor", "ready": _has_mod("trafilatura")},
        {"name": "Windows UIAutomation", "repo": "yinkaisheng/Python-UIAutomation-for-Windows", "role": "Fast Native UI Control COM", "ready": _has_mod("uiautomation")},
        {"name": "RapidFuzz Router", "repo": "rapidfuzz/RapidFuzz", "role": "Sub-ms C++ Fuzzy Intent", "ready": _has_mod("rapidfuzz")},
        {"name": "MSS Fast Capture", "repo": "BoboTiG/python-mss", "role": "Zero-Copy Screen Grab", "ready": _has_mod("mss")},
        {"name": "Godmode Orchestrator", "repo": "geanz/godmode-engine", "role": "Tiered LLM + SKILL.md + Parallel Critic", "ready": _has_mod("server.godmode")},
    ]
    return {
        "all_ready": all(e["ready"] for e in engines),
        "ready_count": sum(1 for e in engines if e["ready"]),
        "total": len(engines),
        "semantic": sem,
        "stt": stt,
        "engines": engines,
    }


@app.get("/api/ping")
def api_ping():
    from .local_tls import get_cert_sha256_fingerprint, get_cert_spki_sha256_pin

    cert_p = DATA_DIR / "tls_cert.pem"
    fp = get_cert_sha256_fingerprint(cert_p)
    spki_fp = get_cert_spki_sha256_pin(cert_p)
    return {
        "ok": True,
        "service": "geanz-jarvis",
        "lan": os.environ.get("GEANZ_LAN_MODE") == "1",
        "tls": os.environ.get("GEANZ_LOCAL_TLS") == "1" or (DATA_DIR / ".tls_active").exists(),
        "tls_fingerprint": fp,
        "tls_spki_pin": spki_fp,
    }


@app.get("/api/engines")
def api_engines():
    return {"ok": True, **_get_super_engines_status()}


@app.get("/api/godmode")
def api_godmode():
    from .godmode import get_godmode_status

    return get_godmode_status()


@app.get("/api/overview")
async def api_overview():
    def _collect():
        cfg = load_config()
        shot_ok = (DATA_DIR / "last_screenshot.png").exists()
        return {
            "config": _public_config(cfg),
            "ufo3": check_ufo3_status(cfg),
            "wa_status": get_wa_status(),
            "memories": list_memories(limit=20),
            "macros": list_macros(),
            "learning": get_learning_summary(),
            "voice_engines": get_voice_engines_status(),
            "super_engines": _get_super_engines_status(),
            "logs": list_command_logs(limit=25),
            "has_screenshot": shot_ok,
        }

    telemetry, rest = await asyncio.gather(
        asyncio.to_thread(get_telemetry),
        asyncio.to_thread(_collect),
    )
    return {"telemetry": telemetry, **rest}


@app.get("/api/voices")
def api_voices():
    cfg = load_config()
    return {"ok": True, "current_voice": cfg.voice_name, **get_voice_engines_status()}


@app.post("/api/command")
async def api_command(req: CommandRequest, request: Request):
    pin = req.pin or (request.headers.get("x-geanz-pin") or "")
    client_host = request.client.host if request.client else ""
    eff_source = req.source if _is_loopback_client(client_host) else "lan"
    res = await process_command(
        req.command,
        source=eff_source,
        with_voice=req.with_voice,
        mode=req.mode,
        defer_voice=req.defer_voice,
        pin=pin,
    )
    if isinstance(res, dict):
        steps = res.get("plan") or res.get("steps") or []
        first = steps[0] if steps and isinstance(steps[0], dict) else {}
        res.setdefault("tool", first.get("tool") or "chat")
        res.setdefault("engine", f"Laptop PC ({eff_source or req.mode})")
    return res


@app.post("/api/vision/upload")
async def api_vision_upload(
    question: str = Form("Jelaskan isi gambar ini dan berikan solusi jika ada masalah."),
    file: UploadFile = File(...),
):
    ext = (Path(file.filename or "upload.png").suffix or ".png").lower()
    if ext not in {".png", ".jpg", ".jpeg", ".webp", ".bmp", ".gif"}:
        raise HTTPException(status_code=400, detail="Format gambar tidak didukung.")
    raw = await file.read(_MAX_VISION_UPLOAD_BYTES + 1)
    if len(raw) > _MAX_VISION_UPLOAD_BYTES:
        raise HTTPException(status_code=413, detail="Ukuran gambar melebihi batas 12 MB.")
    from PIL import Image

    try:
        with Image.open(io.BytesIO(raw)) as probe:
            probe.verify()
    except Exception:
        raise HTTPException(status_code=400, detail="File bukan gambar valid atau berkas rusak.")

    def _save_upload() -> Path:
        VISION_UPLOADS_DIR.mkdir(parents=True, exist_ok=True)
        out = VISION_UPLOADS_DIR / f"vis_{uuid.uuid4().hex[:10]}{ext}"
        out.write_bytes(raw)
        existing = sorted(VISION_UPLOADS_DIR.glob("vis_*"), key=lambda p: p.stat().st_mtime, reverse=True)
        for old in existing[8:]:
            with contextlib.suppress(Exception):
                old.unlink(missing_ok=True)
        return out

    target = await asyncio.to_thread(_save_upload)
    return await process_command(question, source="vision_upload", image_path=target, with_voice=True)


@app.get("/api/memories")
def api_list_memories(q: str = ""):
    return {"memories": list_memories(query=q, limit=30)}


@app.post("/api/memories")
def api_add_memory(req: MemoryRequest):
    remind_clean = (req.remind_at or "").strip()
    if remind_clean:
        try:
            datetime.fromisoformat(remind_clean.replace("Z", "+00:00"))
        except ValueError:
            raise HTTPException(status_code=400, detail="Format waktu remind_at harus ISO-8601 yang valid.")
    mid = add_memory(req.content, tags=req.tags, remind_at=remind_clean)
    return {"ok": True, "id": mid, "memories": list_memories(limit=30)}


@app.delete("/api/memories/{mem_id}")
def api_delete_memory(mem_id: int):
    delete_memory(mem_id)
    return {"ok": True, "memories": list_memories(limit=30)}


@app.get("/api/profile")
def api_get_profile():
    return {"ok": True, "profile": export_profile_map()}


@app.post("/api/profile")
async def api_sync_profile(request: Request):
    try:
        payload = await request.json()
    except Exception:
        payload = {}
    if not isinstance(payload, dict):
        payload = {}
    facts = payload.get("facts") if isinstance(payload.get("facts"), dict) else payload
    if isinstance(facts, dict):
        merge_profile_map(facts)
    return {"ok": True, "profile": export_profile_map()}


@app.get("/api/macros")
def api_list_macros():
    return {"macros": list_macros()}


@app.post("/api/macros")
def api_save_macro(req: MacroRequest):
    mid = save_macro(req.name, req.trigger_phrase, req.steps)
    return {"ok": True, "id": mid, "macros": list_macros()}


@app.delete("/api/macros/{macro_id}")
def api_delete_macro(macro_id: int):
    delete_macro(macro_id)
    return {"ok": True, "macros": list_macros()}


@app.post("/api/docs/ask")
async def api_docs_ask(req: DocQuestionRequest):
    cfg = await asyncio.to_thread(load_config)
    ans = await answer_from_documents(req.question, cfg)
    return {"ok": True, "answer": ans}


@app.post("/api/ufo3/run")
async def api_ufo3_run(req: UfoRequest, request: Request):
    cfg = await asyncio.to_thread(load_config)
    _require_pin_or_403(request, cfg, req.pin)
    out = await asyncio.to_thread(run_ufo3_task, req.task, cfg)
    return {"ok": True, "output": out}


@app.post("/api/screenshot/now")
async def api_screenshot_now():
    path = await asyncio.to_thread(take_screenshot)
    return {"ok": True, "path": str(path)}


@app.get("/api/media/screenshot")
def api_media_screenshot():
    p = DATA_DIR / "last_screenshot.png"
    if not p.exists():
        raise HTTPException(status_code=404, detail="Belum ada screenshot")
    return FileResponse(p, media_type="image/png")


@app.get("/api/learning")
def api_get_learning():
    return {"ok": True, **get_learning_summary()}


@app.delete("/api/learning/{skill_id}")
def api_delete_learned_skill(skill_id: int):
    delete_learned_skill(skill_id)
    return {"ok": True, **get_learning_summary()}


@app.get("/api/media/voice")
def api_media_voice(file: Optional[str] = None):
    """Serves strictly audio reply files inside DATA_DIR/voice_cache or fallback jarvis_reply.{wav,mp3}."""
    cache_root = VOICE_CACHE_DIR.resolve()
    data_root = DATA_DIR.resolve()
    allowed_exts = {".wav", ".mp3"}

    def _safe_audio_path(raw_spec: str) -> Optional[Path]:
        s = (raw_spec or "").strip()
        if not s:
            return None
        cand = Path(s)
        try:
            # Resolve relative specs against BASE_DIR / DATA_DIR, and reject non-audio paths completely
            resolved = (BASE_DIR / cand).resolve() if not cand.is_absolute() else cand.resolve()
        except Exception:
            return None
        if resolved.suffix.lower() not in allowed_exts or not resolved.exists() or not resolved.is_file():
            return None
        if resolved.is_relative_to(cache_root):
            return resolved
        if resolved.parent == data_root and resolved.name in ("jarvis_reply.wav", "jarvis_reply.mp3"):
            return resolved
        # Also allow bare filename pointing inside voice_cache
        if not cand.is_absolute() and "/" not in s and "\\" not in s:
            vc_cand = (cache_root / cand.name).resolve()
            if vc_cand.is_relative_to(cache_root) and vc_cand.suffix.lower() in allowed_exts and vc_cand.exists():
                return vc_cand
        return None

    chosen: Optional[Path] = None
    if file:
        chosen = _safe_audio_path(file)
        if chosen is None:
            raise HTTPException(status_code=403, detail="Akses file suara tidak valid.")
    else:
        live_vf = str(ACTIVITY_BUS.snapshot().get("voice_file") or "").strip()
        for spec in (live_vf, str(DATA_DIR / "jarvis_reply.wav"), str(DATA_DIR / "jarvis_reply.mp3")):
            chosen = _safe_audio_path(spec)
            if chosen is not None:
                break

    if not chosen:
        raise HTTPException(status_code=404, detail="Belum ada audio balasan")
    mime = "audio/wav" if chosen.suffix.lower() == ".wav" else "audio/mpeg"
    return FileResponse(chosen, media_type=mime, headers={"Cache-Control": "no-store"})


@app.post("/api/whatsapp/connect")
async def api_wa_connect(request: Request):
    cfg = await asyncio.to_thread(load_config)
    _require_pin_or_403(request, cfg)
    res = await connect_whatsapp(timeout_sec=120)
    return {**res, "wa_status": get_wa_status()}


@app.post("/api/whatsapp/test")
async def api_wa_test(request: Request):
    cfg = await asyncio.to_thread(load_config)
    _require_pin_or_403(request, cfg)
    return await send_wa_alert("🧪 Tes koneksi Jarvis ke WhatsApp berhasil!")


@app.post("/api/whatsapp/selftest-media")
async def api_wa_selftest_media(request: Request):
    """Sends a fresh screenshot through the live WA listener; result lands in kv_state wa_last_media_check."""
    cfg = await asyncio.to_thread(load_config)
    _require_pin_or_403(request, cfg)
    path = await asyncio.to_thread(take_screenshot)
    res = await send_wa_alert("🧪 Self-test foto: ini harus tampil sebagai FOTO, bukan stiker.", [str(path)])
    return {**res, "hint": "Cek GET /api/whatsapp/media-check beberapa detik lagi."}


@app.get("/api/whatsapp/media-check")
def api_wa_media_check():
    import json as _json

    raw = get_state("wa_last_media_check", "")
    return {"ok": True, "last": _json.loads(raw) if raw else None}


@app.post("/api/config")
def api_update_config(patch: ConfigUpdate, request: Request):
    cfg = load_config()
    patch_dict = patch.model_dump(exclude_none=True)
    pin_verify = str(patch_dict.pop("pin_verify", "") or "")

    def _is_field_changing(k: str, v: Any) -> bool:
        if k not in _SENSITIVE_CONFIG_FIELDS:
            return False
        if k == "gemini_backup_keys" and isinstance(v, list):
            resolved_bks = _resolve_masked_key_list(v, cfg.gemini_backup_keys)
            return resolved_bks != cfg.gemini_backup_keys
        if k in _SECRET_FIELDS and isinstance(v, str) and _MASK in v:
            return False
        return v != getattr(cfg, k, None)

    changing_sensitive = any(_is_field_changing(k, v) for k, v in patch_dict.items())
    if changing_sensitive:
        _require_pin_or_403(request, cfg, pin_verify)

    updates: dict = {}
    will_require_pin = bool(patch_dict.get("require_pin_sensitive", cfg.require_pin_sensitive))
    for k, v in patch_dict.items():
        if k in _SECRET_FIELDS and isinstance(v, str) and _MASK in v:
            continue
        if k == "gemini_backup_keys" and isinstance(v, list):
            updates[k] = _resolve_masked_key_list(v, cfg.gemini_backup_keys)
            continue
        if k == "pin_code":
            clean_pin = str(v or "").strip()
            if will_require_pin and not clean_pin:
                raise HTTPException(status_code=400, detail="PIN keamanan tidak boleh dikosongkan saat proteksi PIN aktif.")
            if clean_pin and is_weak_pin(clean_pin):
                raise HTTPException(
                    status_code=400,
                    detail="PIN terlalu lemah/umum (hindari 1234, 0000, atau digit kembar; minimal 4 karakter acak).",
                )
            updates[k] = clean_pin
            continue
        if k == "ufo3_dir":
            clean_dir = str(v or "").strip()
            if not clean_dir:
                raise HTTPException(status_code=400, detail="Direktori ufo3_dir tidak boleh kosong.")
            cand = Path(clean_dir)
            if not cand.exists() or not cand.is_dir():
                raise HTTPException(status_code=400, detail="Direktori ufo3_dir tidak valid.")
            updates[k] = clean_dir
            continue
        updates[k] = v

    eff_pin = str(updates.get("pin_code", cfg.pin_code) or "").strip()
    if will_require_pin and (not eff_pin or is_weak_pin(eff_pin)):
        raise HTTPException(status_code=400, detail="Isi PIN keamanan yang kuat terlebih dahulu sebelum mengaktifkan mode wajib PIN.")

    updated = update_config_fields(**updates)
    from .ufo_bridge import sync_ufo_api_keys

    threading.Thread(target=sync_ufo_api_keys, args=(updated,), daemon=True).start()
    return {"ok": True, "config": _public_config(updated)}
