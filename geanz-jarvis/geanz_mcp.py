"""GEANZ MCP Server (`FastMCP` + resilient stdio JSON-RPC 2.0 + fail-closed security).

Exposes GEANZ's dual-engine Rust/Python security guardrails, persistent SQLite
FTS5 memory, and pinned LAN/local Desktop & Android bridge over Model Context
Protocol (Claude Code, Cursor, Antigravity, Codex, OpenAI/Anthropic directories).
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import importlib
import json
import math
import os
import sqlite3
import sys
import tempfile
from contextlib import contextmanager
from datetime import datetime
from pathlib import Path
from typing import Annotated, Any, Callable, Dict, Iterator, List, Literal, Optional

import httpx
from pydantic import BaseModel, ConfigDict, Field

ROOT_DIR = Path(__file__).resolve().parent
if str(ROOT_DIR) not in sys.path:
    sys.path.insert(0, str(ROOT_DIR))

from mcp_security import (  # noqa: E402
    SlidingWindowRateLimiter,
    contains_secret_like_token,
    extract_user_facts_python,
    format_safe_error,
    make_bridge_http_client,
    parse_ui_tree_and_find_python,
    redact_text_strict,
    sanitize_payload,
    strip_url_credentials,
    validate_bridge_target,
    validate_public_https_url_safe,
    verify_mcp_auth_token,
)

try:  # Official MCP Python SDK (`mcp>=1.26.0,<2`)
    from mcp.server.auth.provider import AccessToken
    from mcp.server.auth.settings import AuthSettings
    from mcp.server.fastmcp import FastMCP
    from mcp.server.transport_security import TransportSecuritySettings
    from mcp.types import ToolAnnotations
except ImportError:  # pragma: no cover - lightweight compatibility shim if SDK not installed
    AccessToken = None  # type: ignore[assignment]
    AuthSettings = None  # type: ignore[assignment]
    TransportSecuritySettings = None  # type: ignore[assignment]

    class ToolAnnotations:  # type: ignore[no-redef]
        def __init__(self, **kwargs: Any) -> None:
            self._data = kwargs

        def model_dump(self, exclude_none: bool = True) -> Dict[str, Any]:
            return {k: v for k, v in self._data.items() if not (exclude_none and v is None)}

    class FastMCP:  # type: ignore[no-redef]
        def __init__(self, name: str, **kwargs: Any) -> None:
            self.name = name
            self.instructions = kwargs.get("instructions", "")
            self.website_url = kwargs.get("website_url")
            self._tools: List[Any] = []

        def tool(self, **kwargs: Any) -> Callable[[Callable[..., Any]], Callable[..., Any]]:
            def _dec(fn: Callable[..., Any]) -> Callable[..., Any]:
                self._tools.append((kwargs.get("name") or fn.__name__, fn, kwargs))
                return fn

            return _dec

        def resource(self, uri: str, **kwargs: Any) -> Callable[[Callable[..., Any]], Callable[..., Any]]:
            def _dec(fn: Callable[..., Any]) -> Callable[..., Any]:
                return fn

            return _dec

        def prompt(self, **kwargs: Any) -> Callable[[Callable[..., Any]], Callable[..., Any]]:
            def _dec(fn: Callable[..., Any]) -> Callable[..., Any]:
                return fn

            return _dec

        def run(self, transport: str = "stdio", **kwargs: Any) -> None:
            serve_stdio()


def _load_rust_extension() -> tuple[Any, str]:
    if os.environ.get("GEANZ_DISABLE_RUST", "").strip() == "1":
        return None, "disabled via GEANZ_DISABLE_RUST=1"
    try:
        return importlib.import_module("geanz_core"), ""
    except ImportError as exc:  # pragma: no cover - Pure-Python fallback covers absent binary
        return None, str(exc)


_rust, _RUST_IMPORT_ERR = _load_rust_extension()


def _active_rust() -> Any:
    """Returns active Rust extension unless explicitly disabled at runtime/env."""
    if os.environ.get("GEANZ_DISABLE_RUST", "").strip() == "1":
        return None
    return _rust


# Storage abstraction: prefers `server.storage`, falls back cleanly to standalone SQLite.
try:
    from server.config import resolve_data_dir as _srv_resolve_data_dir
    from server.storage import add_memory as _srv_add_memory
    from server.storage import list_memories as _srv_list_memories
    from server.storage import list_profile_facts as _srv_list_profile_facts

    _HAS_SERVER_STORAGE = True
except ImportError:  # pragma: no cover
    _srv_resolve_data_dir = None
    _HAS_SERVER_STORAGE = False


def _fallback_db_path() -> Path:
    suffix = "jarvis_test.db" if os.environ.get("JARVIS_TESTING") == "1" else "jarvis.db"
    if _srv_resolve_data_dir is not None:
        return _srv_resolve_data_dir(ROOT_DIR) / suffix
    custom_dir = os.environ.get("GEANZ_MCP_DATA_DIR", "").strip()
    if custom_dir:
        return Path(custom_dir).expanduser() / suffix
    data_dir = ROOT_DIR / "data"
    writable = os.access(data_dir if data_dir.exists() else ROOT_DIR, os.W_OK)
    if writable:
        return data_dir / suffix
    return Path(tempfile.gettempdir()) / "geanz_mcp_data" / suffix


@contextmanager
def _fallback_write_conn() -> Iterator[sqlite3.Connection]:
    """Opens writable SQLite fallback DB and initializes schema strictly for write calls."""
    db_path = _fallback_db_path()
    db_path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(db_path, timeout=15.0)
    conn.row_factory = sqlite3.Row
    try:
        with conn:
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS memories (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    content TEXT NOT NULL,
                    tags TEXT NOT NULL DEFAULT '',
                    remind_at TEXT NOT NULL DEFAULT '',
                    reminded INTEGER NOT NULL DEFAULT 0,
                    created_at TEXT NOT NULL
                )
                """
            )
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS user_profile (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL,
                    source TEXT NOT NULL DEFAULT 'inferred',
                    confidence REAL NOT NULL DEFAULT 1.0,
                    updated_at TEXT NOT NULL
                )
                """
            )
            yield conn
    finally:
        conn.close()


@contextmanager
def _fallback_readonly_conn() -> Iterator[Optional[sqlite3.Connection]]:
    """Opens SQLite in strict read-only URI mode; yields None without creating files if missing."""
    db_path = _fallback_db_path()
    if not db_path.exists():
        yield None
        return
    ro_uri = f"file:{db_path.resolve().as_posix()}?mode=ro"
    conn = sqlite3.connect(ro_uri, uri=True, timeout=15.0)
    conn.row_factory = sqlite3.Row
    try:
        yield conn
    finally:
        conn.close()


def _store_add_memory(content: str, tags: str = "") -> int:
    clean_content = redact_text_strict(content, rust_mod=_active_rust()).strip()
    if not clean_content:
        raise ValueError("Refused to store empty memory content.")
    if _HAS_SERVER_STORAGE:
        return int(_srv_add_memory(clean_content, tags=tags))
    now = datetime.now().isoformat(timespec="seconds")
    with _fallback_write_conn() as conn:
        cur = conn.execute(
            "INSERT INTO memories (content, tags, remind_at, reminded, created_at) VALUES (?, ?, '', 0, ?)",
            (clean_content, tags.strip(), now),
        )
        return int(cur.lastrowid)


def _store_list_memories(query: str = "", limit: int = 10) -> List[Dict[str, Any]]:
    if _HAS_SERVER_STORAGE:
        return list(_srv_list_memories(query=query, limit=limit))
    q_clean = (query or "").strip()
    with _fallback_readonly_conn() as conn:
        if conn is None:
            return []
        try:
            if q_clean:
                like = f"%{q_clean}%"
                rows = conn.execute(
                    "SELECT * FROM memories WHERE content LIKE ? OR tags LIKE ? ORDER BY id DESC LIMIT ?",
                    (like, like, limit),
                ).fetchall()
            else:
                rows = conn.execute("SELECT * FROM memories ORDER BY id DESC LIMIT ?", (limit,)).fetchall()
            return [dict(r) for r in rows]
        except sqlite3.OperationalError:
            return []


def _store_list_profile_facts(limit: int = 10) -> List[Dict[str, Any]]:
    if _HAS_SERVER_STORAGE:
        return list(_srv_list_profile_facts(limit=limit))
    with _fallback_readonly_conn() as conn:
        if conn is None:
            return []
        try:
            rows = conn.execute(
                "SELECT * FROM user_profile ORDER BY confidence DESC, updated_at DESC LIMIT ?",
                (limit,),
            ).fetchall()
            return [dict(r) for r in rows]
        except sqlite3.OperationalError:
            return []


PROTOCOL_VERSION = "2024-11-05"
SERVER_INFO = {"name": "geanz_mcp", "version": "7.4.1"}
_RATE_LIMITER = SlidingWindowRateLimiter(window_sec=60.0)


def reset_rate_limits() -> None:
    """Clears sliding-window per-tool rate-limit counters (useful for tests)."""
    _RATE_LIMITER.reset()


def _is_read_only_mode() -> bool:
    return os.environ.get("GEANZ_MCP_READ_ONLY", "").strip().lower() in ("1", "true", "yes", "on")


def _rate_limit_check(tool_name: str, is_write: bool) -> None:
    env_key = "GEANZ_MCP_WRITE_RPM" if is_write else "GEANZ_MCP_READ_RPM"
    default_limit = 30 if is_write else 120
    raw = os.environ.get(env_key, "").strip()
    try:
        limit = int(raw) if raw else default_limit
    except ValueError:
        limit = default_limit
    allowed, retry = _RATE_LIMITER.check_and_record(tool_name, limit)
    if not allowed:
        raise RuntimeError(f"Rate limit exceeded for {tool_name}. Retry after {retry}s.")


def _validate_finite_float(val: Any, name: str, lo: float, hi: float) -> float:
    num = float(val)
    if not math.isfinite(num) or num < lo or num > hi:
        raise ValueError(f"'{name}' must be a finite number between {lo} and {hi}.")
    return num


def _bridge_settings() -> tuple[str, str, str, bool]:
    url = os.environ.get("GEANZ_BRIDGE_URL", "http://127.0.0.1:8787").strip().rstrip("/")
    pin = os.environ.get("GEANZ_BRIDGE_PIN", "").strip()
    tls_pin = os.environ.get("GEANZ_BRIDGE_TLS_PIN", "").strip()
    trust_ca = os.environ.get("GEANZ_BRIDGE_TRUST_SYSTEM_CA", "").strip() == "1"
    return url, pin, tls_pin, trust_ca


class BridgeStatusOutput(BaseModel):
    reachable: bool = Field(description="True when /api/ping responded with HTTP 200.")
    bridge_url: str = Field(description="Sanitized configured bridge URL with any credentials removed.")
    status_code: Optional[int] = Field(default=None, description="HTTP status code returned by /api/ping when reachable.")
    payload: Any = Field(default=None, description="Parsed JSON or truncated text payload from /api/ping.")
    error: Optional[str] = Field(default=None, description="Redacted error message when connection or TLS check fails.")
    hint: Optional[str] = Field(default=None, description="Actionable step to start or configure the bridge when offline.")


class DeviceCommandOutput(BaseModel):
    model_config = ConfigDict(extra="allow")

    ok: Optional[bool] = Field(default=None, description="Whether the bridge accepted and completed the command.")
    reply: Optional[str] = Field(default=None, description="Secret-redacted natural-language reply from the bridge.")
    tool: Optional[str] = Field(default=None, description="Primary internal action handler selected by the bridge.")
    engine: Optional[str] = Field(default=None, description="Execution source descriptor reported by the bridge.")
    plan: Optional[List[Dict[str, Any]]] = Field(default=None, description="Optional executed multi-step plan details.")


class MemorySearchOutput(BaseModel):
    query: str = Field(description="Normalized FTS5 query string (empty when listing recent entries).")
    memories: List[Dict[str, Any]] = Field(description="Matching SQLite memory rows with credentials redacted.")
    profile_facts: List[Dict[str, Any]] = Field(description="Stored non-sensitive user profile facts.")


class ExtractedFactItem(BaseModel):
    key: str = Field(description="Normalized attribute key such as user_name, favorite_game, occupation, or city.")
    value: str = Field(description="Extracted non-sensitive attribute value.")
    importance: int = Field(description="Deterministic priority weight (higher means core identity vs preference).")
    summary: str = Field(description="Redacted single-line summary ready for persistent memory storage.")


class ExtractFactsOutput(BaseModel):
    facts: List[ExtractedFactItem] = Field(description="Extracted non-sensitive facts after secret filtering.")
    count: int = Field(description="Total number of safe facts extracted.")
    saved: bool = Field(description="True if extracted summaries were written to SQLite storage.")
    saved_ids: List[int] = Field(description="SQLite row IDs inserted when saved=true; empty otherwise.")


class CheckUrlOutput(BaseModel):
    url: str = Field(description="Normalized candidate URL with embedded credentials stripped.")
    allowed: bool = Field(description="True only when HTTPS and all resolved IPs are public non-reserved targets.")
    detail: str = Field(description="Policy verdict explaining pass or specific SSRF/DNS-rebinding violation.")


class RedactTextOutput(BaseModel):
    redacted_text: str = Field(description="Input text with OTPs, PINs, API keys, JWTs, Bearer tokens, and URL credentials masked.")
    changed: bool = Field(description="True when one or more sensitive values were detected and replaced.")


class ParseUiTreeOutput(BaseModel):
    active_package: str = Field(description="Foreground Android package name extracted from the XML hierarchy.")
    node_count: int = Field(description="Number of non-password UI nodes included in compact_tree.")
    compact_tree: str = Field(description="Compact UI tree formatted for LLM planning with password='true' nodes removed.")
    matched_center: Optional[List[int]] = Field(
        default=None, description="Center [x, y] pixel coordinates for query, or null if omitted or unmatched."
    )


def _as_dict(value: Any) -> Dict[str, Any]:
    return value.model_dump() if isinstance(value, BaseModel) else value


mcp = FastMCP(
    "geanz_mcp",
    instructions=(
        "GEANZ-AI MCP Server for local-first agent security, SQLite FTS5 memory, Android UI XML parsing, and bridge control. "
        "Routing: check connectivity with geanz_bridge_status before geanz_send_device_command; parse local Android XML with "
        "geanz_parse_ui_tree instead of calling the live bridge; query prior facts with geanz_memory_search or extract/save "
        "new preferences with geanz_memory_extract_facts; validate URLs with geanz_security_check_url and scrub secrets with "
        "geanz_security_redact."
    ),
    website_url="https://github.com/haseda0/GEANZ-AI",
)


@mcp.tool(
    name="geanz_bridge_status",
    title="GEANZ Bridge Status",
    description=(
        "Read-only health check against the GEANZ Desktop/Android bridge via GET /api/ping. "
        "Use before geanz_send_device_command to verify connectivity and TLS pinning, or to inspect bridge config without running actions "
        "(use geanz_parse_ui_tree instead for offline XML parsing). "
        "Returns reachable (bool), sanitized bridge_url, HTTP status_code/payload, or redacted error and hint."
    ),
    annotations=ToolAnnotations(
        title="GEANZ Bridge Status",
        readOnlyHint=True,
        destructiveHint=False,
        idempotentHint=True,
        openWorldHint=False,
    ),
)
def geanz_bridge_status(
    timeout_sec: Annotated[
        float,
        Field(ge=0.5, le=30.0, description="HTTP request timeout in seconds (0.5-30.0, default 4.0) for /api/ping."),
    ] = 4.0,
) -> BridgeStatusOutput:
    """Checks reachability and status of the local or TLS-pinned GEANZ bridge cleanly."""
    _rate_limit_check("geanz_bridge_status", is_write=False)
    timeout = _validate_finite_float(timeout_sec, "timeout_sec", 0.5, 30.0)
    raw_url, pin, tls_pin, trust_ca = _bridge_settings()
    rust = _active_rust()

    try:
        target = validate_bridge_target(raw_url, pin, tls_pin, trust_system_ca=trust_ca)
    except Exception as exc:
        cleaned = sanitize_payload(
            {
                "reachable": False,
                "bridge_url": strip_url_credentials(raw_url),
                "error": redact_text_strict(str(exc), rust_mod=rust),
                "hint": "Use http://127.0.0.1:8787 locally or https://<lan-ip>:8795 with GEANZ_BRIDGE_TLS_PIN.",
            },
            rust_mod=rust,
        )
        return BridgeStatusOutput.model_validate(cleaned)

    try:
        with make_bridge_http_client(httpx.Client, timeout, target) as client:
            resp = client.get(f"{target.base_url}/api/ping")
        is_json = resp.headers.get("content-type", "").startswith("application/json")
        payload = resp.json() if is_json else resp.text[:300]
        cleaned = sanitize_payload(
            {
                "reachable": resp.status_code == 200,
                "status_code": resp.status_code,
                "bridge_url": target.base_url,
                "payload": payload,
            },
            rust_mod=rust,
        )
        return BridgeStatusOutput.model_validate(cleaned)
    except Exception as exc:
        cleaned = sanitize_payload(
            {
                "reachable": False,
                "bridge_url": target.base_url,
                "error": redact_text_strict(str(exc), rust_mod=rust),
                "hint": "Start the Desktop bridge (python geanz-jarvis/run.py --lan) or set GEANZ_BRIDGE_URL.",
            },
            rust_mod=rust,
        )
        return BridgeStatusOutput.model_validate(cleaned)


@mcp.tool(
    name="geanz_send_device_command",
    title="Send GEANZ Device Command",
    description=(
        "Execute a natural-language task or automation command on the live GEANZ Desktop/Android bridge via POST /api/command (secrets redacted in replies). "
        "Preflight with geanz_bridge_status first if reachability is unknown; use geanz_parse_ui_tree for offline Android XML parsing, or geanz_memory_search for saved facts. "
        "Execution modes: 'auto' (automatic router, default), 'jarvis' (fast single-turn assistant), 'super' (deep multi-step planner), 'godmode' (multi-agent council), 'ufo' (desktop UI automation). "
        "Raises PermissionError if GEANZ_MCP_READ_ONLY=1 or if GEANZ_BRIDGE_PIN is unset on non-loopback bridges. Returns ok, redacted reply, tool, engine, and optional plan steps."
    ),
    annotations=ToolAnnotations(
        title="Send GEANZ Device Command",
        readOnlyHint=False,
        destructiveHint=True,
        idempotentHint=False,
        openWorldHint=True,
    ),
)
def geanz_send_device_command(
    command: Annotated[
        str,
        Field(min_length=1, max_length=2000, description="Natural-language instruction or task for GEANZ (1-2000 chars, e.g. 'check CPU usage' or 'open browser')."),
    ],
    mode: Annotated[
        Literal["auto", "super", "godmode", "jarvis", "ufo"],
        Field(description="Bridge planner mode: 'auto' (recommended router), 'jarvis' (fast assistant), 'super' (multi-step reasoning), 'godmode' (council), or 'ufo' (GUI control)."),
    ] = "auto",
    with_voice: Annotated[
        bool,
        Field(description="Set true to also play spoken TTS output on the bridge device; false (default) returns text only."),
    ] = False,
    timeout_sec: Annotated[
        float,
        Field(ge=1.0, le=120.0, description="HTTP request timeout in seconds (1.0-120.0, default 15.0) for bridge command completion."),
    ] = 15.0,
) -> DeviceCommandOutput:
    """Forwards a scoped command to the GEANZ bridge with TLS pinning, PIN fail-closed guard, and output redaction."""
    if _is_read_only_mode():
        raise PermissionError("Blocked in read-only mode (GEANZ_MCP_READ_ONLY=1).")
    _rate_limit_check("geanz_send_device_command", is_write=True)

    clean_cmd = str(command or "").strip()
    if not clean_cmd or len(clean_cmd) > 2000:
        raise ValueError("'command' must be between 1 and 2000 characters.")
    if mode not in {"auto", "super", "godmode", "jarvis", "ufo"}:
        raise ValueError("Unsupported mode. Choose one of: auto, super, godmode, jarvis, ufo.")
    timeout = _validate_finite_float(timeout_sec, "timeout_sec", 1.0, 120.0)

    raw_url, pin, tls_pin, trust_ca = _bridge_settings()
    target = validate_bridge_target(raw_url, pin, tls_pin, trust_system_ca=trust_ca)
    if not target.is_loopback and not target.pin:
        raise PermissionError("Remote bridge commands require GEANZ_BRIDGE_PIN to be configured.")

    headers = {"x-geanz-pin": target.pin} if target.pin else {}
    payload = {
        "command": clean_cmd,
        "source": "mcp",
        "mode": mode,
        "with_voice": bool(with_voice),
        "defer_voice": True,
    }
    with make_bridge_http_client(httpx.Client, timeout, target) as client:
        resp = client.post(f"{target.base_url}/api/command", json=payload, headers=headers)
        resp.raise_for_status()
        data = resp.json()

    cleaned = sanitize_payload(data, rust_mod=_active_rust())
    if not isinstance(cleaned, dict):
        cleaned = {"reply": str(cleaned)}
    return DeviceCommandOutput.model_validate(cleaned)


@mcp.tool(
    name="geanz_memory_search",
    title="Search GEANZ Memory",
    description=(
        "Read-only query across GEANZ's local SQLite FTS5 memories and structured user profile facts (credentials redacted on output). "
        "Use this to recall prior context without modifying storage; choose geanz_memory_extract_facts instead to parse or persist new facts from user text. "
        "Returns query, matching memories list, and profile_facts list (empty lists when no SQLite store exists yet)."
    ),
    annotations=ToolAnnotations(
        title="Search GEANZ Memory",
        readOnlyHint=True,
        destructiveHint=False,
        idempotentHint=True,
        openWorldHint=False,
    ),
)
def geanz_memory_search(
    query: Annotated[
        str,
        Field(max_length=256, description="FTS5 search keywords (0-256 chars, e.g. 'Rust laptop'); leave empty '' to return recent memories."),
    ] = "",
    limit: Annotated[
        int,
        Field(ge=1, le=50, description="Maximum memory rows and profile facts to return (1-50, default 10)."),
    ] = 10,
) -> MemorySearchOutput:
    """Queries persistent memories & user profile facts and scrubs any sensitive tokens before returning."""
    _rate_limit_check("geanz_memory_search", is_write=False)
    clean_query = str(query or "").strip()[:256]
    bounded_limit = max(1, min(50, int(limit)))
    memories = _store_list_memories(query=clean_query, limit=bounded_limit)
    profiles = _store_list_profile_facts(limit=bounded_limit)
    cleaned = sanitize_payload(
        {
            "query": clean_query,
            "memories": memories,
            "profile_facts": profiles,
        },
        rust_mod=_active_rust(),
    )
    return MemorySearchOutput.model_validate(cleaned)


@mcp.tool(
    name="geanz_memory_extract_facts",
    title="Extract User Facts (Deterministic)",
    description=(
        "Deterministically parse non-sensitive user identity and preference attributes (user_name, favorite_game, hobby, occupation, city) from text with zero LLM calls, filtering out tokens and secrets. "
        "Use this instead of geanz_memory_search when ingesting new user text, or use geanz_security_redact when you only need credential scrubbing. "
        "Defaults to save=false (read-only preview); set save=true to persist redacted summaries into SQLite (blocked with PermissionError if GEANZ_MCP_READ_ONLY=1). "
        "Returns facts ([{key, value, importance, summary}]), count, saved flag, and saved_ids."
    ),
    annotations=ToolAnnotations(
        title="Extract User Facts (Deterministic)",
        readOnlyHint=False,
        destructiveHint=False,
        idempotentHint=False,
        openWorldHint=False,
    ),
)
def geanz_memory_extract_facts(
    text: Annotated[
        str,
        Field(min_length=1, max_length=8000, description="Natural-language user sentence to parse (1-8000 chars, e.g. 'My name is Haseda, I live in Jakarta'). Secrets are skipped."),
    ],
    save: Annotated[
        bool,
        Field(description="Default false returns preview only without writing to disk; set true to persist redacted summaries to SQLite memory."),
    ] = False,
) -> ExtractFactsOutput:
    """Deterministically extracts non-sensitive user preferences and optionally persists redacted summaries."""
    will_save = bool(save)
    if will_save and _is_read_only_mode():
        raise PermissionError("Cannot persist facts in read-only mode (GEANZ_MCP_READ_ONLY=1).")
    _rate_limit_check("geanz_memory_extract_facts", is_write=will_save)

    clean_text = str(text or "").strip()
    if not clean_text or len(clean_text) > 8000:
        raise ValueError("'text' must be between 1 and 8000 characters.")

    rust = _active_rust()
    if rust is not None:
        raw_facts = [
            {"key": k, "value": v, "importance": imp, "summary": summary}
            for (k, v, imp, summary) in rust.extract_user_profile_facts(clean_text)
        ]
    else:
        raw_facts = extract_user_facts_python(clean_text)

    facts = [
        f
        for f in raw_facts
        if not contains_secret_like_token(str(f.get("value", "")))
        and not contains_secret_like_token(str(f.get("summary", "")))
    ]
    sanitized_facts = sanitize_payload(facts, rust_mod=rust)

    saved_ids: List[int] = []
    if will_save:
        for f in sanitized_facts:
            saved_ids.append(_store_add_memory(str(f["summary"]), tags=f"profile:{f['key']}"))
    return ExtractFactsOutput(
        facts=[ExtractedFactItem.model_validate(f) for f in sanitized_facts],
        count=len(sanitized_facts),
        saved=will_save,
        saved_ids=saved_ids,
    )


@mcp.tool(
    name="geanz_security_check_url",
    title="SSRF URL Guard",
    description=(
        "Read-only SSRF and DNS-rebinding validator for candidate outbound URLs (blocks non-HTTPS, localhost, RFC1918, metadata 169.254.0.0/16, CGNAT 100.64.0.0/10, and IPv6-mapped IPv4). "
        "Call this before fetching remote URLs; use geanz_security_redact instead to mask credentials in text, or geanz_bridge_status to check the local bridge. "
        "Returns sanitized url, allowed boolean (treat false as unsafe/blocked), and policy detail."
    ),
    annotations=ToolAnnotations(
        title="SSRF URL Guard",
        readOnlyHint=True,
        destructiveHint=False,
        idempotentHint=True,
        openWorldHint=False,
    ),
)
def geanz_security_check_url(
    url: Annotated[
        str,
        Field(min_length=1, max_length=2048, description="Candidate outbound HTTPS URL to validate (1-2048 chars, e.g. 'https://api.openai.com/v1')."),
    ],
) -> CheckUrlOutput:
    """Validates whether an outbound URL points strictly to a public HTTPS destination."""
    _rate_limit_check("geanz_security_check_url", is_write=False)
    clean_url = str(url or "").strip()
    if not clean_url or len(clean_url) > 2048:
        raise ValueError("'url' must be between 1 and 2048 characters.")
    allowed, detail = validate_public_https_url_safe(clean_url, rust_mod=_active_rust())
    return CheckUrlOutput(
        url=strip_url_credentials(clean_url),
        allowed=allowed,
        detail=redact_text_strict(detail, rust_mod=_active_rust()),
    )


@mcp.tool(
    name="geanz_security_redact",
    title="Redact Sensitive Text",
    description=(
        "Read-only text sanitizer that masks OTP codes, PINs, API keys, JWTs, Bearer headers, and embedded URL credentials. "
        "Choose this over geanz_security_check_url (SSRF URL check) or geanz_memory_extract_facts (preference extraction) when scrubbing logs, prompts, or replies. "
        "Returns redacted_text and changed (bool indicating whether any secret was masked)."
    ),
    annotations=ToolAnnotations(
        title="Redact Sensitive Text",
        readOnlyHint=True,
        destructiveHint=False,
        idempotentHint=True,
        openWorldHint=False,
    ),
)
def geanz_security_redact(
    text: Annotated[
        str,
        Field(max_length=32000, description="Text to inspect and mask credentials from (0-32000 chars, e.g. logs or headers with Bearer tokens)."),
    ],
) -> RedactTextOutput:
    """Masks OTPs, PINs, API keys, JWTs, Bearer tokens, and embedded URL passwords."""
    _rate_limit_check("geanz_security_redact", is_write=False)
    raw = str(text or "")
    if len(raw) > 32000:
        raise ValueError("'text' exceeds 32000 characters limit.")
    redacted = redact_text_strict(raw, rust_mod=_active_rust())
    return RedactTextOutput(redacted_text=redacted, changed=(redacted != raw))


@mcp.tool(
    name="geanz_parse_ui_tree",
    title="Parse Android UI XML",
    description=(
        "Read-only offline parser for Android uiautomator XML dumps: strips password='true' nodes, preserves literal '>' inside attributes, and optionally resolves target tap center [x, y]. "
        "Use this instead of geanz_send_device_command when you already hold UI XML locally and need privacy-safe layout extraction or tap coordinates. "
        "Returns active_package, node_count, compact_tree string, and matched_center ([x, y] or null)."
    ),
    annotations=ToolAnnotations(
        title="Parse Android UI XML",
        readOnlyHint=True,
        destructiveHint=False,
        idempotentHint=True,
        openWorldHint=False,
    ),
)
def geanz_parse_ui_tree(
    xml: Annotated[
        str,
        Field(min_length=1, max_length=512000, description="Raw Android uiautomator XML hierarchy dump (1-512000 chars, e.g. '<hierarchy><node .../></hierarchy>')."),
    ],
    query: Annotated[
        str,
        Field(max_length=256, description="Optional text or content-desc substring (0-256 chars) to resolve tap center [x, y]; omit for tree only."),
    ] = "",
    max_chars: Annotated[
        int,
        Field(ge=800, le=32000, description="Maximum characters allowed in compact_tree output (800-32000, default 4000)."),
    ] = 4000,
) -> ParseUiTreeOutput:
    """Parses uiautomator XML into a compact password-free tree and resolves clickable UI target coordinates."""
    _rate_limit_check("geanz_parse_ui_tree", is_write=False)
    raw_xml = str(xml or "")
    if not raw_xml.strip() or len(raw_xml) > 512000:
        raise ValueError("'xml' must be non-empty and <= 512000 characters.")
    clean_query = str(query or "").strip()[:256]
    bounded_chars = max(800, min(32000, int(max_chars)))

    rust = _active_rust()
    if rust is not None:
        active_pkg, compact_tree, node_count = rust.parse_ui_tree_xml(raw_xml, bounded_chars)
        match_center = rust.find_ui_node_center(raw_xml, clean_query) if clean_query else None
        center_out = list(match_center) if match_center else None
    else:
        active_pkg, compact_tree, node_count, center_out = parse_ui_tree_and_find_python(
            raw_xml, max_chars=bounded_chars, query=clean_query
        )

    cleaned = sanitize_payload(
        {
            "active_package": active_pkg,
            "node_count": node_count,
            "compact_tree": compact_tree,
            "matched_center": center_out,
        },
        rust_mod=rust,
    )
    return ParseUiTreeOutput.model_validate(cleaned)


TOOL_FUNCTIONS: Dict[str, Callable[..., Any]] = {
    "geanz_bridge_status": geanz_bridge_status,
    "geanz_send_device_command": geanz_send_device_command,
    "geanz_memory_search": geanz_memory_search,
    "geanz_memory_extract_facts": geanz_memory_extract_facts,
    "geanz_security_check_url": geanz_security_check_url,
    "geanz_security_redact": geanz_security_redact,
    "geanz_parse_ui_tree": geanz_parse_ui_tree,
}


def resource_server_capabilities() -> str:
    """Returns read-only JSON metadata describing GEANZ-AI MCP tools, transports, and env flags."""
    payload = {
        "name": SERVER_INFO["name"],
        "version": SERVER_INFO["version"],
        "quickstart": "uvx --from git+https://github.com/haseda0/GEANZ-AI geanz-mcp",
        "transports": ["stdio", "streamable-http"],
        "tools": list(TOOL_FUNCTIONS.keys()),
        "optional_env": [
            "GEANZ_MCP_READ_ONLY",
            "GEANZ_BRIDGE_URL",
            "GEANZ_BRIDGE_TLS_PIN",
            "GEANZ_BRIDGE_PIN",
            "GEANZ_MCP_AUTH_TOKEN",
            "GEANZ_MCP_DATA_DIR",
            "GEANZ_DISABLE_RUST",
        ],
    }
    return json.dumps(payload, indent=2)


def resource_security_policy() -> str:
    """Returns concise Markdown summarizing GEANZ-AI security and privacy guarantees."""
    return (
        "# GEANZ-AI MCP Security & Privacy Policy\n\n"
        "- **SSRF & DNS-Rebinding Guard (`geanz_security_check_url`)**: Enforces HTTPS and rejects loopback, "
        "RFC1918, CGNAT (`100.64.0.0/10`), link-local/cloud metadata (`169.254.169.254`), and IPv6-mapped addresses.\n"
        "- **Zero-Leak Redaction (`geanz_security_redact`)**: Masks API keys, JWTs, Bearer headers, URL credentials, "
        "and contextual OTP/PIN strings across tool replies and memory queries.\n"
        "- **Privacy-Safe Android XML (`geanz_parse_ui_tree`)**: Drops `password=\"true\"` nodes before returning trees.\n"
        "- **Single-Connection TLS Pinning (`geanz_bridge_status` / `geanz_send_device_command`)**: Non-loopback "
        "`https://` bridges require `GEANZ_BRIDGE_TLS_PIN` verified during the TLS handshake and `GEANZ_BRIDGE_PIN`.\n"
        "- **Strict Read-Only Mode**: Set `GEANZ_MCP_READ_ONLY=1` to lock out state-changing tools.\n"
    )


def prompt_security_audit_workflow(target_url: str = "", sample_text: str = "") -> str:
    """Builds a structured prompt instructing an assistant to verify URLs and scrub secrets safely."""
    safe_url = strip_url_credentials(str(target_url or "").strip()) if str(target_url or "").strip() else "(none provided)"
    has_text = "yes" if str(sample_text or "").strip() else "no"
    return (
        "Run a read-only GEANZ-AI security triage pass:\n"
        f"1. If a URL is supplied ({safe_url}), validate it with `geanz_security_check_url` before fetching.\n"
        f"2. If log or message text is supplied (provided: {has_text}), call `geanz_security_redact` on the raw text "
        "before storing or quoting any excerpts.\n"
        "3. Query `geanz_memory_search` if prior redacted context is needed; never persist raw secrets."
    )


def prompt_android_bridge_workflow(task_goal: str, mode: Literal["auto", "super", "godmode", "jarvis", "ufo"] = "auto") -> str:
    """Builds a safe multi-step workflow prompt for GEANZ Android/Desktop bridge automation."""
    clean_goal = redact_text_strict(str(task_goal or "").strip(), rust_mod=_active_rust())
    clean_mode = str(mode or "auto").strip().lower()
    if clean_mode not in {"auto", "super", "godmode", "jarvis", "ufo"}:
        clean_mode = "auto"
    return (
        f"Execute GEANZ bridge goal cleanly: {clean_goal}\n"
        "1. Preflight reachability and TLS pinning with `geanz_bridge_status`.\n"
        "2. If local UI XML is already available, parse it offline with `geanz_parse_ui_tree` first.\n"
        f"3. If live device execution is required and allowed, call `geanz_send_device_command` with mode='{clean_mode}'."
    )


RESOURCE_SPECS: List[Dict[str, Any]] = [
    {
        "uri": "geanz://server/capabilities",
        "name": "server_capabilities",
        "description": "Read-only JSON descriptor of GEANZ-AI MCP tools, transports, and environment flags.",
        "mimeType": "application/json",
        "fn": resource_server_capabilities,
    },
    {
        "uri": "geanz://security/policy",
        "name": "security_policy",
        "description": "Markdown summary of GEANZ-AI SSRF, redaction, TLS pinning, and read-only guarantees.",
        "mimeType": "text/markdown",
        "fn": resource_security_policy,
    },
]

PROMPT_SPECS: List[Dict[str, Any]] = [
    {
        "name": "geanz_security_audit_workflow",
        "description": "Structured security triage workflow for SSRF URL validation and secret redaction.",
        "arguments": [
            {"name": "target_url", "description": "Optional URL to validate for SSRF safety.", "required": False},
            {"name": "sample_text", "description": "Optional flag/text indicator for redaction.", "required": False},
        ],
        "fn": prompt_security_audit_workflow,
    },
    {
        "name": "geanz_android_bridge_workflow",
        "description": "Safe preflight, offline UI XML parsing, and device-bridge execution workflow.",
        "arguments": [
            {"name": "task_goal", "description": "Target Android/Desktop task description.", "required": True},
            {"name": "mode", "description": "Optional planner mode: auto, jarvis, super, godmode, or ufo.", "required": False},
        ],
        "fn": prompt_android_bridge_workflow,
    },
]

RESOURCE_HANDLERS: Dict[str, Dict[str, Any]] = {spec["uri"]: spec for spec in RESOURCE_SPECS}
PROMPT_HANDLERS: Dict[str, Dict[str, Any]] = {spec["name"]: spec for spec in PROMPT_SPECS}

RESOURCES: List[Dict[str, Any]] = [
    {k: v for k, v in spec.items() if k != "fn"}
    for spec in RESOURCE_SPECS
]
PROMPTS: List[Dict[str, Any]] = [
    {k: v for k, v in spec.items() if k != "fn"}
    for spec in PROMPT_SPECS
]


def _register_resources_and_prompts(target_mcp: FastMCP) -> None:
    """Registers static security resources and workflow prompts onto a FastMCP instance."""
    for spec in RESOURCE_SPECS:
        target_mcp.resource(
            spec["uri"],
            name=spec["name"],
            description=spec["description"],
            mime_type=spec["mimeType"],
        )(spec["fn"])
    for spec in PROMPT_SPECS:
        target_mcp.prompt(
            name=spec["name"],
            description=spec["description"],
        )(spec["fn"])


_register_resources_and_prompts(mcp)


def _build_tools_metadata() -> List[Dict[str, Any]]:
    """Derives JSON-RPC `tools/list` descriptors directly from FastMCP tool definitions."""
    tool_mgr = getattr(mcp, "_tool_manager", None)
    if tool_mgr is not None and hasattr(tool_mgr, "list_tools"):
        built: List[Dict[str, Any]] = []
        for t in tool_mgr.list_tools():
            schema = dict(t.parameters or {})
            schema.setdefault("type", "object")
            schema["additionalProperties"] = False
            ann = t.annotations.model_dump(exclude_none=True) if t.annotations else {}
            entry: Dict[str, Any] = {
                "name": t.name,
                "description": t.description or "",
                "inputSchema": schema,
                "annotations": ann,
            }
            if getattr(t, "output_schema", None):
                entry["outputSchema"] = dict(t.output_schema)
            built.append(entry)
        return built
    return []  # pragma: no cover


TOOLS: List[Dict[str, Any]] = _build_tools_metadata()


def handle_jsonrpc(req: Dict[str, Any]) -> Optional[Dict[str, Any]]:
    """Handles MCP JSON-RPC 2.0 requests synchronously over stdin/stdout or unit tests."""
    req_id = req.get("id")
    method = req.get("method")
    params = req.get("params") or {}

    if not isinstance(method, str) or not method:
        return {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32600, "message": "Invalid Request"}}

    if req_id is None and method.startswith("notifications/"):
        return None

    if method == "initialize":
        client_ver = str(params.get("protocolVersion") or PROTOCOL_VERSION)
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {
                "protocolVersion": client_ver if client_ver.startswith("202") else PROTOCOL_VERSION,
                "capabilities": {
                    "tools": {"listChanged": False},
                    "resources": {"subscribe": False, "listChanged": False},
                    "prompts": {"listChanged": False},
                },
                "serverInfo": SERVER_INFO,
            },
        }

    if method == "ping":
        return {"jsonrpc": "2.0", "id": req_id, "result": {}}

    if method == "tools/list":
        return {"jsonrpc": "2.0", "id": req_id, "result": {"tools": TOOLS}}

    if method == "resources/list":
        return {"jsonrpc": "2.0", "id": req_id, "result": {"resources": RESOURCES}}

    if method == "resources/read":
        uri = params.get("uri")
        spec = RESOURCE_HANDLERS.get(uri) if isinstance(uri, str) else None
        if spec is None:
            return {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32602, "message": f"Unknown resource: {uri}"}}
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {
                "contents": [
                    {
                        "uri": spec["uri"],
                        "mimeType": spec["mimeType"],
                        "text": spec["fn"](),
                    }
                ]
            },
        }

    if method == "prompts/list":
        return {"jsonrpc": "2.0", "id": req_id, "result": {"prompts": PROMPTS}}

    if method == "prompts/get":
        name = params.get("name")
        spec = PROMPT_HANDLERS.get(name) if isinstance(name, str) else None
        if spec is None:
            return {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32602, "message": f"Unknown prompt: {name}"}}
        args = params.get("arguments") or {}
        if not isinstance(args, dict):
            return {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32602, "message": "Prompt arguments must be an object."}}
        allowed_keys = {a["name"] for a in spec["arguments"]}
        unknown_keys = set(args.keys()) - allowed_keys
        if unknown_keys:
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "error": {"code": -32602, "message": f"Unexpected prompt argument(s): {', '.join(sorted(unknown_keys))}"},
            }
        missing = [a["name"] for a in spec["arguments"] if a.get("required") and not str(args.get(a["name"], "")).strip()]
        if missing:
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "error": {"code": -32602, "message": f"Missing required prompt argument(s): {', '.join(missing)}"},
            }
        clean_kwargs = {k: str(v) for k, v in args.items() if v is not None}
        prompt_text = spec["fn"](**clean_kwargs)
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {
                "description": spec["description"],
                "messages": [{"role": "user", "content": {"type": "text", "text": prompt_text}}],
            },
        }

    if method == "tools/call":
        name = params.get("name")
        args = params.get("arguments") or {}
        if not isinstance(name, str) or name not in TOOL_FUNCTIONS:
            return {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32602, "message": f"Unknown tool: {name}"}}
        if not isinstance(args, dict):
            return {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32602, "message": "Tool arguments must be an object."}}

        try:
            verify_mcp_auth_token(params)
            schema_entry = next((t for t in TOOLS if t["name"] == name), None)
            allowed_keys = set((schema_entry or {}).get("inputSchema", {}).get("properties", {}).keys())
            unknown_keys = set(args.keys()) - allowed_keys
            if allowed_keys and unknown_keys:
                raise ValueError(f"Unexpected argument(s): {', '.join(sorted(unknown_keys))}")

            res = _as_dict(TOOL_FUNCTIONS[name](**args))
            out_payload: Dict[str, Any] = {
                "content": [{"type": "text", "text": json.dumps(res, ensure_ascii=False)}],
                "isError": False,
            }
            if isinstance(schema_entry, dict) and schema_entry.get("outputSchema"):
                out_payload["structuredContent"] = res
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": out_payload,
            }
        except Exception as exc:
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {
                    "content": [{"type": "text", "text": format_safe_error(exc, rust_mod=_active_rust())}],
                    "isError": True,
                },
            }

    return {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": f"Method not found: {method}"}}


def _write_message(out: Any, payload: Dict[str, Any], framed: bool) -> None:
    raw = json.dumps(payload, ensure_ascii=False)
    if framed:
        body = raw.encode("utf-8")
        out.buffer.write(f"Content-Length: {len(body)}\r\n\r\n".encode("ascii") + body)
        out.buffer.flush()
    else:
        out.write(raw + "\n")
        out.flush()


def serve_stdio(stdin: Any = None, stdout: Any = None) -> None:
    """Runs deterministic MCP stdio loop supporting both newline JSON-RPC and Content-Length framing."""
    in_stream = stdin or sys.stdin
    out_stream = stdout or sys.stdout
    while True:
        line = in_stream.readline()
        if not line:
            break
        stripped = line.strip()
        if not stripped:
            continue

        framed = False
        if stripped.lower().startswith("content-length:"):
            framed = True
            length = int(stripped.split(":", 1)[1].strip())
            while True:
                hdr = in_stream.readline()
                if not hdr or not hdr.strip():
                    break
            raw_json = in_stream.read(length)
        else:
            raw_json = stripped

        try:
            msg = json.loads(raw_json)
            if not isinstance(msg, dict):
                raise ValueError("JSON-RPC payload must be an object.")
            resp = handle_jsonrpc(msg)
        except Exception as exc:
            resp = {
                "jsonrpc": "2.0",
                "id": None,
                "error": {"code": -32700, "message": redact_text_strict(f"Parse error: {exc}", rust_mod=_active_rust())},
            }

        if resp is not None:
            _write_message(out_stream, resp, framed=framed)


def _create_authenticated_http_server() -> FastMCP:
    """Builds a localhost-bound Streamable HTTP FastMCP server requiring bearer token auth."""
    expected_token = os.environ.get("GEANZ_MCP_AUTH_TOKEN", "").strip()
    if not expected_token or len(expected_token) < 16:
        raise RuntimeError(
            "Refusing HTTP MCP transport without a strong GEANZ_MCP_AUTH_TOKEN (>= 16 chars)."
        )
    if AccessToken is None or AuthSettings is None:
        raise RuntimeError("Official `mcp` SDK is required for streamable-http transport.")

    class _StaticTokenVerifier:
        async def verify_token(self, token: str) -> Optional[AccessToken]:
            cand = (token or "").strip()
            if not cand or not hmac.compare_digest(expected_token.encode("utf-8"), cand.encode("utf-8")):
                return None
            return AccessToken(
                token=cand,
                client_id="geanz-local-client",
                scopes=["geanz:mcp"],
                resource="http://127.0.0.1:8000/mcp",
            )

    sec_settings = None
    if TransportSecuritySettings is not None:
        sec_settings = TransportSecuritySettings(
            enable_dns_rebinding_protection=True,
            allowed_hosts=["127.0.0.1:*", "localhost:*"],
            allowed_origins=["http://127.0.0.1:*", "http://localhost:*"],
        )

    http_mcp = FastMCP(
        "geanz_mcp",
        website_url="https://github.com/haseda0/GEANZ-AI",
        token_verifier=_StaticTokenVerifier(),
        auth=AuthSettings(
            issuer_url="http://127.0.0.1:8000",  # type: ignore[arg-type]
            resource_server_url="http://127.0.0.1:8000/mcp",  # type: ignore[arg-type]
            required_scopes=["geanz:mcp"],
        ),
        transport_security=sec_settings,
    )
    tool_mgr = getattr(mcp, "_tool_manager", None)
    registered = {t.name: t for t in tool_mgr.list_tools()} if tool_mgr else {}
    for name, fn in TOOL_FUNCTIONS.items():
        t_obj = registered.get(name)
        http_mcp.tool(
            name=name,
            description=(t_obj.description if t_obj else ""),
            annotations=(t_obj.annotations if t_obj else None),
        )(fn)
    _register_resources_and_prompts(http_mcp)
    return http_mcp


def main(argv: Optional[List[str]] = None) -> None:
    parser = argparse.ArgumentParser(description="GEANZ-AI MCP Server")
    parser.add_argument(
        "--transport",
        choices=["stdio", "streamable-http"],
        default=os.environ.get("GEANZ_MCP_TRANSPORT", "stdio"),
        help="MCP transport mode (default: stdio).",
    )
    args = parser.parse_args(argv)
    if args.transport == "streamable-http":
        http_srv = _create_authenticated_http_server()
        http_srv.run(transport="streamable-http")
        return
    serve_stdio()


if __name__ == "__main__":
    main()
