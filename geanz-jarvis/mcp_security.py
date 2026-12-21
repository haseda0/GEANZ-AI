"""Security, cryptographic TLS pinning, sanitization, rate limiting, and Dual-Engine fallbacks for GEANZ MCP."""

from __future__ import annotations

import hashlib
import hmac
import html
import ipaddress
import os
import re
import socket
import ssl
import threading
import time
from collections import deque
from dataclasses import dataclass
from typing import Any, Deque, Dict, Iterable, Iterator, List, Optional, Tuple
from urllib.parse import urlparse

import httpcore
import httpx
from cryptography import x509
from cryptography.hazmat.primitives import serialization

_TOKEN_PREFIXES = (
    "AIza",
    "AQ.",
    "sk-proj-",
    "sk-ant-",
    "sk-",
    "gsk_",
    "xoxb-",
    "xoxp-",
    "github_pat_",
    "ghp_",
    "gho_",
    "glpat-",
    "AKIA",
    "ASIA",
)

_TOKEN_RE = re.compile(
    r"(?<![A-Za-z0-9_])("
    + "|".join(re.escape(p) for p in _TOKEN_PREFIXES)
    + r")[A-Za-z0-9._-]{8,}"
)
_JWT_RE = re.compile(r"\beyJ[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}(?:\.[A-Za-z0-9_-]{3,})?\b")
_BEARER_RE = re.compile(r"(?i)\b(bearer)\s+([A-Za-z0-9._~+/=-]{6,})")
_HEADER_PIN_RE = re.compile(r"(?i)\b(x-geanz-pin\s*[:=]\s*)([^\s,;\"']+)")
_URL_USERINFO_RE = re.compile(r"(https?://)([^/\s:@?#]+):([^/\s@?#]+)@", re.I)
_SENSITIVE_KW = (
    "otp",
    "verification code",
    "kode verifikasi",
    "kode masuk",
    "one-time",
    "passcode",
    "pin ",
    "pin:",
    "pin=",
    "cvv",
    "cvc",
    "password",
    "kata sandi",
    "secret",
    "bearer ",
)
_SHORT_DIGITS_RE = re.compile(r"(?<!\d)(\d{4,8})(?!\d)")


def normalize_pin_set(raw_pin: str) -> List[str]:
    """Parses comma-separated SHA-256 hex pins (with optional `sha256:`/`sha256/` prefixes)."""
    pins: List[str] = []
    for part in (raw_pin or "").split(","):
        cleaned = part.strip().lower()
        for pfx in ("sha256:", "sha256/"):
            if cleaned.startswith(pfx):
                cleaned = cleaned[len(pfx) :]
                break
        hex_only = "".join(ch for ch in cleaned if ch in "0123456789abcdef")
        if len(hex_only) == 64 and hex_only not in pins:
            pins.append(hex_only)
    return pins


def strip_url_credentials(url: str) -> str:
    """Removes embedded `user:pass@` from URL strings before returning logs or statuses."""
    return _URL_USERINFO_RE.sub(r"\1[CREDENTIAL_DISENSOR]@", url or "")


def redact_text_strict(text: str, rust_mod: Any = None) -> str:
    """Redacts API keys, JWTs, Bearer/PIN headers, URL credentials, and contextual OTP/PIN codes."""
    raw = str(text or "")
    if not raw:
        return ""
    if rust_mod is not None:
        try:
            raw = str(rust_mod.redact_secrets(raw))
        except Exception:
            pass

    raw = strip_url_credentials(raw)
    raw = _JWT_RE.sub("[JWT_DISENSOR]", raw)
    raw = _BEARER_RE.sub(lambda m: f"{m.group(1)} [TOKEN_DISENSOR]", raw)
    raw = _HEADER_PIN_RE.sub(lambda m: f"{m.group(1)}[PIN_DISENSOR]", raw)
    raw = _TOKEN_RE.sub(lambda m: f"{m.group(1)}[KEY_DISENSOR]", raw)

    out_lines: List[str] = []
    for line in raw.splitlines():
        low = line.lower()
        if any(kw in low for kw in _SENSITIVE_KW):
            line = _SHORT_DIGITS_RE.sub("[OTP_DISENSOR]", line)
        out_lines.append(line)
    return "\n".join(out_lines)


def sanitize_payload(value: Any, rust_mod: Any = None) -> Any:
    """Recursively applies secret redaction across strings, lists, and dictionaries."""
    if isinstance(value, str):
        return redact_text_strict(value, rust_mod=rust_mod)
    if isinstance(value, list):
        return [sanitize_payload(item, rust_mod=rust_mod) for item in value]
    if isinstance(value, tuple):
        return [sanitize_payload(item, rust_mod=rust_mod) for item in value]
    if isinstance(value, dict):
        return {k: sanitize_payload(v, rust_mod=rust_mod) for k, v in value.items()}
    return value


def format_safe_error(exc: Exception, rust_mod: Any = None) -> str:
    """Formats an exception message safely without leaking tokens, PINs, or URL passwords."""
    msg = redact_text_strict(str(exc) or type(exc).__name__, rust_mod=rust_mod)
    return f"Error: {msg[:360]}"


def contains_secret_like_token(text: str) -> bool:
    """Returns True if text contains secret markers, tokens, PINs, or long numeric secrets."""
    s = (text or "").strip()
    if not s:
        return False
    low = s.lower()
    if _JWT_RE.search(s) or _TOKEN_RE.search(s) or _URL_USERINFO_RE.search(s):
        return True
    if any(
        kw in low
        for kw in ("otp", "token", "secret", "password", "kata sandi", "apikey", "api_key", "bearer ", "pin:", "pin ")
    ):
        return True
    digit_count = sum(1 for ch in s if ch.isdigit())
    return digit_count >= 5


def _is_disallowed_public_ip(ip: ipaddress._BaseAddress) -> bool:
    if isinstance(ip, ipaddress.IPv6Address):
        if ip.ipv4_mapped is not None:
            return _is_disallowed_public_ip(ip.ipv4_mapped)
        return (
            ip.is_loopback
            or ip.is_unspecified
            or ip.is_multicast
            or ip.is_private
            or ip.is_link_local
            or ip.is_reserved
        )
    # IPv4 explicit checks (including CGNAT 100.64.0.0/10 and 0.0.0.0/8)
    octets = ip.packed
    is_cgnat = octets[0] == 100 and 64 <= octets[1] <= 127
    is_this_net = octets[0] == 0
    return (
        ip.is_loopback
        or ip.is_private
        or ip.is_link_local
        or ip.is_multicast
        or ip.is_reserved
        or ip.is_unspecified
        or is_cgnat
        or is_this_net
    )


def validate_public_https_url_safe(raw: str, rust_mod: Any = None) -> Tuple[bool, str]:
    """Dual-engine SSRF guard: uses Rust geanz_core fast-path plus strict Pure-Python validation."""
    trimmed = (raw or "").strip()
    if not trimmed.lower().startswith("https://"):
        return False, "Hanya URL HTTPS publik yang diizinkan."

    parsed = urlparse(trimmed)
    if "@" in parsed.netloc or not parsed.hostname:
        return False, "Host URL tidak valid atau mengandung userinfo."

    host = parsed.hostname.strip().lower().rstrip(".")
    if host == "localhost" or host.endswith((".local", ".internal", ".localhost")):
        return False, "Host lokal/internal tidak diizinkan untuk endpoint HTTPS publik."

    try:
        ip_obj = ipaddress.ip_address(host)
        if _is_disallowed_public_ip(ip_obj):
            return False, "Alamat IP privat/loopback/link-local/CGNAT diblokir."
    except ValueError:
        pass

    if rust_mod is not None:
        try:
            allowed, detail = rust_mod.validate_https_url(trimmed)
            if not allowed:
                return False, str(detail)
        except Exception:
            pass

    return True, trimmed


@dataclass(frozen=True)
class BridgeTarget:
    base_url: str
    is_loopback: bool
    uses_https: bool
    pin: str
    tls_pins: Tuple[str, ...]
    verify_system_ca: bool


def validate_bridge_target(
    raw_url: str,
    bridge_pin: str = "",
    raw_tls_pin: str = "",
    trust_system_ca: bool = False,
) -> BridgeTarget:
    """Validates GEANZ bridge URL & transport policy fail-closed before opening any network socket."""
    candidate = (raw_url or "http://127.0.0.1:8787").strip().rstrip("/")
    parsed = urlparse(candidate)
    scheme = (parsed.scheme or "").lower()
    if scheme not in ("http", "https") or not parsed.hostname:
        raise ValueError("GEANZ_BRIDGE_URL harus berupa URL http:// atau https:// yang valid.")
    if "@" in parsed.netloc or parsed.username is not None or parsed.password is not None:
        raise ValueError("GEANZ_BRIDGE_URL tidak boleh mengandung kredensial userinfo.")

    host = parsed.hostname.strip().lower()
    is_loopback = host in ("localhost", "127.0.0.1", "::1")
    if not is_loopback and scheme != "https":
        raise ValueError("Bridge non-loopback wajib memakai HTTPS (plaintext HTTP dilarang).")

    pins = tuple(normalize_pin_set(raw_tls_pin))
    if raw_tls_pin.strip() and not pins:
        raise ValueError("GEANZ_BRIDGE_TLS_PIN tidak valid (harus 64 karakter hex SHA-256).")

    if not is_loopback and not pins and not trust_system_ca:
        raise ValueError(
            "Bridge HTTPS non-loopback wajib menyertakan GEANZ_BRIDGE_TLS_PIN (fail-closed)."
        )
    if pins and scheme != "https":
        raise ValueError("GEANZ_BRIDGE_TLS_PIN membutuhkan GEANZ_BRIDGE_URL bertipe https://.")

    clean_url = f"{scheme}://{parsed.netloc}{parsed.path}".rstrip("/")
    return BridgeTarget(
        base_url=clean_url,
        is_loopback=is_loopback,
        uses_https=(scheme == "https"),
        pin=(bridge_pin or "").strip(),
        tls_pins=pins,
        verify_system_ca=trust_system_ca,
    )


def _extract_cert_and_spki_pins(cert_der: bytes) -> Tuple[str, str]:
    leaf_sha256 = hashlib.sha256(cert_der).hexdigest().lower()
    cert = x509.load_der_x509_certificate(cert_der)
    spki_der = cert.public_key().public_bytes(
        encoding=serialization.Encoding.DER,
        format=serialization.PublicFormat.SubjectPublicKeyInfo,
    )
    spki_sha256 = hashlib.sha256(spki_der).hexdigest().lower()
    return leaf_sha256, spki_sha256


def verify_der_cert_pins(cert_der: bytes, expected_pins: Iterable[str]) -> Tuple[bool, str]:
    """Constant-time verification of either leaf certificate SHA-256 or SPKI SHA-256."""
    pins = [p for p in expected_pins if len(p) == 64]
    if not pins:
        return False, "No valid SHA-256 pins configured."
    leaf_fp, spki_fp = _extract_cert_and_spki_pins(cert_der)
    for expected in pins:
        exp_b = expected.encode("ascii")
        if hmac.compare_digest(leaf_fp.encode("ascii"), exp_b) or hmac.compare_digest(
            spki_fp.encode("ascii"), exp_b
        ):
            return True, leaf_fp
    return False, leaf_fp


class _PinnedNetworkStream(httpcore.NetworkStream):
    """Wraps httpcore NetworkStream so TLS leaf/SPKI pinning executes on the single live socket."""

    def __init__(self, inner: httpcore.NetworkStream, expected_pins: Tuple[str, ...]) -> None:
        self._inner = inner
        self._expected_pins = expected_pins

    def read(self, max_bytes: int, timeout: float | None = None) -> bytes:
        return self._inner.read(max_bytes, timeout=timeout)

    def write(self, buffer: bytes, timeout: float | None = None) -> None:
        self._inner.write(buffer, timeout=timeout)

    def close(self) -> None:
        self._inner.close()

    def start_tls(
        self,
        ssl_context: ssl.SSLContext,
        server_hostname: str | None = None,
        timeout: float | None = None,
    ) -> httpcore.NetworkStream:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        tls_stream = self._inner.start_tls(ctx, server_hostname=server_hostname, timeout=timeout)
        try:
            ssl_obj = tls_stream.get_extra_info("ssl_object")
            cert_der = ssl_obj.getpeercert(True) if ssl_obj is not None else None
            if not cert_der:
                raise ssl.SSLCertVerificationError("Peer did not present a TLS certificate.")
            matched, got_leaf = verify_der_cert_pins(cert_der, self._expected_pins)
            if not matched:
                raise ssl.SSLCertVerificationError(
                    f"Bridge TLS leaf/SPKI SHA-256 mismatch (got leaf {got_leaf[:12]}...)"
                )
        except Exception:
            tls_stream.close()
            raise
        return tls_stream

    def get_extra_info(self, info: str) -> Any:
        return self._inner.get_extra_info(info)


class _PinnedSyncBackend(httpcore.SyncBackend):
    def __init__(self, expected_pins: Tuple[str, ...]) -> None:
        super().__init__()
        self._expected_pins = expected_pins

    def connect_tcp(
        self,
        host: str,
        port: int,
        timeout: float | None = None,
        local_address: str | None = None,
        socket_options: Iterable[Any] | None = None,
    ) -> httpcore.NetworkStream:
        raw_stream = super().connect_tcp(
            host=host,
            port=port,
            timeout=timeout,
            local_address=local_address,
            socket_options=socket_options,
        )
        return _PinnedNetworkStream(raw_stream, self._expected_pins)


class _PinnedResponseStream(httpx.SyncByteStream):
    """Adapts httpcore response stream into public httpx.SyncByteStream."""

    def __init__(self, inner_stream: Any) -> None:
        self._inner = inner_stream

    def __iter__(self) -> Iterator[bytes]:
        yield from self._inner

    def close(self) -> None:
        if hasattr(self._inner, "close"):
            self._inner.close()


class PinnedHttpsTransport(httpx.BaseTransport):
    """Single-connection HTTPS transport verifying leaf/SPKI SHA-256 before writing HTTP bytes."""

    def __init__(self, expected_pins: Tuple[str, ...]) -> None:
        self._pool = httpcore.ConnectionPool(
            network_backend=_PinnedSyncBackend(expected_pins),
            http1=True,
            http2=False,
        )

    def handle_request(self, request: httpx.Request) -> httpx.Response:
        req = httpcore.Request(
            method=request.method,
            url=httpcore.URL(
                scheme=request.url.raw_scheme,
                host=request.url.raw_host,
                port=request.url.port,
                target=request.url.raw_path,
            ),
            headers=request.headers.raw,
            content=request.stream,
            extensions=request.extensions,
        )
        resp = self._pool.handle_request(req)
        return httpx.Response(
            status_code=resp.status,
            headers=resp.headers,
            stream=_PinnedResponseStream(resp.stream),
            extensions=resp.extensions,
        )

    def close(self) -> None:
        self._pool.close()


def make_bridge_http_client(
    client_factory: Any,
    timeout_sec: float,
    target: BridgeTarget,
) -> Any:
    """Constructs httpx.Client with single-connection TLS pinning when pins are configured."""
    if target.tls_pins:
        transport = PinnedHttpsTransport(target.tls_pins)
        return client_factory(timeout=timeout_sec, transport=transport)
    return client_factory(timeout=timeout_sec, verify=True)


# --- Pure-Python Fallbacks matching Rust geanz_core security & memory rules ---


def _parse_xml_attributes(raw: str) -> Dict[str, str]:
    attrs: Dict[str, str] = {}
    n = len(raw)
    i = 0
    while i < n:
        while i < n and (raw[i].isspace() or raw[i] == "/"):
            i += 1
        if i >= n:
            break
        key_start = i
        while i < n and not raw[i].isspace() and raw[i] not in ("=", ">"):
            i += 1
        key = raw[key_start:i]
        while i < n and raw[i].isspace():
            i += 1
        if i >= n or raw[i] != "=":
            continue
        i += 1
        while i < n and raw[i].isspace():
            i += 1
        if i >= n:
            break
        q = raw[i]
        if q not in ('"', "'"):
            continue
        i += 1
        val_start = i
        while i < n and raw[i] != q:
            i += 1
        raw_val = raw[val_start:i]
        if i < n:
            i += 1
        clean_val = html.unescape(raw_val).replace("\n", " ").replace("\r", " ").strip()
        if key:
            attrs[key] = clean_val
    return attrs


def _parse_bounds(raw: str) -> Optional[Tuple[int, int, int, int]]:
    s = (raw or "").strip()
    if not s.startswith("[") or not s.endswith("]") or "][" not in s:
        return None
    p1, p2 = s[1:-1].split("][", 1)
    if "," not in p1 or "," not in p2:
        return None
    try:
        x1s, y1s = p1.split(",", 1)
        x2s, y2s = p2.split(",", 1)
        return int(x1s.strip()), int(y1s.strip()), int(x2s.strip()), int(y2s.strip())
    except ValueError:
        return None


def _truncate_ui_text(text: str, max_len: int = 64) -> str:
    if len(text) <= max_len:
        return text
    return text[: max(1, max_len - 1)] + "…"


def parse_ui_tree_and_find_python(
    xml: str, max_chars: int = 4000, query: str = ""
) -> Tuple[str, str, int, Optional[List[int]]]:
    """Pure-Python uiautomator XML parser matching Rust security.rs (password strip + literal `>`)."""
    if not xml.strip() or "<node" not in xml:
        return "", "", 0, None

    cap = max(800, min(32000, int(max_chars)))
    active_pkg = ""
    nodes: List[Dict[str, Any]] = []
    seen: set[str] = set()
    lines: List[str] = []
    total_len = 0
    pos = 0
    xml_len = len(xml)

    while pos < xml_len and len(nodes) < 160 and total_len < cap:
        rel = xml.find("<node", pos)
        if rel < 0:
            break
        node_start = rel + 5
        if node_start >= xml_len:
            break
        if not xml[node_start].isspace():
            pos = node_start
            continue

        cursor = node_start
        quote: Optional[str] = None
        tag_end: Optional[int] = None
        while cursor < xml_len:
            ch = xml[cursor]
            if quote is not None:
                if ch == quote:
                    quote = None
            elif ch in ('"', "'"):
                quote = ch
            elif ch == ">":
                tag_end = cursor
                break
            cursor += 1
        if tag_end is None:
            break

        attrs_raw = xml[node_start:tag_end]
        pos = tag_end + 1
        attrs = _parse_xml_attributes(attrs_raw)
        text = attrs.get("text", "")
        desc = attrs.get("content-desc", "")
        cls = attrs.get("class") or "View"
        pkg = attrs.get("package", "")
        bounds = attrs.get("bounds", "")

        def _is_true(name: str) -> bool:
            return attrs.get(name, "").lower() == "true"

        if not active_pkg and pkg and pkg != "com.android.systemui":
            active_pkg = pkg
        if _is_true("password"):
            continue

        parsed_b = _parse_bounds(bounds)
        if parsed_b is None:
            continue
        x1, y1, x2, y2 = parsed_b
        if (x2 - x1) <= 6 or (y2 - y1) <= 6 or x2 <= 0 or y2 <= 0:
            continue

        clickable = _is_true("clickable")
        editable = _is_true("editable")
        checkable = _is_true("checkable")
        scrollable = _is_true("scrollable")
        checked = _is_true("checked")
        if not clickable and not editable and not checkable and not text and not desc:
            continue

        cx = (x1 + x2) // 2
        cy = (y1 + y2) // 2
        short_cls = cls.rsplit(".", 1)[-1] or cls
        dedup_key = f"{short_cls}|{text}|{desc}|{cx},{cy}"
        if dedup_key in seen:
            continue
        seen.add(dedup_key)
        if len(nodes) >= 115:
            break

        if not lines and active_pkg:
            hdr = f"Pkg={active_pkg}\n"
            lines.append(hdr)
            total_len += len(hdr)

        node_idx = len(nodes) + 1
        parts = [f"[{node_idx}] <{short_cls}>"]
        if text:
            parts.append(f'text="{_truncate_ui_text(text, 64)}"')
        if desc and desc != text:
            parts.append(f'desc="{_truncate_ui_text(desc, 64)}"')
        if editable:
            parts.append("editable")
        if clickable:
            parts.append("click")
        if scrollable:
            parts.append("scroll")
        if checked:
            parts.append("checked")
        parts.append(f"@({cx},{cy})")
        line = " ".join(parts) + "\n"
        lines.append(line)
        total_len += len(line)

        nodes.append(
            {
                "text": text,
                "desc": desc,
                "clickable": clickable,
                "editable": editable,
                "cx": cx,
                "cy": cy,
            }
        )

    matched_center: Optional[List[int]] = None
    needle = (query or "").strip().lower()
    if needle and nodes:
        best_tier = -1
        for node in nodes:
            t = node["text"].lower()
            d = node["desc"].lower()
            exact = t == needle or d == needle
            partial = not exact and (needle in t or needle in d)
            if not exact and not partial:
                continue
            tier = (2 if exact else 1) + (2 if (node["clickable"] or node["editable"]) else 0)
            if tier > best_tier:
                best_tier = tier
                matched_center = [node["cx"], node["cy"]]
                if tier == 4:
                    break

    return active_pkg, "".join(lines).strip(), len(nodes), matched_center


_FACT_STOP_MARKERS = re.compile(r"(?:,|\.|\bdong\b|\bya\b|\bloh\b|\bdan\b|\band\b|\bbut\b)", re.I)
_FACT_PROFANITY_RE = re.compile(
    r"\b(?:bangsat+|anjing+|babi|tolol|bego|goblok|kontol|memek|bajingan|jancuk|asu)\b",
    re.I,
)


def _clean_fact_tail(raw: str) -> str:
    head = _FACT_STOP_MARKERS.split(raw.strip(), maxsplit=1)[0].strip()
    head = _FACT_PROFANITY_RE.sub("", head).strip(" .,:;!?\"'")
    return " ".join(head.split())


def extract_user_facts_python(prompt: str) -> List[Dict[str, Any]]:
    """Pure-Python deterministic fact extractor matching Rust memory.rs with secret filtering."""
    trimmed = (prompt or "").strip()
    if not trimmed or len(trimmed) > 400 or "?" in trimmed or trimmed.startswith("["):
        return []
    low = trimmed.lower()
    if any(
        low.startswith(q)
        for q in (
            "siapa namaku",
            "siapa nama aku",
            "siapa nama saya",
            "siapa aku",
            "apa nama",
            "ingat namaku",
            "kamu ingat namaku",
        )
    ):
        return []

    out: List[Dict[str, Any]] = []
    name_triggers = (
        "nama lengkapku ",
        "namaku adalah ",
        "nama aku adalah ",
        "nama saya adalah ",
        "namaku ",
        "nama aku ",
        "nama saya ",
        "panggil aku ",
        "panggil saya ",
        "sebut aku ",
        "call me ",
        "my name is ",
        "kenalin aku ",
        "kenalin saya ",
    )
    for pat in name_triggers:
        pos = low.find(pat)
        if pos >= 0:
            after = _clean_fact_tail(trimmed[pos + len(pat) :])
            if (
                after
                and len(after) <= 36
                and len(after.split()) <= 4
                and not contains_secret_like_token(after)
                and after.lower() not in ("apa", "siapa", "gimana", "tidak", "bukan")
            ):
                out.append(
                    {
                        "key": "user_name",
                        "value": after,
                        "importance": 3,
                        "summary": f"Nama/panggilan user adalah {after}",
                    }
                )
                break

    pref_triggers = (
        ("game favoritku ", "favorite_game", "Game favorit user"),
        ("favorite game is ", "favorite_game", "User favorite game"),
        ("suka main ", "favorite_game", "User suka main"),
        ("hero favoritku ", "favorite_hero", "Hero favorit MLBB user"),
        ("hero andalanku ", "favorite_hero", "Hero andalan MLBB user"),
        ("hobiku ", "hobby", "Hobi user"),
        ("my hobby is ", "hobby", "User hobby"),
        ("pekerjaanku ", "occupation", "Pekerjaan user"),
        ("my job is ", "occupation", "User occupation"),
        ("aku tinggal di ", "city", "Domisili user"),
        ("rumahku di ", "city", "Domisili user"),
        ("i live in ", "city", "User city"),
    )
    for pat, key, label in pref_triggers:
        pos = low.find(pat)
        if pos >= 0:
            after = _clean_fact_tail(trimmed[pos + len(pat) :])
            if 2 <= len(after) <= 48 and not contains_secret_like_token(after):
                out.append(
                    {
                        "key": key,
                        "value": after,
                        "importance": 2,
                        "summary": f"{label}: {after}",
                    }
                )
    return out


class SlidingWindowRateLimiter:
    """Thread-safe 60-second sliding-window per-tool limiter for abuse protection."""

    def __init__(self, window_sec: float = 60.0) -> None:
        self._window_sec = window_sec
        self._lock = threading.Lock()
        self._buckets: Dict[str, Deque[float]] = {}

    def reset(self) -> None:
        with self._lock:
            self._buckets.clear()

    def check_and_record(self, key: str, limit_per_window: int) -> Tuple[bool, int]:
        if limit_per_window <= 0:
            return True, 0
        now = time.monotonic()
        cutoff = now - self._window_sec
        with self._lock:
            q = self._buckets.setdefault(key, deque())
            while q and q[0] <= cutoff:
                q.popleft()
            if len(q) >= limit_per_window:
                retry = max(1, int(self._window_sec - (now - q[0])))
                return False, retry
            q.append(now)
            return True, 0


def verify_mcp_auth_token(params: Dict[str, Any] | None = None) -> None:
    """Enforces GEANZ_MCP_AUTH_TOKEN when configured using constant-time digest matching."""
    expected = os.environ.get("GEANZ_MCP_AUTH_TOKEN", "").strip()
    if not expected:
        return
    meta = (params or {}).get("_meta") if isinstance(params, dict) else None
    supplied = ""
    if isinstance(meta, dict):
        supplied = str(meta.get("auth_token") or "").strip()
    if not supplied:
        supplied = os.environ.get("GEANZ_MCP_CLIENT_TOKEN", "").strip()
    if not supplied or not hmac.compare_digest(expected.encode("utf-8"), supplied.encode("utf-8")):
        raise PermissionError("Unauthorized: missing or invalid MCP auth token.")
