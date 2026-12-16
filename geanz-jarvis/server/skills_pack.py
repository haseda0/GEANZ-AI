from __future__ import annotations

import os
import secrets
import shutil
import string
import time
import zipfile
from datetime import datetime
from pathlib import Path
from typing import Dict, List

import httpx
import psutil

from .config import DATA_DIR, get_real_desktop_dir
from .system_tools import _set_clipboard_text, search_files

_CATEGORY_MAP: Dict[str, set[str]] = {
    "Gambar": {".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp", ".svg", ".ico"},
    "Dokumen": {".pdf", ".doc", ".docx", ".xls", ".xlsx", ".ppt", ".pptx", ".txt", ".csv", ".md"},
    "Video": {".mp4", ".mkv", ".avi", ".mov", ".webm"},
    "Audio": {".mp3", ".wav", ".ogg", ".flac", ".m4a"},
    "Arsip": {".zip", ".rar", ".7z", ".tar", ".gz"},
    "Aplikasi": {".exe", ".msi", ".msix", ".bat"},
}


def organize_downloads(target_dir: Path | None = None) -> str:
    """Sorts loose files in Downloads into category subfolders without overwriting existing files."""
    dl = target_dir or (Path.home() / "Downloads")
    if not dl.exists():
        return "Folder Downloads tidak ditemukan."
    moved = 0
    for item in dl.iterdir():
        if not item.is_file() or item.name.startswith("."):
            continue
        ext = item.suffix.lower()
        dest_cat = "Lainnya"
        for cat, exts in _CATEGORY_MAP.items():
            if ext in exts:
                dest_cat = cat
                break
        dest_dir = dl / dest_cat
        dest_dir.mkdir(exist_ok=True)
        dest_path = dest_dir / item.name
        if dest_path.exists():
            stem, suf = item.stem, item.suffix
            stamp = int(time.time())
            idx_c = 1
            dest_path = dest_dir / f"{stem}_{stamp}{suf}"
            while dest_path.exists() and idx_c < 99:
                dest_path = dest_dir / f"{stem}_{stamp}_{idx_c}{suf}"
                idx_c += 1
        try:
            shutil.move(str(item), str(dest_path))
            moved += 1
        except Exception:
            continue
    return f"Folder {dl.name} dirapikan: {moved} file dipindahkan ke subfolder kategori." if moved else f"Folder {dl.name} sudah rapi."


_SKIP_WALK_DIRS = {
    ".git", ".venv", "venv", "node_modules", "__pycache__", "site-packages",
    "windows", "$recycle.bin", "appdata", "programdata", "cache", "temp", "tmp",
}


def find_large_files(watch_dirs: List[str], min_mb: int = 100, limit: int = 8) -> str:
    """Finds large files (>= min_mb MB) across watched user folders cleanly without crawling venvs."""
    min_bytes = max(1, int(min_mb)) * 1024 * 1024
    found: List[tuple[int, str]] = []
    for d in watch_dirs:
        p = Path(d)
        if not p.exists():
            continue
        for dirpath, dirnames, filenames in os.walk(str(p)):
            dirnames[:] = [dn for dn in dirnames if dn.lower() not in _SKIP_WALK_DIRS and not dn.startswith(".")]
            for fn in filenames:
                f = Path(dirpath) / fn
                try:
                    sz = f.stat().st_size
                    if sz >= min_bytes:
                        found.append((sz, str(f)))
                except Exception:
                    continue
    if not found:
        return f"Tidak ditemukan file berukuran >= {min_mb} MB."
    found.sort(key=lambda x: x[0], reverse=True)
    lines = [f"• {Path(p).name} ({round(sz / (1024 * 1024), 1)} MB) — {p}" for sz, p in found[:limit]]
    return f"File terbesar (>= {min_mb} MB):\n" + "\n".join(lines)


def zip_matching_item(query: str, watch_dirs: List[str]) -> tuple[str, str]:
    """Compresses the best matching file into a .zip archive on Desktop. Returns (message, zip_path)."""
    q = (query or "").strip()
    if not q:
        return "Sebutkan nama file yang ingin di-zip.", ""
    matches = search_files(q, watch_dirs, limit=1)
    if not matches:
        return f"File '{q}' tidak ditemukan untuk di-zip.", ""
    src = Path(matches[0]["path"])
    try:
        from .super_skills import _is_sensitive_or_protected

        if _is_sensitive_or_protected(src):
            return "Operasi ditolak demi keamanan file sistem atau kredensial GEANZ.", ""
    except Exception:
        try:
            import geanz_core as _rs_core

            if _rs_core.is_sensitive_path(str(src.resolve()), str(DATA_DIR)):
                return "Operasi ditolak demi keamanan file sensitif.", ""
        except Exception:
            pass
    desktop = get_real_desktop_dir()
    desktop.mkdir(parents=True, exist_ok=True)
    out_zip = desktop / f"{src.stem}_jarvis.zip"
    try:
        with zipfile.ZipFile(out_zip, "w", compression=zipfile.ZIP_DEFLATED) as zf:
            zf.write(src, arcname=src.name)
        size_kb = round(out_zip.stat().st_size / 1024, 1)
        return f"Berhasil compress '{src.name}' ke Desktop ({out_zip.name}, {size_kb} KB).", str(out_zip)
    except Exception as exc:
        return f"Gagal membuat zip: {exc}", ""


def disk_usage_all() -> str:
    lines: List[str] = []
    for part in psutil.disk_partitions(all=False):
        try:
            u = psutil.disk_usage(part.mountpoint)
            free_gb = round(u.free / (1024 ** 3), 1)
            total_gb = round(u.total / (1024 ** 3), 1)
            lines.append(f"• Drive {part.device}: sisa {free_gb} GB / {total_gb} GB ({u.percent}% terpakai)")
        except Exception:
            continue
    return "Status semua drive:\n" + "\n".join(lines) if lines else "Tidak ada informasi drive."


def system_uptime() -> str:
    boot_ts = psutil.boot_time()
    elapsed = max(0, int(time.time() - boot_ts))
    days, rem = divmod(elapsed, 86400)
    hours, rem = divmod(rem, 3600)
    mins, _ = divmod(rem, 60)
    boot_str = datetime.fromtimestamp(boot_ts).strftime("%d %b %Y %H:%M")
    return f"Laptop sudah menyala {days} hari, {hours} jam, {mins} menit (sejak {boot_str})."


def internet_speed_check() -> str:
    try:
        t0 = time.perf_counter()
        with httpx.Client(timeout=10.0, follow_redirects=True) as client:
            r = client.get("https://www.google.com/generate_204")
            ping_ms = round((time.perf_counter() - t0) * 1000)
            t1 = time.perf_counter()
            dl = client.get("https://speed.cloudflare.com/__down?bytes=1000000")
            dt = max(0.01, time.perf_counter() - t1)
            mbps = round((len(dl.content) * 8) / (dt * 1_000_000), 2)
        return f"Koneksi internet OK | Ping: {ping_ms} ms | Estimasi download: {mbps} Mbps."
    except Exception as exc:
        return f"Gagal cek kecepatan internet: {exc}"


def copy_to_clipboard(text: str) -> str:
    txt = (text or "").strip()
    if not txt:
        return "Teks yang ingin disalin kosong."
    ok = _set_clipboard_text(txt)
    return f"Berhasil disalin ke clipboard: \"{txt[:80]}\"" if ok else "Gagal menyalin ke clipboard."


def generate_password(length: int = 16) -> str:
    n = max(8, min(64, int(length)))
    alphabet = string.ascii_letters + string.digits + "!@#$%&*-_"
    pwd = "".join(secrets.choice(alphabet) for _ in range(n))
    copied = _set_clipboard_text(pwd)
    note = " (sudah disalin ke clipboard)" if copied else ""
    return f"Password acak ({n} karakter): `{pwd}`{note}"
