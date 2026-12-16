# Security Policy

## Scope & Security Architecture

GEANZ is designed with defense-in-depth across Rust, Android, and Desktop Python:

- **Rust `geanz_core` Guardrails**: Host/IP SSRF blocking (private IPv4, loopback, link-local, metadata, IPv6-mapped), PIN verification rate limiting, OTP/key log redaction, XML UI-tree `password="true"` filtering, and PowerShell/Shell allowlisting.
- **Android Hardening**: `usesCleartextTraffic="false"`, `Binder.getCallingUid()` enforcement in `GeanzShellService`, SPKI/Leaf SHA-256 TLS pinning (fail-closed for LAN bridge), and empty debug-only secrets in release builds.
- **Desktop Hardening**: Mandatory LAN PIN for non-loopback API access, local HUD token (`x-geanz-hud-token`), DNS/redirect SSRF validation, and WhatsApp self-chat sender validation.

## Reporting a Vulnerability

Please **do not** open public GitHub issues containing active exploits, API keys, or private logs.
Contact **Haseda (@haseda0)** privately via GitHub Security Advisories or email `hasedageanz77@gmail.com`.
