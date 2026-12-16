from __future__ import annotations

import ctypes
import difflib
import json
import os
import re
import shutil
import subprocess
import threading
import time
import urllib.parse
import webbrowser
from ctypes import wintypes
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

import psutil
from PIL import ImageGrab

from .config import BASE_DIR, DATA_DIR, WORKSPACE_DIR, AppConfig, get_real_desktop_dir

_RECENT_OPENED: List[Dict[str, str]] = []


def record_opened_target(kind: str, name: str) -> None:
    nm = (name or "").strip()
    if not nm:
        return
    _RECENT_OPENED.append({"kind": kind, "name": nm})
    if len(_RECENT_OPENED) > 15:
        del _RECENT_OPENED[:-15]
    try:
        from .storage import set_state
        set_state("last_opened_target", json.dumps({"kind": kind, "name": nm}, ensure_ascii=False))
    except Exception:
        pass


def get_last_opened_target() -> Optional[Dict[str, str]]:
    if _RECENT_OPENED:
        return _RECENT_OPENED[-1]
    try:
        from .storage import get_state
        raw = get_state("last_opened_target", "")
        if raw:
            obj = json.loads(raw)
            if isinstance(obj, dict) and obj.get("name"):
                return obj
    except Exception:
        pass
    return None

PROTECTED_PROCESSES = {
    "system",
    "idle",
    "registry",
    "smss.exe",
    "csrss.exe",
    "wininit.exe",
    "services.exe",
    "lsass.exe",
    "svchost.exe",
    "explorer.exe",
    "dwm.exe",
    "winlogon.exe",
    "python.exe",
}


def get_telemetry() -> Dict[str, Any]:
    cpu = psutil.cpu_percent(interval=0.25)
    vm = psutil.virtual_memory()
    disk = psutil.disk_usage("C:\\")
    bat = psutil.sensors_battery()
    procs = []
    for p in psutil.process_iter(["pid", "name", "memory_info"]):
        try:
            mem_mb = round((p.info["memory_info"].rss or 0) / (1024 * 1024), 1)
            procs.append({"pid": p.info["pid"], "name": p.info["name"], "mem_mb": mem_mb})
        except Exception:
            pass
    procs.sort(key=lambda x: x["mem_mb"], reverse=True)
    return {
        "cpu_pct": round(cpu, 1),
        "ram_pct": round(vm.percent, 1),
        "ram_used_gb": round(vm.used / (1024**3), 2),
        "ram_total_gb": round(vm.total / (1024**3), 2),
        "disk_c_free_gb": round(disk.free / (1024**3), 1),
        "disk_c_pct": round(disk.percent, 1),
        "battery_pct": round(bat.percent, 0) if bat else None,
        "battery_plugged": bool(bat.power_plugged) if bat else None,
        "top_processes": procs[:5],
    }


def take_screenshot() -> Path:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    out = DATA_DIR / "last_screenshot.png"
    try:
        import mss
        from PIL import Image

        with mss.MSS() as sct:
            mon = sct.monitors[0] if len(sct.monitors) > 0 else sct.monitors[1]
            sct_img = sct.grab(mon)
            img = Image.frombytes("RGB", sct_img.size, sct_img.bgra, "raw", "BGRX")
            img.save(out, format="PNG")
            return out
    except Exception:
        pass
    for kwargs in ({"all_screens": True}, {}):
        try:
            img = ImageGrab.grab(**kwargs)
            img.save(out, format="PNG")
            return out
        except Exception:
            pass
    ps = (
        "Add-Type -AssemblyName System.Windows.Forms,System.Drawing; "
        "$b = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds; "
        "$bmp = New-Object System.Drawing.Bitmap $b.Width, $b.Height; "
        "$g = [System.Drawing.Graphics]::FromImage($bmp); "
        "$g.CopyFromScreen($b.Location, [System.Drawing.Point]::Empty, $b.Size); "
        f"$bmp.Save('{out}', [System.Drawing.Imaging.ImageFormat]::Png); "
        "$g.Dispose(); $bmp.Dispose()"
    )
    try:
        res = subprocess.run(
            ["powershell", "-NoProfile", "-Command", ps],
            capture_output=True,
            timeout=6,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        if res.returncode == 0 and out.exists():
            return out
    except Exception:
        pass
    raise RuntimeError("Layar sedang terkunci atau tidak tersedia untuk screenshot.")


def search_files(query: str, watch_dirs: List[str], limit: int = 8) -> List[Dict[str, Any]]:
    q = (query or "").strip().lower()
    if not q:
        return []
    tokens = [t for t in q.split() if t]
    matches: List[Dict[str, Any]] = []
    for root_str in watch_dirs:
        root = Path(root_str)
        if not root.exists():
            continue
        for p in root.rglob("*"):
            if not p.is_file():
                continue
            name_low = p.name.lower()
            if all(t in name_low for t in tokens):
                try:
                    size_kb = round(p.stat().st_size / 1024, 1)
                    mtime = p.stat().st_mtime
                except Exception:
                    size_kb, mtime = 0.0, 0.0
                matches.append(
                    {"name": p.name, "path": str(p), "size_kb": size_kb, "mtime": mtime}
                )
                if len(matches) >= limit * 3:
                    break
    matches.sort(key=lambda x: x["mtime"], reverse=True)
    return matches[:limit]


def set_brightness(pct: int) -> str:
    pct = max(5, min(100, int(pct)))
    cmd = f"(Get-WmiObject -Namespace root/WMI -Class WmiMonitorBrightnessMethods).WmiSetBrightness(1, {pct})"
    res = subprocess.run(
        ["powershell", "-NoProfile", "-Command", cmd],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=8,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    return (
        f"Brightness layar diatur ke {pct}%."
        if res.returncode == 0
        else f"Gagal atur brightness (mungkin monitor eksternal): {res.stderr.strip()}"
    )


def _send_vk(vk: int) -> None:
    SendInput = ctypes.windll.user32.SendInput
    for flags in (0, 0x0002):
        inp = _INPUT(type=1, union=_INPUT_UNION(ki=_KEYBDINPUT(wVk=vk, wScan=0, dwFlags=flags)))
        SendInput(1, ctypes.byref(inp), ctypes.sizeof(_INPUT))


def mute_toggle() -> str:
    # VK_VOLUME_MUTE = 0xAD (global hardware/system volume key)
    _send_vk(0xAD)
    return "Status mute audio diganti."


def adjust_volume(delta_steps: int) -> str:
    """Adjusts volume relatively (+steps up or -steps down, ~2% per step)."""
    vk = 0xAF if delta_steps >= 0 else 0xAE
    count = max(1, min(25, abs(int(delta_steps))))
    for _ in range(count):
        _send_vk(vk)
    direction = "dinaikkan" if delta_steps >= 0 else "diturunkan"
    return f"Volume audio {direction} ({count * 2}%)."


def set_volume_steps(target_pct: int) -> str:
    target_pct = max(0, min(100, int(target_pct)))
    # Reset to 0 via 50 VK_VOLUME_DOWN (0xAE) steps, then step up via VK_VOLUME_UP (0xAF)
    for _ in range(50):
        _send_vk(0xAE)
    steps_up = round(target_pct / 2)
    for _ in range(steps_up):
        _send_vk(0xAF)
    return f"Volume audio diarahkan ke sekitar {target_pct}%."


def _open_url_reuse_tab(url: str, title_hint: str = "youtube") -> bool:
    """Navigates an existing browser window matching title_hint in the same tab, or opens a new tab."""
    if title_hint:
        res = focus_window(title_hint)
        if res.startswith("Fokus diarahkan ke:") and _set_clipboard_text(url):
            time.sleep(0.15)
            send_hotkey("ctrl+l")
            time.sleep(0.1)
            send_hotkey("ctrl+v")
            time.sleep(0.08)
            send_hotkey("enter")
            return True
    webbrowser.open(url)
    return False


def open_google_search(query: str) -> str:
    q = urllib.parse.quote_plus((query or "").strip())
    url = f"https://www.google.com/search?q={q}"
    webbrowser.open(url)
    record_opened_target("browser", "browser")
    return f"Mencari di Google: {query}"


def web_answer(query: str) -> str:
    """Fetches real-time web info via Wikipedia & Google News RSS without opening a browser."""
    import httpx
    import xml.etree.ElementTree as ET
    from html import unescape

    q = (query or "").strip()
    if not q:
        return "Pertanyaan pencarian web kosong."
    items: List[str] = []
    headers = {"User-Agent": "GEANZ-Jarvis/1.0"}
    try:
        # 1. Wikipedia ID summary search
        wr = httpx.get(
            "https://id.wikipedia.org/w/api.php",
            params={"action": "query", "list": "search", "srsearch": q, "format": "json", "srlimit": 2},
            headers=headers,
            timeout=8.0,
        )
        if wr.status_code == 200:
            for hit in wr.json().get("query", {}).get("search", [])[:2]:
                snip = unescape(re.sub(r"<[^>]+>", "", hit.get("snippet", ""))).strip()
                if snip:
                    items.append(f"• [Wiki] {hit.get('title')}: {snip}...")
    except Exception:
        pass

    try:
        # 2. Google News RSS search (realtime info/berita/harga)
        nr = httpx.get(
            f"https://news.google.com/rss/search?q={urllib.parse.quote_plus(q)}&hl=id&gl=ID&ceid=ID:id",
            headers=headers,
            timeout=8.0,
            follow_redirects=True,
        )
        if nr.status_code == 200:
            root = ET.fromstring(nr.text)
            for item in root.findall(".//item")[:3]:
                title = (item.findtext("title") or "").strip()
                if title:
                    items.append(f"• [Berita] {title}")
    except Exception:
        pass

    if items:
        return f"Hasil info web untuk '{q}':\n" + "\n".join(items)
    return f"Tidak ditemukan ringkasan web langsung untuk '{q}'."


def get_weather(city: str = "") -> str:
    """Fetches current weather via wttr.in."""
    import httpx

    loc = urllib.parse.quote((city or "").strip())
    url = f"https://wttr.in/{loc}?format=3&lang=id" if loc else "https://wttr.in/?format=3&lang=id"
    try:
        r = httpx.get(url, headers={"User-Agent": "curl/8.0"}, timeout=8.0, follow_redirects=True)
        txt = r.text.strip()
        if r.status_code == 200 and txt:
            return f"Cuaca saat ini: {txt}"
    except Exception as exc:
        return f"Gagal mengambil data cuaca: {exc}"
    return "Data cuaca tidak tersedia saat ini."


def open_folder(folder_name: str) -> str:
    """Opens common Windows user folders or an arbitrary directory path."""
    f = (folder_name or "").strip().lower()
    home = Path.home()
    folder_map = {
        "downloads": home / "Downloads",
        "download": home / "Downloads",
        "unduhan": home / "Downloads",
        "documents": home / "Documents",
        "dokumen": home / "Documents",
        "desktop": get_real_desktop_dir(),
        "pictures": home / "Pictures",
        "gambar": home / "Pictures",
        "music": home / "Music",
        "musik": home / "Music",
        "videos": home / "Videos",
        "video": home / "Videos",
    }
    target = folder_map.get(f, Path(folder_name.strip()))
    if not target.exists() or not target.is_dir():
        return f"Folder '{folder_name}' tidak ditemukan."
    os.startfile(str(target))
    record_opened_target("folder", "explorer")
    return f"Membuka folder: {target}"


def open_youtube_search(query: str) -> str:
    q = urllib.parse.quote_plus((query or "").strip())
    url = f"https://www.youtube.com/results?search_query={q}"
    _open_url_reuse_tab(url, "youtube")
    record_opened_target("browser", "browser")
    return f"Membuka pencarian YouTube: {query}"


def play_music(query: str) -> str:
    """Searches YouTube for the query and opens the top video directly with autoplay."""
    import re
    import httpx

    clean_q = (query or "").strip()
    clean_q = re.sub(r"\b(?:buka\s+youtube|di\s+youtube|lewat\s+youtube|dari\s+youtube)\b", " ", clean_q, flags=re.I)
    clean_q = re.sub(r"^(?:putar(?:kan)?|setel|play|lagu|musik|video)\s+", "", clean_q, flags=re.I)
    clean_q = re.sub(r"^(?:lagu|musik|video)\s+", "", clean_q, flags=re.I)
    clean_q = re.sub(r"\s+", " ", clean_q).strip()
    if not clean_q:
        return "Judul lagu atau musik belum disebutkan."
    if clean_q.lower() in ("musik", "lagu", "music", "songs", "song"):
        clean_q = "lofi chill hip hop music mix"

    if "di spotify" in clean_q.lower():
        sq = re.sub(r"\s*di\s+spotify\s*", "", clean_q, flags=re.I).strip()
        webbrowser.open(f"https://open.spotify.com/search/{urllib.parse.quote(sq)}")
        return f"Membuka pencarian Spotify untuk: {sq}"

    search_url = f"https://www.youtube.com/results?search_query={urllib.parse.quote_plus(clean_q)}"
    try:
        headers = {
            "User-Agent": (
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
            )
        }
        r = httpx.get(search_url, headers=headers, timeout=8.0, follow_redirects=True)
        # Prefer actual videoRenderer videoId so we skip channel/playlist IDs
        m = re.search(r'"videoRenderer":\{"videoId":"([a-zA-Z0-9_-]{11})"', r.text)
        if not m:
            m = re.search(r'"videoId":"([a-zA-Z0-9_-]{11})"', r.text)
        if m:
            vid = m.group(1)
            watch_url = f"https://www.youtube.com/watch?v={vid}&autoplay=1"
            reused = _open_url_reuse_tab(watch_url, "youtube")
            record_opened_target("browser", "browser")
            mode = "di tab YouTube yang sama" if reused else "di tab baru"
            return f"Memutar langsung di YouTube ({mode}): {clean_q} ({watch_url})"
    except Exception:
        pass

    _open_url_reuse_tab(search_url, "youtube")
    record_opened_target("browser", "browser")
    return f"Membuka hasil YouTube untuk: {clean_q}"


def media_command(action: str) -> str:
    act = (action or "").lower()
    # Global media VKs: 0xB3=PLAY_PAUSE, 0xB0=NEXT_TRACK, 0xB1=PREV_TRACK
    if "next" in act or "lanjut" in act:
        _send_vk(0xB0)
        return "Media: lanjut ke trek berikutnya."
    if "prev" in act or "sebelum" in act:
        _send_vk(0xB1)
        return "Media: kembali ke trek sebelumnya."
    _send_vk(0xB3)
    return "Media: play / pause."


class _MOUSEINPUT(ctypes.Structure):
    _fields_ = [
        ("dx", wintypes.LONG),
        ("dy", wintypes.LONG),
        ("mouseData", wintypes.DWORD),
        ("dwFlags", wintypes.DWORD),
        ("time", wintypes.DWORD),
        ("dwExtraInfo", ctypes.POINTER(ctypes.c_ulong)),
    ]


class _KEYBDINPUT(ctypes.Structure):
    _fields_ = [
        ("wVk", wintypes.WORD),
        ("wScan", wintypes.WORD),
        ("dwFlags", wintypes.DWORD),
        ("time", wintypes.DWORD),
        ("dwExtraInfo", ctypes.POINTER(ctypes.c_ulong)),
    ]


class _HARDWAREINPUT(ctypes.Structure):
    _fields_ = [
        ("uMsg", wintypes.DWORD),
        ("wParamL", wintypes.WORD),
        ("wParamH", wintypes.WORD),
    ]


class _INPUT_UNION(ctypes.Union):
    _fields_ = [("mi", _MOUSEINPUT), ("ki", _KEYBDINPUT), ("hi", _HARDWAREINPUT)]


class _INPUT(ctypes.Structure):
    _fields_ = [("type", wintypes.DWORD), ("union", _INPUT_UNION)]


def _set_clipboard_text(text: str) -> bool:
    try:
        res = subprocess.run(
            [
                "powershell",
                "-NoProfile",
                "-STA",
                "-Command",
                "[Console]::InputEncoding = [System.Text.Encoding]::UTF8; Set-Clipboard -Value ([Console]::In.ReadToEnd())",
            ],
            input=text,
            text=True,
            encoding="utf-8",
            capture_output=True,
            timeout=4,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        return res.returncode == 0
    except Exception:
        return False


def type_unicode_text(text: str) -> str:
    """Types arbitrary Unicode text into the currently focused Windows window (Clipboard+Ctrl+V primary, SendInput fallback)."""
    if not text:
        return "Teks untuk diketik kosong."

    if _set_clipboard_text(text):
        time.sleep(0.08)
        send_hotkey("ctrl+v")
        time.sleep(0.08)
        return f'Mengetik teks: "{text}"'

    SendInput = ctypes.windll.user32.SendInput
    INPUT_KEYBOARD = 1
    KEYEVENTF_UNICODE = 0x0004
    KEYEVENTF_KEYUP = 0x0002
    VK_RETURN = 0x0D

    sent_total = 0
    for ch in text:
        if ch == "\n":
            for flags in (0, KEYEVENTF_KEYUP):
                inp = _INPUT(type=INPUT_KEYBOARD, union=_INPUT_UNION(ki=_KEYBDINPUT(wVk=VK_RETURN, wScan=0, dwFlags=flags)))
                sent_total += SendInput(1, ctypes.byref(inp), ctypes.sizeof(_INPUT))
        else:
            code = ord(ch)
            for flags in (KEYEVENTF_UNICODE, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP):
                inp = _INPUT(type=INPUT_KEYBOARD, union=_INPUT_UNION(ki=_KEYBDINPUT(wVk=0, wScan=code, dwFlags=flags)))
                sent_total += SendInput(1, ctypes.byref(inp), ctypes.sizeof(_INPUT))
        time.sleep(0.012)
    if sent_total == 0:
        err = ctypes.windll.kernel32.GetLastError()
        return f"Gagal mengirim ketikan ke Windows (SendInput error={err})."
    return f'Mengetik teks: "{text}"'


def send_hotkey(combo: str) -> str:
    """Sends a key or shortcut like 'enter', 'ctrl+s', 'ctrl+c', 'alt+f4', 'win+d'."""
    vk_map = {
        "ctrl": 0x11,
        "alt": 0x12,
        "shift": 0x10,
        "win": 0x5B,
        "enter": 0x0D,
        "return": 0x0D,
        "tab": 0x09,
        "esc": 0x1B,
        "escape": 0x1B,
        "space": 0x20,
        "backspace": 0x08,
        "delete": 0x2E,
        "del": 0x2E,
        "insert": 0x2D,
        "home": 0x24,
        "end": 0x23,
        "pageup": 0x21,
        "pagedown": 0x22,
        "left": 0x25,
        "up": 0x26,
        "right": 0x27,
        "down": 0x28,
    }
    for ch in "abcdefghijklmnopqrstuvwxyz":
        vk_map[ch] = ord(ch.upper())
    for d in "0123456789":
        vk_map[d] = ord(d)
    for fn in range(1, 13):
        vk_map[f"f{fn}"] = 0x6F + fn

    parts = [p.strip().lower() for p in (combo or "").replace("-", "+").split("+") if p.strip()]
    vks = [vk_map[p] for p in parts if p in vk_map]
    if not vks:
        return f"Shortcut '{combo}' belum dikenali."

    SendInput = ctypes.windll.user32.SendInput
    for vk in vks:
        inp = _INPUT(type=1, union=_INPUT_UNION(ki=_KEYBDINPUT(wVk=vk, wScan=0, dwFlags=0)))
        SendInput(1, ctypes.byref(inp), ctypes.sizeof(_INPUT))
    for vk in reversed(vks):
        inp = _INPUT(type=1, union=_INPUT_UNION(ki=_KEYBDINPUT(wVk=vk, wScan=0, dwFlags=0x0002)))
        SendInput(1, ctypes.byref(inp), ctypes.sizeof(_INPUT))
    return f"Menekan tombol: {combo}"


def focus_window(title_query: str) -> str:
    q = (title_query or "").strip().lower()
    if not q:
        return "Nama jendela yang ingin difokuskan kosong."
    user32 = ctypes.windll.user32
    found_hwnd = []

    EnumWindowsProc = ctypes.WINFUNCTYPE(ctypes.c_bool, wintypes.HWND, wintypes.LPARAM)

    def _cb(hwnd, _lparam):
        if user32.IsWindowVisible(hwnd):
            length = user32.GetWindowTextLengthW(hwnd)
            if length > 0:
                r = wintypes.RECT()
                user32.GetWindowRect(hwnd, ctypes.byref(r))
                if (r.right - r.left) < 120 or (r.bottom - r.top) < 80:
                    return True
                buf = ctypes.create_unicode_buffer(length + 1)
                user32.GetWindowTextW(hwnd, buf, length + 1)
                title = buf.value
                if q in title.lower():
                    found_hwnd.append((hwnd, title))
                    return False
        return True

    user32.EnumWindows(EnumWindowsProc(_cb), 0)
    if not found_hwnd:
        return f"Jendela '{title_query}' belum ditemukan."
    hwnd, title = found_hwnd[0]
    k32 = ctypes.windll.kernel32
    fg_hwnd = user32.GetForegroundWindow()
    cur_tid = k32.GetCurrentThreadId()
    fg_tid = user32.GetWindowThreadProcessId(fg_hwnd, None) if fg_hwnd else 0
    tgt_tid = user32.GetWindowThreadProcessId(hwnd, None)

    attached_fg = False
    attached_tgt = False
    try:
        if fg_tid and fg_tid != cur_tid:
            attached_fg = bool(user32.AttachThreadInput(cur_tid, fg_tid, True))
        if tgt_tid and tgt_tid != cur_tid:
            attached_tgt = bool(user32.AttachThreadInput(cur_tid, tgt_tid, True))
        # Press & release Alt briefly to satisfy Windows foreground lock
        user32.keybd_event(0x12, 0, 0, 0)
        user32.keybd_event(0x12, 0, 2, 0)
        user32.ShowWindow(hwnd, 9)  # SW_RESTORE
        user32.SwitchToThisWindow(hwnd, True)
        user32.BringWindowToTop(hwnd)
        user32.SetForegroundWindow(hwnd)
        user32.SetFocus(hwnd)
    finally:
        if attached_fg:
            user32.AttachThreadInput(cur_tid, fg_tid, False)
        if attached_tgt:
            user32.AttachThreadInput(cur_tid, tgt_tid, False)
    return f"Fokus diarahkan ke: {title}"


def click_focused_window_center() -> None:
    """Clicks the center of the foreground window so text editors receive cursor focus."""
    user32 = ctypes.windll.user32
    hwnd = user32.GetForegroundWindow()
    if not hwnd:
        return
    r = wintypes.RECT()
    if user32.GetWindowRect(hwnd, ctypes.byref(r)):
        cx = (r.left + r.right) // 2
        cy = (r.top + r.bottom) // 2
        if cx > 0 and cy > 0:
            user32.SetCursorPos(cx, cy)
            user32.mouse_event(0x0002, 0, 0, 0, 0)  # MOUSEEVENTF_LEFTDOWN
            user32.mouse_event(0x0004, 0, 0, 0, 0)  # MOUSEEVENTF_LEFTUP


def create_desktop_file(filename: str, content: str) -> str:
    safe_name = "".join(c for c in (filename or "catatan.txt") if c not in r'<>:"/\|?*').strip() or "catatan.txt"
    if "." not in safe_name:
        safe_name += ".txt"
    desktop = get_real_desktop_dir()
    desktop.mkdir(parents=True, exist_ok=True)
    target = desktop / safe_name
    target.write_text(content, encoding="utf-8")
    return f"File dibuat di {desktop.name}: {target.name} ({target})"


def lock_screen() -> str:
    ctypes.windll.user32.LockWorkStation()
    return "Layar laptop dikunci."


def schedule_shutdown(minutes: int = 0) -> str:
    mins = int(minutes)
    secs = 25 if mins <= 0 else mins * 60
    res = subprocess.run(
        ["shutdown", "/s", "/t", str(secs)],
        capture_output=True,
        text=True,
        timeout=6,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    if res.returncode == 1190:
        # Cancel existing pending shutdown before applying new countdown cleanly
        subprocess.run(["shutdown", "/a"], capture_output=True, timeout=4, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        res = subprocess.run(["shutdown", "/s", "/t", str(secs)], capture_output=True, text=True, timeout=6, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    if res.returncode != 0:
        err = (res.stderr or res.stdout or "").strip()
        return f"Gagal menjadwalkan shutdown: {err or f'kode {res.returncode}'}"
    if secs < 60:
        return f"Laptop akan dimatikan dalam {secs} detik. Bilang 'batal shutdown' jika ingin membatalkan."
    return f"Laptop dijadwalkan mati dalam {mins} menit. Bilang 'batal shutdown' untuk membatalkan."


def cancel_shutdown() -> str:
    res = subprocess.run(
        ["shutdown", "/a"],
        capture_output=True,
        text=True,
        timeout=6,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    if res.returncode != 0:
        return "Tidak ada jadwal shutdown aktif yang perlu dibatalkan."
    return "Jadwal shutdown dibatalkan."


_APPS_CACHE: Dict[str, Any] = {"ts": 0.0, "apps": []}
_APPS_CACHE_LOCK = threading.Lock()
_APPS_CACHE_FILE = DATA_DIR / "apps_cache.json"


def _normalize_app_name(name: str) -> str:
    s = re.sub(r"[^a-z0-9]+", " ", (name or "").lower()).strip()
    return re.sub(r"\s+", " ", s)


def discover_installed_apps(force_refresh: bool = False) -> List[Dict[str, str]]:
    """Discovers installed Windows apps from Start Menu, Desktop, Registry App Paths, and Microsoft Store."""
    now = time.time()
    with _APPS_CACHE_LOCK:
        if not force_refresh and _APPS_CACHE["apps"] and (now - float(_APPS_CACHE["ts"])) < 600:
            return list(_APPS_CACHE["apps"])
        if not force_refresh and _APPS_CACHE_FILE.exists():
            try:
                saved = json.loads(_APPS_CACHE_FILE.read_text(encoding="utf-8"))
                if isinstance(saved, dict) and (now - float(saved.get("ts", 0))) < 600 and saved.get("apps"):
                    _APPS_CACHE["ts"] = float(saved["ts"])
                    _APPS_CACHE["apps"] = saved["apps"]
                    return list(saved["apps"])
            except Exception:
                pass

    apps: List[Dict[str, str]] = []
    seen_keys = set()

    def _add(name: str, launch_type: str, target: str) -> None:
        clean_name = (name or "").strip()
        if not clean_name or not target:
            return
        low_n = clean_name.lower()
        if any(skip in low_n for skip in ("uninstall", "readme", "help", "manual", "website", "changelog")):
            return
        key = (low_n, launch_type)
        if key in seen_keys:
            return
        seen_keys.add(key)
        apps.append({"name": clean_name, "norm": _normalize_app_name(clean_name), "type": launch_type, "target": target})

    # 1. Start Menu & Desktop shortcuts (.lnk, .url, .appref-ms)
    appdata = os.environ.get("APPDATA", "").strip()
    shortcut_dirs = [
        Path(os.environ.get("PROGRAMDATA", r"C:\ProgramData")) / "Microsoft" / "Windows" / "Start Menu" / "Programs",
        *([Path(appdata) / "Microsoft" / "Windows" / "Start Menu" / "Programs"] if appdata else []),
        get_real_desktop_dir(),
        Path(os.environ.get("PUBLIC", r"C:\Users\Public")) / "Desktop",
    ]
    for sd in shortcut_dirs:
        if sd.exists() and sd.is_dir():
            for ext in ("*.lnk", "*.appref-ms", "*.url"):
                for item in sd.rglob(ext):
                    _add(item.stem, "shortcut", str(item))

    # 2. Windows Registry App Paths
    try:
        import winreg
        for hive in (winreg.HKEY_LOCAL_MACHINE, winreg.HKEY_CURRENT_USER):
            for sub in (r"SOFTWARE\Microsoft\Windows\CurrentVersion\App Paths", r"SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\App Paths"):
                try:
                    with winreg.OpenKey(hive, sub) as k:
                        idx = 0
                        while True:
                            try:
                                sub_name = winreg.EnumKey(k, idx)
                                idx += 1
                                with winreg.OpenKey(k, sub_name) as sk:
                                    val, _ = winreg.QueryValueEx(sk, "")
                                    exe_path = str(val or "").strip().strip('"')
                                    if exe_path and Path(exe_path).exists():
                                        _add(Path(sub_name).stem, "exe", exe_path)
                            except OSError:
                                break
                except OSError:
                    continue
    except Exception:
        pass

    # 3. Microsoft Store / UWP / StartApps (shell:AppsFolder)
    try:
        res = subprocess.run(
            [
                "powershell",
                "-NoProfile",
                "-Command",
                "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8; Get-StartApps | Select-Object Name, AppID | ConvertTo-Json -Compress",
            ],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=8,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        if res.returncode == 0 and (res.stdout or "").strip():
            raw = json.loads(res.stdout.strip())
            if isinstance(raw, dict):
                raw = [raw]
            for entry in raw:
                n = str(entry.get("Name") or "").strip()
                aid = str(entry.get("AppID") or "").strip()
                if n and aid:
                    _add(n, "uwp", f"shell:AppsFolder\\{aid}")
    except Exception:
        pass

    with _APPS_CACHE_LOCK:
        _APPS_CACHE["ts"] = now
        _APPS_CACHE["apps"] = apps
        try:
            DATA_DIR.mkdir(parents=True, exist_ok=True)
            _APPS_CACHE_FILE.write_text(json.dumps({"ts": now, "apps": apps}, ensure_ascii=False), encoding="utf-8")
        except Exception:
            pass
    return apps


def list_installed_apps(query: str = "", force_refresh: bool = False) -> str:
    apps = discover_installed_apps(force_refresh=force_refresh)
    q = _normalize_app_name(query)
    if q:
        matched = [a["name"] for a in apps if q in a["norm"] or all(tok in a["norm"] for tok in q.split())]
    else:
        matched = [a["name"] for a in apps]
    unique_names = list(dict.fromkeys(matched))
    if not unique_names:
        return f"Tidak ditemukan aplikasi yang cocok dengan '{query}'."
    shown = unique_names[:35]
    more = f"\n(+{len(unique_names) - 35} aplikasi lainnya)" if len(unique_names) > 35 else ""
    return f"Aplikasi terinstal ({len(unique_names)}):\n• " + "\n• ".join(shown) + more


def _launch_app_entry(entry: Dict[str, str]) -> Tuple[bool, str]:
    try:
        if entry["type"] in ("shortcut", "exe"):
            os.startfile(entry["target"])
            return True, f"Membuka aplikasi: {entry['name']}."
        if entry["type"] == "uwp":
            subprocess.Popen(["explorer.exe", entry["target"]], creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            return True, f"Membuka aplikasi: {entry['name']}."
    except Exception as exc:
        return False, f"Gagal membuka {entry['name']}: {exc}"
    return False, f"Tipe aplikasi tidak dikenal: {entry['name']}."


def _find_best_installed_app(query: str) -> Tuple[Optional[Dict[str, str]], List[str]]:
    q_norm = _normalize_app_name(query)
    if not q_norm:
        return None, []
    apps = discover_installed_apps()
    q_compact = q_norm.replace(" ", "")
    q_tokens = q_norm.split()

    scored: List[Tuple[float, Dict[str, str]]] = []
    for app in apps:
        norm = app["norm"]
        compact = norm.replace(" ", "")
        if not norm:
            continue
        score = 0.0
        if norm == q_norm or compact == q_compact:
            score = 100.0
        elif norm.startswith(q_norm) or compact.startswith(q_compact):
            score = 90.0 - min(len(norm) - len(q_norm), 20) * 0.1
        elif q_norm in norm or q_compact in compact:
            score = 80.0 - min(len(norm) - len(q_norm), 25) * 0.1
        elif len(q_tokens) > 1 and all(tok in norm for tok in q_tokens):
            score = 75.0
        else:
            ratio = difflib.SequenceMatcher(None, q_compact, compact).ratio()
            if ratio >= 0.72:
                score = ratio * 70.0
        # Slight preference for Start Menu / desktop shortcuts over generic UWP wrappers
        if score > 0 and app["type"] == "shortcut":
            score += 0.5
        if score > 0:
            scored.append((score, app))

    if not scored:
        return None, []
    scored.sort(key=lambda x: x[0], reverse=True)
    best_score, best_app = scored[0]
    suggestions = list(dict.fromkeys(x[1]["name"] for x in scored[:4]))
    if best_score >= 60.0:
        return best_app, suggestions
    return None, suggestions


def open_target(target: str) -> str:
    t = (target or "").strip().rstrip(".!?…,:;").strip().lower()
    m_br = re.match(
        r"^(.+?)\s+(?:di|pakai|pake|lewat|via)\s+(brave|chrome|google chrome|edge|microsoft edge|firefox)(?:\s+(?:dong|deh|sih|ya|yah|aja|saja|lah|plis|please))?\s*$",
        t,
    )
    if m_br:
        return open_url_in_browser(m_br.group(1).strip(), m_br.group(2).strip())

    url_map = {
        "youtube": "https://www.youtube.com",
        "yt": "https://www.youtube.com",
        "spotify": "https://open.spotify.com",
        "whatsapp": "https://web.whatsapp.com",
        "wa": "https://web.whatsapp.com",
        "telegram": "https://web.telegram.org",
        "gmail": "https://mail.google.com",
        "google": "https://www.google.com",
        "github": "https://github.com",
        "instagram": "https://www.instagram.com",
        "tiktok": "https://www.tiktok.com",
        "chatgpt": "https://chatgpt.com",
        "gemini": "https://gemini.google.com",
    }
    if t.startswith("http://") or t.startswith("https://"):
        webbrowser.open(t)
        return f"Membuka {t}."

    app_map = {
        "vscode": "code",
        "vs code": "code",
        "code": "code",
        "notepad": "notepad.exe",
        "calc": "calc.exe",
        "kalkulator": "calc.exe",
        "paint": "mspaint.exe",
        "mspaint": "mspaint.exe",
        "explorer": "explorer.exe",
        "file explorer": "explorer.exe",
        "cmd": "cmd.exe",
        "powershell": "powershell.exe",
        "terminal": "wt.exe",
        "chrome": "chrome.exe",
        "edge": "msedge.exe",
        "excel": "excel.exe",
        "word": "winword.exe",
        "powerpoint": "powerpnt.exe",
        "task manager": "taskmgr.exe",
        "settings": "ms-settings:",
        "pengaturan": "ms-settings:",
        "kamera": "microsoft.windows.camera:",
        "camera": "microsoft.windows.camera:",
        "store": "ms-windows-store:",
        "microsoft store": "ms-windows-store:",
        "snipping tool": "snippingtool.exe",
        "control panel": "control.exe",
        "device manager": "devmgmt.msc",
    }
    prefer_app = any(w in t.split() for w in ("aplikasi", "app", "program", "software"))
    t_clean = re.sub(
        r"\b(aplikasi|app|program|software|di laptop|laptop|di pc|pc|tolong|dong|deh|nih|sih|yah|yaa?|lah|kah|plis|please|aja|sekarang|coba)\b",
        "",
        t,
    ).strip()
    t_clean = re.sub(r"\s+", " ", t_clean)
    if t_clean:
        t = t_clean

    # 1. If user explicitly asked for an app ("buka aplikasi ..."), search installed desktop/Store apps FIRST
    if prefer_app and t_clean:
        best_app, _ = _find_best_installed_app(t_clean)
        if best_app:
            ok, msg = _launch_app_entry(best_app)
            if ok:
                return msg

    # 2. Check built-in app_map (only launch if URI scheme or actually exists in PATH)
    for k in (t, t_clean):
        if k in app_map:
            exe = app_map[k]
            try:
                if exe.endswith(":"):
                    os.startfile(exe)
                    record_opened_target("app", k)
                    return f"Membuka aplikasi: {exe}."
                resolved = shutil.which(exe) or shutil.which(exe.replace(".exe", ""))
                if resolved:
                    subprocess.Popen([resolved])
                    record_opened_target("app", Path(resolved).stem.lower())
                    return f"Membuka aplikasi: {exe}."
            except Exception:
                pass
        if k in url_map and not prefer_app:
            if k in ("youtube", "yt"):
                reused = _open_url_reuse_tab(url_map[k], "youtube")
                record_opened_target("browser", "browser")
                return "Fokus ke tab YouTube yang sudah ada." if reused else f"Membuka {url_map[k]} di browser."
            webbrowser.open(url_map[k])
            record_opened_target("browser", "browser")
            return f"Membuka {url_map[k]} di browser."

    # 3. Search full Windows installed apps catalog (Start Menu, Desktop, Registry App Paths, Microsoft Store)
    best_app, suggestions = _find_best_installed_app(t_clean or t)
    if best_app:
        ok, msg = _launch_app_entry(best_app)
        if ok:
            record_opened_target("app", best_app.get("norm", t_clean or t))
            return msg

    # 4. Direct executable / full path check (never silently lie with shell=True)
    raw_target = target.strip().strip('"')
    if raw_target.endswith(":") or Path(raw_target).exists():
        try:
            os.startfile(raw_target)
            return f"Membuka: {raw_target}."
        except Exception as exc:
            return f"Gagal membuka {target}: {exc}"
    found_bin = shutil.which(raw_target)
    if found_bin:
        try:
            subprocess.Popen([found_bin])
            return f"Membuka aplikasi: {Path(found_bin).name}."
        except Exception as exc:
            return f"Gagal membuka {target}: {exc}"

    if suggestions:
        return f"Aplikasi '{target}' tidak ditemukan. Mungkin maksudmu: {', '.join(suggestions)}?"
    return f"Aplikasi '{target}' tidak ditemukan di laptop."


def list_open_windows() -> str:
    user32 = ctypes.windll.user32
    titles: List[str] = []

    @ctypes.WINFUNCTYPE(ctypes.c_bool, wintypes.HWND, wintypes.LPARAM)
    def _enum_cb(hwnd, _lparam):
        if not user32.IsWindowVisible(hwnd):
            return True
        length = user32.GetWindowTextLengthW(hwnd)
        if length <= 0:
            return True
        buf = ctypes.create_unicode_buffer(length + 1)
        user32.GetWindowTextW(hwnd, buf, length + 1)
        title = buf.value.strip()
        if not title or title in ("Program Manager", "Settings", "Windows Input Experience"):
            return True
        rect = wintypes.RECT()
        user32.GetWindowRect(hwnd, ctypes.byref(rect))
        if (rect.right - rect.left) >= 120 and (rect.bottom - rect.top) >= 80:
            titles.append(title)
        return True

    user32.EnumWindows(_enum_cb, 0)
    unique = list(dict.fromkeys(titles))
    if not unique:
        return "Tidak ada jendela aplikasi aktif yang terdeteksi."
    return "Jendela yang sedang terbuka:\n• " + "\n• ".join(unique[:20])


def get_active_window_title() -> str:
    user32 = ctypes.windll.user32
    hwnd = user32.GetForegroundWindow()
    if not hwnd:
        return ""
    length = user32.GetWindowTextLengthW(hwnd)
    if length <= 0:
        return ""
    buf = ctypes.create_unicode_buffer(length + 1)
    user32.GetWindowTextW(hwnd, buf, length + 1)
    return buf.value.strip()


def manage_window(action: str, target: str = "") -> str:
    act = (action or "").strip().lower()
    if act in ("minimize_all", "desktop", "show_desktop"):
        try:
            subprocess.run(
                ["powershell", "-NoProfile", "-Command", "(New-Object -ComObject Shell.Application).MinimizeAll()"],
                capture_output=True,
                timeout=4,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            return "Semua jendela sudah diminimize (tampilan Desktop)."
        except Exception as exc:
            return f"Gagal minimize semua jendela: {exc}"

    if act == "close_all_safe":
        user32 = ctypes.windll.user32
        skip_titles = ("jarvis", "geanz", "desktop_hud", "antigravity", "whatsapp", "claude", "pengalaman input", "program manager", "command palette", "powertoys", "nxdock", "nexus", "menambahkan semua aplikasi")
        skip_procs = {"python.exe", "pythonw.exe", "nexus.exe", "antigravity.exe", "explorer.exe", "dwm.exe", "shellexperiencehost.exe", "startmenuexperiencehost.exe", "textinputhost.exe"}
        closed_titles: List[str] = []

        @ctypes.WINFUNCTYPE(ctypes.c_bool, wintypes.HWND, wintypes.LPARAM)
        def _close_cb(hwnd, _lparam):
            if not user32.IsWindowVisible(hwnd):
                return True
            length = user32.GetWindowTextLengthW(hwnd)
            if length <= 0:
                return True
            buf = ctypes.create_unicode_buffer(length + 1)
            user32.GetWindowTextW(hwnd, buf, length + 1)
            title = buf.value.strip()
            tl = title.lower()
            if not title or any(s in tl for s in skip_titles):
                return True
            pid = wintypes.DWORD(0)
            user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
            pname = ""
            try:
                pname = psutil.Process(int(pid.value)).name().lower()
            except Exception:
                pass
            if pname in skip_procs:
                return True
            user32.PostMessageW(hwnd, 0x0010, 0, 0)
            closed_titles.append(title)
            return True

        user32.EnumWindows(_close_cb, 0)
        return (
            f"Menutup {len(closed_titles)} jendela aplikasi: {', '.join(closed_titles[:5])}."
            if closed_titles
            else "Tidak ada jendela aplikasi lain yang perlu ditutup."
        )

    q = (target or "").strip().lower()
    if not q:
        return "Sebutkan nama jendela/aplikasi yang ingin diatur."

    user32 = ctypes.windll.user32
    sw_map = {"minimize": 6, "maximize": 3, "restore": 9}
    matches: List[Tuple[int, str]] = []

    @ctypes.WINFUNCTYPE(ctypes.c_bool, wintypes.HWND, wintypes.LPARAM)
    def _enum_cb(hwnd, _lparam):
        if not user32.IsWindowVisible(hwnd):
            return True
        length = user32.GetWindowTextLengthW(hwnd)
        if length <= 0:
            return True
        buf = ctypes.create_unicode_buffer(length + 1)
        user32.GetWindowTextW(hwnd, buf, length + 1)
        title = buf.value.strip()
        if q in title.lower():
            matches.append((hwnd, title))
        return True

    user32.EnumWindows(_enum_cb, 0)
    if not matches:
        return f"Jendela dengan judul '{target}' tidak ditemukan."
    hwnd, title = matches[0]
    if act == "close":
        user32.PostMessageW(hwnd, 0x0010, 0, 0)  # WM_CLOSE
        return f"Menutup jendela: {title}."
    sw = sw_map.get(act, 9)
    user32.ShowWindow(hwnd, sw)
    if act in ("maximize", "restore"):
        user32.SetForegroundWindow(hwnd)
    return f"Jendela '{title}' di-{act}."


def sleep_pc() -> str:
    try:
        subprocess.Popen(["rundll32.exe", "powrprof.dll,SetSuspendState", "0,1,0"])
        return "Laptop masuk ke mode Sleep."
    except Exception as exc:
        return f"Gagal masuk mode Sleep: {exc}"


def restart_pc(minutes: int = 1) -> str:
    secs = max(5, int(minutes) * 60)
    res = subprocess.run(
        ["shutdown", "/r", "/t", str(secs)],
        capture_output=True,
        text=True,
        timeout=6,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    if res.returncode != 0:
        err = (res.stderr or res.stdout or "").strip()
        return f"Gagal menjadwalkan restart: {err or f'kode {res.returncode}'}"
    return f"Restart dijadwalkan dalam {minutes} menit ({secs} detik)."


def empty_recycle_bin() -> str:
    try:
        # SHERB_NOCONFIRMATION | SHERB_NOPROGRESSUI | SHERB_NOSOUND = 0x7
        ctypes.windll.shell32.SHEmptyRecycleBinW(None, None, 0x00000007)
        return "Recycle Bin sudah dikosongkan."
    except Exception as exc:
        return f"Gagal mengosongkan Recycle Bin: {exc}"


def get_wifi_status() -> str:
    try:
        res = subprocess.run(
            ["netsh", "wlan", "show", "interfaces"],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=5,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        out = res.stdout or ""
        ssid = re.search(r"^\s*SSID\s*:\s*(.+)$", out, re.MULTILINE)
        state = re.search(r"^\s*State\s*:\s*(.+)$", out, re.MULTILINE)
        sig = re.search(r"^\s*Signal\s*:\s*(.+)$", out, re.MULTILINE)
        if ssid and state:
            return f"WiFi: {state.group(1).strip()} | SSID: {ssid.group(1).strip()} | Sinyal: {sig.group(1).strip() if sig else '-'}."
        return "WiFi tidak terhubung atau adapter mati."
    except Exception as exc:
        return f"Gagal cek WiFi: {exc}"


def read_clipboard() -> str:
    try:
        res = subprocess.run(
            ["powershell", "-NoProfile", "-Command", "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8; Get-Clipboard"],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=4,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        txt = (res.stdout or "").strip()
        return f"Isi clipboard:\n{txt[:1000]}" if txt else "Clipboard saat ini kosong."
    except Exception as exc:
        return f"Gagal membaca clipboard: {exc}"


def scroll_screen(direction: str = "down", clicks: int = 5) -> str:
    delta = -120 * max(1, min(20, int(clicks))) if direction.lower() in ("down", "bawah") else 120 * max(1, min(20, int(clicks)))
    inp = _INPUT(type=0, union=_INPUT_UNION(mi=_MOUSEINPUT(dwFlags=0x0800, mouseData=wintypes.DWORD(delta & 0xFFFFFFFF))))
    ctypes.windll.user32.SendInput(1, ctypes.byref(inp), ctypes.sizeof(_INPUT))
    return f"Scroll ke {'bawah' if delta < 0 else 'atas'} ({abs(clicks)} langkah)."


def list_top_processes(limit: int = 8) -> str:
    procs = []
    for p in psutil.process_iter(["name", "memory_info"]):
        try:
            mem_mb = (p.info["memory_info"].rss or 0) / (1024 * 1024)
            if mem_mb >= 20:
                procs.append((p.info["name"], round(mem_mb, 1)))
        except Exception:
            continue
    procs.sort(key=lambda x: x[1], reverse=True)
    top = procs[:limit]
    if not top:
        return "Tidak ada data proses."
    return "Proses paling boros RAM:\n" + "\n".join(f"• {name}: {mb} MB" for name, mb in top)


def run_powershell(command: str) -> str:
    """Executes a PowerShell command on Windows with destructive-command guardrails."""
    cmd = (command or "").strip()
    if not cmd:
        return "Perintah PowerShell kosong."
    try:
        import geanz_core as _rs_core

        ok, reason = _rs_core.validate_powershell(cmd)
        if not ok:
            return reason or "Perintah diblokir demi keamanan sistem inti Windows."
    except Exception:
        pass

    if "`" in cmd or "\0" in cmd:
        return "Perintah diblokir: karakter escape backtick tidak diizinkan."

    low = re.sub(r"\s+", " ", cmd.lower())
    for raw_tok in re.split(r"[\s;]+", low):
        tok = raw_tok.strip("\"'")
        if len(tok) >= 2 and (tok in ("-e", "-ec") or (len(tok) >= 3 and "-encodedcommand".startswith(tok))):
            return "Perintah diblokir: EncodedCommand PowerShell tidak diizinkan."

    blocked_patterns = (
        r"\bformat-volume\b",
        r"\bclear-disk\b",
        r"\bstop-computer\b",
        r"\brestart-computer\b",
        r"\b(?:format|cipher\s+/w)\s+[a-z]:",
        r"\b(?:remove-item|rm|ri|del|erase|rd|rmdir)\b.*\b(?:[a-z]:\\(?:windows|system32|program|users)|\*|$)",
        r"(?:^|\s)-(?:e|ec|en|enc|encodedcommand)\b",
        r"\b(?:iex|invoke-expression|invoke-command|icm|invoke-webrequest|iwr|invoke-restmethod|irm|downloadstring|downloadfile|certutil|bitsadmin|mshta|rundll32|regsvr32|schtasks|wmic|add-type|clear-eventlog|set-mppreference|add-mppreference)\b",
        r"\bcmd(?:\.exe)?\s*/[ck]\b",
        r"\bnet\s+(?:user|localgroup)\b",
        r"(?:config\.json|config_test\.json|\.local_hud_token|tls_key\.pem|jarvis\.db|\.env\b)",
        r"\[system\.",
        r"\breg\s+(?:add|delete)\s+hk(?:lm|cu|cr)\\",
    )
    if any(re.search(pat, low, flags=re.I) for pat in blocked_patterns):
        return "Perintah diblokir demi keamanan sistem inti Windows."
    try:
        env = {**os.environ, "PYTHONUTF8": "1"}
        res = subprocess.run(
            ["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", cmd],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=45,
            env=env,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        out = (res.stdout or "").strip()
        err = (res.stderr or "").strip()
        if res.returncode == 0:
            return out[:1200] if out else "Perintah PowerShell selesai dijalankan."
        return f"PowerShell error ({res.returncode}): {(err or out)[:800]}"
    except subprocess.TimeoutExpired:
        return "Perintah PowerShell melewati batas waktu 45 detik."
    except Exception as exc:
        return f"Gagal menjalankan PowerShell: {exc}"


_CLOSE_ALIASES = {
    "browser": ["brave", "chrome", "msedge", "firefox", "opera", "vivaldi", "arc"],
    "semua browser": ["brave", "chrome", "msedge", "firefox", "opera", "vivaldi", "arc"],
    "peramban": ["brave", "chrome", "msedge", "firefox", "opera"],
    "brave": ["brave"],
    "brave browser": ["brave"],
    "chrome": ["chrome"],
    "kamera": ["windowscamera", "camera"],
    "camera": ["windowscamera", "camera"],
    "croms": ["chrome"],
    "crome": ["chrome"],
    "krom": ["chrome"],
    "google chrome": ["chrome"],
    "kalkulator": ["calculatorapp", "calc"],
    "calculator": ["calculatorapp", "calc"],
    "pengaturan": ["systemsettings"],
    "settings": ["systemsettings"],
    "notepad": ["notepad"],
    "catatan": ["notepad"],
    "word": ["winword"],
    "microsoft word": ["winword"],
    "excel": ["excel"],
    "microsoft excel": ["excel"],
    "powerpoint": ["powerpnt"],
    "ppt": ["powerpnt"],
    "vscode": ["code"],
    "vs code": ["code"],
    "code": ["code"],
    "edge": ["msedge"],
    "microsoft edge": ["msedge"],
    "firefox": ["firefox"],
    "mozilla": ["firefox"],
    "paint": ["mspaint"],
    "terminal": ["windowsterminal", "wt"],
    "cmd": ["cmd"],
    "powershell": ["powershell", "pwsh"],
    "spotify": ["spotify"],
    "discord": ["discord"],
    "telegram": ["telegram"],
    "whatsapp": ["whatsapp"],
    "wa": ["whatsapp"],
    "explorer": ["cabinetwclass_explorer"],
    "file explorer": ["cabinetwclass_explorer"],
    "folder": ["cabinetwclass_explorer"],
}


def _clean_close_target(name: str) -> str:
    s = (name or "").strip().lower().rstrip(".!?…,:;")
    s = re.sub(
        r"\b(?:kembali|ulang|lagi|dong|deh|sih|yah?|aja|saja|lah|nih|tolong|coba|plis|please|"
        r"aplikasi|app|program|software|jendela|window|tab|yang|yg|terbuka|aktif|sedang|"
        r"barusan|tadi|baru|sekarang|itu|ini|kamu|kau|anda|aku|saya|kita|lu|dia|"
        r"buka|membuka|dibuka|nyalakan|jalankan|sebelumnya)\b",
        " ",
        s,
    )
    return re.sub(r"\s+", " ", s).strip()


def _proc_matches_target(pname: str, targets: List[str]) -> bool:
    stem = pname[:-4] if pname.endswith(".exe") else pname
    for t in targets:
        if not t or t == "cabinetwclass_explorer":
            continue
        if len(t) <= 4:
            if stem == t or stem.startswith(t + "_") or stem.startswith(t + " "):
                return True
        else:
            if t in stem:
                return True
    return False


def close_process(name: str) -> str:
    raw_low = (name or "").strip().lower()
    if not raw_low:
        return "Nama aplikasi yang mau ditutup belum jelas."

    # 1. Explicit YouTube / active tab request
    q = _clean_close_target(raw_low)
    if not q or q in ("terakhir", "barusan", "kembali", "semua"):
        last = get_last_opened_target()
        if last and last.get("name"):
            q = last["name"].lower()
        else:
            return "Tidak ada aplikasi baru dibuka yang tercatat untuk ditutup kembali."

    if q in ("youtube", "yt", "tab youtube", "tab"):
        if "youtube" in q or "yt" in q:
            res = focus_window("youtube")
            if res.startswith("Fokus diarahkan ke:"):
                time.sleep(0.15)
                send_hotkey("ctrl+w")
                return "Tab YouTube ditutup."
        # Fallback: close active browser tab if Brave/Chrome/Edge is open
        for br in ("brave", "chrome", "edge"):
            r_br = focus_window(br)
            if r_br.startswith("Fokus diarahkan ke:"):
                time.sleep(0.15)
                send_hotkey("ctrl+w")
                return f"Menutup tab aktif di {br.title()}."
        media_command("pause")
        return "Tidak ada tab YouTube aktif; media dijeda."

    targets = list(_CLOSE_ALIASES.get(q) or [q])
    # Also expand alias cleanly onto a copy without mutating _CLOSE_ALIASES
    for k_alias, vals in _CLOSE_ALIASES.items():
        if k_alias == q or f" {k_alias} " in f" {q} ":
            for v in vals:
                if v not in targets:
                    targets.append(v)

    # 2. Gracefully close matching visible top-level windows first (preserves browser session cleanly)
    user32 = ctypes.windll.user32
    closed_win_titles: List[str] = []
    skip_titles = ("antigravity", "geanz", "jarvis", "program manager", "nxdock", "nexus", "menambahkan semua aplikasi")
    never_kill_procs = {"python.exe", "pythonw.exe", "nexus.exe", "antigravity.exe"}

    @ctypes.WINFUNCTYPE(ctypes.c_bool, wintypes.HWND, wintypes.LPARAM)
    def _close_match_cb(hwnd, _lparam):
        if not user32.IsWindowVisible(hwnd):
            return True
        length = user32.GetWindowTextLengthW(hwnd)
        if length <= 0:
            return True
        buf = ctypes.create_unicode_buffer(length + 1)
        user32.GetWindowTextW(hwnd, buf, length + 1)
        title = buf.value.strip()
        tl = title.lower()
        if not title or any(sk in tl for sk in skip_titles):
            return True
        cls_buf = ctypes.create_unicode_buffer(128)
        user32.GetClassNameW(hwnd, cls_buf, 128)
        cls_name = cls_buf.value.strip().lower()
        pid = wintypes.DWORD(0)
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        pname = ""
        pcmd = ""
        try:
            proc_obj = psutil.Process(int(pid.value))
            pname = proc_obj.name().lower()
            pcmd = " ".join(proc_obj.cmdline()).lower()
        except Exception:
            pass
        if "wa_profile" in pcmd or "browser_agent_profile" in pcmd or "geanz-jarvis" in pcmd or pname in never_kill_procs:
            return True

        matched = False
        if "cabinetwclass_explorer" in targets and cls_name == "cabinetwclass":
            matched = True
        elif (re.search(rf"\b{re.escape(q)}\b", tl) if len(q) < 4 else q in tl) or _proc_matches_target(pname, targets):
            matched = True
        if matched:
            user32.PostMessageW(hwnd, 0x0010, 0, 0)  # WM_CLOSE
            closed_win_titles.append(title)
        return True

    user32.EnumWindows(_close_match_cb, 0)
    if closed_win_titles:
        time.sleep(0.55)

    # 3. Terminate any remaining processes belonging to the closed app (never kill protected or shell explorer.exe)
    is_explorer_only = targets == ["cabinetwclass_explorer"]
    closed_procs = 0
    if not is_explorer_only:
        victim_procs: List[psutil.Process] = []
        for p in psutil.process_iter(["pid", "name", "cmdline"]):
            try:
                pname = (p.info["name"] or "").lower()
                if pname in PROTECTED_PROCESSES or pname in never_kill_procs or pname == "explorer.exe":
                    continue
                cmd_joined = " ".join(p.info.get("cmdline") or []).lower()
                if "geanz-jarvis" in cmd_joined or "desktop_hud" in cmd_joined or "wa_profile" in cmd_joined or "browser_agent_profile" in cmd_joined:
                    continue
                if _proc_matches_target(pname, targets):
                    p.terminate()
                    victim_procs.append(p)
                    closed_procs += 1
            except Exception:
                pass
        if victim_procs:
            _, alive = psutil.wait_procs(victim_procs, timeout=1.3)
            for p_left in alive:
                try:
                    p_left.kill()
                except Exception:
                    pass

    if closed_win_titles or closed_procs:
        record_opened_target("app", q)
        unique_wins = list(dict.fromkeys(closed_win_titles))
        win_part = f"{len(unique_wins)} jendela ({', '.join(unique_wins[:3])})" if unique_wins else ""
        proc_part = f"{closed_procs} proses" if closed_procs else ""
        detail = " & ".join(x for x in (win_part, proc_part) if x)
        return f"Berhasil menutup '{q}': {detail}."

    return f"Tidak ada jendela atau proses aktif '{q}' yang sedang berjalan."


def _find_uninstall_entries(app_query: str) -> List[Dict[str, str]]:
    import winreg

    q = (app_query or "").strip().lower()
    if not q or len(q) < 2:
        return []
    roots = [
        (winreg.HKEY_LOCAL_MACHINE, r"SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall"),
        (winreg.HKEY_LOCAL_MACHINE, r"SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall"),
        (winreg.HKEY_CURRENT_USER, r"SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall"),
    ]
    hits: List[Dict[str, str]] = []
    seen_names: set[str] = set()
    for hive, subkey_path in roots:
        try:
            with winreg.OpenKey(hive, subkey_path) as root:
                count = winreg.QueryInfoKey(root)[0]
                for i in range(count):
                    try:
                        sub_name = winreg.EnumKey(root, i)
                        with winreg.OpenKey(root, sub_name) as sk:
                            def _val(nm: str) -> str:
                                try:
                                    v, _ = winreg.QueryValueEx(sk, nm)
                                    return str(v or "").strip()
                                except Exception:
                                    return ""
                            dname = _val("DisplayName")
                            if not dname:
                                continue
                            dl = dname.lower()
                            if q not in dl:
                                continue
                            if dl in seen_names:
                                continue
                            seen_names.add(dl)
                            hits.append({
                                "name": dname,
                                "quiet": _val("QuietUninstallString"),
                                "uninstall": _val("UninstallString"),
                                "location": _val("InstallLocation"),
                            })
                    except Exception:
                        continue
        except Exception:
            continue
    return hits


def uninstall_app(target_app: str) -> str:
    """Closes the target app, invokes its official Windows uninstaller / winget, and checks leftover folders."""
    q = _clean_close_target(target_app or "")
    q = re.sub(r"^(?:uninstall|hapus|copot)\s+", "", q, flags=re.I).strip()
    if not q or q in ("terakhir", "barusan", "itu", "nya"):
        last = get_last_opened_target()
        if last and last.get("name"):
            q = last["name"].strip().lower()
    if not q or len(q) < 2:
        return "Sebutkan nama aplikasi yang ingin di-uninstall."
    if any(prot in q for prot in ("windows", "system32", "explorer", "python", "geanz", "jarvis", "antigravity")):
        return f"Uninstall '{q}' ditolak demi keamanan sistem inti."

    close_msg = close_process(q)
    entries = _find_uninstall_entries(q)
    actions: List[str] = []
    if close_msg.startswith("Berhasil menutup"):
        actions.append(close_msg)

    uninstalled = False
    launched_gui = False
    if entries:
        ent = entries[0]
        disp = ent["name"]
        quiet_cmd = ent.get("quiet") or ""
        reg_cmd = ent.get("uninstall") or ""
        if quiet_cmd:
            try:
                import shlex
                args = [a.strip('"') for a in shlex.split(quiet_cmd, posix=False) if a.strip('"')]
                if args:
                    subprocess.run(args, shell=False, capture_output=True, timeout=30)
                    actions.append(f"Uninstaller resmi '{disp}' selesai dijalankan.")
                    uninstalled = True
            except Exception:
                pass
        if not uninstalled and shutil.which("winget"):
            try:
                wg = subprocess.run(
                    ["winget", "uninstall", "--name", disp, "--silent", "--accept-source-agreements", "--disable-interactivity"],
                    capture_output=True,
                    text=True,
                    encoding="utf-8",
                    errors="replace",
                    timeout=35,
                    creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                )
                if wg.returncode == 0:
                    actions.append(f"Aplikasi '{disp}' berhasil di-uninstall via winget.")
                    uninstalled = True
            except Exception:
                pass
        if not uninstalled and reg_cmd:
            try:
                import shlex
                args = [a.strip('"') for a in shlex.split(reg_cmd, posix=False) if a.strip('"')]
                if args:
                    subprocess.Popen(args, shell=False)
                    actions.append(f"Jendela uninstaller resmi '{disp}' sudah dibuka di layar — tinggal klik konfirmasi Uninstall.")
                    launched_gui = True
            except Exception:
                pass
    elif shutil.which("winget"):
        try:
            wg = subprocess.run(
                ["winget", "uninstall", "--name", q, "--silent", "--accept-source-agreements", "--disable-interactivity"],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=35,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            if wg.returncode == 0:
                actions.append(f"Aplikasi '{q}' berhasil di-uninstall via winget.")
                uninstalled = True
        except Exception:
            pass

    if not uninstalled and not launched_gui:
        try:
            os.startfile("ms-settings:appsfeatures")
            actions.append(f"Installer otomatis '{q}' tidak tersedia; halaman Windows Installed Apps dibuka agar bisa langsung dihapus.")
        except Exception:
            return f"Aplikasi '{q}' tidak ditemukan di daftar Uninstall Windows."

    # Check user leftover folders safely (exact user AppData match only; never wipe broad vendor folders)
    _blocked_vendor_names = {"microsoft", "windows", "google", "packages", "programs", "common", "temp", "cache", "drivers"}
    home = Path.home()
    leftovers: List[Path] = []
    if len(q) >= 5 and q not in _blocked_vendor_names:
        for base in (home / "AppData" / "Local", home / "AppData" / "Roaming"):
            try:
                cand = base / q
                if cand.exists() and cand.is_dir():
                    leftovers.append(cand)
                elif base.exists():
                    for ch in base.iterdir():
                        if ch.is_dir() and ch.name.lower() == q:
                            leftovers.append(ch)
                            break
            except Exception:
                continue
    if uninstalled and leftovers:
        cleaned = []
        for lf in leftovers[:3]:
            try:
                shutil.rmtree(lf, ignore_errors=False)
                cleaned.append(str(lf.name))
            except Exception:
                pass
        if cleaned:
            actions.append(f"Folder sisa dibersihkan: {', '.join(cleaned)}.")
    elif leftovers:
        actions.append("Folder sisa terdeteksi: " + ", ".join(str(p) for p in leftovers[:3]))

    return " ".join(actions)


def clean_ram_and_temp() -> str:
    before = psutil.virtual_memory().percent
    trimmed = 0
    psapi = ctypes.windll.psapi
    k32 = ctypes.windll.kernel32
    for p in psutil.process_iter(["pid"]):
        try:
            h = k32.OpenProcess(0x0400 | 0x0100, False, p.info["pid"])
            if h:
                if psapi.EmptyWorkingSet(h):
                    trimmed += 1
                k32.CloseHandle(h)
        except Exception:
            pass

    removed_files = 0
    temp_raw = (os.environ.get("TEMP") or os.environ.get("TMP") or "").strip()
    if temp_raw:
        temp_dir = Path(temp_raw)
        try:
            temp_resolved = temp_dir.resolve()
            is_safe_temp = (
                temp_dir.is_absolute()
                and temp_dir.exists()
                and temp_dir.is_dir()
                and temp_resolved.name.lower() in ("temp", "tmp")
                and temp_resolved != Path.cwd().resolve()
                and temp_resolved != BASE_DIR.resolve()
            )
        except Exception:
            is_safe_temp = False
        if is_safe_temp:
            for item in list(temp_dir.iterdir())[:150]:
                try:
                    if item.is_file():
                        item.unlink(missing_ok=True)
                        removed_files += 1
                    elif item.is_dir():
                        shutil.rmtree(item, ignore_errors=True)
                except Exception:
                    pass

    after = psutil.virtual_memory().percent
    return f"RAM dibersihkan ({trimmed} proses diringankan, penggunaan RAM {before:.1f}% → {after:.1f}%) + {removed_files} file temp dibersihkan."


def trigger_news_brief(send_wa: bool = True) -> str:
    nb_dir = WORKSPACE_DIR / "geanz-news-brief"
    py = nb_dir / ".venv" / "Scripts" / "python.exe"
    script = nb_dir / "send_now.py"
    if not py.exists() or not script.exists():
        return "Proyek geanz-news-brief tidak ditemukan."
    try:
        env = {**os.environ, "PYTHONUTF8": "1"}
        res = subprocess.run(
            [str(py), str(script)],
            cwd=str(nb_dir),
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=120,
            env=env,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        if res.returncode == 0:
            import json as _json

            try:
                data = _json.loads(res.stdout.strip())
                sr = data.get("send_result") or {}
                if sr.get("ok"):
                    return f"Briefing berita harian ({data.get('item_count', 0)} item) + podcast suara berhasil dikirim."
                detail = sr.get("detail") or "WhatsApp News Brief gagal mengirim."
                return f"WA_FALLBACK:{detail}"
            except Exception:
                return "Briefing berita harian dijalankan (cek tab News Brief untuk detail)."
        return f"News Brief error ({res.returncode}): {(res.stderr or res.stdout)[:250]}"
    except Exception as exc:
        return f"Gagal memicu News Brief: {exc}"


def check_ufo3_status(cfg: AppConfig) -> Dict[str, Any]:
    ufo_root = Path(cfg.ufo3_dir)
    py = ufo_root / ".venv" / "Scripts" / "python.exe"
    ufo_pkg = ufo_root / "ufo"
    return {
        "installed": ufo_root.exists() and py.exists() and ufo_pkg.exists(),
        "ufo3_dir": str(ufo_root),
        "python_exe": str(py),
    }


def run_ufo3_task(task_desc: str, cfg: AppConfig) -> str:
    from .ufo_bridge import run_ufo3_task_live
    return run_ufo3_task_live(task_desc, cfg)


_UIA_SCRIPT = Path(__file__).resolve().parent / "win_uia.ps1"


def _click_at(x: int, y: int) -> None:
    user32 = ctypes.windll.user32
    user32.SetCursorPos(int(x), int(y))
    time.sleep(0.05)
    down = _INPUT(type=0, union=_INPUT_UNION(mi=_MOUSEINPUT(dwFlags=0x0002)))
    up = _INPUT(type=0, union=_INPUT_UNION(mi=_MOUSEINPUT(dwFlags=0x0004)))
    arr = (_INPUT * 2)(down, up)
    user32.SendInput(2, arr, ctypes.sizeof(_INPUT))


def ui_inspect(limit: int = 35) -> List[Dict[str, Any]]:
    """Reads interactive UI controls from the active foreground window natively via Python UIAutomation (20x faster)."""
    try:
        import uiautomation as uia

        with uia.UIAutomationInitializerInThread():
            fg = uia.GetForegroundControl()
            if fg:
                items: List[Dict[str, Any]] = []
                queue = [(fg, 0)]
                seen = 0
                interactive_types = {
                    "ButtonControl", "EditControl", "MenuItemControl", "TabItemControl",
                    "ListItemControl", "CheckBoxControl", "RadioButtonControl",
                    "ComboBoxControl", "HyperlinkControl", "DocumentControl", "TextControl",
                }
                while queue and len(items) < limit and seen < 240:
                    ctrl, depth = queue.pop(0)
                    seen += 1
                    try:
                        cname = (ctrl.Name or "").strip()
                        ctype = ctrl.ControlTypeName or ""
                        if cname and ctype in interactive_types:
                            r = ctrl.BoundingRectangle
                            items.append(
                                {
                                    "type": ctype.replace("Control", ""),
                                    "name": cname[:80],
                                    "x": int((r.left + r.right) // 2) if r else 0,
                                    "y": int((r.top + r.bottom) // 2) if r else 0,
                                }
                            )
                        if depth < 5:
                            for ch in ctrl.GetChildren()[:45]:
                                queue.append((ch, depth + 1))
                    except Exception:
                        continue
                if items:
                    return items[:limit]
    except Exception:
        pass

    if not _UIA_SCRIPT.exists():
        return []
    try:
        res = subprocess.run(
            [
                "powershell",
                "-NoProfile",
                "-ExecutionPolicy",
                "Bypass",
                "-File",
                str(_UIA_SCRIPT),
                "-Action",
                "inspect",
            ],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=10,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        raw = (res.stdout or "").strip()
        if not raw:
            return []
        data = json.loads(raw)
        if isinstance(data, dict):
            data = [data]
        return data[:limit] if isinstance(data, list) else []
    except Exception:
        return []


def ui_inspect_summary() -> str:
    items = ui_inspect(limit=30)
    if not items:
        return "Tidak ada elemen UI interaktif yang terbaca di jendela aktif."
    lines = [f"• [{it.get('type', 'UI')}] {it.get('name', '')}" for it in items if it.get("name")]
    return "Elemen UI di jendela aktif:\n" + "\n".join(lines[:25])


def ui_click(target_name: str) -> str:
    """Clicks a button/menu/input in the active window natively via Python UIAutomation COM with PowerShell fallback."""
    q = (target_name or "").strip()
    if not q:
        return "Sebutkan nama tombol/elemen yang ingin diklik."
    q_low = q.lower()
    try:
        import uiautomation as uia

        with uia.UIAutomationInitializerInThread():
            fg = uia.GetForegroundControl()
            if fg:
                queue = [(fg, 0)]
                best_ctrl = None
                seen = 0
                while queue and seen < 280:
                    ctrl, depth = queue.pop(0)
                    seen += 1
                    try:
                        cname = (ctrl.Name or "").strip()
                        if cname and q_low == cname.lower():
                            best_ctrl = ctrl
                            break
                        if cname and q_low in cname.lower() and best_ctrl is None:
                            best_ctrl = ctrl
                        if depth < 5:
                            for ch in ctrl.GetChildren()[:45]:
                                queue.append((ch, depth + 1))
                    except Exception:
                        continue
                if best_ctrl is not None:
                    bname = (best_ctrl.Name or q).strip()
                    btype = (best_ctrl.ControlTypeName or "UI").replace("Control", "")
                    try:
                        inv = best_ctrl.GetInvokePattern()
                        if inv:
                            inv.Invoke()
                            return f"Berhasil klik [{btype}] '{bname}'."
                    except Exception:
                        pass
                    rect = best_ctrl.BoundingRectangle
                    if rect and (rect.right - rect.left) > 0:
                        cx = int((rect.left + rect.right) // 2)
                        cy = int((rect.top + rect.bottom) // 2)
                        _click_at(cx, cy)
                        return f"Berhasil klik [{btype}] '{bname}' di ({cx}, {cy})."
    except Exception:
        pass

    if not _UIA_SCRIPT.exists():
        return "Skrip UI Automation tidak ditemukan."
    try:
        res = subprocess.run(
            [
                "powershell",
                "-NoProfile",
                "-ExecutionPolicy",
                "Bypass",
                "-File",
                str(_UIA_SCRIPT),
                "-Action",
                "find",
                "-Query",
                q,
            ],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=10,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        data = json.loads((res.stdout or "{}").strip())
        if not data.get("found"):
            return f"Elemen '{q}' tidak ditemukan di jendela aktif."
        if data.get("invoked"):
            return f"Berhasil klik [{data.get('type')}] '{data.get('name')}'."
        _click_at(int(data["x"]), int(data["y"]))
        return f"Berhasil klik [{data.get('type')}] '{data.get('name')}' di ({data['x']}, {data['y']})."
    except Exception as exc:
        return f"Gagal klik elemen '{q}': {exc}"


# ---------------------------------------------------------------------------
# Webcam photo & open-site-in-specific-browser (added by audit 2026-11-16)
# ---------------------------------------------------------------------------
def capture_webcam(index: int = 0) -> Path:
    """Takes a real photo from the laptop webcam (not a screenshot)."""
    try:
        import cv2  # opencv-python-headless
    except ImportError as exc:
        raise RuntimeError("OpenCV belum terpasang (pip install opencv-python-headless).") from exc
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    out = DATA_DIR / "last_camera.jpg"
    cap = cv2.VideoCapture(index, cv2.CAP_DSHOW)
    try:
        if not cap.isOpened():
            raise RuntimeError("Kamera tidak bisa dibuka (mungkin sedang dipakai aplikasi lain, misal app Kamera/Zoom).")
        cap.set(cv2.CAP_PROP_FRAME_WIDTH, 1280)
        cap.set(cv2.CAP_PROP_FRAME_HEIGHT, 720)
        frame = None
        for _ in range(20):  # let auto-exposure settle
            ok, f = cap.read()
            if ok:
                frame = f
            time.sleep(0.05)
        if frame is None:
            raise RuntimeError("Kamera terbuka tapi tidak mengirim gambar.")
        cv2.imwrite(str(out), frame, [int(cv2.IMWRITE_JPEG_QUALITY), 90])
        return out
    finally:
        cap.release()


_BROWSER_PATHS = {
    "brave": [
        Path(os.environ.get("LOCALAPPDATA", "")) / "BraveSoftware/Brave-Browser/Application/brave.exe",
        Path(r"C:\Program Files\BraveSoftware\Brave-Browser\Application\brave.exe"),
    ],
    "chrome": [
        Path(r"C:\Program Files\Google\Chrome\Application\chrome.exe"),
        Path(r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe"),
    ],
    "edge": [
        Path(r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe"),
        Path(r"C:\Program Files\Microsoft\Edge\Application\msedge.exe"),
    ],
    "firefox": [
        Path(r"C:\Program Files\Mozilla Firefox\firefox.exe"),
        Path(r"C:\Program Files (x86)\Mozilla Firefox\firefox.exe"),
    ],
}
_SITE_URLS = {
    "youtube": "https://www.youtube.com", "google": "https://www.google.com", "gmail": "https://mail.google.com",
    "facebook": "https://www.facebook.com", "instagram": "https://www.instagram.com", "tiktok": "https://www.tiktok.com",
    "twitter": "https://x.com", "x": "https://x.com", "github": "https://github.com", "whatsapp": "https://web.whatsapp.com",
    "netflix": "https://www.netflix.com", "spotify": "https://open.spotify.com", "chatgpt": "https://chatgpt.com",
}


def site_to_url(site: str) -> str:
    raw = (site or "").strip()
    if not raw:
        return "https://www.google.com"
    s = raw.lower()
    if s in _SITE_URLS:
        return _SITE_URLS[s]
    if not raw.startswith("-") and not any(c in raw for c in ("\r", "\n", "\x00")):
        parsed = urllib.parse.urlparse(raw)
        if parsed.scheme.lower() in ("http", "https") and parsed.netloc and " " not in raw:
            return raw
        if ":" not in raw and re.fullmatch(r"[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\.[a-z0-9-]+)+(?:/\S*)?", s):
            return f"https://{raw}"
    return f"https://www.google.com/search?q={urllib.parse.quote_plus(raw)}"


def open_url_in_browser(site: str, browser: str) -> str:
    b = (browser or "").strip().lower().replace("google ", "").replace("microsoft ", "")
    b = {"msedge": "edge", "mozilla": "firefox"}.get(b, b)
    url = site_to_url(site)
    if not url.startswith(("http://", "https://")) or any(c in url for c in ("\r", "\n", "\x00", " ")):
        return "URL ditolak demi keamanan."
    exe = next((p for p in _BROWSER_PATHS.get(b, []) if p.exists()), None)
    if not exe:
        webbrowser.open(url)
        record_opened_target("browser", "browser")
        return f"Browser '{browser}' tidak ditemukan, membuka {url} di browser default."
    subprocess.Popen([str(exe), url], creationflags=getattr(subprocess, "DETACHED_PROCESS", 0))
    record_opened_target("browser", b)
    return f"Membuka {url} di {b.capitalize()}."
