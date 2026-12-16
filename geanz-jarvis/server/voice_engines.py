from __future__ import annotations

import re
import threading
import wave
from pathlib import Path
from typing import Any, Dict, List, Optional

from .config import DATA_DIR

VOICE_MODELS_DIR = DATA_DIR / "voice_models"
PIPER_ID_ONNX = VOICE_MODELS_DIR / "id_ID-news_tts-medium.onnx"
PIPER_ID_JSON = VOICE_MODELS_DIR / "id_ID-news_tts-medium.onnx.json"
KOKORO_ONNX_FILE = VOICE_MODELS_DIR / "kokoro-v1.0.int8.onnx"
KOKORO_VOICES_BIN = VOICE_MODELS_DIR / "voices-v1.0.bin"

_ENGINE_LOCK = threading.Lock()
_PIPER_VOICE_CACHE: Optional[Any] = None
_KOKORO_CACHE: Optional[Any] = None

_ID_HINT_WORDS = {
    "dan", "yang", "untuk", "dengan", "dari", "pada", "ini", "itu", "kamu", "aku",
    "saya", "sudah", "belum", "tidak", "bisa", "lagi", "berhasil", "gagal", "ada",
    "silakan", "halo", "hai", "terima", "kasih", "selamat", "laporan", "baterai", "laptop",
    "di", "ke", "atau", "juga", "akan", "sedang", "telah", "dapat", "harus", "buka",
    "tutup", "cari", "buat", "cek", "sisa", "layar", "suara", "musik", "lagu", "berita",
    "jendela", "aplikasi", "siap", "baik", "bos", "persen", "menit", "detik", "jam",
    "hari", "sekarang", "selesai", "maaf", "coba", "dokumen", "folder", "mode", "aktif",
    "nonaktif", "gelap", "terang", "komputer", "jaringan", "koneksi", "cuaca", "memori",
    "catatan", "tugas", "halaman", "tab", "putar", "hentikan", "perintah", "jawaban",
    "menggunakan", "ditemukan", "tersedia", "terbaru", "memuat", "langsung", "baru",
    "karena", "jika", "kalau", "maka", "saat", "dalam", "luar", "atas", "bawah",
}

_EN_FUNCTION_WORDS = {
    "the", "is", "are", "was", "were", "your", "with", "for", "that", "this",
    "have", "has", "will", "would", "can", "please", "hello", "here", "you", "and",
}


def looks_english_text(text: str) -> bool:
    words = re.findall(r"[a-z]{2,}", (text or "").lower())
    if len(words) < 4:
        return False
    id_hits = sum(1 for w in words if w in _ID_HINT_WORDS)
    if id_hits > 0:
        return False
    en_hits = sum(1 for w in words if w in _EN_FUNCTION_WORDS)
    return en_hits >= 2


def _get_piper_id():
    global _PIPER_VOICE_CACHE
    if _PIPER_VOICE_CACHE is not None:
        return _PIPER_VOICE_CACHE
    if not PIPER_ID_ONNX.exists():
        return None
    with _ENGINE_LOCK:
        if _PIPER_VOICE_CACHE is None:
            try:
                from piper_tts import PiperVoice
            except ImportError:
                from piper import PiperVoice
            _PIPER_VOICE_CACHE = PiperVoice.load(str(PIPER_ID_ONNX))
    return _PIPER_VOICE_CACHE


def _get_kokoro():
    global _KOKORO_CACHE
    if _KOKORO_CACHE is not None:
        return _KOKORO_CACHE
    if not (KOKORO_ONNX_FILE.exists() and KOKORO_VOICES_BIN.exists()):
        return None
    with _ENGINE_LOCK:
        if _KOKORO_CACHE is None:
            from kokoro_onnx import Kokoro
            _KOKORO_CACHE = Kokoro(str(KOKORO_ONNX_FILE), str(KOKORO_VOICES_BIN))
    return _KOKORO_CACHE


def prewarm_voice_engines() -> bool:
    """Preloads local Piper ID and Kokoro ONNX models into memory for instant offline TTS."""
    ok = False
    try:
        if _get_piper_id() is not None:
            ok = True
    except Exception:
        pass
    try:
        if _get_kokoro() is not None:
            ok = True
    except Exception:
        pass
    return ok


def _cleanup_broken_wav(wav_path: Path) -> None:
    try:
        if wav_path.exists() and wav_path.stat().st_size <= 1200:
            wav_path.unlink(missing_ok=True)
    except Exception:
        pass


def synthesize_piper_id_sync(clean_text: str, out_wav: Path) -> Optional[Path]:
    """Synthesizes natural Indonesian neural speech offline using OHF-Voice/piper1-gpl."""
    pv = _get_piper_id()
    if pv is None or not clean_text.strip():
        return None
    try:
        out_wav.parent.mkdir(parents=True, exist_ok=True)
        with wave.open(str(out_wav), "wb") as wf:
            pv.synthesize_wav(clean_text, wf)
        if out_wav.exists() and out_wav.stat().st_size > 1200:
            return out_wav
        _cleanup_broken_wav(out_wav)
        return None
    except Exception:
        _cleanup_broken_wav(out_wav)
        return None


def synthesize_kokoro_sync(
    clean_text: str,
    out_wav: Path,
    voice_id: str = "af_heart",
    speed: float = 1.04,
) -> Optional[Path]:
    """Synthesizes ultra-natural neural speech offline using Kokoro-82M (kokoro-onnx)."""
    kok = _get_kokoro()
    if kok is None or not clean_text.strip():
        return None
    try:
        import soundfile as sf

        lang = "en-gb" if (voice_id or "").startswith("b") else "en-us"
        samples, sr = kok.create(clean_text, voice=voice_id or "af_heart", speed=speed, lang=lang)
        out_wav.parent.mkdir(parents=True, exist_ok=True)
        sf.write(str(out_wav), samples, sr)
        if out_wav.exists() and out_wav.stat().st_size > 1200:
            return out_wav
        _cleanup_broken_wav(out_wav)
        return None
    except Exception:
        _cleanup_broken_wav(out_wav)
        return None


def get_voice_engines_status() -> Dict[str, Any]:
    return {
        "piper_id_ready": PIPER_ID_ONNX.exists() and PIPER_ID_JSON.exists(),
        "kokoro_ready": KOKORO_ONNX_FILE.exists() and KOKORO_VOICES_BIN.exists(),
        "voices": [
            {"id": "id-ID-GadisNeural", "label": "Edge Gadis (ID Online + Fallback Piper ID)"},
            {"id": "id-ID-ArdiNeural", "label": "Edge Ardi Pria (ID Online + Fallback Piper ID)"},
            {"id": "piper:id_ID-news_tts-medium", "label": "Piper Neural ID (Bahasa Indonesia Offline)"},
            {"id": "kokoro:af_heart", "label": "Kokoro-82M Heart (Studio EN Offline)"},
            {"id": "kokoro:af_bella", "label": "Kokoro-82M Bella (Warm EN Offline)"},
            {"id": "kokoro:am_adam", "label": "Kokoro-82M Adam (Deep Male EN Offline)"},
        ],
    }
