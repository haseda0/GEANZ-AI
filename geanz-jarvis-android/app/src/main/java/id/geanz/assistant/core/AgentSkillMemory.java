package id.geanz.assistant.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-JVM Self-Evolving Skill Library & Reflexion Experience Engine
 * inspired by Mobile-Agent-E (Tips & Shortcuts), AppAgentX, Voyager, and Reflexion.
 */
public final class AgentSkillMemory {

    private AgentSkillMemory() {}

    public static final class LessonEntry {
        public final long id;
        public final String kind; // "reflexion", "tip", "shortcut"
        public final String appPkg;
        public final String triggerText;
        public final String failedAction;
        public final String rootCause;
        public final String workingSolution;
        public final int successCount;

        public LessonEntry(
                long id,
                String kind,
                String appPkg,
                String triggerText,
                String failedAction,
                String rootCause,
                String workingSolution,
                int successCount
        ) {
            this.id = id;
            this.kind = kind == null ? "tip" : kind.trim().toLowerCase(Locale.ROOT);
            this.appPkg = appPkg == null ? "" : appPkg.trim();
            this.triggerText = triggerText == null ? "" : triggerText.trim();
            this.failedAction = failedAction == null ? "" : failedAction.trim();
            this.rootCause = rootCause == null ? "" : rootCause.trim();
            this.workingSolution = workingSolution == null ? "" : workingSolution.trim();
            this.successCount = Math.max(1, successCount);
        }
    }

    public static final class HudTarget {
        public final String label; // joystick, fire, fire_left, ads, reload, jump, crouch, sprint, bag, play
        public final int rx;
        public final int ry;
        public final String kind;
        public final int confidence;

        public HudTarget(String label, int rx, int ry, String kind, int confidence) {
            this.label = label == null ? "" : label.trim().toLowerCase(Locale.ROOT);
            this.rx = Math.max(0, Math.min(1000, rx));
            this.ry = Math.max(0, Math.min(1000, ry));
            this.kind = kind == null ? "button" : kind.trim().toLowerCase(Locale.ROOT);
            this.confidence = Math.max(1, Math.min(3, confidence));
        }
    }

    /** Ranks lessons by app-package match, token overlap with goal/error, and verified success frequency. */
    public static List<LessonEntry> rankLessons(
            List<LessonEntry> candidates,
            String query,
            String activePkg,
            int limit
    ) {
        if (candidates == null || candidates.isEmpty() || limit <= 0) return Collections.emptyList();
        String qLow = query == null ? "" : query.toLowerCase(Locale.ROOT);
        String pkgLow = activePkg == null ? "" : activePkg.trim().toLowerCase(Locale.ROOT);
        String[] qTokens = qLow.replaceAll("[^a-z0-9\\s._-]", " ").trim().split("\\s+");

        final Map<LessonEntry, Integer> scores = new LinkedHashMap<>();
        for (LessonEntry e : candidates) {
            if (e == null || e.workingSolution.isEmpty()) continue;
            int score = Math.min(8, e.successCount * 2);
            if ("reflexion".equals(e.kind)) score += 3;
            else if ("shortcut".equals(e.kind)) score += 2;

            if (!pkgLow.isEmpty() && !e.appPkg.isEmpty()) {
                String ep = e.appPkg.toLowerCase(Locale.ROOT);
                if (pkgLow.equals(ep)) score += 12;
                else if (pkgLow.contains(ep) || ep.contains(pkgLow)) score += 7;
            }
            String corpus = (e.triggerText + " " + e.failedAction + " " + e.rootCause + " " + e.workingSolution).toLowerCase(Locale.ROOT);
            for (String t : qTokens) {
                if (t.length() >= 3 && corpus.contains(t)) {
                    score += 3;
                }
            }
            scores.put(e, score);
        }

        List<LessonEntry> sorted = new ArrayList<>(scores.keySet());
        sorted.sort((a, b) -> {
            int sa = scores.getOrDefault(a, 0);
            int sb = scores.getOrDefault(b, 0);
            if (sa != sb) return Integer.compare(sb, sa);
            return Integer.compare(b.successCount, a.successCount);
        });
        return sorted.size() <= limit ? sorted : sorted.subList(0, limit);
    }

    /** Built-in baseline landscape FPS/MOBA HUD presets so pro controls work immediately even before calibration. */
    public static List<HudTarget> getBaselineGameHud(String activePkg) {
        String p = activePkg == null ? "" : activePkg.trim().toLowerCase(Locale.ROOT);
        List<HudTarget> out = new ArrayList<>();
        if (p.contains("garena.game.df") || p.contains("delta")) {
            out.add(new HudTarget("joystick", 190, 740, "joystick", 2));
            out.add(new HudTarget("sprint", 190, 465, "hold", 2));
            out.add(new HudTarget("fire", 830, 690, "fire", 2));
            out.add(new HudTarget("fire_left", 115, 555, "fire", 2));
            out.add(new HudTarget("ads", 915, 515, "ads", 2));
            out.add(new HudTarget("reload", 745, 765, "button", 2));
            out.add(new HudTarget("jump", 910, 685, "button", 2));
            out.add(new HudTarget("crouch", 805, 885, "button", 2));
            out.add(new HudTarget("prone", 905, 885, "button", 2));
            out.add(new HudTarget("heal", 350, 905, "button", 2));
            out.add(new HudTarget("deploy", 840, 900, "button", 2));
        } else if (p.contains("freefire") || p.contains("tencent.ig") || p.contains("pubg")) {
            out.add(new HudTarget("joystick", 170, 735, "joystick", 1));
            out.add(new HudTarget("fire", 870, 725, "fire", 1));
            out.add(new HudTarget("ads", 915, 515, "ads", 1));
            out.add(new HudTarget("reload", 730, 885, "button", 1));
            out.add(new HudTarget("jump", 935, 635, "button", 1));
            out.add(new HudTarget("crouch", 845, 895, "button", 1));
        } else if (p.contains("mobile.legends")) {
            out.add(new HudTarget("joystick", 165, 745, "joystick", 1));
            out.add(new HudTarget("attack", 895, 795, "fire", 1));
            out.add(new HudTarget("skill1", 755, 825, "button", 1));
            out.add(new HudTarget("skill2", 805, 675, "button", 1));
            out.add(new HudTarget("skill3", 900, 610, "button", 1));
        }
        return out;
    }

    /** Merges persisted calibrated HUD targets over baseline presets (higher confidence wins). */
    public static List<HudTarget> mergeHudTargets(String activePkg, List<HudTarget> learned) {
        Map<String, HudTarget> merged = new LinkedHashMap<>();
        for (HudTarget base : getBaselineGameHud(activePkg)) {
            merged.put(base.label, base);
        }
        if (learned != null) {
            for (HudTarget t : learned) {
                if (t == null || t.label.isEmpty()) continue;
                HudTarget prev = merged.get(t.label);
                if (prev == null || t.confidence >= prev.confidence) {
                    merged.put(t.label, t);
                }
            }
        }
        List<HudTarget> out = new ArrayList<>(merged.values());
        out.sort(Comparator.comparing(a -> a.label));
        return out;
    }

    /** Parses calibration spec such as `"fire:875,705;ads:915,495;joystick:170,740"`. */
    public static List<HudTarget> parseHudSpec(String spec) {
        if (spec == null || spec.trim().isEmpty()) return Collections.emptyList();
        List<HudTarget> out = new ArrayList<>();
        for (String item : spec.split("[;\\n]+")) {
            String trimmed = item.trim();
            int colon = trimmed.indexOf(':');
            if (colon <= 0) continue;
            String label = trimmed.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String coords = trimmed.substring(colon + 1).trim();
            String[] xy = coords.split("[,\\s]+");
            if (xy.length < 2) continue;
            try {
                int rx = Integer.parseInt(xy[0].trim());
                int ry = Integer.parseInt(xy[1].trim());
                if (rx >= 0 && rx <= 1000 && ry >= 0 && ry <= 1000) {
                    String kind = label.contains("joy") ? "joystick"
                            : (label.contains("fire") || label.contains("attack") ? "fire"
                            : (label.contains("ads") || label.contains("scope") ? "ads" : "button"));
                    out.add(new HudTarget(label, rx, ry, kind, 3));
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    /** Formats compact guidance (HUD map + learned Tips + Reflexion fixes) for LLM context injection. */
    public static String buildPromptGuidance(
            String goal,
            String activePkg,
            List<LessonEntry> lessons,
            List<HudTarget> learnedHud
    ) {
        StringBuilder sb = new StringBuilder();
        List<HudTarget> hud = mergeHudTargets(activePkg, learnedHud);
        if (!hud.isEmpty()) {
            sb.append("PETA HUD KONTROL GAME (rx,ry 0..1000; sesuaikan jika posisi di screenshot tampak bergeser):\n");
            for (HudTarget t : hud) {
                sb.append("- ").append(t.label).append(": rx=").append(t.rx).append(", ry=").append(t.ry)
                        .append(t.confidence >= 2 ? " [terkalibrasi]" : " [estimasi]").append("\n");
            }
        }
        List<LessonEntry> topLessons = rankLessons(lessons, goal, activePkg, 8);
        String qLow = goal == null ? "" : goal.toLowerCase(Locale.ROOT);
        String pkgLow = activePkg == null ? "" : activePkg.trim().toLowerCase(Locale.ROOT);
        String[] qTokens = qLow.replaceAll("[^a-z0-9\\s._-]", " ").trim().split("\\s+");
        List<LessonEntry> relevantLessons = new ArrayList<>();
        for (LessonEntry l : topLessons) {
            if (l.successCount < 0) continue;
            if (isRelevantToPrompt(l, qTokens, pkgLow)) {
                relevantLessons.add(l);
                if (relevantLessons.size() >= 5) break;
            }
        }
        if (!relevantLessons.isEmpty()) {
            sb.append("PENGALAMAN & SOLUSI TERPELAJARI (pakai cara ini, hindari kesalahan lama):\n");
            for (LessonEntry l : relevantLessons) {
                sb.append("- [").append(l.kind.toUpperCase(Locale.ROOT)).append("]");
                if (!l.rootCause.isEmpty()) sb.append(" Hindari '").append(l.failedAction).append("' (").append(l.rootCause).append(") -> ");
                else sb.append(" ");
                sb.append(l.workingSolution).append(" (").append(l.successCount).append("x berhasil)\n");
            }
        }
        return sb.toString().trim();
    }

    private static boolean isRelevantToPrompt(LessonEntry l, String[] qTokens, String pkgLow) {
        String ePkg = l.appPkg == null ? "" : l.appPkg.trim().toLowerCase(Locale.ROOT);
        if (!pkgLow.isEmpty() && pkgLow.equals(ePkg)) return true;
        String hay = (l.triggerText + " " + l.rootCause + " " + l.workingSolution).toLowerCase(Locale.ROOT);
        for (String tok : qTokens) {
            if (tok.length() >= 3 && hay.contains(tok)) return true;
        }
        return false;
    }

    /** Detects recoverable failures or stuck loops in tool/agent outputs so Reflexion can trigger. */
    public static boolean detectErrorSignal(String tool, String output) {
        if (output == null || output.trim().isEmpty()) return true;
        String low = output.toLowerCase(Locale.ROOT);
        if (low.contains("tidak dapat menyelesaikan")
                || low.contains("agen berhenti lebih awal")
                || low.contains("batas ") && low.contains("langkah tercapai")
                || low.contains("shizuku belum berjalan")
                || low.contains("shizuku ipc error")
                || low.contains("butuh shizuku")
                || low.contains("tidak ditemukan di perangkat")
                || low.contains("gagal menutup aplikasi")
                || low.contains("gagal membuka layar recent")
                || low.contains("terjadi kendala:")
                || low.contains("format aksi agen")) {
            return true;
        }
        if ("open_app".equals(tool) && (low.contains("gagal") || low.contains("tidak ditemukan"))) {
            return true;
        }
        return false;
    }

    /** Checks whether raw strings represent poisoned accidental romantic nicknames from noisy auto-memory. */
    public static boolean isPoisonedPersonaMemory(String text) {
        if (text == null) return false;
        String low = text.toLowerCase(Locale.ROOT);
        return (low.contains("'cinta'") || low.contains("\"cinta\"") || low.contains("nama cinta") || low.contains("memanggil user cinta") || low.contains("dirinya dengan nama 'cinta'"))
                || (low.contains("'sayang'") || low.contains("\"sayang\"") || low.contains("panggil sayang"));
    }
}
