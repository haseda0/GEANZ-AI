from __future__ import annotations

import asyncio
import json
import os
import re
import shutil
import time
import urllib.parse
import xml.etree.ElementTree as ET
import zipfile
from datetime import datetime
from html import unescape
from pathlib import Path
from typing import Any, Dict, List, Optional

import httpx
import psutil
from pypdf import PdfReader

from .config import AppConfig, get_real_desktop_dir
from .llm_gateway import (
    _clean_llm_text,
    is_gemini_cooling,
    is_openai_cooling,
    trip_gemini_cooldown,
    trip_openai_cooldown,
)
from .ufo_bridge import (
    GEMINI_MODELS,
    OPENROUTER_FALLBACKS,
    collect_gemini_keys,
    extract_gemini_text,
    gemini_gen_config,
    post_gemini_with_rotation,
)

_SKIP_DIR_NAMES = {
    "windows", "$recycle.bin", "system volume information", "winsxs",
    "programdata", "node_modules", ".git", ".venv", "venv", "__pycache__",
    "site-packages", "cache", "temp", "tmp", "appdata",
}

_PROTECTED_ROOTS = {
    "c:\\", "c:\\windows", "c:\\windows\\system32", "c:\\program files", "c:\\program files (x86)",
}

_TEXT_READABLE_EXTS = {
    ".txt", ".md", ".csv", ".json", ".yaml", ".yml", ".py", ".js", ".ts",
    ".html", ".htm", ".xml", ".log", ".ini", ".cfg", ".ps1", ".bat", ".sql",
}


async def _query_gemini_smart(
    prompt: str,
    cfg: AppConfig,
    gemini_cands: tuple[str, ...],
    max_tokens: int,
    temperature: float,
    tier: str,
) -> Optional[str]:
    if not (collect_gemini_keys(cfg) and not is_gemini_cooling()):
        return None
    data, _model, kind = await post_gemini_with_rotation(
        cfg,
        gemini_cands,
        lambda model: {
            "contents": [{"parts": [{"text": prompt}]}],
            "generationConfig": gemini_gen_config(
                model, temperature=temperature, maxOutputTokens=max_tokens
            ),
        },
        timeout_sec=16.0 if tier == "frontier" else 14.0,
    )
    if data:
        txt = _clean_llm_text(extract_gemini_text(data))
        if txt:
            return txt
    elif kind in ("auth", "rate_limit"):
        trip_gemini_cooldown(15.0 if kind == "rate_limit" else 180.0)
    elif kind == "network":
        trip_gemini_cooldown(45.0)
    return None


async def _query_ollama_smart(
    prompt: str,
    cfg: AppConfig,
    max_tokens: int,
    temperature: float,
    tier: str,
) -> Optional[str]:
    """Queries a verified local/LAN Ollama instance cleanly without external API keys."""
    from .godmode import is_allowed_local_llm_url
    from .llm_gateway import _pick_ollama_model

    base = (cfg.ollama_url or "http://localhost:11434").rstrip("/")
    if not is_allowed_local_llm_url(base):
        return None
    model = await _pick_ollama_model(cfg)
    if not model:
        return None
    try:
        async with httpx.AsyncClient(timeout=22.0, follow_redirects=False) as client:
            r = await client.post(
                f"{base}/api/chat",
                json={
                    "model": model,
                    "messages": [{"role": "user", "content": prompt}],
                    "stream": False,
                    "options": {
                        "temperature": temperature,
                        "num_predict": min(max_tokens, 1400 if tier == "frontier" else 950),
                    },
                },
            )
            r.raise_for_status()
            msg = r.json().get("message") or {}
            txt = _clean_llm_text(str(msg.get("content") or r.json().get("response") or ""))
            if txt:
                return txt
    except Exception:
        return None
    return None


async def _query_openai_compat_smart(
    prompt: str,
    cfg: AppConfig,
    max_tokens: int,
    temperature: float,
    tier: str,
) -> Optional[str]:
    from .godmode import is_allowed_local_llm_url

    o_key = (cfg.openai_compat_key or "").strip()
    base = (cfg.openai_compat_base_url or "https://openrouter.ai/api/v1").rstrip("/")
    is_local = is_allowed_local_llm_url(base)
    if not is_local and not (o_key and not is_openai_cooling()):
        return None
    models = [cfg.openai_compat_model or ("llama3.2" if is_local else OPENROUTER_FALLBACKS[0])]
    if o_key.startswith("sk-or-"):
        base = "https://openrouter.ai/api/v1"
        models = (
            [OPENROUTER_FALLBACKS[1], OPENROUTER_FALLBACKS[2], OPENROUTER_FALLBACKS[0]]
            if tier == "frontier" and len(OPENROUTER_FALLBACKS) >= 3
            else list(OPENROUTER_FALLBACKS[:2])
        )
    token_cap = 1400 if tier == "frontier" else 950
    net_fails = 0
    for model in models:
        try:
            auth_header = f"Bearer {o_key if o_key else 'ollama'}"
            async with httpx.AsyncClient(timeout=16.0, follow_redirects=False) as client:
                r = await client.post(
                    f"{base}/chat/completions",
                    headers={"Authorization": auth_header},
                    json={
                        "model": model,
                        "messages": [{"role": "user", "content": prompt}],
                        "temperature": temperature,
                        "max_tokens": min(max_tokens, token_cap),
                    },
                )
                if r.status_code in (401, 403, 429):
                    if not is_local:
                        trip_openai_cooldown(300.0)
                    break
                r.raise_for_status()
                txt = _clean_llm_text(str(((r.json().get("choices") or [{}])[0].get("message") or {}).get("content") or ""))
                if txt:
                    return txt
        except (httpx.ConnectError, httpx.TimeoutException, OSError):
            net_fails += 1
            if net_fails >= 2 and not is_local:
                trip_openai_cooldown(60.0)
                break
        except Exception:
            continue
    return None


async def ask_smart_llm(
    prompt: str,
    cfg: Optional[AppConfig],
    max_tokens: int = 700,
    temperature: float = 0.25,
    tier: str = "standard",
    prefer_provider: str = "auto",
) -> Optional[str]:
    """Queries Gemini, OpenAI-compatible, or Local Ollama provider with tier routing & fallback."""
    if not cfg:
        return None
    from .godmode import select_gemini_models_for_tier

    gemini_cands = select_gemini_models_for_tier(tier)
    pref = (prefer_provider or "auto").strip().lower()
    if pref == "ollama":
        out = await _query_ollama_smart(prompt, cfg, max_tokens, temperature, tier)
        if out:
            return out
    if pref == "openai_compat":
        out = await _query_openai_compat_smart(prompt, cfg, max_tokens, temperature, tier)
        if out:
            return out
        out_g = await _query_gemini_smart(prompt, cfg, gemini_cands, max_tokens, temperature, tier)
        return out_g or await _query_ollama_smart(prompt, cfg, max_tokens, temperature, tier)

    out = await _query_gemini_smart(prompt, cfg, gemini_cands, max_tokens, temperature, tier)
    if out:
        return out
    out_o = await _query_openai_compat_smart(prompt, cfg, max_tokens, temperature, tier)
    return out_o or await _query_ollama_smart(prompt, cfg, max_tokens, temperature, tier)


def _fetch_google_news_rss(query: str, max_items: int = 6) -> List[Dict[str, str]]:
    headers = {"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) GEANZ-Assistant/2.0"}
    q = (query or "").strip()
    urls = []
    if q and not re.fullmatch(r"(?:berita|news|update|hari ini|terbaru|\s)+", q, flags=re.I):
        urls.append(f"https://news.google.com/rss/search?q={urllib.parse.quote_plus(q)}&hl=id&gl=ID&ceid=ID:id")
    urls.append("https://news.google.com/rss?hl=id&gl=ID&ceid=ID:id")

    seen: set[str] = set()
    items: List[Dict[str, str]] = []
    for url in urls:
        try:
            r = httpx.get(url, headers=headers, timeout=8.0, follow_redirects=True)
            if r.status_code != 200:
                continue
            root = ET.fromstring(r.text)
            for item in root.findall(".//item"):
                title = (item.findtext("title") or "").strip()
                pub = (item.findtext("pubDate") or "").strip()
                src_el = item.find("source")
                source = (src_el.text or "").strip() if src_el is not None and src_el.text else ""
                if title and title not in seen:
                    seen.add(title)
                    items.append({"kind": "Berita", "title": title, "date": pub, "source": source})
                    if len(items) >= max_items:
                        return items
        except Exception:
            continue
    return items


def _fetch_ddg_results(query: str, max_items: int = 5) -> List[Dict[str, str]]:
    out: List[Dict[str, str]] = []
    # 1. Primary multi-engine metasearch via deedy5/ddgs (Google/Bing/DDG/Yahoo/News)
    try:
        from ddgs import DDGS

        with DDGS() as ddgs:
            is_news = any(w in (query or "").lower() for w in ("berita", "news", "update", "terbaru", "hari ini", "kabar"))
            rows = list(ddgs.news(query, region="id-id", max_results=max_items)) if is_news else list(ddgs.text(query, region="id-id", max_results=max_items))
            if not rows and is_news:
                rows = list(ddgs.text(query, region="id-id", max_results=max_items))
            for item in rows[:max_items]:
                title = str(item.get("title") or "").strip()
                snip = str(item.get("body") or item.get("snippet") or "").strip()
                url = str(item.get("href") or item.get("url") or "").strip()
                if title:
                    out.append({"kind": "Berita" if is_news else "Web", "title": title, "snippet": snip[:350], "url": url})
        if out:
            return out
    except Exception:
        pass

    # 2. Direct DuckDuckGo HTML fallback
    headers = {"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124.0 Safari/537.36"}
    try:
        r = httpx.post(
            "https://html.duckduckgo.com/html/",
            data={"q": query},
            headers=headers,
            timeout=8.0,
            follow_redirects=True,
        )
        if r.status_code != 200:
            return out
        blocks = re.findall(
            r'<a[^>]*class="result__a"[^>]*href="([^"]+)"[^>]*>(.*?)</a>.*?<a[^>]*class="result__snippet"[^>]*>(.*?)</a>',
            r.text,
            flags=re.S | re.I,
        )
        for href, title_html, snip_html in blocks[:max_items]:
            title = unescape(re.sub(r"<[^>]+>", "", title_html)).strip()
            snip = unescape(re.sub(r"<[^>]+>", "", snip_html)).strip()
            clean_url = href
            m_uddg = re.search(r"uddg=([^&]+)", href)
            if m_uddg:
                clean_url = urllib.parse.unquote(m_uddg.group(1))
            if title:
                out.append({"kind": "Web", "title": title, "snippet": snip, "url": clean_url})
    except Exception:
        pass
    return out


def _fetch_wiki_summary(query: str) -> List[Dict[str, str]]:
    headers = {"User-Agent": "GEANZ-Assistant/2.0"}
    out: List[Dict[str, str]] = []
    try:
        wr = httpx.get(
            "https://id.wikipedia.org/w/api.php",
            params={"action": "query", "list": "search", "srsearch": query, "format": "json", "srlimit": 2},
            headers=headers,
            timeout=6.0,
        )
        if wr.status_code == 200:
            for hit in wr.json().get("query", {}).get("search", [])[:2]:
                snip = unescape(re.sub(r"<[^>]+>", "", hit.get("snippet", ""))).strip()
                if snip:
                    out.append({"kind": "Wiki", "title": str(hit.get("title", "")), "snippet": snip})
    except Exception:
        pass
    return out


def _is_safe_public_url(url: str) -> bool:
    """Blocks private, loopback, link-local, metadata, and non-HTTP(S) URLs against SSRF."""
    import ipaddress
    import socket

    if not url or len(url) > 2048:
        return False
    try:
        parsed = urllib.parse.urlparse(url.strip())
    except Exception:
        return False
    if parsed.scheme.lower() not in ("http", "https"):
        return False
    host = (parsed.hostname or "").strip().lower()
    if not host or host in ("localhost", "localhost.localdomain") or host.endswith(".local") or host.endswith(".internal"):
        return False
    if parsed.scheme.lower() == "https":
        try:
            import geanz_core as _rs_core

            ok, _reason = _rs_core.validate_https_url(url.strip())
            if not ok:
                return False
        except Exception:
            pass
    try:
        infos = socket.getaddrinfo(host, parsed.port or (443 if parsed.scheme.lower() == "https" else 80), proto=socket.IPPROTO_TCP)
    except Exception:
        return False
    if not infos:
        return False
    for _fam, _kind, _proto, _canon, sockaddr in infos:
        ip_str = str(sockaddr[0]).split("%", 1)[0]
        try:
            ip_obj = ipaddress.ip_address(ip_str)
            if (
                ip_obj.is_private
                or ip_obj.is_loopback
                or ip_obj.is_link_local
                or ip_obj.is_multicast
                or ip_obj.is_reserved
                or ip_obj.is_unspecified
            ):
                return False
        except Exception:
            return False
    return True


def _fetch_page_excerpt(url: str) -> str:
    current = (url or "").strip()
    if not current or not _is_safe_public_url(current):
        return ""
    try:
        r = None
        for _hop in range(3):
            if not _is_safe_public_url(current):
                return ""
            r = httpx.get(
                current,
                headers={"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/124.0"},
                timeout=4.5,
                follow_redirects=False,
            )
            if r.status_code in (301, 302, 303, 307, 308):
                loc = (r.headers.get("location") or "").strip()
                if not loc:
                    return ""
                current = urllib.parse.urljoin(current, loc)
                continue
            break
        if r is None or r.status_code != 200 or "text/html" not in (r.headers.get("content-type") or "").lower():
            return ""
        try:
            import trafilatura

            extracted = trafilatura.extract(r.text, include_comments=False, include_tables=False, favor_precision=True)
            if extracted and len(extracted.strip()) > 60:
                return re.sub(r"\s+", " ", extracted).strip()[:1200]
        except Exception:
            pass
        html = re.sub(r"<(script|style|noscript)[^>]*>.*?</\1>", " ", r.text, flags=re.S | re.I)
        paras = [unescape(re.sub(r"<[^>]+>", " ", p)).strip() for p in re.findall(r"<p[^>]*>(.*?)</p>", html, flags=re.S | re.I)]
        text = " ".join(re.sub(r"\s+", " ", p) for p in paras if len(p) > 45)
        return text[:1000]
    except Exception:
        return ""


async def web_research(query: str, cfg: Optional[AppConfig] = None) -> str:
    """Real-time web & news search + AI synthesis without opening passive tabs."""
    q = (query or "").strip()
    if not q:
        return "Sebutkan topik, berita, atau pertanyaan yang ingin diriset."

    news_task = asyncio.to_thread(_fetch_google_news_rss, q, 6)
    ddg_task = asyncio.to_thread(_fetch_ddg_results, q, 5)
    wiki_task = asyncio.to_thread(_fetch_wiki_summary, q)
    news_items, ddg_items, wiki_items = await asyncio.gather(news_task, ddg_task, wiki_task)

    is_news_query = any(w in q.lower() for w in ("berita", "update", "hari ini", "terbaru", "kabar", "isu", "trending", "papua", "indonesia"))
    evidence_lines: List[str] = []
    for n in news_items[:6]:
        src = f" ({n['source']})" if n.get("source") else ""
        dt = f" [{n['date'][:16]}]" if n.get("date") else ""
        evidence_lines.append(f"[Berita]{src}{dt} {n['title']}")

    top_urls = [d["url"] for d in ddg_items[:2] if d.get("url") and not is_news_query]
    excerpts = await asyncio.gather(*[asyncio.to_thread(_fetch_page_excerpt, u) for u in top_urls]) if top_urls else []

    for idx, d in enumerate(ddg_items[:4]):
        extra = f" | Konten: {excerpts[idx][:350]}" if idx < len(excerpts) and excerpts[idx] else ""
        evidence_lines.append(f"[Web] {d['title']}: {d.get('snippet', '')}{extra}")
    for w in wiki_items[:2]:
        evidence_lines.append(f"[Wiki] {w['title']}: {w.get('snippet', '')}")

    if not evidence_lines:
        return f"Tidak berhasil mengambil hasil live web untuk '{q}' saat ini. Cek koneksi internet."

    raw_block = "\n".join(evidence_lines[:10])
    if cfg and (cfg.gemini_api_key.strip() or cfg.openai_compat_key.strip()):
        now_str = datetime.now().strftime("%Y-%m-%d %H:%M")
        is_story = any(w in q.lower() for w in ("cerita", "kisah", "dongeng", "legenda", "lirik", "resep"))
        if is_story:
            prompt = (
                f"Kamu adalah GEANZ Super AI. Permintaan user: {q}\n"
                f"Referensi singkat yang ditemukan:\n{raw_block[:1500]}\n\n"
                "INSTRUKSI PENTING: JANGAN hanya merangkum daftar situs/link berita! "
                "Langsung sajikan satu kisah utuh paling mencekam dan ringkas (3-5 paragraf pendek) yang berakhir dengan penutup lengkap dan utuh, "
                "dalam Bahasa Indonesia yang mengalir alami dan enak didengarkan tanpa simbol Markdown atau tanda bintang."
            )
            ans = await ask_smart_llm(prompt, cfg, max_tokens=950, temperature=0.5)
        else:
            prompt = (
                f"Kamu adalah GEANZ Super AI. Sekarang: {now_str}.\n"
                f"Pertanyaan/Permintaan user: {q}\n\n"
                "DATA LIVE WEB & BERITA:\n"
                f"{raw_block}\n\n"
                "INSTRUKSI:\n"
                "1. Langsung jawab ke inti dalam Bahasa Indonesia alami yang nyaman dibacakan suara (DILARANG membuka dengan 'Halo! Berikut adalah...' dan hindari simbol bintang Markdown).\n"
                "2. WAJIB hanya menyebut fakta, judul, sumber, dan angka yang benar-benar ada pada data di atas.\n"
                "3. Awali 1-2 kalimat ringkasan utama, lalu maksimal 3-4 poin paling penting secara singkat."
            )
            ans = await ask_smart_llm(prompt, cfg, max_tokens=500, temperature=0.2)
        if ans:
            return ans

    return f"Hasil riset web untuk '{q}':\n" + "\n".join(f"• {ln}" for ln in evidence_lines[:6])


def get_fixed_drives() -> List[Path]:
    drives: List[Path] = []
    try:
        for p in psutil.disk_partitions():
            if p.mountpoint and ("fixed" in (p.opts or "").lower() or p.fstype):
                mp = Path(p.mountpoint)
                if mp.exists():
                    drives.append(mp)
    except Exception:
        pass
    if not drives and Path("C:\\").exists():
        drives.append(Path("C:\\"))
    return drives


def search_all_drives(query: str, limit: int = 12, include_dirs: bool = True) -> List[Dict[str, str]]:
    """Fast cross-drive search spanning C:, D:, O: and user libraries with type/recency & drive filters."""
    raw_low = (query or "").lower().strip()
    ext_aliases = {
        "pdf": {".pdf"},
        "word": {".docx", ".doc"},
        "docx": {".docx"},
        "excel": {".xlsx", ".xls"},
        "xlsx": {".xlsx"},
        "foto": {".png", ".jpg", ".jpeg", ".webp"},
        "gambar": {".png", ".jpg", ".jpeg", ".webp"},
        "video": {".mp4", ".mkv", ".mov", ".avi"},
        "audio": {".mp3", ".wav", ".m4a"},
    }
    wanted_exts: set[str] = set()
    recent_mode = any(k in raw_low for k in ("terbaru", "recent", "paling baru"))
    drv_filter: Optional[str] = None
    m_drv = re.search(r"\b(?:drive\s+)?([cdo]):?\b", raw_low)
    if m_drv and ("drive" in raw_low or f"{m_drv.group(1)}:" in raw_low):
        drv_filter = f"{m_drv.group(1).upper()}:\\"

    clean_words: List[str] = []
    for tok in re.split(r"[\s._-]+", raw_low):
        if not tok:
            continue
        if tok in ("terbaru", "recent", "paling", "baru", "semua", "file", "dokumen", "di", "drive", "laptop"):
            continue
        if drv_filter and tok in (drv_filter[0].lower(), f"{drv_filter[0].lower()}:"):
            continue
        if tok in ext_aliases and ("." not in raw_low):
            wanted_exts.update(ext_aliases[tok])
            continue
        clean_words.append(tok)

    tokens = clean_words
    if not tokens and not wanted_exts and not recent_mode:
        return []

    home = Path.home()
    seeds: List[tuple[Path, int]] = []
    if drv_filter:
        dp = Path(drv_filter)
        if dp.exists():
            seeds.append((dp, 5))
    else:
        for d in (get_real_desktop_dir(), home / "Documents", home / "Downloads", home / "Pictures", home / "Videos", home / "OneDrive"):
            if d.exists() and d.is_dir():
                seeds.append((d, 5))
        for drv in get_fixed_drives():
            s_drv = str(drv).upper()
            if s_drv.startswith("C:"):
                seeds.append((home, 4))
                seeds.append((drv, 2))
            else:
                seeds.append((drv, 5))

    seen_paths: set[str] = set()
    hits: List[tuple[float, Dict[str, str]]] = []
    deadline = time.monotonic() + 4.8

    def _scan_dir(folder: Path, depth_left: int) -> None:
        if time.monotonic() > deadline or len(hits) >= limit * 6:
            return
        try:
            with os.scandir(folder) as it:
                entries = list(it)
        except Exception:
            return
        for ent in entries:
            if time.monotonic() > deadline:
                break
            name = ent.name
            low_name = name.lower()
            if low_name.startswith(".") or low_name in _SKIP_DIR_NAMES:
                continue
            full_str = ent.path
            norm_key = full_str.lower()
            is_dir = False
            try:
                is_dir = ent.is_dir(follow_symlinks=False)
            except Exception:
                continue

            if (not is_dir or (include_dirs and not wanted_exts and not recent_mode)) and norm_key not in seen_paths:
                ext_ok = (not wanted_exts) or (Path(name).suffix.lower() in wanted_exts)
                if not ext_ok:
                    continue
                if tokens:
                    matched = sum(1 for tok in tokens if tok in low_name)
                    name_ok = matched == len(tokens) or (len(tokens) > 1 and matched >= max(2, len(tokens) - 1))
                else:
                    matched = 0
                    name_ok = not is_dir
                if name_ok:
                    seen_paths.add(norm_key)
                    try:
                        st = ent.stat(follow_symlinks=False)
                        mtime = st.st_mtime
                        size_kb = round(st.st_size / 1024, 1) if not is_dir else 0
                    except Exception:
                        mtime, size_kb = 0.0, 0
                    stem = Path(name).stem.lower()
                    exact_bonus = 5.0 if (tokens and stem == " ".join(tokens)) else 0.0
                    score = (mtime if recent_mode else (matched * 3.0 + exact_bonus + (0.5 if not is_dir else 0.0) + (mtime / 1e11)))
                    hits.append(
                        (
                            score,
                            {
                                "name": name,
                                "path": full_str,
                                "type": "Folder" if is_dir else "File",
                                "size_kb": str(size_kb),
                            },
                        )
                    )
            if is_dir and depth_left > 1:
                _scan_dir(Path(full_str), depth_left - 1)

    for root_dir, max_d in seeds:
        if time.monotonic() > deadline:
            break
        _scan_dir(root_dir, max_d)

    if not hits and tokens and not recent_mode and not wanted_exts:
        try:
            import geanz_core as _rs_core

            rs_roots = [str(r) for r, _ in seeds[:6]]
            for p_str in _rs_core.find_files_fast(rs_roots, " ".join(tokens), limit):
                p = Path(p_str)
                if _is_protected_system_path(p):
                    continue
                size_kb = round(p.stat().st_size / 1024, 1) if p.is_file() else 0
                hits.append((1.0, {"name": p.name, "path": str(p), "type": "File", "size_kb": str(size_kb)}))
        except Exception:
            pass

    hits.sort(key=lambda x: x[0], reverse=True)
    return [h[1] for h in hits[:limit]]


def _extract_any_file_text(path: Path) -> str:
    ext = path.suffix.lower()
    if ext == ".pdf":
        reader = PdfReader(str(path))
        chunks = []
        for idx, page in enumerate(reader.pages[:15], start=1):
            t = re.sub(r"\s+", " ", (page.extract_text() or "")).strip()
            if t:
                chunks.append(f"[Hal {idx}] {t}")
        return "\n".join(chunks)[:12000]
    if ext == ".docx":
        import docx

        doc = docx.Document(str(path))
        lines = [p.text.strip() for p in doc.paragraphs if p.text.strip()]
        for tbl in doc.tables[:5]:
            for row in tbl.rows[:15]:
                cells = [c.text.strip() for c in row.cells if c.text.strip()]
                if cells:
                    lines.append(" | ".join(cells))
        return "\n".join(lines)[:12000]
    if ext == ".xlsx":
        import openpyxl

        wb = openpyxl.load_workbook(str(path), read_only=True, data_only=True)
        try:
            lines: List[str] = []
            for sheet_name in wb.sheetnames[:4]:
                ws = wb[sheet_name]
                lines.append(f"=== Sheet: {sheet_name} ===")
                for idx, row in enumerate(ws.iter_rows(values_only=True)):
                    if idx >= 45:
                        break
                    vals = [str(v) for v in row if v is not None]
                    if vals:
                        lines.append(" | ".join(vals))
            return "\n".join(lines)[:12000]
        finally:
            wb.close()
    if ext in _TEXT_READABLE_EXTS:
        return path.read_text(encoding="utf-8", errors="ignore")[:12000]
    try:
        from markitdown import MarkItDown

        md_res = MarkItDown().convert(str(path))
        txt_md = (getattr(md_res, "text_content", "") or "").strip()
        if txt_md:
            return txt_md[:12000]
    except Exception:
        pass
    return f"(Format file {ext} tidak berisi teks langsung; ukuran {round(path.stat().st_size / 1024, 1)} KB.)"


async def read_any_file(arg: str, cfg: Optional[AppConfig] = None) -> str:
    """Finds and reads/summarizes files anywhere across C:, D:, O: (.pdf, .docx, .xlsx, code, logs)."""
    from .config import DATA_DIR

    try:
        import geanz_core as _rs_core
    except Exception:
        _rs_core = None

    raw = (arg or "").strip()
    if "|||" in raw:
        target_part, question = [x.strip() for x in raw.split("|||", 1)]
    else:
        target_part, question = raw, "Jelaskan isi dan poin penting file ini dengan singkat dan jelas."

    if not target_part:
        return "Sebutkan nama atau path file yang ingin dibaca."

    cleaned_target = target_part.strip('"').strip("'")
    if _rs_core is not None:
        try:
            if _rs_core.is_sensitive_path(cleaned_target, str(DATA_DIR)):
                return "Akses membaca file ini ditolak demi melindungi konfigurasi, kredensial, dan data sensitif sistem."
        except Exception:
            pass
    cand = Path(cleaned_target)
    if cand.is_symlink() or _is_sensitive_or_protected(cand):
        return "Akses membaca file ini ditolak demi melindungi konfigurasi, kredensial, dan data sensitif sistem."

    target_file: Optional[Path] = None
    if cand.exists() and cand.is_file():
        target_file = cand
    else:
        found = await asyncio.to_thread(search_all_drives, target_part, 5, False)
        for item in found:
            p = Path(item["path"])
            if p.is_symlink() or _is_sensitive_or_protected(p) or (
                _rs_core is not None and _rs_core.is_sensitive_path(str(p), str(DATA_DIR))
            ):
                continue
            if p.is_file():
                target_file = p
                break

    if not target_file:
        return f"File '{target_part}' tidak ditemukan di drive mana pun."
    if target_file.is_symlink() or _is_sensitive_or_protected(target_file):
        return "Akses membaca file ini ditolak demi melindungi konfigurasi, kredensial, dan data sensitif sistem."

    try:
        content = await asyncio.to_thread(_extract_any_file_text, target_file)
    except Exception as exc:
        return f"Gagal membaca '{target_file.name}': {exc}"

    if not content.strip():
        return f"File '{target_file.name}' kosong atau berupa scan gambar."

    if cfg and (cfg.gemini_api_key.strip() or cfg.openai_compat_key.strip()):
        prompt = (
            f"File: {target_file.name} ({target_file})\n"
            f"Permintaan user: {question}\n\n"
            f"ISI FILE:\n{content[:9500]}\n\n"
            "Jawab dalam Bahasa Indonesia yang jelas dan akurat berdasarkan isi file di atas."
        )
        ans = await ask_smart_llm(prompt, cfg, max_tokens=550, temperature=0.2)
        if ans:
            return f"📄 {target_file.name} ({target_file.parent}):\n{ans}"

    return f"📄 {target_file.name} ({target_file}):\n{content[:1200]}"


def _resolve_output_path(name_hint: str, default_ext: str) -> Path:
    hint = (name_hint or "").strip().strip('"')
    p = Path(hint)
    valid_exts = {".docx", ".xlsx", ".pptx", ".html", ".htm", ".md", ".txt", ".csv"}
    if p.is_absolute():
        out = p
        if out.suffix.lower() not in valid_exts:
            out = out.with_name(f"{out.name}{default_ext}")
    else:
        m_explicit = re.search(r"\b([a-zA-Z0-9_\-.]+\.(?:docx|xlsx|pptx|html|htm|md|txt|csv))\b", hint, flags=re.I)
        if m_explicit:
            fname = m_explicit.group(1).strip()
            base_dir = get_real_desktop_dir()
            base_dir.mkdir(parents=True, exist_ok=True)
            out = base_dir / re.sub(r'[<>:"/\\|?*]', "_", fname)
        else:
            clean_hint = re.sub(
                r"^(?:file|dokumen|word|excel|powerpoint|presentasi|slide|deck|laporan)\s+",
                "",
                hint,
                flags=re.I,
            ).strip()
            clean_hint = re.sub(r"^(?:word|excel|powerpoint|presentasi|slide|docx|xlsx|pptx|html|md)\s+", "", clean_hint, flags=re.I).strip() or hint
            clean_hint = re.split(r"\s+(?:tentang|mengenai|berisi|isi)\s+", clean_hint, maxsplit=1, flags=re.I)[-1].strip() or clean_hint
            clean_hint = re.sub(r"\s+di\s+(?:desktop|documents|dokumen|downloads|download)\b.*$", "", clean_hint, flags=re.I).strip() or clean_hint
            words = re.findall(r"[a-zA-Z0-9_-]+", clean_hint)
            stem = "_".join(words[:6])[:48] or "laporan_geanz"
            base_dir = get_real_desktop_dir()
            if "document" in hint.lower() or "dokumen" in hint.lower():
                doc_d = Path.home() / "Documents"
                if doc_d.exists() and doc_d.is_dir():
                    base_dir = doc_d
            elif "download" in hint.lower():
                dl_d = Path.home() / "Downloads"
                if dl_d.exists() and dl_d.is_dir():
                    base_dir = dl_d
            base_dir.mkdir(parents=True, exist_ok=True)
            out = base_dir / f"{stem}{default_ext}"
            if out.exists():
                idx_c = 2
                while (base_dir / f"{stem}_{idx_c}{default_ext}").exists() and idx_c < 99:
                    idx_c += 1
                out = base_dir / f"{stem}_{idx_c}{default_ext}"

    from .config import DATA_DIR

    is_test_scratch = (
        os.environ.get("JARVIS_TESTING") == "1"
        and out.parent.resolve() == DATA_DIR.resolve()
        and out.name.startswith("test_")
        and out.suffix.lower() in (".docx", ".xlsx", ".pptx", ".csv")
    )
    if _is_protected_system_path(out) and not is_test_scratch:
        raise PermissionError(f"Path '{out}' berada di direktori sistem atau aplikasi GEANZ yang dilindungi.")
    out.parent.mkdir(parents=True, exist_ok=True)
    return out


async def create_rich_document(arg: str, cfg: Optional[AppConfig] = None) -> str:
    """Creates styled Word (.docx), Excel (.xlsx), HTML, Markdown, or script files with AI writing."""
    raw = (arg or "").strip()
    if not raw:
        return "Sebutkan jenis dan judul dokumen yang ingin dibuat."

    if "|||" in raw:
        target_hint, body_hint = [x.strip() for x in raw.split("|||", 1)]
    else:
        target_hint, body_hint = raw, raw

    low_all = f"{target_hint} {body_hint}".lower()
    if ".xlsx" in target_hint.lower() or any(k in low_all for k in ("excel", "spreadsheet", "tabel", "rekap")):
        default_ext = ".xlsx"
    elif ".pptx" in target_hint.lower() or re.search(r"\b(?:ppt|pptx|powerpoint|presentasi|slide)\b", low_all):
        default_ext = ".pptx"
    elif ".html" in target_hint.lower() or "html" in low_all or "webpage" in low_all:
        default_ext = ".html"
    elif ".md" in target_hint.lower() or "markdown" in low_all:
        default_ext = ".md"
    elif ".txt" in target_hint.lower() or ".py" in target_hint.lower():
        default_ext = ".txt"
    else:
        default_ext = ".docx"

    try:
        out_path = _resolve_output_path(target_hint, default_ext)
    except PermissionError as exc:
        return f"Ditolak: {exc}"
    ext = out_path.suffix.lower()

    generated_body = body_hint
    needs_ai_draft = bool(cfg and (cfg.gemini_api_key.strip() or cfg.openai_compat_key.strip())) and (
        len(body_hint) < 90 or body_hint.lower() == target_hint.lower()
    )

    if ext == ".xlsx":
        import openpyxl
        from openpyxl.styles import Font, PatternFill

        rows_data: List[List[Any]] = []
        if needs_ai_draft:
            p = (
                f"Buatkan data tabel JSON 2D array valid (baris pertama = header, 6-12 baris) tentang: {body_hint}. "
                'Contoh format STRICT JSON: [["No","Item","Kategori","Keterangan"],["1","...","...","..."]]'
            )
            ai_txt = await ask_smart_llm(p, cfg, max_tokens=600)
            if ai_txt:
                m = re.search(r"\[.*\]", ai_txt, flags=re.S)
                if m:
                    try:
                        parsed = json.loads(m.group(0))
                        if isinstance(parsed, list) and parsed and isinstance(parsed[0], list):
                            rows_data = parsed
                    except Exception:
                        pass
        if not rows_data:
            lines = [ln.strip() for ln in body_hint.splitlines() if ln.strip()]
            rows_data = [["No", "Uraian"]] + [[i, ln] for i, ln in enumerate(lines, start=1)]

        wb = openpyxl.Workbook()
        ws = wb.active
        ws.title = "Data GEANZ"
        for r_idx, row in enumerate(rows_data, start=1):
            ws.append([str(c) for c in row])
            if r_idx == 1:
                for cell in ws[1]:
                    cell.font = Font(bold=True, color="FFFFFF")
                    cell.fill = PatternFill("solid", fgColor="1E3A8A")
        ws.freeze_panes = "A2"
        for col in ws.columns:
            max_len = max((len(str(c.value or "")) for c in col), default=10)
            ws.column_dimensions[col[0].column_letter].width = min(max(max_len + 4, 12), 45)
        wb.save(str(out_path))
    elif ext == ".docx":
        import docx

        if needs_ai_draft:
            ai_txt = await ask_smart_llm(
                f"Tulis dokumen terstruktur berbahasa Indonesia yang rapi dan profesional untuk topik: {body_hint}. "
                "Gunakan judul '# Judul', subjudul '## Bagian', dan poin '- ...' tanpa basa-basi pembuka AI.",
                cfg,
                max_tokens=850,
            )
            if ai_txt:
                generated_body = ai_txt

        doc = docx.Document()
        doc.add_heading(out_path.stem.replace("_", " ").title(), level=0)
        for line in generated_body.splitlines():
            s = line.strip()
            if not s:
                continue
            if s.startswith("### "):
                doc.add_heading(s[4:].strip(), level=3)
            elif s.startswith("## "):
                doc.add_heading(s[3:].strip(), level=2)
            elif s.startswith("# "):
                doc.add_heading(s[2:].strip(), level=1)
            elif s.startswith(("- ", "* ", "• ")):
                doc.add_paragraph(s[2:].strip(), style="List Bullet")
            else:
                doc.add_paragraph(s)
        doc.save(str(out_path))
    elif ext == ".pptx":
        from pptx import Presentation

        slides_spec: List[Dict[str, Any]] = []
        if needs_ai_draft:
            ai_txt = await ask_smart_llm(
                f"Buatkan struktur presentasi PowerPoint (4-6 slide) dalam STRICT JSON array tentang: {body_hint}. "
                'Format: [{"title": "Judul Slide", "bullets": ["Poin 1", "Poin 2", "Poin 3"]}]',
                cfg,
                max_tokens=750,
            )
            if ai_txt:
                m = re.search(r"\[.*\]", ai_txt, flags=re.S)
                if m:
                    try:
                        parsed = json.loads(m.group(0))
                        if isinstance(parsed, list) and parsed:
                            slides_spec = parsed
                    except Exception:
                        pass
        prs = Presentation()
        cover = prs.slides.add_slide(prs.slide_layouts[0])
        cover.shapes.title.text = out_path.stem.replace("_", " ").title()
        if len(cover.placeholders) > 1:
            cover.placeholders[1].text = "Dibuat otomatis oleh GEANZ Super AI"
        if slides_spec:
            for sp in slides_spec[:8]:
                if not isinstance(sp, dict):
                    continue
                sl = prs.slides.add_slide(prs.slide_layouts[1])
                sl.shapes.title.text = str(sp.get("title") or "Topik")
                tf = sl.placeholders[1].text_frame
                bullets = [str(b) for b in (sp.get("bullets") or []) if str(b).strip()]
                for i, b in enumerate(bullets[:6]):
                    p = tf.paragraphs[0] if i == 0 else tf.add_paragraph()
                    p.text = b
        else:
            sl = prs.slides.add_slide(prs.slide_layouts[1])
            sl.shapes.title.text = out_path.stem.replace("_", " ").title()
            tf = sl.placeholders[1].text_frame
            for i, line in enumerate([ln.strip() for ln in generated_body.splitlines() if ln.strip()][:8]):
                p = tf.paragraphs[0] if i == 0 else tf.add_paragraph()
                p.text = line
        prs.save(str(out_path))
    else:
        if needs_ai_draft and ext in (".html", ".md", ".txt"):
            extra_rule = "Output hanya kode HTML5 lengkap modern." if ext == ".html" else "Tulis isi rapi tanpa basa-basi."
            ai_txt = await ask_smart_llm(f"Buatkan konten untuk file '{out_path.name}': {body_hint}. {extra_rule}", cfg, max_tokens=900)
            if ai_txt:
                generated_body = re.sub(r"^```[a-z]*\s*|\s*```$", "", ai_txt.strip(), flags=re.I)
        out_path.write_text(generated_body, encoding="utf-8")

    if os.environ.get("JARVIS_TESTING") != "1" and ext in (".docx", ".xlsx", ".pptx", ".html", ".md", ".txt", ".csv"):
        try:
            os.startfile(str(out_path))
        except Exception:
            pass
    return f"Berhasil membuat dokumen '{out_path.name}' di {out_path}."


def _resolve_path_or_search(spec: str) -> Optional[Path]:
    s = (spec or "").strip().strip('"')
    low = s.lower()
    aliases = {
        "desktop": get_real_desktop_dir(),
        "downloads": Path.home() / "Downloads",
        "download": Path.home() / "Downloads",
        "documents": Path.home() / "Documents",
        "dokumen": Path.home() / "Documents",
        "pictures": Path.home() / "Pictures",
        "c:": Path("C:\\"),
        "c:\\": Path("C:\\"),
        "d:": Path("D:\\"),
        "d:\\": Path("D:\\"),
        "o:": Path("O:\\"),
        "o:\\": Path("O:\\"),
    }
    if low in aliases:
        return aliases[low]
    p = Path(s)
    if p.exists():
        return p
    hits = search_all_drives(s, limit=1, include_dirs=True)
    return Path(hits[0]["path"]) if hits else None


def _is_protected_system_path(p: Path) -> bool:
    """Blocks operations targeting Windows OS folders, Startup, drive roots, or live GEANZ app/config dirs."""
    from .config import BASE_DIR, DATA_DIR, WORKSPACE_DIR

    try:
        res = p.resolve()
    except Exception:
        return True
    low = str(res).lower().rstrip("\\")
    protected_exact = {
        r.rstrip("\\") for r in _PROTECTED_ROOTS
    } | {str(Path(d).resolve()).lower().rstrip("\\") for d in ("C:\\Windows", "C:\\Program Files", "C:\\Program Files (x86)")}
    if low in protected_exact or len(low) <= 2 and low.endswith(":"):
        return True
    protected_trees = [
        Path(r"C:\Windows"),
        Path(r"C:\Program Files"),
        Path(r"C:\Program Files (x86)"),
        BASE_DIR.resolve(),
        DATA_DIR.resolve(),
        *[gp.resolve() for gp in WORKSPACE_DIR.glob("geanz-*") if gp.is_dir()],
    ]
    appdata = os.environ.get("APPDATA", "").strip()
    if appdata:
        protected_trees.append((Path(appdata) / "Microsoft" / "Windows" / "Start Menu" / "Programs" / "Startup").resolve())
    for tree in protected_trees:
        try:
            t_res = tree.resolve()
            if res == t_res or res.is_relative_to(t_res):
                return True
        except Exception:
            continue
    return False


def _is_sensitive_or_protected(p: Path) -> bool:
    if _is_protected_system_path(p):
        return True
    name_low = p.name.lower()
    if (
        name_low
        in {
            ".local_hud_token",
            ".local_hud_token_test",
            ".tls_pin",
            ".tls_spki_fingerprint",
            "config.json",
            "config_test.json",
            "tls_key.pem",
            "tls_cert.pem",
            "geanz_jarvis.db",
            "jarvis.db",
            ".env",
            "secrets.properties",
            "local.properties",
        }
        or name_low.endswith((".pem", ".key", ".p12", ".pfx"))
    ):
        return True
    try:
        from .config import DATA_DIR
        import geanz_core as _rs_core

        if _rs_core.is_sensitive_path(str(p.resolve()), str(DATA_DIR)):
            return True
    except Exception:
        pass
    return False


def file_operation(arg: str) -> str:
    """Multi-drive file/folder listing, mkdir, copy, move, rename, zip/unzip with system protection."""
    raw = (arg or "").strip()
    if not raw:
        return "Format file_operation: list|<path> atau copy|src|dst atau move|src|dst atau rename|src|nama_baru."
    norm_raw = raw.replace("|||", "|")
    parts = [p.strip() for p in norm_raw.split("|")]
    op = parts[0].lower()

    if op in ("list", "ls", "dir") or len(parts) == 1:
        target = parts[1] if len(parts) > 1 else parts[0]
        if not target:
            return "Sebutkan folder atau path yang ingin dilihat."
        p = _resolve_path_or_search(target)
        if not p or not p.exists():
            return f"Folder atau path '{target}' tidak ditemukan."
        if _is_sensitive_or_protected(p):
            return "Akses ditolak demi keamanan file sistem atau kredensial GEANZ."
        if p.is_file():
            return f"File: {p} ({round(p.stat().st_size / 1024, 1)} KB)"
        dirs, files = [], []
        try:
            for ent in sorted(p.iterdir(), key=lambda x: (not x.is_dir(), x.name.lower())):
                if ent.name.startswith("."):
                    continue
                if ent.is_dir():
                    dirs.append(f"📁 {ent.name}")
                else:
                    files.append(f"📄 {ent.name} ({round(ent.stat().st_size / 1024, 1)} KB)")
                if len(dirs) + len(files) >= 24:
                    break
        except Exception as exc:
            return f"Gagal membuka {p}: {exc}"
        listing = dirs + files
        return f"Isi {p} ({len(listing)} item tampil):\n" + ("\n".join(listing) if listing else "(kosong)")

    if op == "mkdir" and len(parts) >= 2:
        folder_arg = parts[1].strip().strip('"')
        if not folder_arg:
            return "Sebutkan nama atau path folder yang ingin dibuat."
        dst = Path(folder_arg)
        if not dst.is_absolute():
            safe_sub = re.sub(r'[<>:"|?*]', "_", folder_arg).strip().lstrip("\\/")
            if not safe_sub or ".." in Path(safe_sub).parts:
                return "Nama folder tidak valid."
            dst = get_real_desktop_dir() / safe_sub
        if _is_sensitive_or_protected(dst):
            return "Operasi ditolak demi keamanan sistem Windows & aplikasi inti."
        dst.mkdir(parents=True, exist_ok=True)
        return f"Folder dibuat: {dst}"

    if op in ("copy", "move", "rename") and len(parts) >= 3:
        if not parts[1] or not parts[2]:
            return "Sumber dan tujuan tidak boleh kosong."
        src = _resolve_path_or_search(parts[1])
        if not src or not src.exists():
            return f"Sumber '{parts[1]}' tidak ditemukan."
        if _is_sensitive_or_protected(src):
            return "Operasi ditolak demi keamanan folder sistem Windows."
        dst_raw = parts[2].strip('"')
        if not dst_raw:
            return "Tujuan tidak boleh kosong."
        if op == "rename":
            new_name = re.sub(r'[<>:"/\\|?*]', "_", Path(dst_raw).name).strip()
            if not new_name:
                return "Nama baru tidak valid."
            dst = src.parent / new_name
            if _is_sensitive_or_protected(dst):
                return "Operasi ditolak demi keamanan sistem."
            if dst.exists() and dst.resolve() != src.resolve():
                return f"Nama '{new_name}' sudah ada di folder ini."
            src.rename(dst)
            return f"Berhasil rename menjadi: {dst}"
        dst_alias = _resolve_path_or_search(dst_raw)
        dst = dst_alias if (dst_alias and dst_alias.is_dir()) else Path(dst_raw)
        if not dst.is_absolute():
            dst = get_real_desktop_dir() / dst
        if dst.exists() and dst.is_dir():
            dst = dst / src.name
        if _is_sensitive_or_protected(dst):
            return "Tujuan ditolak demi keamanan folder sistem Windows & aplikasi inti."
        dst.parent.mkdir(parents=True, exist_ok=True)
        if op == "copy":
            if src.is_dir():
                shutil.copytree(src, dst, dirs_exist_ok=True)
            else:
                shutil.copy2(src, dst)
            return f"Berhasil menyalin '{src.name}' ke {dst}."
        shutil.move(str(src), str(dst))
        return f"Berhasil memindahkan '{src.name}' ke {dst}."

    if op == "unzip" and len(parts) >= 2:
        if not parts[1]:
            return "Sebutkan file zip yang ingin diekstrak."
        src = _resolve_path_or_search(parts[1])
        if not src or not src.exists():
            return f"Arsip zip '{parts[1]}' tidak ditemukan."
        if _is_sensitive_or_protected(src):
            return "Arsip zip ditolak demi keamanan sistem."
        out_dir = Path(parts[2].strip('"')) if (len(parts) >= 3 and parts[2].strip()) else (src.parent / src.stem)
        if not out_dir.is_absolute():
            out_dir = src.parent / out_dir
        if _is_sensitive_or_protected(out_dir):
            return "Folder tujuan ekstrak ditolak demi keamanan sistem."
        out_dir.mkdir(parents=True, exist_ok=True)
        out_resolved = out_dir.resolve()
        max_entries = 500
        max_total_bytes = 250 * 1024 * 1024
        with zipfile.ZipFile(src, "r") as zf:
            infos = zf.infolist()
            if len(infos) > max_entries:
                return f"Ekstraksi dibatalkan: jumlah file di arsip ({len(infos)}) melebihi batas aman {max_entries}."
            total_uncompressed = 0
            for member in infos:
                mode_bits = (member.external_attr >> 16) & 0o170000
                if mode_bits == 0o120000:
                    return "Ekstraksi dibatalkan: terdeteksi symlink berbahaya di dalam arsip zip."
                total_uncompressed += max(0, int(member.file_size))
                if total_uncompressed > max_total_bytes:
                    return "Ekstraksi dibatalkan: ukuran total ekstrak melebihi batas aman 250 MB."
                target_path = (out_resolved / member.filename).resolve()
                if not target_path.is_relative_to(out_resolved):
                    return "Ekstraksi dibatalkan: terdeteksi path berbahaya di dalam arsip zip."
            zf.extractall(out_resolved)
        return f"Berhasil ekstrak '{src.name}' ke {out_resolved}."

    return f"Operasi file '{op}' belum dikenali."


def power_system_control(arg: str) -> str:
    """Deep Windows control: power plan, dark/light theme, settings pages, drives & network info."""
    import subprocess

    low = (arg or "").lower().strip()
    if any(k in low for k in ("dark mode", "tema gelap", "mode gelap")):
        ps = (
            "Set-ItemProperty -Path HKCU:\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize "
            "-Name AppsUseLightTheme -Value 0; "
            "Set-ItemProperty -Path HKCU:\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize "
            "-Name SystemUsesLightTheme -Value 0"
        )
        subprocess.run(["powershell", "-NoProfile", "-Command", ps], capture_output=True, timeout=8)
        return "Windows Dark Mode (tema gelap) diaktifkan."

    if any(k in low for k in ("light mode", "tema terang", "mode terang")):
        ps = (
            "Set-ItemProperty -Path HKCU:\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize "
            "-Name AppsUseLightTheme -Value 1; "
            "Set-ItemProperty -Path HKCU:\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize "
            "-Name SystemUsesLightTheme -Value 1"
        )
        subprocess.run(["powershell", "-NoProfile", "-Command", ps], capture_output=True, timeout=8)
        return "Windows Light Mode (tema terang) diaktifkan."

    power_plans = {
        "high": ("8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c", "High Performance"),
        "performa": ("8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c", "High Performance"),
        "gaming": ("8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c", "High Performance"),
        "kencang": ("8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c", "High Performance"),
        "hemat": ("a1841308-3541-4fab-bc81-f71556f20b4a", "Power Saver (Hemat Baterai)"),
        "saver": ("a1841308-3541-4fab-bc81-f71556f20b4a", "Power Saver (Hemat Baterai)"),
        "balanced": ("381b4222-f694-41f0-9685-ff5bb260df2e", "Balanced"),
        "seimbang": ("381b4222-f694-41f0-9685-ff5bb260df2e", "Balanced"),
    }
    for kw, (guid, label) in power_plans.items():
        if kw in low:
            r = subprocess.run(["powercfg", "/setactive", guid], capture_output=True, text=True, timeout=6)
            return f"Power plan diubah ke {label}." if r.returncode == 0 else f"Power plan '{label}' tidak tersedia di skema aktif."

    settings_map = {
        "uninstall": "ms-settings:appsfeatures",
        "apps": "ms-settings:appsfeatures",
        "aplikasi terinstal": "ms-settings:appsfeatures",
        "bluetooth": "ms-settings:bluetooth",
        "wifi": "ms-settings:network-wifi",
        "wi-fi": "ms-settings:network-wifi",
        "display": "ms-settings:display",
        "layar": "ms-settings:display",
        "sound": "ms-settings:sound",
        "audio": "ms-settings:sound",
        "suara": "ms-settings:sound",
        "battery": "ms-settings:batterysaver",
        "baterai": "ms-settings:batterysaver",
        "update": "ms-settings:windowsupdate",
        "startup": "ms-settings:startupapps",
        "storage": "ms-settings:storagesense",
        "mikrofon": "ms-settings:privacy-microphone",
        "mic": "ms-settings:privacy-microphone",
        "settings": "ms-settings:",
        "pengaturan": "ms-settings:",
    }
    for kw, uri in settings_map.items():
        if kw in low:
            os.startfile(uri)
            return f"Membuka Windows Settings ({kw})."

    if any(k in low for k in ("drive", "partisi", "disk", "kapasitas")):
        lines = []
        for mp in get_fixed_drives():
            u = psutil.disk_usage(str(mp))
            free_gb = round(u.free / (1024 ** 3), 1)
            tot_gb = round(u.total / (1024 ** 3), 1)
            lines.append(f"• Drive {mp} sisa {free_gb} GB / {tot_gb} GB ({u.percent}% terpakai)")
        return "Status seluruh drive laptop:\n" + "\n".join(lines)

    return "Kontrol sistem siap: bisa atur Dark/Light mode, Power Plan (hemat/balanced/kencang), buka Settings (WiFi/Bluetooth/Display/Sound/Update), atau cek seluruh drive."
