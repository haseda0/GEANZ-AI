<div align="center">

<img src="assets/geanz-hero-banner.png" alt="GEANZ Ecosystem Hero Banner — Designed & Engineered by Haseda (@haseda0)" width="100%" />

<br />

[![Author](https://img.shields.io/badge/Crafted%20By-Haseda%20(@haseda0)-E5B96F?style=flat-square&logo=github&logoColor=090B10)](https://github.com/haseda0)
[![Release APK](https://img.shields.io/github/v/release/haseda0/GEANZ-AI?style=flat-square&label=Release&color=22C55E)](https://github.com/haseda0/GEANZ-AI/releases/latest)
[![CI](https://img.shields.io/github/actions/workflow/status/haseda0/GEANZ-AI/ci.yml?branch=main&style=flat-square&label=CI)](https://github.com/haseda0/GEANZ-AI/actions)
[![Tests](https://img.shields.io/badge/Tests-182%20Passing-22C55E?style=flat-square)](BENCHMARKS.md)
[![Eval](https://img.shields.io/badge/Security%20Eval-20%2F20%20(100%25)-38BDF8?style=flat-square)](BENCHMARKS.md)
[![Rust Core](https://img.shields.io/badge/Core-Rust%20JNI%20%2B%20PyO3-EA580C?style=flat-square&logo=rust&logoColor=white)](geanz-core/)
[![MCP Server](https://img.shields.io/badge/MCP-7%20Tools%20%C2%B7%202%20Resources%20%C2%B7%202%20Prompts-6366F1?style=flat-square)](geanz-jarvis/geanz_mcp.py)
[![License: MIT](https://img.shields.io/badge/License-MIT-94A3B8?style=flat-square)](LICENSE)

[![M8ven Score](https://m8ven.ai/badge/mcp/haseda0/geanz-ai)](https://m8ven.ai/mcp/haseda0/geanz-ai?s=readme)
[![GEANZ-AI MCP server – quality and maintenance score on Glama](https://glama.ai/mcp/servers/haseda0/GEANZ-AI/badges/score.svg)](https://glama.ai/mcp/servers/haseda0/GEANZ-AI)
[![Indexed on TensorBlock MCP Index](https://mcp-index.tensorblock.co/v1/servers/github-haseda0-geanz-ai-3825e529/badge.svg)](https://www.tensorblock.co/mcp/servers/github-haseda0-geanz-ai-3825e529)
[![GEANZ-AI MCP on mcprush](https://mcprush.com/badge/geanz-ai-mcp/score.svg)](https://mcprush.com/to/geanz-ai-mcp?ref=badge)
[![MCP Badge](https://lobehub.com/badge/mcp/haseda0-geanz-ai)](https://lobehub.com/mcp/haseda0-geanz-ai)

<p>
  <strong>Stop tethering Android agents over laggy USB ADB or exposing local MCP tools to SSRF and token leaks.</strong><br />
  Run autonomous UI automation directly on-device and connect coding assistants to a Rust/Python FastMCP bridge with <code>0.455 µs</code> SSRF checks, secret redaction, SQLite FTS5 memory, and single-socket SPKI TLS pinning.
</p>

<p>
  <a href="README.id.md">🇮🇩 Baca dalam Bahasa Indonesia</a> ·
  <a href="#try-the-mcp-server-in-10-seconds">⚡ 10-Second MCP Try</a> ·
  <a href="#how-geanz-compares">⚖️ Comparison</a> ·
  <a href="#live-showcase">📱 Showcase</a> ·
  <a href="BENCHMARKS.md">📊 Benchmarks (182 Tests + 20 Evals)</a> ·
  <a href="#quick-start">🚀 Quick Start</a>
</p>

</div>

---

## Try the MCP Server in 10 Seconds

Works out-of-the-box with Claude Code, Cursor, Codex, and Antigravity (`Pure-Python` parity fallback included when Rust isn't compiled locally; `geanz_core` PyO3 acceleration attaches automatically when built):

```bash
uvx --from git+https://github.com/haseda0/GEANZ-AI geanz-mcp
```

> **Verified Directory Standings (`v7.4.1`):** Official MCP Registry [`io.github.haseda0/geanz-ai`](https://registry.modelcontextprotocol.io/v0.1/servers?search=haseda0) · LobeHub [`100/100 Grade A PREMIUM`](https://lobehub.com/mcp/haseda0-geanz-ai) (`7` tools, `2` resources, `2` prompts) · MCPRush [`Grade A · 93/100`](https://mcprush.com/haseda0/geanz-ai-mcp) (`100` threat score) · Glama [`TDQS 4.5/5.0`](https://glama.ai/mcp/servers/haseda0/GEANZ-AI)

<div align="center">

### Real Physical Phone Run (`RMX3661` · `EN/ID` Toggle, Persistent Identity, Telemetry & Autonomous App Control)

<img src="assets/geanz-real-device-demo.gif" alt="GEANZ Real Physical Android Device Demo (RMX3661)" width="88%" />

</div>

---

## How GEANZ Compares

| Bottleneck | Typical USB ADB / Naive MCP Wrapper | GEANZ (`geanz_core` Rust + Python/Android) |
| :--- | :--- | :--- |
| **UI Tree Capture** | `adb shell uiautomator dump` stalls `1–3 s` per turn over USB/TCP | On-device Rust Accessibility parser finishes 100 nodes in **`1.24 ms`** and drops `password="true"` locally |
| **Screen Vision Cost** | Streams heavy full-res PNG/JPEG screenshots on every tap | Uses Accessibility coordinates first; triggers raw 96×54 `MediaProjection` **`dHash64` (`0.176 µs`)** only on canvas/games |
| **SSRF & Secret Leaks** | Passes internal LAN/metadata URLs (`169.254.169.254`) or logs OTPs/JWTs | **`0.455 µs`** SSRF guard (RFC1918, CGNAT, IPv6-mapped) + **`10.17 µs`** secret/OTP redactor before FTS5 or replies |
| **Hotspot TLS Pinning** | Breaks on LAN IP rotation or opens a separate unpinned probe socket | `PinnedHttpsTransport` checks **Leaf & SPKI SHA-256** inside `httpcore`'s active TLS handshake |
| **Zero-Compile Setup** | Crashes when Cargo/Rust or NDK is missing locally | **`uvx`** boots via Pure-Python parity fallbacks (`42` Python/MCP tests passing) |

---

## Why GEANZ

Most open-source phone automation agents tether over USB/Wi-Fi ADB and stream full-resolution screenshots on every step.

**GEANZ** executes **on-device** on Android while optionally pairing with your PC over **HTTPS + SPKI/Leaf SHA-256 certificate pinning**:

- **Zero-Tether On-Device Execution**: Runs Android UI automation via **AccessibilityService** + **Shizuku UserService** (`shell` UID privilege) with a `Binder.getCallingUid()` guard.
- **UI-Tree-First + Hardware Turbo Vision**: Reads structured UI trees first (`password="true"` nodes stripped automatically), skips heavy screenshot uploads when Accessibility coordinates already exist, and supports an optional **288–640px `MediaProjection` capture pipeline** for low-RAM game vision.
- **Shared Rust Core (`geanz_core` → JNI & PyO3)**:
  - **Vision**: 64-bit `dHash` frame-change detection, zero-JPEG ARGB grid downsampling, MOBA (`Lobby` / `MatchFound` / `InMatch`) & FPS enemy/obstacle radar, and multi-touch Bezier swipe interpolation.
  - **Memory**: `0ms` deterministic identity/preference extraction (no LLM wait), **BM25** lesson ranking, Reflexion confidence decay, and parameterized macro slot generalization.
  - **Security**: Host/IP SSRF blocking (private IPv4, loopback, link-local, metadata, IPv6-mapped), PIN lockout rate-limiter, secret/OTP redaction, hardened XML parser, and strict shell/PowerShell allowlists.
- **Instant Background Messaging**: Replies directly to incoming WhatsApp/chat notifications via Android `RemoteInput` (`reply_notification` / `smart_reply_chat`) without launching the target app UI, and resolves contacts via `ContactsContract` when opening direct chats.
- **True Multi-Turn Persistent Memory**: Combines SQLite `user_profile` facts + `memories_fts` full-text search + multi-turn LLM payloads (`contents[]` / `messages[]`) + Android ↔ Desktop `/api/profile` sync.
- **Global Bilingual UI (`EN / ID`) + MCP Server**: Both Android WebView and Desktop Studio auto-detect device/browser language with a 1-tap `EN / ID` header switch, and [`geanz_mcp.py`](geanz-jarvis/geanz_mcp.py) exposes 7 Rust-backed tools (`geanz_*`), 2 read-only resources, and 2 workflow prompts over stdio or bearer-auth `streamable-http`.

---

## Live Showcase

> [!NOTE]
> Privacy-safe production UI overviews of **Android (`Obsidian Pro`)**, **Desktop (`GEANZ Studio`)**, and **Windows Overdrive** (real uncut hardware video shown above).

<div align="center">

### Interactive Workflow Demo (0ms Memory → Background `RemoteInput` → Shizuku → Turbo Vision)

<img src="assets/geanz-demo.gif" alt="GEANZ Live Demo — 0ms Memory, RemoteInput Fast-Path, Shizuku Shell & Rust Game Vision" width="100%" />

<br /><br />

### Dual-Cockpit Architecture Overview (Android & Desktop Neural Bridge + MCP)

<img src="assets/geanz-showcase.png" alt="GEANZ Android App & Desktop Neural Studio UI Showcase" width="100%" />

<br /><br />

### Windows Auto-Pilot Governor (`geanz-overdrive` v1.5 · 1.2 MB Rust Engine + Auto 768p / AMD FSR)

<img src="assets/geanz-overdrive-hud.png" alt="GEANZ Overdrive v1.5 Native Windows Performance Governor HUD" width="90%" />

</div>

---

## Benchmarks & Verification

Verified across **182 automated tests (`87` Android + `42` Python/MCP + `22` Rust Core/JNI + `31` Windows Overdrive)** and a **20/20 (`100%`) deterministic security & logic eval suite** — zero failing or skipped checks. See full reproducible hardware results in [`BENCHMARKS.md`](BENCHMARKS.md):

| Operation (`geanz_core --release`) | Avg Latency | Throughput |
| :--- | :---: | :---: |
| `security_ssrf_url_guard` (loopback, LAN, metadata, IPv6-mapped) | **0.455 µs** | 2,198,285 ops/s |
| `vision_dhash64_96x54` (64-bit frame-diff hash) | **0.176 µs** | 5,695,734 ops/s |
| `memory_extract_profile_facts` (0ms zero-LLM identity extractor) | **10.325 µs** | 96,853 ops/s |
| `security_redact_secrets` (OTP + API key scrubbing) | **10.166 µs** | 98,369 ops/s |
| `vision_moba_frame_classifier_96x54` (MOBA combat & cooldown radar) | **78.039 µs** | 12,814 ops/s |
| `memory_bm25_rank_200_lessons` (BM25 + Reflexion decay) | **951.500 µs** | 1,051 ops/s |
| `security_parse_ui_xml_100_nodes` (`password="true"` strip + `>` XML) | **1,243.361 µs** | 804 ops/s |

---

## Architecture

```mermaid
flowchart LR
    U["User Voice / Text / HUD"] --> R["4-Tier Intent Router"]
    R -->|"Tier 0: Clock / Deep Clean"| D["Direct Device Actions"]
    R -->|"Tier 1: RemoteInput / Apps"| N["Background Notif & Intents"]
    R -->|"Tier 2: Rich UI Tree"| A["Accessibility & Shizuku Loop"]
    R -->|"Tier 3: Game / Canvas"| V["MediaProjection + Rust JNI Vision"]
    A & V --> M["SQLite FTS5 + User Profile + Multi-Turn LLM"]
    D & N & A --> S["geanz_core (Rust Security & Memory)"]
    M <-->|"HTTPS + SPKI Pinning (/api/profile, /api/command)"| PC["Desktop FastAPI + PyO3 + PySide6 HUD"]
```

---

## Monorepo Layout

| Module | Stack | Purpose |
| :--- | :--- | :--- |
| [`geanz-core/`](geanz-core/) | **Rust** (`geanz_core`, `geanz_jni`, `geanz_py`) | Shared security policies, XML UI parser, BM25 memory, `extract_user_profile_facts`, `dHash`, MOBA/FPS radar, Bezier swipes |
| [`geanz-jarvis-android/`](geanz-jarvis-android/) | **Java / Android SDK 35** + JNI | On-device agent service, Shizuku shell bridge, `MediaProjection` Turbo Vision, Accessibility automation, Neural TTS, Web HUD |
| [`geanz-jarvis/`](geanz-jarvis/) | **Python / FastAPI / PySide6** + PyO3 | Desktop command server, floating HUD orb, Edge/Kokoro/Piper voice, FTS5 + semantic vector memory, WhatsApp Web self-chat bridge |
| [`geanz-overdrive/`](geanz-overdrive/) | **Rust (`windows` Win32 + `NtDll`)** | Standalone ~1.2 MB Windows Auto-Pilot governor, Core-1 browser/bloat isolation, 6 GB Flex-Mode RAM shield, Auto 768p & AMD FSR cockpit ([dedicated repo](https://github.com/haseda0/GEANZ-Overdrive)) |

---

## Quick Start

### 1. Rust Native Core (Optional — prebuilt Android `.so` libs included)

```bash
# Run Rust tests & strict Clippy lints
cargo test --manifest-path geanz-core/Cargo.toml --workspace
cargo clippy --manifest-path geanz-core/Cargo.toml --workspace -- -D warnings

# Optional: Rebuild Android JNI binaries (requires Android NDK + cargo-ndk)
cd geanz-core && cargo ndk -t arm64-v8a -t armeabi-v7a -o ../geanz-jarvis-android/app/src/main/jniLibs build --release -p geanz_jni
```

### 2. Android App (`geanz-jarvis-android/`)

```bash
cp geanz-jarvis-android/secrets.properties.example geanz-jarvis-android/secrets.properties
# Configure API keys inside app Settings UI (release builds strip BuildConfig secrets automatically)

./geanz-jarvis-android/gradlew --project-dir geanz-jarvis-android testDebugUnitTest assembleDebug lintDebug
```

Enable **Accessibility Service**, **Notification Access**, and (optionally) **Shizuku** inside **Settings → Full Control** in the app, plus **Turbo Vision Game** for low-RAM game capture.

### 3. Desktop Neural Bridge (`geanz-jarvis/`)

```bash
cd geanz-jarvis
python -m venv .venv
.venv\Scripts\activate
pip install -r requirements.txt -r requirements-hud.txt
mkdir data
copy config.example.json data\config.json

# Launch Desktop Server + LAN HTTPS Bridge (auto-generates ECDSA cert + SPKI pin)
python run.py --lan
```

### 4. MCP Server (for Claude Code / Cursor / Antigravity)

Try instantly in one line (Dual-Engine Rust/Python security parity — runs immediately without compiling Rust first):

```bash
uvx --from git+https://github.com/haseda0/GEANZ-AI geanz-mcp
```

Or install locally via `pip install .` (`geanz-mcp` CLI) / [`geanz-jarvis/geanz_mcp.py`](geanz-jarvis/geanz_mcp.py) inside any MCP-compatible AI IDE:

```json
{
  "mcpServers": {
    "geanz": {
      "command": "geanz-mcp",
      "env": {
        "GEANZ_BRIDGE_URL": "http://127.0.0.1:8787"
      }
    }
  }
}
```

Optional security flags: `GEANZ_MCP_READ_ONLY=1` (read-only lock), `GEANZ_MCP_AUTH_TOKEN=...` (required in `--transport streamable-http`), `GEANZ_BRIDGE_URL=...` (optional, defaults to `http://127.0.0.1:8787`), and `GEANZ_BRIDGE_TLS_PIN=sha256:...` (mandatory fail-closed Leaf/SPKI pin for LAN `https://` bridges).

Available tools (`7`): `geanz_bridge_status`, `geanz_send_device_command`, `geanz_memory_search`, `geanz_memory_extract_facts`, `geanz_security_check_url`, `geanz_security_redact`, and `geanz_parse_ui_tree` — plus `2` read-only resources (`geanz://server/capabilities`, `geanz://security/policy`) and `2` workflow prompts (`geanz_security_audit_workflow`, `geanz_android_bridge_workflow`).

#### Inspect on Glama MCP Directory

You can browse GEANZ-AI's tools, inspect its quality and maintenance score, and test the server online using [Glama MCP Inspector](https://glama.ai/mcp/inspector) via the official listing:

[![GEANZ-AI MCP server – quality and maintenance score on Glama](https://glama.ai/mcp/servers/haseda0/GEANZ-AI/badges/card.svg)](https://glama.ai/mcp/servers/haseda0/GEANZ-AI)

---

## Security & Privacy

See [`SECURITY.md`](SECURITY.md) and [`PRIVACY.md`](PRIVACY.md) for full details on SSRF protections, single-connection TLS Leaf/SPKI pinning (surviving Hotspot IP rotation), `Binder.getCallingUid()` enforcement, fail-closed PIN policies, and automatic credential redaction. Personal runtime files (`data/`, `secrets.properties`, `local.properties`, `.venv/`, `target/`, `build/`) are strictly excluded via [`.gitignore`](.gitignore).

---

<div align="center">

<img src="assets/haseda-signature.svg" alt="Architected & Crafted by Haseda (@haseda0)" width="680" />

<br />

<sub>Engineered by <strong>Haseda (<a href="https://github.com/haseda0">@haseda0</a>)</strong> · Licensed under <a href="LICENSE">MIT</a></sub>

</div>
