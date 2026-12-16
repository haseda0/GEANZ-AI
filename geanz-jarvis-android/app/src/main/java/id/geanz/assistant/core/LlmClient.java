package id.geanz.assistant.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import id.geanz.assistant.data.MemoryDb;
import okhttp3.Call;
import okhttp3.Dns;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

public final class LlmClient {

    private static final String[] GEMINI_MODELS = {
            "gemini-3.5-flash-lite",
            "gemini-3-flash-preview",
            "gemini-3.1-flash-lite",
            "gemini-3.5-flash"
    };

    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=utf-8");

    private final OkHttpClient sharedClient;
    private final OkHttpClient publicClient;
    private final OkHttpClient localLlmClient;
    private final ConcurrentHashMap<String, Long> geminiKeyCooldowns = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> geminiModelCooldowns = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> openaiModelCooldowns = new ConcurrentHashMap<>();
    private final AtomicBoolean requestCancelled = new AtomicBoolean(false);
    private final AtomicReference<Call> activeCall = new AtomicReference<>();
    private volatile String backupGeminiKeysCsv = "";
    private volatile long openaiCooldownUntilMs = 0L;
    private volatile String remoteTlsPin = "";
    private volatile String pinnedClientHex = "";
    private volatile OkHttpClient pinnedRemoteClient;
    private volatile String lastRemoteError = "";

    public LlmClient() {
        this.sharedClient = new OkHttpClient.Builder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(24, TimeUnit.SECONDS)
                .writeTimeout(12, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build();
        this.publicClient = this.sharedClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .dns(hostname -> {
                    List<InetAddress> all = Dns.SYSTEM.lookup(hostname);
                    List<InetAddress> pub = new ArrayList<>(all.size());
                    for (InetAddress addr : all) {
                        if (!LlmProtocol.isDisallowedInetAddress(addr)) {
                            pub.add(addr);
                        }
                    }
                    if (pub.isEmpty()) {
                        throw new UnknownHostException("Blocked non-public host resolution: " + hostname);
                    }
                    return pub;
                })
                .build();
        this.localLlmClient = this.sharedClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
    }

    public void setBackupGeminiKeys(String backupCsv) {
        this.backupGeminiKeysCsv = backupCsv == null ? "" : backupCsv.trim();
    }

    public synchronized void setRemoteTlsPin(String pin) {
        String norm = normalizeSha256Pin(pin);
        if (!norm.equals(this.remoteTlsPin)) {
            this.remoteTlsPin = norm;
            this.pinnedClientHex = "";
            this.pinnedRemoteClient = null;
        }
    }

    public String getRemoteTlsPin() {
        return remoteTlsPin;
    }

    public String getLastRemoteError() {
        return lastRemoteError;
    }

    /** Normalizes a SHA-256 fingerprint (`sha256/...`, colons, lowercase) into 64 uppercase hex chars. */
    public static String normalizeSha256Pin(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim();
        if (cleaned.toLowerCase(Locale.ROOT).startsWith("sha256/")) {
            cleaned = cleaned.substring(7);
        } else if (cleaned.toLowerCase(Locale.ROOT).startsWith("sha256:")) {
            cleaned = cleaned.substring(7);
        }
        StringBuilder hex = new StringBuilder(64);
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')) {
                hex.append(Character.toUpperCase(c));
            }
        }
        return hex.length() == 64 ? hex.toString() : "";
    }

    /** Computes lowercase hex SHA-256 digest of a DER-encoded X.509 certificate. */
    public static String extractLeafSha256Pin(X509Certificate cert) {
        if (cert == null) return "";
        try {
            return sha256Hex(cert.getEncoded());
        } catch (Exception e) {
            return "";
        }
    }

    /** Extracts stable SPKI SHA-256 pin surviving SAN/IP certificate rotation with the same keypair. */
    public static String extractSpkiSha256Pin(X509Certificate cert) {
        if (cert == null || cert.getPublicKey() == null) return "";
        try {
            byte[] spki = cert.getPublicKey().getEncoded();
            return spki == null ? "" : sha256Hex(spki);
        } catch (Exception e) {
            return "";
        }
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : digest) {
            sb.append(String.format(Locale.US, "%02X", b & 0xFF));
        }
        return sb.toString();
    }

    private static boolean matchesLeafOrSpkiPin(X509Certificate leaf, byte[] expectedDigest) {
        if (leaf == null || expectedDigest == null || expectedDigest.length != 32) return false;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] leafHash = md.digest(leaf.getEncoded());
            if (MessageDigest.isEqual(leafHash, expectedDigest)) return true;
            if (leaf.getPublicKey() != null && leaf.getPublicKey().getEncoded() != null) {
                byte[] spkiHash = md.digest(leaf.getPublicKey().getEncoded());
                return MessageDigest.isEqual(spkiHash, expectedDigest);
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static byte[] hexToBytes(String hex) {
        int len = hex.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            int hi = Character.digit(hex.charAt(i), 16);
            int lo = Character.digit(hex.charAt(i + 1), 16);
            if (hi < 0 || lo < 0) return new byte[0];
            out[i / 2] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private OkHttpClient buildFailClosedRemoteClient(int connectMs, int readMs, String message) {
        try {
            X509TrustManager rejectAll = new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                    throw new CertificateException(message);
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                    throw new CertificateException(message);
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            };
            SSLContext sslCtx = SSLContext.getInstance("TLS");
            sslCtx.init(null, new TrustManager[]{rejectAll}, null);
            return sharedClient.newBuilder()
                    .sslSocketFactory(sslCtx.getSocketFactory(), rejectAll)
                    .hostnameVerifier((h, s) -> false)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
                    .readTimeout(readMs, TimeUnit.MILLISECONDS)
                    .writeTimeout(15, TimeUnit.SECONDS)
                    .build();
        } catch (Exception ignored) {
            return sharedClient;
        }
    }

    private synchronized OkHttpClient getRemotePcClient(int connectMs, int readMs) {
        String pinHex = remoteTlsPin;
        final byte[] expectedDigest = pinHex.isEmpty() ? new byte[0] : hexToBytes(pinHex);
        if (pinHex.isEmpty() || expectedDigest.length != 32) {
            return buildFailClosedRemoteClient(connectMs, readMs,
                    "TLS Pin SHA-256 Laptop belum diisi atau format pin tidak valid.");
        }
        if (pinnedRemoteClient != null && pinHex.equals(pinnedClientHex)) {
            return pinnedRemoteClient.newBuilder()
                    .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
                    .readTimeout(readMs, TimeUnit.MILLISECONDS)
                    .build();
        }
        try {
            X509TrustManager pinnedTm = new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                    throw new CertificateException("Client auth unsupported");
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                    if (chain == null || chain.length == 0) {
                        throw new CertificateException("Rantai sertifikat TLS kosong");
                    }
                    X509Certificate leaf = chain[0];
                    leaf.checkValidity();
                    if (!matchesLeafOrSpkiPin(leaf, expectedDigest)) {
                        throw new CertificateException("SHA-256 TLS pin sertifikat laptop tidak cocok");
                    }
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            };
            SSLContext sslCtx = SSLContext.getInstance("TLS");
            sslCtx.init(null, new TrustManager[]{pinnedTm}, null);
            HostnameVerifier sanVerifier = (hostname, session) -> verifySanHostname(hostname, session);
            OkHttpClient built = sharedClient.newBuilder()
                    .sslSocketFactory(sslCtx.getSocketFactory(), pinnedTm)
                    .hostnameVerifier(sanVerifier)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
                    .readTimeout(readMs, TimeUnit.MILLISECONDS)
                    .writeTimeout(15, TimeUnit.SECONDS)
                    .build();
            this.pinnedRemoteClient = built;
            this.pinnedClientHex = pinHex;
            return built;
        } catch (Exception e) {
            return buildFailClosedRemoteClient(connectMs, readMs, "Gagal membuat TLS pinned client");
        }
    }

    private static boolean verifySanHostname(String hostname, SSLSession session) {
        if (hostname == null || hostname.trim().isEmpty() || session == null) return false;
        String hostNorm = hostname.trim().toLowerCase(Locale.ROOT);
        if (hostNorm.startsWith("[") && hostNorm.endsWith("]")) {
            hostNorm = hostNorm.substring(1, hostNorm.length() - 1);
        }
        try {
            Certificate[] certs = session.getPeerCertificates();
            if (certs == null || certs.length == 0 || !(certs[0] instanceof X509Certificate)) {
                return false;
            }
            X509Certificate leaf = (X509Certificate) certs[0];
            Collection<List<?>> sans = leaf.getSubjectAlternativeNames();
            if (sans == null) return false;
            InetAddress expectedIp = null;
            boolean isLiteralIp = hostNorm.matches("^[0-9.]+$") || hostNorm.contains(":");
            if (isLiteralIp) {
                try {
                    expectedIp = InetAddress.getByName(hostNorm);
                } catch (Exception ignored) {
                    expectedIp = null;
                }
            }
            for (List<?> entry : sans) {
                if (entry == null || entry.size() < 2) continue;
                Object typeObj = entry.get(0);
                Object valObj = entry.get(1);
                if (!(typeObj instanceof Integer) || !(valObj instanceof String)) continue;
                int sanType = (Integer) typeObj;
                String sanVal = ((String) valObj).trim().toLowerCase(Locale.ROOT);
                if (sanType == 7 && expectedIp != null) {
                    try {
                        InetAddress sanIp = InetAddress.getByName(sanVal);
                        if (expectedIp.equals(sanIp)) return true;
                    } catch (Exception ignored) {
                    }
                } else if (sanType == 2 && !isLiteralIp && sanVal.equals(hostNorm)) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    public OkHttpClient getSharedHttpClient() {
        return sharedClient;
    }

    public void cancelActiveRequests() {
        requestCancelled.set(true);
        Call c = activeCall.getAndSet(null);
        if (c != null) {
            try { c.cancel(); } catch (Throwable ignored) {}
        }
    }

    public void resetCancelFlag() {
        requestCancelled.set(false);
    }

    /** Package-private hook for testing cooldown expiry/preservation safely. */
    void markModelCooldownForTest(String key, String model, long durationMs) {
        geminiModelCooldowns.put(key + "|" + model, System.currentTimeMillis() + durationMs);
    }

    boolean isModelCoolingForTest(String key, String model) {
        Long until = geminiModelCooldowns.get(key + "|" + model);
        return until != null && until > System.currentTimeMillis();
    }

    void purgeExpiredCooldowns(long nowMs) {
        geminiKeyCooldowns.entrySet().removeIf(e -> e.getValue() <= nowMs);
        geminiModelCooldowns.entrySet().removeIf(e -> e.getValue() <= nowMs);
        openaiModelCooldowns.entrySet().removeIf(e -> e.getValue() <= nowMs);
    }

    public interface StreamListener {
        void onEngineSelected(String engine);
        void onTextDelta(String delta, String accumulated);
    }

    public static final class ReplyResult {
        public final boolean ok;
        public final String reply;
        public final String engine;
        public final String tool;
        public final String arg;
        public final AgentPlan plan;
        public final String skillName;
        public final String skillLabel;

        public ReplyResult(boolean ok, String reply, String engine, String tool, String arg, AgentPlan plan) {
            this(ok, reply, engine, tool, arg, plan, "", "");
        }

        public ReplyResult(
                boolean ok,
                String reply,
                String engine,
                String tool,
                String arg,
                AgentPlan plan,
                String skillName,
                String skillLabel
        ) {
            this.ok = ok;
            this.reply = reply;
            this.engine = engine;
            this.tool = tool;
            this.arg = arg;
            this.plan = plan;
            this.skillName = skillName == null ? "" : skillName;
            this.skillLabel = skillLabel == null ? "" : skillLabel;
        }
    }

    public ReplyResult askBrain(
            String assistantName,
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            String prompt,
            String memoryCtx,
            String historyCtx,
            String deviceCtx,
            String webContext,
            String imageBase64,
            String imageMime
    ) {
        return askBrainStreaming(
                assistantName, geminiKey, openaiKey, openaiBaseUrl, openaiModel, "auto",
                prompt, memoryCtx, historyCtx, deviceCtx, webContext, "",
                imageBase64, imageMime, null, null, null
        );
    }

    public ReplyResult askBrainStreaming(
            String assistantName,
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            String mode,
            String prompt,
            String memoryCtx,
            String historyCtx,
            String deviceCtx,
            String webContext,
            String timeWindow,
            String imageBase64,
            String imageMime,
            String audioBase64,
            String audioMime,
            StreamListener streamListener
    ) {
        return askBrainStreamingMultiTurn(
                assistantName, geminiKey, openaiKey, openaiBaseUrl, openaiModel, mode,
                prompt, memoryCtx, historyCtx, null, deviceCtx, webContext, timeWindow,
                imageBase64, imageMime, audioBase64, audioMime, streamListener
        );
    }

    public ReplyResult askBrainStreamingMultiTurn(
            String assistantName,
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            String mode,
            String prompt,
            String memoryCtx,
            String historyCtx,
            List<MemoryDb.ChatTurn> historyTurns,
            String deviceCtx,
            String webContext,
            String timeWindow,
            String imageBase64,
            String imageMime,
            String audioBase64,
            String audioMime,
            StreamListener streamListener
    ) {
        CognitiveSkills.SkillActivation act = CognitiveSkills.analyzeSkill(prompt, mode, timeWindow);
        String sysPrompt = CognitiveSkills.buildAssistantSystemPrompt(assistantName, act, deviceCtx, memoryCtx, historyCtx, webContext);
        GodmodeEngine.Tier tier = GodmodeEngine.classifyTier(prompt, mode);
        boolean isGodmode = "godmode".equalsIgnoreCase(mode)
                || "council".equalsIgnoreCase(mode)
                || "swarm".equalsIgnoreCase(mode)
                || GodmodeEngine.parseCommand(prompt).explicitGodmode;
        boolean isSuper = "super".equalsIgnoreCase(mode) || isGodmode;
        boolean explicitDeepCouncil = GodmodeEngine.shouldRunBlockingCritic(mode, prompt);
        boolean fastNoThink = GodmodeEngine.shouldDisableThinking(tier, !explicitDeepCouncil, false);
        float tunedTemp = GodmodeEngine.autoTuneTemperature(prompt, tier, act.temperature);
        int maxTokens = isGodmode ? 1800 : (isSuper ? 1400 : 520);
        ReplyResult out = dispatchLlmStreamingMultiTurn(
                geminiKey, openaiKey, openaiBaseUrl, openaiModel,
                sysPrompt, prompt, historyTurns, imageBase64, imageMime, audioBase64, audioMime,
                true, tunedTemp, fastNoThink, tier, maxTokens, streamListener
        );
        return new ReplyResult(out.ok, out.reply, out.engine, out.tool, out.arg, out.plan, act.skillName, act.skillLabel);
    }

    /** ReAct Phase-2 Synthesis: turns real tool outputs into executive recommendations + proactive pills. */
    public ReplyResult synthesizeObservationsStreaming(
            String assistantName,
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            String originalRequest,
            String observationsText,
            String memoryCtx,
            String timeWindow,
            StreamListener streamListener
    ) {
        String sysPrompt = CognitiveSkills.buildSynthesisSystemPrompt(assistantName, timeWindow);
        String userMsg = "PERMINTAAN PENGGUNA: " + originalRequest
                + (memoryCtx == null || memoryCtx.isEmpty() ? "" : "\n\n" + memoryCtx)
                + "\n\n=== HASIL OBSERVASI NYATA DARI ALAT HP & WEB ===\n" + observationsText;
        return dispatchLlmStreamingMultiTurn(
                geminiKey, openaiKey, openaiBaseUrl, openaiModel,
                sysPrompt, userMsg, null, null, null, null, null, false, 0.4f, true, 520, streamListener
        );
    }

    /** Ultra-light text generation with thinkingBudget=0 for <1s chat replies and drafts. */
    public ReplyResult generateFastText(
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            String sysPrompt,
            String prompt,
            int maxTokens
    ) {
        return dispatchLlmStreamingMultiTurn(
                geminiKey, openaiKey, openaiBaseUrl, openaiModel,
                sysPrompt, prompt, null, null, null, null, null, false, 0.45f, true,
                Math.max(80, Math.min(480, maxTokens)), null
        );
    }

    /** Mem0-style background reflection/fact extractor returning JSON {save, content, tag, importance}. */
    public String distillDurableMemory(
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            String userMessage,
            String assistantReply
    ) {
        String sysPrompt = "Kamu adalah modul Memori Kognitif AI (gaya Mem0/Letta). Tugasmu HANYA mengekstrak fakta/preferensi/kebiasaan/pelajaran JANGKA PANJANG yang berharga tentang pengguna (misal: profesi, proyek, kontak orang dekat, kebiasaan jam tidur/kerja, preferensi gaya jawaban, pelajaran dari koreksi pengguna).\n"
                + "JANGAN pernah menyimpan sapaan biasa ('halo', 'apa kabar'), pertanyaan umum satu kali, status baterai sesaat, kata umpatan kasar, nama kontak lawan bicara (mis. Budi/Andi) sebagai nama user, sarkasme, atau nama pengguna baru jika user tidak secara eksplisit memperkenalkan diri ('namaku ...' / 'panggil aku ...').\n"
                + "Balas HANYA JSON valid satu baris:\n"
                + "{\"save\":true,\"content\":\"ringkasan fakta 1 kalimat\",\"tag\":\"fact|preference|routine|lesson\",\"importance\":2} atau {\"save\":false}";
        String msg = "User: " + userMessage + "\nAssistant: " + (assistantReply.length() > 350 ? assistantReply.substring(0, 350) : assistantReply);
        ReplyResult res = dispatchLlmStreamingMultiTurn(
                geminiKey, openaiKey, openaiBaseUrl, openaiModel,
                sysPrompt, msg, null, null, null, null, null, false, 0.2f, true, 160, null
        );
        return res.ok ? LlmProtocol.extractJsonPayload(res.reply) : "{\"save\":false}";
    }

    public ReplyResult askPlainText(
            String assistantName,
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            String instruction,
            String sourceMaterial
    ) {
        String sysPrompt = "Kamu adalah " + assistantName + ", asisten AI cerdas milik pengguna. "
                + "Tulis jawaban atau ringkasan dalam Bahasa Indonesia yang akurat, padat, alami dibaca suara, dan rapi.";
        String userMsg = instruction + "\n\nMateri Sumber:\n" + sourceMaterial;
        return dispatchLlmStreamingMultiTurn(
                geminiKey, openaiKey, openaiBaseUrl, openaiModel,
                sysPrompt, userMsg, null, null, null, null, null, false, 0.35f, true, 650, null
        );
    }

    public String planUiAgentStep(
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            String goal,
            int step,
            int maxSteps,
            int screenW,
            int screenH,
            String activePkg,
            String uiTree,
            List<String> history,
            String screenImageBase64
    ) {
        return planUiAgentStep(
                geminiKey, openaiKey, openaiBaseUrl, openaiModel,
                goal, step, maxSteps, screenW, screenH,
                activePkg, uiTree, history, "", screenImageBase64
        );
    }

    public String planUiAgentStep(
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            String goal,
            int step,
            int maxSteps,
            int screenW,
            int screenH,
            String activePkg,
            String uiTree,
            List<String> history,
            String loopWarningHint,
            String screenImageBase64
    ) {
        return planUiAgentStep(
                geminiKey, openaiKey, openaiBaseUrl, openaiModel,
                goal, step, maxSteps, screenW, screenH,
                activePkg, uiTree, history, loopWarningHint, "", screenImageBase64
        );
    }

    public String planUiAgentStep(
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            String goal,
            int step,
            int maxSteps,
            int screenW,
            int screenH,
            String activePkg,
            String uiTree,
            List<String> history,
            String loopWarningHint,
            String learnedGuidance,
            String screenImageBase64
    ) {
        String orientationHint = screenW > screenH ? "LANDSCAPE (" + screenW + "x" + screenH + ")" : "PORTRAIT (" + screenW + "x" + screenH + ")";
        String sysPrompt = "Kamu adalah agen otomasi layar & pilot Pro Gaming Android 2-jari presisi tinggi (Mobile-Agent-E / DroidRun Dual-Touch).\n"
                + "Orientasi & resolusi layar SAAT INI: " + orientationHint + ". Anggaran: hingga " + maxSteps + " langkah.\n"
                + "Balas HANYA JSON tunggal valid (tanpa teks tambahan).\n"
                + "Format 1 aksi:\n"
                + "{\"action\":\"tap_text|tap_xy|double_tap|long_press|hold|swipe|drag|joystick|curved_aim|move_aim|move_fire|strafe_fire|multi_tap|burst|calibrate_hud|type|type_and_send|enter|scroll|back|home|recents|notifications|quick_settings|open_app|open_browser|device_mode|wait|done|fail\","
                + "\"target\":\"teks/arah/app/hud_spec\",\"text\":\"teks\",\"x\":-1,\"y\":-1,\"x2\":-1,\"y2\":-1,\"rx\":-1,\"ry\":-1,\"rx2\":-1,\"ry2\":-1,\"rx3\":-1,\"ry3\":-1,\"rx4\":-1,\"ry4\":-1,\"duration\":0,\"repeat\":1,\"reason\":\"alasan_singkat_indonesia\"}\n"
                + "Format micro-batch cepat (maksimal 4 aksi beruntun):\n"
                + "{\"actions\":[{...},{...}],\"reason\":\"alasan_rangkaian\"}\n"
                + "Aturan emas kontrol aplikasi & Pro Game 2-jari mulus:\n"
                + "- Selalu buka app langsung memakai `open_app`. JANGAN keluar `done` setelah `open_app` bila tujuan belum tuntas!\n"
                + "- Untuk chat (WhatsApp/Telegram) atau kotak Search: utamakan `type_and_send`. Jika di WhatsApp tombol Kirim hijau terlihat dan pesan sudah tertulis, ketuk Kirim sebelum `done`.\n"
                + "- Untuk menutup semua aplikasi di Recent Apps: setelah `recents`, WAJIB ketuk tombol `id=\"btn_clear\"` (`text=\"Tutup\"` / `\"Tutup semua\"`) atau `swipe` kartu ke atas lalu amati ulang layar Recents; DILARANG mengira selesai hanya dari `home` sebelum kartu aplikasi benar-benar hilang!\n"
                + "- Utamakan `tap_text` bila UI TREE ada. Saat UI TREE kosong atau ada di game/ikon, screenshot memiliki GARIS KOORDINAT BIRU 0-1000 (label angka 100, 200..900 pada sumbu X & Y) — BACA langsung angka garis grid terdekat di TENGAH tombol sasaran lalu isi `rx, ry` (`0-1000`), jangan menebak koordinat piksel mentah!\n"
                + "- Untuk kembali ke menu/halaman sebelumnya, selalu pakai `action: \"back\"` (jangan mengira-ngira ikon panah `<` pojok kiri atas).\n"
                + "- MODE PRO GAME (2 JARI BERSAMAAN — jangan kaku berhenti-jalan-berhenti!):\n"
                + "  * [MENU/LOBBY/PETA DEPLOY]: Jika di menu/peta (misal Operations/Hot Zone/1V1/MULAI/MATCH/MASUK/ACCEPT), ketuk langsung dengan membaca grid `rx, ry` (`LANJUTKAN`/`MULAI` umumnya kanan-bawah ~rx=840,ry=900; `MASUK` match found tengah-bawah ~rx=500,ry=720). Jangan `wait` terus tanpa menekan tombol mulai/mode!\n"
                + "  * [MOBILE LEGENDS / MOBA 2.5D]: JANGAN cuma menjelaskan teori! Jika masih di draft pilih hero, ketuk hero/Lock In; jika di dalam arena, pakai micro-batch aksi: gerak `joystick` (`rx=165,ry=745` ke `rx2,ry2`) + tekan basic attack (`rx=895,ry=795`) + `skill1` (`rx=755,ry=825`), `skill2` (`rx=805,ry=675`), `skill3` (`rx=900,ry=610`), atau `recall` (`rx=575,ry=895`) saat HP rendah.\n"
                + "  * [BERTEMPUR 3D FPS]: DILARANG keras memakai `tap_xy` ke arah musuh atau tengah layar karena tidak memutar kamera maupun menembak! Gunakan aksi gerak + tembak:\n"
                + "  * `move_aim`: jalan/sprint analog kiri (`rx,ry`→`rx2,ry2`) SAMBIL putar kamera kanan (`rx3,ry3`→`rx4,ry4`) bersamaan (`duration`: 700-1600ms)!\n"
                + "  * `move_fire`: strafe/maju analog kiri (`rx,ry`→`rx2,ry2`) SAMBIL tekan/tahan tembak di `rx3,ry3` bersamaan (`duration`: 550-1300ms)!\n"
                + "  * `strafe_fire`: otomatis menghindar kiri-kanan sambil menembak tombol tembak (`rx,ry`)!\n"
                + "  * `curved_aim`: geser kamera/recoil melengkung halus (`rx,ry`→`rx2,ry2`, `duration`: 200-500ms) seperti jari manusia.\n"
                + "  * `calibrate_hud`: simpan posisi tombol game nyata yang terlihat (`target`: \"joystick:190,740;fire:830,690;ads:915,515\") agar langkah berikutnya instan & makin akurat.\n"
                + "  * Gunakan `joystick`, `hold`, `drag`, `burst`/`multi_tap` jika hanya 1 jari dibutuhkan.\n"
                + "- Jika ada PETA HUD atau PENGALAMAN TERPELAJARI di prompt, manfaatkan koordinat & solusi yang terbukti berhasil; jika tombol di screenshot terlihat berbeda, ikuti screenshot lalu perbarui pakai `calibrate_hud`.\n"
                + "- Keluarkan `done` tunggal HANYA setelah screenshot/UI TREE membuktikan tugas akhir selesai.\n"
                + "- Keluarkan `fail` hanya jika benar-benar buntu.";

        StringBuilder userPrompt = new StringBuilder();
        userPrompt.append("TUJUAN PENGGUNA: ").append(goal).append("\n");
        userPrompt.append("LANGKAH: ").append(step).append("/").append(maxSteps).append("\n");
        userPrompt.append("PAKET AKTIF: ").append(activePkg == null ? "" : activePkg).append("\n");
        if (learnedGuidance != null && !learnedGuidance.trim().isEmpty()) {
            userPrompt.append(learnedGuidance.trim()).append("\n");
        }
        if (loopWarningHint != null && !loopWarningHint.trim().isEmpty()) {
            userPrompt.append(loopWarningHint.trim()).append("\n");
        }
        String histWin = AgentLoopEngine.formatHistoryWindow(history, 14);
        if (!histWin.isEmpty()) {
            userPrompt.append("RIWAYAT LANGKAH:\n").append(histWin).append("\n");
        }
        userPrompt.append("UI TREE SAAT INI:\n").append(uiTree == null || uiTree.isEmpty() ? "(kosong — gunakan tangkapan layar terlampir)" : uiTree);

        ReplyResult res = dispatchLlmStreamingMultiTurn(
                geminiKey, openaiKey, openaiBaseUrl, openaiModel,
                sysPrompt, userPrompt.toString(), null,
                screenImageBase64, "image/jpeg", null, null, false, 0.2f, true, 380, null
        );
        if (!res.ok && res.reply != null && (res.reply.contains("429") || res.reply.contains("rate-limit") || res.reply.contains("rate limit"))) {
            boolean hasOpenAiFallback = openaiKey != null && !openaiKey.trim().isEmpty() && System.currentTimeMillis() >= openaiCooldownUntilMs;
            if (hasOpenAiFallback) {
                try { Thread.sleep(250L); } catch (InterruptedException ignored) {}
                String retryImg = (uiTree != null && uiTree.length() >= 240) ? "" : screenImageBase64;
                res = dispatchLlmStreamingMultiTurn(
                        geminiKey, openaiKey, openaiBaseUrl, openaiModel,
                        sysPrompt, userPrompt.toString(), null,
                        retryImg, "image/jpeg", null, null, false, 0.2f, true, 380, null
                );
            }
        }
        return res.ok ? res.reply : "{\"action\":\"fail\",\"reason\":\"" + LlmProtocol.escapeJson(res.reply) + "\"}";
    }

    /** Builds true Gemini multi-turn `contents[]` preserving alternating `user` and `model` roles. */
    public static JSONArray buildGeminiContents(
            List<MemoryDb.ChatTurn> turns,
            String prompt,
            String imageBase64,
            String imageMime,
            String audioBase64,
            String audioMime
    ) throws Exception {
        boolean hasAudio = audioBase64 != null && !audioBase64.isEmpty();
        boolean hasImage = imageBase64 != null && !imageBase64.isEmpty();
        String effectivePrompt = (prompt != null && !prompt.trim().isEmpty())
                ? prompt.trim()
                : (hasAudio ? "Dengarkan rekaman suara pengguna ini, pahami maksudnya, dan langsung jawab atau hasilkan JSON aksi yang diminta."
                : "Jelaskan isi gambar ini dengan jelas dan ringkas.");

        JSONArray contents = new JSONArray();
        if (turns != null && !turns.isEmpty()) {
            int n = turns.size();
            if (n > 0 && "user".equalsIgnoreCase(turns.get(n - 1).role)
                    && turns.get(n - 1).content.trim().equals(effectivePrompt)) {
                n--;
            }
            for (int i = 0; i < n; i++) {
                MemoryDb.ChatTurn t = turns.get(i);
                if (t == null || t.content.trim().isEmpty()) continue;
                String gRole = "model".equalsIgnoreCase(t.role) || "assistant".equalsIgnoreCase(t.role) ? "model" : "user";
                contents.put(new JSONObject()
                        .put("role", gRole)
                        .put("parts", new JSONArray().put(new JSONObject().put("text", t.content))));
            }
        }
        JSONArray parts = new JSONArray();
        parts.put(new JSONObject().put("text", effectivePrompt));
        if (hasImage) {
            parts.put(new JSONObject().put("inline_data", new JSONObject()
                    .put("mime_type", imageMime == null || imageMime.isEmpty() ? "image/jpeg" : imageMime)
                    .put("data", imageBase64)));
        }
        if (hasAudio) {
            parts.put(new JSONObject().put("inline_data", new JSONObject()
                    .put("mime_type", audioMime == null || audioMime.isEmpty() ? "audio/mp4" : audioMime)
                    .put("data", audioBase64)));
        }
        contents.put(new JSONObject().put("role", "user").put("parts", parts));
        return contents;
    }

    /** Builds true OpenAI-compatible multi-turn `messages[]` preserving `user` / `assistant` roles. */
    public static JSONArray buildOpenAiMessages(
            String sysPrompt,
            List<MemoryDb.ChatTurn> turns,
            String prompt,
            String imageBase64,
            String imageMime
    ) throws Exception {
        JSONArray msgs = new JSONArray();
        msgs.put(new JSONObject().put("role", "system").put("content", sysPrompt == null ? "" : sysPrompt));
        String cleanPrompt = prompt == null ? "" : prompt.trim();
        if (turns != null && !turns.isEmpty()) {
            int n = turns.size();
            if (n > 0 && "user".equalsIgnoreCase(turns.get(n - 1).role)
                    && turns.get(n - 1).content.trim().equals(cleanPrompt)) {
                n--;
            }
            for (int i = 0; i < n; i++) {
                MemoryDb.ChatTurn t = turns.get(i);
                if (t == null || t.content.trim().isEmpty()) continue;
                String oRole = "model".equalsIgnoreCase(t.role) || "assistant".equalsIgnoreCase(t.role) ? "assistant" : "user";
                msgs.put(new JSONObject().put("role", oRole).put("content", t.content));
            }
        }
        boolean hasImage = imageBase64 != null && !imageBase64.isEmpty();
        if (hasImage) {
            String mime = (imageMime == null || imageMime.isEmpty()) ? "image/jpeg" : imageMime;
            JSONArray userContent = new JSONArray();
            userContent.put(new JSONObject().put("type", "text").put("text", cleanPrompt));
            userContent.put(new JSONObject().put("type", "image_url")
                    .put("image_url", new JSONObject().put("url", "data:" + mime + ";base64," + imageBase64)));
            msgs.put(new JSONObject().put("role", "user").put("content", userContent));
        } else {
            msgs.put(new JSONObject().put("role", "user").put("content", cleanPrompt));
        }
        return msgs;
    }

    private ReplyResult dispatchLlmStreaming(
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            String sysPrompt,
            String prompt,
            String imageBase64,
            String imageMime,
            String audioBase64,
            String audioMime,
            boolean allowPlanParse,
            float temperature,
            StreamListener listener
    ) {
        return dispatchLlmStreamingMultiTurn(
                geminiKey, openaiKey, openaiBaseUrl, openaiModel, sysPrompt, prompt, null,
                imageBase64, imageMime, audioBase64, audioMime, allowPlanParse, temperature, false, 0, listener
        );
    }

    private ReplyResult dispatchLlmStreamingMultiTurn(
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            String sysPrompt,
            String prompt,
            List<MemoryDb.ChatTurn> historyTurns,
            String imageBase64,
            String imageMime,
            String audioBase64,
            String audioMime,
            boolean allowPlanParse,
            float temperature,
            boolean fastNoThink,
            int maxOutputTokens,
            StreamListener listener
    ) {
        GodmodeEngine.Tier fallbackTier = fastNoThink ? GodmodeEngine.Tier.STANDARD : GodmodeEngine.Tier.FRONTIER;
        return dispatchLlmStreamingMultiTurn(
                geminiKey, openaiKey, openaiBaseUrl, openaiModel, sysPrompt, prompt, historyTurns,
                imageBase64, imageMime, audioBase64, audioMime, allowPlanParse, temperature,
                fastNoThink, fallbackTier, maxOutputTokens, listener
        );
    }

    private ReplyResult dispatchLlmStreamingMultiTurn(
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            String sysPrompt,
            String prompt,
            List<MemoryDb.ChatTurn> historyTurns,
            String imageBase64,
            String imageMime,
            String audioBase64,
            String audioMime,
            boolean allowPlanParse,
            float temperature,
            boolean fastNoThink,
            GodmodeEngine.Tier tier,
            int maxOutputTokens,
            StreamListener listener
    ) {
        boolean hasMedia = (imageBase64 != null && !imageBase64.isEmpty()) || (audioBase64 != null && !audioBase64.isEmpty());
        long now = System.currentTimeMillis();
        List<String> allKeys = LlmProtocol.collectGeminiKeys(geminiKey, backupGeminiKeysCsv);
        ReplyResult lastGeminiErr = null;

        if (!allKeys.isEmpty()) {
            for (String activeKey : allKeys) {
                Long until = geminiKeyCooldowns.get(activeKey);
                if (until != null && now < until) {
                    continue;
                }
                ReplyResult gRes = callGeminiSse(
                        activeKey, sysPrompt, prompt, historyTurns,
                        imageBase64, imageMime, audioBase64, audioMime,
                        allowPlanParse, temperature, fastNoThink, tier, maxOutputTokens, listener
                );
                if (gRes.ok || requestCancelled.get()) return gRes;
                lastGeminiErr = gRes;
            }
        }

        boolean hasImageOnly = imageBase64 != null && !imageBase64.isEmpty()
                && (audioBase64 == null || audioBase64.isEmpty());
        boolean hasOpenAiOrLocal = (openaiKey != null && !openaiKey.trim().isEmpty())
                || LlmProtocol.isAllowedLocalLlmEndpoint(LlmProtocol.normalizeBaseUrl(openaiBaseUrl));
        if ((!hasMedia || hasImageOnly) && hasOpenAiOrLocal && now >= openaiCooldownUntilMs) {
            ReplyResult oRes = callOpenAiSse(
                    openaiKey == null ? "" : openaiKey.trim(), openaiBaseUrl, openaiModel, sysPrompt, prompt, historyTurns,
                    hasImageOnly ? imageBase64 : null, imageMime,
                    allowPlanParse, temperature, listener
            );
            if (oRes.ok || requestCancelled.get()) return oRes;
            if (lastGeminiErr != null) {
                return new ReplyResult(false, lastGeminiErr.reply + " | Cadangan: " + oRes.reply, "none", "", "", null);
            }
            return oRes;
        }

        if (!allKeys.isEmpty()) {
            String msg = lastGeminiErr != null && lastGeminiErr.reply != null && !lastGeminiErr.reply.isEmpty()
                    ? lastGeminiErr.reply
                    : "Semua Gemini API key sedang jeda rate-limit sebentar (HTTP 429). Tunggu beberapa detik lalu coba lagi.";
            return new ReplyResult(false, msg, "none", "", "", null);
        }

        return new ReplyResult(false,
                hasMedia ? "Analisa kamera/suara HD membutuhkan Gemini API Key di tab Setelan."
                        : "API key Gemini atau OpenRouter belum terisi di tab Setelan.",
                "none", "", "", null);
    }

    public static JSONObject buildGeminiGenerationConfig(
            String model,
            float temperature,
            boolean isUiActionJsonPrompt,
            boolean fastNoThink,
            int maxOutputTokens,
            boolean hasAudio,
            boolean allowThinkingConfig
    ) throws Exception {
        JSONObject genCfg = new JSONObject();
        genCfg.put("temperature", Math.round(temperature * 100.0) / 100.0);
        if (isUiActionJsonPrompt) {
            genCfg.put("maxOutputTokens", maxOutputTokens > 0 ? maxOutputTokens : 380);
            if (!hasAudio) {
                genCfg.put("responseMimeType", "application/json");
            }
        } else if (maxOutputTokens > 0) {
            genCfg.put("maxOutputTokens", maxOutputTokens);
        }
        String lowModel = model == null ? "" : model.toLowerCase(Locale.ROOT);
        boolean supportsThinkingBudget = lowModel.contains("gemini-3") || lowModel.contains("gemini-2.5");
        if (allowThinkingConfig && supportsThinkingBudget && (fastNoThink || isUiActionJsonPrompt || "gemini-3-flash-preview".equals(model))) {
            genCfg.put("thinkingConfig", new JSONObject().put("thinkingBudget", 0));
        }
        return genCfg;
    }

    private ReplyResult callGeminiSse(
            String key,
            String sysPrompt,
            String prompt,
            List<MemoryDb.ChatTurn> historyTurns,
            String imageBase64,
            String imageMime,
            String audioBase64,
            String audioMime,
            boolean allowPlanParse,
            float temperature,
            boolean fastNoThink,
            GodmodeEngine.Tier tier,
            int maxOutputTokens,
            StreamListener listener
    ) {
        String lastErr = "Gemini tidak merespons.";
        boolean skippedDueToCooldown = false;
        String[] modelsToTry = GodmodeEngine.orderedGeminiModels(tier, GEMINI_MODELS);

        for (String model : modelsToTry) {
            if (requestCancelled.get()) {
                return new ReplyResult(false, "Permintaan dibatalkan.", "gemini", "", "", null);
            }
            String kmKey = key + "|" + model;
            Long modelCooldown = geminiModelCooldowns.get(kmKey);
            if (modelCooldown != null && System.currentTimeMillis() < modelCooldown) {
                skippedDueToCooldown = true;
                continue;
            }
            boolean allowThinkingConfig = true;
            for (int cfgAttempt = 0; cfgAttempt < 2; cfgAttempt++) {
                if (requestCancelled.get()) {
                    return new ReplyResult(false, "Permintaan dibatalkan.", "gemini", "", "", null);
                }
                boolean emittedDelta = false;
                String engineLabel = "Gemini (" + model + ")";
                try {
                    JSONObject root = new JSONObject();
                    JSONObject sysInst = new JSONObject();
                    sysInst.put("parts", new JSONArray().put(new JSONObject().put("text", sysPrompt)));
                    root.put("system_instruction", sysInst);
                    root.put("contents", buildGeminiContents(historyTurns, prompt, imageBase64, imageMime, audioBase64, audioMime));

                    boolean isUiActionJsonPrompt = !allowPlanParse && sysPrompt != null
                            && sysPrompt.contains("Balas HANYA JSON");
                    boolean hasAudio = audioBase64 != null && !audioBase64.isEmpty();
                    JSONObject genCfg = buildGeminiGenerationConfig(
                            model, temperature, isUiActionJsonPrompt, fastNoThink, maxOutputTokens, hasAudio, allowThinkingConfig
                    );
                    boolean sentThinking = genCfg.has("thinkingConfig");
                    root.put("generationConfig", genCfg);

                    String endpoint = "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":streamGenerateContent?alt=sse";
                    Request req = new Request.Builder()
                            .url(endpoint)
                            .header("Content-Type", "application/json; charset=UTF-8")
                            .header("x-goog-api-key", key)
                            .post(RequestBody.create(root.toString(), JSON_MEDIA))
                            .build();

                    Call call = publicClient.newCall(req);
                    activeCall.set(call);
                    try (Response resp = call.execute()) {
                        int code = resp.code();
                        if (code == 429) {
                            geminiModelCooldowns.put(kmKey, System.currentTimeMillis() + 10_000L);
                            lastErr = "Gemini HTTP 429 (rate limit)";
                            break;
                        }
                        if (code == 400 && sentThinking && cfgAttempt == 0) {
                            allowThinkingConfig = false;
                            lastErr = "Gemini HTTP 400 (" + model + ")";
                            continue;
                        }
                        if (code == 400) {
                            lastErr = "Gemini HTTP 400 (" + model + ")";
                            break;
                        }
                        if (code == 401 || code == 403) {
                            geminiKeyCooldowns.put(key, System.currentTimeMillis() + 60_000L);
                            return new ReplyResult(false, "Gemini HTTP " + code + " (API key tidak valid/ditolak)", "gemini", "", "", null);
                        }
                        if (!resp.isSuccessful() || resp.body() == null) {
                            lastErr = "Gemini HTTP " + code;
                            break;
                        }

                        if (listener != null) listener.onEngineSelected(engineLabel);

                        StringBuilder fullText = new StringBuilder();
                        boolean looksJsonPlan = false;
                        boolean modeDecided = false;

                        try (BufferedReader br = new BufferedReader(new InputStreamReader(resp.body().byteStream(), StandardCharsets.UTF_8))) {
                            String line;
                            while ((line = br.readLine()) != null) {
                                if (requestCancelled.get()) break;
                                String trimmed = line.trim();
                                if (!trimmed.startsWith("data:")) continue;
                                String jsonStr = trimmed.substring(5).trim();
                                if (jsonStr.isEmpty() || "[DONE]".equals(jsonStr)) continue;
                                JSONObject chunk = new JSONObject(jsonStr);
                                JSONArray cands = chunk.optJSONArray("candidates");
                                if (cands == null || cands.length() == 0) continue;
                                JSONObject contentObj = cands.getJSONObject(0).optJSONObject("content");
                                if (contentObj == null) continue;
                                JSONArray resParts = contentObj.optJSONArray("parts");
                                if (resParts == null) continue;

                                StringBuilder delta = new StringBuilder();
                                for (int i = 0; i < resParts.length(); i++) {
                                    JSONObject p = resParts.getJSONObject(i);
                                    if (!p.optBoolean("thought", false) && p.has("text")) {
                                        delta.append(p.optString("text", ""));
                                    }
                                }
                                if (delta.length() == 0) continue;

                                fullText.append(delta);
                                if (listener != null) {
                                    if (!modeDecided) {
                                        int cls = LlmProtocol.classifyStreamPlanPrefix(fullText.toString(), allowPlanParse);
                                        if (cls != 0) {
                                            looksJsonPlan = (cls > 0);
                                            modeDecided = true;
                                            if (!looksJsonPlan) {
                                                String soFar = fullText.toString().trim();
                                                emittedDelta = true;
                                                listener.onTextDelta(soFar, soFar);
                                            }
                                        }
                                    } else if (!looksJsonPlan) {
                                        emittedDelta = true;
                                        listener.onTextDelta(delta.toString(), fullText.toString());
                                    }
                                }
                            }
                        }

                        if (requestCancelled.get()) {
                            return new ReplyResult(false, "Permintaan dibatalkan.", engineLabel, "", "", null);
                        }
                        String finalOut = fullText.toString().trim();
                        if (!finalOut.isEmpty()) {
                            return buildReplyResult(finalOut, engineLabel, allowPlanParse);
                        }
                        if (emittedDelta) {
                            return new ReplyResult(false, "Stream Gemini terputus.", engineLabel, "", "", null);
                        }
                        lastErr = "Gemini tidak mengembalikan teks jawaban.";
                        break;
                    }
                } catch (Exception e) {
                    if (requestCancelled.get()) {
                        return new ReplyResult(false, "Permintaan dibatalkan.", engineLabel, "", "", null);
                    }
                    if (emittedDelta) {
                        return new ReplyResult(false, "Koneksi stream Gemini terputus.", engineLabel, "", "", null);
                    }
                    lastErr = "Koneksi Gemini gagal: " + e.getMessage();
                    break;
                }
            }
        }
        if ("Gemini tidak merespons.".equals(lastErr) && skippedDueToCooldown) {
            lastErr = "Semua model Gemini sedang jeda rate-limit (429).";
        }
        return new ReplyResult(false, lastErr, "gemini", "", "", null);
    }

    private ReplyResult callOpenAiSse(
            String key,
            String baseUrl,
            String model,
            String sysPrompt,
            String prompt,
            List<MemoryDb.ChatTurn> historyTurns,
            String imageBase64,
            String imageMime,
            boolean allowPlanParse,
            float temperature,
            StreamListener listener
    ) {
        String base = LlmProtocol.normalizeBaseUrl(baseUrl);
        if (base.isEmpty()) base = "https://openrouter.ai/api/v1";
        boolean isPublicHttps = LlmProtocol.isAllowedPublicHttpsUrl(base);
        boolean isLocalLlm = !isPublicHttps && LlmProtocol.isAllowedLocalLlmEndpoint(base);
        if (!isPublicHttps && !isLocalLlm) {
            return new ReplyResult(false, "Base URL endpoint harus HTTPS publik atau server LLM lokal/LAN resmi (mis. Ollama :11434).", "openai_compat", "", "", null);
        }
        String effectiveKey = (key == null || key.trim().isEmpty()) ? (isLocalLlm ? "ollama" : "") : key.trim();
        if (effectiveKey.isEmpty()) {
            return new ReplyResult(false, "API key OpenAI/OpenRouter belum terisi.", "openai_compat", "", "", null);
        }
        boolean hasImage = imageBase64 != null && !imageBase64.isEmpty();
        String mod = (model == null || model.trim().isEmpty() || model.contains("nemotron-3.5-lightning"))
                ? (isLocalLlm ? "llama3.2" : "nvidia/nemotron-3.5-super-vl:free")
                : model.trim();
        String[] models = isLocalLlm
                ? new String[]{mod}
                : (hasImage
                ? (mod.contains("vl") || mod.contains("vision") || mod.contains("gemma-3") || mod.contains("gemini") || mod.contains("gpt-4")
                ? new String[]{mod, "google/gemma-3-27b-it:free"}
                : new String[]{"nvidia/nemotron-3.5-super-vl:free", "google/gemma-3-27b-it:free"})
                : (mod.equals("openrouter/free") ? new String[]{mod} : new String[]{mod, "openrouter/free"}));
        String lastErr = "Endpoint LLM cadangan gagal.";
        OkHttpClient httpClientToUse = isLocalLlm ? localLlmClient : publicClient;

        for (String m : models) {
            if (requestCancelled.get()) {
                return new ReplyResult(false, "Permintaan dibatalkan.", "openai_compat", "", "", null);
            }
            Long mCool = openaiModelCooldowns.get(m);
            if (mCool != null && System.currentTimeMillis() < mCool) {
                continue;
            }
            boolean emittedDelta = false;
            try {
                JSONObject root = new JSONObject();
                root.put("model", m);
                root.put("temperature", Math.round(temperature * 100.0) / 100.0);
                root.put("stream", true);
                root.put("messages", buildOpenAiMessages(sysPrompt, historyTurns, prompt, imageBase64, imageMime));

                Request.Builder rb = new Request.Builder()
                        .url(base + "/chat/completions")
                        .header("Content-Type", "application/json; charset=UTF-8")
                        .header("Authorization", "Bearer " + effectiveKey);
                if (base.contains("openrouter.ai")) {
                    rb.header("HTTP-Referer", "https://geanz.assistant.local")
                            .header("X-Title", "GEANZ Assistant Android");
                }
                rb.post(RequestBody.create(root.toString(), JSON_MEDIA));

                Call call = httpClientToUse.newCall(rb.build());
                activeCall.set(call);
                try (Response resp = call.execute()) {
                    int code = resp.code();
                    if (code == 401 || code == 403) {
                        openaiCooldownUntilMs = System.currentTimeMillis() + 60_000L;
                        lastErr = "Fallback LLM HTTP " + code;
                        break;
                    }
                    if (code == 429) {
                        openaiModelCooldowns.put(m, System.currentTimeMillis() + 20_000L);
                        lastErr = "Fallback LLM HTTP 429 (rate limit)";
                        continue;
                    }
                    if (!resp.isSuccessful() || resp.body() == null) {
                        lastErr = "Fallback LLM HTTP " + code;
                        continue;
                    }

                    if (listener != null) listener.onEngineSelected(m);
                    StringBuilder fullText = new StringBuilder();
                    boolean looksJsonPlan = false;
                    boolean modeDecided = false;

                    try (BufferedReader br = new BufferedReader(new InputStreamReader(resp.body().byteStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            if (requestCancelled.get()) break;
                            String trimmed = line.trim();
                            if (!trimmed.startsWith("data:")) continue;
                            String jsonStr = trimmed.substring(5).trim();
                            if (jsonStr.isEmpty() || "[DONE]".equals(jsonStr)) break;
                            JSONObject chunk = new JSONObject(jsonStr);
                            JSONArray choices = chunk.optJSONArray("choices");
                            if (choices == null || choices.length() == 0) continue;
                            JSONObject deltaObj = choices.getJSONObject(0).optJSONObject("delta");
                            if (deltaObj == null || deltaObj.isNull("content")) continue;
                            String d = deltaObj.optString("content", "");
                            if (d.isEmpty()) continue;

                            fullText.append(d);
                            if (listener != null) {
                                if (!modeDecided) {
                                    int cls = LlmProtocol.classifyStreamPlanPrefix(fullText.toString(), allowPlanParse);
                                    if (cls != 0) {
                                        looksJsonPlan = (cls > 0);
                                        modeDecided = true;
                                        if (!looksJsonPlan) {
                                            String soFar = fullText.toString().trim();
                                            emittedDelta = true;
                                            listener.onTextDelta(soFar, soFar);
                                        }
                                    }
                                } else if (!looksJsonPlan) {
                                    emittedDelta = true;
                                    listener.onTextDelta(d, fullText.toString());
                                }
                            }
                        }
                    }

                    if (requestCancelled.get()) {
                        return new ReplyResult(false, "Permintaan dibatalkan.", m, "", "", null);
                    }
                    String out = fullText.toString().trim();
                    if (!out.isEmpty()) {
                        openaiCooldownUntilMs = 0L;
                        return buildReplyResult(out, m, allowPlanParse);
                    }
                    if (emittedDelta) {
                        return new ReplyResult(false, "Stream cadangan terputus.", m, "", "", null);
                    }
                }
            } catch (Exception e) {
                if (requestCancelled.get()) {
                    return new ReplyResult(false, "Permintaan dibatalkan.", m, "", "", null);
                }
                if (emittedDelta) {
                    return new ReplyResult(false, "Koneksi stream cadangan terputus.", m, "", "", null);
                }
                lastErr = "Koneksi cadangan gagal: " + e.getMessage();
            }
        }
        return new ReplyResult(false, lastErr, "openai_compat", "", "", null);
    }

    public boolean pingRemotePc(String remoteUrl) {
        lastRemoteError = "";
        String cleanUrl = LlmProtocol.normalizeBaseUrl(remoteUrl);
        if (!cleanUrl.toLowerCase(Locale.ROOT).startsWith("https://") || !LlmProtocol.isAllowedRemoteUrl(cleanUrl)) {
            lastRemoteError = cleanUrl.toLowerCase(Locale.ROOT).startsWith("http://")
                    ? "Wajib gunakan HTTPS + SHA-256 TLS Pin (cleartext HTTP dinonaktifkan)."
                    : "URL PC tidak valid.";
            return false;
        }
        OkHttpClient client = getRemotePcClient(1100, 1500);
        Request req = new Request.Builder()
                .url(cleanUrl + "/api/ping")
                .get()
                .build();
        try (Response resp = client.newCall(req).execute()) {
            if (!resp.isSuccessful() || resp.body() == null) {
                lastRemoteError = "HTTP " + resp.code();
                return false;
            }
            JSONObject j = new JSONObject(resp.body().string());
            return j.optBoolean("ok", false) && "geanz-jarvis".equals(j.optString("service"));
        } catch (SSLHandshakeException sslEx) {
            lastRemoteError = remoteTlsPin.isEmpty()
                    ? "Sertifikat HTTPS Laptop belum di-pin. Salin SHA-256 TLS Fingerprint dari Laptop."
                    : "SHA-256 TLS Pin tidak cocok atau hostname tidak terdaftar di SAN sertifikat.";
            return false;
        } catch (Exception e) {
            lastRemoteError = e.getMessage() == null ? "Tidak dapat terhubung" : e.getMessage();
            return false;
        }
    }

    private volatile String lastDiscoveredRemoteUrl = "";

    public String getLastDiscoveredRemoteUrl() {
        return lastDiscoveredRemoteUrl;
    }

    public String discoverLanPcUrl(String preferredUrl) {
        if (preferredUrl != null && !preferredUrl.trim().isEmpty() && pingRemotePc(preferredUrl)) {
            String norm = LlmProtocol.normalizeBaseUrl(preferredUrl);
            lastDiscoveredRemoteUrl = norm;
            return norm;
        }
        // 1. Check active USB ADB reverse tunnel first (< 10ms)
        if (pingRemotePc("https://127.0.0.1:8795")) {
            lastDiscoveredRemoteUrl = "https://127.0.0.1:8795";
            return "https://127.0.0.1:8795";
        }
        String usbErr = lastRemoteError;

        // 2. Prioritize Wi-Fi / Hotspot LAN interfaces and skip cellular carrier interfaces (rmnet*/ccmni*)
        Set<String> prefixes = new LinkedHashSet<>();
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                String ifName = nif.getName() == null ? "" : nif.getName().toLowerCase(Locale.ROOT);
                if (ifName.startsWith("rmnet") || ifName.startsWith("v4-rmnet")
                        || ifName.startsWith("ccmni") || ifName.startsWith("pdp")
                        || ifName.startsWith("tun") || ifName.startsWith("ppp")
                        || ifName.startsWith("dummy")) {
                    continue;
                }
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr instanceof Inet4Address && addr.isSiteLocalAddress()) {
                        String host = addr.getHostAddress();
                        int lastDot = host.lastIndexOf('.');
                        if (lastDot > 0) prefixes.add(host.substring(0, lastDot));
                    }
                }
            }
        } catch (Exception ignored) {
        }

        // 3. Fast path: probe ARP neighbors (/proc/net/arp) + previous host suffix across LAN/Hotspot prefixes first
        Set<String> fastIps = new LinkedHashSet<>();
        try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader("/proc/net/arp"))) {
            String line;
            while ((line = br.readLine()) != null) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 6) {
                    String arpIp = parts[0];
                    String mac = parts[3];
                    String dev = parts[5].toLowerCase(Locale.ROOT);
                    if (!mac.equals("00:00:00:00:00:00")
                            && !dev.startsWith("rmnet") && !dev.startsWith("ccmni")
                            && arpIp.matches("^(10|172|192)\\.\\d+\\.\\d+\\.\\d+$")) {
                        fastIps.add(arpIp);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        String prefOctet = "";
        if (preferredUrl != null && !preferredUrl.trim().isEmpty()) {
            try {
                java.net.URI u = java.net.URI.create(preferredUrl.trim());
                String h = u.getHost();
                if (h != null && h.matches("^\\d+\\.\\d+\\.\\d+\\.\\d+$")) {
                    prefOctet = h.substring(h.lastIndexOf('.') + 1);
                }
            } catch (Exception ignored) {
            }
        }
        if (!prefOctet.isEmpty()) {
            for (String pfx : prefixes) {
                fastIps.add(pfx + "." + prefOctet);
            }
        }
        for (String fip : fastIps) {
            try (Socket sock = new Socket()) {
                sock.connect(new InetSocketAddress(fip, 8795), 240);
            } catch (Exception e) {
                continue;
            }
            String candUrl = "https://" + fip + ":8795";
            if (pingRemotePc(candUrl)) {
                lastDiscoveredRemoteUrl = candUrl;
                return candUrl;
            }
        }
        if (prefixes.isEmpty()) {
            if (usbErr != null && !usbErr.isEmpty() && lastRemoteError.isEmpty()) lastRemoteError = usbErr;
            return "";
        }

        List<String> candidates = new ArrayList<>();
        for (String pfx : prefixes) {
            for (int i = 2; i <= 254; i++) {
                String ip = pfx + "." + i;
                if (!fastIps.contains(ip)) candidates.add(ip);
            }
        }

        AtomicReference<String> foundUrl = new AtomicReference<>("");
        ExecutorService pool = Executors.newFixedThreadPool(24);
        for (String ip : candidates) {
            pool.execute(() -> {
                if (!foundUrl.get().isEmpty()) return;
                try (Socket sock = new Socket()) {
                    sock.connect(new InetSocketAddress(ip, 8795), 220);
                } catch (Exception e) {
                    return;
                }
                String candUrl = "https://" + ip + ":8795";
                if (pingRemotePc(candUrl)) {
                    foundUrl.compareAndSet("", candUrl);
                }
            });
        }
        pool.shutdown();
        try {
            pool.awaitTermination(4, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        pool.shutdownNow();
        String outUrl = foundUrl.get();
        if (!outUrl.isEmpty()) {
            lastDiscoveredRemoteUrl = outUrl;
        } else if (usbErr != null && !usbErr.isEmpty() && lastRemoteError.isEmpty()) {
            lastRemoteError = usbErr;
        }
        return outUrl;
    }

    public ReplyResult callRemotePc(String remoteUrl, String pin, String commandText, String mode) {
        String cleanUrl = LlmProtocol.normalizeBaseUrl(remoteUrl);
        if (!cleanUrl.toLowerCase(Locale.ROOT).startsWith("https://")) {
            return new ReplyResult(false, "Koneksi ke Laptop wajib memakai https:// + SHA-256 TLS Pinning.", "remote_pc", "", "", null);
        }
        if (!LlmProtocol.isAllowedRemoteUrl(cleanUrl)) {
            return new ReplyResult(false, "URL PC Laptop belum diatur atau tidak valid. Isi di tab Setelan dulu.", "remote_pc", "", "", null);
        }
        return callRemotePcDirect(cleanUrl, pin, commandText, mode, true);
    }

    private ReplyResult callRemotePcDirect(String cleanUrl, String pin, String commandText, String mode, boolean allowUsbFallback) {
        try {
            JSONObject body = new JSONObject();
            body.put("command", commandText);
            body.put("text", commandText);
            body.put("mode", mode == null ? "auto" : mode);
            body.put("with_voice", false);

            Request.Builder rb = new Request.Builder()
                    .url(cleanUrl + "/api/command")
                    .post(RequestBody.create(body.toString(), JSON_MEDIA));
            if (pin != null && !pin.trim().isEmpty()) {
                rb.header("X-Geanz-Pin", pin.trim());
            }

            OkHttpClient client = getRemotePcClient(3500, 22000);
            try (Response respObj = client.newCall(rb.build()).execute()) {
                int code = respObj.code();
                String resp = respObj.body() != null ? respObj.body().string().trim() : "";
                if (!resp.startsWith("{")) {
                    return new ReplyResult(false, "Laptop merespons HTTP " + code + ": " + resp, "remote_pc", "", "", null);
                }
                JSONObject obj = new JSONObject(resp);
                String reply = obj.optString("reply", resp);
                String engine = obj.optString("engine", "Laptop PC");
                String tool = obj.optString("tool", "remote_pc");
                boolean ok = obj.optBoolean("ok", code < 400);
                return new ReplyResult(ok, reply, "Laptop: " + engine, tool, "", null);
            }
        } catch (SSLHandshakeException sslEx) {
            String msg = remoteTlsPin.isEmpty()
                    ? "Sertifikat HTTPS Laptop belum di-pin! Salin SHA-256 TLS Fingerprint dari Desktop ke Setelan HP."
                    : "SHA-256 TLS Pin Laptop tidak cocok atau sertifikat berubah (" + sslEx.getMessage() + ").";
            return new ReplyResult(false, msg, "remote_pc", "", "", null);
        } catch (Exception e) {
            if (allowUsbFallback) {
                String recovered = discoverLanPcUrl("");
                if (!recovered.isEmpty() && !recovered.equals(cleanUrl)) {
                    lastDiscoveredRemoteUrl = recovered;
                    return callRemotePcDirect(recovered, pin, commandText, mode, false);
                }
            }
            return new ReplyResult(false, "Laptop tidak dapat dijangkau (" + e.getMessage() + "). Pastikan GEANZ LAN Bridge aktif.", "remote_pc", "", "", null);
        }
    }

    public JSONObject syncProfileWithRemotePc(String remoteUrl, String pin, JSONObject localProfile) {
        String cleanUrl = LlmProtocol.normalizeBaseUrl(remoteUrl);
        if (!cleanUrl.toLowerCase(Locale.ROOT).startsWith("https://") || !LlmProtocol.isAllowedRemoteUrl(cleanUrl)) {
            return null;
        }
        try {
            JSONObject body = new JSONObject();
            body.put("facts", localProfile != null ? localProfile : new JSONObject());
            Request.Builder rb = new Request.Builder()
                    .url(cleanUrl + "/api/profile")
                    .post(RequestBody.create(body.toString(), JSON_MEDIA));
            if (pin != null && !pin.trim().isEmpty()) {
                rb.header("X-Geanz-Pin", pin.trim());
            }
            OkHttpClient client = getRemotePcClient(2500, 4500);
            try (Response respObj = client.newCall(rb.build()).execute()) {
                if (!respObj.isSuccessful()) return null;
                String raw = respObj.body() != null ? respObj.body().string().trim() : "";
                if (!raw.startsWith("{")) return null;
                return new JSONObject(raw).optJSONObject("profile");
            }
        } catch (Exception ignored) {
            return null;
        }
    }

    private static ReplyResult buildReplyResult(String txt, String engine, boolean allowPlanParse) {
        if (allowPlanParse) {
            AgentPlan plan = AgentPlan.parseFromLlm(txt);
            if (plan != null && !plan.steps.isEmpty()) {
                AgentPlan.Step first = plan.steps.get(0);
                return new ReplyResult(true, plan.reply, engine, first.tool, first.arg, plan);
            }
        }
        return new ReplyResult(true, txt, engine, "", "", null);
    }

    /** Reflexion module: analyzes a tool/UI error and synthesizes an alternative fix & lesson. */
    public String reflectFailureStrategy(
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            String goal,
            String failedTool,
            String errorOutput,
            String deviceSnapshot
    ) {
        String sysPrompt = "Kamu adalah modul Reflexion & Self-Healing Agen Android (gaya Reflexion / Mobile-Agent-E).\n"
                + "Tugasmu: diagnosa AKAR MASALAH dari kegagalan di bawah ini, lalu cari SOLUSI ALTERNATIF konkret yang bisa langsung dicoba.\n"
                + "Balas HANYA JSON valid satu baris:\n"
                + "{\"rootCause\":\"penyebab singkat\",\"workingSolution\":\"cara alternatif yang benar untuk dicoba/diingat\",\"retryTool\":\"tool_alternatif_atau_kosong\",\"retryArg\":\"argumen_untuk_retryTool\",\"advice\":\"penjelasan singkat ramah untuk user\"}";
        String userMsg = "TUJUAN: " + goal
                + "\nALAT GAGAL: " + failedTool
                + "\nPESAN ERROR/STUCK: " + errorOutput
                + (deviceSnapshot == null || deviceSnapshot.isEmpty() ? "" : "\nKONDISI HP: " + deviceSnapshot);
        ReplyResult res = dispatchLlmStreaming(
                geminiKey, openaiKey, openaiBaseUrl, openaiModel,
                sysPrompt, userMsg, null, null, null, null, false, 0.25f, null
        );
        return res.ok ? LlmProtocol.extractJsonPayload(res.reply) : "{}";
    }

    /** Experience distiller (Mobile-Agent-E Tips & Shortcuts): saves reusable workflow + HUD insights. */
    public String distillUiExperience(
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            String goal,
            String activePkg,
            List<String> history,
            String outcome
    ) {
        String sysPrompt = "Kamu adalah modul Pembelajaran Pengalaman AI (gaya Mobile-Agent-E Tips & AppAgentX).\n"
                + "Dari riwayat langkah yang BERHASIL di bawah, ekstrak 1 tips singkat yang dapat dipakai ulang agar lain kali lebih cepat dan mulus.\n"
                + "Balas HANYA JSON valid:\n"
                + "{\"save\":true,\"kind\":\"tip|shortcut\",\"solution\":\"tips singkat maksimal 180 karakter\"} atau {\"save\":false}";
        String userMsg = "APP: " + activePkg + "\nTUJUAN: " + goal
                + "\nRIWAYAT:\n" + AgentLoopEngine.formatHistoryWindow(history, 12)
                + "\nHASIL: " + outcome;
        ReplyResult res = dispatchLlmStreaming(
                geminiKey, openaiKey, openaiBaseUrl, openaiModel,
                sysPrompt, userMsg, null, null, null, null, false, 0.2f, null
        );
        return res.ok ? LlmProtocol.extractJsonPayload(res.reply) : "{\"save\":false}";
    }

    /**
     * Cross-Provider Godmode Critic: audits high-stakes draft answers using the opposite provider
     * when both Gemini and OpenRouter/OpenAI keys exist. Fails open silently if unavailable.
     */
    public String critiqueAnswerWithSecondProvider(
            String assistantName,
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            String primaryEngine,
            String prompt,
            String draftReply
    ) {
        if (requestCancelled.get() || draftReply == null || draftReply.trim().length() < 40) {
            return "";
        }
        List<String> gKeys = LlmProtocol.collectGeminiKeys(geminiKey, backupGeminiKeysCsv);
        boolean hasGemini = !gKeys.isEmpty();
        String normBase = LlmProtocol.normalizeBaseUrl(openaiBaseUrl);
        boolean hasOpenAi = (openaiKey != null && !openaiKey.trim().isEmpty())
                || LlmProtocol.isAllowedLocalLlmEndpoint(normBase);
        String target = GodmodeEngine.chooseCriticProvider(primaryEngine, hasGemini, hasOpenAi);
        if (target.isEmpty()) {
            return "";
        }
        String sysPrompt = GodmodeEngine.buildCriticSystemPrompt(assistantName);
        String userMsg = GodmodeEngine.buildCriticUserMessage(prompt, draftReply);
        long now = System.currentTimeMillis();
        try {
            if ("openai".equals(target) && now >= openaiCooldownUntilMs) {
                ReplyResult cRes = callOpenAiSse(
                        openaiKey == null ? "" : openaiKey.trim(), openaiBaseUrl, openaiModel,
                        sysPrompt, userMsg, null, null, null, false, 0.2f, null
                );
                return cRes.ok ? GodmodeEngine.formatCriticAppendix(cRes.reply) : "";
            }
            if ("gemini".equals(target)) {
                for (String gk : gKeys) {
                    Long until = geminiKeyCooldowns.get(gk);
                    if (until != null && now < until) continue;
                    ReplyResult cRes = callGeminiSse(
                            gk, sysPrompt, userMsg, null, null, null, null, null,
                            false, 0.2f, true, GodmodeEngine.Tier.STANDARD, 320, null
                    );
                    if (cRes.ok) {
                        return GodmodeEngine.formatCriticAppendix(cRes.reply);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /**
     * Safe Godmode Multi-Model Parallel Racing: concurrently queries Gemini Frontier and secondary/Local LLM
     * when both providers are configured, scoring candidates deterministically before returning the winner.
     */
    public ReplyResult askGodmodeRaceOrSingle(
            String assistantName,
            String geminiKey,
            String openaiKey,
            String openaiBaseUrl,
            String openaiModel,
            String prompt,
            String memoryCtx,
            List<MemoryDb.ChatTurn> historyTurns,
            String deviceCtx,
            String webContext,
            String timeWindow,
            StreamListener singleProviderStreamListener
    ) {
        List<String> gKeys = LlmProtocol.collectGeminiKeys(geminiKey, backupGeminiKeysCsv);
        String normBase = LlmProtocol.normalizeBaseUrl(openaiBaseUrl);
        boolean hasSecond = (openaiKey != null && !openaiKey.trim().isEmpty())
                || LlmProtocol.isAllowedLocalLlmEndpoint(normBase);
        if (gKeys.isEmpty() || !hasSecond || requestCancelled.get()) {
            return askBrainStreamingMultiTurn(
                    assistantName, geminiKey, openaiKey, openaiBaseUrl, openaiModel, "godmode",
                    prompt, memoryCtx, "", historyTurns, deviceCtx, webContext, timeWindow,
                    null, null, null, null, singleProviderStreamListener
            );
        }
        CognitiveSkills.SkillActivation act = CognitiveSkills.analyzeSkill(prompt, "godmode", timeWindow);
        String sysPrompt = CognitiveSkills.buildAssistantSystemPrompt(assistantName, act, deviceCtx, memoryCtx, "", webContext);
        float tunedTemp = GodmodeEngine.autoTuneTemperature(prompt, GodmodeEngine.Tier.FRONTIER, act.temperature);
        ExecutorService racePool = Executors.newFixedThreadPool(2);
        try {
            Future<ReplyResult> fGemini = racePool.submit(() -> {
                for (String activeKey : gKeys) {
                    Long until = geminiKeyCooldowns.get(activeKey);
                    if (until != null && System.currentTimeMillis() < until) continue;
                    ReplyResult r = callGeminiSse(
                            activeKey, sysPrompt, prompt, historyTurns,
                            null, null, null, null, true, tunedTemp, false, GodmodeEngine.Tier.FRONTIER, 1800, null
                    );
                    if (r.ok || requestCancelled.get()) return r;
                }
                return new ReplyResult(false, "", "gemini", "", "", null);
            });
            Future<ReplyResult> fSecond = racePool.submit(() -> {
                if (System.currentTimeMillis() < openaiCooldownUntilMs) {
                    return new ReplyResult(false, "", "openai_compat", "", "", null);
                }
                return callOpenAiSse(
                        openaiKey == null ? "" : openaiKey.trim(), openaiBaseUrl, openaiModel,
                        sysPrompt, prompt, historyTurns, null, null, true, tunedTemp, null
                );
            });

            List<ReplyResult> results = new ArrayList<>(2);
            long deadlineMs = System.currentTimeMillis() + 9_500L;
            try {
                ReplyResult rg = fGemini.get(9_500L, TimeUnit.MILLISECONDS);
                if (rg != null && rg.ok) results.add(rg);
            } catch (Throwable ignored) {
            }
            long remMs = Math.max(400L, deadlineMs - System.currentTimeMillis());
            try {
                ReplyResult ro = fSecond.get(remMs, TimeUnit.MILLISECONDS);
                if (ro != null && ro.ok) results.add(ro);
            } catch (Throwable ignored) {
            }

            if (results.size() == 1) {
                ReplyResult only = results.get(0);
                return new ReplyResult(only.ok, only.reply, only.engine, only.tool, only.arg, only.plan, act.skillName, act.skillLabel);
            }
            if (results.size() >= 2) {
                List<String> engs = new ArrayList<>(results.size());
                List<String> reps = new ArrayList<>(results.size());
                for (ReplyResult r : results) {
                    engs.add(r.engine);
                    reps.add(r.reply);
                }
                GodmodeEngine.RaceResult win = GodmodeEngine.pickBestRaceCandidate(prompt, engs, reps);
                if (win.winnerIndex >= 0) {
                    ReplyResult picked = results.get(win.winnerIndex);
                    return new ReplyResult(
                            picked.ok, picked.reply, picked.engine + " · Menang Race " + results.size() + " Model",
                            picked.tool, picked.arg, picked.plan, act.skillName, act.skillLabel
                    );
                }
            }
        } finally {
            racePool.shutdownNow();
        }
        return askBrainStreamingMultiTurn(
                assistantName, geminiKey, openaiKey, openaiBaseUrl, openaiModel, "godmode",
                prompt, memoryCtx, "", historyTurns, deviceCtx, webContext, timeWindow,
                null, null, null, null, singleProviderStreamListener
        );
    }
}
