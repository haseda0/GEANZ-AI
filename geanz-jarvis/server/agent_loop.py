from __future__ import annotations

import asyncio
import json
import re
from typing import Any, Awaitable, Callable, Dict, List, Optional

from .config import AppConfig
from .learning_engine import build_adaptive_context, is_failure_result
from .super_skills import ask_smart_llm
from .system_tools import get_active_window_title, list_open_windows, ui_inspect
from .ufo_bridge import ACTIVITY_BUS

StepExecutor = Callable[[Dict[str, Any], AppConfig, List[str]], Awaitable[str]]

_VALID_AGENT_TOOLS = {
    "open", "open_in_browser", "focus", "ui_click", "ui_inspect", "type_text", "type_in_app",
    "clear_app_text", "hotkey", "scroll_screen", "manage_window", "web_research",
    "search_all_drives", "search_file", "read_any_file", "ask_doc", "create_rich_document",
    "create_file", "file_operation", "power_system_control", "browser_task", "play_music",
    "media", "close", "list_apps", "run_powershell", "screenshot", "vision_screen",
    "remember", "recall", "send_wa_to", "ufo3", "status", "battery_status",
    "full_diagnostics", "wifi_status", "wait",
}


def _extract_json_obj(txt: str) -> Optional[Dict[str, Any]]:
    s = (txt or "").strip()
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


def _obs_signature(obs: Dict[str, Any]) -> str:
    fg = str(obs.get("active_window") or "").strip()
    ui_names = [f"{el.get('type')}:{el.get('name')}" for el in (obs.get("ui_elements") or [])[:12]]
    return f"{fg}||{'|'.join(ui_names)}"


async def _decide_next_action(
    goal: str,
    observation: Dict[str, Any],
    history: List[Dict[str, str]],
    cfg: AppConfig,
) -> Optional[Dict[str, Any]]:
    if not ((cfg.gemini_api_key or "").strip() or (cfg.openai_compat_key or "").strip()):
        return None

    ui_lines = [
        f"[{el.get('type', 'UI')}] {el.get('name', '')} @({el.get('x', 0)},{el.get('y', 0)})"
        for el in observation.get("ui_elements", [])[:25]
    ]
    hist_lines = [
        f"{i + 1}. {h['tool']}({h['arg']}) [{h.get('diff', '')}] -> {h['result'][:420]}"
        for i, h in enumerate(history)
    ]
    adaptive = await asyncio.to_thread(build_adaptive_context, goal)

    prompt = (
        "Kamu adalah GEANZ Super Agent Windows (Observe -> Reason -> Act -> Verify).\n"
        f"TUJUAN USER: {goal}\n\n"
        + (f"MEMORI ADAPTIF:\n{adaptive}\n\n" if adaptive else "")
        + "OBSERVASI LAYAR SAAT INI:\n"
        f"- Jendela aktif (foreground): {observation.get('active_window') or '(tidak terdeteksi)'}\n"
        f"- Jendela terbuka: {observation.get('open_windows', '')[:420]}\n"
        f"- Elemen UI interaktif di jendela aktif:\n"
        + ("\n".join(ui_lines) if ui_lines else "(tidak ada elemen UI terbaca)")
        + "\n\nRIWAYAT AKSI SEBELUMNYA:\n"
        + ("\n".join(hist_lines) if hist_lines else "(belum ada)")
        + "\n\nATURAN:\n"
        "Pilih SATU langkah berikutnya atau nyatakan selesai.\n"
        f"Tool valid: {', '.join(sorted(_VALID_AGENT_TOOLS))}.\n"
        "Format beberapa tool khusus: manage_window(aksi|||target), create_rich_document(nama|||isi), "
        "file_operation(list/copy/move/rename/mkdir/unzip|src|dst).\n"
        "Jika sudah selesai atau tidak mungkin dilanjutkan, balas JSON:\n"
        '{"done": true, "summary": "<ringkasan jujur & lengkap ke user>"}\n'
        "Jika masih perlu aksi berikutnya, balas JSON:\n"
        '{"done": false, "tool": "<nama_tool>", "arg": "<argumen>", "thought": "<alasan singkat>"}\n'
        "Balas HANYA 1 objek JSON valid tanpa teks tambahan."
    )

    for _attempt in range(2):
        txt = await ask_smart_llm(prompt, cfg, max_tokens=650, temperature=0.1, tier="frontier")
        obj = _extract_json_obj(txt or "")
        if obj is not None:
            return obj
    return None


async def run_closed_loop(
    goal: str,
    cfg: AppConfig,
    attachments: List[str],
    step_executor: StepExecutor,
    max_steps: int = 8,
) -> str:
    """Executes an Observe -> Orient/Decide -> Act -> Verify loop with state-diff tracking & timeouts."""
    history: List[Dict[str, str]] = []
    recent_sigs: List[tuple[str, str]] = []
    gate_rejected_once = False

    async def _observe() -> Dict[str, Any]:
        try:
            active_win, open_wins, ui_els = await asyncio.wait_for(
                asyncio.gather(
                    asyncio.to_thread(get_active_window_title),
                    asyncio.to_thread(list_open_windows),
                    asyncio.to_thread(ui_inspect, 25),
                ),
                timeout=8.0,
            )
        except asyncio.TimeoutError:
            active_win = await asyncio.to_thread(get_active_window_title)
            open_wins = ""
            ui_els = []
        return {"active_window": active_win, "open_windows": open_wins, "ui_elements": ui_els}

    for step_idx in range(1, max_steps + 1):
        observation = await _observe()
        pre_sig = _obs_signature(observation)

        decision = await _decide_next_action(goal, observation, history, cfg)
        if not decision:
            if not history:
                has_keys = bool((cfg.gemini_api_key or "").strip() or (cfg.openai_compat_key or "").strip())
                if not has_keys:
                    return "Super Agent membutuhkan Gemini atau OpenRouter API key aktif untuk mengambil keputusan."
                return "Super Agent sementara gagal menghubungi LLM perencana atau menerima JSON yang tidak valid."
            break

        if decision.get("done") is True:
            summary = str(decision.get("summary") or "").strip()
            last_failed = bool(history and is_failure_result(history[-1]["result"]))
            acknowledges_failure = bool(
                re.search(r"\b(gagal|tidak ditemukan|kendala|error|tidak berhasil|batal)\b", summary, flags=re.I)
            )
            if last_failed and not gate_rejected_once and step_idx < max_steps and not acknowledges_failure:
                gate_rejected_once = True
                history.append({
                    "tool": "verify_gate",
                    "arg": "",
                    "diff": "rejected_done",
                    "result": "Verification Gate menolak 'done' karena langkah terakhir gagal; perbaiki atau verifikasi ulang sebelum selesai.",
                })
                continue
            if summary:
                return summary
            break

        tool = str(decision.get("tool") or "").strip()
        arg = str(decision.get("arg") or "").strip()
        if not tool:
            break
        if tool == "agent_loop" or tool not in _VALID_AGENT_TOOLS:
            history.append({"tool": tool, "arg": arg, "diff": "invalid", "result": f"Tool '{tool}' tidak valid untuk agent loop."})
            if len(history) >= 3 and all(h.get("diff") == "invalid" for h in history[-2:]):
                break
            continue

        sig = (tool, arg)
        is_consec_repeat = len(recent_sigs) >= 2 and recent_sigs[-1] == sig and recent_sigs[-2] == sig
        is_oscillation = (
            len(recent_sigs) >= 3
            and recent_sigs[-2] == sig
            and recent_sigs[-3] == recent_sigs[-1]
        )
        if is_consec_repeat or is_oscillation:
            history.append({"tool": tool, "arg": arg, "diff": "loop", "result": "Dihentikan karena aksi berulang tanpa progres."})
            break
        recent_sigs.append(sig)

        if tool == "wait":
            await asyncio.sleep(1.2)
            out = "Menunggu 1.2 detik agar UI siap."
            diff_note = "waited"
        else:
            try:
                ACTIVITY_BUS.emit(
                    phase="executing",
                    title=f"Super Agent #{step_idx}/{max_steps}: {tool}",
                    detail=arg[:140],
                    kind="step",
                    active_tool=tool,
                )
            except Exception:
                pass
            try:
                out = await asyncio.wait_for(
                    step_executor({"tool": tool, "arg": arg}, cfg, attachments),
                    timeout=45.0,
                )
            except asyncio.TimeoutError:
                out = f"Timeout 45s saat menjalankan {tool}."
            except Exception as exc:
                out = f"Error {tool}: {exc}"

            if tool in ("open", "open_in_browser", "focus", "ui_click", "hotkey", "close") and step_idx < max_steps:
                await asyncio.sleep(0.75)
            post_obs = await _observe() if tool in ("open", "open_in_browser", "focus", "ui_click", "hotkey", "close", "type_text", "type_in_app") else observation
            post_sig = _obs_signature(post_obs)
            diff_note = "screen_changed" if post_sig != pre_sig else "screen_unchanged"

        history.append({"tool": tool, "arg": arg, "diff": diff_note, "result": out})

    if not history:
        return "Tidak ada aksi yang dijalankan oleh Closed-Loop Agent."
    trail = "\n".join(f"{i + 1}. [{h['tool']}] ({h.get('diff', '')}) {h['result']}" for i, h in enumerate(history))
    return f"Closed-Loop selesai ({len(history)} langkah):\n{trail}"
