# Contributing to GEANZ

Thanks for your interest in improving **GEANZ**, maintained by **Haseda (`@haseda0`)**!

## Development Workflow

1. **Never commit credentials**: Copy `geanz-jarvis/config.example.json` to `geanz-jarvis/data/config.json` and `geanz-jarvis-android/secrets.properties.example` to `geanz-jarvis-android/secrets.properties` locally.
2. **Rust Core (`geanz-core/`)**:
   ```bash
   cargo test --manifest-path geanz-core/Cargo.toml --workspace
   cargo clippy --manifest-path geanz-core/Cargo.toml --workspace -- -D warnings
   ```
3. **Desktop Backend (`geanz-jarvis/`)**:
   ```bash
   JARVIS_TESTING=1 python -m pytest geanz-jarvis/tests -v
   node --check geanz-jarvis/web/app.js
   ```
4. **Android App (`geanz-jarvis-android/`)**:
   ```bash
   ./geanz-jarvis-android/gradlew --project-dir geanz-jarvis-android testDebugUnitTest lintDebug
   node --check geanz-jarvis-android/app/src/main/assets/web/app.js
   ```

Please ensure all unit tests and linters pass before opening a pull request.
