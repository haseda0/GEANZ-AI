from __future__ import annotations

import asyncio
import ipaddress
import json
import re
import threading
import time
import urllib.parse
from pathlib import Path
from typing import Any, Awaitable, Callable, Dict, List, Optional, Tuple

from .config import BASE_DIR, WORKSPACE_DIR, AppConfig
from .learning_engine import _derive_avoidance_hint, build_adaptive_context, is_failure_result
from .storage import list_profile_facts, record_failure_lesson
from .ufo_bridge import ACTIVITY_BUS, GEMINI_MODELS, OPENROUTER_FALLBACKS, collect_gemini_keys

StepExecutor = Callable[[Dict[str, Any], AppConfig, List[str]], Awaitable[str]]

_SAFE_PARALLEL_READ_TOOLS = frozenset({
    "status",
    "battery_status",
    "wifi_status",
    "disk_usage",
    "uptime",
    "top_processes",
    "list_windows",
    "list_apps",
    "web_research",
    "web_answer",
    "recall",
    "search_all_drives",
    "search_file",
    "read_any_file",
    "ask_doc",
    "weather",
    "read_clipboard",
    "full_diagnostics",
})

_FRONTIER_SKILLS = frozenset({
    "SYSTEMATIC_DEBUGGER",
    "CODING_ARCHITECT",
    "FIRST_PRINCIPLES_CHIEF",
    "AUTONOMOUS_AGENT_STRATEGIST",
})

_STANDARD_SKILLS = frozenset({
    "RESEARCH_SYNTHESIS",
    "CREATIVE_HUMANIZER",
    "DEVICE_TRIAGE_STRATEGIST",
    "BRAINSTORM_PARTNER",
})

_COMPLEX_PROMPT_RE = re.compile(
    r"\b(arsitektur|deadlock|refactor|audit|multi[- ]?agent|concurren|security|keamanan|"
    r"godmode|council|swarm|root\s*cause|migrasi|benchmark|trade[- ]?off)\b",
    flags=re.I,
)

_SKILL_STOPWORDS = frozenset({
    "yang", "untuk", "dengan", "dari", "pada", "agar", "biar", "saat", "ketika",
    "sekarang", "aku", "saya", "kamu", "ini", "itu", "nya", "di", "ke", "dan",
    "atau", "tolong", "coba", "dong", "ya", "the", "and", "for", "with", "that",
    "this", "from", "when", "use", "can", "how", "what", "are", "you", "your",
})

_SHORT_TECH_TOKENS = frozenset({"ai", "ui", "ux", "db", "qa", "ci", "cd", "pr", "os", "io", "ip", "wa"})

_CACHE_LOCK = threading.Lock()
_SKILL_CACHE: Optional[List[Dict[str, str]]] = None

_METRICS_LOCK = threading.Lock()
_GODMODE_METRICS: Dict[str, Any] = {
    "runs": 0,
    "failed_steps_total": 0,
    "critic_runs": 0,
    "race_runs": 0,
    "total_latency_ms": 0,
    "tier_counts": {"eco": 0, "standard": 0, "frontier": 0},
    "race_wins": {},
    "recent": [],
}


def reset_godmode_metrics() -> None:
    """Resets in-memory Godmode telemetry counters (used cleanly by tests or diagnostics)."""
    with _METRICS_LOCK:
        _GODMODE_METRICS["runs"] = 0
        _GODMODE_METRICS["failed_steps_total"] = 0
        _GODMODE_METRICS["critic_runs"] = 0
        _GODMODE_METRICS["race_runs"] = 0
        _GODMODE_METRICS["total_latency_ms"] = 0
        _GODMODE_METRICS["tier_counts"] = {"eco": 0, "standard": 0, "frontier": 0}
        _GODMODE_METRICS["race_wins"] = {}
        _GODMODE_METRICS["recent"] = []


def record_godmode_run(
    tier: str = "frontier",
    reads_count: int = 0,
    actions_count: int = 0,
    failed_count: int = 0,
    latency_ms: int = 0,
    critic_used: bool = False,
    raced: bool = False,
    winner_provider: str = "",
) -> None:
    """Records anonymized Godmode execution telemetry (no prompt PII stored)."""
    norm_tier = tier if tier in ("eco", "standard", "frontier") else "standard"
    entry = {
        "tier": norm_tier,
        "reads": max(0, int(reads_count)),
        "actions": max(0, int(actions_count)),
        "failed": max(0, int(failed_count)),
        "latency_ms": max(0, int(latency_ms)),
        "critic_used": bool(critic_used),
        "raced": bool(raced),
        "winner_provider": (winner_provider or "").strip(),
    }
    with _METRICS_LOCK:
        _GODMODE_METRICS["runs"] += 1
        _GODMODE_METRICS["failed_steps_total"] += entry["failed"]
        if entry["critic_used"]:
            _GODMODE_METRICS["critic_runs"] += 1
        if entry["raced"]:
            _GODMODE_METRICS["race_runs"] += 1
            if entry["winner_provider"]:
                wins = dict(_GODMODE_METRICS["race_wins"])
                wins[entry["winner_provider"]] = int(wins.get(entry["winner_provider"], 0)) + 1
                _GODMODE_METRICS["race_wins"] = wins
        _GODMODE_METRICS["total_latency_ms"] += entry["latency_ms"]
        _GODMODE_METRICS["tier_counts"][norm_tier] += 1
        recent = list(_GODMODE_METRICS["recent"])
        recent.append(entry)
        _GODMODE_METRICS["recent"] = recent[-10:]


def _default_skill_roots() -> List[Path]:
    return [BASE_DIR / "skills", WORKSPACE_DIR / ".agents" / "skills"]


_HIGH_IMPACT_ACTION_PATTERNS: Dict[str, str] = {
    "shutdown": r"\b(shutdown|matikan\s+(?:laptop|pc|komputer))\b",
    "restart_pc": r"\b(restart|mulai\s+ulang|reboot)\b",
    "empty_recycle_bin": r"\b(recycle\s*bin|tempat\s*sampah)\b",
    "uninstall_app": r"\b(uninstall|uninstal|copot)\b",
    "run_powershell": r"\b(powershell|ps:|cmd:|jalankan\s+perintah|skrip)\b",
    "send_wa_to": r"\b(kirim\s+wa|whatsapp|chat\s+wa)\b",
}
_UI_DEPENDENT_TOOLS = frozenset({"type_text", "type_in_app", "hotkey", "ui_click"})
_OPEN_OR_FOCUS_TOOLS = frozenset({"open", "open_in_browser", "focus"})


def _is_high_impact_requested(tool: str, goal: str) -> bool:
    pat = _HIGH_IMPACT_ACTION_PATTERNS.get(tool)
    if not pat:
        return True
    return bool(re.search(pat, goal or "", flags=re.I))


def _parse_skill_md(skill_path: Path) -> Optional[Dict[str, str]]:
    """Parses YAML frontmatter (name, description) and body safely up to 64 KB from SKILL.md."""
    try:
        if skill_path.stat().st_size > 65536:
            with skill_path.open("r", encoding="utf-8", errors="ignore") as fh:
                raw = fh.read(65536)
        else:
            raw = skill_path.read_text(encoding="utf-8", errors="ignore")
    except Exception:
        return None
    lines = raw.splitlines()
    if not lines or lines[0].strip() != "---":
        return None

    end_idx: Optional[int] = None
    for idx in range(1, min(len(lines), 80)):
        if lines[idx].strip() == "---":
            end_idx = idx
            break
    if end_idx is None:
        return None

    fm_lines = lines[1:end_idx]
    meta: Dict[str, str] = {}
    cur_key: Optional[str] = None
    cur_buf: List[str] = []

    def _flush() -> None:
        nonlocal cur_key, cur_buf
        if cur_key is not None:
            meta[cur_key] = re.sub(r"\s+", " ", " ".join(cur_buf)).strip().strip("\"'")
        cur_key = None
        cur_buf = []

    for ln in fm_lines:
        m = re.match(r"^([A-Za-z0-9_-]+)\s*:\s*(.*)$", ln)
        if m and not ln.startswith((" ", "\t")):
            _flush()
            key = m.group(1).strip().lower()
            val = m.group(2).strip()
            if val in (">", ">-", "|", "|-"):
                cur_key = key
                cur_buf = []
            elif val:
                meta[key] = val.strip("\"'")
            else:
                cur_key = key
                cur_buf = []
        elif cur_key is not None:
            cur_buf.append(ln.strip())
    _flush()

    name = (meta.get("name") or "").strip()
    desc = (meta.get("description") or "").strip()
    if not name or not desc:
        return None

    body = "\n".join(lines[end_idx + 1 :]).strip()
    return {
        "name": name,
        "description": desc,
        "body": body,
        "path": str(skill_path),
    }


def discover_skills(roots: Optional[List[Path]] = None, force_refresh: bool = False) -> List[Dict[str, str]]:
    """Discovers modular SKILL.md packs across roots in priority order (first root wins)."""
    global _SKILL_CACHE
    use_default = roots is None
    if use_default and not force_refresh:
        with _CACHE_LOCK:
            if _SKILL_CACHE is not None:
                return list(_SKILL_CACHE)

    target_roots = list(roots) if roots is not None else _default_skill_roots()
    seen: set[str] = set()
    items: List[Dict[str, str]] = []
    for root in target_roots:
        if not root or not root.exists() or not root.is_dir():
            continue
        try:
            subdirs = sorted((p for p in root.iterdir() if p.is_dir()), key=lambda p: p.name.lower())
        except Exception:
            continue
        for sub in subdirs:
            sf = sub / "SKILL.md"
            if not sf.exists() or not sf.is_file():
                continue
            parsed = _parse_skill_md(sf)
            if not parsed:
                continue
            key = parsed["name"].lower()
            if key in seen:
                continue
            seen.add(key)
            items.append(parsed)

    if use_default:
        with _CACHE_LOCK:
            _SKILL_CACHE = list(items)
    return items


def _tokenize_for_skills(text: str) -> set[str]:
    toks = set()
    for tok in re.findall(r"[a-z0-9]+", (text or "").lower()):
        if tok in _SKILL_STOPWORDS:
            continue
        if len(tok) >= 3 or tok in _SHORT_TECH_TOKENS:
            toks.add(tok)
    return toks


def match_skills_for_prompt(
    prompt: str,
    max_skills: int = 2,
    max_chars: int = 1400,
    roots: Optional[List[Path]] = None,
) -> List[Dict[str, str]]:
    """Selects top matching skills progressively while enforcing a strict character budget."""
    q_toks = _tokenize_for_skills(prompt)
    if not q_toks or max_skills <= 0 or max_chars <= 0:
        return []

    skills = discover_skills(roots=roots)
    scored: List[Tuple[float, Dict[str, str]]] = []
    low_prompt = (prompt or "").lower()

    for sk in skills:
        name_low = sk["name"].lower()
        name_toks = _tokenize_for_skills(name_low.replace("-", " "))
        desc_toks = _tokenize_for_skills(sk["description"])
        body_toks = _tokenize_for_skills(sk.get("body", "")[:600])

        score = 0.0
        if name_low in low_prompt or name_low.replace("-", " ") in low_prompt:
            score += 6.0
        score += 3.0 * len(q_toks & name_toks)
        score += 1.5 * len(q_toks & desc_toks)
        score += 0.4 * len(q_toks & body_toks)

        if score >= 1.5:
            scored.append((score, sk))

    scored.sort(key=lambda pair: (-pair[0], pair[1]["name"]))

    selected: List[Dict[str, str]] = []
    remaining = max_chars
    for _score, sk in scored[:max_skills]:
        if remaining <= 40:
            break
        raw_body = re.sub(r"\n{3,}", "\n\n", sk.get("body", "")).strip()
        excerpt_cap = min(remaining, max(180, max_chars // max(1, max_skills)))
        if len(raw_body) > excerpt_cap:
            excerpt = raw_body[: max(0, excerpt_cap - 3)].rstrip() + "..."
        else:
            excerpt = raw_body
        remaining -= len(excerpt)
        selected.append({
            "name": sk["name"],
            "description": sk["description"],
            "path": sk["path"],
            "excerpt": excerpt,
        })
    return selected


def format_progressive_skill_context(
    prompt: str,
    max_skills: int = 2,
    max_chars: int = 1400,
    roots: Optional[List[Path]] = None,
) -> str:
    """Formats progressive SKILL.md excerpts while guaranteeing final output fits max_chars."""
    hits = match_skills_for_prompt(prompt, max_skills=max_skills, max_chars=max_chars, roots=roots)
    if not hits:
        return ""
    lines = ["[MODULAR SKILL TERPILIH · Progressive Disclosure]:"]
    for h in hits:
        lines.append(f"- {h['name']}: {h['description'][:160]}")
        if h.get("excerpt"):
            lines.append(f"  Panduan: {h['excerpt']}")
    out = "\n".join(lines)
    if len(out) > max_chars:
        out = out[: max(0, max_chars - 3)].rstrip() + "..."
    return out


_ALLOWED_LOCAL_LLM_PORTS = frozenset({11434, 1234, 8000, 8080, 5000, 5001, 4891})
_DEBUG_SECURITY_TUNE_RE = re.compile(
    r"\b(audit|keamanan|security|bug|error|debug|stacktrace|exception|ssrf|refactor|patch)\b",
    flags=re.I,
)
_CREATIVE_TUNE_RE = re.compile(
    r"\b(puisi|cerita|caption|threads|copywriting|humor|pantun|lirik|ide\s+kreatif)\b",
    flags=re.I,
)


def is_allowed_local_llm_url(url: str) -> bool:
    """Allows self-hosted local/LAN LLM servers (Ollama, LM Studio, vLLM) while blocking metadata & non-LLM targets."""
    raw = (url or "").strip()
    if not raw:
        return False
    try:
        parsed = urllib.parse.urlparse(raw)
    except Exception:
        return False
    if parsed.scheme.lower() not in ("http", "https"):
        return False
    if parsed.username or parsed.password:
        return False
    host = (parsed.hostname or "").strip().lower()
    if not host:
        return False
    port = parsed.port
    if port not in _ALLOWED_LOCAL_LLM_PORTS:
        return False
    if host in ("localhost", "::1"):
        return True
    try:
        ip_obj = ipaddress.ip_address(host)
    except ValueError:
        return False
    if ip_obj.is_link_local or ip_obj.is_multicast or ip_obj.is_unspecified:
        return False
    return bool(ip_obj.is_loopback or ip_obj.is_private)


def auto_tune_params(prompt: str, tier: str = "standard") -> Dict[str, Any]:
    """Contextually tunes LLM temperature and token cap (AutoTune pattern) per intent & tier."""
    p = (prompt or "").strip()
    t = (tier or "standard").strip().lower()
    max_tokens = 1400 if t == "frontier" else (950 if t == "standard" else 650)

    if _DEBUG_SECURITY_TUNE_RE.search(p):
        return {"temperature": 0.15, "max_tokens": max_tokens, "profile": "precision_debug"}
    if _CREATIVE_TUNE_RE.search(p):
        return {"temperature": 0.75, "max_tokens": max_tokens, "profile": "creative"}
    if t == "frontier" or _COMPLEX_PROMPT_RE.search(p):
        return {"temperature": 0.25, "max_tokens": max_tokens, "profile": "frontier_analysis"}
    return {"temperature": 0.45, "max_tokens": max_tokens, "profile": "balanced"}


_RACE_OR_COMPARE_PREFIX = re.compile(r"^(?:race|compare)\s*:\s*", flags=re.I)


def score_candidate_response(
    goal: str,
    text: str,
    failed_tools: Optional[List[str]] = None,
    provider: str = "",
) -> float:
    """Composite scorer balancing specificity, anti-slop discipline, failure honesty, and primary reliability."""
    s = (text or "").strip()
    if not s:
        return -1000.0
    score = 0.0
    n = len(s)
    if n < 40:
        score -= 10.0
    elif 45 <= n <= 2200:
        score += 18.0
    else:
        score += 10.0

    # Reward concrete technical evidence (code/commands/numbers/keyword overlap), not blind word padding
    q_toks = _tokenize_for_skills(goal)
    low = s.lower()
    if q_toks:
        hits = sum(1 for tok in q_toks if tok in low)
        score += min(24.0, hits * 6.0)
    if "`" in s or "```" in s:
        score += 10.0
    if "**" in s or re.search(r"(?:^|\n)\s*(?:\d+\.|[-*])\s+", s):
        score += 8.0

    # Primary Gemini reliability anchor when non-stub & free of slop/placeholders
    is_gemini = "gemini" in (provider or "").lower()
    has_placeholder = bool(re.search(r"\b(?:todo|tbd|fixme)\b|//\s*rest of", low))
    if is_gemini and n >= 45 and not has_placeholder:
        score += 20.0

    if has_placeholder:
        score -= 45.0
    if re.search(r"\b(?:penjelasan umum|saran generik|tergantung kebutuhan(?:mu)?)\b", low):
        score -= 20.0
    if n < 60 and re.search(r"\bmaaf\b|\btidak bisa\b", low):
        score -= 20.0

    f_tools = [str(ft).lower() for ft in (failed_tools or []) if ft]
    if f_tools:
        if re.search(r"\b(?:tanpa|tidak\s+ada|bebas(?:\s+dari)?)\s+(?:kendala|masalah|error|gagal)\b", low):
            score -= 100.0
        elif all(ft in low for ft in f_tools) and re.search(r"\b(gagal|kendala|diblokir|error|timeout)\b", low):
            score += 25.0
    return round(score, 2)


async def race_smart_models(
    prompt: str,
    cfg: Optional[AppConfig],
    max_tokens: int = 1100,
    temperature: Optional[float] = None,
    tier: str = "frontier",
    failed_tools: Optional[List[str]] = None,
) -> Dict[str, Any]:
    """Concurrently races active providers (Gemini + OpenAI-compat + Local Ollama) and picks top composite score."""
    if not cfg:
        return {"winner_provider": "", "winner_text": "", "raced_count": 0, "scores": {}}

    from .super_skills import _query_gemini_smart, _query_ollama_smart, _query_openai_compat_smart

    tuned = auto_tune_params(prompt, tier=tier)
    eff_temp = float(tuned["temperature"] if temperature is None else temperature)
    eff_tokens = int(max_tokens or tuned["max_tokens"])

    tasks: List[Tuple[str, Awaitable[Optional[str]]]] = []
    if collect_gemini_keys(cfg):
        tasks.append((
            "gemini",
            _query_gemini_smart(prompt, cfg, select_gemini_models_for_tier(tier), eff_tokens, eff_temp, tier),
        ))
    o_base = (cfg.openai_compat_base_url or "").strip()
    if (cfg.openai_compat_key or "").strip() or is_allowed_local_llm_url(o_base):
        tasks.append((
            "openai_compat",
            _query_openai_compat_smart(prompt, cfg, eff_tokens, eff_temp, tier),
        ))
    if is_allowed_local_llm_url(cfg.ollama_url) and (cfg.ollama_model or "").strip():
        tasks.append((
            "ollama",
            _query_ollama_smart(prompt, cfg, eff_tokens, eff_temp, tier),
        ))

    if not tasks:
        return {"winner_provider": "", "winner_text": "", "raced_count": 0, "scores": {}}

    results = await asyncio.gather(*(coro for _, coro in tasks), return_exceptions=True)
    candidates: List[Tuple[str, str, float]] = []
    scores: Dict[str, float] = {}
    for (prov, _coro), res in zip(tasks, results):
        if isinstance(res, str) and res.strip():
            sc = score_candidate_response(prompt, res.strip(), failed_tools=failed_tools, provider=prov)
            scores[prov] = sc
            candidates.append((prov, res.strip(), sc))

    if not candidates:
        return {"winner_provider": "", "winner_text": "", "raced_count": 0, "scores": {}}

    candidates.sort(key=lambda item: -item[2])
    win_prov, win_text, _win_sc = candidates[0]
    return {
        "winner_provider": win_prov,
        "winner_text": win_text,
        "raced_count": len(candidates),
        "scores": scores,
    }


def select_gemini_models_for_tier(tier: str) -> Tuple[str, ...]:
    """Returns Gemini model priority tuple for eco/standard/frontier without mutating GEMINI_MODELS."""
    t = (tier or "standard").strip().lower()
    if t == "eco":
        return GEMINI_MODELS[:3]
    if t == "frontier":
        ordered: List[str] = []
        for idx in (1, 2, 0, 3):
            if idx < len(GEMINI_MODELS) and GEMINI_MODELS[idx] not in ordered:
                ordered.append(GEMINI_MODELS[idx])
        return tuple(ordered) if ordered else GEMINI_MODELS
    return GEMINI_MODELS[:3]


def select_model_tier(prompt: str, skill_name: str = "", mode: str = "auto") -> Dict[str, Any]:
    """Routes request to eco, standard, or frontier model tier based on complexity & active skill."""
    sk = (skill_name or "").strip().upper()
    m = (mode or "auto").strip().lower()
    p = (prompt or "").strip()

    use_council = m in ("godmode", "council")
    is_complex = bool(_COMPLEX_PROMPT_RE.search(p)) or len(p) >= 220

    if use_council or m == "super" or sk in _FRONTIER_SKILLS or (is_complex and sk != "CASUAL_BANTER"):
        tier = "frontier"
        max_tokens = 1400
        openrouter_models = (
            OPENROUTER_FALLBACKS[1] if len(OPENROUTER_FALLBACKS) > 1 else OPENROUTER_FALLBACKS[0],
            OPENROUTER_FALLBACKS[2] if len(OPENROUTER_FALLBACKS) > 2 else OPENROUTER_FALLBACKS[0],
            OPENROUTER_FALLBACKS[0],
        )
    elif m == "eco" or sk == "CASUAL_BANTER":
        tier = "eco"
        max_tokens = 650
        openrouter_models = OPENROUTER_FALLBACKS
    elif sk in _STANDARD_SKILLS or p:
        tier = "standard"
        max_tokens = 950
        openrouter_models = OPENROUTER_FALLBACKS
    else:
        tier = "eco"
        max_tokens = 650
        openrouter_models = OPENROUTER_FALLBACKS

    return {
        "tier": tier,
        "gemini_models": select_gemini_models_for_tier(tier),
        "openrouter_models": openrouter_models,
        "max_tokens": max_tokens,
        "use_council": use_council,
    }


def _extract_json_dict(raw: str) -> Optional[Dict[str, Any]]:
    s = (raw or "").strip()
    if not s:
        return None
    s = re.sub(r"^```(?:json)?\s*|\s*```$", "", s, flags=re.I | re.S).strip()
    candidates = [s]
    m = re.search(r"\{.*\}", s, flags=re.S)
    if m:
        candidates.append(m.group(0))
    for cand in candidates:
        try:
            obj = json.loads(cand)
            if isinstance(obj, dict):
                return obj
        except Exception:
            continue
    return None


def _fallback_godmode_plan(goal: str) -> Dict[str, Any]:
    from .intent_router import plan_local

    stripped_goal = re.sub(r"^(?:godmode|council|swarm):\s*", "", (goal or "").strip(), flags=re.I).strip()
    low = stripped_goal.lower()
    local_steps = plan_local(stripped_goal)
    parallel_reads: List[Dict[str, str]] = []
    actions: List[Dict[str, str]] = []

    for st in local_steps:
        t = str(st.get("tool") or "chat").strip()
        a = str(st.get("arg") or "").strip()
        if t in ("godmode", "chat"):
            continue
        if t in _SAFE_PARALLEL_READ_TOOLS:
            parallel_reads.append({"tool": t, "arg": a})
        else:
            actions.append({"tool": t, "arg": a})

    if not parallel_reads and not actions:
        if any(k in low for k in ("status", "laptop", "performa", "cpu", "ram", "baterai", "sistem")):
            parallel_reads.extend([
                {"tool": "status", "arg": ""},
                {"tool": "battery_status", "arg": ""},
                {"tool": "wifi_status", "arg": ""},
            ])
        if any(k in low for k in ("riset", "berita", "cari tahu", "bandingkan", "fakta", "terbaru")):
            parallel_reads.append({"tool": "web_research", "arg": stripped_goal})

    return {
        "parallel_reads": parallel_reads[:5],
        "actions": actions[:5],
        "needs_council": True,
    }


async def _plan_godmode_tasks(
    goal: str,
    skill_ctx: str,
    adaptive_ctx: str,
    cfg: AppConfig,
) -> Dict[str, Any]:
    from .super_skills import ask_smart_llm

    has_llm = bool(collect_gemini_keys(cfg) or (cfg.openai_compat_key or "").strip())
    if not has_llm:
        return _fallback_godmode_plan(goal)

    read_list = ", ".join(sorted(_SAFE_PARALLEL_READ_TOOLS))
    prompt = (
        "Kamu adalah Arsitek Orkestrasi GODMODE untuk GEANZ Windows Assistant.\n"
        "Pecah tugas user menjadi JSON plan terstruktur agar pengumpulan data berjalan paralel dan aksi aman berurutan.\n"
        f"TUJUAN USER: {goal}\n\n"
        + (f"{skill_ctx}\n\n" if skill_ctx else "")
        + (f"MEMORI & PELAJARAN KEGAGALAN:\n{adaptive_ctx}\n\n" if adaptive_ctx else "")
        + "ATURAN:\n"
        f"1) 'parallel_reads': maksimal 4 langkah READ-ONLY independen hanya dari tool aman berikut: {read_list}.\n"
        "2) 'actions': maksimal 4 langkah aksi berurutan (open, close, type_text, create_rich_document, file_operation, power_system_control, agent_loop, browser_task, dll). Kosongkan jika tugas murni analisis/riset.\n"
        "3) 'needs_council': true jika perlu sintesis/kritik mendalam untuk jawaban akhir.\n"
        'Balas HANYA 1 JSON valid: {"parallel_reads":[{"tool":"...","arg":"..."}],"actions":[{"tool":"...","arg":"..."}],"needs_council":true}'
    )
    txt = await ask_smart_llm(prompt, cfg, max_tokens=700, temperature=0.1, tier="frontier")
    parsed = _extract_json_dict(txt or "")
    if not parsed:
        return _fallback_godmode_plan(goal)
    return {
        "parallel_reads": parsed.get("parallel_reads") if isinstance(parsed.get("parallel_reads"), list) else [],
        "actions": parsed.get("actions") if isinstance(parsed.get("actions"), list) else [],
        "needs_council": bool(parsed.get("needs_council", True)),
    }


def _append_failure_gate_if_needed(text: str, failed_tools: List[str]) -> str:
    """Preserves failure honesty even when an LLM/Critic smooths over or omits failed step names."""
    if not failed_tools:
        return text
    low = (text or "").lower()
    denied_failures = bool(
        re.search(r"\b(?:tanpa|tidak\s+ada|bebas(?:\s+dari)?)\s+(?:kendala|masalah|error|gagal)\b", low)
    )
    mentions_all_tools = all(str(ft).lower() in low for ft in failed_tools)
    has_failure_word = bool(
        re.search(r"\b(gagal|kendala|diblokir|timeout|error|tidak\s+(?:ditemukan|berhasil|bisa)|belum\s+tuntas)\b", low)
    )
    if denied_failures or not (mentions_all_tools and has_failure_word):
        return (
            text
            + "\n\n**Status Verifikasi (Godmode Gate):** "
            + f"{len(failed_tools)} langkah gagal ({', '.join(failed_tools)}); "
            + "jangan anggap selesai penuh sebelum kendala ini ditangani."
        )
    return text


async def _synthesize_godmode_result(
    goal: str,
    plan_obj: Dict[str, Any],
    evidence: List[Dict[str, Any]],
    cfg: AppConfig,
) -> Optional[str]:
    from .super_skills import ask_smart_llm

    has_llm = bool(collect_gemini_keys(cfg) or (cfg.openai_compat_key or "").strip())
    if not has_llm:
        return None

    ev_lines = [
        f"- [{e['phase']}:{e['tool']}] ({'GAGAL' if e['failed'] else 'OK'}): {e['output'][:650]}"
        for e in evidence
    ]
    failed_count = sum(1 for e in evidence if e["failed"])
    draft_prompt = (
        "Kamu adalah GEANZ Godmode Synthesizer & Verifier.\n"
        f"TUJUAN USER: {goal}\n"
        f"RINGKASAN BUKTI NYATA ({len(evidence)} langkah, {failed_count} gagal):\n"
        + ("\n".join(ev_lines) if ev_lines else "(tidak ada tool eksternal yang perlu dijalankan)")
        + "\n\nATURAN WAJIB:\n"
        "- Jawab dalam Bahasa Indonesia yang jelas, tajam, dan jujur berdasarkan bukti di atas.\n"
        "- DILARANG mengklaim sukses untuk langkah yang berstatus GAGAL; sebutkan kendalanya apa adanya.\n"
        "- Jika tidak ada tool dijalankan, berikan analisis mendalam yang terstruktur dan langsung bisa dipakai."
    )
    has_multi_provider = bool(collect_gemini_keys(cfg) and ((cfg.openai_compat_key or "").strip() or is_allowed_local_llm_url(cfg.ollama_url)))
    tuned = auto_tune_params(goal, tier="frontier")
    draft_provider = "gemini" if has_multi_provider else "auto"
    draft = await ask_smart_llm(
        draft_prompt,
        cfg,
        max_tokens=tuned["max_tokens"],
        temperature=tuned["temperature"],
        tier="frontier",
        prefer_provider=draft_provider,
    )
    if not draft:
        return None

    failed_tools = [e["tool"] for e in evidence if e["failed"]]
    if plan_obj.get("needs_council") and (has_multi_provider or len(collect_gemini_keys(cfg)) >= 2):
        critic_prompt = (
            "Kamu adalah Godmode Critic. Audit draf jawaban berikut terhadap bukti nyata.\n"
            f"TUJUAN: {goal}\n"
            f"BUKTI:\n" + ("\n".join(ev_lines) if ev_lines else "(tanpa tool)") + "\n\n"
            f"DRAF:\n{draft}\n\n"
            "Perbaiki jika ada klaim tak berdasar, langkah gagal yang tertutupi, atau celah penting. "
            "Jika sudah solid, kembalikan versi final yang paling rapi dan ringkas tanpa komentar meta."
        )
        critic_provider = "openai_compat" if has_multi_provider else "auto"
        critiqued = await ask_smart_llm(
            critic_prompt,
            cfg,
            max_tokens=1100,
            temperature=0.15,
            tier="frontier",
            prefer_provider=critic_provider,
        )
        if critiqued and len(critiqued.strip()) >= 20:
            return _append_failure_gate_if_needed(critiqued.strip(), failed_tools)
    return _append_failure_gate_if_needed(draft.strip(), failed_tools)


def _gather_godmode_context(goal: str) -> str:
    """Collects adaptive memory, user profile facts, and semantic hits safely on worker thread."""
    parts: List[str] = []
    try:
        facts = list_profile_facts(limit=8)
        if facts:
            f_txt = ", ".join(
                f"{f.get('key') or f.get('fact_key')}={f.get('value') or f.get('fact_value')}"
                for f in facts
                if (f.get("value") or f.get("fact_value"))
            )
            if f_txt:
                parts.append(f"Profil user: {f_txt}")
    except Exception:
        pass
    try:
        adaptive = build_adaptive_context(goal)
        if adaptive:
            parts.append(adaptive)
    except Exception:
        pass
    try:
        from .semantic_memory import semantic_recall_context

        sem_ctx = semantic_recall_context(goal, limit=3)
        if sem_ctx:
            parts.append(sem_ctx)
    except Exception:
        pass
    return "\n".join(parts)


async def run_godmode_orchestrator(
    goal: str,
    cfg: AppConfig,
    attachments: List[str],
    step_executor: StepExecutor,
    mode: str = "godmode",
) -> str:
    """Executes Planner -> Parallel Safe Reads -> Sequential Actions -> Verification Gate -> Critic Synthesis."""
    clean_goal = (goal or "").strip()
    if not clean_goal:
        return "Masukkan tugas yang ingin dijalankan oleh Godmode."

    started_at = time.monotonic()

    try:
        ACTIVITY_BUS.emit(
            phase="thinking",
            title="Godmode: Merancang Orkestrasi",
            detail=clean_goal[:140],
            kind="step",
            active_tool="godmode",
        )
    except Exception:
        pass

    skill_ctx = format_progressive_skill_context(clean_goal, max_skills=2, max_chars=1200)
    adaptive_ctx = await asyncio.to_thread(_gather_godmode_context, clean_goal)
    plan_obj = await _plan_godmode_tasks(clean_goal, skill_ctx, adaptive_ctx, cfg)

    evidence: List[Dict[str, Any]] = []

    raw_reads = [
        st for st in (plan_obj.get("parallel_reads") or [])
        if isinstance(st, dict) and str(st.get("tool") or "").strip() in _SAFE_PARALLEL_READ_TOOLS
    ][:5]

    if raw_reads:
        try:
            ACTIVITY_BUS.emit(
                phase="executing",
                title=f"Godmode: {len(raw_reads)} Riset Paralel",
                detail=", ".join(str(r.get("tool", "")) for r in raw_reads)[:140],
                kind="step",
                active_tool="godmode",
            )
        except Exception:
            pass

        async def _run_read(st: Dict[str, Any]) -> Tuple[Dict[str, Any], List[str]]:
            t = str(st.get("tool") or "").strip()
            a = str(st.get("arg") or "").strip()
            local_atts: List[str] = []
            try:
                out = await asyncio.wait_for(step_executor({"tool": t, "arg": a}, cfg, local_atts), timeout=35.0)
            except asyncio.TimeoutError:
                out = f"Timeout 35s saat membaca {t}."
            except Exception as exc:
                out = f"Error {t}: {exc}"
            out_s = str(out or "").strip()
            return {"phase": "read", "tool": t, "arg": a, "output": out_s, "failed": is_failure_result(out_s)}, local_atts

        read_pairs = await asyncio.gather(*(_run_read(r) for r in raw_reads))
        for res_item, local_atts in read_pairs:
            evidence.append(res_item)
            for att in local_atts:
                if att and att not in attachments:
                    attachments.append(att)

    from .intent_router import sanitize_plan_steps

    sanitized_actions = sanitize_plan_steps(plan_obj.get("actions") or [])
    raw_actions = [
        st for st in sanitized_actions
        if str(st.get("tool") or "").strip() not in ("", "chat", "godmode")
    ][:5]

    last_open_failed = False
    for idx, st in enumerate(raw_actions, start=1):
        t = str(st.get("tool") or "").strip()
        a = str(st.get("arg") or "").strip()

        if not _is_high_impact_requested(t, clean_goal):
            msg_blk = f"Aksi '{t}' ditolak demi keamanan karena tidak diminta eksplisit oleh user."
            evidence.append({"phase": "action", "tool": t, "arg": a, "output": msg_blk, "failed": True})
            continue

        if last_open_failed and (t in _UI_DEPENDENT_TOOLS or "{{PREV}}" in a):
            msg_halt = f"Aksi '{t}' dihentikan otomatis karena langkah buka/fokus aplikasi sebelumnya gagal."
            evidence.append({"phase": "action", "tool": t, "arg": a, "output": msg_halt, "failed": True})
            continue

        if "{{PREV}}" in a and evidence:
            last_ok = next((e["output"] for e in reversed(evidence) if not e["failed"] and e["output"]), evidence[-1]["output"])
            a = a.replace("{{PREV}}", last_ok[:3500])

        try:
            ACTIVITY_BUS.emit(
                phase="executing",
                title=f"Godmode Aksi #{idx}/{len(raw_actions)}: {t}",
                detail=a[:140],
                kind="step",
                active_tool=t,
            )
        except Exception:
            pass

        try:
            out = await asyncio.wait_for(step_executor({"tool": t, "arg": a}, cfg, attachments), timeout=45.0)
        except asyncio.TimeoutError:
            out = f"Timeout 45s saat menjalankan {t}."
        except Exception as exc:
            out = f"Error {t}: {exc}"
        out_s = str(out or "").strip()
        step_failed = is_failure_result(out_s)
        if step_failed:
            try:
                await asyncio.to_thread(
                    record_failure_lesson,
                    clean_goal[:120],
                    t,
                    out_s[:180],
                    _derive_avoidance_hint(t, out_s),
                )
            except Exception:
                pass
        if t in _OPEN_OR_FOCUS_TOOLS:
            last_open_failed = step_failed
        else:
            last_open_failed = False
        evidence.append({"phase": "action", "tool": t, "arg": a, "output": out_s, "failed": step_failed})

    if not evidence:
        if _RACE_OR_COMPARE_PREFIX.match(clean_goal):
            race_prompt = _RACE_OR_COMPARE_PREFIX.sub("", clean_goal).strip() or clean_goal
            ctx_prefix = f"{adaptive_ctx}\n\nPertanyaan: {race_prompt}" if adaptive_ctx else race_prompt
            race_res = await race_smart_models(ctx_prefix, cfg, max_tokens=1400, tier="frontier")
            if race_res.get("raced_count", 0) >= 2 and race_res.get("winner_text"):
                record_godmode_run(
                    "frontier",
                    0,
                    0,
                    0,
                    int((time.monotonic() - started_at) * 1000),
                    False,
                    raced=True,
                    winner_provider=race_res.get("winner_provider", ""),
                )
                return race_res["winner_text"]

        from .llm_gateway import generate_chat_reply

        out_chat = await generate_chat_reply(clean_goal, cfg, mode=(mode if mode in ("godmode", "council") else "godmode"))
        record_godmode_run("frontier", 0, 0, 0, int((time.monotonic() - started_at) * 1000), False)
        return out_chat

    synthesized = await _synthesize_godmode_result(clean_goal, plan_obj, evidence, cfg)
    elapsed_ms = int((time.monotonic() - started_at) * 1000)
    failed_n = sum(1 for e in evidence if e["failed"])
    actions_n = sum(1 for e in evidence if e["phase"] == "action")
    critic_ran = bool(
        synthesized
        and plan_obj.get("needs_council")
        and (bool(collect_gemini_keys(cfg) and (cfg.openai_compat_key or "").strip()) or len(collect_gemini_keys(cfg)) >= 2)
    )

    if synthesized:
        record_godmode_run("frontier", len(raw_reads), actions_n, failed_n, elapsed_ms, critic_ran)
        return synthesized

    lines = [
        f"{i + 1}. [{'GAGAL' if e['failed'] else 'OK'} · {e['tool']}] {e['output']}"
        for i, e in enumerate(evidence)
    ]
    header = (
        f"Godmode selesai dengan {failed_n} kendala terverifikasi:"
        if failed_n
        else f"Godmode selesai terverifikasi ({len(evidence)} langkah):"
    )
    record_godmode_run("frontier", len(raw_reads), actions_n, failed_n, elapsed_ms, False)
    return header + "\n" + "\n".join(lines)


def get_godmode_status() -> Dict[str, Any]:
    """Returns read-only Godmode metadata (loaded SKILL.md packs, tiers, safe parallel tools, metrics)."""
    skills = discover_skills()
    with _METRICS_LOCK:
        runs = int(_GODMODE_METRICS["runs"])
        avg_latency_ms = int(_GODMODE_METRICS["total_latency_ms"] / runs) if runs else 0
        metrics_snap = {
            "runs": runs,
            "failed_steps_total": int(_GODMODE_METRICS["failed_steps_total"]),
            "critic_runs": int(_GODMODE_METRICS["critic_runs"]),
            "race_runs": int(_GODMODE_METRICS["race_runs"]),
            "avg_latency_ms": avg_latency_ms,
            "tier_counts": dict(_GODMODE_METRICS["tier_counts"]),
            "race_wins": dict(_GODMODE_METRICS["race_wins"]),
            "recent": list(_GODMODE_METRICS["recent"]),
        }
    return {
        "ok": True,
        "orchestrator": "ready",
        "skills_count": len(skills),
        "skills": [{"name": s["name"], "description": s["description"][:140]} for s in skills[:30]],
        "tiers": ["eco", "standard", "frontier"],
        "parallel_read_tools": sorted(_SAFE_PARALLEL_READ_TOOLS),
        "metrics": metrics_snap,
    }
