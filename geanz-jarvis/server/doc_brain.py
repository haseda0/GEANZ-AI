from __future__ import annotations

import asyncio
import re
import threading
from pathlib import Path
from typing import Any, Dict, List, Tuple

import httpx
from pypdf import PdfReader

from .config import AppConfig

SUPPORTED_EXTS = {".pdf", ".txt", ".md", ".csv", ".json", ".log", ".docx", ".xlsx", ".pptx", ".html"}
_SKIP_DIR_NAMES = {
    ".git", ".venv", "venv", "node_modules", "__pycache__", "site-packages",
    "appdata", "windows", "$recycle.bin", "cache", "temp", "tmp",
}
_CHUNK_CACHE: Dict[str, Tuple[float, int, List[Dict[str, Any]]]] = {}
_CHUNK_CACHE_LOCK = threading.Lock()


def _extract_file_chunks(path: Path, max_pages: int = 18) -> List[Dict[str, Any]]:
    try:
        st = path.stat()
        key = str(path)
        with _CHUNK_CACHE_LOCK:
            cached = _CHUNK_CACHE.get(key)
        if cached and cached[0] == st.st_mtime and cached[1] == st.st_size:
            return cached[2]
    except Exception:
        st = None
        key = ""

    chunks: List[Dict[str, Any]] = []
    ext = path.suffix.lower()
    if ext == ".pdf":
        try:
            reader = PdfReader(str(path))
            for idx, page in enumerate(reader.pages[:max_pages], start=1):
                txt = re.sub(r"\s+", " ", (page.extract_text() or "")).strip()
                if txt:
                    chunks.append({"file": path.name, "page": idx, "text": txt[:2500]})
        except Exception:
            pass
    elif ext in (".docx", ".xlsx", ".pptx", ".html"):
        try:
            from markitdown import MarkItDown

            md_res = MarkItDown().convert(str(path))
            txt = re.sub(r"\s+", " ", (getattr(md_res, "text_content", "") or "")).strip()
            if txt:
                for idx in range(0, min(len(txt), 16000), 2000):
                    chunks.append({"file": path.name, "page": (idx // 2000) + 1, "text": txt[idx : idx + 2000]})
        except Exception:
            pass
    elif ext in SUPPORTED_EXTS:
        try:
            txt = re.sub(r"\s+", " ", path.read_text(encoding="utf-8", errors="ignore")).strip()
            if txt:
                for idx in range(0, min(len(txt), 16000), 2000):
                    chunks.append({"file": path.name, "page": (idx // 2000) + 1, "text": txt[idx : idx + 2000]})
        except Exception:
            pass

    if st and key:
        with _CHUNK_CACHE_LOCK:
            if len(_CHUNK_CACHE) > 250:
                _CHUNK_CACHE.clear()
            _CHUNK_CACHE[key] = (st.st_mtime, st.st_size, chunks)
    return chunks


def _collect_recent_files(watch_dirs: List[str], cap: int = 180) -> List[Path]:
    found: List[Tuple[float, Path]] = []
    for root_str in watch_dirs:
        root = Path(root_str)
        if not root.exists():
            continue
        for dirpath, dirnames, filenames in __import__("os").walk(str(root)):
            dirnames[:] = [d for d in dirnames if d.lower() not in _SKIP_DIR_NAMES and not d.startswith(".")]
            for fn in filenames:
                p = Path(dirpath) / fn
                if p.suffix.lower() not in SUPPORTED_EXTS:
                    continue
                try:
                    st = p.stat()
                    if 0 < st.st_size <= 14 * 1024 * 1024:
                        found.append((st.st_mtime, p))
                except Exception:
                    continue
            if len(found) >= cap * 3:
                break
    found.sort(key=lambda x: x[0], reverse=True)
    return [p for _, p in found[:cap]]


def search_documents(question: str, watch_dirs: List[str], max_hits: int = 4) -> List[Dict[str, Any]]:
    tokens = [
        t
        for t in re.findall(r"[a-z0-9]{2,}", (question or "").lower())
        if t not in {"apa", "yang", "dari", "file", "isi", "tolong", "cari", "tentang", "bagian", "berapa", "di", "ke"}
    ]
    if not tokens:
        return []

    files = _collect_recent_files(watch_dirs, cap=180)
    candidates: List[Dict[str, Any]] = []
    for p in files:
        name_low = p.name.lower()
        name_bonus = sum(3 for t in tokens if t in name_low)
        for ch in _extract_file_chunks(p):
            txt_low = ch["text"].lower()
            hits = sum(txt_low.count(t) for t in tokens) + name_bonus
            candidates.append({**ch, "kw_hits": hits, "path": str(p)})

    if not candidates:
        return []

    try:
        import bm25s

        corpus = [f"{c['file']} {c['text']}" for c in candidates]
        retriever = bm25s.BM25()
        retriever.index(bm25s.tokenize(corpus, show_progress=False), show_progress=False)
        idx_mat, sc_mat = retriever.retrieve(
            bm25s.tokenize(question, show_progress=False), k=min(len(candidates), max_hits * 2), show_progress=False
        )
        bm_scores: Dict[int, float] = {int(ci): float(sc) for ci, sc in zip(idx_mat[0], sc_mat[0])}
        scored: List[Dict[str, Any]] = []
        for idx, cand in enumerate(candidates):
            total = bm_scores.get(idx, 0.0) + cand["kw_hits"] * 0.45
            if total > 0:
                scored.append({**cand, "score": total})
        scored.sort(key=lambda x: x["score"], reverse=True)
        if scored:
            return scored[:max_hits]
    except Exception:
        pass

    fallback = [c for c in candidates if c["kw_hits"] > 0]
    fallback.sort(key=lambda x: x["kw_hits"], reverse=True)
    return fallback[:max_hits]


async def answer_from_documents(question: str, cfg: AppConfig) -> str:
    hits = await asyncio.to_thread(search_documents, question, cfg.doc_watch_dirs)
    if not hits:
        return "Aku belum menemukan dokumen PDF/TXT/MD/Office yang cocok dengan pertanyaan itu di folder pantauanmu."

    if cfg.gemini_api_key.strip() or cfg.openai_compat_key.strip():
        try:
            ctx = "\n\n".join(
                f"[{h['file']} hal.{h['page']}]: {h['text'][:900]}" for h in hits
            )
            prompt = (
                "Jawab pertanyaan user secara akurat dan santai dalam Bahasa Indonesia "
                "berdasarkan potongan dokumen berikut (sebutkan nama file & halaman sumbernya):\n"
                f"Pertanyaan: {question}\n\nDokumen:\n{ctx}"
            )
            from .super_skills import ask_smart_llm

            ans = await ask_smart_llm(prompt, cfg, max_tokens=650, temperature=0.2)
            if ans:
                return ans
        except Exception:
            pass

    top = hits[0]
    snippet = top["text"][:420].strip()
    return f"Ditemukan di **{top['file']} (hal. {top['page']})**:\n{snippet}..."
