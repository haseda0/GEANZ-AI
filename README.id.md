<div align="center">

<img src="assets/geanz-hero-banner.png" alt="GEANZ Ecosystem Hero Banner — Dirancang & Dikembangkan oleh Haseda (@haseda0)" width="100%" />

<br />

[![Creator](https://img.shields.io/badge/Karya%20Estetik-Haseda%20(@haseda0)-E5B96F?style=flat-square&logo=github&logoColor=090B10)](https://github.com/haseda0)
[![Release APK](https://img.shields.io/github/v/release/haseda0/GEANZ-AI?style=flat-square&label=Download%20APK&color=22C55E)](https://github.com/haseda0/GEANZ-AI/releases/latest)
[![CI](https://img.shields.io/github/actions/workflow/status/haseda0/GEANZ-AI/ci.yml?branch=main&style=flat-square&label=CI)](https://github.com/haseda0/GEANZ-AI/actions)
[![Tests](https://img.shields.io/badge/Tests-182%20Lulus-22C55E?style=flat-square)](BENCHMARKS.md)
[![Eval](https://img.shields.io/badge/Eval%20Keamanan-20%2F20%20(100%25)-38BDF8?style=flat-square)](BENCHMARKS.md)
[![Rust Core](https://img.shields.io/badge/Core-Rust%20JNI%20%2B%20PyO3-EA580C?style=flat-square&logo=rust&logoColor=white)](geanz-core/)
[![MCP Server](https://img.shields.io/badge/MCP-7%20Tools%20%C2%B7%202%20Resources%20%C2%B7%202%20Prompts-6366F1?style=flat-square)](geanz-jarvis/geanz_mcp.py)
[![License: MIT](https://img.shields.io/badge/License-MIT-94A3B8?style=flat-square)](LICENSE)

[![M8ven Score](https://m8ven.ai/badge/mcp/haseda0/geanz-ai)](https://m8ven.ai/mcp/haseda0/geanz-ai?s=readme)
[![GEANZ-AI MCP server – quality and maintenance score on Glama](https://glama.ai/mcp/servers/haseda0/GEANZ-AI/badges/score.svg)](https://glama.ai/mcp/servers/haseda0/GEANZ-AI)
[![Indexed on TensorBlock MCP Index](https://mcp-index.tensorblock.co/v1/servers/github-haseda0-geanz-ai-3825e529/badge.svg)](https://www.tensorblock.co/mcp/servers/github-haseda0-geanz-ai-3825e529)
[![GEANZ-AI MCP on mcprush](https://mcprush.com/badge/geanz-ai-mcp/score.svg)](https://mcprush.com/to/geanz-ai-mcp?ref=badge)
[![MCP Badge](https://lobehub.com/badge/mcp/haseda0-geanz-ai)](https://lobehub.com/mcp/haseda0-geanz-ai)

<p>
  <strong>Jalankan agen AI langsung di HP Android (tanpa tethering ADB lambat) sekaligus lindungi asisten koding Anda lewat server FastMCP Rust/Python: validasi SSRF <code>0,455 µs</code>, redaksi token/OTP, sanitasi UI XML, dan SPKI TLS pinning.</strong>
</p>

<p>
  <a href="README.md">🇺🇸 English Version</a> ·
  <a href="#coba-mcp-server-dalam-10-detik">⚡ Coba MCP 10 Detik</a> ·
  <a href="#perbandingan-arsitektur">⚖️ Perbandingan</a> ·
  <a href="#demo--tampilan">📱 Demo UI</a> ·
  <a href="BENCHMARKS.md">📊 Benchmark (182 Tes + 20 Eval)</a> ·
  <a href="#cara-menjalankan">🚀 Cara Menjalankan</a>
</p>

</div>

---

## Coba MCP Server dalam 10 Detik

Berjalan langsung di Claude Code, Cursor, Codex, dan Antigravity tanpa harus compile Rust terlebih dulu (sudah dilengkapi *Pure-Python parity fallback*; akselerasi Rust PyO3 aktif otomatis bila tersedia):

```bash
uvx --from git+https://github.com/haseda0/GEANZ-AI geanz-mcp
```

> **Skor & Direktori Resmi (`v7.4.1`):** Official MCP Registry [`io.github.haseda0/geanz-ai`](https://registry.modelcontextprotocol.io/v0.1/servers?search=haseda0) · LobeHub [`100/100 Grade A PREMIUM`](https://lobehub.com/mcp/haseda0-geanz-ai) (`7` tools, `2` resources, `2` prompts) · MCPRush [`Grade A · 93/100`](https://mcprush.com/haseda0/geanz-ai-mcp) (`100` threat score) · Glama [`TDQS 4.5/5.0`](https://glama.ai/mcp/servers/haseda0/GEANZ-AI)

<div align="center">

### Demo Langsung di HP Fisik (`RMX3661` · Sakelar `EN/ID`, Memori Identitas, Telemetri & Kontrol Aplikasi Otonom)

<img src="assets/geanz-real-device-demo.gif" alt="Demo Langsung GEANZ di HP Fisik RMX3661" width="88%" />

</div>

---

## Perbandingan Arsitektur

| Kendala Umum | Skrip USB ADB / Wrapper MCP Polos | GEANZ (`geanz_core` Rust + Python/Android) |
| :--- | :--- | :--- |
| **Baca Pohon UI** | `adb shell uiautomator dump` butuh `1–3 dtk` tiap aksi lewat USB/TCP | Parser Accessibility Rust di HP memproses 100 node dalam **`1,24 ms`** dan menyaring `password="true"` lokal |
| **Beban Visi Layar** | Mengirim screenshot resolusi penuh di setiap sentuhan | Mengutamakan koordinat Accessibility; pakai `MediaProjection` 96×54 **`dHash64` (`0,176 µs`)** hanya saat kanvas/game |
| **Celah SSRF & Rahasia** | Meloloskan URL LAN/metadata (`169.254.169.254`) atau menyimpan OTP/JWT mentah | Guard SSRF **`0,455 µs`** (RFC1918, CGNAT, IPv6-mapped) + redaktor token/OTP **`10,17 µs`** sebelum masuk FTS5 |
| **TLS Pinning Hotspot** | Putus saat IP hotspot berganti atau mengecek lewat soket awal tanpa pin | `PinnedHttpsTransport` memverifikasi **Leaf & SPKI SHA-256** langsung di dalam handshake aktif `httpcore` |
| **Setup Tanpa Compiler** | Gagal jika mesin belum punya Rust/Cargo atau Android NDK | **`uvx`** langsung menyala lewat fallback Pure-Python (`42` tes MCP/Python lulus) |

---

## Keunggulan Utama

**GEANZ** berjalan **langsung di HP (`on-device`)** dan dapat terhubung ke Desktop melalui **HTTPS + SHA-256 SPKI Pinning**:

- **Otonomi Langsung di HP (Tanpa Kabel PC)**: Kontrol UI via **AccessibilityService** + **Shizuku UserService** dengan validasi `Binder.getCallingUid()`.
- **UI-Tree-First & Turbo Vision Game**: Membaca elemen UI secara terstruktur lebih dulu (node `password="true"` disaring otomatis), melewati pengambilan screenshot berat saat koordinat UI sudah lengkap, serta mendukung mode opsional **GPU `MediaProjection` 288–640px** agar ramah RAM saat bermain game.
- **Inti Rust Bersama (`geanz_core` → JNI & PyO3)**:
  - **Vision**: `dHash` 64-bit pendeteksi perubahan frame, *downsampling* ARGB nol-JPEG, radar visual MOBA (`Lobby` / `MatchFound` / `InMatch`) & FPS, serta kurva swipe Bezier dua jari.
  - **Memory**: Ekstraksi fakta profil user **0ms tanpa menunggu LLM**, perankingan pelajaran error **BM25**, penurunan skor otomatis Reflexion (*confidence decay*), dan generalisasi makro.
  - **Security**: Blokir SSRF host privat/loopback/metadata/IPv6-mapped, *rate limiter* PIN LAN, redaksi OTP & API key otomatis, serta *allowlist* perintah shell/PowerShell.
- **Balas Chat Kilat di Latar Belakang**: Membalas notifikasi WhatsApp aktif langsung via `RemoteInput` Android (`<150ms` tanpa membuka UI aplikasi) dan mencari nomor kontak via `ContactsContract` saat membuka chat baru.
- **Memori Persisten & Multi-Turn Sejati**: SQLite `user_profile` + pencarian teks penuh **FTS5** + riwayat `contents[]`/`messages[]` + sinkronisasi profil Android ↔ Desktop `/api/profile`.
- **UI Dwibahasa (`ID / EN`) + MCP Server**: Antarmuka Android & Desktop otomatis menyesuaikan bahasa perangkat/browser (plus tombol sakelar `ID / EN`), serta dilengkapi [`geanz_mcp.py`](geanz-jarvis/geanz_mcp.py) (`7` tool Rust `geanz_*`, `2` resource, `2` workflow prompt) untuk Claude Code, Cursor, Codex, dan Antigravity.

---

## Demo & Tampilan

> [!NOTE]
> Menampilkan tampilan produksi **Android (`Obsidian Pro`)**, **Desktop (`GEANZ Studio`)**, dan **Windows Overdrive** tanpa data sensitif maupun kredensial (rekaman HP fisik nyata ada di bagian atas).

<div align="center">

### Alur Demo Otomasi (Memori 0ms → `RemoteInput` Latar Belakang → Shizuku → Turbo Vision)

<img src="assets/geanz-demo.gif" alt="Demo Interaktif GEANZ — Memori 0ms, RemoteInput Fast-Path, Shizuku Shell & Visi Rust" width="100%" />

<br /><br />

### Tampilan Dual-Cockpit (Android & Desktop Neural Bridge)

<img src="assets/geanz-showcase.png" alt="Showcase UI Android & Desktop Neural Studio GEANZ" width="100%" />

<br /><br />

### Governor Windows Auto-Pilot (`geanz-overdrive` v1.5 · Mesin Rust 1.2 MB + Auto 768p &amp; AMD FSR)

<img src="assets/geanz-overdrive-hud.png" alt="Kokpit GEANZ Overdrive v1.5 Auto-Pilot Engine" width="90%" />

</div>

---

## Arsitektur

```mermaid
flowchart LR
    U["Suara / Teks / HUD"] --> R["Router Cepat 4-Tier"]
    R -->|"Tier 0: Jam / Deep Clean"| D["Aksi Perangkat Langsung"]
    R -->|"Tier 1: RemoteInput / App"| N["Balas Notif Background & Intent"]
    R -->|"Tier 2: Rich UI Tree"| A["Loop Accessibility & Shizuku"]
    R -->|"Tier 3: Game / Kanvas"| V["MediaProjection + Rust JNI Vision"]
    A & V --> M["SQLite FTS5 + Profil User + Multi-Turn LLM"]
    D & N & A --> S["geanz_core (Keamanan & Memori Rust)"]
    M <-->|"HTTPS + SPKI Pinning (/api/profile, /api/command)"| PC["Desktop FastAPI + PyO3 + HUD PySide6"]
```

---

## Cara Menjalankan

### 1. Rust Core (`geanz-core/`)

```bash
cargo test --manifest-path geanz-core/Cargo.toml --workspace
cargo clippy --manifest-path geanz-core/Cargo.toml --workspace -- -D warnings
```

### 2. Aplikasi Android (`geanz-jarvis-android/`)

```bash
copy geanz-jarvis-android\secrets.properties.example geanz-jarvis-android\secrets.properties
.\geanz-jarvis-android\gradlew.bat --project-dir geanz-jarvis-android testDebugUnitTest assembleDebug lintDebug
```

Aktifkan **Aksesibilitas**, **Akses Notifikasi**, dan opsional **Shizuku** serta **Turbo Vision Game** pada tab **Setelan → Kontrol Penuh** di aplikasi.

### 3. Desktop Neural Bridge (`geanz-jarvis/`)

```bash
cd geanz-jarvis
python -m venv .venv
.venv\Scripts\activate
pip install -r requirements.txt -r requirements-hud.txt
mkdir data
copy config.example.json data\config.json
python run.py --lan
```

### 4. MCP Server (Claude Code / Cursor / Antigravity)

Coba langsung dalam satu baris (Dual-Engine Rust/Python — berjalan instan tanpa harus compile Rust terlebih dulu):

```bash
uvx --from git+https://github.com/haseda0/GEANZ-AI geanz-mcp
```

Atau pasang lokal lewat `pip install .` (`geanz-mcp` CLI) maupun [`geanz-jarvis/geanz_mcp.py`](geanz-jarvis/geanz_mcp.py) sebagai MCP server `stdio` untuk `7` tool (`geanz_bridge_status`, `geanz_send_device_command`, `geanz_memory_search`, `geanz_memory_extract_facts`, `geanz_security_check_url`, `geanz_security_redact`, `geanz_parse_ui_tree`):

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

Opsi keamanan tambahan: `GEANZ_MCP_READ_ONLY=1` (kunci mode baca-saja), `GEANZ_MCP_AUTH_TOKEN=...` (wajib pada `--transport streamable-http`), `GEANZ_BRIDGE_URL=...` (opsional, default `http://127.0.0.1:8787`), serta `GEANZ_BRIDGE_TLS_PIN=sha256:...` (pinning Leaf/SPKI SHA-256 wajib untuk bridge `https://` LAN).

#### Tinjau di Direktori MCP Glama

Anda dapat menelusuri seluruh tool GEANZ-AI, memeriksa skor kualitas serta pemeliharaan, dan menguji server langsung secara daring lewat [Glama MCP Inspector](https://glama.ai/mcp/inspector) pada listing resmi [GEANZ-AI di Glama](https://glama.ai/mcp/servers/haseda0/GEANZ-AI).

### Ringkasan Benchmark ([`BENCHMARKS.md`](BENCHMARKS.md))

Terverifikasi lewat **182 tes otomatis (`87` Android + `42` Python/MCP + `22` Rust Core/JNI + `31` Windows Overdrive)** dan **20/20 (`100%`) eval keamanan/logika** dengan 0 kegagalan. Detail lengkap ada di [`BENCHMARKS.md`](BENCHMARKS.md) serta repositori terpisah [`geanz-overdrive`](https://github.com/haseda0/GEANZ-Overdrive).

---

## Keamanan & Privasi

Detail kebijakan keamanan, SSRF protection, single-connection TLS pinning, validasi pengirim WhatsApp Web, serta panduan pelaporan celah tersedia di [`SECURITY.md`](SECURITY.md) dan kebijakan data lengkap di [`PRIVACY.md`](PRIVACY.md). File rahasia (`data/`, `secrets.properties`, `local.properties`, `.venv/`, `target/`, `build/`) diblokir oleh [`.gitignore`](.gitignore).

---

<div align="center">

<img src="assets/haseda-signature.svg" alt="Dirancang & Dikembangkan oleh Haseda (@haseda0)" width="680" />

<br />

<sub>Karya Orisinal <strong>Haseda (<a href="https://github.com/haseda0">@haseda0</a>)</strong> · Lisensi <a href="LICENSE">MIT</a></sub>

</div>
