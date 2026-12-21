from __future__ import annotations

import ctypes
import hmac
import json
import os
import secrets
import tempfile
import threading
from pathlib import Path
from typing import Any, List
from pydantic import BaseModel, Field

BASE_DIR = Path(__file__).resolve().parent.parent
WORKSPACE_DIR = BASE_DIR.parent


def resolve_data_dir(base_dir: Path | None = None) -> Path:
    """Returns a writable data directory, falling back to temp storage for read-only installs."""
    custom = os.environ.get("GEANZ_MCP_DATA_DIR", "").strip()
    if custom:
        return Path(custom).expanduser()
    target_base = base_dir or BASE_DIR
    candidate = target_base / "data"
    probe = candidate if candidate.exists() else target_base
    if os.access(probe, os.W_OK):
        return candidate
    return Path(tempfile.gettempdir()) / "geanz_mcp_data"


DATA_DIR = resolve_data_dir()
_IS_TEST_ENV = os.environ.get("JARVIS_TESTING") == "1"
CONFIG_PATH = DATA_DIR / ("config_test.json" if _IS_TEST_ENV else "config.json")
HUD_TOKEN_PATH = DATA_DIR / (".local_hud_token_test" if _IS_TEST_ENV else ".local_hud_token")
_CONFIG_LOCK = threading.Lock()
_LOCAL_HUD_TOKEN: str = ""


def get_real_desktop_dir() -> Path:
    """Resolves the true Windows Desktop directory (including OneDrive folder redirection)."""
    try:
        buf = ctypes.create_unicode_buffer(260)
        # CSIDL_DESKTOPDIRECTORY = 0x0010
        if ctypes.windll.shell32.SHGetFolderPathW(0, 0x0010, 0, 0, buf) == 0:
            p = Path(buf.value.strip())
            if p.exists() and p.is_dir():
                return p
    except Exception:
        pass
    home = Path.home()
    for cand in (
        home / "OneDrive - MICROSOFT PREMIUM" / "Desktop",
        home / "OneDrive" / "Desktop",
        home / "Desktop",
        home / "Documents",
    ):
        try:
            if cand.exists() and cand.is_dir():
                return cand
        except Exception:
            continue
    return home


def _default_watch_dirs() -> List[str]:
    home = Path.home()
    dirs = [home / "Documents", home / "Downloads", get_real_desktop_dir()]
    return [str(d) for d in dirs if d.exists() and d.is_dir()]


def _inherit_phone_from_news_brief() -> str:
    nb_cfg = WORKSPACE_DIR / "geanz-news-brief" / "data" / "config.json"
    if nb_cfg.exists():
        try:
            raw = json.loads(nb_cfg.read_text(encoding="utf-8"))
            return str(raw.get("whatsapp_phone") or "")
        except Exception:
            pass
    return ""


class AppConfig(BaseModel):
    jarvis_name: str = "Jarvis"
    whatsapp_phone: str = Field(default_factory=_inherit_phone_from_news_brief)
    wa_listener_enabled: bool = False
    gemini_api_key: str = ""
    gemini_backup_keys: List[str] = Field(default_factory=list)
    openai_compat_key: str = ""
    openai_compat_base_url: str = "https://api.groq.com/openai/v1"
    openai_compat_model: str = "llama-3.3-70b-versatile"
    ollama_url: str = "http://localhost:11434"
    ollama_model: str = ""
    ufo3_dir: str = Field(default_factory=lambda: str(Path.home() / "Downloads" / "UFO-main" / "UFO-main"))
    voice_name: str = "id-ID-GadisNeural"
    voice_reply_enabled: bool = True
    wa_voice_reply: bool = False
    sentinel_enabled: bool = True
    away_guard_enabled: bool = False
    require_pin_sensitive: bool = False
    pin_code: str = ""
    doc_watch_dirs: List[str] = Field(default_factory=_default_watch_dirs)


_WEAK_PINS = {
    "",
    "0000",
    "1234",
    "4321",
    "000000",
    "123456",
    "654321",
    "1212",
    "1122",
    "2580",
}


def is_weak_pin(pin: str) -> bool:
    """Returns True when a PIN is blank, too short (<4 chars), trivial, or uses a single repeated digit."""
    s = (pin or "").strip()
    if len(s) < 4:
        return True
    return s in _WEAK_PINS or len(set(s)) <= 1


def verify_pin(cfg: AppConfig, supplied_pin: str) -> bool:
    """Checks the user PIN with constant-time comparison; fails closed on blank expected PIN."""
    if not cfg.require_pin_sensitive:
        return True
    expected = (cfg.pin_code or "").strip()
    if not expected:
        return False
    candidate = (supplied_pin or "").strip()
    if not candidate:
        return False
    return hmac.compare_digest(expected.encode("utf-8"), candidate.encode("utf-8"))


def get_or_create_local_hud_token() -> str:
    """Returns a per-boot random loopback token shared via local file with Desktop HUD."""
    global _LOCAL_HUD_TOKEN
    with _CONFIG_LOCK:
        if _LOCAL_HUD_TOKEN:
            return _LOCAL_HUD_TOKEN
        DATA_DIR.mkdir(parents=True, exist_ok=True)
        _LOCAL_HUD_TOKEN = secrets.token_urlsafe(32)
        fd, tmp_name = tempfile.mkstemp(prefix=".hud_tok_", dir=str(DATA_DIR))
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as fh:
                fh.write(_LOCAL_HUD_TOKEN)
            os.replace(tmp_name, HUD_TOKEN_PATH)
        finally:
            if os.path.exists(tmp_name):
                try:
                    os.unlink(tmp_name)
                except OSError:
                    pass
        return _LOCAL_HUD_TOKEN


def verify_local_hud_token(candidate: str) -> bool:
    """Validates a loopback HUD control token against the active runtime or file token."""
    cand = (candidate or "").strip()
    if not cand:
        return False
    expected = _LOCAL_HUD_TOKEN
    if not expected and HUD_TOKEN_PATH.exists():
        try:
            expected = HUD_TOKEN_PATH.read_text(encoding="utf-8").strip()
        except Exception:
            expected = ""
    if not expected:
        return False
    return hmac.compare_digest(expected.encode("utf-8"), cand.encode("utf-8"))


def load_config() -> AppConfig:
    with _CONFIG_LOCK:
        DATA_DIR.mkdir(parents=True, exist_ok=True)
        if not CONFIG_PATH.exists():
            cfg = AppConfig()
            _write_config_atomic(cfg)
            return cfg
        raw = json.loads(CONFIG_PATH.read_text(encoding="utf-8"))
        return AppConfig(**raw)


def _write_config_atomic(cfg: AppConfig) -> AppConfig:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    payload = json.dumps(cfg.model_dump(), indent=2, ensure_ascii=False)
    fd, tmp_name = tempfile.mkstemp(prefix="cfg_", suffix=".tmp", dir=str(DATA_DIR))
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            fh.write(payload)
        os.replace(tmp_name, CONFIG_PATH)
    finally:
        if os.path.exists(tmp_name):
            try:
                os.unlink(tmp_name)
            except OSError:
                pass
    return cfg


def save_config(cfg: AppConfig) -> AppConfig:
    with _CONFIG_LOCK:
        return _write_config_atomic(cfg)


def update_config_fields(**updates: Any) -> AppConfig:
    """Atomically updates selected fields against latest on-disk config to prevent stale overwrites."""
    with _CONFIG_LOCK:
        DATA_DIR.mkdir(parents=True, exist_ok=True)
        if CONFIG_PATH.exists():
            raw = json.loads(CONFIG_PATH.read_text(encoding="utf-8"))
            cur = AppConfig(**raw)
        else:
            cur = AppConfig()
        merged = cur.model_copy(update=updates)
        return _write_config_atomic(merged)


def normalize_phone(phone: str) -> str:
    digits = "".join(ch for ch in (phone or "") if ch.isdigit())
    if digits.startswith("0"):
        digits = "62" + digits[1:]
    return digits


_PIN_FALLBACK_STATE: dict[str, list] = {}
_PIN_FALLBACK_LOCK = threading.Lock()


def record_pin_check(client_key: str, verified: bool) -> int:
    """Returns lockout wait seconds (>0) if client exceeded PIN failures, else 0."""
    key = (client_key or "unknown").strip().lower() or "unknown"
    try:
        import geanz_core as _rs_core

        _allowed, locked_out, _rem, retry_after = _rs_core.check_pin_rate_limit(key, bool(verified))
        return int(retry_after) if locked_out else 0
    except Exception:
        pass
    import time as _t

    now = int(_t.time())
    with _PIN_FALLBACK_LOCK:
        if verified:
            _PIN_FALLBACK_STATE.pop(key, None)
            return 0
        st = _PIN_FALLBACK_STATE.get(key)
        if st and now < st[2]:
            return int(st[2] - now)
        if not st or (now - st[0]) > 300 or st[2] > 0:
            st = [now, 0, 0]
        st[1] += 1
        if st[1] >= 5:
            st[2] = now + 60
            _PIN_FALLBACK_STATE[key] = st
            return 60
        _PIN_FALLBACK_STATE[key] = st
        return 0


def require_pin_or_403(request: Any, cfg: AppConfig, explicit_pin: str = "", detail_msg: str = "") -> None:
    """Enforces PIN check with brute-force lockout across HTTP endpoints."""
    from fastapi import HTTPException

    if not cfg.require_pin_sensitive:
        return
    client_key = (request.client.host if getattr(request, "client", None) else "") or "local"
    pin = explicit_pin or (request.headers.get("x-geanz-pin") or "")
    ok_pin = verify_pin(cfg, pin)
    retry_after = record_pin_check(client_key, ok_pin)
    if retry_after > 0:
        raise HTTPException(
            status_code=429,
            detail=f"Terlalu banyak percobaan PIN salah. Coba lagi dalam {retry_after} detik.",
            headers={"Retry-After": str(retry_after)},
        )
    if not ok_pin:
        raise HTTPException(
            status_code=403,
            detail=detail_msg or "PIN keamanan (require_pin_sensitive) diperlukan atau salah.",
        )
