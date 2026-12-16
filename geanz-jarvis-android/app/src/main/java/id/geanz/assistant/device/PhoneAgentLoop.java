package id.geanz.assistant.device;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.util.DisplayMetrics;
import android.view.Display;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import id.geanz.assistant.core.AgentLoopEngine;
import id.geanz.assistant.core.AgentSkillMemory;
import id.geanz.assistant.core.GameVisionAnalyzer;
import id.geanz.assistant.core.LlmClient;
import id.geanz.assistant.core.LlmProtocol;
import id.geanz.assistant.core.ShizukuUiTree;
import id.geanz.assistant.data.MemoryDb;
import id.geanz.assistant.shizuku.ShizukuBridge;

/**
 * Multi-step Autonomous Phone UI Agent (Observe -> Think -> Act -> Verify)
 * supporting up to 100+ steps, micro-batched actions, loop recovery, and Accessibility + Shizuku dual UI Tree/execution.
 */
public final class PhoneAgentLoop {

    public interface StepCallback {
        void onStep(String message);
    }

    private PhoneAgentLoop() {}

    public static String runTask(
            String goal,
            Context context,
            DeviceActions deviceActions,
            LlmClient llmClient,
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            StepCallback callback,
            AtomicBoolean cancelled
    ) {
        return runTask(
                goal, context, deviceActions, llmClient,
                geminiKey, openaiKey, openaiBaseUrl, openaiModel,
                AgentLoopEngine.DEFAULT_MAX_STEPS, callback, cancelled
        );
    }

    public static String runTask(
            String goal,
            Context context,
            DeviceActions deviceActions,
            LlmClient llmClient,
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            int requestedMaxSteps,
            StepCallback callback,
            AtomicBoolean cancelled
    ) {
        return runTask(
                goal, context, deviceActions, llmClient,
                geminiKey, openaiKey, openaiBaseUrl, openaiModel,
                requestedMaxSteps, null, callback, cancelled
        );
    }

    public static String runTask(
            String goal,
            Context context,
            DeviceActions deviceActions,
            LlmClient llmClient,
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            int requestedMaxSteps,
            MemoryDb memoryDb,
            StepCallback callback,
            AtomicBoolean cancelled
    ) {
        GeanzAccessibilityService a11y = GeanzAccessibilityService.getInstance();
        ShizukuBridge shizuku = deviceActions.getShizukuBridge();
        boolean hasA11y = a11y != null;
        boolean hasShizuku = shizuku != null && shizuku.hasPermission();

        if (!hasA11y && !hasShizuku) {
            return "Untuk mengendalikan UI lintas aplikasi secara otomatis, aktifkan **Pilot Kontrol Layar (Aksesibilitas)** atau **Shizuku** di tab **Setelan → Kontrol Penuh**.";
        }

        List<String> history = new ArrayList<>();
        final int maxSteps = AgentLoopEngine.clampMaxSteps(requestedMaxSteps);
        AgentLoopEngine.ProgressTracker tracker = new AgentLoopEngine.ProgressTracker();
        AgentLoopEngine.LoopCheck loopCheck = new AgentLoopEngine.LoopCheck(false, false, "", "");
        boolean lastFailed = false;
        boolean gateRejectedOnce = false;
        int executedSteps = 0;
        int emptyTreeStreak = 0;
        int blackFrameStreak = 0;
        int localAutopilotStreak = 0;
        boolean inCombatFlow = false;
        String lastTreePkg = "";
        int[] prevSmallGrid = null;
        long prevDHash = 0L;
        int mobaLocalStreak = 0;
        deviceActions.setFastAgentAnimations(true);
        final ExecutorService visionExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "geanz-vision-thinker");
            t.setDaemon(true);
            return t;
        });

        try {
            while (executedSteps < maxSteps) {
                if (cancelled != null && cancelled.get()) {
                    return "Agen kontrol layar dihentikan oleh pengguna di langkah " + executedSteps + ".";
                }

                GeanzAccessibilityService liveA11y = GeanzAccessibilityService.getInstance();
                hasA11y = liveA11y != null;
                hasShizuku = shizuku != null && shizuku.hasPermission();

                int[] liveSz = resolveLiveDisplaySize(context, liveA11y);
                int screenW = liveSz[0];
                int screenH = liveSz[1];

                String curPkg = hasA11y ? liveA11y.getActivePackage() : "";
                if (curPkg.isEmpty() && hasShizuku) {
                    curPkg = deviceActions.getTopPackageViaShizuku();
                }
                boolean knownGamePkg = isGameCanvasPackage(curPkg);
                boolean isMobaPkg = isMobaPackage(curPkg);
                boolean allowPeriodicReprobe = (executedSteps == 0) || (executedSteps % 4 == 0);
                boolean skipRepeatedEmpty = !allowPeriodicReprobe && ((knownGamePkg && emptyTreeStreak >= 2)
                        || (!curPkg.isEmpty() && curPkg.equals(lastTreePkg) && emptyTreeStreak >= 2));

                if (isMobaPkg && mobaLocalStreak < 12) {
                    MediaProjectionCapturer.GridCapture mobaGrid = deviceActions.captureLocalGameGrid(160, 90);
                    if (mobaGrid != null) {
                        if (mobaGrid.displayW > 0 && mobaGrid.displayH > 0) {
                            screenW = mobaGrid.displayW;
                            screenH = mobaGrid.displayH;
                        }
                        GameVisionAnalyzer.MobaInsight moba = GameVisionAnalyzer.analyzeMobaArgbGrid(
                                mobaGrid.pixels, mobaGrid.width, mobaGrid.height);
                        int mobaDiff = prevDHash != 0L
                                ? GameVisionAnalyzer.dHashDiffPct(prevDHash, moba.dHash)
                                : -1;
                        prevDHash = moba.dHash;
                        List<AgentSkillMemory.HudTarget> mobaHud = memoryDb != null
                                ? memoryDb.getHudProfile(curPkg)
                                : Collections.emptyList();

                        if (moba.phase == GameVisionAnalyzer.MOBA_PHASE_LOADING) {
                            mobaLocalStreak++;
                            if (callback != null) {
                                callback.onStep("Pilot MLBB (" + (executedSteps + 1) + "/" + maxSteps + "): Menunggu loading match...");
                            }
                            if (!sleepInterruptible(420L, cancelled)) {
                                return "Agen kontrol layar dihentikan oleh pengguna di langkah " + executedSteps + ".";
                            }
                            continue;
                        }
                        if (moba.phase == GameVisionAnalyzer.MOBA_PHASE_MATCH_FOUND
                                || moba.phase == GameVisionAnalyzer.MOBA_PHASE_LOBBY) {
                            mobaLocalStreak++;
                            executedSteps++;
                            inCombatFlow = false;
                            int[] pt = AgentLoopEngine.resolveNormalizedPoint(moba.actionRx, moba.actionRy, screenW, screenH);
                            boolean ok = tapWithFallback(pt[0], pt[1], liveA11y, shizuku, hasShizuku);
                            String tag = moba.phase == GameVisionAnalyzer.MOBA_PHASE_MATCH_FOUND ? "accept_match" : "tap_lobby_start";
                            if (callback != null) {
                                callback.onStep("Pilot MLBB (" + executedSteps + "/" + maxSteps + "): "
                                        + (moba.phase == GameVisionAnalyzer.MOBA_PHASE_MATCH_FOUND ? "Menekan MASUK match!" : "Menekan MULAI di lobby!"));
                            }
                            history.add("Step " + executedSteps + ": mlbb_" + tag + "(" + moba.actionRx + "," + moba.actionRy + ") -> " + (ok ? "OK" : "GAGAL"));
                            loopCheck = tracker.record(curPkg, "", "mlbb_" + tag, ok, mobaDiff);
                            if (loopCheck.shouldAbort) break;
                            if (!sleepInterruptible(320L, cancelled)) {
                                return "Agen kontrol layar dihentikan oleh pengguna di langkah " + executedSteps + ".";
                            }
                            continue;
                        }
                        if (moba.phase == GameVisionAnalyzer.MOBA_PHASE_IN_MATCH) {
                            mobaLocalStreak++;
                            executedSteps++;
                            inCombatFlow = true;
                            if (callback != null) {
                                callback.onStep("Pilot MLBB Pro (" + executedSteps + "/" + maxSteps + "): "
                                        + (moba.hasEnemyTarget ? "Kombat target + skill combo..." : "Push lane & serang..."));
                            }
                            String combatLog = executeLocalMobaCombatTick(
                                    moba, screenW, screenH, curPkg, mobaHud, liveA11y, shizuku, hasShizuku
                            );
                            history.add("Step " + executedSteps + ": mlbb_tick -> " + combatLog);
                            loopCheck = tracker.record(curPkg, "", "mlbb_combat", !combatLog.contains("no_input"), mobaDiff);
                            if (!sleepInterruptible(105L, cancelled)) {
                                return "Agen kontrol layar dihentikan oleh pengguna di langkah " + executedSteps + ".";
                            }
                            continue;
                        }
                    }
                }
                mobaLocalStreak = 0;

                String uiTree = (hasA11y && !skipRepeatedEmpty) ? liveA11y.dumpUiTreeCompact(4400) : "";
                List<ShizukuUiTree.UiNode> shizukuNodes = Collections.emptyList();

                // Only invoke uiautomator dump over Shizuku when AccessibilityService is completely inactive
                boolean a11yEnabledInSys = hasA11y || GeanzAccessibilityService.isActive(context);
                if (!a11yEnabledInSys && !knownGamePkg && !skipRepeatedEmpty && (uiTree.length() < 120) && hasShizuku) {
                    ShizukuUiTree.DumpResult shDump = deviceActions.dumpShizukuUiTree(4800);
                    if (!shDump.compactTree.isEmpty()) {
                        uiTree = shDump.compactTree;
                        if (curPkg.isEmpty()) {
                            curPkg = shDump.activePackage;
                            knownGamePkg = isGameCanvasPackage(curPkg);
                        }
                        shizukuNodes = shDump.nodes;
                    }
                }
                if (uiTree.isEmpty()) {
                    if (curPkg.equals(lastTreePkg)) {
                        emptyTreeStreak++;
                    } else {
                        emptyTreeStreak = knownGamePkg ? 2 : 1;
                        lastTreePkg = curPkg;
                    }
                } else {
                    emptyTreeStreak = 0;
                    lastTreePkg = curPkg;
                }

                int nextStepNum = executedSteps + 1;
                boolean hasUiObservation = (hasA11y && !uiTree.isEmpty()) || !shizukuNodes.isEmpty();

                boolean captureNow = AgentLoopEngine.shouldCaptureFastUiScreenshot(
                        nextStepNum, hasUiObservation, uiTree.length(), lastFailed, loopCheck.loopWarning, knownGamePkg
                );
                boolean drawCoordGrid = uiTree.isEmpty() || knownGamePkg || loopCheck.loopWarning;
                DeviceActions.VisionFrame vFrame = captureNow
                        ? deviceActions.captureVisionFrame(knownGamePkg ? 720 : 560, knownGamePkg ? 60 : 55, drawCoordGrid, knownGamePkg || uiTree.isEmpty())
                        : new DeviceActions.VisionFrame("", null, 0, 0, 0L);
                String screenB64 = vFrame.base64;
                if (vFrame.width > 0 && vFrame.height > 0 && ((vFrame.width > vFrame.height) != (screenW > screenH))) {
                    int tmpDim = screenW;
                    screenW = screenH;
                    screenH = tmpDim;
                }

                GameVisionAnalyzer.FrameInsight gameInsight = vFrame.insight;
                int frameDiffPct = -1;
                if (vFrame.dHash != 0L && prevDHash != 0L) {
                    frameDiffPct = GameVisionAnalyzer.dHashDiffPct(prevDHash, vFrame.dHash);
                    prevDHash = vFrame.dHash;
                } else {
                    if (vFrame.dHash != 0L) prevDHash = vFrame.dHash;
                    if (gameInsight != null && gameInsight.smallLumaGrid != null) {
                        frameDiffPct = GameVisionAnalyzer.computeSmallGridDiffPct(prevSmallGrid, gameInsight.smallLumaGrid);
                        prevSmallGrid = gameInsight.smallLumaGrid;
                    }
                }

                // Guard against black OpenGL splash screens (e.g. cold game load) so we don't burn LLM vision steps
                boolean darkLoading = (gameInsight != null && gameInsight.darkSplash)
                        || (uiTree.isEmpty() && !screenB64.isEmpty() && deviceActions.isBase64FrameMostlyDark(screenB64));
                if (uiTree.isEmpty() && !screenB64.isEmpty() && blackFrameStreak < 3 && darkLoading) {
                    blackFrameStreak++;
                    if (callback != null) {
                        callback.onStep("Agen HP (" + nextStepNum + "/" + maxSteps + "): Menunggu game/layar selesai memuat...");
                    }
                    if (!sleepInterruptible(2200L, cancelled)) {
                        return "Agen kontrol layar dihentikan oleh pengguna di langkah " + executedSteps + ".";
                    }
                    DeviceActions.VisionFrame retryVf = deviceActions.captureVisionFrame(
                            knownGamePkg ? 1024 : 1080, knownGamePkg ? 68 : 74, drawCoordGrid, knownGamePkg || uiTree.isEmpty());
                    if (!retryVf.base64.isEmpty()) {
                        vFrame = retryVf;
                        screenB64 = retryVf.base64;
                        if (knownGamePkg && retryVf.insight != null) {
                            gameInsight = retryVf.insight;
                            if (gameInsight.smallLumaGrid != null) {
                                frameDiffPct = GameVisionAnalyzer.computeSmallGridDiffPct(prevSmallGrid, gameInsight.smallLumaGrid);
                                prevSmallGrid = gameInsight.smallLumaGrid;
                            }
                        }
                    }
                } else {
                    blackFrameStreak = 0;
                }

                List<AgentSkillMemory.HudTarget> learnedHud = memoryDb != null
                        ? memoryDb.getHudProfile(curPkg)
                        : Collections.emptyList();
                List<AgentSkillMemory.LessonEntry> learnedLessons = memoryDb != null
                        ? memoryDb.listLessonsForContext(goal, curPkg, 5)
                        : Collections.emptyList();
                String learnedGuidance = AgentSkillMemory.buildPromptGuidance(goal, curPkg, learnedLessons, learnedHud);
                if (gameInsight != null) {
                    String radarHint = gameInsight.toPromptHint();
                    if (!radarHint.isEmpty()) {
                        learnedGuidance = learnedGuidance.isEmpty() ? radarHint : (learnedGuidance + "\n" + radarHint);
                    }
                }

                if (callback != null) {
                    callback.onStep("Agen HP (" + nextStepNum + "/" + maxSteps + "): Membaca layar " + (curPkg.isEmpty() ? "" : curPkg) + "...");
                }

                boolean active3dCombat = knownGamePkg
                        && !darkLoading
                        && (gameInsight == null || !gameInsight.hasDeployButton)
                        && (inCombatFlow || (gameInsight != null && gameInsight.looksLike3dFps));

                final String fPkg = curPkg;
                final String fTree = uiTree;
                final String fLoopHint = loopCheck.warningHint;
                final String fLearned = learnedGuidance;
                final String fScreen = screenB64;
                final int fNextStep = nextStepNum;
                final int fScreenW = screenW;
                final int fScreenH = screenH;
                Future<String> planFuture = visionExecutor.submit(() -> llmClient.planUiAgentStep(
                        geminiKey, openaiKey, openaiBaseUrl, openaiModel,
                        goal, fNextStep, maxSteps, fScreenW, fScreenH,
                        fPkg, fTree, new ArrayList<>(history), fLoopHint, fLearned, fScreen
                ));

                int asyncTicks = 0;
                GameVisionAnalyzer.FrameInsight liveInsight = gameInsight;
                boolean ranCombatManeuver = false;
                while (!planFuture.isDone()) {
                    if (cancelled != null && cancelled.get()) {
                        planFuture.cancel(true);
                        return "Agen kontrol layar dihentikan oleh pengguna di langkah " + executedSteps + ".";
                    }
                    if (active3dCombat && asyncTicks < 1 && (liveInsight == null || !liveInsight.hasDeployButton)) {
                        asyncTicks++;
                        if (callback != null) {
                            callback.onStep("Pilot Pro 2-Jari (" + nextStepNum + "/" + maxSteps + "): Manuver aktif sambil analisis...");
                        }
                        executeLocalCombatReflex(
                                liveInsight, screenW, screenH, curPkg, learnedHud, liveA11y, shizuku, hasShizuku
                        );
                        ranCombatManeuver = true;
                        continue;
                    }
                    try {
                        planFuture.get(150L, TimeUnit.MILLISECONDS);
                    } catch (java.util.concurrent.TimeoutException ignored) {
                    } catch (Throwable err) {
                        break;
                    }
                }

                String rawDecision;
                try {
                    rawDecision = planFuture.get();
                } catch (Throwable err) {
                    rawDecision = "{\"action\":\"fail\",\"reason\":\"" + LlmProtocol.escapeJson(String.valueOf(err.getMessage())) + "\"}";
                }
                AgentLoopEngine.AgentDecision decision = AgentLoopEngine.parseDecision(rawDecision);
                boolean explicitFail = decision.valid && decision.actions.size() == 1
                        && "fail".equals(decision.actions.get(0).action);
                String failErrText = !decision.valid
                        ? decision.errorMessage
                        : (explicitFail ? decision.actions.get(0).reason : "");
                if (!decision.valid || explicitFail) {
                    String lowErr = failErrText == null ? "" : failErrText.toLowerCase(Locale.ROOT);
                    boolean rateLimited = lowErr.contains("429") || lowErr.contains("rate limit") || lowErr.contains("rate-limit");
                    boolean canCombatAutopilot = knownGamePkg
                            && (inCombatFlow || GameVisionAnalyzer.isGameCombatCommand(goal)
                            || (gameInsight != null && gameInsight.looksLike3dFps));
                    if ((rateLimited || !decision.valid) && !explicitFail && canCombatAutopilot && localAutopilotStreak < 6) {
                        localAutopilotStreak++;
                        executedSteps++;
                        if (callback != null) {
                            callback.onStep("Pilot Pro Game (" + executedSteps + "/" + maxSteps + "): Radar Lokal aktif...");
                        }
                        String reflexLog = executeLocalCombatReflex(
                                liveInsight != null ? liveInsight : gameInsight,
                                screenW, screenH, curPkg, learnedHud, liveA11y, shizuku, hasShizuku
                        );
                        history.add("Step " + executedSteps + ": local_combat_reflex -> " + reflexLog);
                        if (!sleepInterruptible(160L, cancelled)) {
                            return "Agen kontrol layar dihentikan oleh pengguna di langkah " + executedSteps + ".";
                        }
                        continue;
                    }
                    if (!decision.valid) {
                        return failErrText;
                    }
                }
                localAutopilotStreak = 0;

                // Keep relative/HUD-anchored combat actions cleanly; only skip stray static menu taps if maneuver moved view.
                if (ranCombatManeuver && decision.actions != null && decision.actions.size() == 1) {
                    AgentLoopEngine.AgentAction onlyAct = decision.actions.get(0);
                    if ("wait".equals(onlyAct.action)) {
                        history.add("maneuver(active_reflex_replaced_wait)");
                        continue;
                    }
                }

                boolean prevStepFailed = lastFailed;
                lastFailed = false;
                StringBuilder batchSig = new StringBuilder();
                boolean cycleOk = true;
                int executedInBatch = 0;

                for (AgentLoopEngine.AgentAction act : decision.actions) {
                    if (cancelled != null && cancelled.get()) {
                        return "Agen kontrol layar dihentikan oleh pengguna di langkah " + executedSteps + ".";
                    }
                    if ("done".equals(act.action)) {
                        if (executedInBatch > 0) break;
                        String summary = act.reason.isEmpty() ? "Selesai menjalankan perintah pada HP." : act.reason;
                        if (AgentLoopEngine.shouldRejectPrematureDone(prevStepFailed, gateRejectedOnce, executedSteps, maxSteps, summary, goal, history)) {
                            gateRejectedOnce = true;
                            lastFailed = true;
                            history.add("Step " + executedSteps + ": verify_gate -> GAGAL (Verification Gate menolak 'done' karena aksi sebelumnya gagal; verifikasi ulang layar atau laporkan kendala secara jujur)");
                            if (callback != null) {
                                callback.onStep("Verification Gate: memverifikasi ulang setelah aksi gagal...");
                            }
                            break;
                        }
                        if (executedSteps >= 2 && memoryDb != null) {
                            distillSuccessAsync(memoryDb, llmClient, geminiKey, openaiKey, openaiBaseUrl, openaiModel, goal, curPkg, history, summary);
                        }
                        return executedSteps > 0 ? summary + " (" + executedSteps + " langkah)" : summary;
                    }
                    if ("fail".equals(act.action)) {
                        String reasonTxt = act.reason.isEmpty() ? "elemen tidak ditemukan." : act.reason;
                        String failMsg = "Tidak dapat menyelesaikan: " + reasonTxt;
                        String lowFail = reasonTxt.toLowerCase(Locale.ROOT);
                        boolean transientErr = lowFail.contains("429") || lowFail.contains("rate limit") || lowFail.contains("rate-limit");
                        if (memoryDb != null && executedSteps >= 2 && !act.reason.isEmpty() && !transientErr) {
                            recordFailureLessonAsync(memoryDb, llmClient, geminiKey, openaiKey, openaiBaseUrl, openaiModel, goal, curPkg, history, failMsg, deviceActions.buildStatusSummary());
                        }
                        return failMsg;
                    }
                    if (executedSteps >= maxSteps) break;

                    executedSteps++;
                    executedInBatch++;
                    if (callback != null) {
                        callback.onStep("Agen HP (" + executedSteps + "/" + maxSteps + "): "
                                + (act.reason.isEmpty() ? act.action + " " + act.target : act.reason));
                    }

                    liveA11y = GeanzAccessibilityService.getInstance();
                    boolean allowViewportIntercept = active3dCombat
                            || (knownGamePkg && (inCombatFlow || (gameInsight != null && gameInsight.looksLike3dFps)));
                    boolean ok = executeUiAction(act, screenW, screenH, curPkg, learnedHud, memoryDb, allowViewportIntercept, liveA11y, shizukuNodes, deviceActions, shizuku, hasShizuku);
                    if (ok && knownGamePkg && ("joystick".equals(act.action) || "move_aim".equals(act.action)
                            || "move_fire".equals(act.action) || "strafe_fire".equals(act.action)
                            || "hold".equals(act.action) || "curved_aim".equals(act.action) || "burst".equals(act.action))) {
                        inCombatFlow = true;
                    } else if ("open_app".equals(act.action) || "home".equals(act.action)) {
                        inCombatFlow = false;
                    }
                    history.add("Step " + executedSteps + ": " + act.action + "(" + act.target
                            + (act.text.isEmpty() ? "" : ", '" + act.text + "'") + ") -> " + (ok ? "OK" : "GAGAL"));
                    batchSig.append(knownGamePkg && uiTree.isEmpty() ? act.loopBucketSignature() : act.signature()).append(";");

                    if (!ok) {
                        lastFailed = true;
                        cycleOk = false;
                    }

                    boolean moreInBatch = executedInBatch < decision.actions.size()
                            && ok
                            && !AgentLoopEngine.shouldObserveAfterAction(act.action);
                    long pauseMs = computePauseMs(act, moreInBatch, knownGamePkg);
                    if (!sleepInterruptible(pauseMs, cancelled)) {
                        return "Agen kontrol layar dihentikan oleh pengguna di langkah " + executedSteps + ".";
                    }
                    if (!ok || AgentLoopEngine.shouldObserveAfterAction(act.action)) break;
                }

                loopCheck = tracker.record(curPkg, uiTree, batchSig.toString(), cycleOk, frameDiffPct);
                if (frameDiffPct >= 15) {
                    emptyTreeStreak = 0;
                }
                if (loopCheck.shouldAbort) {
                    if (memoryDb != null) {
                        if (learnedLessons != null && !learnedLessons.isEmpty()) {
                            for (AgentSkillMemory.LessonEntry used : learnedLessons) {
                                if (curPkg.equals(used.appPkg)) {
                                    memoryDb.demoteLesson(used.id);
                                    break;
                                }
                            }
                        }
                        recordFailureLessonAsync(memoryDb, llmClient, geminiKey, openaiKey, openaiBaseUrl, openaiModel,
                                goal, curPkg, history, loopCheck.abortReason, deviceActions.buildStatusSummary());
                    }
                    return loopCheck.abortReason + " (" + executedSteps + " langkah dijalankan; terakhir: "
                            + (history.isEmpty() ? "-" : history.get(history.size() - 1)) + ")";
                }
            }

            String exhaustedMsg = "Batas " + maxSteps + " langkah tercapai. Terakhir dilakukan: "
                    + (history.isEmpty() ? "-" : history.get(history.size() - 1));
            if (memoryDb != null) {
                recordFailureLessonAsync(memoryDb, llmClient, geminiKey, openaiKey, openaiBaseUrl, openaiModel,
                        goal, lastTreePkg, history, exhaustedMsg, deviceActions.buildStatusSummary());
            }
            return exhaustedMsg;
        } finally {
            deviceActions.setFastAgentAnimations(false);
            visionExecutor.shutdownNow();
        }
    }

    private static long computePauseMs(AgentLoopEngine.AgentAction act, boolean moreInBatch, boolean isGamePkg) {
        String action = act == null ? "" : act.action;
        if (moreInBatch && isGamePkg) {
            return 35L;
        }
        switch (action) {
            case "open_app": return 850L;
            case "open_browser": return 950L;
            case "wait":
                return (act != null && act.durationMs > 0)
                        ? Math.max(200L, Math.min(3500L, act.durationMs))
                        : 750L;
            case "type_and_send": return 260L;
            case "scroll":
            case "swipe": return isGamePkg ? 80L : 200L;
            case "drag":
            case "joystick":
            case "move_aim":
            case "move_fire":
            case "strafe_fire":
            case "curved_aim":
            case "hold":
            case "multi_tap":
            case "burst":
            case "tap_xy":
            case "double_tap": return isGamePkg ? 35L : 120L;
            default: return isGamePkg ? 90L : 180L;
        }
    }

    private static int[] resolveLiveDisplaySize(Context context, GeanzAccessibilityService a11y) {
        if (a11y != null) {
            return a11y.getLiveDisplaySize();
        }
        try {
            DisplayManager dmSvc = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            Display disp = dmSvc != null ? dmSvc.getDisplay(Display.DEFAULT_DISPLAY) : null;
            if (disp != null) {
                DisplayMetrics realDm = new DisplayMetrics();
                disp.getRealMetrics(realDm);
                if (realDm.widthPixels > 0 && realDm.heightPixels > 0) {
                    return new int[]{realDm.widthPixels, realDm.heightPixels};
                }
            }
        } catch (Throwable ignored) {
        }
        DisplayMetrics dm = context.getResources().getDisplayMetrics();
        return new int[]{Math.max(480, dm.widthPixels), Math.max(480, dm.heightPixels)};
    }

    public static boolean isMobaPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String low = pkg.toLowerCase(Locale.ROOT);
        return low.contains("mobile.legends") || low.contains("mlbb")
                || low.contains("tmgp.sgame") || low.contains("garena.game.kgid")
                || low.contains("wildrift");
    }

    public static boolean isGameCanvasPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String low = pkg.toLowerCase(Locale.ROOT);
        return isMobaPackage(low) || low.contains("game") || low.contains("garena") || low.contains("tencent")
                || low.contains("freefire") || low.contains("mihoyo") || low.contains("hoyoverse")
                || low.contains("proximabeta") || low.contains("pubg");
    }

    private static boolean sleepInterruptible(long totalMs, AtomicBoolean cancelled) {
        long deadline = System.currentTimeMillis() + totalMs;
        while (System.currentTimeMillis() < deadline) {
            if (cancelled != null && cancelled.get()) return false;
            try {
                Thread.sleep(Math.min(150L, Math.max(20L, deadline - System.currentTimeMillis())));
            } catch (InterruptedException ignored) {
                return false;
            }
        }
        return cancelled == null || !cancelled.get();
    }

    private static boolean executeUiAction(
            AgentLoopEngine.AgentAction act,
            int screenW,
            int screenH,
            String curPkg,
            List<AgentSkillMemory.HudTarget> learnedHud,
            MemoryDb memoryDb,
            boolean inActive3dFps,
            GeanzAccessibilityService a11y,
            List<ShizukuUiTree.UiNode> shizukuNodes,
            DeviceActions deviceActions,
            ShizukuBridge shizuku,
            boolean hasShizuku
    ) {
        int[] pt = AgentLoopEngine.resolvePrimaryPoint(act, screenW, screenH);
        int px = pt[0];
        int py = pt[1];
        boolean isGame = isGameCanvasPackage(curPkg);
        switch (act.action) {
            case "open_app": {
                String res = deviceActions.openApp(act.target.isEmpty() ? act.text : act.target);
                return res.startsWith("Membuka");
            }
            case "open_browser": {
                String res = deviceActions.openInBrowser(act.text.isEmpty() ? act.target : act.text);
                return res.startsWith("Membuka");
            }
            case "device_mode": {
                String res = deviceActions.applyPerformanceMode(act.target.isEmpty() ? act.text : act.target);
                return res.startsWith("Mode ");
            }
            case "tap_text": {
                if (a11y != null && a11y.clickByTextOrDesc(act.target)) return true;
                int[] shPt = ShizukuUiTree.findCenterByTextOrDesc(shizukuNodes, act.target);
                if (shPt != null && tapWithFallback(shPt[0], shPt[1], a11y, shizuku, hasShizuku)) return true;
                if (px > 0 && py > 0) return tapWithFallback(px, py, a11y, shizuku, hasShizuku);
                return false;
            }
            case "tap_xy": {
                int tapRx = act.rx >= 0 ? act.rx : (px >= 0 ? Math.round((px * 1000f) / Math.max(1, screenW)) : -1);
                int tapRy = act.ry >= 0 ? act.ry : (py >= 0 ? Math.round((py * 1000f) / Math.max(1, screenH)) : -1);
                if (isGame && inActive3dFps && GameVisionAnalyzer.isCenterViewportTap(tapRx, tapRy)) {
                    // Translate mis-issued center-screen FPS taps into real aim toward target + simultaneous combat fire
                    int[] joy = findHudPixels(curPkg, learnedHud, "joystick", screenW, screenH, Math.round(screenW * 0.19f), Math.round(screenH * 0.74f));
                    int[] fire = findHudPixels(curPkg, learnedHud, "fire", screenW, screenH, Math.round(screenW * 0.83f), Math.round(screenH * 0.69f));
                    int camX = Math.round(screenW * 0.62f);
                    int camY = Math.round(screenH * 0.48f);
                    int dx = Math.round(((tapRx - 500) / 1000f) * screenW * 0.55f);
                    int dy = Math.round(((tapRy - 480) / 1000f) * screenH * 0.45f);
                    int aimX2 = Math.max(40, Math.min(screenW - 40, camX + dx));
                    int aimY2 = Math.max(40, Math.min(screenH - 40, camY + dy));
                    aimSwipeGame(camX, camY, aimX2, aimY2, 170, a11y, shizuku, hasShizuku);
                    return dualTouchGame(
                            joy[0], joy[1], Math.max(10, joy[0] - Math.round(screenW * 0.06f)), joy[1], 580,
                            fire[0], fire[1], fire[0], fire[1], 2, 20, a11y, shizuku, hasShizuku
                    );
                }
                return tapWithFallback(px, py, a11y, shizuku, hasShizuku);
            }
            case "multi_tap":
            case "burst": {
                if (px < 0 || py < 0) return false;
                int count = act.repeat > 1 ? act.repeat : ("burst".equals(act.action) ? 5 : 2);
                int gap = act.durationMs > 0 ? Math.max(30, Math.min(300, act.durationMs)) : 55;
                if (isGame && "burst".equals(act.action)) {
                    int holdMs = Math.max(200, Math.min(850, count * 70));
                    if (hasShizuku && shizuku != null && shizuku.injectDualTouch(px, py, px, py, holdMs, -1, -1, -1, -1, 0, holdMs - 40)) {
                        return true;
                    }
                    if (a11y != null && a11y.holdAt(px, py, holdMs)) return true;
                    return hasShizuku && shizuku != null
                            && shizuku.exec("input swipe " + px + " " + py + " " + px + " " + py + " " + holdMs, 5).ok;
                }
                if (a11y != null && a11y.multiTap(px, py, count, gap)) return true;
                if (hasShizuku && shizuku != null) {
                    StringBuilder cmd = new StringBuilder();
                    for (int i = 0; i < count; i++) {
                        if (i > 0) cmd.append("; ");
                        cmd.append("input tap ").append(px).append(' ').append(py);
                    }
                    return shizuku.exec(cmd.toString(), 6).ok;
                }
                return false;
            }
            case "double_tap":
                if (!tapWithFallback(px, py, a11y, shizuku, hasShizuku)) return false;
                try { Thread.sleep(85L); } catch (InterruptedException ignored) {}
                return tapWithFallback(px, py, a11y, shizuku, hasShizuku);
            case "long_press":
            case "hold": {
                if (px < 0 || py < 0) return false;
                int holdDur = act.durationMs > 0
                        ? Math.max(150, Math.min(5000, act.durationMs))
                        : ("hold".equals(act.action) ? 1000 : 720);
                if (isGame && hasShizuku && shizuku != null && shizuku.injectDualTouch(px, py, px, py, Math.min(1900, holdDur), -1, -1, -1, -1, 0, Math.min(1800, holdDur - 40))) {
                    return true;
                }
                if (a11y != null && a11y.holdAt(px, py, holdDur)) return true;
                if (hasShizuku && shizuku != null) {
                    return shizuku.exec("input swipe " + px + " " + py + " " + px + " " + py + " " + holdDur, Math.max(5, (holdDur / 1000) + 4)).ok;
                }
                return false;
            }
            case "type":
                return performType(act, px, py, a11y, shizukuNodes, deviceActions, shizuku, hasShizuku);
            case "type_and_send": {
                if (!performType(act, px, py, a11y, shizukuNodes, deviceActions, shizuku, hasShizuku)) return false;
                try { Thread.sleep(240L); } catch (InterruptedException ignored) {}
                return performEnterOrSend(a11y, shizukuNodes, shizuku, hasShizuku);
            }
            case "enter":
                return performEnterOrSend(a11y, shizukuNodes, shizuku, hasShizuku);
            case "scroll": {
                String dir = act.target.isEmpty() ? "down" : act.target.toLowerCase(Locale.ROOT);
                if (a11y != null) return a11y.scroll(dir);
                if (hasShizuku && shizuku != null) {
                    int cx = screenW / 2;
                    int y1 = "up".equals(dir) ? Math.round(screenH * 0.28f) : Math.round(screenH * 0.76f);
                    int y2 = "up".equals(dir) ? Math.round(screenH * 0.78f) : Math.round(screenH * 0.26f);
                    return shizuku.exec("input swipe " + cx + " " + y1 + " " + cx + " " + y2 + " 320", 5).ok;
                }
                return false;
            }
            case "swipe": {
                int[] end = AgentLoopEngine.resolveEndPoint(act, screenW, screenH);
                int ex = end[0];
                int ey = end[1];
                if (px < 0 || py < 0 || ex < 0 || ey < 0) return false;
                int dur = act.durationMs > 0 ? Math.max(60, Math.min(3500, act.durationMs)) : 280;
                if (isGame && hasShizuku && shizuku != null && shizuku.injectDualTouch(px, py, ex, ey, Math.min(1800, dur), -1, -1, -1, -1, 0, 0)) {
                    return true;
                }
                if (a11y != null && a11y.swipe(px, py, ex, ey, dur)) return true;
                return hasShizuku && shizuku != null
                        && shizuku.exec("input swipe " + px + " " + py + " " + ex + " " + ey + " " + dur, Math.max(5, (dur / 1000) + 4)).ok;
            }
            case "drag":
            case "joystick": {
                int[] end = AgentLoopEngine.resolveEndPoint(act, screenW, screenH);
                boolean isJoystick = "joystick".equals(act.action);
                if (isJoystick && (px <= 0 || py <= 0)) {
                    int[] joy = findHudPixels(curPkg, learnedHud, "joystick", screenW, screenH,
                            Math.round(screenW * 0.190f), Math.round(screenH * 0.740f));
                    px = joy[0];
                    py = joy[1];
                }
                int ex = end[0] > 0 ? end[0] : px;
                int ey = end[1] > 0 ? end[1] : Math.max(10, Math.round(screenH * 0.465f));
                if (px <= 0 || py <= 0 || (!isJoystick && end[0] <= 0 && end[1] <= 0)) return false;
                int totalDur = act.durationMs > 0
                        ? Math.max(200, Math.min(4500, act.durationMs))
                        : (isJoystick ? 1100 : 480);
                int moveMs = isJoystick ? Math.min(160, totalDur / 4) : totalDur;
                int holdMs = isJoystick ? Math.max(120, totalDur - moveMs) : 0;
                if (isGame && hasShizuku && shizuku != null && shizuku.injectDualTouch(px, py, ex, ey, Math.min(1900, totalDur), -1, -1, -1, -1, 0, isJoystick ? Math.min(1800, holdMs) : 0)) {
                    return true;
                }
                if (a11y != null && a11y.smoothDragAndHold(px, py, ex, ey, moveMs, holdMs)) return true;
                return shizukuSmoothDrag(shizuku, hasShizuku, px, py, ex, ey, moveMs, holdMs);
            }
            case "curved_aim": {
                int[] end = AgentLoopEngine.resolveEndPoint(act, screenW, screenH);
                if (px <= 0 || py <= 0) {
                    px = Math.round(screenW * 0.62f);
                    py = Math.round(screenH * 0.48f);
                }
                int ex = end[0] > 0 ? end[0] : Math.min(screenW - 40, px + Math.round(screenW * 0.12f));
                int ey = end[1] > 0 ? end[1] : py;
                int dur = act.durationMs > 0 ? Math.max(80, Math.min(2500, act.durationMs)) : 320;
                return aimSwipeGame(px, py, ex, ey, dur, a11y, shizuku, hasShizuku);
            }
            case "move_aim": {
                int[] end1 = AgentLoopEngine.resolveEndPoint(act, screenW, screenH);
                int[] s2 = AgentLoopEngine.resolveSecondaryStartPoint(act, screenW, screenH);
                int[] e2 = AgentLoopEngine.resolveSecondaryEndPoint(act, screenW, screenH);
                if (px <= 0 || py <= 0) {
                    int[] joy = findHudPixels(curPkg, learnedHud, "joystick", screenW, screenH,
                            Math.round(screenW * 0.190f), Math.round(screenH * 0.740f));
                    px = joy[0];
                    py = joy[1];
                }
                int ex1 = end1[0] > 0 ? end1[0] : px;
                int ey1 = end1[1] > 0 ? end1[1] : Math.max(10, Math.round(screenH * 0.465f));
                int dur = act.durationMs > 0 ? Math.max(250, Math.min(1900, act.durationMs)) : 900;
                if (s2[0] <= 0 || s2[1] <= 0) {
                    s2 = new int[]{Math.round(screenW * 0.62f), Math.round(screenH * 0.48f)};
                }
                if (e2[0] <= 0 || e2[1] <= 0) {
                    e2 = new int[]{Math.min(screenW - 40, s2[0] + Math.round(screenW * 0.12f)), s2[1]};
                }
                return dualTouchGame(px, py, ex1, ey1, dur, s2[0], s2[1], e2[0], e2[1], 1, 45, a11y, shizuku, hasShizuku);
            }
            case "move_fire": {
                int[] end1 = AgentLoopEngine.resolveEndPoint(act, screenW, screenH);
                int[] firePt = AgentLoopEngine.resolveSecondaryStartPoint(act, screenW, screenH);
                if (firePt[0] < 0 || firePt[1] < 0) {
                    firePt = findHudPixels(curPkg, learnedHud, "fire", screenW, screenH, Math.round(screenW * 0.830f), Math.round(screenH * 0.690f));
                }
                if (px < 0 || py < 0) {
                    int[] joy = findHudPixels(curPkg, learnedHud, "joystick", screenW, screenH, Math.round(screenW * 0.190f), Math.round(screenH * 0.740f));
                    px = joy[0];
                    py = joy[1];
                }
                int ex = end1[0] >= 0 ? end1[0] : px;
                int ey = end1[1] >= 0 ? end1[1] : Math.max(0, py - Math.round(screenH * 0.22f));
                int dur = act.durationMs > 0 ? Math.max(250, Math.min(1900, act.durationMs)) : 800;
                return dualTouchGame(px, py, ex, ey, dur, firePt[0], firePt[1], firePt[0], firePt[1], 2, 35, a11y, shizuku, hasShizuku);
            }
            case "strafe_fire": {
                int[] firePt = (px >= 0 && py >= 0) ? new int[]{px, py}
                        : findHudPixels(curPkg, learnedHud, "fire", screenW, screenH, Math.round(screenW * 0.830f), Math.round(screenH * 0.690f));
                int[] joy = findHudPixels(curPkg, learnedHud, "joystick", screenW, screenH, Math.round(screenW * 0.190f), Math.round(screenH * 0.740f));
                int dx = Math.max(60, Math.round(screenW * 0.07f));
                int leftX = Math.max(10, joy[0] - dx);
                int rightX = Math.min(screenW - 10, joy[0] + dx);
                boolean s1 = dualTouchGame(joy[0], joy[1], leftX, joy[1], 420, firePt[0], firePt[1], firePt[0], firePt[1], 2, 20, a11y, shizuku, hasShizuku);
                boolean s2 = dualTouchGame(joy[0], joy[1], rightX, joy[1], 420, firePt[0], firePt[1], firePt[0], firePt[1], 2, 20, a11y, shizuku, hasShizuku);
                return s1 || s2;
            }
            case "calibrate_hud": {
                String spec = act.target.isEmpty() ? act.text : act.target;
                List<AgentSkillMemory.HudTarget> parsed = AgentSkillMemory.parseHudSpec(spec);
                if (parsed.isEmpty() && px >= 0 && py >= 0 && !act.target.isEmpty()) {
                    parsed = AgentSkillMemory.parseHudSpec(act.target + ":" + act.rx + "," + act.ry);
                }
                if (memoryDb != null && !curPkg.isEmpty() && !parsed.isEmpty()) {
                    memoryDb.recordHudTargets(curPkg, parsed);
                    return true;
                }
                return !parsed.isEmpty();
            }
            case "learn_tip": {
                String tip = act.text.isEmpty() ? act.target : act.text;
                if (memoryDb != null && !tip.isEmpty()) {
                    memoryDb.recordLesson("tip", curPkg, act.target, "", "", tip);
                    return true;
                }
                return false;
            }
            case "back":
                if (a11y != null) return a11y.performGlobalNav("back");
                return hasShizuku && shizuku != null && shizuku.exec("input keyevent 4", 4).ok;
            case "home":
                if (a11y != null) return a11y.performGlobalNav("home");
                return hasShizuku && shizuku != null && shizuku.exec("input keyevent 3", 4).ok;
            case "recents":
                if (a11y != null) return a11y.performGlobalNav("recents");
                return hasShizuku && shizuku != null && shizuku.exec("input keyevent 187", 4).ok;
            case "notifications":
                if (a11y != null) return a11y.performGlobalNav("notifications");
                return hasShizuku && shizuku != null && shizuku.exec("cmd statusbar expand-notifications", 4).ok;
            case "quick_settings":
                if (a11y != null) return a11y.performGlobalNav("quick_settings");
                return hasShizuku && shizuku != null && shizuku.exec("cmd statusbar expand-settings", 4).ok;
            case "wait":
                return true;
            default:
                return false;
        }
    }

    private static boolean performType(
            AgentLoopEngine.AgentAction act,
            int resolvedX,
            int resolvedY,
            GeanzAccessibilityService a11y,
            List<ShizukuUiTree.UiNode> shizukuNodes,
            DeviceActions deviceActions,
            ShizukuBridge shizuku,
            boolean hasShizuku
    ) {
        String val = act.text.isEmpty() ? act.target : act.text;
        String hint = act.text.isEmpty() ? "" : act.target;
        if (resolvedX > 0 && resolvedY > 0) {
            tapWithFallback(resolvedX, resolvedY, a11y, shizuku, hasShizuku);
            try { Thread.sleep(160L); } catch (InterruptedException ignored) {}
        }
        if (a11y != null && a11y.typeText(hint, val)) return true;
        if (hasShizuku && shizuku != null) {
            int tx = resolvedX;
            int ty = resolvedY;
            if (tx <= 0 || ty <= 0) {
                int[] ed = ShizukuUiTree.findEditableCenter(shizukuNodes, hint);
                if (ed != null) {
                    tx = ed[0];
                    ty = ed[1];
                }
            }
            if (tx > 0 && ty > 0) {
                shizuku.exec("input tap " + tx + " " + ty, 4);
                try { Thread.sleep(200L); } catch (InterruptedException ignored) {}
            }
            if (isSimpleAscii(val)) {
                return shizuku.exec("input text " + quoteShellSpaces(val), 5).ok;
            }
            deviceActions.copyClipboard(val);
            try { Thread.sleep(100L); } catch (InterruptedException ignored) {}
            return shizuku.exec("input keyevent 279", 4).ok;
        }
        return false;
    }

    private static boolean performEnterOrSend(
            GeanzAccessibilityService a11y,
            List<ShizukuUiTree.UiNode> shizukuNodes,
            ShizukuBridge shizuku,
            boolean hasShizuku
    ) {
        if (a11y != null) {
            if (a11y.clickFirstButtonMatching("kirim", "send", "search", "cari")) return true;
            if (a11y.performImeEnter()) return true;
        }
        for (String label : new String[]{"kirim", "send", "search", "cari"}) {
            int[] pt = ShizukuUiTree.findCenterByTextOrDesc(shizukuNodes, label);
            if (pt != null && tapWithFallback(pt[0], pt[1], a11y, shizuku, hasShizuku)) return true;
        }
        return hasShizuku && shizuku != null && shizuku.exec("input keyevent 66", 4).ok;
    }

    private static boolean isSimpleAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == ' ' || c == '.' || c == '_' || c == '-';
            if (!ok) return false;
        }
        return !s.isEmpty();
    }

    private static boolean shizukuSmoothDrag(
            ShizukuBridge shizuku,
            boolean hasShizuku,
            int x1,
            int y1,
            int x2,
            int y2,
            int moveMs,
            int holdMs
    ) {
        if (!hasShizuku || shizuku == null) return false;
        StringBuilder sb = new StringBuilder();
        sb.append("input touchscreen motionevent DOWN ").append(x1).append(' ').append(y1);
        int segments = 5;
        for (int i = 1; i <= segments; i++) {
            float t = i / (float) segments;
            int mx = Math.round(x1 + (x2 - x1) * t);
            int my = Math.round(y1 + (y2 - y1) * t);
            sb.append("; input touchscreen motionevent MOVE ").append(mx).append(' ').append(my);
        }
        if (holdMs > 0) {
            double secs = Math.max(0.15, Math.min(4.5, holdMs / 1000.0));
            sb.append(String.format(Locale.US, "; sleep %.2f", secs));
        } else if (moveMs > 180) {
            double secs = Math.max(0.1, Math.min(2.0, (moveMs - 100) / 1000.0));
            sb.append(String.format(Locale.US, "; sleep %.2f", secs));
        }
        sb.append("; input touchscreen motionevent UP ").append(x2).append(' ').append(y2);
        return shizuku.exec(sb.toString(), Math.max(6, ((moveMs + holdMs) / 1000) + 5)).ok;
    }

    private static boolean tapWithFallback(int x, int y, GeanzAccessibilityService a11y, ShizukuBridge shizuku, boolean hasShizuku) {
        if (x < 0 || y < 0) return false;
        // Prefer hardware INJECT_EVENTS via Shizuku (verifies DOWN with WAIT_FOR_RESULT and auto-clears stranded pointers)
        if (hasShizuku && shizuku != null && shizuku.injectDualTouch(x, y, x, y, 48, -1, -1, -1, -1, 0, 0)) {
            return true;
        }
        if (a11y != null && a11y.tapAt(x, y)) return true;
        return hasShizuku && shizuku != null && shizuku.exec("input tap " + x + " " + y, 4).ok;
    }

    /** Hardware INJECT_EVENTS dual-touch primary -> Accessibility multi-touch -> shell fallback. */
    private static boolean dualTouchGame(
            int x1a, int y1a, int x2a, int y2a, int durMs,
            int x1b, int y1b, int x2b, int y2b, int bMode, int delayBMs,
            GeanzAccessibilityService a11y, ShizukuBridge shizuku, boolean hasShizuku
    ) {
        if (hasShizuku && shizuku != null && shizuku.injectDualTouch(
                x1a, y1a, x2a, y2a, Math.min(1900, durMs),
                x1b, y1b, x2b, y2b, bMode, delayBMs)) {
            return true;
        }
        if (a11y != null && a11y.performSimultaneousTouch(
                x1a, y1a, x2a, y2a, durMs,
                x1b, y1b, x2b, y2b, Math.max(140, durMs - delayBMs), delayBMs)) {
            return true;
        }
        return shizukuSmoothDrag(shizuku, hasShizuku, x1a, y1a, x2a, y2a, 140, Math.max(140, durMs - 140));
    }

    /** Hardware INJECT_EVENTS curved camera swipe primary -> Accessibility curvedAim -> shell swipe fallback. */
    private static boolean aimSwipeGame(
            int x1, int y1, int x2, int y2, int durMs,
            GeanzAccessibilityService a11y, ShizukuBridge shizuku, boolean hasShizuku
    ) {
        int arcOffset = Math.abs(x2 - x1) >= 40 ? ((y2 >= y1) ? 14 : -14) : 0;
        if (hasShizuku && shizuku != null && shizuku.injectDualTouch(
                x1, y1, x2, y2, Math.min(1800, durMs),
                -1, -1, -1, -1, 4, arcOffset)) {
            return true;
        }
        if (a11y != null && a11y.curvedAimSwipe(x1, y1, x2, y2, durMs)) {
            return true;
        }
        return hasShizuku && shizuku != null
                && shizuku.exec("input swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " " + durMs, 5).ok;
    }

    /** Fast local 2-finger FPS reflex used both during async Vision thinking and on HTTP 429 cooldowns. */
    private static String executeLocalCombatReflex(
            GameVisionAnalyzer.FrameInsight insight,
            int screenW,
            int screenH,
            String curPkg,
            List<AgentSkillMemory.HudTarget> learnedHud,
            GeanzAccessibilityService a11y,
            ShizukuBridge shizuku,
            boolean hasShizuku
    ) {
        int[] joy = findHudPixels(curPkg, learnedHud, "joystick", screenW, screenH, Math.round(screenW * 0.19f), Math.round(screenH * 0.74f));
        int[] fire = findHudPixels(curPkg, learnedHud, "fire", screenW, screenH, Math.round(screenW * 0.83f), Math.round(screenH * 0.69f));
        int sprintY = Math.max(10, Math.round(screenH * 0.465f));
        int camX = Math.round(screenW * 0.62f);
        int camY = Math.round(screenH * 0.48f);

        if (insight != null && insight.hasEnemySignal) {
            int dx = Math.round(((insight.enemyRx - 500) / 1000f) * screenW * 0.55f);
            int dy = Math.round(((insight.enemyRy - 465) / 1000f) * screenH * 0.45f);
            int aimX2 = Math.max(40, Math.min(screenW - 40, camX + dx));
            int aimY2 = Math.max(40, Math.min(screenH - 40, camY + dy));
            aimSwipeGame(camX, camY, aimX2, aimY2, 160, a11y, shizuku, hasShizuku);
            dualTouchGame(
                    joy[0], joy[1], Math.max(10, joy[0] - Math.round(screenW * 0.06f)), joy[1], 480,
                    fire[0], fire[1], fire[0], fire[1], 2, 20, a11y, shizuku, hasShizuku
            );
            return "target_lock_strafe_fire(" + insight.enemyRx + "," + insight.enemyRy + ")";
        }

        if (insight != null && insight.wallBlocked) {
            int turnDelta = Math.round(screenW * (insight.recommendedTurn < 0 ? -0.18f : 0.18f));
            int aimX2 = Math.max(40, Math.min(screenW - 40, camX + turnDelta));
            dualTouchGame(joy[0], joy[1], joy[0], sprintY, 540, camX, camY, aimX2, camY, 1, 25, a11y, shizuku, hasShizuku);
            return "wall_avoid_turn(" + (insight.recommendedTurn < 0 ? "left" : "right") + ")";
        }

        int scanX2 = Math.min(screenW - 40, camX + Math.round(screenW * 0.085f));
        if (dualTouchGame(joy[0], joy[1], joy[0], sprintY, 560, camX, camY, scanX2, camY, 1, 30, a11y, shizuku, hasShizuku)) {
            return "sprint_advance_scan";
        }
        return "no_input_channel";
    }

    /** Executes a <150ms local MLBB tactical combat tick (joystick + simultaneous attack + ready skills / recall). */
    private static String executeLocalMobaCombatTick(
            GameVisionAnalyzer.MobaInsight moba,
            int screenW,
            int screenH,
            String curPkg,
            List<AgentSkillMemory.HudTarget> learnedHud,
            GeanzAccessibilityService a11y,
            ShizukuBridge shizuku,
            boolean hasShizuku
    ) {
        int[] joy = findHudPixels(curPkg, learnedHud, "joystick", screenW, screenH, Math.round(screenW * 0.165f), Math.round(screenH * 0.745f));
        int[] atk = findHudPixels(curPkg, learnedHud, "attack", screenW, screenH, Math.round(screenW * 0.895f), Math.round(screenH * 0.795f));
        int[] sk1 = findHudPixels(curPkg, learnedHud, "skill1", screenW, screenH, Math.round(screenW * 0.755f), Math.round(screenH * 0.825f));
        int[] sk2 = findHudPixels(curPkg, learnedHud, "skill2", screenW, screenH, Math.round(screenW * 0.805f), Math.round(screenH * 0.675f));
        int[] sk3 = findHudPixels(curPkg, learnedHud, "skill3", screenW, screenH, Math.round(screenW * 0.900f), Math.round(screenH * 0.610f));

        int joyMaxDx = Math.max(40, Math.round(screenW * 0.085f));
        int joyMaxDy = Math.max(40, Math.round(screenH * 0.145f));
        int jx2 = Math.max(10, Math.min(screenW / 2, joy[0] + Math.round((moba.joyDx / 100f) * joyMaxDx)));
        int jy2 = Math.max(10, Math.min(screenH - 10, joy[1] + Math.round((moba.joyDy / 100f) * joyMaxDy)));

        if (moba.recommendedAction == GameVisionAnalyzer.MOBA_ACT_RETREAT_RECALL) {
            boolean moved = dualTouchGame(joy[0], joy[1], jx2, jy2, 420, -1, -1, -1, -1, 0, 340, a11y, shizuku, hasShizuku);
            int[] recallPt = AgentLoopEngine.resolveNormalizedPoint(575, 895, screenW, screenH);
            tapWithFallback(recallPt[0], recallPt[1], a11y, shizuku, hasShizuku);
            return moved ? "retreat_and_recall(hp=" + moba.heroHpPct + "%)" : "no_input_channel";
        }

        boolean firedSkill = false;
        String skillNote = "";
        if (moba.hasEnemyTarget) {
            if (moba.skill3Ready) {
                firedSkill = dualTouchGame(joy[0], joy[1], jx2, jy2, 340, sk3[0], sk3[1], sk3[0], sk3[1], 1, 20, a11y, shizuku, hasShizuku);
                skillNote = "+S3";
            } else if (moba.skill2Ready) {
                firedSkill = dualTouchGame(joy[0], joy[1], jx2, jy2, 340, sk2[0], sk2[1], sk2[0], sk2[1], 1, 20, a11y, shizuku, hasShizuku);
                skillNote = "+S2";
            } else if (moba.skill1Ready) {
                firedSkill = dualTouchGame(joy[0], joy[1], jx2, jy2, 340, sk1[0], sk1[1], sk1[0], sk1[1], 1, 20, a11y, shizuku, hasShizuku);
                skillNote = "+S1";
            }
            boolean attacked = dualTouchGame(joy[0], joy[1], jx2, jy2, 320, atk[0], atk[1], atk[0], atk[1], 2, 15, a11y, shizuku, hasShizuku);
            if (!firedSkill && !attacked) return "no_input_channel";
            return "engage(" + moba.enemyRx + "," + moba.enemyRy + ")" + skillNote + "+atk";
        }

        boolean pushed = dualTouchGame(joy[0], joy[1], jx2, jy2, 380, atk[0], atk[1], atk[0], atk[1], 2, 30, a11y, shizuku, hasShizuku);
        return pushed ? "lane_push_atk(" + moba.joyDx + "," + moba.joyDy + ")" : "no_input_channel";
    }

    private static int[] findHudPixels(
            String pkg,
            List<AgentSkillMemory.HudTarget> learned,
            String label,
            int screenW,
            int screenH,
            int fallbackX,
            int fallbackY
    ) {
        List<AgentSkillMemory.HudTarget> merged = AgentSkillMemory.mergeHudTargets(pkg, learned);
        for (AgentSkillMemory.HudTarget t : merged) {
            if (label.equals(t.label)) {
                return AgentLoopEngine.resolveNormalizedPoint(t.rx, t.ry, screenW, screenH);
            }
        }
        return new int[]{fallbackX, fallbackY};
    }

    private static void distillSuccessAsync(
            MemoryDb memoryDb,
            LlmClient llmClient,
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            String goal,
            String activePkg,
            List<String> history,
            String summary
    ) {
        new Thread(() -> {
            try {
                String json = llmClient.distillUiExperience(
                        geminiKey, openaiKey, openaiBaseUrl, openaiModel,
                        goal, activePkg, history, summary
                );
                org.json.JSONObject obj = new org.json.JSONObject(json);
                if (obj.optBoolean("save", false)) {
                    String sol = obj.optString("solution", "").trim();
                    String kind = obj.optString("kind", "tip").trim();
                    if (!sol.isEmpty()) {
                        memoryDb.recordLesson(kind, activePkg, goal, "", "", sol);
                    }
                }
            } catch (Throwable ignored) {
            }
        }, "geanz-ui-learn").start();
    }

    private static void recordFailureLessonAsync(
            MemoryDb memoryDb,
            LlmClient llmClient,
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            String goal,
            String activePkg,
            List<String> history,
            String errMsg,
            String deviceSnap
    ) {
        new Thread(() -> {
            try {
                String json = llmClient.reflectFailureStrategy(
                        geminiKey, openaiKey, openaiBaseUrl, openaiModel,
                        goal, "ui_agent (" + activePkg + ")",
                        errMsg + "\n" + AgentLoopEngine.formatHistoryWindow(history, 6),
                        deviceSnap
                );
                org.json.JSONObject obj = new org.json.JSONObject(json);
                String cause = obj.optString("rootCause", "").trim();
                String sol = obj.optString("workingSolution", "").trim();
                if (!sol.isEmpty()) {
                    memoryDb.recordLesson("reflexion", activePkg, goal, "ui_agent", cause, sol);
                }
            } catch (Throwable ignored) {
            }
        }, "geanz-ui-reflect").start();
    }

    private static String quoteShellSpaces(String s) {
        return "'" + s.replace(" ", "%s") + "'";
    }
}
