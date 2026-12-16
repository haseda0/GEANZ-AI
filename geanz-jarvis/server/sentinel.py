from __future__ import annotations

import asyncio
import ctypes
import logging
from datetime import datetime
from pathlib import Path
from typing import Tuple

from .brain import synthesize_jarvis_voice
from .config import load_config
from .storage import get_due_reminders, log_command, mark_reminded
from .system_tools import clean_ram_and_temp, get_telemetry, take_screenshot
from .ufo_bridge import ACTIVITY_BUS
from .wa_bridge import send_wa_alert

log = logging.getLogger("geanz.sentinel")


class _POINT(ctypes.Structure):
    _fields_ = [("x", ctypes.c_long), ("y", ctypes.c_long)]


def _cursor_pos() -> Tuple[int, int]:
    pt = _POINT()
    ctypes.windll.user32.GetCursorPos(ctypes.byref(pt))
    return int(pt.x), int(pt.y)


async def _notify_desktop_and_speak(title: str, msg: str, voice_name: str, speak: bool = True) -> None:
    ACTIVITY_BUS.emit(
        phase="speaking" if speak else "idle",
        title=title,
        detail=msg[:220],
        kind="proactive_alert",
        last_reply=msg,
        active_tool="sentinel",
    )
    if speak:
        try:
            v_path = await synthesize_jarvis_voice(msg, voice_name)
            if v_path and v_path.exists():
                ACTIVITY_BUS.emit(
                    phase="speaking",
                    title=title,
                    detail=msg[:200],
                    kind="voice_ready",
                    last_reply=msg,
                    has_voice=True,
                    voice_file=str(v_path),
                    active_tool="",
                )
        except Exception as exc:
            log.warning("Sentinel voice synthesis failed: %s", exc)


async def _safe_send_wa(msg: str, attachments: list[str] | None = None) -> None:
    try:
        await send_wa_alert(msg, attachments=attachments)
    except Exception as exc:
        log.warning("Sentinel WA alert skipped: %s", exc)


async def sentinel_loop() -> None:
    last_cursor: Tuple[int, int] | None = None
    last_away_alert_ts = 0.0
    last_health_alert_ts = 0.0

    while True:
        try:
            cfg = await asyncio.to_thread(load_config)
            now = datetime.now()
            now_ts = now.timestamp()

            # 1. Check due reminders from long-term memory
            due_rems = await asyncio.to_thread(get_due_reminders, now.isoformat(timespec="seconds"))
            for rem in due_rems:
                await asyncio.to_thread(mark_reminded, rem["id"])
                msg = f"Pengingat Geanz: {rem['content']}"
                await asyncio.to_thread(log_command, "sentinel", "reminder", [], msg, "ok")
                await _notify_desktop_and_speak("Pengingat Geanz", msg, cfg.voice_name, speak=cfg.voice_reply_enabled)
                if cfg.whatsapp_phone:
                    await _safe_send_wa(f"⏰ {msg}")

            # 2. Away Guard (mouse movement intruder alert)
            if cfg.away_guard_enabled:
                cur = _cursor_pos()
                if last_cursor is not None:
                    dist = abs(cur[0] - last_cursor[0]) + abs(cur[1] - last_cursor[1])
                    if dist > 30 and (now_ts - last_away_alert_ts) > 90:
                        last_away_alert_ts = now_ts
                        msg = "PERINGATAN AWAY GUARD: Ada pergerakan mouse di laptop saat kamu pergi!"
                        await asyncio.to_thread(log_command, "sentinel", "away_guard", [], msg, "alert")
                        shot = None
                        try:
                            shot = await asyncio.to_thread(take_screenshot)
                        except Exception:
                            shot = None
                        await _notify_desktop_and_speak("Away Guard", msg, cfg.voice_name, speak=cfg.voice_reply_enabled)
                        if cfg.whatsapp_phone:
                            att = [str(shot)] if shot and Path(shot).exists() else None
                            await _safe_send_wa(f"🚨 {msg}", attachments=att)
                last_cursor = cur
            else:
                last_cursor = None

            # 3. System Health Watchdog & Auto-RAM Optimization
            if cfg.sentinel_enabled and (now_ts - last_health_alert_ts) > 1800:
                t = await asyncio.to_thread(get_telemetry)
                alerts = []
                if t["disk_c_free_gb"] < 5.0:
                    alerts.append(f"Disk C: tinggal {t['disk_c_free_gb']} GB")
                if t["ram_pct"] > 90.0:
                    trim_msg = await asyncio.to_thread(clean_ram_and_temp)
                    alerts.append(f"RAM tinggi ({t['ram_pct']}%), auto-bersihkan: {trim_msg}")
                if t.get("battery_pct") is not None and t["battery_pct"] <= 15 and not t.get("battery_plugged"):
                    alerts.append(f"Baterai tinggal {t['battery_pct']}% (belum dicolok charger)")
                if alerts:
                    last_health_alert_ts = now_ts
                    msg = "Peringatan Sentinel: " + " | ".join(alerts)
                    await asyncio.to_thread(log_command, "sentinel", "health_watchdog", [], msg, "alert")
                    await _notify_desktop_and_speak("Sentinel Sistem", msg, cfg.voice_name, speak=cfg.voice_reply_enabled)
                    if cfg.whatsapp_phone:
                        await _safe_send_wa(f"⚠️ {msg}")
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            log.warning("Sentinel loop iteration error: %s", exc)
        await asyncio.sleep(5)
