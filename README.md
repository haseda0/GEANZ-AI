<div align="center">

<img src="assets/geanz-hero-banner.png" alt="GEANZ Ecosystem Hero Banner — Designed & Engineered by Haseda (@haseda0)" width="100%" />

<br />

[![Author](https://img.shields.io/badge/Crafted%20By-Haseda%20(@haseda0)-E5B96F?style=for-the-badge&logo=github&logoColor=090B10)](https://github.com/haseda0)
[![Release APK](https://img.shields.io/github/v/release/haseda0/GEANZ-AI?style=for-the-badge&label=Release%20APK&color=22C55E)](https://github.com/haseda0/GEANZ-AI/releases/latest)
[![CI](https://img.shields.io/github/actions/workflow/status/haseda0/GEANZ-AI/ci.yml?branch=main&style=for-the-badge&label=CI)](https://github.com/haseda0/GEANZ-AI/actions)
[![Rust Core](https://img.shields.io/badge/Core-Rust%20JNI%20%2B%20PyO3-EA580C?style=for-the-badge&logo=rust&logoColor=white)](geanz-core/)
[![Desktop Bridge](https://img.shields.io/badge/Desktop-FastAPI%20%2B%20PySide6%20HUD-38BDF8?style=for-the-badge&logo=python&logoColor=white)](geanz-jarvis/)
[![License: MIT](https://img.shields.io/badge/License-MIT-94A3B8?style=for-the-badge)](LICENSE)

<p>
  <strong>An autonomous, low-latency, on-device Android AI agent &amp; encrypted Desktop Neural Bridge — powered by a shared Rust core for computer vision, persistent memory, and zero-trust security.</strong>
</p>

<p>
  <a href="README.id.md">🇮🇩 Baca dalam Bahasa Indonesia</a> ·
  <a href="#live-showcase">Live Showcase</a> ·
  <a href="#architecture">Architecture</a> ·
  <a href="#why-geanz">Why GEANZ</a> ·
  <a href="#quick-start">Quick Start</a> ·
  <a href="#security--privacy">Security</a>
</p>

</div>

---

## Why GEANZ

Most open-source phone automation agents are slow desktop Python scripts that rely on continuous USB/Wi-Fi ADB tethering and upload full-resolution screenshots on every tap.

**GEANZ** runs directly **on-device** on Android while optionally pairing with a local PC over **HTTPS + SPKI/Leaf SHA-256 certificate pinning**:

- **Zero-Tether On-Device Execution**: Runs Android UI automation via **AccessibilityService** + **Shizuku UserService** (`shell` UID privilege) with a `Binder.getCallingUid()` guard.
- **UI-Tree-First + Hardware Turbo Vision**: Reads structured UI trees first (`password="true"` nodes stripped automatically), skips heavy screenshot uploads when rich Accessibility coordinates already exist, and supports an optional **288–640px `MediaProjection` capture pipeline** for low-RAM game vision.
- **Shared Rust Core (`geanz_core` → JNI & PyO3)**:
  - **Vision**: 64-bit `dHash` frame-change detection, zero-JPEG ARGB grid downsampling, MOBA (`Lobby` / `MatchFound` / `InMatch`) & FPS enemy/obstacle radar, and multi-touch Bezier swipe interpolation.
  - **Memory**: `0ms` deterministic identity/preference extraction (no LLM wait), **BM25** lesson ranking, Reflexion confidence decay, and parameterized macro slot generalization.
  - **Security**: Host/IP SSRF blocking (private IPv4, loopback, link-local, metadata, IPv6-mapped), PIN lockout rate-limiter, secret/OTP redaction, hardened XML parser, and strict shell/PowerShell allowlists.
- **Instant Background Messaging**: Replies directly to incoming WhatsApp/chat notifications via Android `RemoteInput` (`reply_notification` / `smart_reply_chat`) without launching the target app UI, and resolves contacts via `ContactsContract` when opening direct chats.
- **True Multi-Turn Persistent Memory**: Combines SQLite `user_profile` facts + `memories_fts` full-text search + multi-turn LLM payloads (`contents[]` / `messages[]`) + Android ↔ Desktop `/api/profile` sync.

---

## Live Showcase

> [!NOTE]
> Captured directly from the production **Android (`Obsidian Pro`)** and **Desktop (`GEANZ Studio`)** interfaces using privacy-safe demo inputs (zero real messages, tokens, or personal telemetry).

<div align="center">

### Interactive Workflow Demo (0ms Memory → Background `RemoteInput` → Shizuku → Turbo Vision)

<img src="assets/geanz-demo.gif" alt="GEANZ Live Demo — 0ms Memory, RemoteInput Fast-Path, Shizuku Shell & Rust Game Vision" width="100%" />

<br /><br />

### Dual-Cockpit Architecture Overview (Android v7.3.2 & Desktop Neural Bridge)

<img src="assets/geanz-showcase.png" alt="GEANZ v7.3.2 Android App & Desktop Neural Studio UI Showcase" width="100%" />

</div>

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

---

## Security & Privacy

See [`SECURITY.md`](SECURITY.md) for full details on SSRF protections, TLS SPKI pinning (surviving Hotspot IP rotation), `Binder.getCallingUid()` enforcement, and credential redaction. Personal runtime files (`data/`, `secrets.properties`, `local.properties`, `.venv/`, `target/`, `build/`) are strictly excluded via [`.gitignore`](.gitignore).

---

<div align="center">

<img src="assets/haseda-signature.svg" alt="Architected & Crafted by Haseda (@haseda0)" width="680" />

<br />

<sub>Engineered by <strong>Haseda (<a href="https://github.com/haseda0">@haseda0</a>)</strong> · Licensed under <a href="LICENSE">MIT</a></sub>

</div>
