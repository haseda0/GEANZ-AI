# GEANZ Benchmarks & Security Verification

Every metric below comes directly from running the reproducible Rust `--release` benchmark binary and workspace test suites in this repository.

> [!NOTE]
> **Honest Scope:** These measurements benchmark the native Rust core (`geanz_core` LTO `--release`), PyO3 MCP tools, Android JUnit/lint verification, and Desktop Python test suite on reference hardware. End-to-end multi-step cloud LLM task latency depends on your selected model provider (Gemini / OpenRouter) and network conditions.

## Summary

| Suite | Command | Result |
| :--- | :--- | :--- |
| **Rust Core & JNI Tests** | `cargo test --manifest-path geanz-core/Cargo.toml --workspace` | **22 passed, 0 failed** (`20` `geanz_core`, `2` `geanz_jni`) |
| **Rust Security & Logic Eval** | `cargo run --manifest-path geanz-core/Cargo.toml --release --example bench_suite` | **20 / 20 passed (100.0%)** |
| **Rust Clippy Lint** | `cargo clippy --manifest-path geanz-core/Cargo.toml --workspace --all-targets -- -D warnings` | **0 warnings, 0 errors** |
| **Android JVM Unit Tests** | `./gradlew --project-dir geanz-jarvis-android testDebugUnitTest --rerun-tasks` | **87 passed, 0 failed, 0 skipped** (13 test suites) |
| **Android Lint** | `./gradlew --project-dir geanz-jarvis-android lintDebug` | **0 lint errors** |
| **Desktop Python + MCP Tests** | `JARVIS_TESTING=1 pytest geanz-jarvis/tests/test_*.py -v` | **42 passed, 0 failed** |
| **Windows Overdrive Tests** | `cargo test --manifest-path geanz-overdrive/Cargo.toml --locked` | **31 passed, 0 failed** (`0.05s`) |
| **Windows Overdrive Clippy** | `cargo clippy --manifest-path geanz-overdrive/Cargo.toml --all-targets -- -D warnings` | **0 warnings, 0 errors** (`1.44s`) |

---

## Native Rust Core Latency (`--release`)

**Reference Machine:** `Intel(R) Core(TM) i3-1005G1 CPU @ 1.20GHz` · Windows 11 · `rustc` release (`opt-level = 3`, `lto = "thin"`).

| Benchmark | Iterations | Avg Latency | Throughput | What It Measures |
| :--- | :---: | :---: | :---: | :--- |
| `security_ssrf_url_guard` | 10,000 | **0.455 µs** | 2,198,285 ops/s | Blocks loopback, RFC1918 LAN, metadata (`169.254.169.254`), & IPv6-mapped SSRF targets |
| `vision_dhash64_96x54` | 10,000 | **0.176 µs** | 5,695,734 ops/s | Computes 64-bit perceptual hash for zero-API stagnant-screen detection |
| `security_redact_secrets` | 10,000 | **10.166 µs** | 98,369 ops/s | Scrubs OTP codes and API keys/tokens before prompts or logs |
| `memory_extract_profile_facts` | 10,000 | **10.325 µs** | 96,853 ops/s | Zero-LLM deterministic identity/preference extraction (`user_profile`) |
| `vision_downsample_640x360_to_96x54` | 1,000 | **25.148 µs** | 39,765 ops/s | Downsamples raw RGBA `MediaProjection` frames to 96×54 ARGB without JPEG encode/decode |
| `vision_moba_frame_classifier_96x54` | 2,000 | **78.039 µs** | 12,814 ops/s | Local MOBA screen state (`MatchFound` / `InMatch` / enemy HP centroid / skill cooldown) |
| `memory_bm25_rank_200_lessons` | 2,000 | **951.500 µs** | 1,051 ops/s | BM25 + Reflexion confidence-decay ranking across 200 historical lessons |
| `security_parse_ui_xml_100_nodes` | 2,000 | **1,243.361 µs** | 804 ops/s | Parses 100-node Android Accessibility XML (strips `password="true"`, handles literal `>`) |

---

## Reproducing Locally

```bash
# 1. Run deterministic security eval + Rust micro-benchmarks
cargo run --manifest-path geanz-core/Cargo.toml --release --example bench_suite

# 2. Run all automated verification gates
cargo test --manifest-path geanz-core/Cargo.toml --workspace
cargo clippy --manifest-path geanz-core/Cargo.toml --workspace --all-targets -- -D warnings
JARVIS_TESTING=1 pytest geanz-jarvis/tests/test_security_and_sync.py geanz-jarvis/tests/test_memory_and_upgrade.py geanz-jarvis/tests/test_system_hardening.py geanz-jarvis/tests/test_geanz_mcp.py -v
./geanz-jarvis-android/gradlew --project-dir geanz-jarvis-android testDebugUnitTest --rerun-tasks lintDebug
```
