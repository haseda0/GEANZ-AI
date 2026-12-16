from __future__ import annotations

import json
import re
import urllib.parse
from pathlib import Path
from typing import Any, Dict, List, Optional

from .config import DATA_DIR, AppConfig
from .super_skills import _is_safe_public_url, ask_smart_llm
from .wa_bridge import _detect_browser_channel, _ensure_playwright_node

BROWSER_PROFILE_DIR = DATA_DIR / "browser_agent_profile"
BROWSER_SHOT_PATH = DATA_DIR / "browser_latest.png"

_DOM_EXTRACT_JS = """
() => {
  const els = Array.from(document.querySelectorAll(
    'a, button, input, textarea, select, [role="button"], [role="link"]'
  ));
  const out = [];
  let idx = 0;
  for (const el of els) {
    el.removeAttribute('data-jarvis-id');
  }
  for (const el of els) {
    const rect = el.getBoundingClientRect();
    const style = window.getComputedStyle(el);
    if (
      rect.width < 6 || rect.height < 6 ||
      style.visibility === 'hidden' || style.display === 'none' ||
      rect.bottom < 0 || rect.top > window.innerHeight + 360
    ) continue;
    const tag = el.tagName.toLowerCase();
    const type = el.getAttribute('type') || '';
    const label = (
      el.innerText || el.getAttribute('aria-label') ||
      el.getAttribute('placeholder') || el.getAttribute('title') ||
      el.getAttribute('value') || ''
    ).replace(/\\s+/g, ' ').trim().slice(0, 75);
    const href = tag === 'a' ? (el.getAttribute('href') || '').slice(0, 70) : '';
    if (label || tag === 'input' || tag === 'textarea' || tag === 'select') {
      el.setAttribute('data-jarvis-id', String(idx));
      out.push({ idx, tag, type, label, href });
      idx++;
    }
    if (idx >= 48) break;
  }
  const bodyText = (document.body ? document.body.innerText : '')
    .replace(/\\n{3,}/g, '\\n\\n')
    .trim()
    .slice(0, 1600);
  return {
    url: location.href,
    title: document.title || '',
    elements: out,
    text: bodyText
  };
}
"""


def _is_allowed_browser_url(url: str) -> bool:
    """Blocks non-HTTP(S), localhost, link-local, metadata, and private IPs against Playwright SSRF."""
    u = (url or "").strip()
    if not u:
        return False
    parsed = urllib.parse.urlparse(u)
    if parsed.scheme.lower() not in ("http", "https"):
        return False
    return _is_safe_public_url(u)


def _extract_json_obj(txt: str) -> Optional[Dict[str, Any]]:
    s = (txt or "").strip()
    if not s:
        return None
    s = re.sub(r"^```(?:json)?\s*|\s*```$", "", s, flags=re.I | re.S).strip()
    for cand in [s, *(m.group(0) for m in [re.search(r"\{.*\}", s, flags=re.S)] if m)]:
        try:
            obj = json.loads(cand)
            if isinstance(obj, dict):
                return obj
        except Exception:
            continue
    return None


async def _decide_browser_action(
    goal: str,
    dom: Dict[str, Any],
    history: List[str],
    cfg: AppConfig,
) -> Optional[Dict[str, Any]]:
    if not ((cfg.gemini_api_key or "").strip() or (cfg.openai_compat_key or "").strip()):
        return None

    el_lines = []
    for e in dom.get("elements", []):
        extra = f" type={e['type']}" if e.get("type") else ""
        href = f" -> {e['href']}" if e.get("href") else ""
        el_lines.append(f"[{e['idx']}] <{e['tag']}{extra}> {e.get('label', '')}{href}")

    prompt = (
        "Kamu adalah Autonomous Browser Agent (ala browser-use).\n"
        f"TUJUAN USER: {goal}\n\n"
        f"URL SAAT INI: {dom.get('url', 'about:blank')}\n"
        f"JUDUL HALAMAN: {dom.get('title', '')}\n"
        "ELEMEN INTERAKTIF TERLIHAT:\n"
        + ("\n".join(el_lines) if el_lines else "(halaman kosong / belum dibuka)")
        + "\n\nTEKS HALAMAN (ringkas):\n"
        + (dom.get("text", "")[:1100] or "(kosong)")
        + "\n\nRIWAYAT AKSI:\n"
        + ("\n".join(history) if history else "(belum ada)")
        + "\n\nPILIH SATU AKSI JSON:\n"
        '- Buka URL: {"done": false, "action": "goto", "url": "https://..."}\n'
        '- Klik elemen [idx]: {"done": false, "action": "click", "index": 0}\n'
        '- Ketik di input [idx]: {"done": false, "action": "type", "index": 0, "text": "...", "submit": true}\n'
        '- Scroll: {"done": false, "action": "scroll", "direction": "down"}\n'
        '- Kembali: {"done": false, "action": "back"}\n'
        '- Selesai & jawab user: {"done": true, "summary": "<jawaban/hasil lengkap dari halaman>"}\n'
        "Balas HANYA 1 objek JSON valid."
    )

    for _attempt in range(2):
        txt = await ask_smart_llm(prompt, cfg, max_tokens=550, temperature=0.1)
        obj = _extract_json_obj(txt or "")
        if obj is not None:
            return obj
    return None


async def run_browser_task(
    goal: str,
    cfg: AppConfig,
    attachments: List[str],
    max_steps: int = 6,
    headless: bool = False,
) -> str:
    """Executes an autonomous multi-step browser task using Playwright DOM distillation, tab tracking & SSRF guard."""
    m_url = re.search(r"([a-zA-Z][a-zA-Z0-9+.-]*://\S+)", goal or "")
    start_url = m_url.group(1).rstrip(".,;:!?)\"'") if m_url else "https://www.google.com"
    if m_url and not _is_allowed_browser_url(start_url):
        return f"Browser Agent diblokir: URL '{start_url}' tidak diizinkan demi keamanan (blokir lokal/privat/non-HTTP)."

    _ensure_playwright_node()
    from playwright.async_api import async_playwright

    BROWSER_PROFILE_DIR.mkdir(parents=True, exist_ok=True)
    channel = _detect_browser_channel()
    history: List[str] = []
    recent_sigs: List[str] = []

    try:
        async with async_playwright() as p:
            kw: Dict[str, Any] = {
                "user_data_dir": str(BROWSER_PROFILE_DIR),
                "headless": headless,
                "viewport": {"width": 1200, "height": 780},
            }
            if channel:
                kw["channel"] = channel

            ctx = await p.chromium.launch_persistent_context(**kw)
            try:
                async def _route_ssrf_guard(route) -> None:
                    req_url = route.request.url
                    low_u = req_url.lower()
                    if low_u.startswith(("http://", "https://")):
                        if not _is_allowed_browser_url(req_url):
                            await route.abort()
                            return
                    elif not low_u.startswith(("about:", "data:", "blob:")):
                        await route.abort()
                        return
                    await route.continue_()

                await ctx.route("**/*", _route_ssrf_guard)
                page = ctx.pages[0] if ctx.pages else await ctx.new_page()

                try:
                    await page.goto(start_url, wait_until="domcontentloaded", timeout=20000)
                    await page.wait_for_timeout(1000)
                except Exception as exc:
                    history.append(f"Initial goto({start_url}) warning: {str(exc)[:100]}")

                final_summary = ""
                for _ in range(max_steps):
                    if ctx.pages and page not in ctx.pages:
                        page = ctx.pages[-1]
                    try:
                        dom = await page.evaluate(_DOM_EXTRACT_JS)
                    except Exception:
                        dom = {"url": page.url, "title": "", "elements": [], "text": ""}

                    dec = await _decide_browser_action(goal, dom, history, cfg)
                    if not dec:
                        if not history:
                            has_keys = bool((cfg.gemini_api_key or "").strip() or (cfg.openai_compat_key or "").strip())
                            if not has_keys:
                                return "Browser Agent butuh API key Gemini/OpenRouter aktif."
                            return "Browser Agent sementara gagal menerima keputusan valid dari LLM."
                        break

                    if dec.get("done") is True:
                        final_summary = str(dec.get("summary") or "").strip()
                        break

                    act = str(dec.get("action") or "").strip().lower()
                    sig = json.dumps(dec, sort_keys=True, ensure_ascii=False)
                    is_repeat = len(recent_sigs) >= 2 and recent_sigs[-1] == sig and recent_sigs[-2] == sig
                    is_osc = len(recent_sigs) >= 3 and recent_sigs[-2] == sig and recent_sigs[-3] == recent_sigs[-1]
                    if is_repeat or is_osc:
                        history.append(f"Stop: aksi {act} berulang tanpa progres.")
                        break
                    recent_sigs.append(sig)

                    pre_url = page.url
                    pre_pages_n = len(ctx.pages)
                    try:
                        if act == "goto":
                            url = str(dec.get("url") or "").strip().rstrip(".,;:!?)\"'")
                            if url and "://" not in url:
                                url = "https://" + url
                            if not _is_allowed_browser_url(url):
                                history.append(f"goto({url}) diblokir demi keamanan (lokal/privat/non-HTTP).")
                                continue
                            await page.goto(url, wait_until="domcontentloaded", timeout=20000)
                            await page.wait_for_timeout(1100)
                            history.append(f"goto({url}) -> url={page.url}")
                        elif act == "click":
                            idx = int(dec.get("index", 0))
                            loc = page.locator(f"[data-jarvis-id='{idx}']").first
                            await loc.click(timeout=5000)
                            await page.wait_for_timeout(1300)
                            if len(ctx.pages) > pre_pages_n:
                                page = ctx.pages[-1]
                                await page.wait_for_load_state("domcontentloaded", timeout=10000)
                            delta = "tab_baru" if len(ctx.pages) > pre_pages_n else ("url_berubah" if page.url != pre_url else "sama_halaman")
                            history.append(f"click([{idx}]) -> OK ({delta}: {page.url[:60]})")
                        elif act == "type":
                            idx = int(dec.get("index", 0))
                            txt = str(dec.get("text") or "")
                            submit = bool(dec.get("submit", True))
                            loc = page.locator(f"[data-jarvis-id='{idx}']").first
                            await loc.click(timeout=5000)
                            await loc.fill(txt)
                            try:
                                actual_val = await loc.input_value(timeout=1500)
                            except Exception:
                                actual_val = txt
                            if submit:
                                await page.keyboard.press("Enter")
                                await page.wait_for_timeout(1400)
                                if len(ctx.pages) > pre_pages_n:
                                    page = ctx.pages[-1]
                            verified = "terisi" if txt in actual_val else f"isi='{actual_val[:30]}'"
                            history.append(f"type([{idx}], {txt!r}) -> OK ({verified}, url={page.url[:55]})")
                        elif act == "scroll":
                            d = str(dec.get("direction") or "down").lower()
                            dy = 600 if d == "down" else -600
                            await page.mouse.wheel(0, dy)
                            await page.wait_for_timeout(700)
                            history.append(f"scroll({d}) -> OK")
                        elif act == "back":
                            await page.go_back(timeout=10000)
                            await page.wait_for_timeout(900)
                            history.append(f"back() -> url={page.url[:60]}")
                        else:
                            history.append(f"Aksi tidak dikenal: {act}")
                            break
                    except Exception as exc:
                        history.append(f"{act} gagal: {str(exc)[:100]}")

                try:
                    await page.screenshot(path=str(BROWSER_SHOT_PATH))
                    if BROWSER_SHOT_PATH.exists():
                        attachments.append(str(BROWSER_SHOT_PATH))
                except Exception:
                    pass

                if final_summary:
                    return final_summary
                title = await page.title()
                return f"Browser Agent selesai ({len(history)} langkah) di {title or page.url}.\n" + "\n".join(history)
            finally:
                await ctx.close()
    except Exception as exc:
        return f"Browser Agent gagal: {exc}"
