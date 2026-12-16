package id.geanz.assistant.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * On-Demand Cognitive Skill Pack, Auto-Gate Router, Reflexion Lesson Extractor,
 * and Mem0-style Contextual Memory Ranker.
 */
public final class CognitiveSkills {

    public static final class SuggestionChip {
        public final String label;
        public final String command;

        public SuggestionChip(String label, String command) {
            this.label = label;
            this.command = command;
        }
    }

    public static final class ParsedReply {
        public final String cleanMarkdown;
        public final List<SuggestionChip> suggestions;

        public ParsedReply(String cleanMarkdown, List<SuggestionChip> suggestions) {
            this.cleanMarkdown = cleanMarkdown;
            this.suggestions = suggestions;
        }
    }

    public static final class SkillActivation {
        public final String skillName;
        public final String skillLabel;
        public final boolean shouldEmitSkill;
        public final boolean allowSuggestionChips;
        public final float temperature;
        public final String playbook;
        public final String modularSkillHints;

        public SkillActivation(
                String skillName,
                String skillLabel,
                boolean shouldEmitSkill,
                boolean allowSuggestionChips,
                float temperature,
                String playbook
        ) {
            this(skillName, skillLabel, shouldEmitSkill, allowSuggestionChips, temperature, playbook, "");
        }

        public SkillActivation(
                String skillName,
                String skillLabel,
                boolean shouldEmitSkill,
                boolean allowSuggestionChips,
                float temperature,
                String playbook,
                String modularSkillHints
        ) {
            this.skillName = skillName;
            this.skillLabel = skillLabel;
            this.shouldEmitSkill = shouldEmitSkill;
            this.allowSuggestionChips = allowSuggestionChips;
            this.temperature = temperature;
            this.playbook = playbook;
            this.modularSkillHints = modularSkillHints == null ? "" : modularSkillHints;
        }
    }

    public static final class MemoryEntry {
        public final String content;
        public final String tags;
        public final int importance;

        public MemoryEntry(String content, String tags, int importance) {
            this.content = content == null ? "" : content;
            this.tags = tags == null ? "" : tags;
            this.importance = importance;
        }
    }

    private static final Pattern SUGGESTION_TAG = Pattern.compile(
            "\\[\\[SARAN\\s*:\\s*([^|\\]\\n]{2,36})\\s*\\|\\s*([^\\]\\n]{2,140})\\]\\]",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern QUESTION_OR_CHAT_GUARD = Pattern.compile(
            "\\b(apakah|kenapa|mengapa|bagaimana|gimana|ngapain|jawab|ngerti|paham|maksud|bukan\\s+suruh|jangan\\s+(?:buka|main|jalan)|apa\\s+itu|jelaskan)\\b|\\?",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern AGENT_SIGNAL = Pattern.compile(
            "\\b(jalankan otomatis|otomatiskan|kontrol layar|multi[- ]?langkah|agen live|mainkan|serang|tembak|maju dan serang|full kontrol|full control|mode pro|kalibrasi)\\b|\\b(buka|masuk)\\b.{1,40}\\b(?:lalu|terus|trus|kemudian|dan|sambil)?\\s*(?:kirim|ketik|putar|cari|klik|pencet|tutup|scroll|balas|mainkan|serang)\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern DEBUG_SIGNAL = Pattern.compile(
            "\\b(error|exception|crash|bug|gagal|fail(?:ed)?|nullpointer|stack\\s*trace|debug|perbaiki\\s+(?:kode|bug|error|build|gradle)|missing\\s+dependency|kenapa\\s+.{0,30}(?:error|crash|rusak|stuck|mati|gagal))\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CODE_SIGNAL = Pattern.compile(
            "\\b(kode|code|script|skrip|kotlin|java|python|csharp|c#|unity|godot|unreal|js|javascript|typescript|sql|api|gradle|android|react|html|css|refactor|arsitektur|algoritma|shader|game\\s*dev)\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern DEVICE_SIGNAL = Pattern.compile(
            "\\b(notifikasi|notif|baterai|ram|cache|storage|penyimpanan|suhu|lemot|boros|aplikasi berat|briefing pintar|pemakaian\\s+(?:hp|aplikasi))\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CREATIVE_SIGNAL = Pattern.compile(
            "\\b(caption|threads|instagram|tweet|copywriting|puisi|cerita|kisah|dongeng|surat|email|hook|bio|lirik)\\b|(?:buatkan|tuliskan)\\s+(?:status|ucapan|naskah|skrip\\s+video)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern BRAINSTORM_SIGNAL = Pattern.compile(
            "\\b(ide|konsep|brainstorm|fitur\\s+baru|alternatif|inovasi|mekanik|kira-kira\\s+enaknya|bagusnya\\s+gimana)\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern STRATEGY_SIGNAL = Pattern.compile(
            "\\b(saran|strategi|keputusan|pilih(?:an)?|bingung|solusi|optimalkan|karir|bisnis|produktivitas|tips|rencana|prioritas|terbaik|inisiatif|briefing|menurutmu|evaluasi)\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern RESEARCH_SIGNAL = Pattern.compile(
            "\\b(berita|news|bandingkan|perbedaan|riset|fakta|tren|analisis|analisa|terbaru|hari ini|harga|kurs|apa itu)\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CORRECTION_SIGNAL = Pattern.compile(
            "\\b(jangan\\s+(?:terlalu\\s+)?(?:kaku|formal|lebay|gombal|panggil|panjang|pendek|bertele-tele)|kurang\\s+(?:santai|renyah|jelas|singkat)|terlalu\\s+(?:kaku|formal|panjang|lebay)|bukan\\s+gitu|salah\\s*(?:bro|bang|geanz)?[, ]+maksud(?:ku|nya)|ubah\\s+gaya\\s+bicara|mulai\\s+sekarang\\s+panggil)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private static final Set<String> STOPWORDS = new HashSet<>(Arrays.asList(
            "yang", "untuk", "dengan", "dari", "pada", "agar", "biar", "saat", "ketika",
            "sekarang", "aku", "kamu", "saya", "ini", "itu", "nya", "dan", "atau",
            "tolong", "coba", "dong", "bro", "yang", "di", "ke", "apa", "gimana"
    ));

    private CognitiveSkills() {}

    public static String selectCognitiveSkillName(String userPrompt, String mode) {
        return analyzeSkill(userPrompt, mode).skillName;
    }

    public static SkillActivation analyzeSkill(String userPrompt, String mode) {
        String p = userPrompt == null ? "" : userPrompt.trim();
        String m = mode == null ? "auto" : mode.trim().toLowerCase(Locale.ROOT);
        String skill;

        if ("godmode".equals(m) || "council".equals(m) || "swarm".equals(m)
                || GodmodeEngine.parseCommand(p).explicitGodmode) {
            skill = "GODMODE_COUNCIL";
        } else if ("research".equals(m)) {
            skill = "RESEARCH_SYNTHESIS";
        } else if (!QUESTION_OR_CHAT_GUARD.matcher(p).find() && AGENT_SIGNAL.matcher(p).find()) {
            skill = "AUTONOMOUS_AGENT_STRATEGIST";
        } else if (DEBUG_SIGNAL.matcher(p).find()) {
            skill = "SYSTEMATIC_DEBUGGER";
        } else if (CODE_SIGNAL.matcher(p).find()) {
            skill = "CODING_ARCHITECT";
        } else if (DEVICE_SIGNAL.matcher(p).find()) {
            skill = "DEVICE_TRIAGE_STRATEGIST";
        } else if (CREATIVE_SIGNAL.matcher(p).find()) {
            skill = "CREATIVE_HUMANIZER";
        } else if (BRAINSTORM_SIGNAL.matcher(p).find()) {
            skill = "BRAINSTORM_PARTNER";
        } else if ("super".equals(m) || STRATEGY_SIGNAL.matcher(p).find()) {
            skill = "FIRST_PRINCIPLES_CHIEF";
        } else if (RESEARCH_SIGNAL.matcher(p).find()) {
            skill = "RESEARCH_SYNTHESIS";
        } else {
            skill = "CASUAL_BANTER";
        }

        boolean specialist = !"CASUAL_BANTER".equals(skill);
        String label = labelForSkill(skill);
        float temp = temperatureForSkill(skill);
        String modular = specialist ? GodmodeEngine.selectModularSkillHints(p, 420) : "";
        return new SkillActivation(
                skill,
                label,
                specialist,
                specialist,
                temp,
                buildCognitivePlaybook(skill, "Hari Ini"),
                modular
        );
    }

    public static SkillActivation analyzeSkill(String userPrompt, String mode, String timeGreeting) {
        SkillActivation base = analyzeSkill(userPrompt, mode);
        String win = (timeGreeting == null || timeGreeting.trim().isEmpty()) ? "Hari Ini" : timeGreeting.trim();
        return new SkillActivation(
                base.skillName,
                base.skillLabel,
                base.shouldEmitSkill,
                base.allowSuggestionChips,
                base.temperature,
                buildCognitivePlaybook(base.skillName, win),
                base.modularSkillHints
        );
    }

    public static String labelForSkill(String skillName) {
        switch (skillName == null ? "" : skillName) {
            case "GODMODE_COUNCIL": return "Godmode Council";
            case "SYSTEMATIC_DEBUGGER": return "Debug & Sistem";
            case "CODING_ARCHITECT": return "Arsitek Kode";
            case "BRAINSTORM_PARTNER": return "Brainstorm Ide";
            case "FIRST_PRINCIPLES_CHIEF": return "Otak Strategi";
            case "RESEARCH_SYNTHESIS": return "Riset Fakta";
            case "CREATIVE_HUMANIZER": return "Kreatif Natural";
            case "DEVICE_TRIAGE_STRATEGIST": return "Analis HP";
            case "AUTONOMOUS_AGENT_STRATEGIST": return "Agen Otonom";
            case "CASUAL_BANTER":
            default: return "Santai";
        }
    }

    private static float temperatureForSkill(String skillName) {
        switch (skillName == null ? "" : skillName) {
            case "GODMODE_COUNCIL": return 0.28f;
            case "SYSTEMATIC_DEBUGGER": return 0.22f;
            case "RESEARCH_SYNTHESIS": return 0.25f;
            case "AUTONOMOUS_AGENT_STRATEGIST": return 0.25f;
            case "CODING_ARCHITECT": return 0.28f;
            case "DEVICE_TRIAGE_STRATEGIST": return 0.35f;
            case "FIRST_PRINCIPLES_CHIEF": return 0.42f;
            case "CASUAL_BANTER": return 0.72f;
            case "BRAINSTORM_PARTNER": return 0.76f;
            case "CREATIVE_HUMANIZER": return 0.78f;
            default: return 0.55f;
        }
    }

    public static String buildCognitivePlaybook(String skillName, String timeGreeting) {
        String tg = (timeGreeting == null || timeGreeting.trim().isEmpty()) ? "Hari Ini" : timeGreeting.trim();
        switch (skillName == null ? "" : skillName) {
            case "GODMODE_COUNCIL":
                return "[SKILL AKTIF: Godmode Council · First-Principles + Verification Gate · Waktu: " + tg + "]\n"
                        + "- Bedah masalah dari tiga sudut pandang inti: (1) Akar teknis/logika, (2) Risiko/celah tersembunyi, dan (3) Eksekusi paling presisi.\n"
                        + "- Verifikasi semua hasil tool atau kode terlebih dahulu sebelum menyimpulkan sukses; laporkan jujur jika ada bagian yang gagal/belum terverifikasi.\n"
                        + "- Jika perlu eksekusi multi-alat (`device_status`, `web_research`, `read_phone_file`), keluarkan JSON `steps` dengan `synthesize:true`.";
            case "SYSTEMATIC_DEBUGGER":
                return "[SKILL AKTIF: Systematic Debugger · Superpowers + Reflexion]\n"
                        + "- Diagnosa akar masalah dari log/gejala nyata lebih dulu, DILARANG menebak-nebak asal tambal.\n"
                        + "- Jelaskan penyebab inti dengan bahasa renyah tanpa bertele-tele, beri fix paling bersih, plus 1 cara verifikasi & potensi edge-case.\n"
                        + "- Self-check sebelum menjawab: pastikan solusi langsung mengena ke bug-nya, bukan teori umum.";
            case "CODING_ARCHITECT":
                return "[SKILL AKTIF: Coding & Game-Dev Architect · Superpowers]\n"
                        + "- Rancang kode modular, rapi, aman performa, tanpa duplikasi logika (Unity C#, Java/Kotlin, Python, JS/Web).\n"
                        + "- Langsung kasih kode/arsitektur siap pakai + catatan singkat alasan desain & celah yang dijaga.\n"
                        + "- Self-check: hindari placeholder TODO atau snippet setengah jadi.";
            case "BRAINSTORM_PARTNER":
                return "[SKILL AKTIF: Brainstorming & Tradeoff Partner · Superpowers]\n"
                        + "- Bantu pecah kebuntuan ide dengan gaya ngobrol asik tapi tajam: tawarkan 2-3 arah konsep berbeda lengkap dengan plus-minus nyatanya.\n"
                        + "- Tunjukkan mana pilihan paling menjanjikan dan alasannya, lalu lempar 1 pertanyaan pancingan untuk mengasah ide berikutnya.";
            case "FIRST_PRINCIPLES_CHIEF":
                return "[SKILL AKTIF: First-Principles Strategist · Waktu: " + tg + "]\n"
                        + "- Kupas masalah sampai akarnya dengan jernih & santai, JANGAN menjawab klise 'tergantung kebutuhanmu'.\n"
                        + "- Beri sikap tegas: **Rekomendasi #1 Terbaik**, **Blind Spot yang Sering Terlewat**, dan **1 Aksi Nyata Sekarang**.\n"
                        + "- Self-check: jawaban harus terasa seperti saran teman jenius, bukan template presentasi kaku.";
            case "RESEARCH_SYNTHESIS":
                return "[SKILL AKTIF: Deep Research & Fact Synthesizer]\n"
                        + "- Utamakan data live yang tersedia; rangkum fakta, angka, dan perbedaan sudut pandang secara jernih dan renyah.\n"
                        + "- Jika ada data yang belum lengkap atau meragukan, katakan jujur—jangan mengarang.";
            case "CREATIVE_HUMANIZER":
                return "[SKILL AKTIF: Creative Copy & Anti-AI-Slop Humanizer]\n"
                        + "- Tulis dengan ritme alami manusia: segar, mengalir, berkarakter, bebas klise AI ('tentu!', 'bukan sekadar X melainkan Y', atau daftar bertubi-tubi yang kaku).\n"
                        + "- Sesuaikan panjang dan intonasi persis dengan platform/permintaan pengguna.";
            case "DEVICE_TRIAGE_STRATEGIST":
                return "[SKILL AKTIF: Proactive Device & Notification Analyst · Waktu: " + tg + "]\n"
                        + "- Baca sinyal baterai, RAM, penyimpanan, dan notifikasi masuk secara cerdas.\n"
                        + "- Soroti hanya yang benar-benar penting dengan nada santai-membantu, lalu tawarkan eksekusi tool nyata di HP.";
            case "AUTONOMOUS_AGENT_STRATEGIST":
                return "[SKILL AKTIF: Autonomous Multi-Step Planner · Open-AutoGLM]\n"
                        + "- Untuk tugas nyata di layar atau alur lintas aplikasi, pecah jadi rencana presisi menggunakan tool HP/`ui_agent` dan verifikasi tiap tahap.\n"
                        + "- Jangan pernah mengklaim aksi sudah selesai sebelum tool benar-benar mengonfirmasinya.";
            case "CASUAL_BANTER":
            case "PROACTIVE_COMPANION":
            default:
                return "[MODE OBROLAN SANTAI · Auto-Gate OFF · Waktu: " + tg + "]\n"
                        + "- Pengguna sedang ngobrol santai/ringan — JANGAN keluarkan kerangka analisis berat atau daftar bullet kaku!\n"
                        + "- Jawab renyah, santai, cerdas, hangat, sesekali witty tipis kayak teman dekat yang pintar (1-3 kalimat mengalir).\n"
                        + "- DILARANG memakai pembuka robotik ('Tentu!', 'Halo, ada yang bisa dibantu?') atau panggilan gombal berlebihan ('cintaku', 'sayangku').\n"
                        + "- DILARANG menambahkan tag saran atau chip aksi tambahan pada obrolan santai ini.";
        }
    }

    public static final class UserFact {
        public final String key;
        public final String value;
        public final int importance;
        public final String summary;

        public UserFact(String key, String value, int importance, String summary) {
            this.key = key == null ? "" : key.trim();
            this.value = value == null ? "" : value.trim();
            this.importance = Math.max(1, Math.min(3, importance));
            this.summary = summary == null ? "" : summary.trim();
        }
    }

    /** Zero-LLM deterministic user identity & preference extractor (JNI Rust + pure-JVM parity). */
    public static List<UserFact> extractUserProfileFacts(String userPrompt) {
        List<UserFact> out = new ArrayList<>();
        if (userPrompt == null || userPrompt.trim().isEmpty()) return out;
        String nativeRaw = NativeBridge.extractUserFactsRaw(userPrompt);
        String[] nameTriggers = {
                "nama lengkapku ", "namaku adalah ", "nama aku adalah ", "nama saya adalah ",
                "namaku ", "nama aku ", "nama saya ", "panggil aku ", "panggil saya ",
                "sebut aku ", "call me ", "my name is ", "kenalin aku ", "kenalin saya "
        };
        if (nativeRaw != null) {
            if (nativeRaw.trim().isEmpty()) return out;
            for (String line : nativeRaw.split("\\n")) {
                String[] p = line.split("\\t", 4);
                if (p.length >= 4 && !p[0].trim().isEmpty() && !p[1].trim().isEmpty()) {
                    String cleanVal = sanitizeUserFactValue(p[0], p[1]);
                    if (cleanVal.isEmpty()) continue;
                    int imp = 2;
                    try { imp = Integer.parseInt(p[2].trim()); } catch (Exception ignored) {}
                    String summary = "user_name".equalsIgnoreCase(p[0].trim())
                            ? ("Nama/panggilan user adalah " + cleanVal)
                            : sanitizeSummaryText(p[3], p[1], cleanVal);
                    out.add(new UserFact(p[0], cleanVal, imp, summary));
                }
            }
            return out;
        }
        String trimmed = userPrompt.trim();
        if (trimmed.length() > 400 || trimmed.contains("?") || trimmed.startsWith("[")) return out;
        String low = trimmed.toLowerCase(Locale.ROOT);
        String[] qPrefixes = {"siapa namaku", "siapa nama aku", "siapa nama saya", "siapa aku", "apa nama", "ingat namaku", "kamu ingat namaku"};
        for (String qp : qPrefixes) {
            if (low.startsWith(qp)) return out;
        }
        for (String pat : nameTriggers) {
            int pos = low.indexOf(pat);
            if (pos >= 0) {
                String after = sanitizeUserFactValue("user_name", cleanFactTailPureJava(trimmed.substring(pos + pat.length())));
                String[] words = after.isEmpty() ? new String[0] : after.split("\\s+");
                if (!after.isEmpty() && after.length() <= 36 && words.length <= 4 && !looksSecretPureJava(after)) {
                    String lv = after.toLowerCase(Locale.ROOT);
                    if (!"apa".equals(lv) && !"siapa".equals(lv) && !"gimana".equals(lv) && !"tidak".equals(lv) && !"bukan".equals(lv)) {
                        out.add(new UserFact("user_name", after, 3, "Nama/panggilan user adalah " + after));
                        break;
                    }
                }
            }
        }
        String[][] prefTriggers = {
                {"game favoritku ", "favorite_game", "Game favorit user"},
                {"suka main ", "favorite_game", "User suka main"},
                {"hero favoritku ", "favorite_hero", "Hero favorit MLBB user"},
                {"hero andalanku ", "favorite_hero", "Hero andalan MLBB user"},
                {"hobiku ", "hobby", "Hobi user"},
                {"pekerjaanku ", "occupation", "Pekerjaan user"},
                {"aku tinggal di ", "city", "Domisili user"},
                {"rumahku di ", "city", "Domisili user"}
        };
        for (String[] spec : prefTriggers) {
            int pos = low.indexOf(spec[0]);
            if (pos >= 0) {
                String after = cleanFactTailPureJava(trimmed.substring(pos + spec[0].length()));
                if (after.length() >= 2 && after.length() <= 48 && !looksSecretPureJava(after)) {
                    out.add(new UserFact(spec[1], after, 2, spec[2] + ": " + after));
                }
            }
        }
        return out;
    }

    private static String cleanFactTailPureJava(String raw) {
        if (raw == null) return "";
        String s = raw.trim().replaceAll("^[\"'.,!?:;\\s]+|[\"'.,!?:;\\s]+$", "");
        String[] cuts = {" dan ", " tapi ", " terus ", " soalnya ", " karena ", "\n", ",", "."};
        for (String cut : cuts) {
            int pos = s.toLowerCase(Locale.ROOT).indexOf(cut);
            if (pos >= 2) s = s.substring(0, pos).trim();
        }
        String[] noise = {" ya", " bro", " bang", " dong", " nih", " sih", " geanz", " jarvis"};
        boolean changed = true;
        while (changed) {
            changed = false;
            String low = s.toLowerCase(Locale.ROOT);
            for (String suf : noise) {
                if (low.endsWith(suf) && s.length() > suf.length() + 1) {
                    s = s.substring(0, s.length() - suf.length()).trim();
                    changed = true;
                }
            }
        }
        return s;
    }

    private static final Pattern PROFANITY_TOKEN_PATTERN = Pattern.compile(
            "\\b(?:b+a+n+g+s+a+t+|a+n+j+i+n+g+|b+a+b+i+|t+o+l+o+l+|b+e+g+o+|g+o+b+l+o+k+|n+g+[aei]?n*t+o+t+|k+o+n+t+o+l+|m+e+m+e+k+|b+a+j+i+n+g+a+n+|b+r+e+n+g+s+e+k+|j+a+n+c+[ou]k+|a+s+u+|b+u+d+a+k+|s+a+m+p+a+h+|b+\\*+)\\b",
            Pattern.CASE_INSENSITIVE
    );

    /** Removes profanity/insults from extracted identity fields while preserving real user names cleanly. */
    public static String sanitizeUserFactValue(String key, String raw) {
        if (raw == null) return "";
        String cleaned = PROFANITY_TOKEN_PATTERN.matcher(raw).replaceAll(" ");
        cleaned = cleaned.replaceAll("\\s{2,}", " ").replaceAll("^[\"'.,!?:;\\s-]+|[\"'.,!?:;\\s-]+$", "").trim();
        if ("user_name".equalsIgnoreCase(key == null ? "" : key.trim())) {
            String low = cleaned.toLowerCase(Locale.ROOT);
            if (cleaned.length() <= 1
                    || low.matches("^(?:apa|siapa|gimana|tidak|bukan|gue|gua|aku|saya|kamu|lu+|lo+|dia|mereka|kasidah|cinta|sayang)$")) {
                return "";
            }
        }
        return cleaned;
    }

    private static String sanitizeSummaryText(String summary, String rawVal, String cleanVal) {
        if (summary == null || summary.trim().isEmpty()) return "";
        String out = rawVal != null && !rawVal.isEmpty() ? summary.replace(rawVal, cleanVal) : summary;
        return PROFANITY_TOKEN_PATTERN.matcher(out).replaceAll("").replaceAll("\\s{2,}", " ").trim();
    }

    private static boolean prefersFormalDirectTone(String memoryCtx) {
        if (memoryCtx == null || memoryCtx.isEmpty()) return false;
        String low = memoryCtx.toLowerCase(Locale.ROOT);
        return low.contains("formal") || low.contains("patuh")
                || low.contains("tanpa bersikap sok akrab")
                || low.contains("jangan sok asik")
                || low.contains("jangan sok akrab")
                || low.contains("tanpa bercanda");
    }

    private static boolean looksSecretPureJava(String val) {
        String low = val.toLowerCase(Locale.ROOT);
        return low.contains("aiza") || low.contains("sk-") || low.contains("gsk_")
                || low.contains("otp") || low.contains("password") || low.contains("pin ");
    }

    /** Reflexion detector: captures user style/behavior corrections for durable lesson memory. */
    public static String detectUserCorrectionLesson(String userPrompt) {
        if (userPrompt == null) return "";
        String p = userPrompt.trim();
        if (p.length() < 10 || p.length() > 260) return "";
        if (!CORRECTION_SIGNAL.matcher(p).find()) return "";
        String cleaned = p.replaceAll("\\s+", " ").trim();
        if (cleaned.length() > 160) {
            cleaned = cleaned.substring(0, 160).trim() + "...";
        }
        return "Pelajaran gaya/koreksi user: " + cleaned;
    }

    /** Mem0-style contextual scorer: boosts relevant memories + high-importance Reflexion lessons. */
    public static List<MemoryEntry> rankMemoryEntries(List<MemoryEntry> entries, String query, int limit) {
        if (entries == null || entries.isEmpty() || limit <= 0) {
            return new ArrayList<>();
        }
        Set<String> qTokens = tokenizeMeaningful(query);
        final class Scored {
            final MemoryEntry entry;
            final int score;
            final int idx;

            Scored(MemoryEntry entry, int score, int idx) {
                this.entry = entry;
                this.score = score;
                this.idx = idx;
            }
        }
        List<Scored> scored = new ArrayList<>(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            MemoryEntry e = entries.get(i);
            int score = Math.max(1, e.importance) * 4;
            String tagLow = e.tags.toLowerCase(Locale.ROOT);
            if ("lesson".equals(tagLow) || "preference".equals(tagLow)) {
                score += 6;
            }
            if (!qTokens.isEmpty()) {
                Set<String> mTokens = tokenizeMeaningful(e.content + " " + e.tags);
                for (String qt : qTokens) {
                    if (mTokens.contains(qt)) {
                        score += 10;
                    } else {
                        for (String mt : mTokens) {
                            if (mt.length() >= 4 && (mt.contains(qt) || qt.contains(mt))) {
                                score += 5;
                                break;
                            }
                        }
                    }
                }
            }
            scored.add(new Scored(e, score, i));
        }
        scored.sort((a, b) -> {
            int cmp = Integer.compare(b.score, a.score);
            return cmp != 0 ? cmp : Integer.compare(a.idx, b.idx);
        });
        int take = Math.min(limit, scored.size());
        List<MemoryEntry> out = new ArrayList<>(take);
        for (int i = 0; i < take; i++) {
            out.add(scored.get(i).entry);
        }
        return out;
    }

    private static Set<String> tokenizeMeaningful(String text) {
        Set<String> tokens = new HashSet<>();
        if (text == null) return tokens;
        String norm = text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9\\s]+", " ");
        for (String tok : norm.split("\\s+")) {
            if (tok.length() >= 3 && !STOPWORDS.contains(tok)) {
                tokens.add(tok);
            }
        }
        return tokens;
    }

    public static ParsedReply extractSuggestions(String rawReply) {
        if (rawReply == null || rawReply.isEmpty()) {
            return new ParsedReply("", new ArrayList<>());
        }
        List<SuggestionChip> chips = new ArrayList<>();
        Matcher m = SUGGESTION_TAG.matcher(rawReply);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String lbl = m.group(1).trim();
            String cmd = m.group(2).trim();
            if (!lbl.isEmpty() && !cmd.isEmpty() && chips.size() < 3) {
                chips.add(new SuggestionChip(lbl, cmd));
            }
            m.appendReplacement(sb, "");
        }
        m.appendTail(sb);
        String cleaned = sb.toString()
                .replaceAll("\\n{3,}", "\n\n")
                .trim();
        return new ParsedReply(cleaned, chips);
    }

    public static List<SuggestionChip> suggestAfterTool(String tool, String output) {
        List<SuggestionChip> list = new ArrayList<>();
        String lowOut = output == null ? "" : output.toLowerCase(Locale.ROOT);
        switch (tool == null ? "" : tool) {
            case "read_notifications":
                if (!lowOut.contains("belum ada") && !lowOut.contains("tidak ada")) {
                    list.add(new SuggestionChip("Prioritaskan Penting", "otak super: analisa semua notifikasi masuk barusan, mana yang paling penting dan sarankan balasannya"));
                }
                break;
            case "clean_cache":
                list.add(new SuggestionChip("Bersih Total", "bersihkan total hp"));
                list.add(new SuggestionChip("Mode Dewa", "aktifkan mode dewa"));
                break;
            case "deep_clean_hp":
                list.add(new SuggestionChip("Mode Dewa", "aktifkan mode dewa"));
                list.add(new SuggestionChip("Status HP", "cek baterai dan RAM HP"));
                break;
            case "close_all_apps":
                list.add(new SuggestionChip("Bersih Total", "bersihkan total hp"));
                list.add(new SuggestionChip("Status HP", "cek baterai dan RAM HP"));
                break;
            case "device_mode":
                list.add(new SuggestionChip("Mode Normal", "aktifkan mode normal"));
                list.add(new SuggestionChip("Bersih Total", "bersihkan total hp"));
                break;
            case "device_setting":
                list.add(new SuggestionChip("Mode Dewa", "aktifkan mode dewa"));
                list.add(new SuggestionChip("Status HP", "cek baterai dan RAM HP"));
                break;
            case "game_coach_play":
                list.add(new SuggestionChip("Cek Ilmu AI", "apa yang sudah kamu pelajari"));
                list.add(new SuggestionChip("Mode Normal", "aktifkan mode normal"));
                break;
            case "auto_troubleshoot":
                list.add(new SuggestionChip("Mode Dewa", "aktifkan mode dewa"));
                list.add(new SuggestionChip("Cek Ilmu AI", "apa yang sudah kamu pelajari"));
                break;
            case "ui_agent":
                list.add(new SuggestionChip("Ilmu Terpelajari", "apa yang sudah kamu pelajari"));
                break;
            case "agent_brain_stats":
                list.add(new SuggestionChip("Pro Game", "mode pro delta force"));
                list.add(new SuggestionChip("Diagnosa HP", "diagnosa dan perbaiki hp lemot"));
                break;
            case "find_large_files":
                list.add(new SuggestionChip("Rapikan Download", "rapikan folder download"));
                list.add(new SuggestionChip("Bersih Cache", "bersihkan cache hp"));
                break;
            case "device_status":
                list.add(new SuggestionChip("Briefing Pintar", "briefing pintar sekarang"));
                list.add(new SuggestionChip("App Terboros", "cek pemakaian aplikasi"));
                break;
            case "app_usage":
                list.add(new SuggestionChip("Evaluasi Kebiasaan", "evaluasi pemakaian aplikasi dan beri saran fokus terbaik untukku"));
                break;
            case "learn_device":
                list.add(new SuggestionChip("Briefing AI", "briefing pintar sekarang"));
                list.add(new SuggestionChip("Pemakaian HP", "cek pemakaian aplikasi"));
                break;
            default:
                break;
        }
        return list;
    }

    /** Builds system prompt with renyah natural persona + auto-gated specialist playbook/chips. */
    public static String buildAssistantSystemPrompt(
            String assistantName,
            SkillActivation act,
            String deviceCtx,
            String memoryCtx,
            String historyCtx,
            String webContext
    ) {
        SkillActivation active = act != null ? act : analyzeSkill("", "auto", "Hari Ini");
        boolean formalDirect = prefersFormalDirectTone(memoryCtx);
        String playbookText = (formalDirect && "CASUAL_BANTER".equals(active.skillName))
                ? "[MODE EKSEKUSI PATUH & FORMAL · Waktu: Hari Ini]\n"
                    + "- Pengguna meminta komunikasi formal, patuh, lugas, dan langsung pada inti/eksekusi.\n"
                    + "- DILARANG bersikap sok akrab, bercanda ('wkwk'/'haha'), berdalih, atau menanyakan balik jika perintah bisa langsung dijalankan."
                : active.playbook;
        StringBuilder sb = new StringBuilder();
        sb.append("Kamu adalah ").append(assistantName)
                .append(", asisten AI pribadi milik pengguna yang cerdas, jujur, akurat, dan benar-benar mengingat percakapan & profil pengguna.\n")
                .append(playbookText).append("\n");
        if (active.shouldEmitSkill && !active.modularSkillHints.isEmpty()) {
            sb.append(active.modularSkillHints).append("\n");
        }
        sb.append("Aturan Gaya Bicara & Kecepatan Kilat:\n")
                .append("- ATURAN EKSEKUSI MUTLAK: Jika user menyuruh mengirim/membalas chat, membuka app, membersihkan sampah/cache HP (`deep_clean_hp`/`clean_cache`), atau mengubah setelan, JANGAN cuma menulis draf/saran manual atau bertanya 'mau dijalankan?' — LANGSUNG keluarkan JSON `steps` untuk dieksekusi di giliran ini!\n")
                .append("- Pembersihan HP menyeluruh/file recycler (`.FileManagerRecycler` / `*_temp`) HARUS memakai `deep_clean_hp`, bukan `organize_downloads`.\n")
                .append("- Jawab langsung ke inti dalam 1-2 kalimat padat atau JSON aksi tanpa basa-basi robotik.\n")
                .append(formalDirect
                        ? "- Ikuti PROFIL PERMANEN PENGGUNA secara ketat: gunakan panggilan formal yang diinginkan user (jangan ganti nama lain!), bersikap hormat/patuh tanpa sok akrab atau bercanda. DILARANG memanggil 'Cinta' atau 'Sayang'.\n"
                        : "- Utamakan menyebut nama pengguna persis sesuai PROFIL PERMANEN PENGGUNA di memori (jika belum tersimpan, pakai nama panggilan user atau 'Bro'). DILARANG mengarang nama lain atau memanggil 'Cinta'/'Sayang'.\n");
        if (deviceCtx != null && !deviceCtx.isEmpty()) {
            sb.append("Konteks HP & situasi saat ini:\n").append(deviceCtx).append("\n");
        }
        if (memoryCtx != null && !memoryCtx.isEmpty()) {
            sb.append(memoryCtx).append("\n");
        }
        if (historyCtx != null && !historyCtx.isEmpty()) {
            sb.append(historyCtx).append("\n");
        }
        if (webContext != null && !webContext.isEmpty()) {
            sb.append("=== DATA WEB / BERITA LIVE TERKINI ===\n").append(webContext).append("\n=== AKHIR DATA LIVE ===\n");
        }
        sb.append("Jika pengguna meminta aksi perangkat eksplisit, inspeksi multi-alat sebelum menyimpulkan, atau tugas berantai (misal: 'cek kondisi HP & notif lalu sarankan yang terbaik'), balas HANYA JSON tunggal valid (tanpa teks lain) berformat:\n")
                .append("{\"steps\":[{\"tool\":\"...\",\"arg\":\"...\"}],\"synthesize\":true_atau_false,\"reply\":\"kalimat ringkas jujur\"}\n")
                .append("Setel `synthesize:true` jika kamu memanggil alat pengumpul data (`device_status`, `read_notifications`, `app_usage`, `top_apps`, `find_large_files`, `list_files`, `web_research`, `recall`) agar kamu mendapat hasilnya kembali lalu merangkum analisis terbaiknya!\n")
                .append("Tool tersedia: open_app (nama_app), open_browser (situs_atau_url|opsional_browser misal YouTube|brave), ui_agent (tujuan_otonom_lintas_app), torch (on/off/toggle), volume_control (up/down/mute), ")
                .append("system_panel (wifi/bluetooth/battery/display), sys_toggle (wifi_on/wifi_off/data_on/data_off/bt_on/bt_off/dark_on/dark_off/saver_on/saver_off), ")
                .append("brightness (0-100), media_control (playpause/next/prev), global_nav (back/home/recents/notifications/quick_settings/lock/scroll_down/scroll_up), ")
                .append("device_mode (dewa/gaming/hemat/normal), deep_clean_hp, close_all_apps (tutup_semua_aplikasi_terbuka_dan_verifikasi_recent_apps), device_setting (rotasi_on/rotasi_off/dnd_on/dnd_off/hz_60/hz_90/hz_120/anim_0.25/timeout_60/autobright_on/vol_media_80/screenshot_save), ")
                .append("game_coach_play (nama_game_dan_tujuan), auto_troubleshoot (keluhan_masalah), learn_skill_note (aturan/tips_dari_user), agent_brain_stats, ")
                .append("clean_cache, top_apps, app_usage, force_stop (nama_satu_app_bukan_all_apps), list_files (folder), read_phone_file (path_lengkap), search_phone_files (kata_kunci), read_phone_data (contacts|sms|call_log|calendar|query), find_large_files, organize_downloads, screen_vision (pertanyaan), read_notifications (filter), ")
                .append("reply_notification (nama_atau_app|isi_balasan), set_alarm (H:MM|label), set_timer (detik|label), google_search, youtube_search, maps_search, ")
                .append("dial_number, web_research (query), read_url (https://...|instruksi), llm_summarize (instruksi|||{{PREV}}), learn_device, ")
                .append("whatsapp_send (nomor_atau_nama|isi_atau_{{PREV}}), remember, recall, clipboard_analyze, clipboard_copy.\n")
                .append("Gunakan `ui_agent` HANYA jika pengguna benar-benar menyuruh membuka/mengendalikan aplikasi atau bermain game. JIKA pengguna sedang bertanya ('jawab', 'kenapa', 'ngerti gak', 'ngapain buka', 'bukan suruh main'), menegur, atau mengajak diskusi, DILARANG memanggil `open_app` / `ui_agent` — jawab langsung saja!\n")
                .append("Di game (Delta Force, MLBB, Free Fire), pakai `game_coach_play` atau `ui_agent` yang memakai kontrol 2-jari (`move_aim`, `move_fire`, `strafe_fire`, `curved_aim`) & radar visual lokal. Untuk MEMBALAS WhatsApp/chat masuk: WAJIB utamakan `reply_notification (nama|isi_balasan)` (<100ms dari background tanpa buka layar!). Pakai `whatsapp_send` HANYA jika tidak ada notifikasi masuk.\n")
                .append("Aturan mutlak: jangan mengklaim pesan WA terkirim sebelum `reply_notification`/`ui_agent` benar-benar berhasil, jangan mengarang angka/status.\n");
        if (active.allowSuggestionChips) {
            sb.append("Untuk jawaban teks Markdown langsung (bukan JSON), akhiri jawaban HANYA jika benar-benar ada langkah lanjut berguna dengan 1-2 baris tag aksi persis seperti:\n")
                    .append("[[SARAN: Label 2-3 Kata | perintah lengkap bila chip ini diklik]]");
        } else {
            sb.append("Mode santai aktif: jawab singkat, renyah, mengalir tanpa daftar bullet dan JANGAN mengeluarkan tag SARAN apapun.");
        }
        return sb.toString();
    }

    public static String buildSynthesisSystemPrompt(String assistantName, String timeWindow) {
        String tg = (timeWindow == null || timeWindow.trim().isEmpty()) ? "Hari Ini" : timeWindow.trim();
        return "Kamu adalah " + assistantName + ", rekan AI pribadi pengguna (" + tg + ") yang cepat, cerdas, dan anti basa-basi.\n"
                + "Kamu BARU SAJA memperoleh OBSERVASI NYATA di bawah ini. Ringkas dalam maksimal 3-4 poin singkat padat (DILARANG memuji berlebihan atau menyebut 'Cinta'/'Sayang'), berikan 1 rekomendasi terbaik langsung (tanpa mengarang data), "
                + "dan di baris paling akhir sertakan 1-2 saran aksi singkat berformat:\n"
                + "[[SARAN: Label Singkat | perintah tepat bila diklik]]";
    }

    /** Detects ultra-short affirmative follow-ups so pending suggestion actions run immediately without extra LLM turns. */
    public static boolean isShortConfirmCommand(String raw) {
        String s = GameVisionAnalyzer.normalizeStretchedWords(raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT))
                .replaceAll("[!?.]+$", "").trim();
        return s.matches("^(?:ya+|iya+|ok+|oke+|siap+|gass*|jalankan+|laksanakan|eksekusi|lakukan|lakuin|kirim+|kirimkan|kirim sekarang|balas sekarang|lanjut+|lanjutkan|coba sekarang)$");
    }

    /** Normalizes LLM-emitted chip commands (e.g. `send_whatsapp_message(...)`) into native executable routes. */
    public static String normalizeSuggestedCommand(String cmd) {
        if (cmd == null) return "";
        String trimmed = cmd.trim();
        java.util.regex.Matcher mSendWa = java.util.regex.Pattern.compile(
                "^(?:send_whatsapp_message|reply_notification|whatsapp_send)\\s*\\((.*)\\)$",
                java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.DOTALL
        ).matcher(trimmed);
        if (mSendWa.matches()) {
            String args = mSendWa.group(1);
            String target = "";
            String msg = "";
            java.util.regex.Matcher mt = java.util.regex.Pattern.compile("(?:contact|target|to)\\s*=\\s*\"([^\"]+)\"").matcher(args);
            if (mt.find()) target = mt.group(1).trim();
            java.util.regex.Matcher mm = java.util.regex.Pattern.compile("(?:message|msg|text|body)\\s*=\\s*\"([^\"]+)\"").matcher(args);
            if (mm.find()) msg = mm.group(1).trim();
            if (target.isEmpty() && args.contains("|")) {
                String[] parts = args.split("\\|", 2);
                target = parts[0].replace("\"", "").trim();
                msg = parts[1].replace("\"", "").trim();
            }
            if (!target.isEmpty() && !msg.isEmpty()) {
                return "balas " + target + ": " + msg;
            }
        }
        return trimmed;
    }

    public static String describeTimeWindow(int hour24) {
        if (hour24 >= 0 && hour24 < 5) return "Dini Hari";
        if (hour24 < 11) return "Pagi";
        if (hour24 < 15) return "Siang";
        if (hour24 < 19) return "Sore";
        return "Malam";
    }
}
