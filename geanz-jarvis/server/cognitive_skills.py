from __future__ import annotations

import re
from datetime import datetime
from typing import Any, Dict

_AGENT_SIGNAL = re.compile(
    r"\b(jalankan otomatis|otomatiskan|kontrol layar|multi[- ]?langkah|ufo3|browser_task)\b|"
    r"\bbuka\b.{1,30}\blalu\s+(?:kirim|ketik|putar|cari|klik)\b",
    flags=re.I,
)
_DEBUG_SIGNAL = re.compile(
    r"\b(error|exception|crash|bug|gagal|fail(?:ed)?|nullpointer|stack\s*trace|traceback|debug|"
    r"perbaiki\s+(?:kode|bug|error|build|gradle|test)|missing\s+dependency|"
    r"kenapa\s+.{0,35}(?:error|crash|rusak|stuck|mati|gagal|timeout))\b",
    flags=re.I,
)
_CODE_SIGNAL = re.compile(
    r"\b(kode|code|script|skrip|kotlin|java|python|csharp|c#|unity|godot|unreal|"
    r"js|javascript|typescript|sql|api|fastapi|gradle|android|react|html|css|refactor|arsitektur|algoritma|shader|game\s*dev)\b",
    flags=re.I,
)
_DEVICE_SIGNAL = re.compile(
    r"\b(notifikasi|notif|baterai|ram|cache|storage|disk|cpu|wifi|proses\s+berat|suhu|lemot|boros|pemakaian)\b",
    flags=re.I,
)
_CREATIVE_SIGNAL = re.compile(
    r"\b(caption|threads|instagram|tweet|copywriting|puisi|pantun|cerita|kisah|dongeng|surat|email|hook|bio|lirik)\b|"
    r"(?:buatkan|tuliskan|karangkan)\s+(?:status|ucapan|naskah|skrip\s+video|artikel|esai)",
    flags=re.I,
)
_BRAINSTORM_SIGNAL = re.compile(
    r"\b(ide|konsep|brainstorm|fitur\s+baru|alternatif|inovasi|mekanik|kira-kira\s+enaknya|bagusnya\s+gimana)\b",
    flags=re.I,
)
_STRATEGY_SIGNAL = re.compile(
    r"\b(saran|strategi|keputusan|pilih(?:an)?|bingung|solusi|optimalkan|karir|bisnis|produktivitas|"
    r"tips|rencana|prioritas|terbaik|inisiatif|briefing|menurutmu|evaluasi)\b",
    flags=re.I,
)
_RESEARCH_SIGNAL = re.compile(
    r"\b(berita|news|bandingkan|perbedaan|riset|fakta|tren|analisis|analisa|terbaru|hari ini|harga|kurs|apa itu)\b",
    flags=re.I,
)
_CORRECTION_SIGNAL = re.compile(
    r"\b(jangan\s+(?:terlalu\s+|kebanyakan\s+)?(?:kaku|formal|lebay|gombal|panggil|panjang|pendek|bertele-tele|analisis|analisa|basa-basi|membantah)|"
    r"kurang\s+(?:santai|renyah|jelas|singkat|cepat)|terlalu\s+(?:kaku|formal|panjang|lebay|lambat|lama|lelet)|"
    r"langsung\s+(?:kerjakan|eksekusi|jawab)|lebih\s+cepat|secepat\s+kilat|"
    r"bukan\s+gitu|salah\s*(?:bro|bang|geanz)?[, ]+maksud(?:ku|nya)|ubah\s+gaya\s+bicara|mulai\s+sekarang\s+panggil)\b",
    flags=re.I,
)

_SKILL_META: Dict[str, tuple[str, float]] = {
    "SYSTEMATIC_DEBUGGER": ("Debug & Sistem", 0.22),
    "RESEARCH_SYNTHESIS": ("Riset Fakta", 0.25),
    "AUTONOMOUS_AGENT_STRATEGIST": ("Agen Otonom", 0.25),
    "CODING_ARCHITECT": ("Arsitek Kode", 0.28),
    "DEVICE_TRIAGE_STRATEGIST": ("Analis Sistem", 0.35),
    "FIRST_PRINCIPLES_CHIEF": ("Otak Strategi", 0.42),
    "CASUAL_BANTER": ("Santai", 0.72),
    "BRAINSTORM_PARTNER": ("Brainstorm Ide", 0.76),
    "CREATIVE_HUMANIZER": ("Kreatif Natural", 0.78),
}


def describe_time_window(hour24: int | None = None) -> str:
    h = datetime.now().hour if hour24 is None else int(hour24)
    if 0 <= h < 5:
        return "Dini Hari"
    if h < 11:
        return "Pagi"
    if h < 15:
        return "Siang"
    if h < 19:
        return "Sore"
    return "Malam"


def build_cognitive_playbook(skill_name: str, time_window: str = "") -> str:
    tg = (time_window or describe_time_window()).strip()
    playbooks = {
        "SYSTEMATIC_DEBUGGER": (
            "[SKILL AKTIF: Systematic Debugger · Superpowers + Reflexion]\n"
            "- Diagnosa akar masalah dari error/log nyata dulu, JANGAN menebak-nebak asal tambal.\n"
            "- Jelaskan penyebab inti secara renyah, beri fix paling bersih, cara verifikasi, dan edge-case tersembunyi."
        ),
        "CODING_ARCHITECT": (
            "[SKILL AKTIF: Coding & Game-Dev Architect · Superpowers]\n"
            "- Beri solusi/arsitektur siap pakai yang bersih tanpa duplikasi, aman performa (Python, Java/Kotlin, Unity C#, JS/Web).\n"
            "- Hindari placeholder TODO dan sertakan alasan desain singkat."
        ),
        "BRAINSTORM_PARTNER": (
            "[SKILL AKTIF: Brainstorming & Tradeoff Partner · Superpowers]\n"
            "- Ajak ngobrol santai tapi tajam: tawarkan 2-3 arah konsep berbeda lengkap dengan plus-minus nyatanya.\n"
            "- Pilih 1 opsi terkuat dan lemparkan 1 pertanyaan pancingan untuk iterasi."
        ),
        "FIRST_PRINCIPLES_CHIEF": (
            f"[SKILL AKTIF: First-Principles Strategist · Waktu: {tg}]\n"
            "- Kupas inti masalah secara jernih & renyah, JANGAN pakai jawaban klise 'tergantung kebutuhanmu'.\n"
            "- Beri Rekomendasi #1 Tegas, Blind Spot yang sering terlewat, dan 1 langkah nyata sekarang."
        ),
        "RESEARCH_SYNTHESIS": (
            "[SKILL AKTIF: Deep Research & Fact Synthesizer]\n"
            "- Rangkum fakta, angka, dan konteks terbaru secara jernih; tandai jujur bila ada data belum terkonfirmasi."
        ),
        "CREATIVE_HUMANIZER": (
            "[SKILL AKTIF: Creative Copy & Anti-AI-Slop Humanizer]\n"
            "- Tulis mengalir alami seperti manusia, segar, bebas klise AI ('Tentu!', 'Berikut adalah...', daftar bertubi-tubi kaku)."
        ),
        "DEVICE_TRIAGE_STRATEGIST": (
            f"[SKILL AKTIF: Proactive System & Resource Analyst · Waktu: {tg}]\n"
            "- Prioritaskan kondisi CPU/RAM/Disk/proses atau pesan secara santai-solutif dengan langkah konkret."
        ),
        "AUTONOMOUS_AGENT_STRATEGIST": (
            "[SKILL AKTIF: Autonomous Multi-Step Strategist · ReAct]\n"
            "- Pecah tugas lintas aplikasi/browser jadi langkah berurutan yang terverifikasi; jangan mengarang hasil eksekusi."
        ),
        "CASUAL_BANTER": (
            f"[MODE OBROLAN SANTAI · Auto-Gate OFF · Waktu: {tg}]\n"
            "- Pengguna sedang ngobrol santai — JANGAN keluarkan kerangka analisis berat atau daftar bullet kaku!\n"
            "- Jawab renyah, santai, cerdas, hangat, sesekali witty tipis kayak rekan ngobrol pintar (1-3 kalimat mengalir).\n"
            "- DILARANG memakai pembuka robotik ('Tentu!', 'Halo! GEANZ siap membantu...') atau panggilan lebay/gombal."
        ),
    }
    return playbooks.get(skill_name, playbooks["CASUAL_BANTER"])


def analyze_skill(prompt: str, mode: str = "auto", time_window: str = "") -> Dict[str, Any]:
    """Detects whether user intent needs a specialist AI skill or casual natural banter."""
    p = (prompt or "").strip()
    m = (mode or "auto").strip().lower()

    if m == "research":
        skill = "RESEARCH_SYNTHESIS"
    elif m in ("godmode", "council") or p.lower().startswith(("godmode:", "council:", "swarm:")):
        skill = "AUTONOMOUS_AGENT_STRATEGIST" if _AGENT_SIGNAL.search(p) else "FIRST_PRINCIPLES_CHIEF"
    elif _AGENT_SIGNAL.search(p):
        skill = "AUTONOMOUS_AGENT_STRATEGIST"
    elif _DEBUG_SIGNAL.search(p):
        skill = "SYSTEMATIC_DEBUGGER"
    elif _CODE_SIGNAL.search(p):
        skill = "CODING_ARCHITECT"
    elif _DEVICE_SIGNAL.search(p):
        skill = "DEVICE_TRIAGE_STRATEGIST"
    elif _CREATIVE_SIGNAL.search(p):
        skill = "CREATIVE_HUMANIZER"
    elif _BRAINSTORM_SIGNAL.search(p):
        skill = "BRAINSTORM_PARTNER"
    elif m in ("super", "godmode", "council") or _STRATEGY_SIGNAL.search(p):
        skill = "FIRST_PRINCIPLES_CHIEF"
    elif _RESEARCH_SIGNAL.search(p):
        skill = "RESEARCH_SYNTHESIS"
    else:
        skill = "CASUAL_BANTER"

    label, temp = _SKILL_META.get(skill, ("Santai", 0.72))
    specialist = skill != "CASUAL_BANTER"
    from .godmode import select_model_tier

    tier_info = select_model_tier(p, skill_name=skill, mode=m)
    return {
        "skill_name": skill,
        "skill_label": label,
        "should_emit_skill": specialist,
        "temperature": temp,
        "tier": tier_info["tier"],
        "playbook": build_cognitive_playbook(skill, time_window),
    }


def detect_user_correction_lesson(prompt: str) -> str:
    """Reflexion extractor: captures user style/behavior corrections cleanly."""
    p = (prompt or "").strip()
    if len(p) < 10 or len(p) > 260:
        return ""
    if not _CORRECTION_SIGNAL.search(p):
        return ""
    cleaned = re.sub(r"\s+", " ", p).strip()
    if len(cleaned) > 160:
        cleaned = cleaned[:160].strip() + "..."
    return f"Pelajaran gaya/koreksi user: {cleaned}"


def build_chat_system_prompt(prompt: str, ctx_block: str = "", mode: str = "auto") -> str:
    """Composes renyah natural system prompt with auto-gated specialist playbook & progressive SKILL.md."""
    act = analyze_skill(prompt, mode=mode)
    low_ctx = (ctx_block or "").lower()
    formal_direct = any(
        m in low_ctx for m in ("formal", "patuh", "tanpa bersikap sok akrab", "jangan sok asik", "jangan sok akrab")
    )
    if formal_direct and act["skill_name"] == "CASUAL_BANTER":
        playbook_txt = (
            "[MODE EKSEKUSI PATUH & FORMAL]\n"
            "- Pengguna meminta komunikasi formal, patuh, lugas, tanpa bercanda atau sok akrab.\n"
            "- Langsung eksekusi atau jawab ke inti secara hormat."
        )
    else:
        playbook_txt = act["playbook"]
    voice_rule = (
        "2) Jika ini obrolan biasa/suara, jawab alami & langsung tanpa daftar bullet atau simbol Markdown/bintang/URL."
        if not act["should_emit_skill"]
        else "2) Terapkan skill aktif di atas secara presisi, bebas basa-basi robotik, langsung mengena ke kebutuhan user (tetap enak dibacakan bila pertanyaan singkat)."
    )
    parts = [
        "Kamu adalah GEANZ (J.A.R.V.I.S.), rekan AI pribadi di laptop Windows user yang cerdas, jujur, akurat, dan ingat konteks percakapan.",
        playbook_txt,
    ]
    if act["should_emit_skill"]:
        from .godmode import format_progressive_skill_context

        mod_ctx = format_progressive_skill_context(prompt, max_skills=2, max_chars=900)
        if mod_ctx:
            parts.append(mod_ctx)
    parts.extend([
        "Aturan Gaya Jawab:",
        "1) DILARANG pembuka kaku/template ('Tentu!', 'Halo! Berikut adalah...') atau panggilan gombal berlebihan.",
        voice_rule,
        "3) Pengecualian kreatif/teknis: untuk kode, debug, riset mendalam, atau cerita, tulis dengan kualitas tajam dan siap pakai.",
    ])
    if ctx_block:
        parts.append(f"\nKONTEKS LAPTOP & MEMORI:\n{ctx_block}")
    return "\n".join(parts)
