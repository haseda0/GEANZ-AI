from __future__ import annotations

import ctypes
import os
import ssl
import subprocess
import sys
import time
import urllib.request
from datetime import datetime
from pathlib import Path

BASE_DIR = Path(__file__).resolve().parent
DATA_DIR = BASE_DIR / "data"
LOG_FILE = DATA_DIR / "watchdog.log"
BACKEND_LOG_FILE = DATA_DIR / "backend.log"
STOP_FLAG = DATA_DIR / "watchdog.stop"
VENV_PY = BASE_DIR / ".venv" / "Scripts" / "python.exe"
RUN_PY = BASE_DIR / "run.py"
HEALTH_URL = "http://127.0.0.1:8795/api/ping"
HEALTH_HTTPS_URL = "https://127.0.0.1:8795/api/ping"

_MUTEX_HANDLE = None


def _acquire_single_instance_mutex(name: str) -> bool:
    global _MUTEX_HANDLE
    try:
        k32 = ctypes.windll.kernel32
        handle = k32.CreateMutexW(None, False, name)
        err = k32.GetLastError()
        _MUTEX_HANDLE = handle
        if err == 183:  # ERROR_ALREADY_EXISTS
            return False
    except Exception:
        pass
    return True


def _log(msg: str) -> None:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    try:
        if LOG_FILE.exists() and LOG_FILE.stat().st_size > 512 * 1024:
            backup = LOG_FILE.with_suffix(".log.1")
            if backup.exists():
                backup.unlink(missing_ok=True)
            LOG_FILE.replace(backup)
    except Exception:
        pass
    line = f"[{datetime.now().strftime('%Y-%m-%d %H:%M:%S')}] {msg}\n"
    with LOG_FILE.open("a", encoding="utf-8") as f:
        f.write(line)


def _rotate_backend_log() -> Path:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    try:
        if BACKEND_LOG_FILE.exists() and BACKEND_LOG_FILE.stat().st_size > 2 * 1024 * 1024:
            backup = BACKEND_LOG_FILE.with_suffix(".log.1")
            if backup.exists():
                backup.unlink(missing_ok=True)
            BACKEND_LOG_FILE.replace(backup)
    except Exception:
        pass
    return BACKEND_LOG_FILE


def _is_backend_healthy() -> bool:
    tls_ctx = ssl._create_unverified_context()
    for url, ctx in ((HEALTH_HTTPS_URL, tls_ctx), (HEALTH_URL, None)):
        try:
            req = urllib.request.Request(url, method="GET")
            with urllib.request.urlopen(req, timeout=3.0, context=ctx) as resp:
                if resp.status == 200:
                    return True
        except Exception:
            continue
    return False


def _sync_adb_reverse() -> None:
    adb_candidates = [
        Path(os.environ.get("LOCALAPPDATA", "")) / "Android" / "Sdk" / "platform-tools" / "adb.exe",
        Path("adb.exe"),
    ]
    adb_bin = next((p for p in adb_candidates if str(p) and p.exists()), None)
    if adb_bin is None:
        return
    try:
        subprocess.run(
            [str(adb_bin), "reverse", "tcp:8795", "tcp:8795"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            stdin=subprocess.DEVNULL,
            timeout=3.0,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
    except Exception:
        pass


def main() -> None:
    if not _acquire_single_instance_mutex("Local\\GeanzWatchdogSingleInstance"):
        return
    if STOP_FLAG.exists():
        _log("Watchdog tidak dijalankan karena file stop (watchdog.stop) aktif.")
        return

    py_exe = str(VENV_PY if VENV_PY.exists() else Path(sys.executable))
    _log("Watchdog dimulai (SingleInstance Mutex + HTTP Health Monitor aktif).")
    fail_streak = 0
    while True:
        if STOP_FLAG.exists():
            _log("Watchdog berhenti bersih atas permintaan user (watchdog.stop).")
            return
        if _is_backend_healthy():
            fail_streak = 0
            for _ in range(5):
                if STOP_FLAG.exists():
                    _log("Watchdog berhenti bersih atas permintaan user (watchdog.stop).")
                    return
                time.sleep(2)
            continue

        fail_streak += 1
        if fail_streak < 2:
            # Confirm once more quickly before launching to avoid brief startup/busy spikes
            time.sleep(2.5)
            continue

        if STOP_FLAG.exists():
            return
        lan_enabled = os.environ.get("GEANZ_LOCAL_ONLY", "0") != "1"
        run_args = [py_exe, str(RUN_PY), "--no-browser"]
        if lan_enabled:
            run_args.append("--lan")
        _log("Backend tidak sehat / offline. Menyalakan GEANZ Jarvis (" + ("LAN+TLS" if lan_enabled else "Local") + ")...")
        try:
            _sync_adb_reverse()
            log_path = _rotate_backend_log()
            with log_path.open("a", encoding="utf-8", errors="replace") as lf:
                proc = subprocess.Popen(
                    run_args,
                    cwd=str(BASE_DIR),
                    stdout=lf,
                    stderr=lf,
                    stdin=subprocess.DEVNULL,
                    creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                )
                while proc.poll() is None:
                    if STOP_FLAG.exists():
                        _log("Menghentikan backend karena user meminta matikan GEANZ...")
                        try:
                            proc.terminate()
                        except Exception:
                            pass
                        return
                    time.sleep(1.5)
                code = proc.returncode
            if code == 42:
                _log("Backend sudah aktif di proses/port lain (kode 42). Menunggu 8 detik sebelum cek ulang...")
                fail_streak = 0
                time.sleep(8)
                continue
            _log(f"Jarvis berhenti dengan kode {code}. Restart dalam 4 detik...")
            fail_streak = 0
        except Exception as exc:
            _log(f"Watchdog error: {exc}. Coba lagi dalam 5 detik...")
        time.sleep(4)


if __name__ == "__main__":
    main()
