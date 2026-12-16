from __future__ import annotations

import asyncio
import base64
import io
import subprocess
from pathlib import Path
from typing import Tuple

import httpx
from PIL import Image

from .config import AppConfig
from .llm_gateway import is_gemini_cooling, is_openai_cooling, trip_gemini_cooldown, trip_openai_cooldown
from .ufo_bridge import GEMINI_MODELS, extract_gemini_text, gemini_gen_config, post_gemini_with_rotation

OCR_SCRIPT = Path(__file__).resolve().parent / "win_ocr.ps1"


def _run_windows_ocr(image_path: Path) -> str:
    if not OCR_SCRIPT.exists():
        return ""
    try:
        res = subprocess.run(
            [
                "powershell",
                "-NoProfile",
                "-ExecutionPolicy",
                "Bypass",
                "-File",
                str(OCR_SCRIPT),
                "-ImagePath",
                str(image_path),
            ],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=15,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        if res.returncode == 0:
            return (res.stdout or "").strip()
    except Exception:
        pass
    return ""


def _prepare_image_b64(image_path: Path) -> Tuple[int, int, str, str, str]:
    with Image.open(image_path) as im:
        w, h = im.size
        fmt = (im.format or "PNG").upper()
        if max(w, h) > 1600:
            im.thumbnail((1600, 1600), Image.Resampling.LANCZOS)
            buf = io.BytesIO()
            save_fmt = "PNG" if fmt == "PNG" else "JPEG"
            out_im = im.convert("RGB") if save_fmt == "JPEG" else im
            out_im.save(buf, format=save_fmt, optimize=True)
            raw = buf.getvalue()
            mime = {
                "PNG": "image/png",
                "WEBP": "image/webp",
                "GIF": "image/gif",
                "BMP": "image/bmp",
            }.get(save_fmt.upper(), "image/jpeg")
        else:
            raw = image_path.read_bytes()
            mime = {
                "PNG": "image/png",
                "WEBP": "image/webp",
                "GIF": "image/gif",
                "BMP": "image/bmp",
            }.get((fmt or "").upper(), "image/jpeg")
    return w, h, fmt, mime, base64.b64encode(raw).decode("ascii")


def _extract_choice_text(payload: dict) -> str:
    content = ((payload.get("choices") or [{}])[0].get("message") or {}).get("content")
    if isinstance(content, list):
        return " ".join(str(p.get("text") or "") for p in content if isinstance(p, dict)).strip()
    return str(content or "").strip()


async def analyze_image(image_path: Path, question: str, cfg: AppConfig) -> str:
    if not image_path.exists():
        return "Gambar tidak ditemukan."

    w, h, fmt, mime, b64 = await asyncio.to_thread(_prepare_image_b64, image_path)
    prompt = (
        question.strip()
        or "Jelaskan isi gambar/layar ini dalam Bahasa Indonesia yang jelas dan santai. Jika ada error atau teks penting, berikan solusinya."
    )

    from .ufo_bridge import GEMINI_MODELS, collect_gemini_keys, extract_gemini_text, gemini_gen_config, post_gemini_with_rotation

    if collect_gemini_keys(cfg) and not is_gemini_cooling():
        data, _model, kind = await post_gemini_with_rotation(
            cfg,
            GEMINI_MODELS[:3],
            lambda model: {
                "contents": [
                    {
                        "parts": [
                            {"text": prompt},
                            {"inline_data": {"mime_type": mime, "data": b64}},
                        ]
                    }
                ],
                "generationConfig": gemini_gen_config(model, temperature=0.25, maxOutputTokens=650),
            },
            timeout_sec=18.0,
        )
        if data:
            txt = extract_gemini_text(data)
            if txt:
                return txt
        elif kind in ("auth", "rate_limit"):
            trip_gemini_cooldown(15.0 if kind == "rate_limit" else 180.0)
        elif kind == "network":
            trip_gemini_cooldown(45.0)

    if cfg.openai_compat_key.strip() and not is_openai_cooling():
        key = cfg.openai_compat_key.strip()
        if key.startswith("sk-or-"):
            base = "https://openrouter.ai/api/v1"
            v_models = ["nvidia/nemotron-3.5-super-vl:free", "google/gemma-3-27b-it:free"]
        else:
            base = (cfg.openai_compat_base_url or "https://api.openai.com/v1").rstrip("/")
            v_models = [cfg.openai_compat_model or "llama-3.2-90b-vision-preview"]
        for v_model in v_models:
            try:
                async with httpx.AsyncClient(timeout=24.0) as client:
                    resp = await client.post(
                        f"{base}/chat/completions",
                        headers={"Authorization": f"Bearer {key}", "Content-Type": "application/json"},
                        json={
                            "model": v_model,
                            "messages": [
                                {
                                    "role": "user",
                                    "content": [
                                        {"type": "text", "text": prompt},
                                        {"type": "image_url", "image_url": {"url": f"data:{mime};base64,{b64}"}},
                                    ],
                                }
                            ],
                            "max_tokens": 550,
                        },
                    )
                    resp.raise_for_status()
                    txt_v = _extract_choice_text(resp.json())
                    if txt_v:
                        return txt_v
            except Exception as exc:
                status = getattr(getattr(exc, "response", None), "status_code", 0)
                if status in (401, 403, 429):
                    trip_openai_cooldown(60.0 if status == 429 else 180.0)
                    break
                continue

    ocr_text = await asyncio.to_thread(_run_windows_ocr, image_path)
    if ocr_text:
        try:
            from .super_skills import ask_smart_llm

            ans = await ask_smart_llm(
                f"Berdasarkan teks hasil OCR layar berikut, jawab pertanyaan user secara ringkas & jelas dalam Bahasa Indonesia:\n"
                f"Pertanyaan: {prompt}\n\nTEKS OCR:\n{ocr_text[:2800]}",
                cfg,
                max_tokens=450,
                temperature=0.2,
            )
            if ans:
                return f"👁️ (Via OCR + AI):\n{ans}"
        except Exception:
            pass
        return f"👁️ **Teks terbaca dari gambar ({w}x{h} px) via Windows OCR:**\n{ocr_text[:1200]}"

    return (
        f"Gambar berhasil ditangkap ({w}x{h} px, {fmt}), namun tidak ada teks yang terbaca oleh OCR lokal. "
        "Pastikan Gemini API Key (AIza... / AQ....) valid di tab Pengaturan untuk analisa visual mendalam."
    )
