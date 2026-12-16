from __future__ import annotations

import importlib.util
import io
import os
import tempfile
import threading
import time
from typing import Any, Dict, List, Optional

import av
import numpy as np

from .config import DATA_DIR

STT_MODELS_DIR = DATA_DIR / "stt_models"
_STT_LOCK = threading.Lock()
_WHISPER_MODEL: Optional[Any] = None


def _get_whisper():
    global _WHISPER_MODEL
    if _WHISPER_MODEL is not None:
        return _WHISPER_MODEL
    with _STT_LOCK:
        if _WHISPER_MODEL is None:
            from faster_whisper import WhisperModel

            STT_MODELS_DIR.mkdir(parents=True, exist_ok=True)
            _WHISPER_MODEL = WhisperModel(
                "base",
                device="cpu",
                compute_type="int8",
                download_root=str(STT_MODELS_DIR),
                cpu_threads=4,
            )
    return _WHISPER_MODEL


def prewarm_stt_model() -> bool:
    try:
        _get_whisper()
        return True
    except Exception:
        return False


def _decode_audio_16k_mono(audio_bytes: bytes, ext: str = ".wav") -> np.ndarray:
    """Decodes WAV/WEBM/OGG/MP3 into 16kHz mono float32 ndarray via PyAV >= 19 cleanly."""
    resampler = av.audio.resampler.AudioResampler(format="s16", layout="mono", rate=16000)
    chunks: List[np.ndarray] = []

    def _read_container(src: Any) -> None:
        with av.open(src, mode="r") as container:
            for frame in container.decode(audio=0):
                for rf in resampler.resample(frame):
                    chunks.append(rf.to_ndarray().reshape(-1))
            for rf in resampler.resample(None):
                chunks.append(rf.to_ndarray().reshape(-1))

    try:
        _read_container(io.BytesIO(audio_bytes))
    except Exception:
        suffix = ext if ext.startswith(".") else f".{ext}"
        with tempfile.NamedTemporaryFile(delete=False, suffix=suffix) as tf:
            tf.write(audio_bytes)
            tmp_path = tf.name
        try:
            chunks.clear()
            _read_container(tmp_path)
        finally:
            try:
                os.unlink(tmp_path)
            except Exception:
                pass

    if not chunks:
        return np.zeros(0, dtype=np.float32)
    return np.concatenate(chunks).astype(np.float32) / 32768.0


def transcribe_audio_bytes_local(audio_bytes: bytes, ext: str = ".wav") -> Dict[str, Any]:
    """Offline fallback STT powered by SYSTRAN/faster-whisper (base int8 on CPU)."""
    if not audio_bytes or len(audio_bytes) < 256:
        return {"ok": False, "error": "Rekaman audio terlalu pendek."}
    t0 = time.monotonic()
    try:
        audio_arr = _decode_audio_16k_mono(audio_bytes, ext=ext)
        if audio_arr.size < 800:
            return {"ok": False, "error": "Sinyal audio kosong atau terlalu pendek."}

        wm = _get_whisper()
        segments, info = wm.transcribe(
            audio_arr,
            beam_size=2,
            vad_filter=True,
            condition_on_previous_text=False,
            initial_prompt="Hai Geanz, buka youtube di brave, tutup browser, cek status laptop, cari berita terbaru.",
        )
        text = " ".join((seg.text or "").strip() for seg in segments).strip()
        return {
            "ok": True,
            "engine": "faster-whisper",
            "transcript": text,
            "has_speech": bool(text),
            "language": getattr(info, "language", "id") or "id",
            "elapsed_sec": round(time.monotonic() - t0, 2),
            "model": "faster-whisper-base-int8",
        }
    except Exception as exc:
        return {"ok": False, "error": f"Gagal STT lokal faster-whisper: {exc}"}


def get_stt_status() -> Dict[str, Any]:
    has_cache = STT_MODELS_DIR.exists() and any(STT_MODELS_DIR.glob("models--*"))
    has_pkg = importlib.util.find_spec("faster_whisper") is not None
    return {
        "available": has_pkg,
        "engine": "faster-whisper (SYSTRAN)",
        "model": "base-int8",
        "model_size": "base",
        "cached": has_cache,
    }
