from __future__ import annotations

import contextlib
import json
import math
import os
import sqlite3
import struct
import threading
from datetime import datetime
from pathlib import Path
from typing import Any, Dict, Iterator, List, Optional, Tuple

import bm25s
import sqlite_vec

from .config import DATA_DIR

EMBED_MODELS_DIR = DATA_DIR / "embed_models"
EMBED_MODEL_NAME = "sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2"
VEC_DIM = 384
VEC_DB_PATH = DATA_DIR / ("semantic_vec_test.db" if os.environ.get("JARVIS_TESTING") == "1" else "semantic_vec.db")

# Normalized L2 threshold on 384-dim unit vectors: d <= 1.12 corresponds to cosine >= 0.373
_MAX_L2_DIST = 1.12

_EMBED_LOCK = threading.Lock()
_DB_LOCK = threading.Lock()
_INIT_LOCK = threading.Lock()
_EMBEDDER: Optional[Any] = None
_INITIALIZED_VEC_PATH: Optional[Path] = None
_VEC_VERSION = 0
_BM25_CACHE: Dict[Tuple[str, str], Dict[str, Any]] = {}


def _pack_f32(vec: Any) -> bytes:
    """Packs vector as L2-normalized IEEE-754 float32 for consistent sqlite-vec distance bounds."""
    arr = [float(x) for x in vec]
    norm = math.sqrt(sum(v * v for v in arr))
    if norm > 1e-12:
        arr = [v / norm for v in arr]
    return struct.pack(f"<{len(arr)}f", *arr)


def _get_embedder():
    global _EMBEDDER
    if _EMBEDDER is not None:
        return _EMBEDDER
    with _EMBED_LOCK:
        if _EMBEDDER is None:
            from fastembed import TextEmbedding

            EMBED_MODELS_DIR.mkdir(parents=True, exist_ok=True)
            _EMBEDDER = TextEmbedding(EMBED_MODEL_NAME, cache_dir=str(EMBED_MODELS_DIR))
    return _EMBEDDER


def prewarm_semantic_model() -> bool:
    try:
        emb = _get_embedder()
        list(emb.embed(["geanz siap"]))
        init_vec_db()
        return True
    except Exception:
        return False


def _connect_vec() -> sqlite3.Connection:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    VEC_DB_PATH.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(VEC_DB_PATH, timeout=15.0)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA synchronous=NORMAL")
    conn.execute("PRAGMA busy_timeout=5000")
    conn.enable_load_extension(True)
    sqlite_vec.load(conn)
    conn.enable_load_extension(False)
    return conn


@contextlib.contextmanager
def _vec_tx() -> Iterator[sqlite3.Connection]:
    conn = _connect_vec()
    try:
        with conn:
            yield conn
    finally:
        conn.close()


def init_vec_db(force: bool = False) -> None:
    global _INITIALIZED_VEC_PATH
    resolved = Path(VEC_DB_PATH)
    if not force and _INITIALIZED_VEC_PATH == resolved:
        return
    with _INIT_LOCK:
        if not force and _INITIALIZED_VEC_PATH == resolved:
            return
        with _DB_LOCK:
            with _vec_tx() as conn:
                conn.execute(
                    """
                    CREATE TABLE IF NOT EXISTS vec_docs (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        kind TEXT NOT NULL,
                        ref_id TEXT NOT NULL,
                        text TEXT NOT NULL,
                        meta_json TEXT NOT NULL DEFAULT '{}',
                        created_at TEXT NOT NULL,
                        UNIQUE(kind, ref_id)
                    )
                    """
                )
                conn.execute(
                    "CREATE TABLE IF NOT EXISTS vec_meta (k TEXT PRIMARY KEY, v TEXT NOT NULL)"
                )
                conn.execute(
                    f"CREATE VIRTUAL TABLE IF NOT EXISTS vec_items USING vec0(embedding float[{VEC_DIM}])"
                )
                # One-time unit-norm vector migration for pre-existing embeddings
                norm_flag = conn.execute(
                    "SELECT v FROM vec_meta WHERE k = 'unit_norm_v2'"
                ).fetchone()
                if not norm_flag:
                    existing_rows = conn.execute("SELECT id, text FROM vec_docs").fetchall()
                    if existing_rows:
                        emb = _get_embedder()
                        vecs = list(emb.embed([r["text"][:1200] for r in existing_rows]))
                        for r, v in zip(existing_rows, vecs):
                            did = int(r["id"])
                            conn.execute("DELETE FROM vec_items WHERE rowid = ?", (did,))
                            conn.execute(
                                "INSERT INTO vec_items (rowid, embedding) VALUES (?, ?)",
                                (did, _pack_f32(v)),
                            )
                    conn.execute(
                        "INSERT INTO vec_meta (k, v) VALUES ('unit_norm_v2', '1') "
                        "ON CONFLICT(k) DO UPDATE SET v = '1'"
                    )
            _INITIALIZED_VEC_PATH = resolved


def index_semantic_item(
    kind: str,
    ref_id: str,
    text: str,
    meta: Optional[Dict[str, Any]] = None,
) -> Optional[int]:
    """Indexes or updates text in sqlite-vec (unit-normalized FastEmbed 384-dim) for semantic recall."""
    global _VEC_VERSION
    clean = (text or "").strip()
    if not clean or len(clean) < 3:
        return None
    init_vec_db()
    # Compute CPU ONNX embedding outside DB lock to avoid stalling concurrent reads/deletes
    emb = _get_embedder()
    vec = next(iter(emb.embed([clean[:1200]])))
    blob = _pack_f32(vec)
    now = datetime.now().isoformat(timespec="seconds")
    m_json = json.dumps(meta or {}, ensure_ascii=False)

    with _DB_LOCK:
        with _vec_tx() as conn:
            existing = conn.execute(
                "SELECT id FROM vec_docs WHERE kind = ? AND ref_id = ?",
                (kind, str(ref_id)),
            ).fetchone()
            if existing:
                doc_id = int(existing["id"])
                conn.execute(
                    "UPDATE vec_docs SET text = ?, meta_json = ?, created_at = ? WHERE id = ?",
                    (clean[:1500], m_json, now, doc_id),
                )
                conn.execute("DELETE FROM vec_items WHERE rowid = ?", (doc_id,))
            else:
                cur = conn.execute(
                    "INSERT INTO vec_docs (kind, ref_id, text, meta_json, created_at) VALUES (?, ?, ?, ?, ?)",
                    (kind, str(ref_id), clean[:1500], m_json, now),
                )
                doc_id = int(cur.lastrowid)
            conn.execute("INSERT INTO vec_items (rowid, embedding) VALUES (?, ?)", (doc_id, blob))
        _VEC_VERSION += 1
        _BM25_CACHE.clear()
        return doc_id


def delete_semantic_item(kind: str, ref_id: str) -> bool:
    """Removes a semantic document and its vector row when the underlying memory/skill is deleted."""
    global _VEC_VERSION
    if not VEC_DB_PATH.exists():
        return False
    init_vec_db()
    removed = False
    with _DB_LOCK:
        with _vec_tx() as conn:
            row = conn.execute(
                "SELECT id FROM vec_docs WHERE kind = ? AND ref_id = ?",
                (kind, str(ref_id)),
            ).fetchone()
            if row:
                did = int(row["id"])
                conn.execute("DELETE FROM vec_items WHERE rowid = ?", (did,))
                conn.execute("DELETE FROM vec_docs WHERE id = ?", (did,))
                removed = True
        if removed:
            _VEC_VERSION += 1
            _BM25_CACHE.clear()
    return removed


def purge_poisoned_semantic_episodes() -> int:
    """Removes known misrouted status episodes (e.g. 'jam berapa' or 'namaku' saved as 'aksi=status')."""
    global _VEC_VERSION
    if not VEC_DB_PATH.exists():
        return 0
    init_vec_db()
    removed = 0
    with _DB_LOCK:
        with _vec_tx() as conn:
            rows = conn.execute(
                "SELECT id, text FROM vec_docs WHERE kind = 'episode'"
            ).fetchall()
            bad_ids = []
            for r in rows:
                low = str(r["text"] or "").lower()
                if (
                    ("aksi=status" in low and any(kw in low for kw in ("jam berapa", "namaku", "nama saya", "panggil aku", "siapa aku")))
                    or "maaf, model ai sedang sibuk" in low
                ):
                    bad_ids.append(int(r["id"]))
            for did in bad_ids:
                conn.execute("DELETE FROM vec_items WHERE rowid = ?", (did,))
                conn.execute("DELETE FROM vec_docs WHERE id = ?", (did,))
                removed += 1
        if removed:
            _VEC_VERSION += 1
            _BM25_CACHE.clear()
    return removed


def _get_or_build_bm25(kind_key: str, corpus_ids: List[int], corpus: List[str]) -> Optional[bm25s.BM25]:
    cache_key = (str(VEC_DB_PATH), kind_key)
    cached = _BM25_CACHE.get(cache_key)
    if cached and cached.get("version") == _VEC_VERSION and cached.get("count") == len(corpus_ids):
        return cached.get("retriever")
    if not corpus:
        return None
    retriever = bm25s.BM25()
    tok_corpus = bm25s.tokenize(corpus, show_progress=False)
    retriever.index(tok_corpus, show_progress=False)
    _BM25_CACHE[cache_key] = {
        "version": _VEC_VERSION,
        "count": len(corpus_ids),
        "retriever": retriever,
    }
    return retriever


def hybrid_semantic_search(
    query: str,
    top_k: int = 5,
    kind: Optional[str] = None,
    max_distance: float = _MAX_L2_DIST,
) -> List[Dict[str, Any]]:
    """Hybrid search combining relevance-filtered sqlite-vec KNN + cached BM25s via RRF."""
    q = (query or "").strip()
    if not q or not VEC_DB_PATH.exists():
        return []
    init_vec_db()

    # Pre-check row presence fast before embedding, then compute ONNX vector OUTSIDE _DB_LOCK
    with _DB_LOCK:
        with _vec_tx() as conn:
            cnt_row = (
                conn.execute("SELECT COUNT(*) AS n FROM vec_docs WHERE kind = ?", (kind,)).fetchone()
                if kind
                else conn.execute("SELECT COUNT(*) AS n FROM vec_docs").fetchone()
            )
            total_rows = int(cnt_row["n"]) if cnt_row else 0
    if total_rows == 0:
        return []

    q_vec = next(iter(_get_embedder().embed([q[:600]])))
    q_blob = _pack_f32(q_vec)

    with _DB_LOCK:
        with _vec_tx() as conn:
            if kind:
                rows = conn.execute(
                    "SELECT id, kind, ref_id, text, meta_json, created_at FROM vec_docs WHERE kind = ? ORDER BY id DESC LIMIT 1200",
                    (kind,),
                ).fetchall()
            else:
                rows = conn.execute(
                    "SELECT id, kind, ref_id, text, meta_json, created_at FROM vec_docs ORDER BY id DESC LIMIT 1200"
                ).fetchall()

            if not rows:
                return []

            docs_by_id: Dict[int, Dict[str, Any]] = {}
            ordered_ids: List[int] = []
            corpus: List[str] = []
            for r in rows:
                did = int(r["id"])
                ordered_ids.append(did)
                corpus.append(r["text"])
                docs_by_id[did] = {
                    "id": did,
                    "kind": r["kind"],
                    "ref_id": r["ref_id"],
                    "text": r["text"],
                    "meta": json.loads(r["meta_json"] or "{}"),
                    "created_at": r["created_at"],
                }

            k_fetch = min(total_rows, max(top_k * 12, 48) if kind else max(top_k * 4, 16))
            vec_hits = conn.execute(
                "SELECT rowid, distance FROM vec_items WHERE embedding MATCH ? AND k = ?",
                (q_blob, k_fetch),
            ).fetchall()

            # Build/fetch BM25 inside _DB_LOCK so _VEC_VERSION and ordered_ids cannot race with writers
            retriever = None
            try:
                retriever = _get_or_build_bm25(kind or "", ordered_ids, corpus)
            except Exception:
                retriever = None

    vec_ranks: Dict[int, int] = {}
    vec_dists: Dict[int, float] = {}
    rank_idx = 0
    for vh in vec_hits:
        rid = int(vh["rowid"])
        dist = float(vh["distance"])
        if rid in docs_by_id and dist <= max_distance:
            rank_idx += 1
            vec_ranks[rid] = rank_idx
            vec_dists[rid] = dist

    # Sparse Lexical BM25s (cached per DB version)
    bm25_ranks: Dict[int, int] = {}
    try:
        if retriever is not None and corpus:
            k_bm = min(len(corpus), max(top_k * 3, 12))
            idx_mat, score_mat = retriever.retrieve(
                bm25s.tokenize(q, show_progress=False), k=k_bm, show_progress=False
            )
            for rk, (c_idx, sc) in enumerate(zip(idx_mat[0], score_mat[0]), start=1):
                if float(sc) > 0.15:
                    bm25_ranks[ordered_ids[int(c_idx)]] = rk
    except Exception:
        pass

    fused: List[tuple[float, Dict[str, Any]]] = []
    for did, doc in docs_by_id.items():
        score = 0.0
        if did in vec_ranks:
            score += 1.0 / (40.0 + vec_ranks[did])
        if did in bm25_ranks:
            score += 1.0 / (40.0 + bm25_ranks[did])
        if score > 0.0:
            cos_est = round(max(0.0, 1.0 - (vec_dists[did] ** 2) / 2.0), 3) if did in vec_dists else None
            fused.append((score, {**doc, "rrf_score": round(score, 5), "cos_sim": cos_est}))

    fused.sort(key=lambda x: x[0], reverse=True)
    return [item for _, item in fused[:top_k]]


def semantic_recall_context(query: str, limit: int = 3) -> str:
    """Returns compact high-signal semantic hits formatted for prompt/context injection."""
    try:
        hits = hybrid_semantic_search(query, top_k=limit)
    except Exception:
        return ""
    if not hits:
        return ""
    lines = [f"• [{h['kind']}] {h['text'][:160]}" for h in hits]
    return "Memori semantik relevan:\n" + "\n".join(lines)


def get_semantic_stats() -> Dict[str, Any]:
    count = 0
    try:
        if VEC_DB_PATH.exists():
            with _vec_tx() as conn:
                row = conn.execute("SELECT COUNT(*) AS n FROM vec_docs").fetchone()
                count = int(row["n"]) if row else 0
    except Exception:
        pass
    return {
        "model": EMBED_MODEL_NAME,
        "dim": VEC_DIM,
        "indexed_items": count,
        "sqlite_vec_loaded": True,
        "bm25s_loaded": True,
    }
