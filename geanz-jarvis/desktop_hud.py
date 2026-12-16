from __future__ import annotations

import ctypes
import ctypes.wintypes
import importlib.util
import io
import json
import math
import os
import re
import socket
import struct
import subprocess
import sys
import threading
import time
import warnings
import wave
from collections import deque
from fractions import Fraction
from pathlib import Path
from typing import Any, Optional

import httpx
import numpy as np
import onnxruntime as ort
import sounddevice as sd
from openwakeword.model import Model as WakeWordModel
from vosk import KaldiRecognizer, Model as VoskModel, SetLogLevel as VoskSetLogLevel

try:
    from scipy.signal import resample_poly as _scipy_resample_poly
except Exception:
    _scipy_resample_poly = None

_HUD_MUTEX_HANDLE = None


def _acquire_hud_mutex() -> bool:
    global _HUD_MUTEX_HANDLE
    try:
        k32 = ctypes.windll.kernel32
        _HUD_MUTEX_HANDLE = k32.CreateMutexW(None, False, "Local\\GeanzDesktopHUDSingleInstance")
        if k32.GetLastError() == 183:  # ERROR_ALREADY_EXISTS
            return False
    except Exception:
        pass
    return True

VoskSetLogLevel(-1)
from PySide6.QtCore import (
    QObject,
    QPoint,
    QRect,
    QRectF,
    Qt,
    QTimer,
    QUrl,
    Signal,
)
from PySide6.QtGui import (
    QAction,
    QColor,
    QConicalGradient,
    QCursor,
    QFont,
    QIcon,
    QLinearGradient,
    QPainter,
    QPainterPath,
    QPen,
    QPixmap,
    QRadialGradient,
)
from PySide6.QtMultimedia import (
    QAudioOutput,
    QMediaPlayer,
    QSoundEffect,
)
from PySide6.QtWidgets import (
    QApplication,
    QFrame,
    QHBoxLayout,
    QLabel,
    QLineEdit,
    QMenu,
    QProgressBar,
    QPushButton,
    QSystemTrayIcon,
    QVBoxLayout,
    QWidget,
)

APP_DIR = Path(__file__).resolve().parent
DATA_DIR = APP_DIR / "data"
PREFS_FILE = DATA_DIR / "hud_prefs.json"
BACKEND_URL = "http://127.0.0.1:8795"
JARVIS_PYW = APP_DIR / ".venv" / "Scripts" / "pythonw.exe"
JARVIS_RUN = APP_DIR / "run.py"


def _backend_url() -> str:
    if (DATA_DIR / ".tls_active").exists() and (DATA_DIR / "tls_cert.pem").exists():
        return "https://127.0.0.1:8795"
    return BACKEND_URL


def _tls_verify():
    cert = DATA_DIR / "tls_cert.pem"
    if (DATA_DIR / ".tls_active").exists() and cert.exists():
        return str(cert)
    return True


def _hud_headers() -> dict:
    tok_file = DATA_DIR / ".local_hud_token"
    try:
        tok = tok_file.read_text(encoding="utf-8").strip() if tok_file.exists() else ""
    except Exception:
        tok = ""
    return {"x-geanz-hud-token": tok} if tok else {}


def _resolve_silero_onnx_path() -> Path:
    try:
        spec = importlib.util.find_spec("silero_vad")
        if spec and spec.origin:
            cand = Path(spec.origin).parent / "data" / "silero_vad.onnx"
            if cand.exists():
                return cand
    except Exception:
        pass
    return Path(sys.prefix) / "Lib" / "site-packages" / "silero_vad" / "data" / "silero_vad.onnx"


SILERO_ONNX_PATH = _resolve_silero_onnx_path()

WM_HOTKEY = 0x0312
MOD_ALT = 0x0001
MOD_CONTROL = 0x0002
MOD_SHIFT = 0x0004
VK_SPACE = 0x20
VK_G = 0x47

GWL_EXSTYLE = -20
WS_EX_LAYERED = 0x00080000
WS_EX_TRANSPARENT = 0x00000020
WS_EX_TOOLWINDOW = 0x00000080
WS_EX_NOACTIVATE = 0x08000000

PHASE_COLORS = {
    "idle": ("#38BDF8", "#0EA5E9", "#60A5FA"),
    "wake_ready": ("#34D399", "#38BDF8", "#6EE7B7"),
    "listening": ("#22D3EE", "#38BDF8", "#67E8F9"),
    "transcribing": ("#818CF8", "#38BDF8", "#A5B4FC"),
    "thinking": ("#A78BFA", "#6366F1", "#38BDF8"),
    "executing": ("#34D399", "#38BDF8", "#6EE7B7"),
    "ufo_running": ("#F59E0B", "#FB923C", "#FBBF24"),
    "speaking": ("#34D399", "#2DD4BF", "#38BDF8"),
    "error": ("#F87171", "#FB7185", "#FCA5A5"),
}


def load_prefs() -> dict[str, Any]:
    defaults = {
        "x": None,
        "y": 132,
        "mode": "auto",
        "mic_name": "",
        "sfx": True,
        "always_on_top": True,
        "hands_free": True,
    }
    try:
        if PREFS_FILE.exists():
            saved = json.loads(PREFS_FILE.read_text(encoding="utf-8"))
            defaults.update(saved)
    except Exception:
        pass
    return defaults


def save_prefs(prefs: dict[str, Any]) -> None:
    try:
        DATA_DIR.mkdir(parents=True, exist_ok=True)
        PREFS_FILE.write_text(json.dumps(prefs, indent=2), encoding="utf-8")
    except Exception:
        pass


def ensure_physical_mic_ready(preferred_name: str = "") -> str:
    """Unmutes and ensures capture gain >= 90% on the physical laptop mic via CoreAudio."""
    try:
        import comtypes
        from comtypes import CLSCTX_ALL
        from pycaw.constants import EDataFlow
        from pycaw.pycaw import AudioUtilities, IAudioEndpointVolume

        comtypes.CoInitialize()
        try:
            with warnings.catch_warnings():
                warnings.simplefilter("ignore")
                all_devs = {d.id: d.FriendlyName for d in AudioUtilities.GetAllDevices() if d.id}
            enum = AudioUtilities.GetDeviceEnumerator()
            col = enum.EnumAudioEndpoints(EDataFlow.eCapture.value, 1)
            best_name = ""
            best_ep = None
            best_score = -999
            for i in range(col.GetCount()):
                dev = col.Item(i)
                did = dev.GetId()
                fname = all_devs.get(did, "")
                low = fname.lower()
                if not fname:
                    continue
                score = 0
                if preferred_name and preferred_name.lower() in low:
                    score += 200
                if any(k in low for k in ("microphone array", "realtek", "intel", "usb", "headset")):
                    score += 60
                if any(k in low for k in ("ivcam", "voice changer", "virtual", "stereo mix", "cable")):
                    score -= 150
                if score > best_score:
                    best_score = score
                    best_name = fname
                    best_ep = dev
            if best_ep is not None:
                ep = best_ep.Activate(IAudioEndpointVolume._iid_, CLSCTX_ALL, None).QueryInterface(IAudioEndpointVolume)
                if ep.GetMute():
                    ep.SetMute(0, None)
                if ep.GetMasterVolumeLevelScalar() < 0.90:
                    ep.SetMasterVolumeLevelScalar(0.92, None)
                return best_name
        finally:
            comtypes.CoUninitialize()
    except Exception:
        pass
    return preferred_name


def list_physical_sd_mics() -> list[tuple[int, str, int]]:
    """Returns [(device_idx, display_name, score)] prioritizing hardware mics & MME 16kHz-capable entries."""
    out: list[tuple[int, str, int]] = []
    try:
        devs = sd.query_devices()
        for idx, d in enumerate(devs):
            if d["max_input_channels"] <= 0:
                continue
            host = sd.query_hostapis(d["hostapi"])["name"]
            if host not in ("MME", "Windows WASAPI"):
                continue
            name = str(d["name"])
            low = name.lower()
            if "sound mapper" in low:
                continue
            score = 0
            if any(k in low for k in ("microphone array", "realtek", "intel", "usb", "headset", "blue", "hyperx")):
                score += 80
            if "microphone" in low:
                score += 15
            if host == "MME":
                score += 12  # MME supports 16kHz mono natively without WASAPI -9997 errors
            if any(k in low for k in ("ivcam", "voice changer", "virtual", "stereo mix", "vb-audio", "cable")):
                score -= 150
            out.append((idx, f"{name} [{host}]", score))
        out.sort(key=lambda x: x[2], reverse=True)
    except Exception:
        pass
    return out


def ensure_sfx_files() -> dict[str, Path]:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    specs = {
        "on": [(659.25, 0.06, 0.24), (987.77, 0.11, 0.20)],
        "ok": [(523.25, 0.06, 0.18), (659.25, 0.06, 0.18), (783.99, 0.12, 0.20)],
        "ufo": [(440.0, 0.07, 0.18), (554.37, 0.07, 0.18), (659.25, 0.14, 0.20)],
        "err": [(330.0, 0.09, 0.20), (246.94, 0.16, 0.20)],
    }
    paths: dict[str, Path] = {}
    sr = 22050
    for name, notes in specs.items():
        p = DATA_DIR / f"geanz_sfx_v2_{name}.wav"
        paths[name] = p
        if p.exists():
            continue
        frames = bytearray()
        for freq, dur, amp in notes:
            n_samp = int(sr * dur)
            for i in range(n_samp):
                t = i / sr
                env = math.sin(math.pi * min(1.0, t / 0.012)) * math.exp(-5.5 * t / max(0.04, dur))
                val = amp * env * (0.78 * math.sin(2 * math.pi * freq * t) + 0.22 * math.sin(4 * math.pi * freq * t))
                frames += struct.pack("<h", max(-32767, min(32767, int(val * 32767))))
        with wave.open(str(p), "wb") as wf:
            wf.setnchannels(1)
            wf.setsampwidth(2)
            wf.setframerate(sr)
            wf.writeframes(frames)
    return paths


def make_tray_icon() -> QIcon:
    pix = QPixmap(64, 64)
    pix.fill(Qt.GlobalColor.transparent)
    p = QPainter(pix)
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    grad = QRadialGradient(32, 32, 30)
    grad.setColorAt(0.0, QColor("#38BDF8"))
    grad.setColorAt(0.65, QColor("#0E1726"))
    grad.setColorAt(1.0, QColor(14, 23, 38, 0))
    p.setBrush(grad)
    p.setPen(QPen(QColor("#67E8F9"), 3))
    p.drawEllipse(6, 6, 52, 52)
    p.setPen(QPen(QColor("#EFF5FC"), 3))
    p.drawEllipse(21, 21, 22, 22)
    p.end()
    return QIcon(pix)


def ensure_backend_running() -> None:
    try:
        r = httpx.get(f"{_backend_url()}/api/live/state", verify=_tls_verify(), timeout=1.5)
        if r.status_code == 200:
            return
    except httpx.ReadTimeout:
        # Server is alive and currently busy serving a request; never spawn a duplicate
        return
    except Exception:
        pass
    if JARVIS_PYW.exists() and JARVIS_RUN.exists():
        try:
            subprocess.Popen(
                [str(JARVIS_PYW), str(JARVIS_RUN), "--no-browser", "--lan"],
                cwd=str(APP_DIR),
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0) | getattr(subprocess, "DETACHED_PROCESS", 0),
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                stdin=subprocess.DEVNULL,
            )
            # Poll readiness briefly so immediate voice uploads do not fail with ConnectError
            for _ in range(15):
                time.sleep(0.4)
                try:
                    chk = httpx.get(f"{_backend_url()}/api/live/state", verify=_tls_verify(), timeout=1.0)
                    if chk.status_code == 200:
                        return
                except httpx.ReadTimeout:
                    return
                except Exception:
                    continue
        except Exception:
            pass


def open_cockpit_window() -> None:
    edge_paths = [
        Path(r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe"),
        Path(r"C:\Program Files\Microsoft\Edge\Application\msedge.exe"),
        Path(r"C:\Program Files\Google\Chrome\Application\chrome.exe"),
    ]
    for exe in edge_paths:
        if exe.exists():
            try:
                subprocess.Popen(
                    [str(exe), f"--app={_backend_url()}", "--window-size=1280,820"],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                )
                return
            except Exception:
                pass
    import webbrowser
    webbrowser.open(_backend_url())


class ApiBridge(QObject):
    sse_event = Signal(dict)
    sse_status = Signal(bool)
    command_result = Signal(dict)
    command_error = Signal(str)
    voice_level = Signal(float)
    wake_triggered = Signal(str)
    capture_started = Signal(str)
    barge_in_requested = Signal()
    voice_finished = Signal(bytes)
    voice_aborted = Signal(str)
    wake_action = Signal(str)
    voice_file_ready = Signal(str)


class NeuralAudioEngine:
    """
    GitHub-inspired low-latency continuous audio loop:
      sounddevice (16kHz Mono Int16 + auto-resample fallback)
        -> Circular Ring Buffer (pre-roll 0.9s)
        -> openWakeWord ("hey_jarvis" ONNX, ~3ms / 80ms)
        -> Silero Pure ONNX VAD (0.22ms / 32ms)
        -> AGC Normalization before WAV upload
    """

    TARGET_SR = 16000
    FRAME_SAMPLES = 1280  # 80ms @ 16kHz (exact openWakeWord step)
    WAKE_GRAMMAR = json.dumps(
        [
            "hi gans", "hey gans", "hello gans", "okay gans",
            "hi geans", "hey geans", "hello geans", "okay geans",
            "hi jeans", "hey jeans", "hello jeans", "okay jeans", "high jeans",
            "hi genes", "hey genes", "hello genes", "okay genes",
            "hi gins", "hey gins", "hello gins",
            "hi jarvis", "hey jarvis", "okay jarvis",
            "[unk]",
        ]
    )
    WAKE_TRIGGERS = (
        "hi gans", "hey gans", "hello gans", "okay gans",
        "hi geans", "hey geans", "hello geans", "okay geans",
        "hi jeans", "hey jeans", "hello jeans", "okay jeans", "high jeans",
        "hi genes", "hey genes", "hello genes", "okay genes",
        "hi gins", "hey gins", "hello gins",
        "hi jarvis", "hey jarvis", "okay jarvis",
    )

    def __init__(self, bridge: ApiBridge) -> None:
        self.bridge = bridge
        self.hands_free = True
        self.preferred_mic = ""
        self.active_mic_label = ""
        self.tts_suppress_until = 0.0
        self._tts_playing = False
        self._tts_started_at = 0.0
        self._barge_streak = 0

        self._lock = threading.Lock()
        self._vad_lock = threading.Lock()
        self._stop_ev = threading.Event()
        self._wake_cooldown_until = 0.0
        self._mode = "wake"  # "wake" | "capture" | "paused"
        self._ring: deque[np.ndarray] = deque(maxlen=14)  # ~1.12s pre-roll
        self._captured: list[np.ndarray] = []
        self._cap_started = 0.0
        self._last_speech = 0.0
        self._heard_speech = False
        self._from_wake = False
        self._ambient_rms = 0.0015
        self._vad_tail = np.zeros(0, dtype=np.float32)

        self._vad_sess: Optional[ort.InferenceSession] = None
        self._vad_state = np.zeros((2, 1, 128), dtype=np.float32)
        self._vad_ctx = np.zeros((1, 64), dtype=np.float32)
        self._oww: Optional[WakeWordModel] = None
        self._vosk_model: Optional[VoskModel] = None
        self._vosk_rec: Optional[KaldiRecognizer] = None
        self._vosk_last_speech = 0.0
        self._vosk_partial_prev = ""
        self._vosk_partial_streak = 0

        self._stream: Optional[sd.InputStream] = None
        self._worker_thread: Optional[threading.Thread] = None
        self._raw_queue: deque[np.ndarray] = deque(maxlen=80)
        self._raw_cond = threading.Condition()
        self._input_sr = 16000

    def start(self, preferred_mic: str = "", hands_free: bool = True) -> None:
        self.preferred_mic = preferred_mic
        self.hands_free = hands_free
        self._stop_ev.clear()
        self._worker_thread = threading.Thread(target=self._run_loop, name="NeuralAudioWorker", daemon=True)
        self._worker_thread.start()

    def stop(self) -> None:
        self._stop_ev.set()
        with self._raw_cond:
            self._raw_cond.notify_all()
        if self._stream:
            try:
                self._stream.stop()
                self._stream.close()
            except Exception:
                pass
            self._stream = None

    def restart_mic(self, mic_label: str) -> None:
        self.preferred_mic = mic_label
        old_worker = self._worker_thread
        self.stop()
        if old_worker is not None and old_worker.is_alive():
            old_worker.join(timeout=2.5)
        self.start(mic_label, self.hands_free)

    def set_hands_free(self, enabled: bool) -> None:
        with self._lock:
            self.hands_free = bool(enabled)

    def set_tts_active(self, playing: bool, safety_sec: float = 45.0, tail_sec: float = 0.65) -> None:
        now = time.time()
        with self._lock:
            self._tts_playing = bool(playing)
            if playing:
                self._tts_started_at = now
                self._barge_streak = 0
                self.tts_suppress_until = now + max(1.0, float(safety_sec))
            else:
                self._barge_streak = 0
                self.tts_suppress_until = now + max(0.0, float(tail_sec))

    def suppress_wake_for(self, seconds: float) -> None:
        now = time.time()
        with self._lock:
            self.tts_suppress_until = max(self.tts_suppress_until, now + max(0.0, float(seconds)))

    def begin_manual_capture(self) -> tuple[bool, str]:
        if not self._stream or not self._stream.active:
            return False, "Mikrofon audio belum siap."
        with self._lock:
            self._tts_playing = False
            self._barge_streak = 0
            self.tts_suppress_until = 0.0
            self._mode = "capture"
            self._from_wake = False
            self._captured = list(self._ring)[-4:]
            self._cap_started = time.time()
            self._last_speech = self._cap_started
            self._heard_speech = False
            self._reset_vad()
        self.bridge.capture_started.emit(self.active_mic_label or "Realtek Mic")
        return True, self.active_mic_label or "Microphone"

    def finish_manual_capture(self) -> None:
        with self._lock:
            if self._mode != "capture":
                return
            chunks = list(self._captured)
            self._captured.clear()
            self._mode = "wake"
        self._finalize_and_emit(chunks, forced=True)

    def cancel_capture(self) -> None:
        with self._lock:
            self._captured.clear()
            self._mode = "wake"

    @property
    def is_capturing(self) -> bool:
        with self._lock:
            return self._mode == "capture"

    def _load_models(self) -> None:
        try:
            if SILERO_ONNX_PATH.exists():
                so = ort.SessionOptions()
                so.intra_op_num_threads = 1
                self._vad_sess = ort.InferenceSession(str(SILERO_ONNX_PATH), sess_options=so, providers=["CPUExecutionProvider"])
        except Exception:
            self._vad_sess = None
        try:
            self._vosk_model = VoskModel(model_name="vosk-model-small-en-us-0.15")
            self._vosk_rec = KaldiRecognizer(self._vosk_model, self.TARGET_SR, self.WAKE_GRAMMAR)
        except Exception:
            self._vosk_model = None
            self._vosk_rec = None
        try:
            self._oww = WakeWordModel(wakeword_models=["hey_jarvis"], inference_framework="onnx")
        except Exception:
            self._oww = None

    def _reset_vad(self) -> None:
        with self._vad_lock:
            self._vad_state = np.zeros((2, 1, 128), dtype=np.float32)
            self._vad_ctx = np.zeros((1, 64), dtype=np.float32)
            self._vad_tail = np.zeros(0, dtype=np.float32)

    def _vad_prob(self, pcm_i16: np.ndarray) -> float:
        """Runs Silero Pure ONNX VAD over all 512-sample windows in frame; returns max speech prob."""
        with self._vad_lock:
            if self._vad_sess is None or len(pcm_i16) == 0:
                rms = float(np.sqrt(np.mean((pcm_i16.astype(np.float32) / 32768.0) ** 2)))
                return min(1.0, rms * 120.0)

            # Gentle AGC lift down to quiet laptop mic signals (0.00018+) so soft speech triggers Silero cleanly
            f32 = pcm_i16.astype(np.float32) / 32768.0
            cur_rms = float(np.sqrt(np.mean(f32 * f32))) + 1e-8
            if 0.00018 < cur_rms < 0.06:
                gain = min(24.0, 0.055 / cur_rms)
                f32 = np.clip(f32 * gain, -1.0, 1.0)

            buf = np.concatenate([self._vad_tail, f32]) if len(self._vad_tail) else f32
            sr_arr = np.array(self.TARGET_SR, dtype=np.int64)
            max_p = 0.0
            pos = 0
            while pos + 512 <= len(buf):
                win = buf[pos : pos + 512].reshape(1, 512)
                inp = np.concatenate([self._vad_ctx, win], axis=1)
                self._vad_ctx = win[:, -64:]
                out, self._vad_state = self._vad_sess.run(None, {"input": inp, "state": self._vad_state, "sr": sr_arr})
                p = float(out[0][0])
                if p > max_p:
                    max_p = p
                pos += 512
            self._vad_tail = buf[pos:]
            return max_p

    def _pick_sd_device(self) -> tuple[Optional[int], int, str]:
        mics = list_physical_sd_mics()
        if not mics:
            return None, 16000, ""
        chosen_idx, chosen_label, _ = mics[0]
        if self.preferred_mic:
            for idx, lbl, _sc in mics:
                if self.preferred_mic.lower() in lbl.lower():
                    chosen_idx, chosen_label = idx, lbl
                    break
        info = sd.query_devices(chosen_idx)
        for sr in (16000, int(info.get("default_samplerate") or 44100), 44100, 48000):
            try:
                sd.check_input_settings(device=chosen_idx, samplerate=sr, channels=1, dtype="int16")
                return chosen_idx, sr, chosen_label
            except Exception:
                continue
        return chosen_idx, int(info.get("default_samplerate") or 44100), chosen_label

    def _open_stream(self) -> bool:
        dev_idx, sr, label = self._pick_sd_device()
        if dev_idx is None:
            return False
        self._input_sr = sr
        self.active_mic_label = label
        blocksize = max(512, int(round(sr * 0.08)))

        def callback(indata, frames, _tinfo, _status):
            if self._stop_ev.is_set():
                return
            arr = np.frombuffer(indata, dtype=np.int16).copy()
            with self._raw_cond:
                self._raw_queue.append(arr)
                self._raw_cond.notify()

        try:
            self._stream = sd.RawInputStream(
                device=dev_idx,
                samplerate=sr,
                channels=1,
                dtype="int16",
                blocksize=blocksize,
                callback=callback,
            )
            self._stream.start()
            return True
        except Exception:
            return False

    def _resample_to_16k(self, chunk: np.ndarray) -> np.ndarray:
        if self._input_sr == self.TARGET_SR or len(chunk) == 0:
            return chunk
        if _scipy_resample_poly is not None:
            try:
                frac = Fraction(self.TARGET_SR, int(self._input_sr)).limit_denominator(128)
                res = _scipy_resample_poly(chunk.astype(np.float32), frac.numerator, frac.denominator)
                return np.clip(res, -32768, 32767).astype(np.int16)
            except Exception:
                pass
        n_out = max(1, int(round(len(chunk) * self.TARGET_SR / self._input_sr)))
        x_old = np.linspace(0.0, 1.0, len(chunk), endpoint=False)
        x_new = np.linspace(0.0, 1.0, n_out, endpoint=False)
        return np.interp(x_new, x_old, chunk.astype(np.float32)).astype(np.int16)

    def _run_loop(self) -> None:
        self._load_models()
        if not self._open_stream():
            return
        carry = np.zeros(0, dtype=np.int16)

        while not self._stop_ev.is_set():
            raw_chunk = None
            with self._raw_cond:
                if not self._raw_queue:
                    self._raw_cond.wait(timeout=0.15)
                if self._raw_queue:
                    raw_chunk = self._raw_queue.popleft()
            if raw_chunk is None:
                continue

            pcm16 = self._resample_to_16k(raw_chunk)
            if len(carry):
                pcm16 = np.concatenate([carry, pcm16])
            pos = 0
            while pos + self.FRAME_SAMPLES <= len(pcm16):
                frame = pcm16[pos : pos + self.FRAME_SAMPLES]
                pos += self.FRAME_SAMPLES
                self._process_80ms_frame(frame)
            carry = pcm16[pos:]

    def _process_80ms_frame(self, frame: np.ndarray) -> None:
        f32 = frame.astype(np.float32) / 32768.0
        rms = float(np.sqrt(np.mean(f32 * f32)))
        # Perceptual meter response tuned for laptop mic arrays (0.0005 - 0.05 range)
        meter = min(1.0, (rms * 24.0) ** 0.72) if rms > 0.00035 else 0.0
        self.bridge.voice_level.emit(meter)

        now = time.time()
        emit_chunks = None
        wake_hit = False
        barge_hit = False

        with self._lock:
            self._ring.append(frame)
            mode = self._mode
            hf = self.hands_free
            tts_playing = self._tts_playing
            tts_started = self._tts_started_at
            suppress_until = self.tts_suppress_until

        if mode == "capture":
            prob = self._vad_prob(frame)
            is_speech = prob >= 0.24 or rms >= max(0.0038, self._ambient_rms * 2.4)
            with self._lock:
                self._captured.append(frame)
                elapsed = now - self._cap_started
                if is_speech and (not self._from_wake or elapsed >= 0.12):
                    self._heard_speech = True
                    self._last_speech = now
                silence_dur = now - self._last_speech
                if elapsed > 16.0 or (self._heard_speech and silence_dur >= 0.48 and elapsed >= 0.90):
                    emit_chunks = list(self._captured)
                    self._captured.clear()
                    self._mode = "wake"
                elif not self._heard_speech and elapsed >= 1.35 and self._from_wake:
                    # Fast finish if user spoke 1-breath command right inside wake pre-roll then stopped
                    pre_tail = np.concatenate(list(self._captured)) if self._captured else np.array([], dtype=np.int16)
                    pre_rms = float(np.sqrt(np.mean((pre_tail.astype(np.float32) / 32768.0) ** 2))) if len(pre_tail) else 0.0
                    if pre_rms >= max(0.004, self._ambient_rms * 2.4) and silence_dur >= 0.55:
                        emit_chunks = list(self._captured)
                        self._captured.clear()
                        self._mode = "wake"
                elif not self._heard_speech and elapsed >= 3.2:
                    tail = np.concatenate(list(self._captured[-18:])) if len(self._captured) >= 18 else np.array([], dtype=np.int16)
                    tail_rms = float(np.sqrt(np.mean((tail.astype(np.float32) / 32768.0) ** 2))) if len(tail) else 0.0
                    emit_chunks = list(self._captured) if (tail_rms > 0.00035 or rms > 0.0003) else []
                    self._captured.clear()
                    self._mode = "wake"

            if emit_chunks is not None:
                self._finalize_and_emit(emit_chunks, forced=False)
            return

        # Voice Barge-In: if assistant is speaking and user speaks clearly & loudly for >=240ms, interrupt immediately
        if tts_playing and hf and (now - tts_started >= 0.55):
            prob_barge = self._vad_prob(frame)
            if prob_barge >= 0.74 and rms >= max(0.016, self._ambient_rms * 5.0):
                with self._lock:
                    self._barge_streak += 1
                    if self._barge_streak >= 3:
                        barge_hit = True
                        self._tts_playing = False
                        self._barge_streak = 0
                        self.tts_suppress_until = 0.0
                        self._mode = "capture"
                        self._from_wake = False
                        self._captured = list(self._ring)[-6:]
                        self._cap_started = now
                        self._last_speech = now
                        self._heard_speech = True
                        self._reset_vad()
            else:
                with self._lock:
                    self._barge_streak = 0
            if barge_hit:
                self.bridge.barge_in_requested.emit()
                self.bridge.capture_started.emit(self.active_mic_label or "Realtek Mic")
            return

        # Track ambient floor calmly while idle
        prob_idle = self._vad_prob(frame)
        if prob_idle < 0.18 and not tts_playing:
            self._ambient_rms = max(0.0003, min(0.02, self._ambient_rms * 0.96 + rms * 0.04))

        # Always-On Dual Wake Detection ("Hai Geanz / Hey Geanz" via Silero-gated Vosk + gated "Hey Jarvis" ONNX)
        if hf and not tts_playing and now >= suppress_until and now >= self._wake_cooldown_until:
            norm_in = frame
            if 0.00025 < rms < 0.04:
                boost = min(20.0, 0.048 / rms)
                norm_in = np.clip(frame.astype(np.float32) * boost, -32767, 32767).astype(np.int16)

            speech_gate = prob_idle >= 0.36 and rms >= max(0.0035, self._ambient_rms * 2.2)
            if self._vosk_rec is not None:
                if speech_gate:
                    self._vosk_last_speech = now
                if now - self._vosk_last_speech <= 0.65:
                    accepted = self._vosk_rec.AcceptWaveform(norm_in.tobytes())
                    txt_chk = ""
                    if accepted:
                        txt_chk = json.loads(self._vosk_rec.Result()).get("text", "")
                        self._vosk_partial_prev = ""
                        self._vosk_partial_streak = 0
                    else:
                        txt_chk = json.loads(self._vosk_rec.PartialResult()).get("partial", "")
                        if txt_chk and txt_chk == self._vosk_partial_prev:
                            self._vosk_partial_streak += 1
                        else:
                            self._vosk_partial_prev = txt_chk
                            self._vosk_partial_streak = 1 if txt_chk else 0
                    matched_trig = any(trig in txt_chk for trig in self.WAKE_TRIGGERS) if txt_chk else False
                    if matched_trig and speech_gate and (accepted or self._vosk_partial_streak >= 2):
                        wake_hit = True
                        self._vosk_rec.Reset()
                        self._vosk_partial_prev = ""
                        self._vosk_partial_streak = 0
                elif now - self._vosk_last_speech > 2.0:
                    self._vosk_rec.Reset()
                    self._vosk_partial_prev = ""
                    self._vosk_partial_streak = 0

            if not wake_hit and self._oww is not None and speech_gate:
                scores = self._oww.predict(norm_in)
                if float(scores.get("hey_jarvis", 0.0)) >= 0.56:
                    wake_hit = True
                    self._oww.reset()

            if wake_hit:
                self._wake_cooldown_until = now + 2.8
                with self._lock:
                    self._mode = "capture"
                    self._from_wake = True
                    self._captured = list(self._ring)[-10:]
                    self._cap_started = now
                    self._last_speech = now
                    self._heard_speech = False
                    self._reset_vad()

        if wake_hit:
            self.bridge.wake_triggered.emit(self.active_mic_label or "Realtek Mic")

    def _finalize_and_emit(self, chunks: list[np.ndarray], forced: bool) -> None:
        if not chunks:
            self.bridge.voice_aborted.emit("Tidak terdengar ucapan. Ucapkan 'Hai Geanz' atau tekan Ctrl+Alt+Space.")
            return
        audio = np.concatenate(chunks)
        if len(audio) < 4800:  # < 0.3s
            self.bridge.voice_aborted.emit("Suara terlalu pendek.")
            return

        f = audio.astype(np.float32) / 32768.0
        peak = float(np.max(np.abs(f)))
        if peak < 0.00035 and not forced:
            self.bridge.voice_aborted.emit("Mikrofon tidak menangkap suara. Coba cek posisi mic atau tekan Ctrl+Alt+Space.")
            return

        # Automatic Gain Control (AGC): normalize desk speech cleanly before Gemini
        if peak > 0.0002:
            target_peak = 0.70
            gain = min(24.0, target_peak / peak)
            f = np.clip(f * gain, -0.98, 0.98)
        pcm_out = (f * 32767.0).astype(np.int16)

        buf = io.BytesIO()
        with wave.open(buf, "wb") as wf:
            wf.setnchannels(1)
            wf.setsampwidth(2)
            wf.setframerate(self.TARGET_SR)
            wf.writeframes(pcm_out.tobytes())
        wav_bytes = buf.getvalue()
        if len(wav_bytes) < 2048:
            self.bridge.voice_aborted.emit("Audio kosong.")
            return
        self.bridge.voice_finished.emit(wav_bytes)


class SseClientThread(threading.Thread):
    """Persistent Server-Sent Events subscriber so HUD reacts instantly with zero polling lag."""

    def __init__(self, bridge: ApiBridge) -> None:
        super().__init__(name="GeanzSSE", daemon=True)
        self.bridge = bridge
        self._stop = threading.Event()

    def stop(self) -> None:
        self._stop.set()

    def run(self) -> None:
        stream_timeout = httpx.Timeout(connect=3.0, read=25.0, write=5.0, pool=5.0)
        while not self._stop.is_set():
            try:
                with httpx.stream("GET", f"{_backend_url()}/api/events", headers=_hud_headers(), verify=_tls_verify(), timeout=stream_timeout) as resp:
                    if resp.status_code != 200:
                        self.bridge.sse_status.emit(False)
                        time.sleep(1.5)
                        continue
                    self.bridge.sse_status.emit(True)
                    for line in resp.iter_lines():
                        if self._stop.is_set():
                            break
                        if not line or not line.startswith("data:"):
                            continue
                        raw = line[5:].strip()
                        if not raw:
                            continue
                        try:
                            self.bridge.sse_event.emit(json.loads(raw))
                        except Exception:
                            pass
            except Exception:
                self.bridge.sse_status.emit(False)
                time.sleep(1.5)


class AuroraEdgeOverlay(QWidget):
    """Click-through screen-edge ambient glow + status pill."""

    def __init__(self) -> None:
        super().__init__()
        self.phase = "idle"
        self.rms = 0.0
        self.tick = 0.0
        self.banner_text = ""
        self.setWindowFlags(
            Qt.WindowType.FramelessWindowHint
            | Qt.WindowType.WindowStaysOnTopHint
            | Qt.WindowType.Tool
            | Qt.WindowType.WindowTransparentForInput
        )
        self.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground, True)
        self.setAttribute(Qt.WidgetAttribute.WA_TransparentForMouseEvents, True)
        self.setAttribute(Qt.WidgetAttribute.WA_ShowWithoutActivating, True)

        screen = QApplication.primaryScreen()
        if screen:
            self.setGeometry(screen.geometry())

        self._anim_timer = QTimer(self)
        self._anim_timer.setInterval(33)
        self._anim_timer.timeout.connect(self._step)

    def showEvent(self, event) -> None:
        super().showEvent(event)
        try:
            hwnd = int(self.winId())
            ex = ctypes.windll.user32.GetWindowLongW(hwnd, GWL_EXSTYLE)
            ctypes.windll.user32.SetWindowLongW(
                hwnd, GWL_EXSTYLE, ex | WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE
            )
        except Exception:
            pass

    def set_effect(self, phase: str, banner_text: str = "") -> None:
        self.phase = phase
        self.banner_text = banner_text
        if phase in ("listening", "transcribing", "thinking", "executing", "ufo_running", "speaking"):
            if not self.isVisible():
                screen = QApplication.primaryScreen()
                if screen:
                    self.setGeometry(screen.geometry())
                self.show()
            if not self._anim_timer.isActive():
                self._anim_timer.start()
        else:
            self._anim_timer.stop()
            self.hide()

    def set_rms(self, level: float) -> None:
        self.rms = self.rms * 0.55 + level * 0.45

    def _step(self) -> None:
        self.tick += 0.065
        self.update()

    def paintEvent(self, _event) -> None:
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        w, h = self.width(), self.height()
        c1_hex, c2_hex, _ = PHASE_COLORS.get(self.phase, PHASE_COLORS["idle"])
        c1, c2 = QColor(c1_hex), QColor(c2_hex)
        pulse = 0.55 + 0.45 * math.sin(self.tick * 2.2)
        energy = min(1.0, self.rms * 1.15)
        alpha_edge = int(42 + 44 * pulse + 65 * energy)
        depth = int(28 + 18 * energy)

        for x0, y0, x1, y1, rx, ry, rw, rh, col, scale in [
            (0, 0, 0, depth, 0, 0, w, depth, c1, 1.0),
            (0, h, 0, h - depth, 0, h - depth, w, depth, c2, 1.0),
            (0, 0, depth, 0, 0, 0, depth, h, c1, 0.85),
            (w, 0, w - depth, 0, w - depth, 0, depth, h, c2, 0.85),
        ]:
            g = QLinearGradient(x0, y0, x1, y1)
            g.setColorAt(0.0, QColor(col.red(), col.green(), col.blue(), int(alpha_edge * scale)))
            g.setColorAt(1.0, QColor(col.red(), col.green(), col.blue(), 0))
            p.fillRect(rx, ry, rw, rh, g)

        con = QConicalGradient(w / 2.0, h / 2.0, (self.tick * 58.0) % 360.0)
        con.setColorAt(0.0, QColor(c1.red(), c1.green(), c1.blue(), int(175 + 60 * energy)))
        con.setColorAt(0.14, QColor(c2.red(), c2.green(), c2.blue(), 40))
        con.setColorAt(0.5, QColor(c1.red(), c1.green(), c1.blue(), 12))
        con.setColorAt(0.86, QColor(c2.red(), c2.green(), c2.blue(), 40))
        con.setColorAt(1.0, QColor(c1.red(), c1.green(), c1.blue(), int(175 + 60 * energy)))
        p.setPen(QPen(con, 3.0))
        p.setBrush(Qt.BrushStyle.NoBrush)
        p.drawRoundedRect(QRectF(2, 2, w - 4, h - 4), 10, 10)

        if self.banner_text:
            bw = min(560, max(260, len(self.banner_text) * 8 + 56))
            bx = (w - bw) // 2
            by = 92
            pill = QRectF(bx, by, bw, 32)
            p.setPen(QPen(QColor(c1.red(), c1.green(), c1.blue(), 160), 1.2))
            p.setBrush(QColor(7, 11, 18, 215))
            p.drawRoundedRect(pill, 16, 16)
            p.setPen(QColor("#EFF5FC"))
            p.setFont(QFont("Segoe UI", 9, QFont.Weight.DemiBold))
            p.drawText(pill, Qt.AlignmentFlag.AlignCenter, self.banner_text)


class NeuralOrbWidget(QWidget):
    clicked = Signal()

    def __init__(self) -> None:
        super().__init__()
        self.setFixedSize(56, 56)
        self.setCursor(QCursor(Qt.CursorShape.PointingHandCursor))
        self.phase = "idle"
        self.rms = 0.0
        self.t = 0.0
        self._hover = False
        self._timer = QTimer(self)
        self._timer.setInterval(26)
        self._timer.timeout.connect(self._advance)
        self._timer.start()

    def set_phase(self, phase: str) -> None:
        self.phase = phase
        self.update()

    def set_rms(self, rms: float) -> None:
        self.rms = self.rms * 0.40 + rms * 0.60

    def _advance(self) -> None:
        self.t += 0.11 if self.phase != "idle" else 0.045
        self.update()

    def enterEvent(self, _e) -> None:
        self._hover = True

    def leaveEvent(self, _e) -> None:
        self._hover = False

    def mousePressEvent(self, e) -> None:
        if e.button() == Qt.MouseButton.LeftButton:
            self.clicked.emit()

    def paintEvent(self, _event) -> None:
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        cx, cy = self.width() / 2.0, self.height() / 2.0
        c1_hex, c2_hex, c3_hex = PHASE_COLORS.get(self.phase, PHASE_COLORS["idle"])
        c1, c2, c3 = QColor(c1_hex), QColor(c2_hex), QColor(c3_hex)
        amp = self.rms if self.phase in ("listening", "wake_ready", "idle") else (0.3 + 0.18 * math.sin(self.t * 3.0))

        halo = QRadialGradient(cx, cy, 27)
        halo.setColorAt(0.0, QColor(c1.red(), c1.green(), c1.blue(), int(85 + 125 * amp)))
        halo.setColorAt(0.7, QColor(c2.red(), c2.green(), c2.blue(), int(30 + 70 * amp)))
        halo.setColorAt(1.0, QColor(0, 0, 0, 0))
        p.setBrush(halo)
        p.setPen(Qt.PenStyle.NoPen)
        p.drawEllipse(QRectF(1, 1, 54, 54))

        ring_path = QPainterPath()
        pts = 36
        base_r = 18.5 + (1.8 if self._hover else 0.0)
        for i in range(pts + 1):
            ang = (i / pts) * 2.0 * math.pi
            wave_off = (1.2 + 5.2 * amp) * math.sin(ang * 4.0 + self.t * 3.2) * math.cos(ang * 2.0 - self.t * 1.9)
            r = base_r + wave_off
            x = cx + r * math.cos(ang)
            y = cy + r * math.sin(ang)
            if i == 0:
                ring_path.moveTo(x, y)
            else:
                ring_path.lineTo(x, y)
        ring_path.closeSubpath()

        con = QConicalGradient(cx, cy, (self.t * 50.0) % 360.0)
        con.setColorAt(0.0, c1)
        con.setColorAt(0.5, c2)
        con.setColorAt(1.0, c3)
        p.setPen(QPen(con, 2.2))
        p.setBrush(QColor(8, 13, 22, 238))
        p.drawPath(ring_path)

        # Outer 20-tick micro-equalizer & inner gyroscope arc
        p.setPen(QPen(QColor(c1.red(), c1.green(), c1.blue(), 110), 1.3))
        for ti in range(20):
            ang = (ti / 20.0) * 2.0 * math.pi + self.t * 0.25
            tlen = 2.0 + (3.8 * amp) * (0.5 + 0.5 * math.sin(self.t * 4.0 + ti))
            p.drawLine(
                int(cx + 22.0 * math.cos(ang)),
                int(cy + 22.0 * math.sin(ang)),
                int(cx + (22.0 + tlen) * math.cos(ang)),
                int(cy + (22.0 + tlen) * math.sin(ang)),
            )
        p.setPen(QPen(QColor(c3.red(), c3.green(), c3.blue(), 150), 1.4))
        p.setBrush(Qt.BrushStyle.NoBrush)
        p.drawArc(QRectF(cx - 12.5, cy - 12.5, 25.0, 25.0), int((-self.t * 95.0) % 360) * 16, 210 * 16)

        if self.phase == "listening" or amp > 0.14:
            p.setPen(Qt.PenStyle.NoPen)
            p.setBrush(c3)
            for idx, dx in enumerate((-7, 0, 7)):
                bh = 5.0 + 13.0 * amp * (1.0 if idx == 1 else 0.72) + 1.8 * abs(math.sin(self.t * 5 + idx))
                p.drawRoundedRect(QRectF(cx + dx - 1.6, cy - bh / 2.0, 3.2, bh), 1.6, 1.6)
        else:
            core_r = 6.0 + 2.0 * math.sin(self.t * 2.2)
            cg = QRadialGradient(cx, cy, core_r * 1.8)
            cg.setColorAt(0.0, QColor("#FFFFFF"))
            cg.setColorAt(0.5, c1)
            cg.setColorAt(1.0, QColor(c2.red(), c2.green(), c2.blue(), 0))
            p.setBrush(cg)
            p.setPen(Qt.PenStyle.NoPen)
            p.drawEllipse(QRectF(cx - core_r * 1.6, cy - core_r * 1.6, core_r * 3.2, core_r * 3.2))


class GeanzDesktopBar(QWidget):
    def __init__(self) -> None:
        super().__init__()
        self.prefs = load_prefs()
        self.sfx_paths = ensure_sfx_files()
        ensure_physical_mic_ready(self.prefs.get("mic_name", ""))

        self.bridge = ApiBridge()
        self.audio = NeuralAudioEngine(self.bridge)
        self.sse = SseClientThread(self.bridge)
        self.overlay = AuroraEdgeOverlay()

        self._dragging = False
        self._drag_offset = QPoint()
        self._last_voice_seq = 0
        self._hotkey_registered = False

        self.player = QMediaPlayer(self)
        self.audio_out = QAudioOutput(self)
        self.audio_out.setMuted(False)
        self.audio_out.setVolume(1.0)
        self.player.setAudioOutput(self.audio_out)
        self.player.playbackStateChanged.connect(self._on_playback_state)
        self.player.errorOccurred.connect(self._on_player_error)
        self._current_reply_text = ""
        self._used_http_fallback = False
        self._switching_audio = False

        self._sfx: dict[str, QSoundEffect] = {}
        for k, p in self.sfx_paths.items():
            eff = QSoundEffect(self)
            eff.setSource(QUrl.fromLocalFile(str(p)))
            eff.setVolume(0.45)
            self._sfx[k] = eff

        self._build_ui()
        self._build_tray()
        self._connect_signals()
        self._place_window()
        self._register_global_hotkey()

        self.audio.start(self.prefs.get("mic_name", ""), bool(self.prefs.get("hands_free", True)))
        self.sse.start()

    def _build_ui(self) -> None:
        flags = Qt.WindowType.FramelessWindowHint | Qt.WindowType.Tool
        if self.prefs.get("always_on_top", True):
            flags |= Qt.WindowType.WindowStaysOnTopHint
        self.setWindowFlags(flags)
        self.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground, True)
        self.setFixedWidth(736)
        self.setMinimumHeight(88)

        root = QVBoxLayout(self)
        root.setContentsMargins(8, 8, 8, 8)
        root.setSpacing(6)

        self.shell = QFrame()
        self.shell.setObjectName("ObsidianShell")
        self.shell.setStyleSheet(
            """
            QFrame#ObsidianShell {
                background: qlineargradient(x1:0, y1:0, x2:1, y2:1, stop:0 rgba(8, 13, 24, 240), stop:1 rgba(13, 22, 38, 236));
                border: 1px solid rgba(56, 189, 248, 0.36);
                border-radius: 22px;
            }
            QLabel#Brand { color: #F1F5F9; font-family: 'Segoe UI Variable', 'Segoe UI'; font-size: 10pt; font-weight: 700; background: transparent; }
            QLabel#SubStatus { color: #22D3EE; font-family: 'Cascadia Code', 'Consolas', monospace; font-size: 8.2pt; background: transparent; }
            QLabel#SkillPill {
                color: #67E8F9;
                background: rgba(34, 211, 238, 0.14);
                border: 1px solid rgba(34, 211, 238, 0.36);
                border-radius: 9px;
                padding: 2px 8px;
                font-family: 'Segoe UI Variable', 'Segoe UI';
                font-size: 7.7pt;
                font-weight: 700;
            }
            QProgressBar#MicMeter {
                background: rgba(148, 163, 184, 0.14);
                border: none;
                border-radius: 2px;
                max-height: 3px;
                min-height: 3px;
            }
            QProgressBar#MicMeter::chunk {
                background: qlineargradient(x1:0, y1:0, x2:1, y2:0, stop:0 #22D3EE, stop:1 #10B981);
                border-radius: 2px;
            }
            QLineEdit#CmdInput {
                background: rgba(12, 20, 34, 225);
                color: #F1F5F9;
                border: 1px solid rgba(148, 179, 219, 0.22);
                border-radius: 15px;
                padding: 7px 14px;
                font-size: 9.6pt;
                font-family: 'Segoe UI Variable', 'Segoe UI';
            }
            QLineEdit#CmdInput:focus { border: 1px solid rgba(34, 211, 238, 0.78); }
            QPushButton#ModeBtn, QPushButton#IconBtn, QPushButton#CockpitBtn, QPushButton#StopBtn, QPushButton#HfBtn {
                background: rgba(18, 28, 46, 220);
                color: #CBD5E1;
                border: 1px solid rgba(148, 179, 219, 0.20);
                border-radius: 13px;
                padding: 6px 9px;
                font-size: 8.1pt;
                font-weight: 700;
            }
            QPushButton#ModeBtn:hover, QPushButton#IconBtn:hover, QPushButton#CockpitBtn:hover, QPushButton#HfBtn:hover {
                border-color: #38BDF8;
                color: #EFF5FC;
                background: rgba(24, 41, 66, 240);
            }
            QPushButton#HfBtn:checked {
                background: rgba(16, 185, 129, 0.22);
                color: #6EE7B7;
                border-color: rgba(52, 211, 153, 0.55);
            }
            QPushButton#CockpitBtn {
                background: rgba(14, 165, 233, 0.18);
                color: #7DD3FC;
                border-color: rgba(56, 189, 248, 0.42);
            }
            QPushButton#StopBtn {
                background: rgba(239, 68, 68, 0.22);
                color: #FCA5A5;
                border-color: rgba(248, 113, 113, 0.45);
            }
            QFrame#Drawer {
                background: rgba(9, 15, 27, 234);
                border: 1px solid rgba(56, 189, 248, 0.22);
                border-radius: 18px;
            }
            QLabel#ReplyText {
                color: #E2E8F0;
                font-family: 'Segoe UI Variable', 'Segoe UI';
                font-size: 9.6pt;
                background: transparent;
            }
            """
        )

        shell_lay = QVBoxLayout(self.shell)
        shell_lay.setContentsMargins(12, 9, 14, 9)
        shell_lay.setSpacing(7)

        top_row = QHBoxLayout()
        top_row.setSpacing(7)

        self.orb = NeuralOrbWidget()
        self.orb.setToolTip("Katakan 'Hai Geanz' kapan saja, klik Orb, atau tekan Ctrl+Alt+Space")
        top_row.addWidget(self.orb)

        mid_col = QVBoxLayout()
        mid_col.setSpacing(3)
        hdr_row = QHBoxLayout()
        hdr_row.setSpacing(8)
        self.brand_lbl = QLabel("GEANZ Studio")
        self.brand_lbl.setObjectName("Brand")
        self.skill_pill = QLabel("Santai")
        self.skill_pill.setObjectName("SkillPill")
        self.status_lbl = QLabel(self._idle_status_text())
        self.status_lbl.setObjectName("SubStatus")
        hdr_row.addWidget(self.brand_lbl)
        hdr_row.addWidget(self.skill_pill)
        hdr_row.addWidget(self.status_lbl, 1)
        mid_col.addLayout(hdr_row)

        self.cmd_input = QLineEdit()
        self.cmd_input.setObjectName("CmdInput")
        self.cmd_input.setMinimumWidth(235)
        self.cmd_input.setPlaceholderText("Katakan 'Hai Geanz ...' atau ketik perintah...")
        mid_col.addWidget(self.cmd_input)

        self.mic_meter = QProgressBar()
        self.mic_meter.setObjectName("MicMeter")
        self.mic_meter.setRange(0, 100)
        self.mic_meter.setValue(0)
        self.mic_meter.setTextVisible(False)
        mid_col.addWidget(self.mic_meter)
        top_row.addLayout(mid_col, 1)

        self.hf_btn = QPushButton("Hai Geanz")
        self.hf_btn.setObjectName("HfBtn")
        self.hf_btn.setCheckable(True)
        self.hf_btn.setChecked(bool(self.prefs.get("hands_free", True)))
        self.hf_btn.setToolTip("Aktifkan/nonaktifkan deteksi suara hands-free 'Hai Geanz'")
        top_row.addWidget(self.hf_btn)

        self.mode_btn = QPushButton(self._mode_label())
        self.mode_btn.setObjectName("ModeBtn")
        self.mode_btn.setMinimumWidth(54)
        self.mode_btn.setToolTip("Ganti mode: AUTO / GODMODE / UFO³ / JARVIS")
        top_row.addWidget(self.mode_btn)

        self.stop_btn = QPushButton("Stop")
        self.stop_btn.setObjectName("StopBtn")
        self.stop_btn.hide()
        top_row.addWidget(self.stop_btn)

        self.cockpit_btn = QPushButton("Cockpit")
        self.cockpit_btn.setObjectName("CockpitBtn")
        self.cockpit_btn.setMinimumWidth(64)
        top_row.addWidget(self.cockpit_btn)

        self.more_btn = QPushButton("Opsi")
        self.more_btn.setObjectName("IconBtn")
        self.more_btn.setMinimumWidth(44)
        top_row.addWidget(self.more_btn)

        shell_lay.addLayout(top_row)

        self.drawer = QFrame()
        self.drawer.setObjectName("Drawer")
        d_lay = QVBoxLayout(self.drawer)
        d_lay.setContentsMargins(12, 9, 12, 9)
        d_lay.setSpacing(4)
        self.transcript_lbl = QLabel("")
        self.transcript_lbl.setStyleSheet("color: #7DD3FC; font-size: 8.3pt; font-family: 'Consolas', monospace; background: transparent;")
        self.reply_lbl = QLabel("")
        self.reply_lbl.setObjectName("ReplyText")
        self.reply_lbl.setWordWrap(True)
        d_lay.addWidget(self.transcript_lbl)
        d_lay.addWidget(self.reply_lbl)

        btn_row = QHBoxLayout()
        btn_row.setSpacing(6)
        for label, cmd in [
            ("Status Laptop", "status"),
            ("Analisa Layar", "jelaskan layar ini"),
            ("Putar Lofi", "putar lagu lofi chill"),
            ("Bersih RAM", "bersihkan ram"),
            ("Tutup", "__hide__"),
        ]:
            b = QPushButton(label)
            b.setObjectName("IconBtn")
            b.clicked.connect(lambda _c=False, c=cmd: self._quick_action(c))
            btn_row.addWidget(b)
        d_lay.addLayout(btn_row)
        self.drawer.hide()
        shell_lay.addWidget(self.drawer)
        root.addWidget(self.shell)

    def _build_tray(self) -> None:
        self.tray = QSystemTrayIcon(make_tray_icon(), self)
        self.tray.setToolTip("GEANZ × UFO³ Voice Assistant")
        menu = QMenu()
        a_voice = QAction("Bicara Sekarang (Ctrl+Alt+Space)", self)
        a_voice.triggered.connect(self.toggle_voice)
        a_show = QAction("Tampilkan / Sembunyikan HUD", self)
        a_show.triggered.connect(self._toggle_visible)
        a_cockpit = QAction("Buka Web Cockpit", self)
        a_cockpit.triggered.connect(open_cockpit_window)
        a_top = QAction("Selalu di Atas Layar", self)
        a_top.setCheckable(True)
        a_top.setChecked(bool(self.prefs.get("always_on_top", True)))
        a_top.triggered.connect(self._toggle_always_on_top)
        a_exit = QAction("Tutup HUD Saja", self)
        a_exit.triggered.connect(self._quit_clean)
        a_exit_all = QAction("Matikan GEANZ Total (Stop Semua)", self)
        a_exit_all.triggered.connect(self._quit_all_geanz)
        menu.addAction(a_voice)
        menu.addAction(a_show)
        menu.addAction(a_cockpit)
        menu.addSeparator()
        menu.addAction(a_top)
        menu.addSeparator()
        menu.addAction(a_exit)
        menu.addAction(a_exit_all)
        self.tray.setContextMenu(menu)
        self.tray.activated.connect(self._on_tray_click)
        self.tray.show()

    def _connect_signals(self) -> None:
        self.orb.clicked.connect(self.toggle_voice)
        self.cmd_input.returnPressed.connect(self._send_text_command)
        self.hf_btn.clicked.connect(self._toggle_hands_free)
        self.mode_btn.clicked.connect(self._cycle_mode)
        self.stop_btn.clicked.connect(self._cancel_ufo)
        self.cockpit_btn.clicked.connect(open_cockpit_window)
        self.more_btn.clicked.connect(self._show_more_menu)

        self.bridge.voice_level.connect(self._on_voice_level)
        self.bridge.wake_triggered.connect(self._on_wake_triggered)
        self.bridge.capture_started.connect(self._on_capture_started)
        self.bridge.voice_finished.connect(self._on_audio_captured)
        self.bridge.voice_aborted.connect(self._on_voice_aborted)
        self.bridge.barge_in_requested.connect(self._on_barge_in)
        self.bridge.command_result.connect(self._on_command_result)
        self.bridge.command_error.connect(self._on_command_error)
        self.bridge.sse_event.connect(self._on_sse_event)
        self.bridge.sse_status.connect(self._on_sse_status)
        self.bridge.wake_action.connect(self._on_wake_action)
        self.bridge.voice_file_ready.connect(self._play_cached_voice_file)

    def _idle_status_text(self) -> str:
        return "SIAP · Ucapkan 'Hai Geanz' / Ctrl+Alt+Space" if self.prefs.get("hands_free", True) else "SIAP · Klik Orb / Ctrl+Alt+Space"

    def _idle_phase_name(self) -> str:
        return "wake_ready" if self.prefs.get("hands_free", True) else "idle"

    def _place_window(self) -> None:
        screen = QApplication.primaryScreen()
        geo = screen.geometry() if screen else QRect(0, 0, 1920, 1080)
        x = self.prefs.get("x")
        y = self.prefs.get("y")
        if x is None or y is None:
            x = geo.x() + (geo.width() - self.width()) // 2
            y = geo.y() + 132
        x = max(geo.x() + 12, min(geo.right() - self.width() - 12, int(x)))
        y = max(geo.y() + 12, min(geo.bottom() - 100, int(y)))
        self.move(x, y)

    def _register_global_hotkey(self) -> None:
        try:
            hwnd = int(self.winId())
            if ctypes.windll.user32.RegisterHotKey(hwnd, 1, MOD_CONTROL | MOD_ALT, VK_SPACE):
                self._hotkey_registered = True
                return
            if ctypes.windll.user32.RegisterHotKey(hwnd, 2, MOD_CONTROL | MOD_SHIFT, VK_G):
                self._hotkey_registered = True
        except Exception:
            pass

    def nativeEvent(self, eventType, message):
        try:
            if eventType in (b"windows_generic_MSG", b"windows_dispatcher_MSG"):
                msg = ctypes.wintypes.MSG.from_address(int(message))
                if msg.message == WM_HOTKEY:
                    self.toggle_voice()
                    return True, 0
        except Exception:
            pass
        return super().nativeEvent(eventType, message)

    def mousePressEvent(self, e) -> None:
        if e.button() == Qt.MouseButton.LeftButton:
            self._dragging = True
            self._drag_offset = e.globalPosition().toPoint() - self.frameGeometry().topLeft()

    def mouseMoveEvent(self, e) -> None:
        if self._dragging and (e.buttons() & Qt.MouseButton.LeftButton):
            self.move(e.globalPosition().toPoint() - self._drag_offset)

    def mouseReleaseEvent(self, _e) -> None:
        if self._dragging:
            self._dragging = False
            self.prefs["x"] = self.x()
            self.prefs["y"] = self.y()
            save_prefs(self.prefs)

    def _mode_label(self) -> str:
        m = self.prefs.get("mode", "auto")
        return {"auto": "AUTO", "godmode": "GOD", "ufo": "UFO³", "jarvis": "JARVIS"}.get(m, "AUTO")

    def _play_sfx(self, name: str) -> None:
        if not self.prefs.get("sfx", True):
            return
        eff = self._sfx.get(name)
        if eff:
            eff.play()

    def _toggle_hands_free(self, checked: bool) -> None:
        self.prefs["hands_free"] = bool(checked)
        save_prefs(self.prefs)
        self.audio.set_hands_free(bool(checked))
        if not self.audio.is_capturing:
            self._set_phase_visuals(self._idle_phase_name(), self._idle_status_text())

    def _cycle_mode(self) -> None:
        order = ["auto", "godmode", "ufo", "jarvis"]
        cur = self.prefs.get("mode", "auto")
        nxt = order[(order.index(cur) + 1) % len(order)] if cur in order else "auto"
        self.prefs["mode"] = nxt
        save_prefs(self.prefs)
        self.mode_btn.setText(self._mode_label())
        self._post_phase(mode=nxt, title="Ganti Mode", detail=f"Mode aktif: {nxt.upper()}")
        self._play_sfx("ufo" if nxt == "ufo" else "ok")

    def _show_more_menu(self) -> None:
        menu = QMenu(self)
        menu.setStyleSheet(
            "QMenu { background: #0E1522; color: #EFF5FC; border: 1px solid #24344D; border-radius: 8px; padding: 6px; }"
            "QMenu::item:selected { background: #1D344E; }"
        )
        mic_menu = menu.addMenu("Pilih Mikrofon")
        cur_mic = self.audio.active_mic_label
        for _idx, label, _sc in list_physical_sd_mics():
            act = QAction(label, self)
            act.setCheckable(True)
            act.setChecked(label == cur_mic)
            act.triggered.connect(lambda _c=False, dn=label: self._select_mic(dn))
            mic_menu.addAction(act)

        voice_menu = menu.addMenu("Pilih Suara (Edge / Piper / Kokoro)")
        voice_choices = [
            ("id-ID-GadisNeural", "Edge Gadis (ID Online + Fallback Piper)"),
            ("id-ID-ArdiNeural", "Edge Ardi Pria (ID Online + Fallback Piper)"),
            ("piper:id_ID-news_tts-medium", "Piper Neural ID (Indonesia 100% Offline)"),
            ("kokoro:af_heart", "Kokoro-82M Heart (Studio Neural Offline)"),
            ("kokoro:af_bella", "Kokoro-82M Bella (Warm Offline)"),
            ("kokoro:am_adam", "Kokoro-82M Adam (Male Offline)"),
        ]
        cur_voice = self.prefs.get("voice_name", "id-ID-GadisNeural")
        for vid, vlabel in voice_choices:
            vact = QAction(vlabel, self)
            vact.setCheckable(True)
            vact.setChecked(cur_voice == vid)
            vact.triggered.connect(lambda _c=False, v_id=vid, v_lbl=vlabel: self._select_voice(v_id, v_lbl))
            voice_menu.addAction(vact)

        a_sfx = QAction("Efek Suara HUD", self)
        a_sfx.setCheckable(True)
        a_sfx.setChecked(bool(self.prefs.get("sfx", True)))
        a_sfx.triggered.connect(self._toggle_sfx)
        menu.addAction(a_sfx)

        a_top = QAction("Selalu di Atas Layar", self)
        a_top.setCheckable(True)
        a_top.setChecked(bool(self.prefs.get("always_on_top", True)))
        a_top.triggered.connect(self._toggle_always_on_top)
        menu.addAction(a_top)

        menu.addSeparator()
        a_hide = QAction("Sembunyikan ke Tray", self)
        a_hide.triggered.connect(self.hide)
        menu.addAction(a_hide)
        a_stop_all = QAction("Matikan GEANZ Total (Stop Semua)", self)
        a_stop_all.triggered.connect(self._quit_all_geanz)
        menu.addAction(a_stop_all)
        menu.exec(self.more_btn.mapToGlobal(QPoint(0, self.more_btn.height())))

    def _select_mic(self, label: str) -> None:
        base_name = label.split(" [", 1)[0]
        self.prefs["mic_name"] = base_name
        save_prefs(self.prefs)
        ensure_physical_mic_ready(base_name)
        self.audio.restart_mic(base_name)
        self._show_drawer("MIKROFON DIPILIH", label)

    def _select_voice(self, voice_id: str, label: str) -> None:
        self.prefs["voice_name"] = voice_id
        save_prefs(self.prefs)
        self._show_drawer("SUARA DIGANTI", label)

        def worker():
            try:
                r = httpx.post(f"{_backend_url()}/api/config", json={"voice_name": voice_id}, headers=_hud_headers(), verify=_tls_verify(), timeout=5.0)
                if r.status_code >= 400:
                    self.bridge.command_error.emit(f"Gagal menyimpan pilihan suara (HTTP {r.status_code}).")
            except Exception as exc:
                self.bridge.command_error.emit(f"Gagal sinkron suara: {exc}")

        threading.Thread(target=worker, daemon=True).start()

    def _toggle_sfx(self, enabled: bool) -> None:
        self.prefs["sfx"] = bool(enabled)
        save_prefs(self.prefs)

    def _toggle_always_on_top(self, checked: bool) -> None:
        self.prefs["always_on_top"] = bool(checked)
        save_prefs(self.prefs)
        self.setWindowFlag(Qt.WindowType.WindowStaysOnTopHint, bool(checked))
        self.show()
        # Changing window flags recreates HWND on Windows; re-bind global hotkeys to new handle
        QTimer.singleShot(80, self._register_global_hotkey)

    def _toggle_visible(self) -> None:
        if self.isVisible():
            self.hide()
        else:
            self.show()
            self.raise_()

    def _on_tray_click(self, reason) -> None:
        if reason in (QSystemTrayIcon.ActivationReason.Trigger, QSystemTrayIcon.ActivationReason.DoubleClick):
            self._toggle_visible()

    def _quit_clean(self) -> None:
        try:
            self.audio.stop()
            self.sse.stop()
            self.overlay.hide()
            self.tray.hide()
        except Exception:
            pass
        QApplication.quit()

    def _quit_all_geanz(self) -> None:
        try:
            DATA_DIR.mkdir(parents=True, exist_ok=True)
            (DATA_DIR / "watchdog.stop").write_text("user_stop", encoding="utf-8")
        except Exception:
            pass
        try:
            headers = _hud_headers()
            with httpx.Client(timeout=2.0, verify=_tls_verify()) as client:
                resp = client.post(f"{_backend_url()}/api/system/shutdown-geanz", headers=headers)
                resp.raise_for_status()
        except Exception:
            pass
        self._quit_clean()

    def _quick_action(self, cmd: str) -> None:
        if cmd == "__hide__":
            self.drawer.hide()
            self.adjustSize()
            return
        self._submit_text(cmd)

    def _show_drawer(self, caption: str, body: str) -> None:
        self.transcript_lbl.setText(caption)
        self.reply_lbl.setText(body[:540])
        self.drawer.show()
        self.adjustSize()

    def _set_phase_visuals(self, phase: str, status_text: str, banner: str = "") -> None:
        self.orb.set_phase(phase)
        self.status_lbl.setText(status_text)
        c1_hex, _, _ = PHASE_COLORS.get(phase, PHASE_COLORS["idle"])
        self.status_lbl.setStyleSheet(f"color: {c1_hex}; font-family: 'Consolas', monospace; font-size: 8.3pt; background: transparent;")
        self.stop_btn.setVisible(phase == "ufo_running")
        self.overlay.set_effect(phase, banner)

    def _on_wake_action(self, action: str) -> None:
        self.show()
        self.raise_()
        if action == "VOICE":
            self.toggle_voice()
        elif action == "COCKPIT":
            open_cockpit_window()
        else:
            self._set_phase_visuals("listening", "SIAP · Ucapkan 'Hai Geanz'", "◈ GEANZ × UFO³ AKTIF")
            QTimer.singleShot(900, lambda: self._set_phase_visuals(self._idle_phase_name(), self._idle_status_text()))

    def _on_barge_in(self) -> None:
        self._switching_audio = True
        try:
            if self.player.playbackState() != QMediaPlayer.PlaybackState.StoppedState:
                self.player.stop()
        finally:
            self._switching_audio = False

    def _on_sse_status(self, online: bool) -> None:
        if self.audio.is_capturing or self.player.playbackState() == QMediaPlayer.PlaybackState.PlayingState:
            return
        if not online:
            self._set_phase_visuals("error", "BACKEND RECONNECTING...", "")
        else:
            self._set_phase_visuals(self._idle_phase_name(), self._idle_status_text(), "")

    def toggle_voice(self) -> None:
        if not self.isVisible():
            self.show()
            self.raise_()
        if self.audio.is_capturing:
            self.audio.finish_manual_capture()
            return
        if self.player.playbackState() == QMediaPlayer.PlaybackState.PlayingState:
            self._switching_audio = True
            try:
                self.player.stop()
            finally:
                self._switching_audio = False
        ok, info = self.audio.begin_manual_capture()
        if not ok:
            self._play_sfx("err")
            self._set_phase_visuals("error", "MIC BELUM SIAP")
            self._show_drawer("GAGAL MEMBUKA MIC", info)
            QTimer.singleShot(2500, lambda: self._set_phase_visuals(self._idle_phase_name(), self._idle_status_text()))

    def _on_wake_triggered(self, mic_info: str) -> None:
        if self.player.playbackState() == QMediaPlayer.PlaybackState.PlayingState:
            self._switching_audio = True
            try:
                self.player.stop()
            finally:
                self._switching_audio = False
        self._play_sfx("on")
        self._set_phase_visuals("listening", "HAI GEANZ · MENDENGARKAN...", "● TERDENGAR 'HAI GEANZ' — UCAPKAN PERINTAHMU...")
        self._show_drawer(f"HAI GEANZ AKTIF ({mic_info.split(' [')[0]})", "Silakan ucapkan perintahmu sekarang...")

    def _on_capture_started(self, mic_info: str) -> None:
        self._set_phase_visuals("listening", "MENDENGARKAN...", "● GEANZ MENDENGARKAN SUARAMU...")
        self._show_drawer(f"MENDENGARKAN ({mic_info.split(' [')[0]})", "Bicara sekarang — otomatis terkirim saat selesai.")
        self._post_phase(phase="listening", title="Mendengarkan", detail=mic_info)

    def _on_voice_level(self, rms: float) -> None:
        self.orb.set_rms(rms)
        self.overlay.set_rms(rms)
        self.mic_meter.setValue(int(min(100, rms * 100)))

    def _on_voice_aborted(self, msg: str) -> None:
        self._play_sfx("err")
        self._set_phase_visuals(self._idle_phase_name(), self._idle_status_text())
        self._show_drawer("SUARA TIDAK TERDETEKSI", msg)
        self._post_phase(phase="idle")

    def _on_audio_captured(self, wav_bytes: bytes) -> None:
        self._set_phase_visuals("transcribing", "MENYIMAK SUARA...", "◐ GEANZ MEMAHAMI & MENGEKSEKUSI...")
        mode = self.prefs.get("mode", "auto")

        def worker():
            try:
                ensure_backend_running()
                with httpx.Client(timeout=90.0, verify=_tls_verify()) as client:
                    r = client.post(
                        f"{_backend_url()}/api/voice/audio",
                        data={"mode": mode, "with_voice": "true", "defer_voice": "true"},
                        files={"file": ("voice.wav", wav_bytes, "audio/wav")},
                        headers=_hud_headers(),
                    )
                    r.raise_for_status()
                    self.bridge.command_result.emit(r.json())
            except Exception as exc:
                self.bridge.command_error.emit(str(exc))

        threading.Thread(target=worker, daemon=True).start()

    def _send_text_command(self) -> None:
        txt = self.cmd_input.text().strip()
        if not txt:
            return
        self.cmd_input.clear()
        self._submit_text(txt)

    def _submit_text(self, txt: str) -> None:
        mode = self.prefs.get("mode", "auto")
        is_ufo = _is_explicit_ufo_prefix(txt)
        self._set_phase_visuals(
            "ufo_running" if is_ufo else "thinking",
            "UFO³ MENJALANKAN..." if is_ufo else "MEMPROSES...",
            f"◆ {'UFO³ AGENT: ' + txt[:60] if is_ufo else 'GEANZ: ' + txt[:60]}",
        )
        self._show_drawer(f"PERINTAH: {txt}", "Sedang diproses...")

        def worker():
            try:
                ensure_backend_running()
                with httpx.Client(timeout=120.0, verify=_tls_verify()) as client:
                    r = client.post(
                        f"{_backend_url()}/api/command",
                        json={
                            "command": txt,
                            "source": "desktop_hud",
                            "with_voice": True,
                            "mode": mode,
                            "defer_voice": True,
                        },
                        headers=_hud_headers(),
                    )
                    r.raise_for_status()
                    self.bridge.command_result.emit(r.json())
            except Exception as exc:
                self.bridge.command_error.emit(str(exc))

        threading.Thread(target=worker, daemon=True).start()

    def _on_command_result(self, data: dict) -> None:
        if not data.get("ok"):
            self._play_sfx("err")
            self._set_phase_visuals("error", "ULANGI PERINTAH")
            self._show_drawer("ULANGI SUARA", data.get("error", "Gagal memproses suara."))
            QTimer.singleShot(2000, lambda: self._set_phase_visuals(self._idle_phase_name(), self._idle_status_text()))
            return

        transcript = data.get("transcript") or data.get("command") or ""
        reply = data.get("reply") or "Selesai."
        self._current_reply_text = reply
        plan = data.get("plan") or []
        tools = ", ".join(s.get("tool", "") for s in plan if s.get("tool"))
        skill_lbl = str(data.get("skill_label") or "").strip()
        skill_active = bool(data.get("skill_active"))
        if hasattr(self, "skill_pill"):
            self.skill_pill.setText(f"Skill: {skill_lbl}" if (skill_active and skill_lbl) else "Santai")
        tag_str = f"[{skill_lbl}]" if (skill_active and skill_lbl and not tools) else (f"[{tools}]" if tools else "")
        self._show_drawer(f"“{transcript}”" + (f"  {tag_str}" if tag_str else ""), reply)
        self._play_sfx("ufo" if "ufo3" in tools else "ok")

        vseq = int(data.get("voice_seq") or 0)
        if vseq > self._last_voice_seq:
            self._last_voice_seq = vseq

        if data.get("has_voice"):
            self._play_reply_audio(str(data.get("voice_file") or ""))
        elif not data.get("voice_pending"):
            self._set_phase_visuals(self._idle_phase_name(), self._idle_status_text())

    def _on_command_error(self, err: str) -> None:
        self._play_sfx("err")
        self._set_phase_visuals("error", "KONEKSI TERGANGGU")
        self._show_drawer("ERROR BACKEND", err)
        QTimer.singleShot(2500, lambda: self._set_phase_visuals(self._idle_phase_name(), self._idle_status_text()))

    def _speak_sapi_fallback(self, text: str) -> None:
        clean = re.sub(r"[\U00010000-\U0010ffff*_<>&`#|•▪◆]+", " ", text or "")
        clean = re.sub(r"\s+", " ", clean).strip()[:450]
        if not clean:
            return

        def worker():
            import base64
            self.audio.set_tts_active(True, safety_sec=16.0)
            ps = (
                "Add-Type -AssemblyName System.Speech; "
                "$s = New-Object System.Speech.Synthesis.SpeechSynthesizer; "
                "try { $s.SelectVoice('Microsoft Zira Desktop') } catch {}; "
                f"$s.Speak('{clean.replace(chr(39), chr(39) * 2)}'); "
                "$s.Dispose()"
            )
            enc = base64.b64encode(ps.encode("utf-16le")).decode("ascii")
            try:
                subprocess.run(
                    ["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-EncodedCommand", enc],
                    capture_output=True,
                    timeout=14,
                    creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                )
            except Exception:
                pass
            finally:
                self.audio.set_tts_active(False, tail_sec=0.65)

        threading.Thread(target=worker, daemon=True).start()

    def _fetch_tls_voice_async(self) -> None:
        def worker():
            try:
                r = httpx.get(
                    f"{_backend_url()}/api/media/voice?ts={int(time.time() * 1000)}",
                    headers=_hud_headers(),
                    verify=_tls_verify(),
                    timeout=8.0,
                )
                if r.status_code == 200 and r.content:
                    cache_dir = DATA_DIR / "voice_cache"
                    cache_dir.mkdir(parents=True, exist_ok=True)
                    out_file = cache_dir / "hud_tls_voice.mp3"
                    out_file.write_bytes(r.content)
                    self.bridge.voice_file_ready.emit(str(out_file))
                    return
            except Exception:
                pass
            self.bridge.voice_file_ready.emit("")

        threading.Thread(target=worker, daemon=True).start()

    def _play_cached_voice_file(self, path_str: str) -> None:
        p = Path(path_str) if path_str else None
        if p and p.exists() and p.is_file():
            self._switching_audio = True
            try:
                if self.player.playbackState() != QMediaPlayer.PlaybackState.StoppedState:
                    self.player.stop()
                self.player.setSource(QUrl.fromLocalFile(str(p)))
                self.player.play()
                return
            finally:
                self._switching_audio = False
        self.audio.set_tts_active(False, tail_sec=0.65)
        if self._current_reply_text:
            self._speak_sapi_fallback(self._current_reply_text)
        elif not self.audio.is_capturing:
            self._set_phase_visuals(self._idle_phase_name(), self._idle_status_text())

    def _on_player_error(self, _err, _err_str: str = "") -> None:
        if not self._used_http_fallback:
            self._used_http_fallback = True
            if _tls_verify() is not True:
                self._fetch_tls_voice_async()
                return
            self._switching_audio = True
            try:
                url = QUrl(f"{_backend_url()}/api/media/voice?ts={int(time.time() * 1000)}")
                self.player.setSource(url)
                self.player.play()
            finally:
                self._switching_audio = False
            return
        self.audio.set_tts_active(False, tail_sec=0.65)
        if self._current_reply_text:
            self._speak_sapi_fallback(self._current_reply_text)
        elif not self.audio.is_capturing:
            self._set_phase_visuals(self._idle_phase_name(), self._idle_status_text())

    def _play_reply_audio(self, voice_file: str = "") -> None:
        self.audio.set_tts_active(True, safety_sec=45.0)
        self.audio_out.setMuted(False)
        self.audio_out.setVolume(1.0)
        self._set_phase_visuals("speaking", "BERBICARA...", "")
        self._switching_audio = True
        try:
            if self.player.playbackState() != QMediaPlayer.PlaybackState.StoppedState:
                self.player.stop()
            vf = Path(voice_file) if voice_file else None
            if vf and vf.exists() and vf.is_file():
                self._used_http_fallback = False
                url = QUrl.fromLocalFile(str(vf))
                self.player.setSource(url)
                self.player.play()
                return
            self._used_http_fallback = True
            if _tls_verify() is not True:
                self._fetch_tls_voice_async()
                return
            url = QUrl(f"{_backend_url()}/api/media/voice?ts={int(time.time() * 1000)}")
            self.player.setSource(url)
            self.player.play()
        finally:
            self._switching_audio = False

    def _on_playback_state(self, state) -> None:
        if state == QMediaPlayer.PlaybackState.PlayingState:
            self.audio.set_tts_active(True, safety_sec=45.0)
        elif state == QMediaPlayer.PlaybackState.StoppedState:
            if self._switching_audio:
                return
            self.audio.set_tts_active(False, tail_sec=0.65)
            if not self.audio.is_capturing:
                self._set_phase_visuals(self._idle_phase_name(), self._idle_status_text())

    def _cancel_ufo(self) -> None:
        def worker():
            try:
                httpx.post(f"{_backend_url()}/api/ufo3/cancel", headers=_hud_headers(), verify=_tls_verify(), timeout=4.0)
            except Exception:
                pass
        threading.Thread(target=worker, daemon=True).start()

    def _post_phase(self, phase: Optional[str] = None, mode: Optional[str] = None, title: str = "", detail: str = "") -> None:
        def worker():
            try:
                payload = {k: v for k, v in {"phase": phase, "mode": mode, "title": title, "detail": detail}.items() if v is not None}
                httpx.post(f"{_backend_url()}/api/live/phase", json=payload, headers=_hud_headers(), verify=_tls_verify(), timeout=2.5)
            except Exception:
                pass
        threading.Thread(target=worker, daemon=True).start()

    def _on_sse_event(self, ev: dict) -> None:
        kind = ev.get("kind", "")
        if kind == "mode" and ev.get("mode"):
            self.prefs["mode"] = ev["mode"]
            self.mode_btn.setText(self._mode_label())
            return
        if kind == "hud_control":
            ctrl = str(ev.get("title") or "").strip().lower()
            if ctrl == "hands_free_off":
                self.hf_btn.setChecked(False)
                self._toggle_hands_free(False)
            elif ctrl == "hands_free_on":
                self.hf_btn.setChecked(True)
                self._toggle_hands_free(True)
            elif ctrl == "mute_voice":
                self._on_barge_in()
            elif ctrl == "shutdown_geanz":
                QTimer.singleShot(900, self._quit_all_geanz)
            return
        if self.audio.is_capturing:
            return
        if kind == "voice_ready":
            if ev.get("has_voice"):
                self._current_reply_text = str(ev.get("last_reply") or self._current_reply_text)
                vseq = int(ev.get("voice_seq", 0))
                if vseq > self._last_voice_seq:
                    self._last_voice_seq = vseq
                    self._play_reply_audio(str(ev.get("voice_file") or ""))
            elif self.player.playbackState() != QMediaPlayer.PlaybackState.PlayingState:
                self._set_phase_visuals(self._idle_phase_name(), self._idle_status_text())
            return
        if kind == "proactive_alert":
            title = str(ev.get("title") or "PENGINGAT GEANZ").upper()
            detail = str(ev.get("last_reply") or ev.get("detail") or "")
            if detail:
                self._current_reply_text = detail
                self._show_drawer(title, detail)
                self._play_sfx("on")
            return
        phase = ev.get("phase", "")
        if phase == "ufo_running":
            detail = ev.get("detail") or "UFO³ aktif di layar..."
            self._set_phase_visuals("ufo_running", "UFO³ AKTIF", f"◆ UFO³: {detail[:75]}")
            self._show_drawer("UFO³ SEDANG BEKERJA", detail)
        elif phase == "idle" and kind in ("ufo_done", "ufo_step"):
            if self.player.playbackState() != QMediaPlayer.PlaybackState.PlayingState:
                self._set_phase_visuals(self._idle_phase_name(), self._idle_status_text())


def _is_explicit_ufo_prefix(txt: str) -> bool:
    low = (txt or "").strip().lower()
    return low.startswith(("ufo:", "ufo ", "pakai ufo ", "suruh ufo ", "jalankan ufo "))


def _try_signal_existing_hud(action: str = "SHOW") -> bool:
    try:
        with socket.create_connection(("127.0.0.1", 8796), timeout=0.6) as s:
            s.sendall(action.encode("utf-8"))
            s.settimeout(0.6)
            ack = s.recv(32).decode("utf-8", errors="ignore").strip()
            return ack == "GEANZ_OK"
    except Exception:
        return False


def _start_single_instance_listener(bar: GeanzDesktopBar) -> Optional[socket.socket]:
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        so_excl = getattr(socket, "SO_EXCLUSIVEADDRUSE", -5)
        try:
            srv.setsockopt(socket.SOL_SOCKET, so_excl, 1)
        except Exception:
            pass
        srv.bind(("127.0.0.1", 8796))
        srv.listen(5)
    except Exception:
        srv.close()
        return None

    def _accept_loop():
        while True:
            try:
                conn, _addr = srv.accept()
                with conn:
                    conn.settimeout(1.0)
                    data = conn.recv(64).decode("utf-8", errors="ignore").strip().upper() or "SHOW"
                    try:
                        conn.sendall(b"GEANZ_OK\n")
                    except Exception:
                        pass
                    bar.bridge.wake_action.emit(data)
            except OSError:
                break
            except Exception:
                continue

    threading.Thread(target=_accept_loop, daemon=True).start()
    return srv


def main() -> None:
    action = sys.argv[1].strip().upper() if len(sys.argv) > 1 else "SHOW"
    if not _acquire_hud_mutex():
        _try_signal_existing_hud(action)
        return
    if _try_signal_existing_hud(action):
        return
    os.environ.setdefault("QT_ENABLE_HIGHDPI_SCALING", "1")
    app = QApplication(sys.argv)
    app.setQuitOnLastWindowClosed(False)
    bar = GeanzDesktopBar()
    _srv = _start_single_instance_listener(bar)
    bar.show()
    threading.Thread(target=ensure_backend_running, daemon=True).start()
    sys.exit(app.exec())


if __name__ == "__main__":
    main()
