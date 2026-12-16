from __future__ import annotations

import asyncio
import base64
import re
import shutil
import subprocess
import time
import uuid
from pathlib import Path
from typing import Optional

from .config import DATA_DIR
from .llm_gateway import is_edge_cooling, trip_edge_cooldown
from .voice_engines import looks_english_text, synthesize_kokoro_sync, synthesize_piper_id_sync


_TTS_TERM_REPLACEMENTS = (
    (r"\bUFO[³3]\b", "yu ef o tiga"),
    (r"\bUFO\b", "yu ef o"),
    (r"\bGEANZ\b", "Gians"),
    (r"\bCPU\b", "si pi yu"),
    (r"\bGPU\b", "ji pi yu"),
    (r"\bRAM\b", "ram"),
    (r"\bWi-?Fi\b", "wai fai"),
    (r"\bWhatsApp\b", "Wotsap"),
    (r"\bPDF\b", "pe de ef"),
    (r"\bHTML5?\b", "ha te em el"),
    (r"\bURL\b", "tautan"),
    (r"\bUSB\b", "yu es bi"),
    (r"\bAI\b", "e ai"),
    (r"\b(\d+(?:[.,]\d+)?)\s*GB\b", r"\1 gigabait"),
    (r"\b(\d+(?:[.,]\d+)?)\s*MB\b", r"\1 megabait"),
    (r"\b(\d+(?:[.,]\d+)?)\s*KB\b", r"\1 kilobait"),
    (r"\b(\d+(?:[.,]\d+)?)\s*TB\b", r"\1 terabait"),
)


def _clean_tts_text(text: str, max_chars: int = 380) -> str:
    clean = re.sub(r"\[([^\]]+)\]\([^\)]+\)", r"\1", text or "")
    clean = re.sub(r"\(https?://[^\)]+\)", "", clean)
    clean = re.sub(r"https?://\S+", "", clean)
    # Remove file path directory noise so TTS speaks natural filename only
    clean = re.sub(r"[A-Za-z]:\\(?:[^\\\s]+\\)+([^\s.,;!?]+)", r"\1", clean)
    clean = re.sub(r"(?<![\d.])(\d+)\.(\d+)(?![\d.])", r"\1 koma \2", clean)
    clean = clean.replace("%", " persen").replace("°C", " derajat celsius").replace("→", " menjadi ").replace(" | ", ", ").replace("|", ", ")
    for pat, repl in _TTS_TERM_REPLACEMENTS:
        clean = re.sub(pat, repl, clean, flags=re.I)
    clean = re.sub(r"[\U00010000-\U0010ffff*_<>&`#|•▪◆■□●►▶🔊⚡🔋🔌🖥️🧹📁📶🪟⏯️🔒✅❌⚠️🎉]+", " ", clean)
    clean = re.sub(r"\s+([.,!?;:])", r"\1", clean)
    clean = re.sub(r"\s+", " ", clean).strip()
    if len(clean) <= max_chars:
        return clean
    cut = clean[:max_chars]
    last_dot = max(cut.rfind(". "), cut.rfind("! "), cut.rfind("? "))
    if last_dot > max(90, max_chars // 3):
        return cut[: last_dot + 1].strip()
    return cut.rsplit(" ", 1)[0].strip()


def _sapi_tts_wav_sync(clean_text: str, out_wav: Path) -> Optional[Path]:
    escaped = clean_text.replace("'", "''")
    ps = (
        "Add-Type -AssemblyName System.Speech; "
        "$s = New-Object System.Speech.Synthesis.SpeechSynthesizer; "
        "try { $s.SelectVoice('Microsoft Zira Desktop') } catch {}; "
        "$s.Rate = 1; "
        f"$s.SetOutputToWaveFile('{str(out_wav)}'); "
        f"$s.Speak('{escaped}'); "
        "$s.Dispose()"
    )
    enc = base64.b64encode(ps.encode("utf-16le")).decode("ascii")
    try:
        subprocess.run(
            ["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-EncodedCommand", enc],
            capture_output=True,
            timeout=12,
            check=False,
        )
        if out_wav.exists() and out_wav.stat().st_size > 1200:
            return out_wav
        out_wav.unlink(missing_ok=True)
        return None
    except Exception:
        try:
            out_wav.unlink(missing_ok=True)
        except Exception:
            pass
        return None


def _prune_voice_cache(cache_dir: Path, keep: int = 10) -> None:
    try:
        files = sorted(cache_dir.glob("reply_*.*"), key=lambda p: p.stat().st_mtime, reverse=True)
        for old in files[keep:]:
            try:
                old.unlink(missing_ok=True)
            except Exception:
                pass
    except Exception:
        pass


def _finalize_voice_file(src: Path, cache_dir: Path, mirror_name: str) -> Path:
    try:
        target = DATA_DIR / mirror_name
        shutil.copyfile(src, target)
        # Remove conflicting sibling format (.wav vs .mp3) so fallback lookup never plays stale reply
        alt_ext = ".mp3" if target.suffix.lower() == ".wav" else ".wav"
        target.with_suffix(alt_ext).unlink(missing_ok=True)
    except Exception:
        pass
    _prune_voice_cache(cache_dir)
    return src


async def synthesize_jarvis_voice(text: str, voice_name: str = "id-ID-GadisNeural") -> Optional[Path]:
    clean = _clean_tts_text(text)
    if not clean:
        return None

    DATA_DIR.mkdir(parents=True, exist_ok=True)
    cache_dir = DATA_DIR / "voice_cache"
    cache_dir.mkdir(parents=True, exist_ok=True)
    stamp = f"{time.time_ns() // 1_000_000}_{uuid.uuid4().hex[:6]}"
    wav_out = cache_dir / f"reply_{stamp}.wav"
    v_sel = (voice_name or "id-ID-GadisNeural").strip()

    # 1. Explicit GitHub Local Neural Engines (Piper Indonesia / Kokoro-82M Studio)
    if v_sel.startswith("piper:"):
        res = await asyncio.to_thread(synthesize_piper_id_sync, clean, wav_out)
        if res:
            return await asyncio.to_thread(_finalize_voice_file, res, cache_dir, "jarvis_reply.wav")

    if v_sel.startswith("kokoro:"):
        k_voice = v_sel.split(":", 1)[1].strip() or "af_heart"
        res = await asyncio.to_thread(synthesize_kokoro_sync, clean, wav_out, k_voice)
        if res:
            return await asyncio.to_thread(_finalize_voice_file, res, cache_dir, "jarvis_reply.wav")

    # 2. Online neural Edge-TTS with bounded length (<=210 chars ~1.8-2.4s) & fast 3.6s fail-fast timeout
    if not is_edge_cooling():
        edge_voice = v_sel if not v_sel.startswith(("piper:", "kokoro:")) else "id-ID-GadisNeural"
        edge_txt = _clean_tts_text(clean, max_chars=210)
        mp3_out = cache_dir / f"reply_{stamp}.mp3"
        try:
            import edge_tts

            await asyncio.wait_for(
                edge_tts.Communicate(edge_txt, voice=edge_voice).save(str(mp3_out)),
                timeout=3.6,
            )
            if mp3_out.exists() and mp3_out.stat().st_size > 800:
                return await asyncio.to_thread(_finalize_voice_file, mp3_out, cache_dir, "jarvis_reply.mp3")
        except Exception:
            trip_edge_cooldown(60.0)
            try:
                mp3_out.unlink(missing_ok=True)
            except Exception:
                pass

    # 3. High-quality Neural ONNX Offline Fallbacks (Kokoro EN / Piper Bahasa Indonesia)
    if looks_english_text(clean):
        res_kok = await asyncio.to_thread(synthesize_kokoro_sync, clean, wav_out, "af_heart")
        if res_kok:
            return await asyncio.to_thread(_finalize_voice_file, res_kok, cache_dir, "jarvis_reply.wav")
    res_pip = await asyncio.to_thread(synthesize_piper_id_sync, clean, wav_out)
    if res_pip:
        return await asyncio.to_thread(_finalize_voice_file, res_pip, cache_dir, "jarvis_reply.wav")

    # 4. Last-resort built-in Windows SAPI SpeechSynthesizer (.wav)
    res = await asyncio.to_thread(_sapi_tts_wav_sync, clean, wav_out)
    if res:
        return await asyncio.to_thread(_finalize_voice_file, res, cache_dir, "jarvis_reply.wav")
    await asyncio.to_thread(_prune_voice_cache, cache_dir)
    return None


async def _bg_synthesize_and_notify(
    text: str,
    voice_name: str,
    command_text: str,
    target_cmd_seq: int = 0,
) -> None:
    from .ufo_bridge import ACTIVITY_BUS

    try:
        voice_path = await synthesize_jarvis_voice(text, voice_name)
        # Drop stale audio if a newer user command already started while synthesizing
        if target_cmd_seq and ACTIVITY_BUS.latest_command_seq() != target_cmd_seq:
            return
        if voice_path and voice_path.exists():
            ACTIVITY_BUS.emit(
                phase="speaking",
                title="Suara Siap",
                detail=text[:200],
                kind="voice_ready",
                last_command=command_text,
                last_reply=text,
                has_voice=True,
                voice_file=str(voice_path),
                active_tool="",
            )
            return
    except Exception:
        pass
    if target_cmd_seq and ACTIVITY_BUS.latest_command_seq() != target_cmd_seq:
        return
    ACTIVITY_BUS.emit(
        phase="idle",
        title="Selesai",
        detail=text[:200],
        kind="voice_ready",
        last_command=command_text,
        last_reply=text,
        has_voice=False,
        voice_file="",
        active_tool="",
    )
