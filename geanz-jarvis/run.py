import ctypes
import os
import socket
import sys
import threading
import time
import webbrowser

import uvicorn

HOST = "127.0.0.1"
PORT = 8795

_BACKEND_MUTEX = None


def _acquire_backend_mutex() -> bool:
    global _BACKEND_MUTEX
    try:
        k32 = ctypes.windll.kernel32
        _BACKEND_MUTEX = k32.CreateMutexW(None, False, "Local\\GeanzBackendSingleInstance")
        if k32.GetLastError() == 183:  # ERROR_ALREADY_EXISTS
            return False
    except Exception:
        pass
    return True


def _is_port_open(host: str, port: int) -> bool:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.settimeout(0.5)
        return s.connect_ex((host, port)) == 0


def _list_lan_ipv4() -> list[str]:
    ips: list[str] = []
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith(("127.", "169.254.")) and ip not in ips:
                ips.append(ip)
    except Exception:
        pass
    return ips


def open_browser(scheme: str = "http"):
    time.sleep(1.2)
    webbrowser.open(f"{scheme}://127.0.0.1:{PORT}")


if __name__ == "__main__":
    no_browser = "--no-browser" in sys.argv
    lan_mode = "--lan" in sys.argv or os.environ.get("GEANZ_LAN_MODE") == "1"
    no_tls = "--no-tls" in sys.argv
    force_tls = "--tls" in sys.argv or os.environ.get("GEANZ_LOCAL_TLS") == "1"
    use_tls = force_tls or (lan_mode and not no_tls)
    bind_host = "0.0.0.0" if lan_mode else HOST
    if lan_mode:
        os.environ["GEANZ_LAN_MODE"] = "1"

    scheme = "https" if use_tls else "http"
    from server.config import DATA_DIR

    tls_marker = DATA_DIR / ".tls_active"
    if not _acquire_backend_mutex() or _is_port_open("127.0.0.1", PORT):
        active_scheme = "https" if tls_marker.exists() else scheme
        print(f"GEANZ Jarvis sudah berjalan di {active_scheme}://127.0.0.1:{PORT}.")
        if not no_browser:
            webbrowser.open(f"{active_scheme}://127.0.0.1:{PORT}")
        raise SystemExit(42)

    ssl_cert: str | None = None
    ssl_key: str | None = None
    tls_pin: str = ""
    if use_tls:
        from server.local_tls import ensure_local_tls_cert

        cert_p, key_p, tls_pin = ensure_local_tls_cert(DATA_DIR, _list_lan_ipv4())
        ssl_cert, ssl_key = str(cert_p), str(key_p)
        tls_marker.write_text(tls_pin, encoding="utf-8")
        os.environ["GEANZ_LOCAL_TLS"] = "1"
    elif tls_marker.exists():
        try:
            tls_marker.unlink()
        except OSError:
            pass

    print("=" * 58)
    print("  GEANZ JARVIS LEVEL MAX v2.0" + (" [SECURE LAN BRIDGE]" if lan_mode else "") + (" [TLS]" if use_tls else ""))
    print("=" * 58)
    print(f"  Local Cockpit : {scheme}://127.0.0.1:{PORT}")
    if lan_mode:
        for ip in _list_lan_ipv4():
            print(f"  URL Untuk HP  : {scheme}://{ip}:{PORT}")
        if tls_pin:
            print(f"  TLS SHA-256   : {tls_pin}")
        try:
            from server.config import load_config
            cfg = load_config()
            print(f"  PIN Remote HP : {'AKTIF (terproteksi PIN)' if cfg.require_pin_sensitive else 'MATI! (Aktifkan PIN di config.json)'}")
        except Exception:
            pass
    print("  Tekan Ctrl+C atau tutup jendela ini untuk mematikan server.")
    print("=" * 58)
    if not no_browser:
        threading.Thread(target=open_browser, args=(scheme,), daemon=True).start()
    uvicorn.run(
        "server.main:app",
        host=bind_host,
        port=PORT,
        ssl_certfile=ssl_cert,
        ssl_keyfile=ssl_key,
        log_level="info",
    )
