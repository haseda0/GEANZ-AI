"""GEANZ MCP Server (stdio JSON-RPC 2.0).

Exposes GEANZ's shared Rust core (`geanz_core` PyO3), persistent SQLite FTS5
memory, and optional FastAPI / Android bridge over Model Context Protocol so AI
coding assistants (Claude Code, Cursor, Antigravity, Codex) can safely inspect
Android UI XML trees, guard URLs against SSRF, scrub secrets, query memory,
and forward device commands.
"""

from __future__ import annotations

import hashlib
import json
import os
import socket
import ssl
import sys
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional
from urllib.parse import urlparse

import httpx

ROOT_DIR = Path(__file__).resolve().parent
if str(ROOT_DIR) not in sys.path:
    sys.path.insert(0, str(ROOT_DIR))

try:
    import geanz_core as _rust
except ImportError as exc:  # pragma: no cover - surfaced explicitly if extension not built
    _rust = None
    _RUST_IMPORT_ERR = str(exc)
else:
    _RUST_IMPORT_ERR = ""

from server.storage import add_memory, list_memories, list_profile_facts

PROTOCOL_VERSION = "2024-11-05"
SERVER_INFO = {"name": "geanz_mcp", "version": "7.3.2"}


def _require_rust():
    if _rust is None:
        raise RuntimeError(
            "Native extension 'geanz_core' is not built. Run: "
            "maturin develop --manifest-path geanz-core/crates/geanz_py/Cargo.toml --release "
            f"({_RUST_IMPORT_ERR})"
        )
    return _rust


def _bridge_settings() -> tuple[str, str, str]:
    url = os.environ.get("GEANZ_BRIDGE_URL", "http://127.0.0.1:8787").strip().rstrip("/")
    pin = os.environ.get("GEANZ_BRIDGE_PIN", "").strip()
    tls_pin = os.environ.get("GEANZ_BRIDGE_TLS_PIN", "").strip().lower().removeprefix("sha256:")
    return url, pin, tls_pin


def _verify_tls_pin_if_configured(base_url: str, expected_sha256: str) -> None:
    if not expected_sha256:
        return
    parsed = urlparse(base_url)
    if parsed.scheme != "https" or not parsed.hostname:
        raise ValueError("GEANZ_BRIDGE_TLS_PIN requires an https:// GEANZ_BRIDGE_URL.")
    port = parsed.port or 443
    ctx = ssl.create_default_context()
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    with socket.create_connection((parsed.hostname, port), timeout=5.0) as raw_sock:
        with ctx.wrap_socket(raw_sock, server_hostname=parsed.hostname) as tls_sock:
            cert_der = tls_sock.getpeercert(binary_form=True)
    if not cert_der:
        raise ValueError("Could not read peer certificate from GEANZ bridge.")
    digest = hashlib.sha256(cert_der).hexdigest().lower()
    if digest != expected_sha256:
        raise ValueError(
            f"Bridge TLS leaf SHA-256 mismatch: expected {expected_sha256[:12]}..., got {digest[:12]}..."
        )


def _tool_bridge_status(args: Dict[str, Any]) -> Dict[str, Any]:
    timeout_sec = float(args.get("timeout_sec", 4.0))
    base_url, _, tls_pin = _bridge_settings()
    try:
        _verify_tls_pin_if_configured(base_url, tls_pin)
        verify_tls = not bool(tls_pin)
        with httpx.Client(timeout=timeout_sec, verify=verify_tls) as client:
            resp = client.get(f"{base_url}/api/ping")
        return {
            "reachable": resp.status_code == 200,
            "status_code": resp.status_code,
            "bridge_url": base_url,
            "payload": resp.json() if resp.headers.get("content-type", "").startswith("application/json") else resp.text[:300],
        }
    except Exception as exc:
        return {
            "reachable": False,
            "bridge_url": base_url,
            "error": str(exc),
            "hint": "Start the Desktop bridge (python geanz-jarvis/run.py --lan) or set GEANZ_BRIDGE_URL.",
        }


def _tool_send_device_command(args: Dict[str, Any]) -> Dict[str, Any]:
    command = str(args.get("command") or "").strip()
    if not command:
        raise ValueError("'command' is required and cannot be empty.")
    mode = str(args.get("mode") or "auto").strip() or "auto"
    if mode not in {"auto", "super", "godmode", "jarvis", "ufo"}:
        raise ValueError("Unsupported mode. Choose one of: auto, super, godmode, jarvis, ufo.")
    with_voice = bool(args.get("with_voice", False))
    timeout_sec = float(args.get("timeout_sec", 15.0))

    base_url, pin, tls_pin = _bridge_settings()
    _verify_tls_pin_if_configured(base_url, tls_pin)
    verify_tls = not bool(tls_pin)
    headers = {"x-geanz-pin": pin} if pin else {}
    payload = {
        "command": command,
        "source": "mcp",
        "mode": mode,
        "with_voice": with_voice,
        "defer_voice": True,
    }
    with httpx.Client(timeout=timeout_sec, verify=verify_tls) as client:
        resp = client.post(f"{base_url}/api/command", json=payload, headers=headers)
        resp.raise_for_status()
        data = resp.json()
    rust = _require_rust()
    if isinstance(data, dict) and isinstance(data.get("reply"), str):
        data["reply"] = rust.redact_secrets(data["reply"])
    return data


def _tool_memory_search(args: Dict[str, Any]) -> Dict[str, Any]:
    query = str(args.get("query") or "").strip()
    limit = max(1, min(50, int(args.get("limit", 10))))
    memories = list_memories(query=query, limit=limit)
    profiles = list_profile_facts(limit=limit)
    return {
        "query": query,
        "memories": memories,
        "profile_facts": profiles,
    }


def _tool_memory_extract_facts(args: Dict[str, Any]) -> Dict[str, Any]:
    text = str(args.get("text") or "").strip()
    if not text:
        raise ValueError("'text' is required.")
    save = bool(args.get("save", False))
    rust = _require_rust()
    facts = [
        {"key": k, "value": v, "importance": imp, "summary": summary}
        for (k, v, imp, summary) in rust.extract_user_profile_facts(text)
    ]
    saved_ids: List[int] = []
    if save:
        for f in facts:
            saved_ids.append(add_memory(f["summary"], tags=f"profile:{f['key']}"))
    return {"facts": facts, "count": len(facts), "saved": save, "saved_ids": saved_ids}


def _tool_security_check_url(args: Dict[str, Any]) -> Dict[str, Any]:
    url = str(args.get("url") or "").strip()
    if not url:
        raise ValueError("'url' is required.")
    rust = _require_rust()
    allowed, detail = rust.validate_https_url(url)
    return {"url": url, "allowed": allowed, "detail": detail}


def _tool_security_redact(args: Dict[str, Any]) -> Dict[str, Any]:
    text = str(args.get("text") or "")
    rust = _require_rust()
    redacted = rust.redact_secrets(text)
    return {"redacted_text": redacted, "changed": redacted != text}


def _tool_parse_ui_tree(args: Dict[str, Any]) -> Dict[str, Any]:
    xml = str(args.get("xml") or "")
    if not xml.strip():
        raise ValueError("'xml' is required.")
    max_chars = max(800, min(32000, int(args.get("max_chars", 4000))))
    query = str(args.get("query") or "").strip()
    rust = _require_rust()
    active_pkg, compact_tree, node_count = rust.parse_ui_tree_xml(xml, max_chars)
    match_center = rust.find_ui_node_center(xml, query) if query else None
    return {
        "active_package": active_pkg,
        "node_count": node_count,
        "compact_tree": compact_tree,
        "matched_center": list(match_center) if match_center else None,
    }


TOOLS: List[Dict[str, Any]] = [
    {
        "name": "geanz_bridge_status",
        "description": "Check reachability of the configured GEANZ Desktop/Android bridge via /api/ping.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "timeout_sec": {"type": "number", "minimum": 0.5, "maximum": 30, "default": 4.0}
            },
            "additionalProperties": False,
        },
        "annotations": {
            "title": "GEANZ Bridge Status",
            "readOnlyHint": True,
            "destructiveHint": False,
            "idempotentHint": True,
            "openWorldHint": False,
        },
    },
    {
        "name": "geanz_send_device_command",
        "description": "Send a natural-language task or automation command to the GEANZ bridge (redacts secrets in replies).",
        "inputSchema": {
            "type": "object",
            "properties": {
                "command": {"type": "string", "minLength": 1, "description": "Natural-language command for GEANZ."},
                "mode": {
                    "type": "string",
                    "enum": ["auto", "super", "godmode", "jarvis", "ufo"],
                    "default": "auto",
                },
                "with_voice": {"type": "boolean", "default": False},
                "timeout_sec": {"type": "number", "minimum": 1.0, "maximum": 120.0, "default": 15.0},
            },
            "required": ["command"],
            "additionalProperties": False,
        },
        "annotations": {
            "title": "Send GEANZ Device Command",
            "readOnlyHint": False,
            "destructiveHint": False,
            "idempotentHint": False,
            "openWorldHint": True,
        },
    },
    {
        "name": "geanz_memory_search",
        "description": "Search GEANZ persistent SQLite FTS5 memories and user profile facts.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "query": {"type": "string", "default": "", "description": "FTS5 search keywords (empty lists recent items)."},
                "limit": {"type": "integer", "minimum": 1, "maximum": 50, "default": 10},
            },
            "additionalProperties": False,
        },
        "annotations": {
            "title": "Search GEANZ Memory",
            "readOnlyHint": True,
            "destructiveHint": False,
            "idempotentHint": True,
            "openWorldHint": False,
        },
    },
    {
        "name": "geanz_memory_extract_facts",
        "description": "Extract structured user identity/preferences in <1ms without an LLM using Rust geanz_core.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "text": {"type": "string", "minLength": 1},
                "save": {"type": "boolean", "default": False, "description": "Optionally persist extracted facts to SQLite memory."},
            },
            "required": ["text"],
            "additionalProperties": False,
        },
        "annotations": {
            "title": "Extract User Facts (0ms Rust)",
            "readOnlyHint": False,
            "destructiveHint": False,
            "idempotentHint": False,
            "openWorldHint": False,
        },
    },
    {
        "name": "geanz_security_check_url",
        "description": "Validate an outbound HTTPS URL against Rust SSRF rules (blocks loopback, RFC1918, metadata, IPv6-mapped).",
        "inputSchema": {
            "type": "object",
            "properties": {
                "url": {"type": "string", "minLength": 1}
            },
            "required": ["url"],
            "additionalProperties": False,
        },
        "annotations": {
            "title": "SSRF URL Guard",
            "readOnlyHint": True,
            "destructiveHint": False,
            "idempotentHint": True,
            "openWorldHint": False,
        },
    },
    {
        "name": "geanz_security_redact",
        "description": "Redact OTP codes, API keys, and Bearer tokens using Rust geanz_core.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "text": {"type": "string"}
            },
            "required": ["text"],
            "additionalProperties": False,
        },
        "annotations": {
            "title": "Redact Sensitive Text",
            "readOnlyHint": True,
            "destructiveHint": False,
            "idempotentHint": True,
            "openWorldHint": False,
        },
    },
    {
        "name": "geanz_parse_ui_tree",
        "description": "Parse raw Android uiautomator XML via Rust (strips password=\"true\", handles literal '>' in attributes, finds target center).",
        "inputSchema": {
            "type": "object",
            "properties": {
                "xml": {"type": "string", "minLength": 1},
                "query": {"type": "string", "default": "", "description": "Optional text or content-desc to resolve center (x, y)."},
                "max_chars": {"type": "integer", "minimum": 800, "maximum": 32000, "default": 4000},
            },
            "required": ["xml"],
            "additionalProperties": False,
        },
        "annotations": {
            "title": "Parse Android UI XML",
            "readOnlyHint": True,
            "destructiveHint": False,
            "idempotentHint": True,
            "openWorldHint": False,
        },
    },
]

TOOL_HANDLERS: Dict[str, Callable[[Dict[str, Any]], Dict[str, Any]]] = {
    "geanz_bridge_status": _tool_bridge_status,
    "geanz_send_device_command": _tool_send_device_command,
    "geanz_memory_search": _tool_memory_search,
    "geanz_memory_extract_facts": _tool_memory_extract_facts,
    "geanz_security_check_url": _tool_security_check_url,
    "geanz_security_redact": _tool_security_redact,
    "geanz_parse_ui_tree": _tool_parse_ui_tree,
}


def handle_jsonrpc(req: Dict[str, Any]) -> Optional[Dict[str, Any]]:
    req_id = req.get("id")
    method = req.get("method")
    params = req.get("params") or {}

    if not isinstance(method, str) or not method:
        return {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32600, "message": "Invalid Request"}}

    # Notifications (no id) must not emit responses in JSON-RPC 2.0
    if req_id is None and method.startswith("notifications/"):
        return None

    if method == "initialize":
        client_ver = str(params.get("protocolVersion") or PROTOCOL_VERSION)
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {
                "protocolVersion": client_ver if client_ver.startswith("202") else PROTOCOL_VERSION,
                "capabilities": {"tools": {"listChanged": False}},
                "serverInfo": SERVER_INFO,
            },
        }

    if method == "ping":
        return {"jsonrpc": "2.0", "id": req_id, "result": {}}

    if method == "tools/list":
        return {"jsonrpc": "2.0", "id": req_id, "result": {"tools": TOOLS}}

    if method == "tools/call":
        name = params.get("name")
        args = params.get("arguments") or {}
        if not isinstance(name, str) or name not in TOOL_HANDLERS:
            return {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32602, "message": f"Unknown tool: {name}"}}
        if not isinstance(args, dict):
            return {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32602, "message": "Tool arguments must be an object."}}
        try:
            res = TOOL_HANDLERS[name](args)
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {
                    "content": [{"type": "text", "text": json.dumps(res, ensure_ascii=False)}],
                    "isError": False,
                },
            }
        except Exception as exc:
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {
                    "content": [{"type": "text", "text": f"Error: {exc}"}],
                    "isError": True,
                },
            }

    return {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": f"Method not found: {method}"}}


def _write_message(out, payload: Dict[str, Any], framed: bool) -> None:
    raw = json.dumps(payload, ensure_ascii=False)
    if framed:
        body = raw.encode("utf-8")
        out.buffer.write(f"Content-Length: {len(body)}\r\n\r\n".encode("ascii") + body)
        out.buffer.flush()
    else:
        out.write(raw + "\n")
        out.flush()


def serve_stdio(stdin=None, stdout=None) -> None:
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
            resp = {"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": f"Parse error: {exc}"}}

        if resp is not None:
            _write_message(out_stream, resp, framed=framed)


if __name__ == "__main__":
    serve_stdio()
