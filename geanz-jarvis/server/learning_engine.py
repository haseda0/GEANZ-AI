from __future__ import annotations

import difflib
import re
from pathlib import Path
from typing import Any, Dict, List, Optional

from .storage import (
    get_learning_summary,
    list_failure_lessons,
    list_learned_skills,
    list_profile_facts,
    record_failure_lesson,
    set_profile_fact,
    touch_learned_skill,
    upsert_learned_skill,
)

_WAKE_AND_FILLER_RE = re.compile(
    r"\b(?:hai|halo|hey|hei|hay|oke|ok|tolong|coba|dong|ya|yah|please|geanz|jarvis)\b",
    flags=re.I,
)
_STOPWORDS = {
    "yang", "untuk", "dengan", "dari", "pada", "agar", "biar", "saat", "ketika", "sekarang",
    "aku", "saya", "kamu", "laptop", "ini", "itu", "nya", "di", "ke", "dan", "atau",
}


def normalize_phrase(text: str) -> str:
    low = (text or "").lower().strip()
    low = _WAKE_AND_FILLER_RE.sub(" ", low)
    low = re.sub(r"[^a-z0-9\s:._\\/-]+", " ", low)
    return re.sub(r"\s+", " ", low).strip()


def _meaningful_tokens(text: str) -> set[str]:
    return {t for t in normalize_phrase(text).split() if len(t) >= 2 and t not in _STOPWORDS}


def parse_teach_instruction(command_text: str) -> Optional[Dict[str, str]]:
    """Parses explicit teaching commands such as 'pelajari kalau aku bilang X lakukan Y'."""
    raw = (command_text or "").strip()
    if not raw:
        return None

    m = re.match(
        r"^(?:pelajari|ajarin|ajari|biasakan|ingat)\s*(?::|\b)?\s*"
        r"(?:(?:kalau|jika|kalo|bila)\s+(?:(?:aku|saya)\s+)?(?:bilang|mengatakan|ucap(?:kan)?|sebut)|kalau|jika|kalo)\s+"
        r"[\"']?(.+?)[\"']?\s+"
        r"(?:maka|lakukan|jalankan|artinya|berarti|eksekusi|=>|->)\s+"
        r"[\"']?(.+?)[\"']?$",
        raw,
        flags=re.I,
    )
    if m:
        trig = normalize_phrase(m.group(1))
        action = m.group(2).strip()
        if trig and action:
            return {"kind": "skill", "trigger": trig, "action": action}

    m_pref = re.match(
        r"^(?:ingat\s+preferensi|catatan\s+profil|profil\s+ku|namaku\s+adalah|aku\s+suka\s+pakai)\s*:?\s*(.+)$",
        raw,
        flags=re.I,
    )
    if m_pref:
        body = m_pref.group(1).strip()
        if re.search(r"\b(?:namaku|panggil\s+aku)\b", raw, flags=re.I):
            name_val = re.sub(r"^(?:adalah|itu)\s+", "", body, flags=re.I).strip()
            return {"kind": "profile", "key": "user_name", "value": name_val}
        if re.search(r"\b(?:browser|brave|chrome|edge|firefox)\b", raw, flags=re.I):
            for b in ("brave", "chrome", "edge", "firefox"):
                if b in raw.lower():
                    return {"kind": "profile", "key": "preferred_browser", "value": b.title()}
        return {"kind": "profile", "key": "preference_note", "value": body}
    return None


def match_learned_skill(command_text: str) -> Optional[Dict[str, Any]]:
    """Finds a taught or auto-learned skill matching the user's phrase using RapidFuzz + token overlap."""
    norm_cmd = normalize_phrase(command_text)
    if not norm_cmd or len(norm_cmd) < 2:
        return None
    cmd_tokens = _meaningful_tokens(norm_cmd)

    try:
        from rapidfuzz import fuzz as _rf_fuzz
    except Exception:
        _rf_fuzz = None

    best: Optional[Dict[str, Any]] = None
    best_score = 0.0
    for sk in list_learned_skills(limit=60):
        if float(sk.get("confidence", 1.0)) < 0.45:
            continue
        trig = normalize_phrase(sk.get("trigger_phrase", ""))
        if not trig:
            continue
        if norm_cmd == trig:
            return sk

        # Auto-learned multi-step habits only replay once proven (>= 2 successes) unless very close match
        if sk.get("category") != "taught" and int(sk.get("success_count", 0)) < 2:
            continue

        if _rf_fuzz is not None:
            seq = _rf_fuzz.ratio(norm_cmd, trig) / 100.0
            tok_sort = _rf_fuzz.token_sort_ratio(norm_cmd, trig) / 100.0
            seq = max(seq, tok_sort)
        else:
            seq = difflib.SequenceMatcher(None, norm_cmd, trig).ratio()
        trig_tokens = _meaningful_tokens(trig)
        jacc = (len(cmd_tokens & trig_tokens) / max(1, len(cmd_tokens | trig_tokens))) if (cmd_tokens and trig_tokens) else 0.0
        score = max(seq, 0.55 * seq + 0.45 * jacc)
        if score >= 0.82 and score > best_score:
            best_score = score
            best = sk
    return best


def _infer_profile_facts(command_text: str, plan: List[Dict[str, Any]]) -> None:
    low = (command_text or "").lower()
    # Do not infer preferred browser from close/question commands
    if not re.search(r"\b(?:tutup|close|matikan|hapus|apa|kenapa|beda)\b", low):
        for browser in ("brave", "chrome", "edge", "firefox"):
            if re.search(rf"\b{browser}\b", low):
                set_profile_fact("preferred_browser", browser.title(), source="inferred", confidence=0.85)
                break

    drive_m = re.search(r"\b([A-Za-z]:\\[^\n\"'|]{2,80})", command_text or "")
    if drive_m:
        cand = Path(drive_m.group(1).strip())
        parent_str = str(cand.parent if cand.suffix else cand)
        if len(parent_str) >= 3:
            set_profile_fact("recent_workspace", parent_str, source="inferred", confidence=0.75)

    for step in plan:
        t = step.get("tool", "")
        arg = str(step.get("arg", "")).strip()
        if t == "play_music" and arg:
            set_profile_fact("last_music_request", arg[:120], source="inferred", confidence=0.7)
        elif t == "open" and arg:
            set_profile_fact("frequent_app", arg[:80], source="inferred", confidence=0.7)


def record_user_correction_if_any(command_text: str) -> bool:
    """Captures user style/behavior corrections into Reflexion memory & adaptive profile immediately."""
    from .cognitive_skills import detect_user_correction_lesson

    lesson = detect_user_correction_lesson(command_text)
    if not lesson:
        return False
    norm = normalize_phrase(command_text) or "style_correction"
    set_profile_fact("style_lesson", lesson[:180], source="reflexion", confidence=0.96)
    record_failure_lesson(
        command_pattern=norm[:120],
        tool_name="chat",
        error_summary=lesson[:180],
        avoidance_hint=lesson[:180],
    )
    return True


def _derive_avoidance_hint(tool_name: str, result_text: str) -> str:
    low = (result_text or "").lower()
    if tool_name in ("search_file", "ask_doc") or "tidak ditemukan" in low:
        return "Gunakan search_all_drives / read_any_file agar menjangkau seluruh drive C:\\, D:\\, O:\\."
    if tool_name == "google_search" and ("berita" in low or "info" in low):
        return "Untuk berita/info/riset real-time, pakai web_research agar diringkas dan dibacakan langsung."
    if tool_name == "open":
        return "Pastikan nama aplikasi cocok dengan list_apps atau jalankan via powershell / ufo3."
    if tool_name == "run_powershell":
        return "Periksa sintaks PowerShell atau gunakan super-tool spesifik seperti file_operation / power_system_control."
    if tool_name == "ufo3":
        return "Pecah tugas menjadi langkah jelas atau kombinasikan agent_loop sebelum UFO3."
    return "Evaluasi ulang tool paling langsung dan verifikasi path/argumen sebelum eksekusi."


_FAILURE_PREFIX_RE = re.compile(
    r"^(?:gagal\b|error\b|powershell error|terjadi kendala|timeout\b|perintah diblokir|operasi ditolak|"
    r"aksi sensitif ditolak|tidak ditemukan\b|tidak ada (?:jendela|proses|tab|data)|tidak tersedia\b|"
    r"tidak berhasil\b|belum ada catatan|belum menemukan|ufo³ berhenti|format (?:salah|tidak valid|tidak didukung)|"
    r"(?:aplikasi|folder|jendela|elemen|file)\b.{0,100}\btidak ditemukan\b)",
    flags=re.I,
)

_STRICT_FAILURE_SUBSTRINGS = (
    "tidak ada jendela atau proses aktif",
    "ufo³ berhenti (kode",
    "ufo³ berhenti (timeout",
    "winerror",
    "cannot create",
    "perintah diblokir demi keamanan",
    "operasi ditolak demi keamanan",
    "tujuan ditolak demi keamanan",
    "folder tujuan ekstrak ditolak",
    "aksi sensitif ditolak",
)


def is_failure_result(result_text: str, status: str = "ok") -> bool:
    if status != "ok":
        return True
    txt = (result_text or "").strip()
    low = txt.lower()
    if not low:
        return False
    first_line = low.splitlines()[0].strip()
    if _FAILURE_PREFIX_RE.search(first_line):
        return True
    return any(mark in low for mark in _STRICT_FAILURE_SUBSTRINGS)


def purge_stale_learned_skills() -> int:
    """Removes dirty auto-learned shortcuts created from failed runs or uncleaned filler phrases."""
    from .storage import delete_learned_skill

    dirty_tokens = ("kembali ", "dong", "status seluruh drive")
    removed = 0
    for sk in list_learned_skills(limit=100):
        if sk.get("category") != "auto_learned":
            continue
        trig = (sk.get("trigger_phrase") or "").lower()
        steps = sk.get("steps") or []
        tools = [s.get("tool") for s in steps]
        args = " ".join(str(s.get("arg") or "") for s in steps).lower()
        if (
            int(sk.get("fail_count", 0)) > 0
            or ("kembali " in args)
            or ("dong" in args)
            or ("tes_verifikasi" in args)
            or (trig == "status seluruh drive" and tools == ["status"])
            or any(dt in trig for dt in dirty_tokens)
            or len(tools) <= 1
        ):
            delete_learned_skill(int(sk["id"]))
            removed += 1
    return removed


def learn_from_outcome(
    command_text: str,
    plan: List[Dict[str, Any]],
    result_text: str,
    status: str,
    matched_skill_id: Optional[int] = None,
) -> None:
    """Updates learned habits, user profile facts, and failure lessons after every command."""
    failed = is_failure_result(result_text, status)
    if matched_skill_id is not None:
        touch_learned_skill(matched_skill_id, success=not failed)

    norm = normalize_phrase(command_text)
    if not norm or len(norm) < 4:
        return

    clean_plan = [
        {"tool": str(s.get("tool", "")), "arg": str(s.get("arg", ""))}
        for s in (plan or [])
        if isinstance(s, dict)
        and s.get("tool") not in ("", "chat", "wa_menu", "teach_skill", "list_learned", "forget_skill", "gen_password", "read_clipboard")
    ]

    if failed and clean_plan:
        first_tool = clean_plan[0]["tool"]
        record_failure_lesson(
            command_pattern=norm,
            tool_name=first_tool,
            error_summary=(result_text or "")[:200],
            avoidance_hint=_derive_avoidance_hint(first_tool, result_text),
        )
        return

    if not failed:
        _infer_profile_facts(command_text, plan)

    if not failed and len(clean_plan) >= 2 and len(norm.split()) >= 2:
        upsert_learned_skill(
            trigger_phrase=norm,
            canonical_intent=command_text.strip(),
            steps=clean_plan,
            category="auto_learned",
            confidence=0.82,
            success_delta=1,
        )
        _maybe_generalize_parameterized_skill(norm, clean_plan)

    if not failed and clean_plan and len(norm.split()) >= 3 and len((result_text or "").strip()) >= 12:
        try:
            from .semantic_memory import index_semantic_item

            tools_lbl = "+".join(s["tool"] for s in clean_plan[:4])
            snippet = f"{command_text.strip()[:140]} | aksi={tools_lbl} | hasil={(result_text or '').strip()[:180]}"
            index_semantic_item("episode", norm[:80], snippet, {"tools": tools_lbl})
        except Exception:
            pass


def build_adaptive_context(command_text: str = "") -> str:
    """Produces a compact personalization & adaptation snippet relevant to the current command."""
    lines: List[str] = []
    profile = list_profile_facts(limit=10)
    if profile:
        facts = "; ".join(f"{p['key']}={p['value']}" for p in profile[:6])
        lines.append(f"Profil user: {facts}")

    cmd_tokens = _meaningful_tokens(command_text) if command_text else set()
    skills = list_learned_skills(limit=15)
    if skills:
        ranked = sorted(
            skills,
            key=lambda s: (
                len(cmd_tokens & _meaningful_tokens(s.get("trigger_phrase", ""))) if cmd_tokens else 0,
                s.get("success_count", 0),
            ),
            reverse=True,
        )
        sk_str = " | ".join(
            f"'{s['trigger_phrase']}' -> {[st.get('tool') for st in s.get('steps', [])]}"
            for s in ranked[:4]
        )
        lines.append(f"Kebiasaan/skill terpelajari: {sk_str}")

    lessons = list_failure_lessons(limit=15)
    if lessons:
        rel_lessons: List[Dict[str, Any]] = []
        try:
            import geanz_core as _rs_core

            records = []
            by_id: Dict[int, Dict[str, Any]] = {}
            for idx, l in enumerate(lessons):
                lid = int(l.get("id") or (idx + 1))
                by_id[lid] = l
                t_name = str(l.get("tool_name") or "").strip().lower()
                is_style = t_name == "chat"
                records.append((
                    lid,
                    "reflexion" if is_style else "failure",
                    "desktop" if is_style else t_name,
                    str(l.get("command_pattern") or ""),
                    t_name,
                    str(l.get("error_summary") or ""),
                    str(l.get("avoidance_hint") or ""),
                    2 if is_style else 1,
                    0 if is_style else int(l.get("hits") or 1),
                ))
            scored = _rs_core.rank_lessons_bm25(
                command_text or "",
                "desktop",
                records,
                top_k=4,
                require_overlap_or_pkg=bool(cmd_tokens),
            )
            rel_lessons = [by_id[lid] for lid, _score in scored if lid in by_id]
        except Exception:
            rel_lessons = []
        if not rel_lessons:
            rel_lessons = [
                l for l in lessons
                if l.get("tool_name") == "chat"
                or (cmd_tokens and ((cmd_tokens & _meaningful_tokens(l.get("command_pattern", ""))) or l.get("tool_name", "").lower() in cmd_tokens))
            ]
        if rel_lessons:
            ls_str = "; ".join(f"[{l['tool_name']}] {l['avoidance_hint']}" for l in rel_lessons[:3])
            lines.append(f"Pelajaran hindari error: {ls_str}")

    return "\n".join(lines)


def _maybe_generalize_parameterized_skill(norm_phrase: str, clean_plan: List[Dict[str, Any]]) -> None:
    """Uses Rust geanz_core macro slot extractor to generalize repeated tool patterns with {arg}/{target} slots."""
    try:
        import geanz_core as _rs_core
    except Exception:
        return
    if not clean_plan:
        return
    sig = "|".join(str(s.get("tool") or "") for s in clean_plan)
    peers = [
        str(sk.get("trigger_phrase") or "")
        for sk in list_learned_skills(limit=40)
        if sk.get("trigger_phrase")
        and "|".join(str(st.get("tool") or "") for st in (sk.get("steps") or [])) == sig
    ]
    if norm_phrase not in peers:
        peers.append(norm_phrase)
    if len(peers) < 2:
        return
    res = _rs_core.generalize_macro(peers[-4:])
    if not res:
        return
    pattern_phrase, slot_name, extracted = res
    if "{" not in pattern_phrase or not extracted:
        return
    last_val = extracted[-1]
    templated_steps = []
    replaced = False
    for st in clean_plan:
        arg_val = str(st.get("arg") or "")
        if last_val and last_val in arg_val.lower():
            idx = arg_val.lower().find(last_val)
            arg_val = arg_val[:idx] + "{" + slot_name + "}" + arg_val[idx + len(last_val) :]
            replaced = True
        templated_steps.append({"tool": st.get("tool", ""), "arg": arg_val})
    if replaced:
        upsert_learned_skill(
            trigger_phrase=pattern_phrase,
            canonical_intent=f"Makro tergeneralisasi: {pattern_phrase}",
            steps=templated_steps,
            category="macro_template",
            confidence=0.88,
            success_delta=1,
        )


def sync_pretrained_arena_skills(pack_path: Optional[Path] = None) -> int:
    """Seeds proven virtual-arena desktop skills idempotently into production DB."""
    import json
    import os

    if os.environ.get("JARVIS_TESTING") == "1":
        return 0
    src = pack_path or (Path(__file__).resolve().parent.parent.parent / "geanz-virtual-arena" / "trained_knowledge_pack.json")
    if not src.exists():
        return 0
    try:
        data = json.loads(src.read_text(encoding="utf-8"))
    except Exception:
        return 0
    inserted = 0
    for sk in data.get("desktop_skills", []):
        trig = str(sk.get("trigger_phrase") or "").strip()
        steps = sk.get("steps") or []
        if not trig or not steps:
            continue
        upsert_learned_skill(
            trigger_phrase=trig,
            canonical_intent=str(sk.get("canonical_intent") or ""),
            steps=steps,
            category=str(sk.get("category") or "taught"),
            confidence=float(sk.get("confidence") or 0.92),
            success_delta=2,
        )
        inserted += 1
    set_profile_fact("arena_training_synced", "true", source="virtual_arena", confidence=0.98)
    return inserted


def format_learning_report() -> str:
    summary = get_learning_summary()
    skills = summary.get("skills", [])
    profile = summary.get("profile", [])
    lessons = summary.get("lessons", [])

    parts = [f"🧠 Status Pembelajaran GEANZ ({len(skills)} skill, {len(profile)} fakta profil, {len(lessons)} pelajaran error):"]
    if profile:
        parts.append("• Profil Adaptif: " + ", ".join(f"{p['key']}={p['value']}" for p in profile[:6]))
    if skills:
        top = [
            f"  - [{s['category']}] \"{s['trigger_phrase']}\" ({s['success_count']}x sukses)"
            for s in skills[:6]
        ]
        parts.append("• Skill Dipelajari:\n" + "\n".join(top))
    if lessons:
        parts.append("• Koreksi Mandiri: " + "; ".join(l["avoidance_hint"] for l in lessons[:3]))
    if len(parts) == 1:
        parts.append("Belum ada skill khusus. Ajari aku dengan bilang: 'Pelajari kalau aku bilang kerja maka buka VS Code dan Brave'.")
    return "\n".join(parts)
