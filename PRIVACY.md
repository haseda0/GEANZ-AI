# Privacy Policy — GEANZ-AI & GEANZ MCP Server

_Last updated: 2026-12-21_

GEANZ-AI (including the `geanz_mcp` Model Context Protocol server, Desktop Jarvis bridge, Android companion app, shared Rust `geanz_core` crate, and `geanz-overdrive`) follows a **local-first, privacy-by-design** architecture.

## 1. Data Controller & Contact
- **Publisher**: Haseda (`@haseda0`)
- **Repository**: [https://github.com/haseda0/GEANZ-AI](https://github.com/haseda0/GEANZ-AI)
- **Privacy & Security Inquiries**: `hasedageanz77@gmail.com`

## 2. Telemetry & Data Collection
- **No GEANZ Analytics or Cloud Tracking**: GEANZ-AI does **not** operate central analytics, advertising, or telemetry collection servers. We do not sell, rent, or monetize user data.
- **Local-Only Persistence**: Persistent memories, extracted user preferences, learned skills, and command logs are stored locally on your machine in SQLite (`geanz-jarvis/data/jarvis.db`, or `jarvis_test.db` during automated tests) and never uploaded automatically.

## 3. Data Handled by MCP Tools (`geanz_mcp`)
When an MCP client invokes GEANZ tools:
- **Security Tools (`geanz_security_check_url`, `geanz_security_redact`)**: Process inputs strictly in memory (Dual-Engine Rust `geanz_core` / Pure-Python guard) and never store URLs or text inputs.
- **UI Tree Parser (`geanz_parse_ui_tree`)**: Strips sensitive fields marked `password="true"` before constructing the compact UI tree and returns only layout metadata in memory.
- **Memory Tools (`geanz_memory_search`, `geanz_memory_extract_facts`)**:
  - Inputs and outputs pass through secret redaction (`redact_text_strict` + `geanz_core.redact_secrets`) so API keys (`AIza`, `sk-*`, `ghp_*`, `AQ.*`, `gsk_*`, etc.), JWTs, Bearer tokens, URL credentials (`user:pass@host`), and sensitive OTP/PIN codes are scrubbed prior to storage and response serialization.
  - Facts extracted with `contains_secret_like_token` matches are excluded before persistence.
  - Writes can be disabled completely via `GEANZ_MCP_READ_ONLY=1`.
- **Bridge Control (`geanz_bridge_status`, `geanz_send_device_command`)**:
  - Communicates only with the local or user-configured `GEANZ_BRIDGE_URL`.
  - Non-loopback bridges enforce HTTPS (`https://`) with fail-closed SHA-256 Leaf/SPKI certificate pinning (`GEANZ_BRIDGE_TLS_PIN`) inside the active TLS socket handshake before transmitting headers, and require `GEANZ_BRIDGE_PIN`.
  - Bridge replies and error messages are sanitized before returning to MCP clients.

## 4. Third-Party Services (Optional, User-Configured)
Certain Desktop/Android assistant features contact external APIs **only** when explicitly configured or triggered by the user:
- **LLM Providers** (when you configure your own API key in `geanz-jarvis/data/config.json`):
  - Google Gemini (`generativelanguage.googleapis.com`)
  - Groq / OpenAI-compatible endpoints (`api.groq.com`, `openrouter.ai`, `api.openai.com`)
  - Local Ollama (`http://localhost:11434`, remains on device)
- **Web / Search / Media Tools** (only upon explicit user command): DuckDuckGo search (`html.duckduckgo.com`), weather (`wttr.in`), Wikipedia (`id.wikipedia.org`), Google News (`news.google.com`), or browser automation targets checked against outbound SSRF allowlists (`validate_public_https_url_safe`).

These third-party providers process requests under their own respective privacy policies. GEANZ-AI applies outbound URL validation (blocking loopback, RFC 1918 private networks, CGNAT `100.64.0.0/10`, link-local/cloud metadata `169.254.169.254`, and IPv6-mapped IPv4 addresses) on public HTTPS fetches.

## 5. Retention, Deletion & Access Controls
- **Delete Stored Data**: Users have full local control and can delete individual memories via Desktop UI/API (`/api/memories/{id}`), delete local configuration (`geanz-jarvis/data/config.json`), or erase `geanz-jarvis/data/jarvis.db` directly at any time.
- **Access Isolation**:
  - `GEANZ_MCP_READ_ONLY=1` enforces strict read-only tool execution.
  - `GEANZ_MCP_AUTH_TOKEN` enables bearer/token authentication (mandatory when running `--transport streamable-http`).
  - Per-tool sliding-window rate limiting (`GEANZ_MCP_READ_RPM`, `GEANZ_MCP_WRITE_RPM`) prevents automated runaway loops.
- **Sensitive Runtime Files Ignored**: Credentials, databases, `.venv`, and local keys are excluded from version control via `.gitignore`.
