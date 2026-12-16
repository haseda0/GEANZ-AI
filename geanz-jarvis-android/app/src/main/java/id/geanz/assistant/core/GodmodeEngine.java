package id.geanz.assistant.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Core Android Godmode coordinator providing tiered model routing (eco/standard/frontier),
 * Verification Gate checking across all multi-step tool outputs, cross-provider Critic support,
 * and canonical storage read-boundary enforcement.
 */
public final class GodmodeEngine {

    public enum Tier {
        ECO,
        STANDARD,
        FRONTIER
    }

    public static final class ParsedCommand {
        public final boolean explicitGodmode;
        public final String cleanPrompt;

        public ParsedCommand(boolean explicitGodmode, String cleanPrompt) {
            this.explicitGodmode = explicitGodmode;
            this.cleanPrompt = cleanPrompt == null ? "" : cleanPrompt;
        }
    }

    public static final class VerificationReport {
        public final boolean allVerified;
        public final List<String> failedSteps;
        public final String honestyNote;

        public VerificationReport(boolean allVerified, List<String> failedSteps, String honestyNote) {
            this.allVerified = allVerified;
            this.failedSteps = failedSteps == null ? Collections.emptyList() : Collections.unmodifiableList(failedSteps);
            this.honestyNote = honestyNote == null ? "" : honestyNote;
        }
    }

    public static final class RaceResult {
        public final int winnerIndex;
        public final String winnerEngine;
        public final String winnerReply;
        public final double winnerScore;

        public RaceResult(int winnerIndex, String winnerEngine, String winnerReply, double winnerScore) {
            this.winnerIndex = winnerIndex;
            this.winnerEngine = winnerEngine == null ? "" : winnerEngine;
            this.winnerReply = winnerReply == null ? "" : winnerReply;
            this.winnerScore = winnerScore;
        }
    }

    private static final Pattern GODMODE_PREFIX = Pattern.compile(
            "^(?:godmode|god\\s*mode|council|swarm)\\s*:\\s*(.+)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );
    private static final Pattern GODMODE_VOICE_PREFIX = Pattern.compile(
            "^(?:aktifkan\\s+mode\\s+dewa|mode\\s+dewa|mode\\s+godmode|godmode|god\\s*mode|council|swarm)(?:\\s*[:,]?\\s+|\\s*$)(.*)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );
    private static final Pattern QUESTION_EXPLANATION_GUARD = Pattern.compile(
            "^(?:apa(?:kah)?\\s+itu|apa\\s+(?:arti|fungsi|maksud)|jelaskan|bagaimana\\s+cara\\s+kerja|kenapa)\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Set<String> SAFE_PARALLEL_READ_TOOLS = new HashSet<>(Arrays.asList(
            "device_status",
            "read_notifications",
            "app_usage",
            "top_apps",
            "find_large_files",
            "list_files",
            "web_research",
            "read_phone_file",
            "search_phone_files",
            "read_phone_data",
            "recall",
            "clipboard_analyze"
    ));
    private static final Pattern FRONTIER_COMPLEXITY_SIGNAL = Pattern.compile(
            "\\b(audit|keamanan|kerentanan|security|vulnerability|ssrf|arsitektur|architecture|refactor|"
                    + "optimasi|algoritma|algorithm|debug|stacktrace|nullpointer|bandingkan|tradeoff|"
                    + "multi[- ]?langkah|deep\\s*dive|root\\s*cause|celah|hardening|penetration)\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CASUAL_SHORT_SIGNAL = Pattern.compile(
            "^(?:hai+|halo+|hi+|hey+|pagi|siang|sore|malam|apa\\s+kabar|makasih|terima\\s+kasih|thanks|thx|oke|ok|siap|wkwk+|haha+)(?:\\s+(?:geanz|jarvis|bro|bang|bos))?[!?.\\s]*$",
            Pattern.CASE_INSENSITIVE
    );

    private static final String[] SENSITIVE_PATH_MARKERS = {
            "/shared_prefs/",
            "/databases/",
            "geanz_prefs",
            "geanz_assistant_prefs",
            "geanz_memory.db",
            "secrets.properties",
            "/.env",
            ".keystore",
            ".jks",
            ".p12",
            ".pfx",
            ".pem",
            ".key",
            "id_rsa",
            "id_ed25519"
    };

    private GodmodeEngine() {}

    /** Parses `godmode:`, `council:`, or `swarm:` prefixes cleanly. */
    public static ParsedCommand parseCommand(String raw) {
        String s = raw == null ? "" : raw.trim();
        Matcher m = GODMODE_PREFIX.matcher(s);
        if (m.matches()) {
            return new ParsedCommand(true, m.group(1).trim());
        }
        return new ParsedCommand(false, s);
    }

    /** Parses spoken voice wake / quick-panel triggers (`mode godmode ...`, `aktifkan mode dewa`) while ignoring `?` info queries. */
    public static ParsedCommand parseVoiceOrTextCommand(String raw) {
        ParsedCommand strict = parseCommand(raw);
        if (strict.explicitGodmode) return strict;
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty() || s.contains("?") || QUESTION_EXPLANATION_GUARD.matcher(s).find()) {
            return new ParsedCommand(false, s);
        }
        Matcher vm = GODMODE_VOICE_PREFIX.matcher(s);
        if (vm.matches()) {
            String rest = vm.group(1) == null ? "" : vm.group(1).trim();
            String finalPrompt = rest.isEmpty()
                    ? "evaluasi kondisi HP, notifikasi penting, dan berikan 1 prioritas terbaik"
                    : rest;
            return new ParsedCommand(true, finalPrompt);
        }
        return new ParsedCommand(false, s);
    }

    /** Returns true only for read-only Android tools safe to execute concurrently. */
    public static boolean isSafeParallelReadTool(String tool) {
        return tool != null && SAFE_PARALLEL_READ_TOOLS.contains(tool.trim().toLowerCase(Locale.ROOT));
    }

    /** Counts leading independent read-only steps before the first `{{PREV}}` dependency or mutating action. */
    public static int countLeadingParallelSafeReads(List<String> tools, List<String> args) {
        if (tools == null || tools.isEmpty()) return 0;
        int count = 0;
        for (int i = 0; i < tools.size(); i++) {
            String t = tools.get(i);
            String a = (args != null && i < args.size() && args.get(i) != null) ? args.get(i) : "";
            if (!isSafeParallelReadTool(t)) break;
            if (i > 0 && a.contains("{{PREV}}")) break;
            count++;
        }
        return count;
    }

    /** Selects concise progressive modular skill guidance under a strict char budget for non-casual queries. */
    public static String selectModularSkillHints(String prompt, int maxChars) {
        if (prompt == null || prompt.trim().isEmpty() || maxChars <= 40) return "";
        String low = prompt.toLowerCase(Locale.ROOT);
        String[][] packs = {
                {"security_audit", "audit keamanan kerentanan celah ssrf injection auth pin tls hardening",
                        "Security-Audit: cek trust boundary, input validation, path kanonik/symlink, & SSRF sebelum menyimpulkan aman."},
                {"debug_rootcause", "error bug crash exception stacktrace gagal debug gradle test log kenapa rusak",
                        "Debug-Gate: buktikan akar masalah dari log/gejala nyata dulu, beri fix minimal & verifikasi ulang."},
                {"architecture_refactor", "arsitektur refactor modular desain kode java kotlin python api struktur godmode council",
                        "Arsitek-Council: bandingkan 2 opsi struktur + tradeoff sebelum memilih desain bersih bebas duplikasi."},
                {"research_verify", "riset berita fakta harga kurs perbandingan terbaru update analisis cek",
                        "Riset-Verifier: bedakan fakta live dari asumsi; tulis jujur bila sumber belum terverifikasi."},
                {"game_triage", "game mlbb delta force free fire aim fps lag baterai suhu notif",
                        "Game-Triage: gunakan alat sensor/FPS nyata (`game_coach_play`/`device_status`) dan jaga kestabilan termal."}
        };
        List<String> hits = new ArrayList<>();
        List<Integer> scores = new ArrayList<>();
        for (String[] pack : packs) {
            int sc = 0;
            for (String kw : pack[1].split("\\s+")) {
                if (!kw.isEmpty() && low.contains(kw)) sc++;
            }
            if (sc > 0) {
                hits.add("- [" + pack[0] + "] " + pack[2]);
                scores.add(sc);
            }
        }
        if (hits.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("[MODULAR SKILL TERPILIH]:");
        int used = sb.length();
        boolean[] picked = new boolean[hits.size()];
        for (int k = 0; k < Math.min(2, hits.size()); k++) {
            int bestIdx = -1;
            int bestScore = 0;
            for (int i = 0; i < hits.size(); i++) {
                if (!picked[i] && scores.get(i) > bestScore) {
                    bestScore = scores.get(i);
                    bestIdx = i;
                }
            }
            if (bestIdx < 0) break;
            picked[bestIdx] = true;
            String item = "\n" + hits.get(bestIdx);
            if (used + item.length() <= maxChars) {
                sb.append(item);
                used += item.length();
            }
        }
        String out = sb.toString();
        if (out.equals("[MODULAR SKILL TERPILIH]:")) return "";
        return out.length() > maxChars ? out.substring(0, maxChars - 3) + "..." : out;
    }

    /** Classifies the query into ECO (<1s flash-lite), STANDARD, or FRONTIER (deep reasoning + Critic). */
    public static Tier classifyTier(String prompt, String mode) {
        String p = prompt == null ? "" : prompt.trim();
        String m = mode == null ? "auto" : mode.trim().toLowerCase(Locale.ROOT);
        if ("godmode".equals(m) || "council".equals(m) || "swarm".equals(m) || "super".equals(m)) {
            return Tier.FRONTIER;
        }
        if (parseCommand(p).explicitGodmode) {
            return Tier.FRONTIER;
        }
        if ("research".equals(m)) {
            return Tier.STANDARD;
        }
        if (FRONTIER_COMPLEXITY_SIGNAL.matcher(p).find() || p.length() >= 320) {
            return Tier.FRONTIER;
        }
        if (p.length() <= 32 && (p.isEmpty() || CASUAL_SHORT_SIGNAL.matcher(p).matches())) {
            return Tier.ECO;
        }
        return Tier.STANDARD;
    }

    /** Keeps fast reliable primary Gemini model order first so interactive streaming never hits preview stalls. */
    public static String[] orderedGeminiModels(Tier tier, String[] baseModels) {
        if (baseModels == null || baseModels.length == 0) {
            return new String[0];
        }
        return baseModels.clone();
    }

    /** Honors low-latency thinkingBudget=0 whenever fastNoThink or UI JSON is requested. */
    public static boolean shouldDisableThinking(Tier tier, boolean fastNoThink, boolean isUiActionJson) {
        return fastNoThink || isUiActionJson;
    }

    /** Keeps instant local Android tools (<50ms) responsive even while Godmode UI mode is selected. */
    public static boolean shouldAllowFastDeviceShortcut(String mode, String routeTool) {
        if (routeTool == null || "llm_chat".equals(routeTool) || "godmode_council".equals(routeTool)) {
            return false;
        }
        String m = mode == null ? "auto" : mode.trim().toLowerCase(Locale.ROOT);
        return !"research".equals(m) && !"super".equals(m);
    }

    /** Runs blocking multi-model race ONLY when explicitly requested (`race:` / `compare:`), keeping streaming default! */
    public static boolean shouldUseBlockingRace(String mode, String prompt) {
        String p = prompt == null ? "" : prompt.trim().toLowerCase(Locale.ROOT);
        return p.startsWith("race:") || p.startsWith("compare:");
    }

    /** Runs synchronous second-provider Critic ONLY when explicitly requested (`council:` / `audit:`). */
    public static boolean shouldRunBlockingCritic(String mode, String prompt) {
        String p = prompt == null ? "" : prompt.trim().toLowerCase(Locale.ROOT);
        return p.startsWith("council:") || p.startsWith("audit:");
    }

    /** Contextually adjusts sampling temperature (AutoTune pattern) while keeping skill intent. */
    public static float autoTuneTemperature(String prompt, Tier tier, float fallbackTemp) {
        String low = prompt == null ? "" : prompt.toLowerCase(Locale.ROOT);
        if (low.matches("(?s).*\\b(audit|keamanan|security|bug|error|debug|stacktrace|exception|ssrf|refactor|patch)\\b.*")) {
            return 0.15f;
        }
        if (low.matches("(?s).*\\b(puisi|cerita|caption|threads|copywriting|humor|pantun|lirik|ide\\s+kreatif)\\b.*")) {
            return Math.max(0.72f, fallbackTemp);
        }
        if (tier == Tier.FRONTIER) {
            return Math.min(fallbackTemp, 0.28f);
        }
        return fallbackTemp;
    }

    /** Scores raced replies without favoring empty verbosity over concise accurate primary Gemini answers. */
    public static double scoreCandidateReply(String prompt, String engine, String reply) {
        String s = reply == null ? "" : reply.trim();
        if (s.isEmpty()) return -1000.0;
        double score = 0.0;
        int len = s.length();
        if (len < 40) {
            score -= 15.0;
        } else if (len <= 2400) {
            score += 16.0;
        } else {
            score += 10.0;
        }

        String low = s.toLowerCase(Locale.ROOT);
        if (prompt != null && !prompt.trim().isEmpty()) {
            int kwHits = 0;
            for (String tok : prompt.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9\\s]+", " ").split("\\s+")) {
                if (tok.length() >= 4 && low.contains(tok)) {
                    kwHits++;
                }
            }
            score += Math.min(24.0, kwHits * 6.0);
        }
        if (s.contains("`") || s.contains("```")) score += 8.0;
        if (s.contains("**") || s.contains("###") || s.contains("\n- ") || s.contains("\n1. ")) score += 8.0;

        String engLow = engine == null ? "" : engine.toLowerCase(Locale.ROOT);
        boolean hasTodo = low.contains("todo") || low.contains("tbd") || low.contains("fixme") || low.contains("// rest of");
        if (engLow.contains("gemini") && len >= 40 && !hasTodo) {
            score += 22.0; // Primary Gemini quality anchor
        }
        if (hasTodo) {
            score -= 45.0;
        }
        if (len < 60 && (low.contains("maaf") || low.contains("tidak bisa"))) {
            score -= 20.0;
        }
        return score;
    }

    /** Selects the highest-scoring non-empty reply among concurrently raced providers. */
    public static RaceResult pickBestRaceCandidate(String prompt, List<String> engines, List<String> replies) {
        if (replies == null || replies.isEmpty()) {
            return new RaceResult(-1, "", "", -1000.0);
        }
        int bestIdx = -1;
        double bestScore = -1001.0;
        for (int i = 0; i < replies.size(); i++) {
            String rep = replies.get(i);
            String eng = (engines != null && i < engines.size()) ? engines.get(i) : "Model#" + (i + 1);
            double sc = scoreCandidateReply(prompt, eng, rep);
            if (sc > bestScore) {
                bestScore = sc;
                bestIdx = i;
            }
        }
        if (bestIdx < 0) {
            return new RaceResult(-1, "", "", -1000.0);
        }
        String winEng = (engines != null && bestIdx < engines.size()) ? engines.get(bestIdx) : "";
        return new RaceResult(bestIdx, winEng, replies.get(bestIdx), bestScore);
    }

    /** Evaluates whether a single tool step output failed or was blocked. */
    public static boolean isStepOutputFailure(String tool, String output) {
        if (AgentSkillMemory.detectErrorSignal(tool, output)) {
            return true;
        }
        String low = output == null ? "" : output.trim().toLowerCase(Locale.ROOT);
        return low.startsWith("diblokir")
                || low.startsWith("gagal ")
                || low.startsWith("tidak ditemukan")
                || low.startsWith("tidak ada browser")
                || low.startsWith("tidak ada aplikasi")
                || low.startsWith("tidak dapat ")
                || low.startsWith("path tidak valid")
                || low.startsWith("url ")
                || low.contains("tidak diizinkan")
                || low.contains("http 401")
                || low.contains("http 403")
                || low.contains("http 500");
    }

    /** Runs the Verification Gate over every executed step so mid-plan errors cannot be masked by a later step. */
    public static VerificationReport verifyPlanObservations(List<String> stepTools, List<String> stepOutputs) {
        if (stepTools == null || stepOutputs == null || stepTools.isEmpty()) {
            return new VerificationReport(true, Collections.emptyList(), "");
        }
        int n = Math.min(stepTools.size(), stepOutputs.size());
        List<String> failed = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String tool = stepTools.get(i) == null ? "step_" + (i + 1) : stepTools.get(i);
            String out = stepOutputs.get(i) == null ? "" : stepOutputs.get(i).trim();
            if (isStepOutputFailure(tool, out)) {
                String snippet = out.replace('\n', ' ').trim();
                if (snippet.length() > 110) {
                    snippet = snippet.substring(0, 110) + "...";
                }
                failed.add(tool + ": " + (snippet.isEmpty() ? "(output kosong)" : snippet));
            }
        }
        if (failed.isEmpty()) {
            return new VerificationReport(true, Collections.emptyList(), "");
        }
        StringBuilder sb = new StringBuilder("**Status Verifikasi (Godmode Gate):** ");
        sb.append(failed.size()).append(" langkah belum tuntas — ");
        for (int i = 0; i < failed.size(); i++) {
            if (i > 0) sb.append("; ");
            sb.append(failed.get(i));
        }
        return new VerificationReport(false, failed, sb.toString());
    }

    /** Chooses the opposite provider for independent cross-check ("openai", "gemini", or ""). */
    public static String chooseCriticProvider(String primaryEngine, boolean hasGeminiKey, boolean hasOpenAiKey) {
        String eng = primaryEngine == null ? "" : primaryEngine.trim().toLowerCase(Locale.ROOT);
        if (eng.isEmpty() || "none".equals(eng) || "local".equals(eng) || "system".equals(eng) || "remote_pc".equals(eng)) {
            return "";
        }
        if (eng.contains("gemini")) {
            return hasOpenAiKey ? "openai" : "";
        }
        return hasGeminiKey ? "gemini" : "";
    }

    public static String buildCriticSystemPrompt(String assistantName) {
        String name = (assistantName == null || assistantName.trim().isEmpty()) ? "GEANZ" : assistantName.trim();
        return "Kamu adalah Auditor/Critic independen untuk " + name + ".\n"
                + "Periksa draf jawaban berikut terhadap permintaan pengguna secara singkat dan objektif.\n"
                + "ATURAN MUTLAK:\n"
                + "- Jika draf sudah akurat, aman, dan tidak mengarang fakta/eksekusi, balas HANYA tepat 2 huruf: OK\n"
                + "- Jika ada bug nyata, risiko keamanan, asumsi keliru, atau langkah krusial terlewat, tulis maksimal 3 poin singkat langsung (tanpa basa-basi).";
    }

    public static String buildCriticUserMessage(String prompt, String draftReply) {
        String p = prompt == null ? "" : prompt.trim();
        String d = draftReply == null ? "" : draftReply.trim();
        if (d.length() > 2600) {
            d = d.substring(0, 2600) + "\n...[dipotong]";
        }
        return "PERMINTAAN PENGGUNA:\n" + p + "\n\nDRAF JAWABAN UTAMA:\n" + d;
    }

    /** Formats a non-trivial Critic review; returns empty string when the Critic returned OK/no-op. */
    public static String formatCriticAppendix(String criticReply) {
        if (criticReply == null) return "";
        String clean = criticReply.trim();
        String normalized = clean.replace("`", "")
                .replace("*", "")
                .replaceAll("[.!?:\\s]+$", "")
                .trim()
                .toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()
                || "ok".equals(normalized)
                || "oke".equals(normalized)
                || "aman".equals(normalized)
                || "tidak ada masalah".equals(normalized)) {
            return "";
        }
        return "\n\n---\n**Catatan Critic (Cross-Check):**\n" + clean;
    }

    /** Identifies expendable temporary/recycler junk files without risking real user media or documents. */
    public static boolean isExpendableJunkFileName(String rawName, boolean includePartialDownloads) {
        if (rawName == null) return false;
        String nm = rawName.trim().toLowerCase(Locale.ROOT);
        if (nm.isEmpty() || ".".equals(nm) || "..".equals(nm)) return false;
        if (nm.endsWith(".tmp") || nm.endsWith(".temp") || nm.endsWith("_temp")
                || "thumbs.db".equals(nm) || ".ds_store".equals(nm)) {
            return true;
        }
        return includePartialDownloads && (nm.endsWith(".crdownload") || nm.endsWith(".part"));
    }

    /** Identifies dedicated OS/FileManager recycler & thumbnail cache directories safe to purge. */
    public static boolean isExpendableJunkDirName(String rawName) {
        if (rawName == null) return false;
        String nm = rawName.trim().toLowerCase(Locale.ROOT);
        return ".filemanagerrecycler".equals(nm)
                || ".thumbnails".equals(nm)
                || ".sstmp".equals(nm)
                || ".tmp".equals(nm)
                || ".recycle".equals(nm)
                || ".trash".equals(nm)
                || nm.startsWith(".trash-")
                || nm.startsWith(".trash_");
    }

    /** Enforces canonical storage boundary + blocks app-private prefs/DB/secrets reads even through symlinks. */
    public static boolean isSafeOwnerReadPath(String canonicalRoot, String canonicalTarget) {
        if (canonicalTarget == null || canonicalTarget.trim().isEmpty()) {
            return false;
        }
        String normTarget = canonicalTarget.trim().replace('\\', '/');
        while (normTarget.contains("//")) {
            normTarget = normTarget.replace("//", "/");
        }
        if (normTarget.contains("..")) {
            return false;
        }
        String lowTarget = normTarget.toLowerCase(Locale.ROOT);
        for (String marker : SENSITIVE_PATH_MARKERS) {
            if (lowTarget.contains(marker)) {
                return false;
            }
        }
        if (normTarget.startsWith("/data/local/tmp/geanz_")) {
            return true;
        }
        if (lowTarget.equals("/sdcard") || lowTarget.startsWith("/sdcard/")
                || lowTarget.equals("/storage/emulated/0") || lowTarget.startsWith("/storage/emulated/0/")) {
            return true;
        }
        if (canonicalRoot != null && !canonicalRoot.trim().isEmpty()) {
            String normRoot = canonicalRoot.trim().replace('\\', '/').replaceAll("/+$", "");
            if (!normRoot.isEmpty() && (lowTarget.equals(normRoot.toLowerCase(Locale.ROOT))
                    || lowTarget.startsWith((normRoot + "/").toLowerCase(Locale.ROOT)))) {
                return true;
            }
        }
        return false;
    }
}
