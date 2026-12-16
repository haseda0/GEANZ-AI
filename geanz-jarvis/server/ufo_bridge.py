from __future__ import annotations

import asyncio
import json
import os
import re
import subprocess
import threading
import time
from collections import deque
from datetime import datetime
from pathlib import Path
from typing import Any, Dict, List, Optional
from uuid import uuid4

from .config import DATA_DIR, AppConfig

CONFIG_FILE = DATA_DIR / "config.json"

GEMINI_MODELS: tuple[str, ...] = (
    "gemini-3.5-flash-lite",
    "gemini-3-flash-preview",
    "gemini-3.5-flash",
    "gemini-flash-lite-latest",
)

_KEY_COOLDOWN_UNTIL: Dict[str, float] = {}


def gemini_gen_config(model: str, **base_cfg: Any) -> Dict[str, Any]:
    """Builds Gemini generationConfig and disables thinking budget on 3-flash / 3.1 models for low latency."""
    out = dict(base_cfg)
    low = (model or "").lower()
    if "3.1" in low or "3-flash" in low:
        out["thinkingConfig"] = {"thinkingBudget": 0}
    return out


def collect_gemini_keys(cfg_or_key: Any, extra_keys: Optional[List[str]] = None) -> List[str]:
    """Collects primary and backup Gemini API keys cleanly without duplicates."""
    raw_items: List[str] = []
    if isinstance(cfg_or_key, str):
        raw_items.append(cfg_or_key)
    elif cfg_or_key is not None:
        raw_items.append(str(getattr(cfg_or_key, "gemini_api_key", "") or ""))
        bks = getattr(cfg_or_key, "gemini_backup_keys", None) or []
        if isinstance(bks, list):
            raw_items.extend(str(x or "") for x in bks)
    if extra_keys:
        raw_items.extend(str(x or "") for x in extra_keys)

    seen = set()
    out: List[str] = []
    for item in raw_items:
        for part in re.split(r"[\s,;]+", item.strip()):
            k = part.strip()
            if k and k not in seen:
                seen.add(k)
                out.append(k)
    return out


async def post_gemini_with_rotation(
    cfg_or_key: Any,
    models: tuple[str, ...],
    payload_builder: Any,
    timeout_sec: float = 12.0,
) -> tuple[Optional[Dict[str, Any]], str, str]:
    """Calls Gemini generateContent with per-key 429/401 rotation; returns (json, model, key_or_err_kind)."""
    import httpx

    keys = collect_gemini_keys(cfg_or_key)
    if not keys:
        return None, "", "no_key"

    now = time.time()
    active_keys = [k for k in keys if now >= _KEY_COOLDOWN_UNTIL.get(k, 0.0)]
    if not active_keys:
        return None, "", "rate_limit"

    net_fails = 0
    last_kind = "error"
    async with httpx.AsyncClient(timeout=timeout_sec) as client:
        for key in active_keys:
            key_blocked = False
            for model in models:
                endpoint = f"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"
                payload = payload_builder(model) if callable(payload_builder) else payload_builder
                try:
                    r = await client.post(
                        endpoint,
                        headers={"x-goog-api-key": key},
                        json=payload,
                    )
                    if r.status_code in (401, 403, 429):
                        _KEY_COOLDOWN_UNTIL[key] = time.time() + (12.0 if r.status_code == 429 else 180.0)
                        last_kind = "rate_limit" if r.status_code == 429 else "auth"
                        key_blocked = True
                        break
                    r.raise_for_status()
                    return r.json(), model, key
                except httpx.HTTPStatusError as exc:
                    code = exc.response.status_code
                    if code in (401, 403, 429):
                        _KEY_COOLDOWN_UNTIL[key] = time.time() + (12.0 if code == 429 else 180.0)
                        last_kind = "rate_limit" if code == 429 else "auth"
                        key_blocked = True
                        break
                    continue
                except (httpx.ConnectError, httpx.TimeoutException, OSError):
                    net_fails += 1
                    last_kind = "network"
                    if net_fails >= 2:
                        return None, "", "network"
                except Exception:
                    continue
            if key_blocked:
                continue
    return None, "", last_kind

OPENROUTER_FALLBACKS: tuple[str, ...] = (
    "nvidia/nemotron-3.5-lightning:free",
    "nvidia/nemotron-3.5-super-vl:free",
    "openrouter/free",
)


def extract_gemini_text(payload: Dict[str, Any]) -> str:
    """Safely concatenates all non-thought text parts from a Gemini generateContent response."""
    cands = payload.get("candidates") or []
    if not cands:
        return ""
    parts = ((cands[0].get("content") or {}).get("parts")) or []
    return "".join(str(p.get("text") or "") for p in parts if isinstance(p, dict) and not p.get("thought")).strip()

_ANSI_RE = re.compile(r"\x1b\[[0-9;]*[A-Za-z]")


def strip_ansi(text: str) -> str:
    return _ANSI_RE.sub("", text or "")


def _utcnow_iso() -> str:
    return datetime.now().isoformat(timespec="seconds")


class ActivityBus:
    """Thread-safe activity state and real-time event dispatcher for Cockpit & Desktop HUD."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._seq: int = 0
        self._latest_command_seq: int = 0
        self._state: Dict[str, Any] = {
            "phase": "idle",
            "mode": "auto",
            "active_tool": "",
            "last_command": "",
            "last_reply": "",
            "has_voice": False,
            "voice_file": "",
            "voice_seq": 0,
            "updated_at": _utcnow_iso(),
            "active_ufo_job": None,
        }
        self._events: deque[Dict[str, Any]] = deque(maxlen=60)
        self._jobs: Dict[str, Dict[str, Any]] = {}
        self._procs: Dict[str, subprocess.Popen[str]] = {}
        self._subs: set[tuple[asyncio.AbstractEventLoop, asyncio.Queue[Dict[str, Any]]]] = set()

    def set_mode(self, mode: str) -> None:
        norm = mode if mode in ("auto", "jarvis", "ufo", "godmode") else "auto"
        with self._lock:
            self._state["mode"] = norm
            self._state["updated_at"] = _utcnow_iso()
            self._seq += 1
            payload = {"seq": self._seq, "kind": "mode", "mode": norm, "ts": self._state["updated_at"]}
            self._events.append(payload)
        self._broadcast(payload)

    def emit(
        self,
        phase: Optional[str] = None,
        title: str = "",
        detail: str = "",
        kind: str = "state",
        **fields: Any,
    ) -> int:
        with self._lock:
            self._seq += 1
            now = _utcnow_iso()
            if phase is not None:
                self._state["phase"] = phase
            for k, v in fields.items():
                if k in self._state:
                    self._state[k] = v
            if fields.get("has_voice"):
                self._state["voice_seq"] = int(self._state.get("voice_seq", 0)) + 1
            self._state["updated_at"] = now
            ev = {
                "seq": self._seq,
                "ts": now,
                "kind": kind,
                "phase": self._state["phase"],
                "mode": self._state["mode"],
                "title": title,
                "detail": detail,
                "active_tool": self._state["active_tool"],
                "last_command": self._state["last_command"],
                "last_reply": self._state["last_reply"],
                "has_voice": bool(self._state.get("has_voice", False)),
                "voice_file": str(self._state.get("voice_file") or ""),
                "voice_seq": self._state["voice_seq"],
            }
            if kind == "command":
                self._latest_command_seq = self._seq
            self._events.append(ev)
        self._broadcast(ev)
        return self._seq

    def latest_command_seq(self) -> int:
        with self._lock:
            return int(self._latest_command_seq)

    def register_job(self, job_id: str, task_id: str, request: str, log_dir: Path) -> Dict[str, Any]:
        job = {
            "job_id": job_id,
            "task_id": task_id,
            "request": request,
            "status": "running",
            "log_dir": str(log_dir),
            "steps": [],
            "current_step": "Memulai agen visual UFO³...",
            "reason": "",
            "screenshot_name": "",
            "started_at": _utcnow_iso(),
            "finished_at": "",
            "elapsed_sec": 0.0,
        }
        with self._lock:
            if len(self._jobs) >= 45:
                finished = [
                    k for k, j in self._jobs.items()
                    if j.get("status") in ("completed", "failed", "cancelled") and k != self._state.get("active_ufo_job")
                ]
                for k in finished[: max(1, len(self._jobs) - 30)]:
                    self._jobs.pop(k, None)
                    self._procs.pop(k, None)
            self._jobs[job_id] = job
            self._state["active_ufo_job"] = job_id
        self.emit(
            phase="ufo_running",
            title="UFO³ Dimulai",
            detail=request[:140],
            kind="ufo",
            active_tool="ufo3",
        )
        return dict(job)

    def attach_proc(self, job_id: str, proc: subprocess.Popen[str]) -> None:
        with self._lock:
            self._procs[job_id] = proc

    def update_job(self, job_id: str, **updates: Any) -> Optional[Dict[str, Any]]:
        step_msg = updates.pop("_step_msg", None)
        with self._lock:
            job = self._jobs.get(job_id)
            if not job:
                return None
            for k, v in updates.items():
                job[k] = v
            if step_msg:
                job["steps"].append(step_msg)
                if len(job["steps"]) > 30:
                    job["steps"] = job["steps"][-30:]
                job["current_step"] = step_msg.get("summary", job["current_step"])
            if job["status"] in ("completed", "failed", "cancelled"):
                if self._state.get("active_ufo_job") == job_id:
                    self._state["active_ufo_job"] = None
            snap = dict(job)
            snap["steps"] = list(job["steps"])
        self.emit(
            phase="ufo_running" if snap["status"] == "running" else "idle",
            title=f"UFO³ {snap['status']}",
            detail=snap.get("current_step", "")[:160],
            kind="ufo_step",
            active_tool="ufo3" if snap["status"] == "running" else "",
        )
        return snap

    def cancel_job(self, job_id: Optional[str] = None) -> tuple[bool, str]:
        with self._lock:
            target = job_id or self._state.get("active_ufo_job")
            if not target:
                running = [jid for jid, j in self._jobs.items() if j.get("status") == "running"]
                target = running[-1] if running else None
            proc = self._procs.get(target) if target else None
            job = self._jobs.get(target) if target else None
        if not target or not job:
            return False, "Tidak ada tugas UFO³ yang sedang berjalan."
        if proc and proc.poll() is None:
            try:
                proc.terminate()
                proc.wait(timeout=3)
            except Exception:
                try:
                    proc.kill()
                except Exception:
                    pass
        self.update_job(
            target,
            status="cancelled",
            finished_at=_utcnow_iso(),
            reason="Tugas UFO³ dihentikan oleh pengguna.",
            current_step="Dihentikan oleh pengguna.",
        )
        return True, f"Tugas UFO³ ({target}) berhasil dihentikan."

    def get_job(self, job_id: str) -> Optional[Dict[str, Any]]:
        with self._lock:
            j = self._jobs.get(job_id)
            if not j:
                return None
            out = dict(j)
            out["steps"] = list(j["steps"])
            return out

    def snapshot(self) -> Dict[str, Any]:
        with self._lock:
            active_id = self._state.get("active_ufo_job")
            active_job = None
            if active_id and active_id in self._jobs:
                active_job = dict(self._jobs[active_id])
                active_job["steps"] = list(active_job["steps"])
            recent_jobs = []
            for jid in list(self._jobs.keys())[-5:]:
                jd = dict(self._jobs[jid])
                jd["steps"] = list(jd["steps"])
                recent_jobs.append(jd)
            return {
                "seq": self._seq,
                **self._state,
                "active_job": active_job,
                "recent_jobs": list(reversed(recent_jobs)),
                "events": list(self._events)[-25:],
            }

    def subscribe(self, loop: asyncio.AbstractEventLoop) -> asyncio.Queue[Dict[str, Any]]:
        q: asyncio.Queue[Dict[str, Any]] = asyncio.Queue(maxsize=64)
        with self._lock:
            self._subs.add((loop, q))
        return q

    def unsubscribe(self, loop: asyncio.AbstractEventLoop, q: asyncio.Queue[Dict[str, Any]]) -> None:
        with self._lock:
            self._subs.discard((loop, q))

    def _broadcast(self, event: Dict[str, Any]) -> None:
        with self._lock:
            subs = list(self._subs)
        for loop, q in subs:
            try:
                loop.call_soon_threadsafe(self._safe_put, q, event)
            except Exception:
                pass

    @staticmethod
    def _safe_put(q: asyncio.Queue[Dict[str, Any]], event: Dict[str, Any]) -> None:
        if q.full():
            try:
                q.get_nowait()
            except Exception:
                pass
        try:
            q.put_nowait(event)
        except Exception:
            pass


ACTIVITY_BUS = ActivityBus()


def check_ufo3_ready(cfg: AppConfig) -> Dict[str, Any]:
    ufo_root = Path(cfg.ufo3_dir)
    py = ufo_root / ".venv" / "Scripts" / "python.exe"
    ufo_pkg = ufo_root / "ufo"
    agents_yaml = ufo_root / "config" / "ufo" / "agents.yaml"
    return {
        "installed": ufo_root.exists() and py.exists() and ufo_pkg.exists(),
        "ufo3_dir": str(ufo_root),
        "python_exe": str(py),
        "agents_yaml_exists": agents_yaml.exists(),
    }


def sync_ufo_api_keys(cfg: AppConfig) -> Dict[str, Any]:
    """Syncs working GEANZ AI Gemini & OpenRouter API keys into UFO³ YAML configs safely via stdin."""
    st = check_ufo3_ready(cfg)
    if not st["installed"]:
        return {"ok": False, "detail": "UFO³ environment tidak ditemukan."}

    roots = [str(Path(cfg.ufo3_dir))]
    alt_root = Path.home() / "Downloads" / "GEANZUFO3" / "UFO-main"
    if alt_root.exists() and str(alt_root) not in roots:
        roots.append(str(alt_root))

    script = (
        "import json, sys\n"
        "from pathlib import Path\n"
        "import yaml\n"
        "payload = json.loads(sys.stdin.read())\n"
        "jcfg = json.loads(Path(payload['config_file']).read_text(encoding='utf-8'))\n"
        "gkey = (jcfg.get('gemini_api_key') or '').strip()\n"
        "okey = (jcfg.get('openai_compat_key') or '').strip()\n"
        "if not gkey and not okey:\n"
        "    print('NO_KEYS'); sys.exit(0)\n"
        "updated = []\n"
        "for rstr in payload['roots']:\n"
        "    r = Path(rstr)\n"
        "    up = r / 'config' / 'ufo' / 'agents.yaml'\n"
        "    if up.exists():\n"
        "        data = yaml.safe_load(up.read_text(encoding='utf-8')) or {}\n"
        "        for sec in ('HOST_AGENT', 'APP_AGENT', 'EVALUATION_AGENT', 'OPERATOR'):\n"
        "            if isinstance(data.get(sec), dict) and gkey:\n"
        "                data[sec]['VISUAL_MODE'] = True\n"
        "                data[sec]['REASONING_MODEL'] = False\n"
        "                data[sec]['API_TYPE'] = 'openai'\n"
        "                data[sec]['API_BASE'] = 'https://generativelanguage.googleapis.com/v1beta/openai'\n"
        "                data[sec]['API_KEY'] = gkey\n"
        "                data[sec]['API_MODEL'] = 'gemini-3.5-flash-lite'\n"
        "        if isinstance(data.get('BACKUP_AGENT'), dict) and okey:\n"
        "            data['BACKUP_AGENT']['VISUAL_MODE'] = True\n"
        "            data['BACKUP_AGENT']['REASONING_MODEL'] = False\n"
        "            data['BACKUP_AGENT']['API_TYPE'] = 'openai'\n"
        "            data['BACKUP_AGENT']['API_BASE'] = 'https://openrouter.ai/api/v1'\n"
        "            data['BACKUP_AGENT']['API_KEY'] = okey\n"
        "            data['BACKUP_AGENT']['API_MODEL'] = 'nvidia/nemotron-3.5-super-vl:free'\n"
        "        up.write_text(yaml.safe_dump(data, sort_keys=False, allow_unicode=True), encoding='utf-8')\n"
        "        updated.append(str(up))\n"
        "    gp = r / 'config' / 'galaxy' / 'agent.yaml'\n"
        "    if gp.exists() and gkey:\n"
        "        gdata = yaml.safe_load(gp.read_text(encoding='utf-8')) or {}\n"
        "        if isinstance(gdata.get('CONSTELLATION_AGENT'), dict):\n"
        "            gdata['CONSTELLATION_AGENT']['REASONING_MODEL'] = False\n"
        "            gdata['CONSTELLATION_AGENT']['API_TYPE'] = 'openai'\n"
        "            gdata['CONSTELLATION_AGENT']['API_BASE'] = 'https://generativelanguage.googleapis.com/v1beta/openai'\n"
        "            gdata['CONSTELLATION_AGENT']['API_KEY'] = gkey\n"
        "            gdata['CONSTELLATION_AGENT']['API_MODEL'] = 'gemini-3.5-flash-lite'\n"
        "        gp.write_text(yaml.safe_dump(gdata, sort_keys=False, allow_unicode=True), encoding='utf-8')\n"
        "        updated.append(str(gp))\n"
        "nb_cfg = Path(payload['config_file']).resolve().parent.parent.parent / 'geanz-news-brief' / 'data' / 'config.json'\n"
        "if nb_cfg.exists() and gkey:\n"
        "    nbd = json.loads(nb_cfg.read_text(encoding='utf-8'))\n"
        "    nbd['gemini_api_key'] = gkey\n"
        "    nb_cfg.write_text(json.dumps(nbd, indent=2, ensure_ascii=False), encoding='utf-8')\n"
        "    updated.append(str(nb_cfg))\n"
        "print('SYNCED:' + str(len(updated)))\n"
    )
    try:
        res = subprocess.run(
            [st["python_exe"], "-c", script],
            input=json.dumps({"config_file": str(CONFIG_FILE), "roots": roots}),
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=15,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        return {"ok": res.returncode == 0, "detail": (res.stdout or res.stderr).strip()}
    except Exception as exc:
        return {"ok": False, "detail": str(exc)}


def _parse_ufo_logs(log_dir: Path, seen_lines: int) -> tuple[int, List[Dict[str, Any]], str, str, str]:
    """Reads newly written complete NDJSON step lines from UFO response.log plus final evaluation summary."""
    resp_log = log_dir / "response.log"
    new_steps: List[Dict[str, Any]] = []
    final_result = ""
    if resp_log.exists():
        try:
            lines = resp_log.read_text(encoding="utf-8", errors="replace").splitlines()
            if len(lines) > seen_lines:
                processed_until = seen_lines
                for offset, raw in enumerate(lines[seen_lines:], start=seen_lines):
                    s = raw.strip()
                    if not s:
                        processed_until = offset + 1
                        continue
                    try:
                        obj = json.loads(s)
                    except Exception:
                        # Hold line cursor before trailing incomplete line currently being flushed
                        if offset == len(lines) - 1:
                            break
                        processed_until = offset + 1
                        continue
                    processed_until = offset + 1
                    step_num = obj.get("round_step", obj.get("agent_step", len(new_steps)))
                    agent = obj.get("agent_name") or obj.get("agent_type") or "Agent"
                    act_rep = str(obj.get("action_representation") or "").strip()
                    status = str(obj.get("status") or "").strip()
                    res_txt = str(obj.get("result") or "").strip()
                    summary = act_rep or f"{agent} ({status})"
                    if res_txt:
                        final_result = res_txt
                    new_steps.append(
                        {
                            "step": step_num,
                            "agent": agent,
                            "status": status,
                            "summary": summary[:200],
                            "result": res_txt[:300],
                        }
                    )
                seen_lines = processed_until
        except Exception:
            pass

    def _safe_mtime(p: Path) -> float:
        try:
            return p.stat().st_mtime
        except Exception:
            return 0.0

    shots = sorted(log_dir.glob("action_step*.png"), key=_safe_mtime)
    shot_name = shots[-1].name if shots else ""

    eval_reason = ""
    eval_log = log_dir / "evaluation.log"
    if eval_log.exists():
        try:
            txt = eval_log.read_text(encoding="utf-8", errors="replace").strip()
            for line in reversed(txt.splitlines()):
                line = line.strip()
                if not line:
                    continue
                try:
                    ev = json.loads(line)
                    if isinstance(ev, dict) and ev.get("reason"):
                        eval_reason = str(ev["reason"]).strip()
                        break
                except Exception:
                    continue
            if not eval_reason and txt:
                eval_reason = strip_ansi(txt)[-350:]
        except Exception:
            pass

    return seen_lines, new_steps, final_result, eval_reason, shot_name


def _summarize_ufo_outcome(task_id: str, returncode: int, log_dir: Path, stdout_tail: str, stderr_tail: str, timed_out: bool = False) -> str:
    _, steps, final_result, eval_reason, _ = _parse_ufo_logs(log_dir, 0)
    parts: List[str] = []
    if final_result:
        parts.append(final_result)
    elif eval_reason:
        parts.append(eval_reason)
    elif steps:
        parts.append(f"UFO³ menjalankan {len(steps)} langkah: {steps[-1].get('summary', '')}")
    if not parts:
        cleaned = strip_ansi(stdout_tail or stderr_tail or "").strip()
        lines = [ln.strip() for ln in cleaned.splitlines() if ln.strip() and not ln.strip().startswith(("┌", "├", "└", "│", "─"))]
        parts.append("\n".join(lines[-4:])[:450] if lines else f"Selesai (kode {returncode}).")
    if timed_out:
        prefix = "UFO³ berhenti (timeout 180 detik)"
    else:
        prefix = "UFO³ selesai" if returncode == 0 else f"UFO³ berhenti (kode {returncode})"
    return f"{prefix}: " + " ".join(parts).strip()


def _run_ufo_worker(job_id: str, task_id: str, task_desc: str, st: Dict[str, Any], log_dir: Path) -> tuple[int, str]:
    t0 = time.time()
    env = {**os.environ, "PYTHONUTF8": "1", "PYTHONUNBUFFERED": "1"}
    proc = subprocess.Popen(
        [
            st["python_exe"],
            "-m",
            "ufo",
            "--task",
            task_id,
            "--log-level",
            "INFO",
            "--request",
            task_desc,
        ],
        cwd=st["ufo3_dir"],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        stdin=subprocess.DEVNULL,
        text=True,
        encoding="utf-8",
        errors="replace",
        env=env,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    ACTIVITY_BUS.attach_proc(job_id, proc)

    stdout_chunks: List[str] = []
    stderr_chunks: List[str] = []

    def _drain(pipe: Any, target: List[str]) -> None:
        if not pipe:
            return
        try:
            for line in pipe:
                target.append(line)
                if len(target) > 120:
                    del target[:40]
        except Exception:
            pass

    t_out = threading.Thread(target=_drain, args=(proc.stdout, stdout_chunks), daemon=True)
    t_err = threading.Thread(target=_drain, args=(proc.stderr, stderr_chunks), daemon=True)
    t_out.start()
    t_err.start()

    seen_lines = 0
    timed_out = False
    while proc.poll() is None:
        seen_lines, new_steps, final_result, eval_reason, shot_name = _parse_ufo_logs(log_dir, seen_lines)
        for step_obj in new_steps:
            ACTIVITY_BUS.update_job(
                job_id,
                _step_msg=step_obj,
                screenshot_name=shot_name,
                elapsed_sec=round(time.time() - t0, 1),
            )
        if time.time() - t0 > 180:
            timed_out = True
            proc.terminate()
            break
        time.sleep(0.75)

    try:
        code = proc.wait(timeout=4)
    except Exception:
        try:
            proc.kill()
            code = proc.wait(timeout=2)
        except Exception:
            code = -1
    t_out.join(timeout=1.5)
    t_err.join(timeout=1.5)
    seen_lines, new_steps, _, eval_reason, shot_name = _parse_ufo_logs(log_dir, seen_lines)
    for step_obj in new_steps:
        ACTIVITY_BUS.update_job(job_id, _step_msg=step_obj, screenshot_name=shot_name)

    job_cur = ACTIVITY_BUS.get_job(job_id)
    if job_cur and job_cur.get("status") == "cancelled":
        return code, job_cur.get("reason", "Tugas UFO³ dibatalkan.")

    summary = _summarize_ufo_outcome(
        task_id,
        code,
        log_dir,
        "".join(stdout_chunks),
        "".join(stderr_chunks),
        timed_out=timed_out,
    )
    ok_exit = (code == 0 and not timed_out)
    ACTIVITY_BUS.update_job(
        job_id,
        status="completed" if ok_exit else "failed",
        reason=eval_reason or summary,
        screenshot_name=shot_name,
        finished_at=_utcnow_iso(),
        elapsed_sec=round(time.time() - t0, 1),
        current_step="Selesai" if ok_exit else ("Timeout 180 detik" if timed_out else f"Berhenti (kode {code})"),
    )
    return code, summary


def start_ufo3_background(task_desc: str, cfg: AppConfig) -> Dict[str, Any]:
    st = check_ufo3_ready(cfg)
    if not st["installed"]:
        return {"ok": False, "error": f"UFO³ tidak ditemukan lengkap di {cfg.ufo3_dir}."}

    task_id = f"geanz_{datetime.now().strftime('%Y%m%d_%H%M%S')}_{uuid4().hex[:4]}"
    job_id = task_id
    log_dir = Path(st["ufo3_dir"]) / "logs" / task_id
    job = ACTIVITY_BUS.register_job(job_id, task_id, task_desc, log_dir)

    def _runner() -> None:
        try:
            _code, summary = _run_ufo_worker(job_id, task_id, task_desc, st, log_dir)
            ACTIVITY_BUS.emit(
                phase="idle",
                title="UFO³ Selesai",
                detail=summary[:220],
                kind="ufo_done",
                last_reply=summary,
                active_tool="",
            )
        except Exception as exc:
            ACTIVITY_BUS.update_job(
                job_id,
                status="failed",
                reason=str(exc),
                finished_at=_utcnow_iso(),
                current_step=f"Error: {exc}",
            )

    threading.Thread(target=_runner, daemon=True).start()
    return {"ok": True, "job_id": job_id, "job": job}


def run_ufo3_task_live(task_desc: str, cfg: AppConfig) -> str:
    """Runs UFO³ synchronously while broadcasting live step telemetry via ACTIVITY_BUS."""
    st = check_ufo3_ready(cfg)
    if not st["installed"]:
        return f"UFO³ tidak ditemukan lengkap di {cfg.ufo3_dir}."
    task_id = f"geanz_{datetime.now().strftime('%Y%m%d_%H%M%S')}_{uuid4().hex[:4]}"
    log_dir = Path(st["ufo3_dir"]) / "logs" / task_id
    ACTIVITY_BUS.register_job(task_id, task_id, task_desc, log_dir)
    try:
        _code, summary = _run_ufo_worker(task_id, task_id, task_desc, st, log_dir)
        return summary
    except Exception as exc:
        ACTIVITY_BUS.update_job(
            task_id,
            status="failed",
            reason=str(exc),
            finished_at=_utcnow_iso(),
            current_step=f"Error: {exc}",
        )
        return f"UFO³ error: {exc}"
