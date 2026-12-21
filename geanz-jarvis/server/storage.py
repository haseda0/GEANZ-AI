from __future__ import annotations

import contextlib
import json
import os
import sqlite3
import threading
from datetime import datetime
from pathlib import Path
from typing import Any, Dict, Iterator, List, Optional

from .config import DATA_DIR

# Tests must never write into the real database (they used to pollute memories/command logs).
DB_PATH = DATA_DIR / ("jarvis_test.db" if os.environ.get("JARVIS_TESTING") == "1" else "jarvis.db")

_INIT_LOCK = threading.Lock()
_INITIALIZED_DB_PATH: Optional[Path] = None


def _connect() -> sqlite3.Connection:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    DB_PATH.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(DB_PATH, timeout=15.0)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA synchronous=NORMAL")
    conn.execute("PRAGMA busy_timeout=5000")
    return conn


@contextlib.contextmanager
def _db_tx() -> Iterator[sqlite3.Connection]:
    init_db()
    conn = _connect()
    try:
        with conn:
            yield conn
    finally:
        conn.close()


@contextlib.contextmanager
def _db_ro() -> Iterator[Optional[sqlite3.Connection]]:
    """Opens SQLite in strict read-only URI mode; yields None without creating files if missing."""
    db_file = Path(DB_PATH)
    if not db_file.exists():
        yield None
        return
    conn = sqlite3.connect(f"file:{db_file.resolve().as_posix()}?mode=ro", uri=True, timeout=15.0)
    conn.row_factory = sqlite3.Row
    try:
        yield conn
    finally:
        conn.close()


def init_db(force: bool = False) -> None:
    global _INITIALIZED_DB_PATH
    resolved = Path(DB_PATH)
    if not force and _INITIALIZED_DB_PATH == resolved:
        return
    with _INIT_LOCK:
        if not force and _INITIALIZED_DB_PATH == resolved:
            return
        conn = _connect()
        try:
            conn.execute("PRAGMA journal_mode=WAL")
            with conn:
                conn.execute(
                    """
                    CREATE TABLE IF NOT EXISTS memories (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        content TEXT NOT NULL,
                        tags TEXT NOT NULL DEFAULT '',
                        remind_at TEXT NOT NULL DEFAULT '',
                        reminded INTEGER NOT NULL DEFAULT 0,
                        created_at TEXT NOT NULL
                    )
                    """
                )
                conn.execute(
                    """
                    CREATE TABLE IF NOT EXISTS macros (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        name TEXT NOT NULL UNIQUE,
                        trigger_phrase TEXT NOT NULL,
                        steps_json TEXT NOT NULL,
                        created_at TEXT NOT NULL
                    )
                    """
                )
                conn.execute(
                    """
                    CREATE TABLE IF NOT EXISTS command_logs (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        source TEXT NOT NULL,
                        command_text TEXT NOT NULL,
                        plan_json TEXT NOT NULL DEFAULT '[]',
                        result_text TEXT NOT NULL,
                        status TEXT NOT NULL,
                        created_at TEXT NOT NULL
                    )
                    """
                )
                conn.execute(
                    """
                    CREATE TABLE IF NOT EXISTS kv_state (
                        key TEXT PRIMARY KEY,
                        value TEXT NOT NULL
                    )
                    """
                )
                conn.execute(
                    """
                    CREATE TABLE IF NOT EXISTS learned_skills (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        trigger_phrase TEXT NOT NULL UNIQUE,
                        canonical_intent TEXT NOT NULL DEFAULT '',
                        steps_json TEXT NOT NULL,
                        category TEXT NOT NULL DEFAULT 'taught',
                        success_count INTEGER NOT NULL DEFAULT 1,
                        fail_count INTEGER NOT NULL DEFAULT 0,
                        confidence REAL NOT NULL DEFAULT 1.0,
                        last_used_at TEXT NOT NULL DEFAULT '',
                        created_at TEXT NOT NULL
                    )
                    """
                )
                conn.execute(
                    """
                    CREATE TABLE IF NOT EXISTS user_profile (
                        key TEXT PRIMARY KEY,
                        value TEXT NOT NULL,
                        source TEXT NOT NULL DEFAULT 'inferred',
                        confidence REAL NOT NULL DEFAULT 1.0,
                        updated_at TEXT NOT NULL
                    )
                    """
                )
                conn.execute(
                    """
                    CREATE TABLE IF NOT EXISTS failure_lessons (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        command_pattern TEXT NOT NULL,
                        tool_name TEXT NOT NULL,
                        error_summary TEXT NOT NULL,
                        avoidance_hint TEXT NOT NULL,
                        hits INTEGER NOT NULL DEFAULT 1,
                        updated_at TEXT NOT NULL,
                        UNIQUE(command_pattern, tool_name)
                    )
                    """
                )
                try:
                    conn.execute(
                        "CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING fts5(content, tags, tokenize='unicode61')"
                    )
                except Exception:
                    pass
            _INITIALIZED_DB_PATH = resolved
        finally:
            conn.close()


def _drop_semantic_best_effort(kind: str, ref_id: str) -> None:
    try:
        from .semantic_memory import delete_semantic_item

        delete_semantic_item(kind, ref_id)
    except Exception:
        pass


def _redact_before_persist(raw: str) -> str:
    """Masks tokens, Bearer headers, and sensitive OTP/PIN codes before SQLite persistence."""
    text = str(raw or "")
    if not text:
        return ""
    try:
        from mcp_security import redact_text_strict

        rs = None
        try:
            import geanz_core as _rs_core

            rs = _rs_core
        except Exception:
            rs = None
        return redact_text_strict(text, rust_mod=rs)
    except Exception:
        try:
            import geanz_core as _rs_core

            return str(_rs_core.redact_secrets(text))
        except Exception:
            return text


def add_memory(content: str, tags: str = "", remind_at: str = "") -> int:
    now = datetime.now().isoformat(timespec="seconds")
    c_clean = _redact_before_persist(content).strip()
    t_clean = tags.strip()
    with _db_tx() as conn:
        cur = conn.execute(
            "INSERT INTO memories (content, tags, remind_at, reminded, created_at) VALUES (?, ?, ?, 0, ?)",
            (c_clean, t_clean, remind_at.strip(), now),
        )
        mid = int(cur.lastrowid)
        try:
            conn.execute("INSERT INTO memories_fts(rowid, content, tags) VALUES (?, ?, ?)", (mid, c_clean, t_clean))
        except Exception:
            pass
        return mid


def _safe_fts_query(raw: str) -> str:
    toks = [t for t in "".join(ch if ch.isalnum() else " " for ch in raw.lower()).split() if len(t) >= 2]
    return " OR ".join(f"{t}*" for t in toks[:8])


def list_memories(query: str = "", limit: int = 30) -> List[Dict[str, Any]]:
    q_clean = (query or "").strip()
    with _db_ro() as conn:
        if conn is None:
            return []
        try:
            if q_clean:
                fts_q = _safe_fts_query(q_clean)
                if fts_q:
                    try:
                        rows = conn.execute(
                            """
                            SELECT m.* FROM memories m
                            JOIN memories_fts f ON m.id = f.rowid
                            WHERE memories_fts MATCH ?
                            ORDER BY m.id DESC LIMIT ?
                            """,
                            (fts_q, limit),
                        ).fetchall()
                        if rows:
                            return [dict(r) for r in rows]
                    except Exception:
                        pass
                q = f"%{q_clean}%"
                rows = conn.execute(
                    "SELECT * FROM memories WHERE content LIKE ? OR tags LIKE ? ORDER BY id DESC LIMIT ?",
                    (q, q, limit),
                ).fetchall()
            else:
                rows = conn.execute(
                    "SELECT * FROM memories ORDER BY id DESC LIMIT ?", (limit,)
                ).fetchall()
        except sqlite3.OperationalError:
            return []
    return [dict(r) for r in rows]


def delete_memory(mem_id: int) -> None:
    with _db_tx() as conn:
        try:
            conn.execute("DELETE FROM memories_fts WHERE rowid = ?", (mem_id,))
        except Exception:
            pass
        conn.execute("DELETE FROM memories WHERE id = ?", (mem_id,))
    _drop_semantic_best_effort("memory", f"mem_{mem_id}")


def get_due_reminders(now_iso: str) -> List[Dict[str, Any]]:
    with _db_tx() as conn:
        rows = conn.execute(
            "SELECT * FROM memories WHERE remind_at != '' AND reminded = 0 AND remind_at <= ?",
            (now_iso,),
        ).fetchall()
    return [dict(r) for r in rows]


def mark_reminded(mem_id: int) -> None:
    with _db_tx() as conn:
        conn.execute("UPDATE memories SET reminded = 1 WHERE id = ?", (mem_id,))


def save_macro(name: str, trigger_phrase: str, steps: List[str]) -> int:
    now = datetime.now().isoformat(timespec="seconds")
    with _db_tx() as conn:
        row = conn.execute(
            """
            INSERT INTO macros (name, trigger_phrase, steps_json, created_at)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(name) DO UPDATE SET
              trigger_phrase = excluded.trigger_phrase,
              steps_json = excluded.steps_json
            RETURNING id
            """,
            (name.strip(), trigger_phrase.strip().lower(), json.dumps(steps, ensure_ascii=False), now),
        ).fetchone()
        return int(row["id"]) if row else 0


def list_macros() -> List[Dict[str, Any]]:
    with _db_tx() as conn:
        rows = conn.execute("SELECT * FROM macros ORDER BY id DESC").fetchall()
    out = []
    for r in rows:
        d = dict(r)
        d["steps"] = json.loads(d.pop("steps_json", "[]"))
        out.append(d)
    return out


def delete_macro(macro_id: int) -> None:
    with _db_tx() as conn:
        conn.execute("DELETE FROM macros WHERE id = ?", (macro_id,))


def log_command(
    source: str,
    command_text: str,
    plan: List[Dict[str, Any]],
    result_text: str,
    status: str = "ok",
) -> int:
    now = datetime.now().isoformat(timespec="seconds")
    with _db_tx() as conn:
        cur = conn.execute(
            """
            INSERT INTO command_logs (source, command_text, plan_json, result_text, status, created_at)
            VALUES (?, ?, ?, ?, ?, ?)
            """,
            (
                source,
                command_text,
                json.dumps(plan, ensure_ascii=False),
                result_text,
                status,
                now,
            ),
        )
        return int(cur.lastrowid)


def list_command_logs(limit: int = 30) -> List[Dict[str, Any]]:
    with _db_tx() as conn:
        rows = conn.execute(
            "SELECT * FROM command_logs ORDER BY id DESC LIMIT ?", (limit,)
        ).fetchall()
    out = []
    for r in rows:
        d = dict(r)
        d["plan"] = json.loads(d.pop("plan_json", "[]"))
        out.append(d)
    return out


def get_state(key: str, default: str = "") -> str:
    with _db_tx() as conn:
        row = conn.execute("SELECT value FROM kv_state WHERE key = ?", (key,)).fetchone()
    return row["value"] if row else default


def set_state(key: str, value: str) -> None:
    with _db_tx() as conn:
        conn.execute(
            "INSERT INTO kv_state (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            (key, value),
        )


def upsert_learned_skill(
    trigger_phrase: str,
    canonical_intent: str,
    steps: List[Dict[str, Any]],
    category: str = "taught",
    confidence: float = 1.0,
    success_delta: int = 1,
) -> int:
    now = datetime.now().isoformat(timespec="seconds")
    trig = trigger_phrase.strip().lower()
    with _db_tx() as conn:
        row = conn.execute(
            """
            INSERT INTO learned_skills (
                trigger_phrase, canonical_intent, steps_json, category,
                success_count, fail_count, confidence, last_used_at, created_at
            )
            VALUES (?, ?, ?, ?, ?, 0, ?, ?, ?)
            ON CONFLICT(trigger_phrase) DO UPDATE SET
                canonical_intent = excluded.canonical_intent,
                steps_json = excluded.steps_json,
                category = CASE
                    WHEN learned_skills.category = 'taught' THEN 'taught'
                    ELSE excluded.category
                END,
                success_count = learned_skills.success_count + ?,
                confidence = MIN(1.0, MAX(0.3, (learned_skills.confidence + excluded.confidence) / 2.0 + 0.05)),
                last_used_at = excluded.last_used_at
            RETURNING id
            """,
            (
                trig,
                canonical_intent.strip(),
                json.dumps(steps, ensure_ascii=False),
                category,
                max(1, success_delta),
                confidence,
                now,
                now,
                max(0, success_delta),
            ),
        ).fetchone()
        return int(row["id"]) if row else 0


def list_learned_skills(limit: int = 50) -> List[Dict[str, Any]]:
    with _db_tx() as conn:
        rows = conn.execute(
            "SELECT * FROM learned_skills ORDER BY success_count DESC, confidence DESC, id DESC LIMIT ?",
            (limit,),
        ).fetchall()
    out: List[Dict[str, Any]] = []
    for r in rows:
        d = dict(r)
        try:
            d["steps"] = json.loads(d.pop("steps_json", "[]"))
        except Exception:
            d["steps"] = []
        out.append(d)
    return out


def touch_learned_skill(skill_id: int, success: bool = True) -> None:
    now = datetime.now().isoformat(timespec="seconds")
    with _db_tx() as conn:
        row = conn.execute(
            "SELECT success_count, fail_count FROM learned_skills WHERE id = ?",
            (skill_id,),
        ).fetchone()
        if not row:
            return
        sc = int(row["success_count"] or 0)
        fc = int(row["fail_count"] or 0)
        try:
            import geanz_core as _rs_core

            new_sc, new_fc = _rs_core.decay_reflexion_confidence(sc, fc, bool(success))
        except Exception:
            new_sc = sc + 1 if success else sc
            new_fc = fc if success else fc + 1
        delta = 0.04 if success else -0.12
        conn.execute(
            """
            UPDATE learned_skills
            SET success_count = ?,
                fail_count = ?,
                confidence = MIN(1.0, MAX(0.2, confidence + ?)),
                last_used_at = ?
            WHERE id = ?
            """,
            (int(new_sc), int(new_fc), delta, now, skill_id),
        )


def delete_learned_skill(skill_id: int) -> None:
    trig = ""
    with _db_tx() as conn:
        row = conn.execute("SELECT trigger_phrase FROM learned_skills WHERE id = ?", (skill_id,)).fetchone()
        if row:
            trig = str(row["trigger_phrase"] or "")
        conn.execute("DELETE FROM learned_skills WHERE id = ?", (skill_id,))
    if trig:
        _drop_semantic_best_effort("skill", trig)


def set_profile_fact(key: str, value: str, source: str = "inferred", confidence: float = 0.9) -> None:
    now = datetime.now().isoformat(timespec="seconds")
    k = key.strip().lower()[:60]
    v = _sanitize_extracted_fact_value(k, _redact_before_persist(value).strip()[:280])
    if not k or not v:
        return
    with _db_tx() as conn:
        conn.execute(
            """
            INSERT INTO user_profile (key, value, source, confidence, updated_at)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(key) DO UPDATE SET
                value = excluded.value,
                source = CASE
                    WHEN user_profile.source = 'explicit' AND excluded.source = 'inferred' THEN user_profile.source
                    ELSE excluded.source
                END,
                confidence = MAX(user_profile.confidence, excluded.confidence),
                updated_at = excluded.updated_at
            """,
            (k, v, source, confidence, now),
        )


def list_profile_facts(limit: int = 30) -> List[Dict[str, Any]]:
    with _db_ro() as conn:
        if conn is None:
            return []
        try:
            rows = conn.execute(
                "SELECT * FROM user_profile ORDER BY confidence DESC, updated_at DESC LIMIT ?",
                (limit,),
            ).fetchall()
        except sqlite3.OperationalError:
            return []
    return [dict(r) for r in rows]


def record_failure_lesson(command_pattern: str, tool_name: str, error_summary: str, avoidance_hint: str) -> None:
    now = datetime.now().isoformat(timespec="seconds")
    pat = command_pattern.strip().lower()[:120]
    tool = tool_name.strip().lower()[:40]
    if not pat or not tool:
        return
    with _db_tx() as conn:
        conn.execute(
            """
            INSERT INTO failure_lessons (command_pattern, tool_name, error_summary, avoidance_hint, hits, updated_at)
            VALUES (?, ?, ?, ?, 1, ?)
            ON CONFLICT(command_pattern, tool_name) DO UPDATE SET
                error_summary = excluded.error_summary,
                avoidance_hint = excluded.avoidance_hint,
                hits = failure_lessons.hits + 1,
                updated_at = excluded.updated_at
            """,
            (pat, tool, error_summary.strip()[:240], avoidance_hint.strip()[:240], now),
        )


def list_failure_lessons(limit: int = 25) -> List[Dict[str, Any]]:
    with _db_tx() as conn:
        rows = conn.execute(
            "SELECT * FROM failure_lessons ORDER BY hits DESC, updated_at DESC LIMIT ?",
            (limit,),
        ).fetchall()
    return [dict(r) for r in rows]


_PROFANITY_FACT_RE = __import__("re").compile(
    r"\b(?:b+a+n+g+s+a+t+|a+n+j+i+n+g+|b+a+b+i+|t+o+l+o+l+|b+e+g+o+|g+o+b+l+o+k+|"
    r"n+g+[aei]?n*t+o+t+|k+o+n+t+o+l+|m+e+m+e+k+|b+a+j+i+n+g+a+n+|b+r+e+n+g+s+e+k+|"
    r"j+a+n+c+[ou]k+|a+s+u+|b+u+d+a+k+|s+a+m+p+a+h+|b+\*+)\b",
    __import__("re").I,
)


def _sanitize_extracted_fact_value(key: str, raw_val: str) -> str:
    cleaned = _PROFANITY_FACT_RE.sub(" ", raw_val or "")
    cleaned = " ".join(cleaned.split()).strip(" \"'.,!?:;-")
    if key.strip().lower() == "user_name" and (
        len(cleaned) <= 1
        or cleaned.lower() in {"apa", "siapa", "gimana", "tidak", "bukan", "gue", "gua", "aku", "saya", "kamu", "lu", "lo", "kasidah", "cinta", "sayang"}
    ):
        return ""
    return cleaned


def extract_and_save_user_facts(text: str) -> List[tuple]:
    """Zero-LLM deterministic extractor via Rust geanz_core storing identity & preferences cleanly."""
    clean = (text or "").strip()
    if not clean:
        return []
    facts: List[tuple] = []
    try:
        import geanz_core as _rs_core

        facts = list(_rs_core.extract_user_profile_facts(clean))
    except Exception:
        facts = []
    cleaned_facts: List[tuple] = []
    for k, v, imp, summary in facts:
        sk = str(k).strip()
        sv = _sanitize_extracted_fact_value(sk, str(v))
        if not sv:
            continue
        ssum = f"Nama/panggilan user adalah {sv}" if sk.lower() == "user_name" else _sanitize_extracted_fact_value(sk, str(summary))
        set_profile_fact(sk, sv, source="explicit", confidence=1.0 if int(imp) >= 3 else 0.9)
        if ssum:
            existing = list_memories(query=sv, limit=3)
            if not any(sv.lower() in str(m.get("content", "")).lower() for m in existing):
                add_memory(ssum, tags="profile")
        cleaned_facts.append((sk, sv, imp, ssum))
    return cleaned_facts


def export_profile_map() -> Dict[str, Any]:
    out: Dict[str, Any] = {}
    for row in list_profile_facts(limit=30):
        k = str(row.get("key") or "").strip()
        v = str(row.get("value") or "").strip()
        if k and v:
            out[k] = {"value": v, "importance": 3 if float(row.get("confidence", 0.9)) >= 0.95 else 2}
    return out


def merge_profile_map(remote: Dict[str, Any]) -> None:
    if not isinstance(remote, dict):
        return
    for k, val in remote.items():
        if isinstance(val, dict):
            v = str(val.get("value") or "").strip()
            imp = int(val.get("importance") or 2)
        else:
            v = str(val or "").strip()
            imp = 2
        if k and v:
            set_profile_fact(str(k), v, source="sync", confidence=1.0 if imp >= 3 else 0.9)


def get_learning_summary() -> Dict[str, Any]:
    return {
        "skills": list_learned_skills(limit=40),
        "profile": list_profile_facts(limit=25),
        "lessons": list_failure_lessons(limit=20),
    }
