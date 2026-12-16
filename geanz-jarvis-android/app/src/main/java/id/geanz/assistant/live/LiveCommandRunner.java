package id.geanz.assistant.live;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import id.geanz.assistant.BuildConfig;
import id.geanz.assistant.core.AgentLoopEngine;
import id.geanz.assistant.core.AgentPlan;
import id.geanz.assistant.core.AgentSkillMemory;
import id.geanz.assistant.core.CognitiveSkills;
import id.geanz.assistant.core.EdgeDrm;
import id.geanz.assistant.core.GodmodeEngine;
import id.geanz.assistant.core.IntentRouter;
import id.geanz.assistant.core.LiveAgentBus;
import id.geanz.assistant.core.LlmClient;
import id.geanz.assistant.core.LlmProtocol;
import id.geanz.assistant.core.ShizukuUiTree;
import id.geanz.assistant.core.WebResearch;
import id.geanz.assistant.data.MemoryDb;
import id.geanz.assistant.device.DeviceActions;
import id.geanz.assistant.device.GeanzAccessibilityService;
import id.geanz.assistant.device.GeanzNotificationService;
import id.geanz.assistant.device.PhoneAgentLoop;
import id.geanz.assistant.device.ProactiveAdvisor;
import id.geanz.assistant.shizuku.ShizukuBridge;
import id.geanz.assistant.voice.NeuralVoiceEngine;

/**
 * Shared singleton brain, tool, voice, and UI-agent execution engine used by both
 * MainActivity (foreground WebView UI) and GeanzLiveService (background always-on agent).
 */
public final class LiveCommandRunner {

    public static final String PREFS = "geanz_assistant_prefs";
    private static final Pattern LIVE_WEB_SIGNAL = Pattern.compile(
            "\\b(berita|news|terbaru|hari\\s+ini|terkini|harga|kurs|cuaca|klasemen|skor|rilis|trending|kabar|update)\\b",
            Pattern.CASE_INSENSITIVE
    );

    public interface UiSink {
        void onPhase(String phase);
        void onAgentStep(String stepText);
        void onAudioLevel(double level);
        void onSpeakingStart();
        void onSpeakingEnd();
        void onShizukuStateChanged();
        void onFullControlChanged();
        void onProactiveBanner(JSONObject banner);
        void onStreamStart(String engine, String text);
        void onStreamChunk(String text);
        void onMemoriesUpdated(JSONArray memories);
        void onCommandResult(JSONObject payload);
        void onToast(String message);
    }

    private static volatile LiveCommandRunner instance;

    public static LiveCommandRunner getInstance(Context context) {
        LiveCommandRunner cur = instance;
        if (cur == null) {
            synchronized (LiveCommandRunner.class) {
                cur = instance;
                if (cur == null) {
                    cur = new LiveCommandRunner(context.getApplicationContext());
                    instance = cur;
                }
            }
        }
        return cur;
    }

    private final Context appContext;
    private final SharedPreferences prefs;
    private final MemoryDb memoryDb;
    private final DeviceActions deviceActions;
    private final ShizukuBridge shizukuBridge;
    private final LlmClient llmClient = new LlmClient();
    private final NeuralVoiceEngine voiceEngine;
    private final ExecutorService executor = Executors.newFixedThreadPool(3);
    private final ExecutorService commandExecutor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final LiveAgentBus bus = LiveAgentBus.getInstance();
    private final AtomicLong commandSeq = new AtomicLong(0L);

    private volatile UiSink uiSink;
    private volatile long lastDistillMs = 0L;
    private volatile String lastSingleStepEngine = "";
    private volatile String lastSuggestedCommand = "";
    private volatile long lastSuggestedAtMs = 0L;

    private LiveCommandRunner(Context appContext) {
        this.appContext = appContext;
        this.prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        seedDefaultsIfNeeded();

        boolean clearedByUser = prefs.getBoolean("gemini_key_user_cleared", false);
        llmClient.setBackupGeminiKeys(clearedByUser ? "" : BuildConfig.DEFAULT_BACKUP_GEMINI_KEYS);
        llmClient.setRemoteTlsPin(prefs.getString("remote_tls_pin", ""));
        bus.setWakeEnabled(prefs.getBoolean("wake_mode", false));

        this.memoryDb = new MemoryDb(appContext);
        this.deviceActions = new DeviceActions(appContext);
        this.shizukuBridge = new ShizukuBridge(appContext);
        this.deviceActions.attachShizuku(shizukuBridge);
        this.shizukuBridge.setStatusListener(() -> {
            UiSink s = uiSink;
            if (s != null) s.onShizukuStateChanged();
        });

        this.voiceEngine = new NeuralVoiceEngine(appContext, llmClient.getSharedHttpClient(), new NeuralVoiceEngine.VoiceEvents() {
            @Override
            public void onSpeakingStart() {
                bus.setPhase("speaking");
                UiSink s = uiSink;
                if (s != null) s.onSpeakingStart();
            }

            @Override
            public void onSpeakingLevel(double level) {
                UiSink s = uiSink;
                if (s != null) s.onAudioLevel(level);
            }

            @Override
            public void onSpeakingEnd() {
                bus.setPhase("idle");
                UiSink s = uiSink;
                if (s != null) s.onSpeakingEnd();
            }
        });
        syncVoiceEngineConfig();
    }

    public Context getAppContext() { return appContext; }
    public SharedPreferences getPrefs() { return prefs; }
    public MemoryDb getMemoryDb() { return memoryDb; }
    public DeviceActions getDeviceActions() { return deviceActions; }
    public ShizukuBridge getShizukuBridge() { return shizukuBridge; }
    public LlmClient getLlmClient() { return llmClient; }
    public NeuralVoiceEngine getVoiceEngine() { return voiceEngine; }
    public ExecutorService getExecutor() { return executor; }

    public void setUiSink(UiSink sink) {
        this.uiSink = sink;
    }

    public void syncVoiceEngineConfig() {
        if (voiceEngine == null) return;
        voiceEngine.configure(
                prefs.getString("tts_voice", "id-ID-GadisNeural"),
                prefs.getString("gemini_key", "")
        );
    }

    public void submitCommand(String displayInput, boolean withVoice, String mode) {
        submitCommand(displayInput, withVoice, mode, null, null, null, null);
    }

    public void submitCommand(
            String displayInput,
            boolean withVoice,
            String mode,
            String imageBase64,
            String imageMime,
            String audioBase64,
            String audioMime
    ) {
        final long seq = commandSeq.incrementAndGet();
        // Cancel any earlier long-running UI/game loop so commands never collide or spam Gemini RPM concurrently
        bus.agentCancelled.set(true);
        if (llmClient != null) llmClient.cancelActiveRequests();
        commandExecutor.execute(() -> {
            if (seq != commandSeq.get()) return;
            bus.agentCancelled.set(false);
            if (llmClient != null) llmClient.resetCancelFlag();
            runStreamingBrainQuery(
                    seq, displayInput, withVoice, mode, imageBase64, imageMime, audioBase64, audioMime
            );
        });
    }

    public void stopAgent() {
        bus.agentCancelled.set(true);
        if (llmClient != null) llmClient.cancelActiveRequests();
        if (voiceEngine != null) voiceEngine.stop();
        notifyPhase("idle");
        notifyToast("Menghentikan agen...");
        emitCancelledResult("Agen dihentikan oleh pengguna.");
    }

    private void emitCancelledResult(String note) {
        try {
            JSONObject res = new JSONObject();
            res.put("reply", note == null ? "" : note);
            res.put("engine", "System");
            res.put("tool", "cancelled");
            res.put("cancelled", true);
            res.put("streamed", false);
            res.put("suggestions", new JSONArray());
            UiSink s = uiSink;
            if (s != null) s.onCommandResult(res);
        } catch (Throwable ignored) {
        }
    }

    public void stopSpeaking() {
        if (voiceEngine != null) voiceEngine.stop();
        notifyPhase("idle");
    }

    public void emitProactiveBannerAsync() {
        executor.execute(() -> {
            try {
                JSONObject banner = ProactiveAdvisor.scanProactiveInitiative(appContext, deviceActions);
                UiSink s = uiSink;
                if (s != null) s.onProactiveBanner(banner);
            } catch (Exception ignored) {
            }
        });
    }

    public void grantLivePermissionsAsync(boolean enableAccessibility) {
        executor.execute(() -> {
            ShizukuBridge.ShellResult res = shizukuBridge.grantLiveControlViaShizuku(enableAccessibility);
            UiSink s = uiSink;
            if (s != null) {
                s.onFullControlChanged();
                s.onToast(res.ok ? "Izin kontrol live diaktifkan via Shizuku!" : res.output);
            }
        });
    }

    public void seedDefaultsIfNeeded() {
        SharedPreferences.Editor e = prefs.edit();
        boolean changed = false;
        if (!prefs.getBoolean("seeded_v1", false)) {
            e.putString("assistant_name", BuildConfig.DEFAULT_ASSISTANT_NAME);
            e.putString("gemini_key", BuildConfig.DEFAULT_GEMINI_KEY);
            e.putString("openai_key", BuildConfig.DEFAULT_OPENAI_KEY);
            e.putString("openai_base", BuildConfig.DEFAULT_OPENAI_BASE);
            e.putString("openai_model", BuildConfig.DEFAULT_OPENAI_MODEL);
            e.putBoolean("voice_reply", true);
            e.putBoolean("remote_enabled", false);
            e.putBoolean("seeded_v1", true);
            changed = true;
        }
        if (!prefs.getBoolean("seeded_v2_remote", false)) {
            if (prefs.getString("remote_url", "").isEmpty() && !BuildConfig.DEFAULT_REMOTE_URL.isEmpty()) {
                e.putString("remote_url", BuildConfig.DEFAULT_REMOTE_URL);
            }
            if (prefs.getString("remote_pin", "").isEmpty() && !BuildConfig.DEFAULT_REMOTE_PIN.isEmpty()) {
                e.putString("remote_pin", BuildConfig.DEFAULT_REMOTE_PIN);
            }
            e.putBoolean("seeded_v2_remote", true);
            changed = true;
        }
        if (!prefs.getBoolean("seeded_v4_upgrade", false)) {
            if (prefs.getString("gemini_key", "").trim().isEmpty() && !BuildConfig.DEFAULT_GEMINI_KEY.isEmpty()) {
                e.putString("gemini_key", BuildConfig.DEFAULT_GEMINI_KEY);
            }
            if (prefs.getString("openai_key", "").trim().isEmpty() && !BuildConfig.DEFAULT_OPENAI_KEY.isEmpty()) {
                e.putString("openai_key", BuildConfig.DEFAULT_OPENAI_KEY);
            }
            String curModel = prefs.getString("openai_model", "");
            if (curModel.isEmpty() || curModel.contains("nemotron-3.5-lightning")) {
                e.putString("openai_model", BuildConfig.DEFAULT_OPENAI_MODEL);
            }
            if (prefs.getString("tts_voice", "").isEmpty()) {
                e.putString("tts_voice", "id-ID-GadisNeural");
            }
            e.putBoolean("seeded_v4_upgrade", true);
            changed = true;
        }
        if (!prefs.getBoolean("seeded_v621_keys", false)) {
            boolean clearedByUser = prefs.getBoolean("gemini_key_user_cleared", false);
            String curG = prefs.getString("gemini_key", "").trim();
            if (!clearedByUser && curG.isEmpty() && !BuildConfig.DEFAULT_GEMINI_KEY.isEmpty()) {
                e.putString("gemini_key", BuildConfig.DEFAULT_GEMINI_KEY);
            }
            e.putBoolean("seeded_v621_keys", true);
            changed = true;
        }
        if (!prefs.getBoolean("seeded_v64_live", false)) {
            if (!prefs.contains("live_agent_enabled")) e.putBoolean("live_agent_enabled", true);
            if (!prefs.contains("live_overlay_enabled")) e.putBoolean("live_overlay_enabled", true);
            e.putBoolean("seeded_v64_live", true);
            changed = true;
        }
        if (!prefs.getBoolean("seeded_v69_https", false)) {
            String curRemote = prefs.getString("remote_url", "").trim();
            if (curRemote.toLowerCase(Locale.ROOT).startsWith("http://")
                    && LlmProtocol.isPrivateOrLocalHttpUrl(curRemote)) {
                e.putString("remote_url", "https://" + curRemote.substring(7));
            }
            e.putBoolean("seeded_v69_https", true);
            changed = true;
        }
        if (changed) e.apply();
    }

    private void notifyPhase(String phase) {
        bus.setPhase(phase);
        UiSink s = uiSink;
        if (s != null) s.onPhase(phase);
    }

    private void notifyAgentStep(String stepText) {
        bus.publishStep(stepText);
        UiSink s = uiSink;
        if (s != null) s.onAgentStep(stepText);
    }

    private void notifyToast(String msg) {
        UiSink s = uiSink;
        if (s != null) s.onToast(msg);
    }

    private String readClipboardSafely() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return deviceActions.readClipboardText();
        }
        final AtomicReference<String> ref = new AtomicReference<>("");
        final CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(() -> {
            try {
                ref.set(deviceActions.readClipboardText());
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(1, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        return ref.get();
    }

    private String summarizeWithLlm(String instruction, String material) {
        LlmClient.ReplyResult res = llmClient.askPlainText(
                prefs.getString("assistant_name", "GEANZ"),
                prefs.getString("gemini_key", ""),
                prefs.getString("openai_key", ""),
                prefs.getString("openai_base", "https://openrouter.ai/api/v1"),
                prefs.getString("openai_model", "nvidia/nemotron-3.5-super-vl:free"),
                instruction,
                material
        );
        if (res.ok && res.engine != null && !res.engine.isEmpty()) {
            lastSingleStepEngine = res.engine;
        }
        return res.ok ? res.reply : material;
    }

    private String analyzeScreenWithVision(String promptQuestion) {
        GeanzAccessibilityService a11y = GeanzAccessibilityService.getInstance();
        String uiTree = a11y != null ? a11y.dumpUiTreeCompact(3600) : "";
        if (uiTree.length() < 120 && shizukuBridge.hasPermission()) {
            ShizukuUiTree.DumpResult shDump = deviceActions.dumpShizukuUiTree(3600);
            if (!shDump.compactTree.isEmpty()) uiTree = shDump.compactTree;
        }
        notifyAgentStep(a11y != null ? "Membaca layar & UI Tree..." : "Membaca UI & layar via Shizuku...");
        String screenB64 = deviceActions.captureScreenAnyJpegBase64();
        if (screenB64.isEmpty() && uiTree.isEmpty()) {
            return "Analisa layar langsung membutuhkan **Pilot Kontrol Layar (Aksesibilitas)** atau izin **Shizuku** di tab **Setelan → Kontrol Penuh**.";
        }
        notifyAgentStep("Menganalisa layar dengan Gemini Vision...");
        String fullPrompt = uiTree.isEmpty()
                ? promptQuestion
                : promptQuestion + "\n\nElemen teks UI di layar saat ini:\n" + uiTree;
        LlmClient.ReplyResult ai = llmClient.askBrain(
                prefs.getString("assistant_name", "GEANZ"),
                prefs.getString("gemini_key", ""),
                prefs.getString("openai_key", ""),
                prefs.getString("openai_base", "https://openrouter.ai/api/v1"),
                prefs.getString("openai_model", "nvidia/nemotron-3.5-super-vl:free"),
                fullPrompt,
                memoryDb.buildMemoryContext(4),
                memoryDb.buildRecentChatContext(3),
                deviceActions.buildStatusSummary(),
                "",
                screenB64,
                "image/jpeg"
        );
        if (ai.ok && ai.engine != null && !ai.engine.isEmpty()) {
            lastSingleStepEngine = ai.engine;
        }
        return ai.reply;
    }

    private String executeSingleStep(String tool, String arg, String prev) {
        String resolvedArg = AgentPlan.applyPrev(arg, prev);
        switch (tool) {
            case "device_status": return deviceActions.buildStatusSummary();
            case "open_app": return deviceActions.openApp(resolvedArg);
            case "open_browser": return deviceActions.openInBrowser(resolvedArg);
            case "torch": return deviceActions.setTorch(resolvedArg);
            case "volume_control": return deviceActions.adjustVolume(resolvedArg);
            case "system_panel": return deviceActions.openSystemPanel(resolvedArg);
            case "sys_toggle": return deviceActions.sysToggle(resolvedArg);
            case "brightness": return deviceActions.setBrightnessPercent(resolvedArg);
            case "media_control": return deviceActions.mediaControl(resolvedArg);
            case "global_nav": return deviceActions.performGlobalNavigation(resolvedArg);
            case "device_mode": return deviceActions.applyPerformanceMode(resolvedArg);
            case "deep_clean_hp": return deviceActions.deepCleanPhone();
            case "close_all_apps": return deviceActions.closeAllOpenApps();
            case "device_setting": return deviceActions.applyDeviceSetting(resolvedArg);
            case "game_coach_play": return runProGameCoach(resolvedArg);
            case "auto_troubleshoot": return runAutoTroubleshoot(resolvedArg);
            case "learn_skill_note": return recordUserTaughtSkill(resolvedArg);
            case "agent_brain_stats": return memoryDb.buildLearningReportMarkdown();
            case "clean_cache": return deviceActions.cleanSystemCaches();
            case "top_apps": return deviceActions.listTopRunningApps();
            case "app_usage": return deviceActions.getAppUsageSummary();
            case "learn_device": {
                String report = deviceActions.learnDeviceEcosystem();
                String summaryLine = "Perangkat " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                        + " (Android " + android.os.Build.VERSION.RELEASE + "): kontrol via Shizuku="
                        + shizukuBridge.hasPermission() + ", Aksesibilitas=" + GeanzAccessibilityService.isActive(appContext)
                        + "; ekosistem aplikasi terpetakan.";
                memoryDb.upsertSmartMemory(summaryLine, "device_profile", 3);
                return report;
            }
            case "check_shizuku": return deviceActions.connectAndVerifyShizuku();
            case "list_files": return deviceActions.listStorageFiles(resolvedArg);
            case "read_phone_file": return deviceActions.readPhoneFile(resolvedArg);
            case "search_phone_files": return deviceActions.searchPhoneFiles(resolvedArg);
            case "read_phone_data": return deviceActions.readPhoneData(resolvedArg);
            case "find_large_files": return deviceActions.findLargeFiles();
            case "organize_downloads": return deviceActions.organizeDownloadsFolder();
            case "force_stop": return deviceActions.forceStopAppByQuery(resolvedArg);
            case "screen_vision": return analyzeScreenWithVision(resolvedArg);
            case "read_notifications": return GeanzNotificationService.formatNotificationsSummary(appContext, resolvedArg);
            case "reply_notification": {
                String[] parts = resolvedArg.split("\\|", 2);
                String target = parts.length > 0 ? parts[0].trim() : "";
                String msg = parts.length > 1 ? parts[1].trim() : "";
                return GeanzNotificationService.directReply(appContext, target, msg);
            }
            case "smart_reply_chat":
                return runSmartReplyChat(resolvedArg);
            case "ui_agent":
                return PhoneAgentLoop.runTask(
                        resolvedArg,
                        appContext,
                        deviceActions,
                        llmClient,
                        prefs.getString("gemini_key", ""),
                        prefs.getString("openai_key", ""),
                        prefs.getString("openai_base", "https://openrouter.ai/api/v1"),
                        prefs.getString("openai_model", "nvidia/nemotron-3.5-super-vl:free"),
                        AgentLoopEngine.clampMaxSteps(prefs.getInt("agent_max_steps", AgentLoopEngine.DEFAULT_MAX_STEPS)),
                        memoryDb,
                        this::notifyAgentStep,
                        bus.agentCancelled
                );
            case "set_alarm": return deviceActions.setAlarm(resolvedArg);
            case "set_timer": return deviceActions.setTimer(resolvedArg);
            case "google_search": return deviceActions.googleSearch(resolvedArg);
            case "youtube_search": return deviceActions.youtubeSearch(resolvedArg);
            case "maps_search": return deviceActions.mapsSearch(resolvedArg);
            case "dial_number": return deviceActions.dialNumber(resolvedArg);
            case "whatsapp_send": return deviceActions.whatsappSend(resolvedArg);
            case "clipboard_copy": return deviceActions.copyClipboard(resolvedArg);
            case "remember":
                memoryDb.addMemory(resolvedArg, "android");
                return "Siap, sudah aku catat ke memori HP:\n" + resolvedArg;
            case "recall": {
                JSONArray found = memoryDb.listMemoriesJson(resolvedArg, 5);
                if (found.length() == 0) return "Belum ada memori tersimpan yang cocok" + (resolvedArg.isEmpty() ? "." : " untuk '" + resolvedArg + "'.");
                StringBuilder sb = new StringBuilder("**Memori yang tersimpan:**\n");
                for (int i = 0; i < found.length(); i++) {
                    JSONObject m = found.optJSONObject(i);
                    if (m != null) sb.append("- ").append(m.optString("content")).append("\n");
                }
                return sb.toString().trim();
            }
            case "web_research": {
                notifyAgentStep("Mencari informasi live di internet...");
                String ctx = WebResearch.fetchLiveResearchContext(resolvedArg);
                if (ctx.isEmpty()) return "Maaf, tidak ada hasil web live yang bisa ditarik saat ini.";
                notifyAgentStep("Menyusun rangkuman hasil riset...");
                return summarizeWithLlm("Rangkum informasi live berikut menjadi poin yang akurat dan padat untuk: " + resolvedArg, ctx);
            }
            case "read_url": {
                String[] parts = resolvedArg.split("\\|", 2);
                String u = parts[0].trim();
                String ask = parts.length > 1 ? parts[1].trim() : "Rangkum isi halaman web ini.";
                notifyAgentStep("Membaca isi tautan web...");
                String txt = WebResearch.fetchUrlReadable(u);
                if (txt.startsWith("Gagal") || txt.startsWith("URL harus")) return txt;
                notifyAgentStep("Meringkas artikel...");
                return summarizeWithLlm("Instruksi pengguna: " + ask, txt);
            }
            case "llm_summarize":
            case "summarize": {
                String[] parts = resolvedArg.split("\\|\\|\\|", 2);
                String instr = parts[0].trim();
                String mat = parts.length > 1 ? parts[1].trim() : prev;
                if (mat.isEmpty()) mat = prev;
                notifyAgentStep("Merangkum hasil...");
                return summarizeWithLlm(instr.isEmpty() ? "Rangkum secara singkat dan padat" : instr, mat);
            }
            case "clipboard_analyze": {
                String clip = readClipboardSafely();
                if (clip.isEmpty()) return "Clipboard HP sedang kosong. Salin teks dari aplikasi lain dulu, lalu ketuk Clipboard AI.";
                notifyAgentStep("Menganalisa isi clipboard...");
                return summarizeWithLlm("Jelaskan atau rangkum isi teks clipboard berikut dengan jelas dalam Bahasa Indonesia:", clip);
            }
            default:
                return "";
        }
    }

    private String runSmartReplyChat(String targetRaw) {
        String target = targetRaw == null ? "" : targetRaw.trim();
        GeanzNotificationService.NotifRecord rec = GeanzNotificationService.findReplyableNotification(appContext, target);
        String gKey = prefs.getString("gemini_key", "");
        String oKey = prefs.getString("openai_key", "");
        String oBase = prefs.getString("openai_base", "https://openrouter.ai/api/v1");
        String oModel = prefs.getString("openai_model", "nvidia/nemotron-3.5-super-vl:free");
        String prefCtx = memoryDb.buildRelevantMemoryContext((target + " balas chat gaya").trim(), 4);

        if (rec != null) {
            notifyAgentStep("Meracik & mengirim balasan kilat ke " + rec.title + "...");
            String replyText = "";
            if (!gKey.trim().isEmpty() || !oKey.trim().isEmpty()) {
                String sys = "Kamu membalas pesan " + rec.appName + " sebagai pengguna. Tulis HANYA 1-2 kalimat balasan alami siap kirim tanpa tanda kutip, pembuka, atau markdown.";
                String prompt = "Pengirim: " + rec.title
                        + "\nPesan terakhir: " + rec.body
                        + (prefCtx.isEmpty() ? "" : "\nGaya & memori:\n" + prefCtx);
                LlmClient.ReplyResult fast = llmClient.generateFastText(gKey, oKey, oBase, oModel, sys, prompt, 110);
                if (fast.ok && fast.reply != null && !fast.reply.trim().isEmpty()) {
                    replyText = fast.reply.trim().replaceAll("^[\"']+|[\"']+$", "").trim();
                    if (fast.engine != null && !fast.engine.isEmpty()) {
                        lastSingleStepEngine = fast.engine;
                    }
                }
            }
            if (replyText.isEmpty()) {
                replyText = "Iya bentar ya, baru sempat cek HP.";
            }
            String sentOut = GeanzNotificationService.directReply(appContext, rec.title, replyText);
            return sentOut;
        }

        if (!target.isEmpty()) {
            String phone = deviceActions.resolveContactPhone(target);
            if (!phone.isEmpty() && (!gKey.trim().isEmpty() || !oKey.trim().isEmpty())) {
                notifyAgentStep("Menyiapkan pesan WhatsApp langsung ke " + target + "...");
                String sys = "Tulis HANYA 1-2 kalimat pesan WhatsApp siap kirim tanpa tanda kutip, pembuka, atau markdown.";
                String prompt = "Penerima: " + target + (prefCtx.isEmpty() ? "" : "\nKonteks/Gaya:\n" + prefCtx);
                LlmClient.ReplyResult fast = llmClient.generateFastText(gKey, oKey, oBase, oModel, sys, prompt, 110);
                String msg = (fast.ok && fast.reply != null && !fast.reply.trim().isEmpty())
                        ? fast.reply.trim().replaceAll("^[\"']+|[\"']+$", "").trim()
                        : "Halo " + target + ", apa kabar?";
                deviceActions.whatsappSend(phone + "|" + msg);
                try { Thread.sleep(450L); } catch (InterruptedException ignored) {}
                String tapRes = PhoneAgentLoop.runTask(
                        "Ketuk tombol Kirim hijau di chat WhatsApp yang terbuka lalu done.",
                        appContext, deviceActions, llmClient,
                        gKey, oKey, oBase, oModel, 10, memoryDb, this::notifyAgentStep, bus.agentCancelled
                );
                return "Pesan ke **" + target + "** (`" + phone + "`): \"" + msg + "\"\n" + tapRes;
            }
        }
        return GeanzNotificationService.directReply(appContext, target, "");
    }

    private String runProGameCoach(String targetGoal) {
        String goalText = (targetGoal == null || targetGoal.trim().isEmpty()) ? "delta force" : targetGoal.trim();
        String activePkg = deviceActions.getCurrentAppPackage();
        boolean alreadyInGame = PhoneAgentLoop.isGameCanvasPackage(activePkg);
        String lowGoal = goalText.toLowerCase(Locale.ROOT);
        boolean wantsMlbb = lowGoal.contains("mobile legend") || lowGoal.contains("mlbb") || lowGoal.equals("ml");
        if (wantsMlbb && !"com.mobile.legends".equalsIgnoreCase(activePkg)) {
            deviceActions.openApp("mobile legends");
            try { Thread.sleep(850L); } catch (InterruptedException ignored) {}
            activePkg = deviceActions.getCurrentAppPackage();
            alreadyInGame = PhoneAgentLoop.isGameCanvasPackage(activePkg);
        }
        String boostMsg;
        String agentGoal;
        if (alreadyInGame) {
            boolean isMoba = PhoneAgentLoop.isMobaPackage(activePkg) || wantsMlbb;
            notifyAgentStep((isMoba ? "Pilot MLBB Pro (" : "Game aktif terdeteksi (") + activePkg + ") — langsung ambil alih!");
            boostMsg = isMoba
                    ? "Pilot **MLBB Pro** langsung aktif di `" + activePkg + "`."
                    : "Mode **Pro Game** langsung aktif di `" + activePkg + "`.";
            agentGoal = isMoba
                    ? "LANGSUNG MAIN MOBILE LEGENDS (" + activePkg + ") sesuai perintah: " + goalText
                        + ". Jalankan radar MOBA cepat: tekan MULAI/MASUK di lobby/matchmaking, lalu bertempur 2-jari (analog + attack + skill1/skill2/skill3 + recall bila HP sekarat)."
                    : "LANGSUNG KENDALIKAN game yang SUDAH TERBUKA (" + activePkg + ") sesuai perintah: " + goalText
                        + ". JANGAN keluar atau restart app! Gunakan mode pro 2-jari (`move_aim`, `move_fire`, `strafe_fire`, `curved_aim`, atau tekan `DEPLOY`/`MULAI` jika di lobby/peta), lalu `calibrate_hud` bila tombol bergeser.";
        } else {
            notifyAgentStep("Mengaktifkan Mode Gaming 120Hz & membersihkan RAM...");
            boostMsg = deviceActions.applyPerformanceMode("gaming");
            agentGoal = "Buka dan mainkan " + goalText
                    + " dengan mode pro 2-jari: gunakan joystick/move_aim/move_fire/strafe_fire atau attack+skill1/skill2/skill3 untuk MOBA agar pergerakan dan kombat mulus tidak kaku, serta kalibrasikan tombol HUD bila perlu.";
        }
        String loopRes = PhoneAgentLoop.runTask(
                agentGoal,
                appContext,
                deviceActions,
                llmClient,
                prefs.getString("gemini_key", ""),
                prefs.getString("openai_key", ""),
                prefs.getString("openai_base", "https://openrouter.ai/api/v1"),
                prefs.getString("openai_model", "nvidia/nemotron-3.5-super-vl:free"),
                AgentLoopEngine.clampMaxSteps(prefs.getInt("agent_max_steps", AgentLoopEngine.DEFAULT_MAX_STEPS)),
                memoryDb,
                this::notifyAgentStep,
                bus.agentCancelled
        );
        return boostMsg + "\n\n**Hasil Pilot Pro Game:**\n" + loopRes;
    }

    private String runAutoTroubleshoot(String problemDesc) {
        notifyAgentStep("Memindai RAM, proses, Shizuku, & pengalaman error...");
        String diag = deviceActions.buildDiagnosticsReport() + "\n\n" + memoryDb.buildLearningReportMarkdown();
        String gKey = prefs.getString("gemini_key", "");
        String oKey = prefs.getString("openai_key", "");
        if (gKey.trim().isEmpty() && oKey.trim().isEmpty()) {
            return diag;
        }
        notifyAgentStep("Mencari akar masalah & solusi otomatis...");
        String json = llmClient.reflectFailureStrategy(
                gKey, oKey,
                prefs.getString("openai_base", "https://openrouter.ai/api/v1"),
                prefs.getString("openai_model", "nvidia/nemotron-3.5-super-vl:free"),
                problemDesc,
                "diagnosa_sistem",
                "Pengguna mengeluhkan: " + problemDesc,
                diag
        );
        StringBuilder out = new StringBuilder(diag);
        try {
            JSONObject obj = new JSONObject(json);
            String cause = obj.optString("rootCause", "").trim();
            String sol = obj.optString("workingSolution", "").trim();
            String retryTool = obj.optString("retryTool", "").trim();
            String retryArg = obj.optString("retryArg", "").trim();
            String advice = obj.optString("advice", "").trim();
            if (!cause.isEmpty() || !advice.isEmpty()) {
                out.append("\n\n### Analisa & Perbaikan Otomatis\n");
                if (!cause.isEmpty()) out.append("- **Akar Masalah:** ").append(cause).append("\n");
                if (!sol.isEmpty()) out.append("- **Solusi Terapkan:** ").append(sol).append("\n");
                if (!advice.isEmpty()) out.append("- **Saran:** ").append(advice).append("\n");
            }
            if (("device_mode".equals(retryTool) || "deep_clean_hp".equals(retryTool)
                    || "clean_cache".equals(retryTool) || "force_stop".equals(retryTool))) {
                notifyAgentStep("Menerapkan perbaikan: " + retryTool + "...");
                String fixOut = executeSingleStep(retryTool, retryArg, "");
                out.append("\n**Tindakan Dijalankan (`").append(retryTool).append("`):**\n").append(fixOut);
            }
            if (!sol.isEmpty()) {
                memoryDb.recordLesson("reflexion", "system", problemDesc, "troubleshoot", cause, sol);
            }
        } catch (Throwable ignored) {
        }
        return out.toString().trim();
    }

    private String recordUserTaughtSkill(String noteRaw) {
        String note = noteRaw == null ? "" : noteRaw.trim();
        if (note.isEmpty()) {
            return "Tuliskan aturan atau skill yang ingin kamu ajarkan, misal: `ajarkan skill baru: saat main delta force utamakan tembak kanan`.";
        }
        String low = note.toLowerCase(Locale.ROOT);
        String pkg = "";
        if (low.contains("delta")) pkg = "com.garena.game.df";
        else if (low.contains("free fire")) pkg = "com.dts.freefireth";
        else if (low.contains("mobile legends") || low.contains("mlbb")) pkg = "com.mobile.legends";
        else if (low.contains("pubg")) pkg = "com.tencent.ig";
        else if (low.contains("whatsapp") || low.contains("wa ")) pkg = "com.whatsapp";
        memoryDb.recordLesson("shortcut", pkg, note, "", "", note);
        return "Skill baru dipelajari & disimpan permanen" + (pkg.isEmpty() ? "" : " untuk `" + pkg + "`") + ":\n> " + note;
    }

    /** Reflexion error recovery: fast Shizuku reconnect on IPC dropout; skip slow post-mortem LLM sermons on interactive UI/game loops. */
    private String attemptReflexionRecovery(String userPrompt, String failedTool, String failedArg, String initialOutput) {
        String lowErr = initialOutput == null ? "" : initialOutput.toLowerCase(Locale.ROOT);
        if (lowErr.contains("429") || lowErr.contains("rate limit") || lowErr.contains("rate-limit")) {
            return initialOutput + "\n\n_(Kuota AI sedang jeda singkat, coba lagi beberapa detik.)_";
        }
        if ((lowErr.contains("shizuku") || lowErr.contains("ipc")) && shizukuBridge.isBinderAlive() && shizukuBridge.hasPermission()) {
            notifyAgentStep("Memulihkan sambungan Shizuku...");
            shizukuBridge.ensureConnectedAsync();
            try { Thread.sleep(300L); } catch (InterruptedException ignored) {}
            String retried = executeSingleStep(failedTool, failedArg, "");
            if (!AgentSkillMemory.detectErrorSignal(failedTool, retried)) {
                memoryDb.recordLesson("reflexion", "system", userPrompt, failedTool, "Binder IPC sempat putus", "Rebind Shizuku lalu eksekusi ulang " + failedTool);
                return retried;
            }
        }
        if ("game_coach_play".equals(failedTool)
                || "ui_agent".equals(failedTool)
                || "screen_vision".equals(failedTool)
                || lowErr.contains("dihentikan")
                || lowErr.contains("dibatalkan")) {
            return initialOutput;
        }

        String gKey = prefs.getString("gemini_key", "");
        String oKey = prefs.getString("openai_key", "");
        if (gKey.trim().isEmpty() && oKey.trim().isEmpty()) {
            return initialOutput;
        }
        notifyAgentStep("Mencari solusi alternatif (Reflexion AI)...");
        String diag = deviceActions.buildStatusSummary();
        String json = llmClient.reflectFailureStrategy(
                gKey, oKey,
                prefs.getString("openai_base", "https://openrouter.ai/api/v1"),
                prefs.getString("openai_model", "nvidia/nemotron-3.5-super-vl:free"),
                userPrompt,
                failedTool + "(" + failedArg + ")",
                initialOutput,
                diag
        );
        try {
            JSONObject obj = new JSONObject(json);
            String cause = obj.optString("rootCause", "").trim();
            String sol = obj.optString("workingSolution", "").trim();
            String retryTool = obj.optString("retryTool", "").trim();
            String retryArg = obj.optString("retryArg", "").trim();
            String advice = obj.optString("advice", "").trim();

            String altOut = "";
            boolean isSafeAlt = !retryTool.isEmpty()
                    && ("open_browser".equals(retryTool) || "web_research".equals(retryTool)
                    || "deep_clean_hp".equals(retryTool) || "clean_cache".equals(retryTool)
                    || "device_mode".equals(retryTool) || ("ui_agent".equals(retryTool) && !sol.isEmpty()));
            if (isSafeAlt && !(retryTool.equals(failedTool) && retryArg.equals(failedArg))) {
                notifyAgentStep("Mencoba solusi alternatif: " + retryTool + "...");
                String argToRun = "ui_agent".equals(retryTool)
                        ? (userPrompt + " (Pakai strategi baru: " + sol + ")")
                        : retryArg;
                altOut = executeSingleStep(retryTool, argToRun, "");
                if (!AgentSkillMemory.detectErrorSignal(retryTool, altOut)) {
                    memoryDb.recordLesson("reflexion", "", userPrompt, failedTool, cause, sol);
                    return altOut + (sol.isEmpty() ? "" : "\n\n_(Dipulihkan otomatis & solusi disimpan ke Otak Belajar: " + sol + ")_");
                }
            }
            if (!sol.isEmpty() || !advice.isEmpty()) {
                return initialOutput + "\n\n**Analisa & Saran Solusi GEANZ:**\n"
                        + (cause.isEmpty() ? "" : "- Penyebab: " + cause + "\n")
                        + (advice.isEmpty() ? "- " + sol : advice);
            }
        } catch (Throwable ignored) {
        }
        return initialOutput;
    }

    private void runStreamingBrainQuery(
            final long seq,
            String displayInput,
            boolean withVoice,
            String mode,
            String imageBase64,
            String imageMime,
            String audioBase64,
            String audioMime
    ) {
        String reply = "Terjadi kesalahan memproses perintah.";
        String engine = "GEANZ Local";
        String usedTool = "local";
        boolean streamedToUi = false;
        bus.agentCancelled.set(false);
        final boolean speakEnabled = withVoice && prefs.getBoolean("voice_reply", true);
        if (!speakEnabled && voiceEngine != null) voiceEngine.stop();
        final int voiceSessionId = speakEnabled ? voiceEngine.beginNewStream() : -1;
        final AtomicBoolean streamStarted = new AtomicBoolean(false);
        final AtomicBoolean streamedAudioStarted = new AtomicBoolean(false);
        final AtomicInteger spokenOffset = new AtomicInteger(0);
        final AtomicReference<String> activeEngine = new AtomicReference<>("GEANZ AI");
        final String currentTimeWindow = CognitiveSkills.describeTimeWindow(Calendar.getInstance().get(Calendar.HOUR_OF_DAY));

        String effectivePrompt = displayInput;
        String effectiveMode = mode == null ? "auto" : mode.trim().toLowerCase(Locale.ROOT);
        GodmodeEngine.ParsedCommand parsedGod = GodmodeEngine.parseCommand(effectivePrompt);
        if (parsedGod.explicitGodmode) {
            effectiveMode = "godmode";
            effectivePrompt = parsedGod.cleanPrompt;
        } else if (effectivePrompt.toLowerCase(Locale.ROOT).startsWith("otak super:")) {
            effectiveMode = "super";
            effectivePrompt = effectivePrompt.substring("otak super:".length()).trim();
        }
        final boolean isGodmode = "godmode".equals(effectiveMode)
                || "council".equals(effectiveMode)
                || "swarm".equals(effectiveMode);

        String lowConfirmCheck = effectivePrompt == null ? "" : effectivePrompt.trim();
        if (CognitiveSkills.isShortConfirmCommand(lowConfirmCheck)
                && !lastSuggestedCommand.isEmpty()
                && (System.currentTimeMillis() - lastSuggestedAtMs) <= 180_000L) {
            String expanded = CognitiveSkills.normalizeSuggestedCommand(lastSuggestedCommand);
            lastSuggestedCommand = "";
            if (!expanded.isEmpty()) {
                effectivePrompt = expanded;
            }
        }

        CognitiveSkills.SkillActivation activeSkill = CognitiveSkills.analyzeSkill(effectivePrompt, effectiveMode, currentTimeWindow);
        String instantLesson = CognitiveSkills.detectUserCorrectionLesson(effectivePrompt);

        try {
            List<CognitiveSkills.UserFact> instantFacts = memoryDb.extractAndSaveUserFacts(effectivePrompt);
            if (!instantFacts.isEmpty()) {
                UiSink ms = uiSink;
                if (ms != null) ms.onMemoriesUpdated(memoryDb.listMemoriesJson("", 30));
            }
            memoryDb.addChatLog("user", displayInput, effectiveMode);
            if (!instantLesson.isEmpty()) {
                memoryDb.upsertSmartMemory(instantLesson, "lesson", 3);
            }
            syncVoiceEngineConfig();
            notifyPhase("thinking");

            boolean hasImg = imageBase64 != null && !imageBase64.isEmpty();
            boolean hasAud = audioBase64 != null && !audioBase64.isEmpty();

            if (!hasImg && !hasAud && ("remote".equals(effectiveMode)
                    || (prefs.getBoolean("remote_enabled", false) && !"research".equals(effectiveMode)
                    && effectivePrompt.toLowerCase(Locale.ROOT).startsWith("di laptop")))) {
                IntentRouter.Route r = IntentRouter.route(effectivePrompt);
                String cmd = "remote_pc".equals(r.tool) ? r.arg : effectivePrompt;
                notifyPhase("executing");
                notifyAgentStep("Mengirim perintah ke Laptop...");
                llmClient.setRemoteTlsPin(prefs.getString("remote_tls_pin", ""));
                LlmClient.ReplyResult rr = llmClient.callRemotePc(
                        prefs.getString("remote_url", ""),
                        prefs.getString("remote_pin", ""),
                        cmd,
                        isGodmode ? "godmode" : "auto"
                );
                String disc1 = llmClient.getLastDiscoveredRemoteUrl();
                if (rr.ok && !disc1.isEmpty() && !disc1.equals(prefs.getString("remote_url", ""))) {
                    prefs.edit().putString("remote_url", disc1).apply();
                }
                if (rr.ok) {
                    String activeRemoteUrl = !disc1.isEmpty() ? disc1 : prefs.getString("remote_url", "");
                    JSONObject syncedProfile = llmClient.syncProfileWithRemotePc(
                            activeRemoteUrl, prefs.getString("remote_pin", ""), memoryDb.exportUserProfileJson());
                    if (syncedProfile != null) {
                        memoryDb.mergeUserProfileJson(syncedProfile);
                    }
                }
                reply = rr.reply;
                engine = rr.engine;
                usedTool = "remote_pc";
            } else if (!hasImg && !hasAud) {
                IntentRouter.Route route = IntentRouter.route(effectivePrompt);
                if ("remote_pc".equals(route.tool) && prefs.getBoolean("remote_enabled", false)) {
                    notifyPhase("executing");
                    notifyAgentStep("Menghubungkan ke Laptop...");
                    llmClient.setRemoteTlsPin(prefs.getString("remote_tls_pin", ""));
                    LlmClient.ReplyResult rr = llmClient.callRemotePc(
                            prefs.getString("remote_url", ""),
                            prefs.getString("remote_pin", ""),
                            route.arg,
                            isGodmode ? "godmode" : "auto"
                    );
                    String disc2 = llmClient.getLastDiscoveredRemoteUrl();
                    if (rr.ok && !disc2.isEmpty() && !disc2.equals(prefs.getString("remote_url", ""))) {
                        prefs.edit().putString("remote_url", disc2).apply();
                    }
                    if (rr.ok) {
                        String activeRemoteUrl = !disc2.isEmpty() ? disc2 : prefs.getString("remote_url", "");
                        JSONObject syncedProfile = llmClient.syncProfileWithRemotePc(
                                activeRemoteUrl, prefs.getString("remote_pin", ""), memoryDb.exportUserProfileJson());
                        if (syncedProfile != null) {
                            memoryDb.mergeUserProfileJson(syncedProfile);
                        }
                    }
                    reply = rr.reply;
                    engine = rr.engine;
                    usedTool = "remote_pc";
                } else if ("smart_briefing".equals(route.tool)) {
                    notifyPhase("executing");
                    notifyAgentStep("Mengumpulkan status HP & notifikasi cepat...");
                    StringBuilder obs = new StringBuilder();
                    obs.append(ProactiveAdvisor.buildLiveSituationSnapshot(appContext, deviceActions)).append("\n\n");
                    obs.append(deviceActions.getAppUsageSummary()).append("\n\n");
                    String lowBrief = effectivePrompt.toLowerCase(Locale.ROOT);
                    if (lowBrief.contains("berita") || lowBrief.contains("news") || lowBrief.contains("dunia")) {
                        String news = WebResearch.fetchLiveResearchContext("berita Indonesia hari ini");
                        if (!news.isEmpty()) obs.append(news);
                    }
                    notifyAgentStep("Menyusun Briefing Kilat...");
                    LlmClient.ReplyResult syn = executeSynthesisWithStreaming(
                            effectivePrompt, obs.toString(), currentTimeWindow,
                            speakEnabled, voiceSessionId, streamStarted, streamedAudioStarted, spokenOffset, activeEngine
                    );
                    streamedToUi = streamStarted.get();
                    reply = syn.ok ? syn.reply : obs.toString();
                    engine = syn.engine;
                    usedTool = "smart_briefing";
                } else if (GodmodeEngine.shouldAllowFastDeviceShortcut(effectiveMode, route.tool)) {
                    notifyPhase("executing");
                    notifyAgentStep("Menjalankan " + route.tool + "...");
                    lastSingleStepEngine = "";
                    String singleOut = executeSingleStep(route.tool, route.arg, "");
                    boolean localAppMiss = ("open_app".equals(route.tool) || "force_stop".equals(route.tool))
                            && singleOut != null && singleOut.contains("tidak ditemukan");
                    if (!localAppMiss) {
                        if (AgentSkillMemory.detectErrorSignal(route.tool, singleOut)
                                && !"agent_brain_stats".equals(route.tool)
                                && !"learn_skill_note".equals(route.tool)) {
                            reply = attemptReflexionRecovery(effectivePrompt, route.tool, route.arg, singleOut);
                        } else {
                            reply = singleOut;
                        }
                        usedTool = route.tool;
                        if (!lastSingleStepEngine.isEmpty()) {
                            engine = lastSingleStepEngine;
                        }
                    } else {
                        String deviceSnapshot = deviceActions.buildStatusSummary()
                                + "\nDaftar aplikasi terpasang di HP: " + deviceActions.listInstalledAppNamesCompact(45);
                        notifyAgentStep("Memahami maksud perintah dengan otak AI...");
                        LlmClient.ReplyResult ai = executeLlmWithLiveStreaming(
                                effectiveMode, effectivePrompt, "", deviceSnapshot, currentTimeWindow,
                                null, null, null, null,
                                speakEnabled, voiceSessionId, streamStarted, streamedAudioStarted, spokenOffset, activeEngine
                        );
                        streamedToUi = streamStarted.get();
                        engine = ai.engine;
                        if (ai.ok && ai.plan != null && !ai.plan.steps.isEmpty()) {
                            streamedToUi = false;
                            PlanExecResult pRes = executeAgentPlanWithObservations(ai, "");
                            usedTool = ai.plan.steps.get(ai.plan.steps.size() - 1).tool;
                            reply = pRes.finalDisplay;
                        } else {
                            reply = ai.ok ? ai.reply : singleOut;
                            usedTool = "llm_chat";
                        }
                    }
                } else {
                    String llmMode = "godmode_council".equals(route.tool) ? "godmode" : effectiveMode;
                    String llmPrompt = "godmode_council".equals(route.tool) ? route.arg : effectivePrompt;
                    final boolean runGodmodeFlow = isGodmode || "godmode".equals(llmMode);
                    String webCtx = "";
                    if ("research".equals(effectiveMode) || LIVE_WEB_SIGNAL.matcher(llmPrompt).find()) {
                        notifyAgentStep("Mencari info & berita live di web...");
                        webCtx = WebResearch.fetchLiveResearchContext(llmPrompt);
                    }
                    String deviceSnapshot = ("super".equals(effectiveMode) || runGodmodeFlow)
                            ? ProactiveAdvisor.buildLiveSituationSnapshot(appContext, deviceActions)
                            : deviceActions.buildStatusSummary() + "\nApp terpasang: "
                            + deviceActions.listInstalledAppNamesCompact(20);
                    String learnedCtx = AgentSkillMemory.buildPromptGuidance(
                            llmPrompt,
                            "",
                            memoryDb.listLessonsForContext(llmPrompt, "", 4),
                            null
                    );
                    if (!learnedCtx.isEmpty()) {
                        deviceSnapshot = deviceSnapshot + "\n" + learnedCtx;
                    }
                    final boolean useBlockingRace = GodmodeEngine.shouldUseBlockingRace(llmMode, displayInput);
                    final boolean useBlockingCritic = GodmodeEngine.shouldRunBlockingCritic(llmMode, displayInput);
                    String raceCleanPrompt = llmPrompt.replaceFirst("^(?i)(?:race|compare)\\s*:\\s*", "").trim();
                    if (raceCleanPrompt.isEmpty()) raceCleanPrompt = llmPrompt;
                    final String finalPrompt = useBlockingRace ? raceCleanPrompt : llmPrompt;
                    notifyAgentStep(useBlockingRace
                            ? "Melombakan Multi-Model (Race)..."
                            : (runGodmodeFlow
                            ? "Berpikir mendalam (Godmode)..."
                            : ("super".equals(effectiveMode)
                            ? "Berpikir mendalam (Otak Super)..."
                            : (activeSkill.shouldEmitSkill ? "Mengaktifkan skill " + activeSkill.skillLabel + "..." : "Menghubungi otak AI..."))));
                    LlmClient.ReplyResult ai = useBlockingRace
                            ? llmClient.askGodmodeRaceOrSingle(
                            prefs.getString("assistant_name", "GEANZ"),
                            prefs.getString("gemini_key", ""),
                            prefs.getString("openai_key", ""),
                            prefs.getString("openai_base", "https://openrouter.ai/api/v1"),
                            prefs.getString("openai_model", "nvidia/nemotron-3.5-super-vl:free"),
                            finalPrompt,
                            memoryDb.buildRelevantMemoryContext(finalPrompt, 10),
                            memoryDb.listRecentChatTurns(8),
                            deviceSnapshot,
                            webCtx,
                            currentTimeWindow,
                            buildUiStreamListener(speakEnabled, voiceSessionId, streamStarted, streamedAudioStarted, spokenOffset, activeEngine)
                    )
                            : executeLlmWithLiveStreaming(
                            llmMode, finalPrompt, webCtx, deviceSnapshot, currentTimeWindow,
                            null, null, null, null,
                            speakEnabled, voiceSessionId, streamStarted, streamedAudioStarted, spokenOffset, activeEngine
                    );
                    streamedToUi = streamStarted.get();
                    engine = ai.engine;
                    if (ai.ok && ai.plan != null && !ai.plan.steps.isEmpty()) {
                        streamedToUi = false;
                        PlanExecResult pRes = executeAgentPlanWithObservations(ai, webCtx);
                        usedTool = ai.plan.steps.get(ai.plan.steps.size() - 1).tool;
                        boolean isInfoObservationTool = "device_status".equals(usedTool)
                                || "read_notifications".equals(usedTool)
                                || "app_usage".equals(usedTool)
                                || "top_apps".equals(usedTool)
                                || "find_large_files".equals(usedTool)
                                || "list_files".equals(usedTool)
                                || "web_research".equals(usedTool)
                                || "read_phone_data".equals(usedTool)
                                || "recall".equals(usedTool);
                        if ((ai.plan.synthesize || "super".equals(effectiveMode) || runGodmodeFlow) && isInfoObservationTool) {
                            notifyAgentStep("Mensintesis rekomendasi terbaik...");
                            streamStarted.set(false);
                            streamedAudioStarted.set(false);
                            spokenOffset.set(0);
                            LlmClient.ReplyResult syn = executeSynthesisWithStreaming(
                                    llmPrompt, pRes.observations, currentTimeWindow,
                                    speakEnabled, voiceSessionId, streamStarted, streamedAudioStarted, spokenOffset, activeEngine
                            );
                            streamedToUi = streamStarted.get();
                            reply = syn.ok ? syn.reply : pRes.finalDisplay;
                            engine = syn.engine;
                        } else {
                            if (AgentSkillMemory.detectErrorSignal(usedTool, pRes.finalDisplay)) {
                                String lastArg = ai.plan.steps.get(ai.plan.steps.size() - 1).arg;
                                reply = attemptReflexionRecovery(llmPrompt, usedTool, lastArg, pRes.finalDisplay);
                            } else {
                                reply = pRes.finalDisplay;
                            }
                        }
                        if (!pRes.verification.allVerified && !reply.contains("Status Verifikasi (Godmode Gate)")) {
                            reply = reply + "\n\n" + pRes.verification.honestyNote;
                        }
                    } else {
                        reply = ai.reply;
                        usedTool = webCtx.isEmpty()
                                ? (runGodmodeFlow ? "godmode_council" : ("super".equals(effectiveMode) ? "super_think" : "llm_chat"))
                                : "web_research";
                    }
                    if (useBlockingCritic && ai.ok && !bus.agentCancelled.get()) {
                        String criticNote = llmClient.critiqueAnswerWithSecondProvider(
                                prefs.getString("assistant_name", "GEANZ"),
                                prefs.getString("gemini_key", ""),
                                prefs.getString("openai_key", ""),
                                prefs.getString("openai_base", "https://openrouter.ai/api/v1"),
                                prefs.getString("openai_model", "nvidia/nemotron-3.5-super-vl:free"),
                                engine,
                                llmPrompt,
                                reply
                        );
                        if (!criticNote.isEmpty()) {
                            reply = reply + criticNote;
                        }
                    }
                }
            } else {
                notifyAgentStep(hasAud ? "Memahami suara HD dengan Gemini..." : "Menganalisa gambar dengan Gemini Vision...");
                String mediaPrompt = hasAud ? "" : (effectivePrompt.equals("[Analisa Foto]") ? "" : effectivePrompt.replace(" [+Foto]", ""));
                LlmClient.ReplyResult ai = executeLlmWithLiveStreaming(
                        effectiveMode, mediaPrompt, "", deviceActions.buildStatusSummary(), currentTimeWindow,
                        imageBase64, imageMime, audioBase64, audioMime,
                        speakEnabled, voiceSessionId, streamStarted, streamedAudioStarted, spokenOffset, activeEngine
                );
                streamedToUi = streamStarted.get();
                engine = ai.engine;
                if (ai.ok && ai.plan != null && !ai.plan.steps.isEmpty()) {
                    streamedToUi = false;
                    PlanExecResult pRes = executeAgentPlanWithObservations(ai, "");
                    reply = pRes.finalDisplay;
                    usedTool = ai.plan.steps.get(ai.plan.steps.size() - 1).tool;
                } else {
                    reply = ai.reply;
                    usedTool = hasAud ? "hd_audio" : "vision";
                }
            }
        } catch (Exception ex) {
            reply = "Terjadi kendala: " + ex.getMessage();
            engine = "System";
        }

        if (bus.agentCancelled.get() || seq != commandSeq.get()) {
            notifyPhase("idle");
            if (seq == commandSeq.get()) {
                emitCancelledResult("Tugas dihentikan.");
            }
            return;
        }

        CognitiveSkills.ParsedReply parsed = CognitiveSkills.extractSuggestions(reply);
        String cleanReply = parsed.cleanMarkdown.isEmpty() ? reply : parsed.cleanMarkdown;
        List<CognitiveSkills.SuggestionChip> chips = activeSkill.allowSuggestionChips || !"llm_chat".equals(usedTool)
                ? parsed.suggestions
                : new ArrayList<>();
        if (chips.isEmpty() && (activeSkill.allowSuggestionChips || !"llm_chat".equals(usedTool))) {
            chips = CognitiveSkills.suggestAfterTool(usedTool, cleanReply);
        }
        if (!chips.isEmpty()) {
            lastSuggestedCommand = chips.get(0).command;
            lastSuggestedAtMs = System.currentTimeMillis();
        } else if (!"llm_chat".equals(usedTool) && !"read_notifications".equals(usedTool)) {
            lastSuggestedCommand = "";
        }

        memoryDb.addChatLog("assistant", cleanReply, engine);

        try {
            JSONArray suggArr = new JSONArray();
            for (CognitiveSkills.SuggestionChip ch : chips) {
                JSONObject o = new JSONObject();
                o.put("label", ch.label);
                o.put("command", ch.command);
                suggArr.put(o);
            }
            JSONObject res = new JSONObject();
            res.put("reply", cleanReply);
            res.put("engine", engine);
            res.put("skillName", activeSkill.skillName);
            res.put("skillLabel", activeSkill.skillLabel);
            res.put("tool", usedTool);
            res.put("streamed", streamedToUi);
            res.put("suggestions", suggArr);
            res.put("memories", memoryDb.listMemoriesJson("", 30));
            UiSink s = uiSink;
            if (s != null) s.onCommandResult(res);
        } catch (Exception ignored) {
        }

        bus.publishCommandFinished(displayInput, cleanReply, engine, usedTool);
        maybeDistillMemoryAsync(effectivePrompt, cleanReply);
        emitProactiveBannerAsync();

        if (speakEnabled) {
            if (streamedAudioStarted.get()) {
                int cursor = spokenOffset.get();
                if (cursor < cleanReply.length()) {
                    String tail = cleanReply.substring(cursor).trim();
                    if (!tail.isEmpty()) {
                        for (String seg : EdgeDrm.splitSpeechSentences(tail, 260)) {
                            if (!seg.trim().isEmpty()) {
                                voiceEngine.enqueueSentence(voiceSessionId, seg);
                            }
                        }
                    }
                }
            } else {
                voiceEngine.speakFull(cleanReply);
            }
        } else {
            notifyPhase("idle");
        }
    }

    private void maybeDistillMemoryAsync(String userPrompt, String cleanReply) {
        if (userPrompt == null || userPrompt.trim().length() < 8 || userPrompt.startsWith("[")) return;
        long now = System.currentTimeMillis();
        if (now - lastDistillMs < 6_000L) return;
        final String gKey = prefs.getString("gemini_key", "");
        final String oKey = prefs.getString("openai_key", "");
        final String oBase = prefs.getString("openai_base", "https://openrouter.ai/api/v1");
        if (gKey.trim().isEmpty() && oKey.trim().isEmpty()
                && !LlmProtocol.isAllowedLocalLlmEndpoint(LlmProtocol.normalizeBaseUrl(oBase))) return;
        lastDistillMs = now;
        executor.execute(() -> {
            try {
                String jsonStr = llmClient.distillDurableMemory(
                        gKey,
                        prefs.getString("openai_key", ""),
                        prefs.getString("openai_base", "https://openrouter.ai/api/v1"),
                        prefs.getString("openai_model", "nvidia/nemotron-3.5-super-vl:free"),
                        userPrompt,
                        cleanReply
                );
                JSONObject obj = new JSONObject(jsonStr);
                if (obj.optBoolean("save", false)) {
                    String content = obj.optString("content", "").trim();
                    String tag = obj.optString("tag", "auto");
                    int imp = obj.optInt("importance", 2);
                    if (!content.isEmpty()) {
                        memoryDb.upsertSmartMemory(content, tag, imp);
                        UiSink s = uiSink;
                        if (s != null) s.onMemoriesUpdated(memoryDb.listMemoriesJson("", 30));
                    }
                }
            } catch (Throwable ignored) {
            }
        });
    }

    private static final class PlanExecResult {
        final String finalDisplay;
        final String observations;
        final GodmodeEngine.VerificationReport verification;

        PlanExecResult(String finalDisplay, String observations, GodmodeEngine.VerificationReport verification) {
            this.finalDisplay = finalDisplay;
            this.observations = observations;
            this.verification = verification;
        }
    }

    private PlanExecResult executeAgentPlanWithObservations(LlmClient.ReplyResult ai, String initialPrev) {
        notifyPhase("executing");
        String prev = initialPrev;
        StringBuilder trace = new StringBuilder();
        StringBuilder obs = new StringBuilder();
        List<String> executedTools = new ArrayList<>();
        List<String> executedOutputs = new ArrayList<>();
        List<String> displayParts = new ArrayList<>();
        int limit = Math.min(AgentLoopEngine.MAX_PLAN_TOOLS, ai.plan.steps.size());
        List<String> planTools = new ArrayList<>(limit);
        List<String> planArgs = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            AgentPlan.Step st = ai.plan.steps.get(i);
            planTools.add(st.tool);
            planArgs.add(st.arg);
        }
        int parallelPrefix = GodmodeEngine.countLeadingParallelSafeReads(planTools, planArgs);
        if (parallelPrefix >= 2 && !bus.agentCancelled.get()) {
            notifyAgentStep("Riset paralel " + parallelPrefix + " alat sekaligus...");
            List<Future<String>> futures = new ArrayList<>(parallelPrefix);
            ExecutorService readPool = Executors.newFixedThreadPool(Math.min(4, parallelPrefix));
            try {
                for (int idx = 0; idx < parallelPrefix; idx++) {
                    final AgentPlan.Step st = ai.plan.steps.get(idx);
                    futures.add(readPool.submit(() -> executeSingleStep(st.tool, st.arg, initialPrev)));
                }
                for (int idx = 0; idx < parallelPrefix; idx++) {
                    AgentPlan.Step st = ai.plan.steps.get(idx);
                    String stepOut;
                    try {
                        stepOut = futures.get(idx).get(20L, TimeUnit.SECONDS);
                    } catch (java.util.concurrent.TimeoutException tex) {
                        stepOut = "Timeout 20s saat membaca " + st.tool + ".";
                    } catch (Throwable ex) {
                        stepOut = "Error " + st.tool + ": " + ex.getMessage();
                    }
                    if (stepOut == null) stepOut = "";
                    executedTools.add(st.tool);
                    executedOutputs.add(stepOut);
                    obs.append("[Alat ").append(st.tool).append("]:\n").append(stepOut.isEmpty() ? "(selesai)" : stepOut).append("\n\n");
                    if (!stepOut.trim().isEmpty()) {
                        prev = stepOut;
                        if (!displayParts.contains(stepOut.trim())) {
                            displayParts.add(stepOut.trim());
                        }
                    }
                }
            } finally {
                readPool.shutdownNow();
            }
        } else {
            parallelPrefix = 0;
        }
        for (int idx = parallelPrefix; idx < limit; idx++) {
            if (bus.agentCancelled.get()) {
                obs.append("[Dihentikan oleh pengguna di langkah ").append(idx + 1).append("]\n");
                break;
            }
            AgentPlan.Step st = ai.plan.steps.get(idx);
            notifyAgentStep("Langkah " + (idx + 1) + "/" + limit + ": " + st.tool);
            String stepOut = executeSingleStep(st.tool, st.arg, prev);
            executedTools.add(st.tool);
            executedOutputs.add(stepOut);
            obs.append("[Alat ").append(st.tool).append("]:\n").append(stepOut.isEmpty() ? "(selesai)" : stepOut).append("\n\n");
            if (!stepOut.trim().isEmpty()) {
                prev = stepOut;
                if (!displayParts.contains(stepOut.trim())) {
                    displayParts.add(stepOut.trim());
                }
            }
        }
        for (String p : displayParts) {
            if (trace.length() > 0) trace.append("\n\n");
            trace.append(p);
        }
        String disp = trace.length() > 0 ? trace.toString() : (!prev.isEmpty() ? prev : ai.reply);
        GodmodeEngine.VerificationReport report = GodmodeEngine.verifyPlanObservations(executedTools, executedOutputs);
        return new PlanExecResult(disp, obs.toString().trim(), report);
    }

    private LlmClient.ReplyResult executeSynthesisWithStreaming(
            String originalRequest,
            String observationsText,
            String timeWindow,
            boolean speakEnabled,
            int voiceSessionId,
            AtomicBoolean streamStarted,
            AtomicBoolean streamedAudioStarted,
            AtomicInteger spokenOffset,
            AtomicReference<String> activeEngine
    ) {
        return llmClient.synthesizeObservationsStreaming(
                prefs.getString("assistant_name", "GEANZ"),
                prefs.getString("gemini_key", ""),
                prefs.getString("openai_key", ""),
                prefs.getString("openai_base", "https://openrouter.ai/api/v1"),
                prefs.getString("openai_model", "nvidia/nemotron-3.5-super-vl:free"),
                originalRequest,
                observationsText,
                memoryDb.buildRelevantMemoryContext(originalRequest, 6),
                timeWindow,
                buildUiStreamListener(speakEnabled, voiceSessionId, streamStarted, streamedAudioStarted, spokenOffset, activeEngine)
        );
    }

    private LlmClient.ReplyResult executeLlmWithLiveStreaming(
            String mode,
            String prompt,
            String webCtx,
            String deviceSnapshot,
            String timeWindow,
            String imageBase64,
            String imageMime,
            String audioBase64,
            String audioMime,
            boolean speakEnabled,
            int voiceSessionId,
            AtomicBoolean streamStarted,
            AtomicBoolean streamedAudioStarted,
            AtomicInteger spokenOffset,
            AtomicReference<String> activeEngine
    ) {
        return llmClient.askBrainStreamingMultiTurn(
                prefs.getString("assistant_name", "GEANZ"),
                prefs.getString("gemini_key", ""),
                prefs.getString("openai_key", ""),
                prefs.getString("openai_base", "https://openrouter.ai/api/v1"),
                prefs.getString("openai_model", "nvidia/nemotron-3.5-super-vl:free"),
                mode,
                prompt,
                memoryDb.buildRelevantMemoryContext(prompt, 10),
                "",
                memoryDb.listRecentChatTurns(8),
                deviceSnapshot,
                webCtx,
                timeWindow,
                imageBase64,
                imageMime,
                audioBase64,
                audioMime,
                buildUiStreamListener(speakEnabled, voiceSessionId, streamStarted, streamedAudioStarted, spokenOffset, activeEngine)
        );
    }

    private LlmClient.StreamListener buildUiStreamListener(
            boolean speakEnabled,
            int voiceSessionId,
            AtomicBoolean streamStarted,
            AtomicBoolean streamedAudioStarted,
            AtomicInteger spokenOffset,
            AtomicReference<String> activeEngine
    ) {
        return new LlmClient.StreamListener() {
            @Override
            public void onEngineSelected(String eng) {
                activeEngine.set(eng);
            }

            @Override
            public void onTextDelta(String delta, String accumulated) {
                String visible = accumulated.replaceAll("\\[\\[SARAN[^\\]]*\\]?\\]?", "").trim();
                if (visible.isEmpty()) return;
                if (streamStarted.compareAndSet(false, true)) {
                    UiSink s = uiSink;
                    if (s != null) s.onStreamStart(activeEngine.get(), visible);
                } else {
                    UiSink s = uiSink;
                    if (s != null) s.onStreamChunk(visible);
                }

                if (speakEnabled && voiceSessionId > 0 && !visible.contains("```")) {
                    int cursor = spokenOffset.get();
                    if (visible.length() - cursor >= 28) {
                        int cut = -1;
                        for (int i = cursor + 20; i <= visible.length(); i++) {
                            char c = visible.charAt(i - 1);
                            if (c == '.' || c == '!' || c == '?' || c == '\n') {
                                cut = i;
                            }
                        }
                        if (cut > cursor && spokenOffset.compareAndSet(cursor, cut)) {
                            String seg = visible.substring(cursor, cut).trim();
                            if (!seg.isEmpty()) {
                                streamedAudioStarted.set(true);
                                voiceEngine.enqueueSentence(voiceSessionId, seg);
                            }
                        }
                    }
                }
            }
        };
    }
}
