from __future__ import annotations

import asyncio
import os
import re
import shutil
import threading
from collections import deque
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from .config import DATA_DIR, load_config, normalize_phone
from .storage import get_state, set_state

WA_PROFILE_DIR = DATA_DIR / "wa_profile"
_OUTBOX_QUEUE: asyncio.Queue[Tuple[str, str, List[str]]] = asyncio.Queue()
_LISTENER_ACTIVE = False
_LISTENER_LOCK = threading.Lock()
_WA_PROFILE_LOCK = threading.Lock()
_SENT_MESSAGES: set[str] = set()
_SENT_RING: deque[str] = deque()


def is_listener_active() -> bool:
    with _LISTENER_LOCK:
        return _LISTENER_ACTIVE


def _set_listener_active(val: bool) -> None:
    global _LISTENER_ACTIVE
    with _LISTENER_LOCK:
        _LISTENER_ACTIVE = bool(val)

import logging
from logging.handlers import RotatingFileHandler

log = logging.getLogger("jarvis.wa")
if not log.handlers:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    _fh = RotatingFileHandler(DATA_DIR / "jarvis.log", maxBytes=1_000_000, backupCount=2, encoding="utf-8")
    _fh.setFormatter(logging.Formatter("%(asctime)s [%(levelname)s] %(name)s: %(message)s"))
    log.addHandler(_fh)
    log.setLevel(logging.INFO)

# --- Media sending helpers (shared by sync & async paths) -------------------
# Mark every element that exists BEFORE the attachment so we can find the
# caption box / send button that the media preview adds, without guessing labels.
_JS_MARK_EXISTING = """() => {
  document.querySelectorAll("div[contenteditable='true'], [data-icon*='send'], [aria-label*='Kirim'], [aria-label*='Send']")
    .forEach(e => e.setAttribute('data-jv-pre', '1'));
}"""

_JS_LIST_INPUTS = """() => Array.from(document.querySelectorAll("input[type='file']")).map((el, i) => ({
  idx: i,
  accept: (el.getAttribute('accept') || '').toLowerCase(),
  txt: (el.closest('li, button, div[role="menuitem"], div[role="button"]')?.innerText || el.parentElement?.innerText || '').toLowerCase()
}))"""

# Returns state of the media preview: new caption box + new send button (both not pre-existing).
_JS_PREVIEW_STATE = """() => {
  const vis = e => { const b = e.getBoundingClientRect(); return b.width > 0 && b.height > 0; };
  const caps = Array.from(document.querySelectorAll("div[contenteditable='true']:not([data-jv-pre])")).filter(vis);
  const sends = Array.from(document.querySelectorAll("[data-icon*='send']:not([data-jv-pre]), [aria-label*='Kirim']:not([data-jv-pre]), [aria-label*='Send']:not([data-jv-pre])")).filter(vis);
  caps.forEach(e => e.setAttribute('data-jv-cap', '1'));
  sends.forEach(e => e.setAttribute('data-jv-send', '1'));
  return {caption: caps.length, send: sends.length};
}"""

_JS_LAST_ROW = """() => {
  const rows = Array.from(document.querySelectorAll('#main [role="row"], #main div[data-id]'));
  const r = rows[rows.length - 1];
  if (!r) return null;
  const imgs = Array.from(r.querySelectorAll('img')).map(i => { const b = i.getBoundingClientRect(); return [Math.round(b.width), Math.round(b.height)]; });
  const big = imgs.filter(([w, h]) => w >= 60 && h >= 60);
  return {text: (r.innerText || '').slice(0, 120), imgs: big,
          sticker_hint: !!r.querySelector('[data-testid*="sticker"], [aria-label*="tiker"], [aria-label*="ticker"]')};
}"""


def _pick_input(inputs_info: List[Dict[str, Any]], is_img: bool) -> int:
    """Photo -> 'Foto & video' input (accepts video). Never the sticker input."""
    def is_sticker(it: Dict[str, Any]) -> bool:
        acc, txt = it.get("accept", ""), it.get("txt", "")
        return "stiker" in txt or "sticker" in txt or acc.startswith("image/webp")

    if is_img:
        for it in inputs_info:
            if not is_sticker(it) and ("video" in it.get("accept", "") or "foto" in it.get("txt", "") or "photo" in it.get("txt", "")):
                return int(it["idx"])
        return -1  # refuse to fall back to a generic image input (that is how stickers happened)
    for it in inputs_info:
        if it.get("accept", "") == "*" or "dokumen" in it.get("txt", "") or "document" in it.get("txt", ""):
            return int(it["idx"])
    return -1


_ATTACH_BTN_SEL = (
    "footer button[title*='Lampir'], footer button[title*='Attach'], "
    "footer button[aria-label*='Lampir'], footer button[aria-label*='Attach'], "
    "footer [role='button'][aria-label*='Lampir'], footer [role='button'][aria-label*='Attach'], "
    "footer [data-icon*='plus'], footer [data-icon='clip']"
)


def _record_media_result(name: str, ok: bool, detail: str, last_row: Any = None) -> None:
    import json as _json
    from datetime import datetime as _dt
    info = {"file": name, "ok": ok, "detail": detail, "last_row": last_row, "at": _dt.now().isoformat(timespec="seconds")}
    try:
        set_state("wa_last_media_check", _json.dumps(info, ensure_ascii=False))
    except Exception:
        pass
    (log.info if ok else log.warning)("media %s ok=%s %s row=%s", name, ok, detail, last_row)


def _norm_wa_txt(s: str) -> str:
    return re.sub(r"\s+", " ", re.sub(r"[^a-z0-9\s]+", " ", (s or "").lower())).strip()


def _ensure_playwright_node() -> None:
    if os.environ.get("PLAYWRIGHT_NODEJS_PATH"):
        return
    node_exe = shutil.which("node") or (r"C:\node.exe" if Path(r"C:\node.exe").exists() else None)
    if node_exe:
        os.environ["PLAYWRIGHT_NODEJS_PATH"] = node_exe


def _detect_browser_channel() -> Optional[str]:
    for p in (
        Path(r"C:\Program Files\Google\Chrome\Application\chrome.exe"),
        Path(r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe"),
    ):
        if p.exists():
            return "chrome"
    for p in (
        Path(r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe"),
        Path(r"C:\Program Files\Microsoft\Edge\Application\msedge.exe"),
    ):
        if p.exists():
            return "msedge"
    return None


def get_wa_status() -> Dict[str, Any]:
    paired = get_state("wa_paired", "0") == "1" and (WA_PROFILE_DIR / "Default").exists()
    return {
        "paired": paired,
        "listener_active": _LISTENER_ACTIVE,
        "listener_status": get_state("wa_listener_status", "nonaktif"),
        "browser": _detect_browser_channel() or "chromium",
    }


def _record_sent_text(text: str) -> None:
    if not text:
        return
    candidates = [text.strip(), _norm_wa_txt(text)]
    for ln in text.splitlines():
        clean_ln = re.sub(r"^[•\-\*]\s*", "", ln.strip())
        for cand in (ln.strip(), clean_ln):
            if cand:
                candidates.append(cand)
                norm_ln = _norm_wa_txt(cand)
                if norm_ln:
                    candidates.append(norm_ln)
    for item in candidates:
        if item and item not in _SENT_MESSAGES:
            _SENT_MESSAGES.add(item)
            _SENT_RING.append(item)
    while len(_SENT_RING) > 450:
        old = _SENT_RING.popleft()
        _SENT_MESSAGES.discard(old)


def _connect_wa_sync(timeout_sec: int = 120) -> Dict[str, Any]:
    if _LISTENER_ACTIVE:
        return {"ok": True, "detail": "Listener WhatsApp Web sudah aktif & terhubung."}
    _ensure_playwright_node()
    from playwright.sync_api import sync_playwright

    with _WA_PROFILE_LOCK:
        WA_PROFILE_DIR.mkdir(parents=True, exist_ok=True)
        channel = _detect_browser_channel()
        with sync_playwright() as p:
            kw: Dict[str, Any] = {
                "user_data_dir": str(WA_PROFILE_DIR),
                "headless": False,
                "viewport": {"width": 1080, "height": 740},
            }
            if channel:
                kw["channel"] = channel
            ctx = p.chromium.launch_persistent_context(**kw)
            try:
                page = ctx.pages[0] if ctx.pages else ctx.new_page()
                page.goto("https://web.whatsapp.com", wait_until="domcontentloaded", timeout=45000)
                page.wait_for_selector("#pane-side, div[contenteditable='true'][data-tab='3']", timeout=timeout_sec * 1000)
                page.wait_for_timeout(2000)
                set_state("wa_paired", "1")
                return {"ok": True, "detail": "WhatsApp Web Jarvis berhasil terhubung!"}
            except Exception as exc:
                return {"ok": False, "detail": f"Gagal pairing: {exc}"}
            finally:
                try:
                    ctx.close()
                except Exception:
                    pass


async def connect_whatsapp(timeout_sec: int = 120) -> Dict[str, Any]:
    return await asyncio.to_thread(_connect_wa_sync, timeout_sec)


def _attach_and_send(page: Any, file_path: Path, caption: str = "") -> bool:
    """Sync variant (used only when the listener is not running)."""
    name = file_path.name
    try:
        is_img = file_path.suffix.lower() in {".png", ".jpg", ".jpeg"}
        page.evaluate(_JS_MARK_EXISTING)
        inputs_info = page.evaluate(_JS_LIST_INPUTS)
        idx = _pick_input(inputs_info, is_img)
        if idx < 0:
            btn = page.locator(_ATTACH_BTN_SEL).first
            if btn.count() > 0:
                btn.click(force=True)
                page.wait_for_timeout(800)
                inputs_info = page.evaluate(_JS_LIST_INPUTS)
                idx = _pick_input(inputs_info, is_img)

        attached = False
        if idx >= 0:
            page.locator("input[type='file']").nth(idx).set_input_files(str(file_path))
            attached = True
        else:
            menu_sel = (
                "[role='menuitem']:visible:has-text('Foto'), [role='menuitem']:visible:has-text('Photo'), "
                "ul:visible li:has-text('Foto'), ul:visible li:has-text('Photo')"
                if is_img else
                "[role='menuitem']:visible:has-text('Dokumen'), [role='menuitem']:visible:has-text('Document'), "
                "ul:visible li:has-text('Dokumen'), ul:visible li:has-text('Document')"
            )
            m_item = page.locator(menu_sel).first
            if m_item.count() > 0:
                try:
                    with page.expect_file_chooser(timeout=3500) as fc_info:
                        m_item.click(force=True)
                    fc_info.value.set_files(str(file_path))
                    attached = True
                except Exception:
                    attached = False

        if not attached:
            _record_media_result(name, False, f"input Foto/Dokumen tidak ditemukan (inputs={inputs_info})")
            page.keyboard.press("Escape")
            return False
        state = {"caption": 0, "send": 0}
        for _ in range(30):
            page.wait_for_timeout(400)
            state = page.evaluate(_JS_PREVIEW_STATE)
            if state["caption"] or state["send"]:
                break
        if not (state["caption"] or state["send"]):
            _record_media_result(name, False, "preview media tidak muncul")
            page.keyboard.press("Escape")
            return False
        page.wait_for_timeout(500)
        cap = page.locator("[data-jv-cap]").last
        if cap.count() > 0:
            cap.click(force=True)
            if caption.strip():
                lines = caption.strip().splitlines()
                for i, line in enumerate(lines):
                    if line:
                        page.keyboard.insert_text(line)
                    if i < len(lines) - 1:
                        page.keyboard.press("Shift+Enter")
            page.keyboard.press("Enter")
        else:
            page.locator("[data-jv-send]").last.click(force=True)
        for i in range(30):
            page.wait_for_timeout(400)
            page.evaluate(_JS_PREVIEW_STATE)
            gone_sel = "[data-jv-cap]:visible" if state["caption"] else "[data-jv-send]:visible"
            if page.locator(gone_sel).count() == 0:
                page.wait_for_timeout(1500)
                _record_media_result(name, True, "terkirim", page.evaluate(_JS_LAST_ROW))
                return True
            if i == 10 and page.locator("[data-jv-send]").count() > 0:
                page.locator("[data-jv-send]").last.click(force=True)
        _record_media_result(name, False, "preview tidak tertutup setelah kirim")
        page.keyboard.press("Escape")
        return False
    except Exception as exc:
        _record_media_result(name, False, f"error: {exc}")
        return False


async def _attach_and_send_async(page: Any, file_path: Path, caption: str = "") -> bool:
    name = file_path.name
    try:
        is_img = file_path.suffix.lower() in {".png", ".jpg", ".jpeg"}
        await page.evaluate(_JS_MARK_EXISTING)
        inputs_info = await page.evaluate(_JS_LIST_INPUTS)
        idx = _pick_input(inputs_info, is_img)
        if idx < 0:
            btn = page.locator(_ATTACH_BTN_SEL).first
            if await btn.count() > 0:
                await btn.click(force=True)
                await page.wait_for_timeout(800)
                inputs_info = await page.evaluate(_JS_LIST_INPUTS)
                idx = _pick_input(inputs_info, is_img)

        attached = False
        if idx >= 0:
            await page.locator("input[type='file']").nth(idx).set_input_files(str(file_path))
            attached = True
        else:
            menu_sel = (
                "[role='menuitem']:visible:has-text('Foto'), [role='menuitem']:visible:has-text('Photo'), "
                "ul:visible li:has-text('Foto'), ul:visible li:has-text('Photo')"
                if is_img else
                "[role='menuitem']:visible:has-text('Dokumen'), [role='menuitem']:visible:has-text('Document'), "
                "ul:visible li:has-text('Dokumen'), ul:visible li:has-text('Document')"
            )
            m_item = page.locator(menu_sel).first
            if await m_item.count() > 0:
                try:
                    async with page.expect_file_chooser(timeout=3500) as fc_info:
                        await m_item.click(force=True)
                    fc = await fc_info.value
                    await fc.set_files(str(file_path))
                    attached = True
                except Exception:
                    attached = False

        if not attached:
            _record_media_result(name, False, f"input Foto/Dokumen tidak ditemukan (inputs={inputs_info})")
            await page.keyboard.press("Escape")
            return False
        state = {"caption": 0, "send": 0}
        for _ in range(30):
            await page.wait_for_timeout(400)
            state = await page.evaluate(_JS_PREVIEW_STATE)
            if state["caption"] or state["send"]:
                break
        if not (state["caption"] or state["send"]):
            _record_media_result(name, False, "preview media tidak muncul")
            await page.keyboard.press("Escape")
            return False
        await page.wait_for_timeout(500)
        cap = page.locator("[data-jv-cap]").last
        if await cap.count() > 0:
            await cap.click(force=True)
            if caption.strip():
                lines = caption.strip().splitlines()
                for i, line in enumerate(lines):
                    if line:
                        await page.keyboard.insert_text(line)
                    if i < len(lines) - 1:
                        await page.keyboard.press("Shift+Enter")
                await page.wait_for_timeout(200)
            await page.keyboard.press("Enter")
        else:
            await page.locator("[data-jv-send]").last.click(force=True)
        for i in range(30):
            await page.wait_for_timeout(400)
            await page.evaluate(_JS_PREVIEW_STATE)
            gone_sel = "[data-jv-cap]:visible" if state["caption"] else "[data-jv-send]:visible"
            if await page.locator(gone_sel).count() == 0:
                await page.wait_for_timeout(1500)
                _record_media_result(name, True, "terkirim", await page.evaluate(_JS_LAST_ROW))
                return True
            if i == 10 and await page.locator("[data-jv-send]").count() > 0:
                await page.locator("[data-jv-send]").last.click(force=True)
        _record_media_result(name, False, "preview tidak tertutup setelah kirim")
        await page.keyboard.press("Escape")
        return False
    except Exception as exc:
        _record_media_result(name, False, f"error: {exc}")
        try:
            await page.keyboard.press("Escape")
        except Exception:
            pass
        return False


def _send_wa_message_sync(phone: str, text: str, attachments: Optional[List[str]] = None) -> Dict[str, Any]:
    if is_listener_active():
        # Listener already holds the Chromium profile lock on WA_PROFILE_DIR
        return {"ok": False, "detail": "Listener WhatsApp Web sedang aktif; kirim lewat antrean listener."}
    _ensure_playwright_node()
    from playwright.sync_api import sync_playwright

    with _WA_PROFILE_LOCK:
        WA_PROFILE_DIR.mkdir(parents=True, exist_ok=True)
        channel = _detect_browser_channel()
        with sync_playwright() as p:
            kw: Dict[str, Any] = {
                "user_data_dir": str(WA_PROFILE_DIR),
                "headless": False,
                "viewport": {"width": 980, "height": 700},
            }
            if channel:
                kw["channel"] = channel
            ctx = p.chromium.launch_persistent_context(**kw)
            try:
                page = ctx.pages[0] if ctx.pages else ctx.new_page()
                page.goto(f"https://web.whatsapp.com/send?phone={phone}", wait_until="domcontentloaded", timeout=45000)
                compose_sel = "footer div[contenteditable='true'][data-tab='10'], footer div[contenteditable='true']"
                for _ in range(60):
                    if page.locator(compose_sel).count() > 0:
                        break
                    page.wait_for_timeout(500)
                if page.locator(compose_sel).count() == 0:
                    return {"ok": False, "detail": "WhatsApp Web belum login atau chat tidak terbuka."}

                for att in (attachments or []):
                    fp = Path(att)
                    if fp.exists():
                        _attach_and_send(page, fp)

                _record_sent_text(text)
                box = page.locator(compose_sel).first
                box.click()
                lines = text.splitlines()
                for idx, line in enumerate(lines):
                    if line:
                        page.keyboard.insert_text(line)
                    if idx < len(lines) - 1:
                        page.keyboard.press("Shift+Enter")
                page.wait_for_timeout(250)
                page.keyboard.press("Enter")
                page.wait_for_timeout(2200)
                return {"ok": True, "detail": "Terkirim ke WhatsApp."}
            except Exception as exc:
                return {"ok": False, "detail": str(exc)}
            finally:
                try:
                    ctx.close()
                except Exception:
                    pass


async def send_wa_alert(text: str, attachments: Optional[List[str]] = None) -> Dict[str, Any]:
    cfg = await asyncio.to_thread(load_config)
    phone = normalize_phone(cfg.whatsapp_phone)
    if not phone:
        return {"ok": False, "detail": "Nomor WhatsApp belum diatur."}
    msg = f"[JARVIS] {text}"
    if is_listener_active():
        await _OUTBOX_QUEUE.put(("", msg, list(attachments or [])))
        return {"ok": True, "detail": "Dimasukkan ke antrean listener WhatsApp aktif."}
    return await asyncio.to_thread(_send_wa_message_sync, phone, msg, attachments)


async def send_wa_message(phone: str, text: str, attachments: Optional[List[str]] = None) -> Dict[str, Any]:
    """Sends a WhatsApp message either through the active listener context or a standalone profile launch."""
    clean_phone = normalize_phone(phone)
    if not clean_phone:
        return {"ok": False, "detail": "Nomor WhatsApp tidak valid."}
    if is_listener_active():
        await _OUTBOX_QUEUE.put((clean_phone, text, list(attachments or [])))
        return {"ok": True, "detail": f"Pesan ke {clean_phone} dimasukkan ke antrean listener aktif."}
    return await asyncio.to_thread(_send_wa_message_sync, clean_phone, text, attachments)


async def _send_on_open_page(page: Any, compose_sel: str, text: str, attachments: List[str]) -> None:
    _record_sent_text(text)
    valid_atts = [Path(a) for a in attachments if Path(a).exists()]
    sent_with_caption = False
    if len(valid_atts) == 1 and text and len(text) <= 950:
        try:
            sent_with_caption = await _attach_and_send_async(page, valid_atts[0], caption=text)
        except Exception:
            sent_with_caption = False
            try:
                await page.keyboard.press("Escape")
            except Exception:
                pass
    else:
        for fp in valid_atts:
            try:
                await _attach_and_send_async(page, fp)
            except Exception:
                try:
                    await page.keyboard.press("Escape")
                except Exception:
                    pass
    if sent_with_caption or not text:
        return
    if len(valid_atts) == 1 and not sent_with_caption:
        text = f"{text}\n⚠️ Lampiran {valid_atts[0].name} gagal dikirim sebagai foto. Detail ada di data/jarvis.log."
    try:
        box = page.locator(compose_sel).first
        await box.click(timeout=8000)
        lines = text.splitlines()
        for i, line in enumerate(lines):
            if line:
                await page.keyboard.insert_text(line)
            if i < len(lines) - 1:
                await page.keyboard.press("Shift+Enter")
        await page.wait_for_timeout(200)
        await page.keyboard.press("Enter")
    except Exception:
        try:
            await page.keyboard.press("Escape")
        except Exception:
            pass


async def _read_open_chat_messages(page: Any) -> List[Dict[str, str]]:
    """Returns the last messages as {key, text}. key = WhatsApp data-id (unique per message),
    so the same text sent twice (e.g. 'ss' then 'ss') is still processed twice."""
    try:
        msgs = await page.evaluate(
            """() => {
                const root = document.querySelector('#main') || document;
                const seen = new Set();
                const out = [];
                for (const b of Array.from(root.querySelectorAll('[data-pre-plain-text]')).slice(-15)) {
                    const holder = b.closest('[data-id]');
                    const key = holder ? holder.getAttribute('data-id') : (b.getAttribute('data-pre-plain-text') || '');
                    if (!key || seen.has(key)) continue;
                    seen.add(key);
                    const t = (b.innerText || '').trim();
                    if (t) out.push({key, text: t});
                }
                return out;
            }"""
        )
        return [{"key": str(m.get("key", "")), "text": str(m.get("text", "")).strip()} for m in (msgs or []) if m]
    except Exception:
        return []


def _is_own_message(text: str) -> bool:
    """Exact matching only (no substring matching so short commands like '1' or 'ss' are never swallowed)."""
    t = (text or "").strip()
    if "[JARVIS]" in t or t.startswith(("• [Berita]", "• [Wiki]", "[Berita]", "[Wiki]", "Hasil info web untuk")):
        return True
    norm_t = _norm_wa_txt(t)
    return t in _SENT_MESSAGES or (len(norm_t) >= 3 and norm_t in _SENT_MESSAGES)


def _is_verified_wa_header(expected_phone: str, header_text: str, msg_ids: List[str]) -> bool:
    """Strictly verifies active WhatsApp self-chat against expected_phone and blocks group/spoof chats."""
    norm_expected = normalize_phone(expected_phone)
    if not norm_expected:
        return False
    hdr_str = str(header_text or "")
    hdr_low = hdr_str.lower()
    if "@g.us" in hdr_low:
        return False
    ids_list = [str(x) for x in (msg_ids or []) if str(x).strip()]
    if any("@g.us" in x.lower() for x in ids_list):
        return False
    ids_joined = " ".join(ids_list)
    if norm_expected in ids_joined:
        return True
    hdr_digits = "".join(ch for ch in hdr_str if ch.isdigit())
    if len(norm_expected) >= 8 and norm_expected[-8:] in hdr_digits:
        return True
    # Only accept '(Anda)'/'(You)' display alias when header has no conflicting phone digits and no mismatched msg_ids
    if not ids_list and len(hdr_digits) < 8 and ("(anda)" in hdr_low or "(you)" in hdr_low):
        return True
    return False


async def _verify_active_wa_chat(page: Any, expected_phone: str) -> bool:
    """Ensures #main header belongs to expected admin/self chat and fails closed otherwise."""
    try:
        info = await page.evaluate(
            """() => {
                const main = document.querySelector('#main');
                if (!main) return {hasMain: false, header: '', ids: []};
                const hdr = (main.querySelector('header')?.innerText || '').trim();
                const ids = Array.from(main.querySelectorAll('[data-id]')).slice(-6).map(e => e.getAttribute('data-id') || '');
                return {hasMain: true, header: hdr, ids};
            }"""
        )
        if not info or not info.get("hasMain"):
            return False
        return _is_verified_wa_header(expected_phone, str(info.get("header") or ""), list(info.get("ids") or []))
    except Exception:
        return False


async def wa_listener_loop() -> None:
    """Polls authorized self-chat in WhatsApp Web when wa_listener_enabled=True."""
    global _LISTENER_ACTIVE
    _ensure_playwright_node()
    from playwright.async_api import async_playwright

    last_reported_status = ""

    def _set_status_if_changed(st: str) -> None:
        nonlocal last_reported_status
        if st != last_reported_status:
            last_reported_status = st
            set_state("wa_listener_status", st)

    while True:
        cfg = await asyncio.to_thread(load_config)
        phone = normalize_phone(cfg.whatsapp_phone)
        if not cfg.wa_listener_enabled or not phone or not (WA_PROFILE_DIR / "Default").exists():
            _LISTENER_ACTIVE = False
            await asyncio.to_thread(_set_status_if_changed, "nonaktif")
            await asyncio.sleep(5)
            continue

        channel = _detect_browser_channel()
        try:
            await asyncio.to_thread(_set_status_if_changed, "membuka WhatsApp Web...")
            async with async_playwright() as p:
                kw: Dict[str, Any] = {
                    "user_data_dir": str(WA_PROFILE_DIR),
                    "headless": False,
                    "viewport": {"width": 980, "height": 700},
                    "args": ["--window-position=-32000,-32000"],
                }
                if channel:
                    kw["channel"] = channel
                ctx = await p.chromium.launch_persistent_context(**kw)
                try:
                    page = ctx.pages[0] if ctx.pages else ctx.new_page()
                    await page.goto(f"https://web.whatsapp.com/send?phone={phone}", wait_until="domcontentloaded", timeout=60000)
                    compose_sel = "footer div[contenteditable='true'][data-tab='10'], footer div[contenteditable='true']"
                    await page.wait_for_selector(compose_sel, timeout=90000)
                    # Wait until existing messages settle so startup never replays old history
                    msgs_init: List[Dict[str, str]] = []
                    for _ in range(10):
                        await page.wait_for_timeout(800)
                        msgs_init = await _read_open_chat_messages(page)
                        if msgs_init:
                            break
                    initial_header = await page.evaluate("() => (document.querySelector('#main header')?.innerText || '').trim()")
                    _set_listener_active(True)
                    await asyncio.to_thread(_set_status_if_changed, "aktif memantau chat")

                    seen_keys = {m["key"] for m in msgs_init}
                    last_txt = msgs_init[-1]["text"] if msgs_init else ""
                    log.info("listener aktif, %d pesan awal ditandai sudah dibaca", len(seen_keys))

                    if last_txt and not last_txt.startswith("[JARVIS]") and await _verify_active_wa_chat(page, phone):
                        await _send_on_open_page(
                            page,
                            compose_sel,
                            "[JARVIS] 🤖 Jarvis aktif! Ketik *menu* untuk tombol angka cepat, atau langsung kirim perintah apa saja.",
                            [],
                        )

                    while (await asyncio.to_thread(load_config)).wa_listener_enabled and not page.is_closed():
                        while not _OUTBOX_QUEUE.empty():
                            target_ph, out_txt, out_atts = await _OUTBOX_QUEUE.get()
                            if not target_ph or target_ph == phone:
                                if await _verify_active_wa_chat(page, phone):
                                    await _send_on_open_page(page, compose_sel, out_txt, out_atts)
                            else:
                                tmp_page = await ctx.new_page()
                                try:
                                    await tmp_page.goto(f"https://web.whatsapp.com/send?phone={target_ph}", wait_until="domcontentloaded", timeout=45000)
                                    await tmp_page.wait_for_selector(compose_sel, timeout=30000)
                                    await _send_on_open_page(tmp_page, compose_sel, out_txt, out_atts)
                                finally:
                                    await tmp_page.close()

                        cur_header = await page.evaluate("() => (document.querySelector('#main header')?.innerText || '').trim()")
                        if initial_header and cur_header and cur_header != initial_header:
                            log.warning("Chat WhatsApp aktif berpindah dari '%s' ke '%s'; mengarahkan kembali.", initial_header[:30], cur_header[:30])
                            await page.goto(f"https://web.whatsapp.com/send?phone={phone}", wait_until="domcontentloaded", timeout=45000)
                            await page.wait_for_selector(compose_sel, timeout=45000)
                            await page.wait_for_timeout(1500)
                            seen_keys = {m["key"] for m in await _read_open_chat_messages(page)}
                            continue

                        if not await _verify_active_wa_chat(page, phone):
                            await asyncio.sleep(2.0)
                            continue

                        msgs = await _read_open_chat_messages(page)
                        new_msgs = [m for m in msgs if m["key"] not in seen_keys]
                        for m in new_msgs:
                            seen_keys.add(m["key"])
                        if len(seen_keys) > 500:
                            seen_keys = {m["key"] for m in msgs}
                        for m in new_msgs:
                            latest = m["text"]
                            if not latest or _is_own_message(latest):
                                continue
                            await asyncio.to_thread(set_state, "wa_last_msg", latest)
                            log.info("perintah WA: %s", latest)
                            try:
                                from .brain import process_command

                                use_wa_voice = (await asyncio.to_thread(load_config)).wa_voice_reply
                                res = await process_command(latest, source="whatsapp", with_voice=use_wa_voice)
                                atts = list(res.get("attachments", []))
                                if use_wa_voice and res.get("has_voice"):
                                    vf = str(res.get("voice_file") or "").strip()
                                    if vf and Path(vf).exists():
                                        atts.append(vf)
                                    else:
                                        for fb in (DATA_DIR / "jarvis_reply.wav", DATA_DIR / "jarvis_reply.mp3"):
                                            if fb.exists():
                                                atts.append(str(fb))
                                                break
                                await asyncio.wait_for(
                                    _send_on_open_page(page, compose_sel, f"[JARVIS] {res['reply']}", atts),
                                    timeout=45.0,
                                )
                            except Exception as exc:
                                log.exception("gagal memproses perintah WA '%s'", latest)
                                try:
                                    await _send_on_open_page(page, compose_sel, f"[JARVIS] ⚠️ Gagal memproses perintah: {str(exc)[:150]}", [])
                                except Exception:
                                    pass
                            for mm in await _read_open_chat_messages(page):
                                seen_keys.add(mm["key"])
                        await asyncio.sleep(1.5)
                finally:
                    _set_listener_active(False)
                    await ctx.close()
        except Exception as exc:
            _set_listener_active(False)
            await asyncio.to_thread(_set_status_if_changed, f"error: {str(exc)[:120]}")
            await asyncio.sleep(8)
