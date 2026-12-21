# Security Policy

## Scope & Security Architecture

GEANZ is designed with defense-in-depth across Rust, Android, and Desktop Python:

- **Rust `geanz_core` Guardrails**: Host/IP SSRF blocking (private IPv4, loopback, link-local, CGNAT, metadata, IPv6-mapped), PIN verification rate limiting, OTP/key/JWT log redaction, XML UI-tree `password="true"` filtering, and PowerShell/Shell allowlisting.
- **MCP Server Hardening (`geanz_mcp.py` + `mcp_security.py`)**: Built on the official `mcp` Python SDK (`FastMCP` + boolean `ToolAnnotations`), Dual-Engine Pure-Python fallback parity (zero hard crash without Rust compilation), single-connection SHA-256 Leaf/SPKI TLS pinning (eliminating TOCTOU & plaintext non-loopback `http://`), recursive zero-leak memory/bridge/error sanitization, per-tool sliding-window rate limits, `GEANZ_MCP_READ_ONLY=1` write lock, and mandatory token auth in HTTP transport.
- **Android Hardening**: `usesCleartextTraffic="false"`, `Binder.getCallingUid()` enforcement in `GeanzShellService`, SPKI/Leaf SHA-256 TLS pinning (fail-closed for LAN bridge), and empty debug-only secrets in release builds.
- **Desktop Hardening**: Fail-closed empty default PIN (rejecting weak PINs like `1234`/`0000`), mandatory strong LAN PIN for non-loopback API access, local HUD token (`x-geanz-hud-token`), DNS/redirect SSRF validation, secret scrubbing prior to SQLite memory persistence, and WhatsApp self-chat sender validation.

## Privacy

See [`PRIVACY.md`](PRIVACY.md) for data storage, secret redaction guarantees, and third-party provider disclosures.

## Reporting a Vulnerability

Please **do not** open public GitHub issues containing active exploits, API keys, or private logs.
Contact **Haseda (@haseda0)** privately via GitHub Security Advisories or email `hasedageanz77@gmail.com`.
