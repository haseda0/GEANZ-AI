package id.geanz.assistant.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-JVM planning, batching, history-sliding, and loop-guard core for GEANZ's
 * 100-step autonomous UI agent (inspired by Open-AutoGLM and DroidRun).
 */
public final class AgentLoopEngine {

    public static final int DEFAULT_MAX_STEPS = 100;
    public static final int MIN_MAX_STEPS = 10;
    public static final int MAX_ALLOWED_STEPS = 200;
    public static final int MAX_MICRO_BATCH = 4;
    public static final int MAX_PLAN_TOOLS = 20;

    private AgentLoopEngine() {}

    /**
     * Verification Gate (parity with Desktop agent_loop): rejects premature `done` immediately after a failed UI step
     * unless already rejected once, at step budget, or `summary` explicitly acknowledges failure.
     */
    public static boolean shouldRejectPrematureDone(
            boolean lastFailed,
            boolean alreadyRejectedOnce,
            int executedSteps,
            int maxSteps,
            String summary
    ) {
        return shouldRejectPrematureDone(lastFailed, alreadyRejectedOnce, executedSteps, maxSteps, summary, "", null);
    }

    /** Verification Gate overload checking both failed actions and unverified Recents/close-app claims. */
    public static boolean shouldRejectPrematureDone(
            boolean lastFailed,
            boolean alreadyRejectedOnce,
            int executedSteps,
            int maxSteps,
            String summary,
            String goal,
            List<String> history
    ) {
        if (alreadyRejectedOnce || executedSteps >= maxSteps) {
            return false;
        }
        String s = summary == null ? "" : summary.trim().toLowerCase(Locale.ROOT);
        boolean acknowledgesFailure = s.matches(
                "(?s).*\\b(gagal|tidak\\s+(?:ditemukan|berhasil|bisa)|kendala|error|diblokir|batal|timeout|masih\\s+terbuka|terkunci)\\b.*"
        );
        if (acknowledgesFailure) {
            return false;
        }
        if (lastFailed) {
            return true;
        }
        String gLow = goal == null ? "" : goal.toLowerCase(Locale.ROOT);
        boolean closeAppsGoal = (gLow.contains("tutup") || gLow.contains("close") || gLow.contains("closing"))
                && (gLow.contains("semua") || gLow.contains("recent") || gLow.contains("aplikasi"));
        if (closeAppsGoal && history != null && !history.isEmpty()) {
            boolean performedDismiss = false;
            for (String h : history) {
                if (h == null) continue;
                String hl = h.toLowerCase(Locale.ROOT);
                if ((hl.contains("tap_text(") || hl.contains("tap_xy(") || hl.contains("swipe("))
                        && hl.contains("-> ok")) {
                    performedDismiss = true;
                    break;
                }
            }
            if (!performedDismiss) {
                return true;
            }
        }
        return false;
    }

    /** Clamps user-configured autonomous step budget into safe [10, 200], defaulting 100. */
    public static int clampMaxSteps(int requested) {
        if (requested <= 0) return DEFAULT_MAX_STEPS;
        return Math.max(MIN_MAX_STEPS, Math.min(MAX_ALLOWED_STEPS, requested));
    }

    /** Single normalized UI automation instruction (supports raw px and 0..1000 spatial rx/ry). */
    public static final class AgentAction {
        public final String action;
        public final String target;
        public final String text;
        public final int x;
        public final int y;
        public final int x2;
        public final int y2;
        public final int rx;
        public final int ry;
        public final int rx2;
        public final int ry2;
        public final int rx3;
        public final int ry3;
        public final int rx4;
        public final int ry4;
        public final int durationMs;
        public final int repeat;
        public final String reason;

        public AgentAction(
                String action,
                String target,
                String text,
                int x,
                int y,
                int x2,
                int y2,
                String reason
        ) {
            this(action, target, text, x, y, x2, y2, -1, -1, -1, -1, -1, -1, -1, -1, -1, 1, reason);
        }

        public AgentAction(
                String action,
                String target,
                String text,
                int x,
                int y,
                int x2,
                int y2,
                int rx,
                int ry,
                int rx2,
                int ry2,
                String reason
        ) {
            this(action, target, text, x, y, x2, y2, rx, ry, rx2, ry2, -1, -1, -1, -1, -1, 1, reason);
        }

        public AgentAction(
                String action,
                String target,
                String text,
                int x,
                int y,
                int x2,
                int y2,
                int rx,
                int ry,
                int rx2,
                int ry2,
                int durationMs,
                int repeat,
                String reason
        ) {
            this(action, target, text, x, y, x2, y2, rx, ry, rx2, ry2, -1, -1, -1, -1, durationMs, repeat, reason);
        }

        public AgentAction(
                String action,
                String target,
                String text,
                int x,
                int y,
                int x2,
                int y2,
                int rx,
                int ry,
                int rx2,
                int ry2,
                int rx3,
                int ry3,
                int rx4,
                int ry4,
                int durationMs,
                int repeat,
                String reason
        ) {
            this.action = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
            this.target = target == null ? "" : target.trim();
            this.text = text == null ? "" : text.trim();
            this.x = x;
            this.y = y;
            this.x2 = x2;
            this.y2 = y2;
            this.rx = rx;
            this.ry = ry;
            this.rx2 = rx2;
            this.ry2 = ry2;
            this.rx3 = rx3;
            this.ry3 = ry3;
            this.rx4 = rx4;
            this.ry4 = ry4;
            this.durationMs = durationMs;
            this.repeat = Math.max(1, Math.min(12, repeat));
            this.reason = reason == null ? "" : reason.trim();
        }

        public String signature() {
            String base = action + "|" + target + "|" + text + "|"
                    + x + "," + y + "," + rx + "," + ry + "|"
                    + x2 + "," + y2 + "," + rx2 + "," + ry2;
            if (rx3 >= 0 || ry3 >= 0 || rx4 >= 0 || ry4 >= 0) {
                base += "|" + rx3 + "," + ry3 + "," + rx4 + "," + ry4;
            }
            if (durationMs > 0 || repeat > 1) {
                return base + "|" + durationMs + "x" + repeat;
            }
            return base;
        }

        /** Quantized bucket signature (~90px grid) so slightly jittered identical menu taps still trip loop checks. */
        public String loopBucketSignature() {
            int bx = x >= 0 ? x / 90 : -1;
            int by = y >= 0 ? y / 90 : -1;
            int brx = rx >= 0 ? rx / 90 : -1;
            int bry = ry >= 0 ? ry / 90 : -1;
            int bx2 = x2 >= 0 ? x2 / 90 : -1;
            int by2 = y2 >= 0 ? y2 / 90 : -1;
            int brx2 = rx2 >= 0 ? rx2 / 90 : -1;
            int bry2 = ry2 >= 0 ? ry2 / 90 : -1;
            return action + "|" + target + "|" + text + "|"
                    + bx + "," + by + "," + brx + "," + bry + "|"
                    + bx2 + "," + by2 + "," + brx2 + "," + bry2;
        }
    }

    /** Parsed LLM response containing 1..4 sequential micro-batch actions. */
    public static final class AgentDecision {
        public final boolean valid;
        public final String errorMessage;
        public final List<AgentAction> actions;
        public final String reason;

        public AgentDecision(boolean valid, String errorMessage, List<AgentAction> actions, String reason) {
            this.valid = valid;
            this.errorMessage = errorMessage == null ? "" : errorMessage;
            this.actions = actions == null ? Collections.emptyList() : Collections.unmodifiableList(actions);
            this.reason = reason == null ? "" : reason;
        }
    }

    /** Parses single-action or micro-batch JSON output from the UI agent model. */
    public static AgentDecision parseDecision(String rawDecision) {
        String jsonStr = LlmProtocol.extractJsonPayload(rawDecision);
        if (jsonStr.isEmpty() || (!jsonStr.startsWith("{") && !jsonStr.startsWith("["))) {
            String msg = rawDecision == null || rawDecision.trim().isEmpty()
                    ? "Agen tidak menerima keputusan aksi UI dari AI."
                    : rawDecision.trim();
            return new AgentDecision(false, msg, Collections.emptyList(), "");
        }

        try {
            Object parsed = AgentPlan.parseRawJson(jsonStr);
            List<AgentAction> list = new ArrayList<>();
            String topReason = "";
            if (parsed instanceof List<?>) {
                appendBatchActions((List<?>) parsed, "", list);
            } else if (parsed instanceof Map<?, ?>) {
                Map<?, ?> obj = (Map<?, ?>) parsed;
                topReason = asString(obj.get("reason"));
                Object batchRaw = obj.containsKey("actions") ? obj.get("actions")
                        : (obj.containsKey("steps") ? obj.get("steps") : obj.get("plan"));
                if (batchRaw instanceof List<?>) {
                    appendBatchActions((List<?>) batchRaw, topReason, list);
                } else {
                    AgentAction single = parseSingleAction(obj, topReason);
                    if (!single.action.isEmpty()) {
                        list.add(single);
                    }
                }
            } else {
                return new AgentDecision(false, "Format aksi agen tidak valid: " + rawDecision, Collections.emptyList(), "");
            }
            if (list.isEmpty()) {
                return new AgentDecision(false, "Format aksi agen kosong.", Collections.emptyList(), topReason);
            }
            return new AgentDecision(true, "", list, topReason);
        } catch (Exception e) {
            return new AgentDecision(false, "Format aksi agen tidak valid: " + rawDecision, Collections.emptyList(), "");
        }
    }

    private static void appendBatchActions(List<?> batchArr, String topReason, List<AgentAction> out) {
        int cap = Math.min(MAX_MICRO_BATCH, batchArr.size());
        for (int i = 0; i < cap; i++) {
            Object item = batchArr.get(i);
            if (!(item instanceof Map<?, ?>)) continue;
            AgentAction act = parseSingleAction((Map<?, ?>) item, topReason);
            if (!act.action.isEmpty()) {
                out.add(act);
            }
        }
    }

    private static AgentAction parseSingleAction(Map<?, ?> obj, String fallbackReason) {
        String r = asString(obj.get("reason"));
        if (r.isEmpty()) r = fallbackReason == null ? "" : fallbackReason;
        String actName = asString(obj.get("action"));
        if (actName.isEmpty()) actName = asString(obj.get("type"));
        if (actName.isEmpty()) actName = asString(obj.get("cmd"));
        if (actName.isEmpty()) actName = asString(obj.get("command"));
        if (actName.isEmpty()) actName = asString(obj.get("tool"));
        int dur = obj.containsKey("duration_ms")
                ? asInt(obj.get("duration_ms"), -1)
                : asInt(obj.get("duration"), -1);
        int rep = obj.containsKey("repeat")
                ? asInt(obj.get("repeat"), 1)
                : asInt(obj.get("count"), 1);
        return new AgentAction(
                actName,
                asString(obj.get("target")),
                asString(obj.get("text")),
                asInt(obj.get("x"), -1),
                asInt(obj.get("y"), -1),
                asInt(obj.get("x2"), -1),
                asInt(obj.get("y2"), -1),
                asInt(obj.get("rx"), -1),
                asInt(obj.get("ry"), -1),
                asInt(obj.get("rx2"), -1),
                asInt(obj.get("ry2"), -1),
                asInt(obj.get("rx3"), -1),
                asInt(obj.get("ry3"), -1),
                asInt(obj.get("rx4"), -1),
                asInt(obj.get("ry4"), -1),
                dur,
                rep,
                r
        );
    }

    /** Resolves screen pixel `[x, y]`, preferring 0..1000 normalized `rx, ry` when provided. */
    public static int[] resolvePrimaryPoint(AgentAction act, int screenW, int screenH) {
        if (act == null) return new int[]{-1, -1};
        if (act.rx >= 0 && act.rx <= 1000 && act.ry >= 0 && act.ry <= 1000) {
            return resolveNormalizedPoint(act.rx, act.ry, screenW, screenH);
        }
        if (act.x <= 0 && act.y <= 0) return new int[]{-1, -1};
        return new int[]{act.x, act.y};
    }

    /** Resolves end pixel `[x2, y2]` for swipe/drag gestures, preferring `rx2, ry2` when provided. */
    public static int[] resolveEndPoint(AgentAction act, int screenW, int screenH) {
        if (act == null) return new int[]{-1, -1};
        if (act.rx2 >= 0 && act.rx2 <= 1000 && act.ry2 >= 0 && act.ry2 <= 1000) {
            return resolveNormalizedPoint(act.rx2, act.ry2, screenW, screenH);
        }
        if (act.x2 <= 0 && act.y2 <= 0) return new int[]{-1, -1};
        return new int[]{act.x2, act.y2};
    }

    /** Resolves second finger start `[x3, y3]` for simultaneous multi-touch gaming gestures. */
    public static int[] resolveSecondaryStartPoint(AgentAction act, int screenW, int screenH) {
        if (act == null) return new int[]{-1, -1};
        if (act.rx3 >= 0 && act.rx3 <= 1000 && act.ry3 >= 0 && act.ry3 <= 1000) {
            return resolveNormalizedPoint(act.rx3, act.ry3, screenW, screenH);
        }
        return new int[]{-1, -1};
    }

    /** Resolves second finger end `[x4, y4]` for simultaneous aim+move or fire+strafe gestures. */
    public static int[] resolveSecondaryEndPoint(AgentAction act, int screenW, int screenH) {
        if (act == null) return new int[]{-1, -1};
        if (act.rx4 >= 0 && act.rx4 <= 1000 && act.ry4 >= 0 && act.ry4 <= 1000) {
            return resolveNormalizedPoint(act.rx4, act.ry4, screenW, screenH);
        }
        return new int[]{-1, -1};
    }

    public static int[] resolveNormalizedPoint(int rx, int ry, int screenW, int screenH) {
        if (rx < 0 || rx > 1000 || ry < 0 || ry > 1000) return new int[]{-1, -1};
        return new int[]{
                (int) Math.round((rx / 1000.0) * screenW),
                (int) Math.round((ry / 1000.0) * screenH)
        };
    }

    private static String asString(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static int asInt(Object o, int fallback) {
        if (o == null) return fallback;
        try {
            return (int) Math.round(Double.parseDouble(String.valueOf(o).trim()));
        } catch (Exception e) {
            return fallback;
        }
    }

    /** Compresses long execution logs (up to 100+ steps) into a compact sliding window. */
    public static String formatHistoryWindow(List<String> history, int windowSize) {
        if (history == null || history.isEmpty()) return "";
        int keep = Math.max(4, windowSize);
        int total = history.size();
        StringBuilder sb = new StringBuilder();
        int start = 0;
        if (total > keep) {
            start = total - keep;
            sb.append("(Ringkasan: ").append(start).append(" langkah awal sudah selesai dijalankan; berikut ")
                    .append(keep).append(" langkah terakhir:)\n");
        }
        for (int i = start; i < total; i++) {
            sb.append("- ").append(history.get(i)).append("\n");
        }
        return sb.toString().trim();
    }

    /** Captures screenshots selectively to balance multi-step speed and visual accuracy. */
    public static boolean shouldCaptureScreenshot(
            int step,
            boolean hasA11y,
            int uiTreeLength,
            boolean lastFailed,
            boolean loopWarning
    ) {
        return step <= 1
                || !hasA11y
                || uiTreeLength < 240
                || lastFailed
                || loopWarning
                || (step % 5 == 0);
    }

    /** Fast UI automation path: skips heavy Step 1 / Step % 5 screenshots when rich Accessibility UI coordinates already exist. */
    public static boolean shouldCaptureFastUiScreenshot(
            int step,
            boolean hasA11y,
            int uiTreeLength,
            boolean lastFailed,
            boolean loopWarning,
            boolean isGamePkg
    ) {
        if (isGamePkg) {
            return true;
        }
        if (hasA11y && uiTreeLength >= 420 && !lastFailed && !loopWarning) {
            return false;
        }
        return shouldCaptureScreenshot(step, hasA11y, uiTreeLength, lastFailed, loopWarning);
    }

    /** Stops a micro-batch right after actions that navigate windows/lists so AI observes fresh UI. */
    public static boolean shouldObserveAfterAction(String action) {
        if (action == null) return true;
        switch (action.trim().toLowerCase(Locale.ROOT)) {
            case "open_app":
            case "open_browser":
            case "home":
            case "back":
            case "recents":
            case "notifications":
            case "quick_settings":
            case "scroll":
            case "swipe":
                return true;
            default:
                return false;
        }
    }

    /** Outcome from loop and failure monitoring after executing an observation/action cycle. */
    public static final class LoopCheck {
        public final boolean loopWarning;
        public final boolean shouldAbort;
        public final String warningHint;
        public final String abortReason;

        public LoopCheck(boolean loopWarning, boolean shouldAbort, String warningHint, String abortReason) {
            this.loopWarning = loopWarning;
            this.shouldAbort = shouldAbort;
            this.warningHint = warningHint;
            this.abortReason = abortReason;
        }
    }

    /** Tracks screen-state stagnation, 2-screen ping-pong oscillation, and consecutive failures. */
    public static final class ProgressTracker {
        private String prevScreenSig = "";
        private String lastScreenSig = "";
        private String prevPkg = "";
        private String lastPkg = "";
        private String lastActionSig = "";
        private int repeatedSameState = 0;
        private int oscillationCycles = 0;
        private int consecutiveFailures = 0;

        public LoopCheck record(String activePkg, String uiTree, String actionSig, boolean ok) {
            return record(activePkg, uiTree, actionSig, ok, -1);
        }

        public LoopCheck record(String activePkg, String uiTree, String actionSig, boolean ok, int frameDiffPct) {
            String normalizedPkg = activePkg == null ? "" : activePkg.trim();
            String normalizedTree = uiTree == null ? "" : uiTree.trim();
            String screenSig = normalizedPkg + "#" + normalizedTree.hashCode();
            String act = actionSig == null ? "" : actionSig;
            boolean emptyTree = normalizedTree.isEmpty();
            boolean stagnantTapOrWait = emptyTree && frameDiffPct >= 0 && frameDiffPct <= 2;

            if (screenSig.equals(lastScreenSig) && (act.equals(lastActionSig) || stagnantTapOrWait)) {
                repeatedSameState++;
                oscillationCycles = 0;
                lastActionSig = act;
            } else {
                repeatedSameState = 1;
                boolean sameStateOsc = !prevScreenSig.isEmpty()
                        && screenSig.equals(prevScreenSig)
                        && !screenSig.equals(lastScreenSig);
                boolean pkgOsc = !prevPkg.isEmpty()
                        && !normalizedPkg.isEmpty()
                        && normalizedPkg.equals(prevPkg)
                        && !normalizedPkg.equals(lastPkg);
                if (sameStateOsc || pkgOsc) {
                    oscillationCycles++;
                } else {
                    oscillationCycles = 0;
                }
                prevScreenSig = lastScreenSig;
                lastScreenSig = screenSig;
                prevPkg = lastPkg;
                lastPkg = normalizedPkg;
                lastActionSig = act;
            }

            consecutiveFailures = ok ? 0 : (consecutiveFailures + 1);

            int repeatWarnLimit = stagnantTapOrWait ? 3 : (emptyTree ? 5 : 3);
            int repeatAbortLimit = stagnantTapOrWait ? 6 : (emptyTree ? 9 : 6);

            if (repeatedSameState >= repeatAbortLimit || oscillationCycles >= 6 || consecutiveFailures >= 6) {
                String msg = consecutiveFailures >= 6
                        ? "Agen berhenti lebih awal karena 6 aksi berturut-turut gagal dieksekusi di layar saat ini."
                        : (oscillationCycles >= 6
                        ? "Agen berhenti lebih awal karena layar bolak-balik antar 2 halaman yang sama selama 6 siklus."
                        : "Agen berhenti lebih awal karena layar tidak berubah selama " + repeatAbortLimit + " siklus berturut-turut.");
                return new LoopCheck(true, true, "", msg);
            }

            if (oscillationCycles >= 3) {
                return new LoopCheck(
                        true,
                        false,
                        "[PERINGATAN LOOP OSILASI] Layar bolak-balik antar 2 halaman tanpa progres (" + oscillationCycles
                                + "x). Jangan klik elemen yang sama lagi — gunakan scroll down/up atau cari lewat tombol Search/Cari.",
                        ""
                );
            }

            if (repeatedSameState >= repeatWarnLimit) {
                String hint = stagnantTapOrWait
                        ? "[PERINGATAN LOOP] Layar tidak berubah (" + repeatedSameState
                                + "x) setelah mengetuk tanpa hasil! Jika masih di menu/lobby: cari tombol DEPLOY / MULAI di kanan bawah atau silang X di sudut. Jika sudah di dalam match 3D FPS: DILARANG pakai tap_xy — pakai move_aim, move_fire, atau curved_aim!"
                        : "[PERINGATAN LOOP] Aksi sama mengulang " + repeatedSameState
                                + "x tanpa perubahan layar. Ubah pendekatan: pakai scroll, drag/joystick, back, tap_xy, atau open_app.";
                return new LoopCheck(
                        true,
                        false,
                        hint,
                        ""
                );
            }

            return new LoopCheck(false, false, "", "");
        }
    }
}
