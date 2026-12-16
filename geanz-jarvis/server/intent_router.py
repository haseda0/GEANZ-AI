from __future__ import annotations

import re
from typing import Any, Dict, List, Optional

from .learning_engine import parse_teach_instruction
from .storage import list_macros
from .system_tools import _clean_close_target

_LLM_TOOL_ALIASES: Dict[str, tuple[str, Optional[str]]] = {
    "close_all_browsers": ("close", "semua browser"),
    "clear_ram": ("clean_ram", ""),
    "check_status": ("status", ""),
    "system_status": ("status", ""),
    "battery": ("battery_status", ""),
    "search_web": ("web_research", None),
    "uninstall": ("uninstall_app", None),
}


def sanitize_plan_steps(steps: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
    """Normalizes LLM tool aliases, close targets, and browser-open syntax consistently."""
    cleaned: List[Dict[str, Any]] = []
    for st in steps:
        if not isinstance(st, dict):
            continue
        t = str(st.get("tool") or "chat").strip()
        a = str(st.get("arg") or "").strip()
        if t in _LLM_TOOL_ALIASES:
            mapped_t, mapped_a = _LLM_TOOL_ALIASES[t]
            t = mapped_t
            if mapped_a is not None:
                a = mapped_a
        if t == "close":
            c = _clean_close_target(a)
            a = c or "terakhir"
        elif t == "open":
            a = _strip_casual_wrappers(a)
            m_br = re.match(
                r"^(.+?)\s+(?:di|pakai|pake|lewat|via)\s+(brave|chrome|google chrome|edge|microsoft edge|firefox)\b",
                a,
                flags=re.I,
            )
            if m_br:
                t = "open_in_browser"
                a = f"{m_br.group(1).strip()}|||{m_br.group(2).strip()}"
        cleaned.append({"tool": t, "arg": a})
    return cleaned


_ID_NUMBERS = {
    "nol": 0, "kosong": 0, "satu": 1, "dua": 2, "tiga": 3, "empat": 4, "lima": 5,
    "enam": 6, "tujuh": 7, "delapan": 8, "sembilan": 9, "sepuluh": 10,
    "sebelas": 11, "dua belas": 12, "lima belas": 15, "dua puluh": 20,
    "dua lima": 25, "tiga puluh": 30, "empat puluh": 40, "lima puluh": 50,
    "enam puluh": 60, "tujuh puluh": 70, "delapan puluh": 80, "sembilan puluh": 90,
    "seratus": 100, "full": 100, "penuh": 100, "maksimal": 100,
}

_CONCEPTUAL_Q_RE = re.compile(
    r"^(?:apa\s+(?:arti|itu|beda|bedanya|fungsi|gunanya|maksud|perbedaan|penyebab|dampak|alasan|faktor)|kenapa\b|mengapa\b|jelaskan\b|(?:bagaimana\s+)?cara\b|berapa\b)",
    flags=re.I,
)

_NON_SPLIT_PREFIXES = (
    "web:", "browser:", "browsing:", "agent:", "kerjakan:", "otomatis:", "bantu selesaikan ",
    "godmode:", "council:", "swarm:",
    "ps:", "powershell:", "cmd:", "ufo:", "ufo ", "pakai ufo ", "suruh ufo ",
    "jalankan ufo ", "minta ufo ", "kirim wa ke ", "buat file ", "salin ke clipboard ",
    "tulis di ", "tuliskan di ", "ketik di ", "ketikkan di ",
)

_FUZZY_QUICK_TEMPLATES: Dict[str, tuple[str, str]] = {
    "cek status laptop": ("status", ""),
    "status laptop sekarang": ("status", ""),
    "bersihkan ram": ("clean_ram", ""),
    "bersihkan ram laptop": ("clean_ram", ""),
    "cek baterai": ("battery_status", ""),
    "cek baterai laptop": ("battery_status", ""),
    "cek wifi": ("wifi_status", ""),
    "cek wifi laptop": ("wifi_status", ""),
    "ambil screenshot": ("screenshot", ""),
    "tangkap layar": ("screenshot", ""),
    "matikan musik": ("media", "pause"),
    "jeda musik": ("media", "pause"),
    "kosongkan recycle bin": ("empty_recycle_bin", ""),
    "rapikan downloads": ("organize_downloads", ""),
    "daftar aplikasi": ("list_apps", ""),
    "daftar jendela terbuka": ("list_windows", ""),
    "cek penyimpanan disk": ("disk_usage", ""),
    "diagnosa laptop": ("full_diagnostics", ""),
}


def _extract_number_arg(low: str) -> Optional[str]:
    m = re.search(r"(\d+)", low)
    if m:
        return m.group(1)
    for word, val in sorted(_ID_NUMBERS.items(), key=lambda kv: -len(kv[0])):
        if re.search(rf"\b{re.escape(word)}\b", low):
            return str(val)
    return None


def _strip_casual_wrappers(text: str) -> str:
    s = (text or "").strip().rstrip(".!?…,:;").strip()
    for _ in range(2):
        s = re.sub(
            r"^(?:hai|halo|hey|hei|hay|geanz,?|jarvis,?|tolong|coba|mohon|sekarang|dan|juga)\s+",
            "",
            s,
            flags=re.I,
        ).strip()
        s = re.sub(r"\s+(?:dong|deh|sih|yah?|aja|saja|lah|nih|plis|please|yuk)$", "", s, flags=re.I).strip()
    return s


def _fuzzy_quick_route(raw: str, low: str) -> Optional[Dict[str, Any]]:
    """Sub-millisecond RapidFuzz matcher for short spoken/typo commands before hitting slow cloud LLM."""
    if not low or len(low) > 42 or "?" in raw or _CONCEPTUAL_Q_RE.match(low) or re.search(r"\d", low):
        return None
    if len(low.split()) > 4:
        return None
    try:
        from rapidfuzz import fuzz, process

        choices = list(_FUZZY_QUICK_TEMPLATES.keys())
        hit = process.extractOne(low, choices, scorer=fuzz.token_sort_ratio, score_cutoff=85.0)
        if hit:
            matched_phrase, _score, _idx = hit
            t, a = _FUZZY_QUICK_TEMPLATES[matched_phrase]
            return {"tool": t, "arg": a}
    except Exception:
        pass
    return None


def _parse_single_clause(clause: str) -> Dict[str, Any]:
    raw_orig = re.sub(
        r"^(jarvis,?\s*|geanz,?\s*|tolong\s+|coba\s+|dan\s+|juga\s+)+",
        "",
        clause.strip(),
        flags=re.I,
    ).strip()
    raw = _strip_casual_wrappers(raw_orig)
    low = raw.lower()
    is_concept_q = bool(_CONCEPTUAL_Q_RE.match(low))

    if low in ("menu", "bantuan", "help", "/menu", "/help"):
        return {"tool": "wa_menu", "arg": ""}

    if any(k in low for k in ("apa yang bisa", "apa yg bisa", "bisa apa saja", "kamu bisa apa", "kemampuanmu", "fiturmu", "siapa kamu")):
        return {"tool": "capabilities", "arg": ""}

    if any(k in low for k in ("matikan suara", "bisukan suara", "stop bicara", "berhenti bicara", "jangan bersuara", "mode bisu", "silent mode")) or low in ("diam", "diamlah"):
        return {"tool": "geanz_control", "arg": "mute_voice"}

    if any(k in low for k in ("nyalakan suara", "aktifkan suara", "hidupkan suara", "bersuara lagi")):
        return {"tool": "geanz_control", "arg": "unmute_voice"}

    if any(k in low for k in ("matikan hai geanz", "matikan mic", "nonaktifkan mic", "matikan mikrofon", "stop mendengarkan", "berhenti mendengarkan", "mode senyap", "matikan hands free", "matikan handsfree")):
        return {"tool": "geanz_control", "arg": "hands_free_off"}

    if any(k in low for k in ("nyalakan hai geanz", "aktifkan mic", "hidupkan mic", "hidupkan hai geanz", "nyalakan mikrofon", "aktifkan hands free", "aktifkan handsfree")):
        return {"tool": "geanz_control", "arg": "hands_free_on"}

    if re.match(r"^(?:matikan|tutup|hentikan|nonaktifkan|keluar)\s+(?:dari\s+)?(?:geanz|jarvis|asisten|aplikasi ini|dirimu|kamu)(?:\s+(?:sekarang|total|semua|sepenuhnya))?$", low):
        return {"tool": "geanz_control", "arg": "shutdown_geanz"}

    if any(k in low for k in ("status seluruh drive", "status semua drive", "kapasitas semua drive", "cek semua drive", "cek partisi", "cek ruang disk")):
        return {"tool": "power_system_control", "arg": "kapasitas semua drive"}

    _quick_menu = {
        "1": {"tool": "status", "arg": ""},
        "2": {"tool": "screenshot", "arg": ""},
        "3": {"tool": "clean_ram", "arg": ""},
        "4": {"tool": "organize_downloads", "arg": ""},
        "5": {"tool": "wifi_status", "arg": ""},
        "6": {"tool": "list_windows", "arg": ""},
        "7": {"tool": "media", "arg": "pause"},
        "8": {"tool": "lock", "arg": ""},
    }
    if low in _quick_menu:
        return _quick_menu[low]

    if low.startswith(("web:", "browser:", "browsing:")):
        task = re.sub(r"^(web:|browser:|browsing:)\s*", "", raw, flags=re.I).strip()
        return {"tool": "browser_task", "arg": task}

    if low.startswith(("godmode:", "council:", "swarm:")):
        task = re.sub(r"^(godmode:|council:|swarm:)\s*", "", raw, flags=re.I).strip()
        return {"tool": "godmode", "arg": task}

    if low.startswith(("agent:", "kerjakan:", "otomatis:", "bantu selesaikan ")):
        task = re.sub(r"^(agent:|kerjakan:|otomatis:|bantu selesaikan)\s*", "", raw, flags=re.I).strip()
        return {"tool": "agent_loop", "arg": task}

    if low.startswith(("ufo:", "ufo ", "pakai ufo ", "suruh ufo ", "jalankan ufo ", "minta ufo ")):
        task = re.sub(r"^(?:(?:pakai|suruh|jalankan|minta)\s+)?ufo[:\s]+", "", raw, flags=re.I).strip()
        return {"tool": "ufo3", "arg": task}

    if low.startswith(("ps:", "powershell:", "cmd:")):
        cmd = re.sub(r"^(ps|powershell|cmd):\s*", "", raw, flags=re.I).strip()
        return {"tool": "run_powershell", "arg": cmd}

    taught = parse_teach_instruction(raw)
    if taught:
        if taught["kind"] == "skill":
            return {"tool": "teach_skill", "arg": f"{taught['trigger']}|||{taught['action']}"}
        return {"tool": "set_profile", "arg": f"{taught['key']}|||{taught['value']}"}

    if any(k in low for k in ("skill dipelajari", "status belajar", "apa yang kamu pelajari", "skill apa yang sudah", "lihat profil adaptif")):
        return {"tool": "list_learned", "arg": ""}

    if any(k in low for k in ("ganti suara", "ubah suara", "pakai suara", "suara offline", "suara piper", "suara kokoro", "daftar suara")):
        return {"tool": "switch_voice", "arg": raw}

    if low.startswith(("lupakan skill ", "hapus skill ")):
        q = re.sub(r"^(?:lupakan|hapus)\s+skill\s+", "", raw, flags=re.I).strip()
        return {"tool": "forget_skill", "arg": q}

    if not is_concept_q and any(k in low for k in ("dark mode", "tema gelap", "mode gelap", "light mode", "tema terang", "mode terang", "mode hemat baterai", "power saver", "high performance", "mode performa", "mode kencang")):
        return {"tool": "power_system_control", "arg": raw}

    m_uninst = re.match(
        r"^(?:uninstall|copot|uninstal)\s+(?:(?:aplikasi|app|program)\b\s*)?(.+)$",
        low,
    )
    if m_uninst:
        tgt_u = m_uninst.group(1).strip()
        tgt_u = re.sub(r"\s+(?:dan|serta|beserta)\s+(?:sampah|sisa|folder).*$", "", tgt_u, flags=re.I).strip()
        return {"tool": "uninstall_app", "arg": tgt_u}

    if re.match(r"^(?:hapus\s+(?:aplikasi|aplikasinya|programnya)|uninstall\s+(?:aplikasinya|itu|sekarang))", low):
        tgt_u = re.sub(r"^(?:hapus|uninstall|copot)\s+(?:aplikasinya|aplikasi|programnya|itu|sekarang)?\s*", "", raw, flags=re.I).strip()
        return {"tool": "uninstall_app", "arg": tgt_u or "aplikasinya"}

    m_set = re.match(r"^(?:buka\s+)?(?:pengaturan|setting|settings)(?:\s+([a-zA-Z0-9\- ]+))?$", low)
    if m_set:
        sub = (m_set.group(1) or "").strip()
        if not sub or sub in ("bluetooth", "wifi", "wi-fi", "display", "layar", "sound", "audio", "suara", "battery", "baterai", "update", "startup", "storage", "mic", "mikrofon", "uninstall", "apps"):
            return {"tool": "power_system_control", "arg": sub or "settings"}

    if any(k in low for k in ("rapikan downloads", "bersihkan downloads", "rapikan folder download")):
        return {"tool": "organize_downloads", "arg": ""}

    if any(k in low for k in ("file besar", "cari file besar", "cek file besar")):
        return {"tool": "find_large_files", "arg": ""}

    if low.startswith(("zip file ", "compress ")):
        q = re.sub(r"^(zip file|compress)\s+", "", raw, flags=re.I).strip()
        return {"tool": "zip_file", "arg": q}

    if any(k in low for k in ("cek disk", "cek penyimpanan", "sisa storage")):
        return {"tool": "disk_usage", "arg": ""}

    if any(k in low for k in ("cek uptime", "lama menyala", "sudah berapa lama nyala")):
        return {"tool": "uptime", "arg": ""}

    if any(k in low for k in ("speedtest", "cek kecepatan internet", "tes kecepatan internet", "tes internet")):
        return {"tool": "speedtest", "arg": ""}

    if low.startswith(("salin ke clipboard ", "copy ")):
        txt = re.sub(r"^(salin ke clipboard|copy)\s+", "", raw, flags=re.I).strip()
        return {"tool": "copy_clipboard", "arg": txt}

    if any(k in low for k in ("buat password", "generate password", "bikin password")):
        m_len = re.search(r"(\d+)", low)
        return {"tool": "gen_password", "arg": m_len.group(1) if m_len else "16"}

    if any(k in low for k in ("diagnosa laptop", "full check", "cek semua sistem", "cek menyeluruh", "audit laptop")):
        return {"tool": "full_diagnostics", "arg": ""}

    if any(k in low for k in ("baca teks layar", "ocr layar", "teks di layar")):
        return {"tool": "ocr_screen", "arg": ""}

    if any(k in low for k in ("cek baterai", "sisa baterai", "status baterai", "persen baterai")) or low in ("baterai", "daya baterai"):
        return {"tool": "battery_status", "arg": ""}

    if any(k in low for k in ("lihat layar", "cek layar", "baca layar", "analisa layar")) or (
        "kenapa error" in low and not any(t in low for t in ("python", "fastapi", "java", "css", "js", "html", "sql", "nginx", "docker", "kode", "syntax", "compile", "test", "build", "timeout"))
    ):
        return {"tool": "vision_screen", "arg": raw}

    if re.search(r"\b(kamera|webcam|selfie|cam)\b", low) and (
        re.search(r"\b(foto|potret|jepret|ambil|capture|selfie)\b", low) or low in ("kamera", "webcam")
    ):
        return {"tool": "camera_photo", "arg": ""}

    if not low.startswith(("kirim wa", "kirim file", "kirim berita", "kirim pesan")) and (
        (re.search(r"\b(mana+|kirim(?:kan)?|kirim kan|send)\b", low) and re.search(
            r"\b(gambar\s*nya+|foto\s*nya+|hasil\s*nya+|ss\s*nya+|screenshot\s*nya+|lagi|ulang)\b", low
        ))
        or re.match(r"^(?:kirim(?:kan)?|kirim kan|send)\s+(?:ke\s+(?:aku|saya|wa)|lagi)$", low)
        or low in ("mana", "manaa", "mana?", "mana sih", "mana gambarnya")
    ):
        return {"tool": "resend_last", "arg": ""}

    m_br = re.match(
        r"^(?:buka(?:in|kan)?|open)\s+(.+?)\s+(?:di|pakai|pake|lewat|via)\s+(?:(?:aplikasi|app)\s+)?(brave+e*|chrome+e*|google\s+chrome|edge|microsoft\s+edge|firefox|browser|bros+er|bbros+er|brows+er)(?:\s+(?:browser|bros+er|bbros+er|brows+er))?\s*$",
        low,
    )
    if m_br:
        site = m_br.group(1).strip()
        br = m_br.group(2).strip()
        if br.startswith("brave"):
            br = "brave"
        elif br.startswith("chrom"):
            br = "chrome"
        elif br in ("browser", "brosser", "bbrosser", "browsser"):
            br = "browser"
        return {"tool": "open_in_browser", "arg": f"{site}|||{br}"}

    if any(k in low for k in ("screenshot", "tangkap layar", "foto layar", "ss layar", "kirim ss", "ambil foto", "kirim foto", "fotonya", "ambil ss", "ambil gambar", "kirim gambar", "kirimkan screenshot", "ambil screenshot")) or low in ("ss", "foto", "fotonya", "fotonyaa"):
        return {"tool": "screenshot", "arg": ""}

    # WiFi must precede general status check
    if any(k in low for k in ("cek wifi", "status wifi", "koneksi wifi", "info wifi", "nama wifi")) or low in ("wifi", "wi-fi"):
        return {"tool": "wifi_status", "arg": ""}

    if not is_concept_q and (
        any(k in low for k in ("telemetri", "cek laptop", "kondisi laptop", "cek status", "status laptop"))
        or (re.search(r"\b(?:status|suhu|cpu)\b", low) and not any(x in low for x in ("wifi", "drive", "disk", "partisi")))
    ):
        return {"tool": "status", "arg": ""}

    if any(k in low for k in ("cek ip", "ip address", "alamat ip")):
        return {"tool": "run_powershell", "arg": "(Get-NetIPAddress -AddressFamily IPv4 | Where-Object {$_.InterfaceAlias -notlike '*Loopback*'}).IPAddress -join ', '"}

    if any(k in low for k in ("daftar jendela", "jendela terbuka", "aplikasi aktif", "jendela aktif", "cek jendela")):
        return {"tool": "list_windows", "arg": ""}

    if any(k in low for k in ("spek laptop", "spesifikasi", "info sistem", "prosesor")) and not is_concept_q:
        return {"tool": "run_powershell", "arg": "$cs=Get-CimInstance Win32_ComputerSystem;$cpu=Get-CimInstance Win32_Processor;\"Model: $($cs.Manufacturer) $($cs.Model) | CPU: $($cpu.Name) | RAM: $([math]::Round($cs.TotalPhysicalMemory/1GB,1)) GB\""}

    if "kosongkan recycle" in low or "bersihkan recycle" in low:
        return {"tool": "empty_recycle_bin", "arg": ""}

    if low.startswith(("cari di google ", "googling ")):
        q = re.sub(r"^(cari di google|googling)\s+", "", raw, flags=re.I).strip()
        return {"tool": "google_search", "arg": q}

    if not is_concept_q and re.search(r"\bcuaca\b", low) and not re.match(r"^(tulis|tuliskan|ketik|ketikkan)\b", low):
        city = re.sub(r"^.*cuaca(?:\s+(?:di|hari ini|sekarang))?\s*", "", raw, flags=re.I).strip()
        return {"tool": "weather", "arg": city}

    if any(k in low for k in ("cek koneksi", "ping google")) or (low == "cek internet"):
        return {"tool": "run_powershell", "arg": "Test-Connection -ComputerName 8.8.8.8 -Count 2 | Select-Object Address,Latency,Status | Format-Table -AutoSize | Out-String"}

    if "matikan wifi" in low or "off wifi" in low:
        return {"tool": "run_powershell", "arg": "netsh interface set interface name='Wi-Fi' admin=disabled"}

    if "nyalakan wifi" in low or "hidupkan wifi" in low or "on wifi" in low:
        return {"tool": "run_powershell", "arg": "netsh interface set interface name='Wi-Fi' admin=enabled"}

    if "matikan layar" in low:
        return {"tool": "run_powershell", "arg": "Add-Type -TypeDefinition 'using System;using System.Runtime.InteropServices;public class M{[DllImport(\"user32.dll\")]public static extern int SendMessage(int h,int m,int w,int l);}'; [M]::SendMessage(-1,0x0112,0xF170,2)"}

    if "tutup semua tab" in low:
        return {"tool": "hotkey", "arg": "ctrl+shift+w"}

    if "tutup tab" in low:
        return {"tool": "hotkey", "arg": "ctrl+w"}

    if "tab baru" in low:
        return {"tool": "hotkey", "arg": "ctrl+t"}

    if low in ("refresh", "muat ulang"):
        return {"tool": "hotkey", "arg": "f5"}

    if low.startswith("buka folder "):
        return {"tool": "open_folder", "arg": raw[12:].strip()}

    # Safe pure-Python mkdir without PowerShell shell interpolation
    if low.startswith("buat folder "):
        fld = raw[12:].strip().strip('"')
        return {"tool": "file_operation", "arg": f"mkdir|{fld}"}

    m_wa = re.match(r"^kirim wa ke\s+(\+?[\d\-\s]+)\s+(?:pesan|isi)\s+(.+)$", raw, flags=re.I)
    if m_wa:
        return {"tool": "send_wa_to", "arg": f"{m_wa.group(1).strip()}|||{m_wa.group(2).strip()}"}

    if any(k in low for k in ("kirim berita", "news brief")):
        return {"tool": "news_brief", "arg": ""}

    if (
        re.match(r"^(?:cari berita|berita|kabar terbaru|update terbaru|cari info|cari tau|cari tahu|riset)\b", low)
        or any(k in low for k in ("berita apa", "berita terbaru", "berita hari ini", "lagi viral", "lagi ramai", "trending hari ini"))
    ) and not any(b in low for b in ("di google", "di chrome", "di brave", "di edge", "di youtube")):
        q = re.sub(r"^(?:cari(?:kan)?\s+(?:info|tau|tahu)|riset|tentang)\s+", "", raw, flags=re.I).strip()
        if re.match(r"^cari\s+berita\b", q, flags=re.I):
            q = re.sub(r"^cari\s+", "", q, flags=re.I).strip()
        return {"tool": "web_research", "arg": q or raw}

    if re.match(r"^(?:apa itu|siapa |berapa harga |berapa kurs )", low) and "yang bisa" not in low and "yang kuingat" not in low:
        return {"tool": "web_research", "arg": raw}

    if any(k in low for k in ("bersihkan ram", "bersihkan laptop", "clean ram", "rapikan laptop", "refresh laptop", "reverse ram", "optimalkan ram", "bersihkan memori")):
        return {"tool": "clean_ram", "arg": ""}

    if any(k in low for k in ("kunci layar", "lock screen", "lock laptop")):
        return {"tool": "lock", "arg": ""}

    if any(k in low for k in ("batal shutdown", "cancel shutdown", "batalkan mati", "jangan shutdown")):
        return {"tool": "cancel_shutdown", "arg": ""}

    if not is_concept_q and not re.search(r"\b(?:jangan|batal|batalkan|arti)\b", low) and re.search(r"\b(?:shutdown|shut\s+down|matikan\s+(?:laptop|komputer|pc))\b", low):
        m = re.search(r"(\d+)", low)
        mins = int(m.group(1)) if m else 0
        return {"tool": "shutdown", "arg": str(mins)}

    if "away on" in low or "aktifkan away" in low or "jaga laptop" in low:
        return {"tool": "away_on", "arg": ""}

    if "away off" in low or "matikan away" in low:
        return {"tool": "away_off", "arg": ""}

    if any(k in low for k in ("matikan musik", "matikan lagu", "stop musik", "stop lagu", "hentikan musik", "hentikan lagu", "jeda musik", "pause musik", "pause lagu", "lagu selanjutnya", "next song", "lagu sebelumnya", "play lagu", "hentikan youtube", "matikan youtube", "stop youtube", "pause youtube")):
        if any(k in low for k in ("hentikan youtube", "matikan youtube", "stop youtube")):
            return {"tool": "close", "arg": "youtube"}
        return {"tool": "media", "arg": "pause" if any(w in low for w in ("matikan", "stop", "hentikan", "jeda")) else raw}

    if re.match(r"^(?:putar(?:kan)?|setel|nyalakan|play)\s+", low) and not re.search(
        r"\b(?:wifi|wi-fi|bluetooth|hotspot|away|mode\s+(?:gelap|terang|hemat|performa))\b", low
    ):
        q = re.sub(r"^(putar(?:kan)?|setel|nyalakan|play)\s+", "", raw, flags=re.I).strip()
        return {"tool": "play_music", "arg": q}

    m_yt_open = re.match(r"^buka\s+(.+?)\s+di\s+youtube\s*$", raw, flags=re.I)
    if m_yt_open:
        return {"tool": "play_music", "arg": m_yt_open.group(1).strip()}

    if low.startswith("cari di youtube "):
        q = re.sub(r"^cari di youtube\s+", "", raw, flags=re.I).strip()
        return {"tool": "youtube_search", "arg": q}

    m_yt_search = re.match(r"^(?:cari(?:kan)?\s+(?:video|lagu)?|tonton\s+video)\s+(.+?)(?:\s+di\s+youtube)?$", raw, flags=re.I)
    if m_yt_search and ("youtube" in low or ("video" in low and not low.startswith("cari file "))):
        return {"tool": "youtube_search", "arg": m_yt_search.group(1).strip()}

    if not is_concept_q and (re.search(r"\b(?:mute|bisukan)\b", low)):
        return {"tool": "mute", "arg": ""}

    if not is_concept_q and (
        "volume" in low
        or ("suara" in low and (_extract_number_arg(low) is not None or any(k in low for k in ("naik", "besar", "keras", "tambah", "up", "turun", "kecil", "pelan", "kurang", "down"))))
    ):
        num = _extract_number_arg(low)
        if num is not None:
            return {"tool": "volume", "arg": num}
        if any(k in low for k in ("naik", "besar", "keras", "tambah", "up")):
            return {"tool": "volume_delta", "arg": "6"}
        if any(k in low for k in ("turun", "kecil", "pelan", "kurang", "down")):
            return {"tool": "volume_delta", "arg": "-6"}
        return {"tool": "volume", "arg": "50"}

    if re.search(r"\b(?:brightness|kecerahan|terang\s+layar|layar\s+terang|redup(?:kan)?\s+layar)\b", low) or (
        re.match(r"^(?:atur|set|ubah|naikkan|turunkan)\b.*\bterang\b", low)
    ):
        num = _extract_number_arg(low)
        return {"tool": "brightness", "arg": num if num is not None else "60"}

    if not is_concept_q and (low.startswith(("ingat ", "ingatkan ")) or re.match(r"^(?:jarvis,?\s*|geanz,?\s*)?(?:tolong\s+)?ingatkan\b", low)):
        content = re.sub(r"^(jarvis,?\s*|geanz,?\s*)?(tolong\s+)?(ingat|ingatkan)\s+", "", raw, flags=re.I).strip()
        return {"tool": "remember", "arg": content}

    if any(k in low for k in ("apa yang kuingat", "cek memori", "lihat memori", "cari memori", "daftar pengingat", "ingatanku")):
        m_topic = re.search(r"\b(?:tentang|soal|mengenai|terkait)\s+(.+)$", raw, flags=re.I)
        q_mem = m_topic.group(1).strip() if m_topic else ""
        if not q_mem and low.startswith("cari memori "):
            q_mem = re.sub(r"^cari memori\s+", "", raw, flags=re.I).strip()
        return {"tool": "recall", "arg": q_mem}

    # Explicit drive/file searches and readers must precede generic PDF/pasal QA check
    if any(k in low for k in ("di seluruh laptop", "di semua drive", "di drive d", "di drive o", "seluruh lapto", "file terbaru")) and any(w in low for w in ("cari", "temukan", "apa saja", "file")):
        q = re.sub(r"^(?:tolong\s+)?(?:cari(?:kan)?|temukan)\s+(?:file|folder)?\s*", "", raw, flags=re.I)
        q = re.sub(r"\s+(?:di seluruh laptop|di semua drive|seluruh laptop.*)$", "", q, flags=re.I).strip()
        return {"tool": "search_all_drives", "arg": q or raw}

    if re.match(r"^(?:lihat|cek|buka)\s+(?:isi\s+)?(?:drive\s+[a-z]|folder\s+.+|[cdof]:\\)", low):
        tgt = re.sub(r"^(?:lihat|cek|buka)\s+(?:isi\s+)?(?:drive\s+|folder\s+)?", "", raw, flags=re.I).strip()
        return {"tool": "file_operation", "arg": f"list|{tgt}"}

    if low.startswith(("cari file ", "kirim file ", "ambil file ")):
        q = re.sub(r"^(cari|kirim|ambil)\s+file\s+", "", raw, flags=re.I).strip()
        return {"tool": "search_file", "arg": q}

    if (
        re.match(r"^(?:baca|ringkas|rangkum|analisa)\s+(?:file|dokumen)\s+", low)
        or (not is_concept_q and re.search(r"\b(?:tanya file|isi file|isi dokumen|rangkum file|pasal|pdf)\b", low))
    ):
        if re.match(r"^(?:baca|ringkas|rangkum|analisa)\s+(?:file|dokumen)\s+", low):
            q = re.sub(r"^(?:baca|ringkas|rangkum|analisa)\s+(?:file|dokumen)\s+", "", raw, flags=re.I).strip()
            return {"tool": "read_any_file", "arg": q}
        return {"tool": "ask_doc", "arg": raw}

    if (
        re.search(r"\b(?:word|docx|excel|xlsx|spreadsheet|html|laporan|ppt|pptx|powerpoint|presentasi|slide)\b", low)
        and re.match(r"^(?:buat|buatkan|bikin|bikinkan)\s+", low)
    ):
        spec = re.sub(r"^(?:buat|buatkan|bikin|bikinkan)\s+(?:file|dokumen|deck)?\s*", "", raw, flags=re.I).strip()
        m_split = re.match(r"^(.+?)\s+(?:tentang|mengenai|berisi|isi|topik)\s+(.+)$", spec, flags=re.I)
        if m_split:
            spec = f"{m_split.group(1).strip()}|||{m_split.group(2).strip()}"
        return {"tool": "create_rich_document", "arg": spec}

    m_clear = re.match(r"^(?:hapus|bersihkan)\s+(?:semua\s+)?isi(?:\s+di)?\s+([a-zA-Z0-9_\- ]+)$", low)
    if m_clear:
        app_name = re.sub(r"\s+(yang terbuka|sekarang)$", "", m_clear.group(1)).strip()
        return {"tool": "clear_app_text", "arg": app_name}

    m_type_in = re.match(r"^(?:tulis|tuliskan|ketik|ketikkan)\s+di\s+([a-zA-Z0-9_]+)\s+(.+)$", raw, flags=re.I)
    if m_type_in:
        return {"tool": "type_in_app", "arg": f"{m_type_in.group(1).strip()}|||{m_type_in.group(2).strip()}"}

    m_type_only_app = re.match(r"^(?:tulis|tuliskan|ketik|ketikkan)\s+di\s+([a-zA-Z0-9_]+)$", raw, flags=re.I)
    if m_type_only_app:
        return {"tool": "focus", "arg": m_type_only_app.group(1).strip()}

    if re.match(r"^(tulis|tuliskan|ketik|ketikkan)(?:\s+juga+|\s+lagi)?\s+", low):
        if re.search(
            r"\b(puisi|puisinya|pantun|cerita|kisah|lirik|surat|email|artikel|esai|kode|script|skrip|pidato|doa|ucapan|rangkuman|ringkasan|caption|quote|buatkan|karangkan)\b",
            low,
        ):
            return {"tool": "chat", "arg": raw}
        txt = re.sub(r"^(tulis|tuliskan|ketik|ketikkan)(?:\s+juga+|\s+lagi)?\s+", "", raw, flags=re.I).strip()
        return {"tool": "type_text", "arg": txt}

    if any(k in low for k in ("lihat tombol", "cek tombol", "elemen layar", "ui inspect", "lihat menu")):
        return {"tool": "ui_inspect", "arg": ""}

    m_click = re.match(r"^(?:klik|pencet tombol|tekan tombol)\s+(.+)$", raw, flags=re.I)
    if m_click:
        return {"tool": "ui_click", "arg": m_click.group(1).strip()}

    if re.match(r"^(tekan|pencet)\s+", low):
        key = re.sub(r"^(tekan|pencet)\s+", "", raw, flags=re.I).strip()
        return {"tool": "hotkey", "arg": key}

    if any(k in low for k in ("daftar aplikasi", "list aplikasi", "aplikasi terinstal", "aplikasi apa saja", "cek aplikasi")):
        q = re.sub(r".*(?:daftar aplikasi|list aplikasi|aplikasi terinstal|aplikasi apa saja|cek aplikasi)\s*", "", low).strip()
        return {"tool": "list_apps", "arg": q}

    if any(k in low for k in ("proses boros", "boros ram", "cek proses", "top proses")):
        return {"tool": "top_processes", "arg": ""}

    if any(k in low for k in ("baca clipboard", "isi clipboard", "cek clipboard")):
        return {"tool": "read_clipboard", "arg": ""}

    if low in ("sleep", "tidur", "tidurkan laptop", "mode sleep"):
        return {"tool": "sleep_pc", "arg": ""}

    if re.match(r"^(?:restart|nyalakan ulang|mulai ulang)\s*(?:laptop|pc|komputer)?$", low):
        m_min = re.search(r"(\d+)", low)
        return {"tool": "restart_pc", "arg": m_min.group(1) if m_min else "1"}

    if "scroll ke bawah" in low or "gulir ke bawah" in low or low == "scroll bawah":
        return {"tool": "scroll_screen", "arg": "down"}

    if "scroll ke atas" in low or "gulir ke atas" in low or low == "scroll atas":
        return {"tool": "scroll_screen", "arg": "up"}

    if "minimize semua" in low or "tampilkan desktop" in low:
        return {"tool": "manage_window", "arg": "minimize_all|||"}

    m_win = re.match(r"^(minimize|maximize|restore)\s+(.+)$", low)
    if m_win:
        return {"tool": "manage_window", "arg": f"{m_win.group(1)}|||{m_win.group(2).strip()}"}

    if low.startswith("buat file ") and " isi " in low:
        m = re.match(r"^buat file\s+(.+?)\s+isi\s+(.+)$", raw, flags=re.I)
        if m:
            return {"tool": "create_file", "arg": f"{m.group(1).strip()}|||{m.group(2).strip()}"}

    if low.startswith(("fokus ", "fokus ke ", "pindah ke ")):
        q = re.sub(r"^(fokus ke|fokus|pindah ke)\s+", "", raw, flags=re.I).strip()
        return {"tool": "focus", "arg": q}

    if re.match(r"^(?:buka+|bukain|bukakan)\s+", low):
        target_app = re.sub(r"^(?:buka+|bukain|bukakan)\s+", "", raw, flags=re.I).strip()
        if not re.search(r"\b(?:di|ke|dari|pakai|pake|via|lewat|untuk|buat|yang|yg|browser|bros+er|bbros+er)\b|\?", target_app, flags=re.I) and len(target_app.split()) <= 4:
            return {"tool": "open", "arg": target_app}
        return {"tool": "chat", "arg": raw_orig or raw}

    if re.match(r"^(?:tutup|close|matikan)\s+semua\s+(?:aplikasi|jendela).*$", low):
        return {"tool": "manage_window", "arg": "close_all_safe|||"}

    if re.match(r"^(?:tutup|close|matikan)\s+semua\s+browser.*$", low):
        return {"tool": "close", "arg": "semua browser"}

    if low in ("tutup", "tutup kembali", "tutup lagi", "tutup itu", "tutup barusan", "tutup yang tadi", "close"):
        return {"tool": "close", "arg": "terakhir"}

    if re.match(r"^(?:tutup+|close|matikan)\s+", low):
        target = re.sub(r"^(?:tutup+|close|matikan)\s+", "", raw, flags=re.I).strip()
        cleaned_t = _clean_close_target(target)
        return {"tool": "close", "arg": cleaned_t or "terakhir"}

    fuzzy_hit = _fuzzy_quick_route(raw, low)
    if fuzzy_hit is not None:
        return fuzzy_hit

    return {"tool": "chat", "arg": raw_orig or raw}


def match_macro_for_command(command_text: str, macros: Optional[List[Dict[str, Any]]] = None) -> Optional[Dict[str, Any]]:
    low = (command_text or "").strip().lower()
    if not low:
        return None
    for macro in (macros if macros is not None else list_macros()):
        trig = (macro.get("trigger_phrase") or "").strip().lower()
        if not trig:
            continue
        if low == trig or low == f"jalankan {trig}":
            return macro
        if len(trig) >= 4 and re.search(rf"\b{re.escape(trig)}\b", low):
            return macro
    return None


def plan_local(command_text: str) -> List[Dict[str, Any]]:
    low = (command_text or "").strip().lower()
    if low.startswith(_NON_SPLIT_PREFIXES) or _CONCEPTUAL_Q_RE.match(low) or low.startswith(("ingat ", "ingatkan ")) or "?" in command_text:
        return [_parse_single_clause(command_text)]

    taught_whole = parse_teach_instruction(command_text)
    if taught_whole:
        if taught_whole["kind"] == "skill":
            return [{"tool": "teach_skill", "arg": f"{taught_whole['trigger']}|||{taught_whole['action']}"}]
        return [{"tool": "set_profile", "arg": f"{taught_whole['key']}|||{taught_whole['value']}"}]

    macro = match_macro_for_command(command_text)
    if macro:
        steps: List[Dict[str, Any]] = []
        for s in macro.get("steps", []):
            steps.append(_parse_single_clause(s))
        if steps:
            return steps

    if re.search(r"\b(kamera|webcam)\b", low) and re.search(r"\b(foto|potret|jepret|selfie|capture)\b", low):
        return [{"tool": "camera_photo", "arg": ""}]

    if re.search(
        r"\b(?:tulis|tuliskan|ketik|ketikkan|buatkan|karangkan|ceritakan)\b.{0,80}\b(?:puisi|puisinya|pantun|cerita|kisah|dongeng|lirik|surat|email|artikel|esai|kode|script|skrip|pidato|doa|ucapan|rangkuman|ringkasan|caption|quote)\b",
        low,
    ) or re.match(r"^(?:cari\s+(?:cerita|kisah|dongeng)|ceritakan|dongengkan)\b", low):
        return [{"tool": "chat", "arg": command_text}]

    # "tulis status baterai" / "tulis di notepad status laptop" -> fetch live info then type & display it
    m_type_info = re.match(
        r"^(?:tulis|tuliskan|ketik|ketikkan)(?:\s+di\s+([a-zA-Z0-9_]+))?\s+(status\s+baterai.*|baterai.*|status\s+laptop.*|cek\s+wifi.*|status\s+wifi.*|cek\s+ip.*|spek\s+laptop.*|cuaca.*)$",
        low,
    )
    if m_type_info:
        target_app = (m_type_info.group(1) or "").strip()
        info_clause = (m_type_info.group(2) or "").strip()
        info_step = _parse_single_clause(info_clause)
        if info_step.get("tool") not in ("chat", "type_text"):
            write_step = (
                {"tool": "type_in_app", "arg": f"{target_app}|||{{{{PREV}}}}"}
                if target_app
                else {"tool": "type_text", "arg": "{{PREV}}"}
            )
            return [info_step, write_step]

    split_src = command_text.strip()
    if any(k in low for k in ("uninstall", "uninstal", "copot")):
        split_src = re.sub(
            r"\s+(?:dan|serta|beserta)\s+(?:juga\s+)?(?:semua\s+)?(?:sampah|sisa|folder\s*sisa)[a-z0-9\-\s]*$",
            "",
            split_src,
            flags=re.I,
        ).strip()

    clauses = re.split(r"\s+(?:lalu|terus|kemudian)\s+|\s+dan\s+|,\s*", split_src, flags=re.I)
    plan: List[Dict[str, Any]] = []
    for c in clauses:
        cl = c.strip()
        if not cl:
            continue
        cl_low = cl.lower()
        if re.search(r"\b(?:rangkum|ringkas|catat|salin)\b.*\b(?:isi|isinya|isisnya|halaman|layar|tampilan)\b.*\bke\s+notepad\b", cl_low):
            plan.append({"tool": "vision_screen", "arg": "Rangkum isi penting halaman yang tampil di layar saat ini secara ringkas & jelas dalam Bahasa Indonesia tanpa simbol bintang."})
            plan.append({"tool": "open", "arg": "notepad"})
            plan.append({"tool": "type_in_app", "arg": "notepad|||{{PREV}}"})
        else:
            plan.append(_parse_single_clause(cl))
    return plan or [{"tool": "chat", "arg": command_text}]
