package id.geanz.assistant.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Red-Green TDD tests for Android Godmode Engine (tier routing, verification gate,
 * cross-provider critic) and security hardening (SSRF IP obfuscation, external browser
 * scheme guard, owner file symlink/secret boundary).
 */
public class GodmodeAndHardeningTest {

    @Test
    public void routesTiersAndGeminiModelOrderingWithoutDroppingModels() {
        String[] base = {
                "gemini-3.5-flash-lite",
                "gemini-3-flash-preview",
                "gemini-3.1-flash-lite",
                "gemini-3.5-flash"
        };

        assertEquals(GodmodeEngine.Tier.ECO, GodmodeEngine.classifyTier("hai geanz", "auto"));
        assertEquals(GodmodeEngine.Tier.STANDARD, GodmodeEngine.classifyTier("agenda rapat jam dua siang", "auto"));
        assertEquals(GodmodeEngine.Tier.FRONTIER, GodmodeEngine.classifyTier("hai bro", "godmode"));
        assertEquals(GodmodeEngine.Tier.FRONTIER, GodmodeEngine.classifyTier("audit celah keamanan kode dan arsitektur", "auto"));

        String[] ecoOrder = GodmodeEngine.orderedGeminiModels(GodmodeEngine.Tier.ECO, base);
        assertEquals("gemini-3.5-flash-lite", ecoOrder[0]);
        assertEquals(4, ecoOrder.length);

        String[] frontierOrder = GodmodeEngine.orderedGeminiModels(GodmodeEngine.Tier.FRONTIER, base);
        assertEquals("gemini-3.5-flash-lite", frontierOrder[0]);
        assertEquals(4, frontierOrder.length);

        assertTrue(GodmodeEngine.shouldDisableThinking(GodmodeEngine.Tier.FRONTIER, true, false));
        assertTrue(GodmodeEngine.shouldDisableThinking(GodmodeEngine.Tier.FRONTIER, true, true));
        assertTrue(GodmodeEngine.shouldDisableThinking(GodmodeEngine.Tier.ECO, true, false));
    }

    @Test
    public void routesGodmodeCouncilAndSwarmPrefixesCleanly() {
        GodmodeEngine.ParsedCommand g1 = GodmodeEngine.parseCommand("godmode: cek celah aplikasi ini");
        assertTrue(g1.explicitGodmode);
        assertEquals("cek celah aplikasi ini", g1.cleanPrompt);

        GodmodeEngine.ParsedCommand plain = GodmodeEngine.parseCommand("hai geanz santai");
        assertFalse(plain.explicitGodmode);
        assertEquals("hai geanz santai", plain.cleanPrompt);

        IntentRouter.Route r1 = IntentRouter.route("godmode: audit sistem android");
        assertEquals("godmode_council", r1.tool);
        assertEquals("audit sistem android", r1.arg);

        IntentRouter.Route r2 = IntentRouter.route("council: bandingkan SQLite vs Room");
        assertEquals("godmode_council", r2.tool);
        assertEquals("bandingkan SQLite vs Room", r2.arg);

        IntentRouter.Route r3 = IntentRouter.route("swarm: riset harga cloud");
        assertEquals("godmode_council", r3.tool);
        assertEquals("riset harga cloud", r3.arg);
    }

    @Test
    public void activatesGodmodeCouncilSkillWhileKeepingCasualAutoClean() {
        CognitiveSkills.SkillActivation god = CognitiveSkills.analyzeSkill("tolong analisa sistem ini", "godmode", "Malam");
        assertEquals("GODMODE_COUNCIL", god.skillName);
        assertEquals("Godmode Council", god.skillLabel);
        assertTrue(god.shouldEmitSkill);
        assertTrue(god.allowSuggestionChips);
        assertTrue(god.temperature <= 0.35f);
        assertTrue(god.playbook.toLowerCase().contains("verifikasi"));

        CognitiveSkills.SkillActivation casual = CognitiveSkills.analyzeSkill("lagi santai bro", "auto", "Malam");
        assertEquals("CASUAL_BANTER", casual.skillName);
        assertFalse(casual.shouldEmitSkill);
    }

    @Test
    public void verificationGateFlagsIntermediatePlanFailure() {
        List<String> tools = Arrays.asList("read_phone_file", "device_status");
        List<String> outputs = Arrays.asList(
                "Diblokir: akses ke file rahasia aplikasi ditolak.",
                "Baterai: 88%, RAM bebas: 3.2 GB"
        );
        GodmodeEngine.VerificationReport report = GodmodeEngine.verifyPlanObservations(tools, outputs);
        assertFalse(report.allVerified);
        assertEquals(1, report.failedSteps.size());
        assertTrue(report.honestyNote.contains("read_phone_file"));

        GodmodeEngine.VerificationReport okReport = GodmodeEngine.verifyPlanObservations(
                Collections.singletonList("torch"),
                Collections.singletonList("Senter berhasil dinyalakan.")
        );
        assertTrue(okReport.allVerified);
        assertTrue(okReport.failedSteps.isEmpty());
        assertEquals("", okReport.honestyNote);
    }

    @Test
    public void criticSelectsOppositeProviderAndSuppressesOkNoop() {
        assertEquals("openai", GodmodeEngine.chooseCriticProvider("Gemini (gemini-3-flash-preview)", true, true));
        assertEquals("gemini", GodmodeEngine.chooseCriticProvider("openai/gpt-4o-mini", true, true));
        assertEquals("", GodmodeEngine.chooseCriticProvider("Gemini (gemini-3-flash-preview)", true, false));
        assertEquals("", GodmodeEngine.chooseCriticProvider("Local", false, false));

        assertEquals("", GodmodeEngine.formatCriticAppendix("OK"));
        assertEquals("", GodmodeEngine.formatCriticAppendix("  `ok.` "));
        String note = GodmodeEngine.formatCriticAppendix("- Periksa ulang izin null-safety sebelum memanggil API ini.");
        assertTrue(note.contains("Critic"));
        assertTrue(note.contains("null-safety"));
    }

    @Test
    public void ownerReadPathSandboxBlocksTraversalSymlinkEscapeAndSecrets() {
        String root = "/storage/emulated/0";
        assertTrue(GodmodeEngine.isSafeOwnerReadPath(root, "/storage/emulated/0/Download/catatan.txt"));
        assertTrue(GodmodeEngine.isSafeOwnerReadPath(root, "/sdcard/Documents/rekap.md"));
        assertTrue(GodmodeEngine.isSafeOwnerReadPath(root, "/data/local/tmp/geanz_ui.xml"));

        assertFalse(GodmodeEngine.isSafeOwnerReadPath(root, "/data/data/id.geanz.assistant/shared_prefs/geanz_assistant_prefs.xml"));
        assertFalse(GodmodeEngine.isSafeOwnerReadPath(root, "/data/data/id.geanz.assistant/databases/geanz_memory.db"));
        assertFalse(GodmodeEngine.isSafeOwnerReadPath(root, "/etc/hosts"));
        assertFalse(GodmodeEngine.isSafeOwnerReadPath(root, "/storage/emulated/0/Download/.env"));
        assertFalse(GodmodeEngine.isSafeOwnerReadPath(root, "/storage/emulated/0/Download/secrets.properties"));
        assertFalse(GodmodeEngine.isSafeOwnerReadPath(root, "/storage/emulated/0/Download/release.keystore"));
    }

    @Test
    public void blocksObfuscatedSsrfAndDangerousExternalBrowserSchemes() throws Exception {
        assertFalse(LlmProtocol.isPublicWebUrl("http://2130706433/admin"));
        assertFalse(LlmProtocol.isPublicWebUrl("http://0x7f000001/secret"));
        assertFalse(LlmProtocol.isPublicWebUrl("http://127.1/internal"));
        assertFalse(LlmProtocol.isPublicWebUrl("http://0177.0.0.1/status"));
        assertFalse(LlmProtocol.isPublicWebUrl("https://user:pass@example.com/private"));
        assertTrue(LlmProtocol.isPublicWebUrl("https://news.google.com/rss"));

        assertTrue(LlmProtocol.isDisallowedInetAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1})));
        assertFalse(LlmProtocol.isDisallowedInetAddress(InetAddress.getByAddress(new byte[]{8, 8, 8, 8})));

        assertFalse(LlmProtocol.isSafeExternalBrowserTarget("javascript:alert(document.cookie)"));
        assertFalse(LlmProtocol.isSafeExternalBrowserTarget("file:///etc/passwd"));
        assertFalse(LlmProtocol.isSafeExternalBrowserTarget("content://sms/inbox"));
        assertFalse(LlmProtocol.isSafeExternalBrowserTarget("intent://scan/#Intent;end"));
        assertFalse(LlmProtocol.isSafeExternalBrowserTarget("data:text/html,<script>alert(1)</script>"));
        assertTrue(LlmProtocol.isSafeExternalBrowserTarget("https://github.com/haseda"));
        assertTrue(LlmProtocol.isSafeExternalBrowserTarget("youtube.com"));
        assertTrue(LlmProtocol.isSafeExternalBrowserTarget("berita teknologi hari ini"));
    }

    @Test
    public void uiAgentVerificationGateRejectsPrematureDoneAfterFailedAction() {
        assertTrue(AgentLoopEngine.shouldRejectPrematureDone(
                true, false, 3, 20, "Semua tugas sudah selesai dijalankan dengan baik."
        ));
        assertFalse(AgentLoopEngine.shouldRejectPrematureDone(
                true, false, 3, 20, "Langkah klik tombol Kirim gagal karena elemen tidak ditemukan."
        ));
        assertFalse(AgentLoopEngine.shouldRejectPrematureDone(
                true, true, 3, 20, "Selesai."
        ));
        assertFalse(AgentLoopEngine.shouldRejectPrematureDone(
                false, false, 3, 20, "Selesai."
        ));
    }

    @Test
    public void parallelSafeReadDetectionAndProgressiveModularSkillPack() {
        assertTrue(GodmodeEngine.isSafeParallelReadTool("device_status"));
        assertTrue(GodmodeEngine.isSafeParallelReadTool("read_notifications"));
        assertFalse(GodmodeEngine.isSafeParallelReadTool("whatsapp_send"));
        assertFalse(GodmodeEngine.isSafeParallelReadTool("open_app"));

        int parallelPrefix = GodmodeEngine.countLeadingParallelSafeReads(
                Arrays.asList("device_status", "read_notifications", "web_research", "open_app"),
                Arrays.asList("", "", "berita AI", "wa")
        );
        assertEquals(3, parallelPrefix);

        int prevDepPrefix = GodmodeEngine.countLeadingParallelSafeReads(
                Arrays.asList("web_research", "read_url"),
                Arrays.asList("berita AI", "{{PREV}}|ringkas")
        );
        assertEquals(1, prevDepPrefix);

        String skillHints = GodmodeEngine.selectModularSkillHints("tolong audit celah keamanan arsitektur android", 420);
        assertTrue(skillHints.contains("[MODULAR SKILL"));
        assertTrue(skillHints.length() <= 420);

        CognitiveSkills.SkillActivation casual = CognitiveSkills.analyzeSkill("hai bro santai", "auto", "Pagi");
        String casualSys = CognitiveSkills.buildAssistantSystemPrompt("GEANZ", casual, "Bat 90%", "", "", "");
        assertFalse(casualSys.contains("[MODULAR SKILL"));

        GodmodeEngine.ParsedCommand voiceGod = GodmodeEngine.parseVoiceOrTextCommand("mode godmode cek kondisi hp sekarang");
        assertTrue(voiceGod.explicitGodmode);
        assertEquals("cek kondisi hp sekarang", voiceGod.cleanPrompt);
        assertFalse(GodmodeEngine.parseVoiceOrTextCommand("apa itu godmode?").explicitGodmode);
    }

    @Test
    public void localLlmEndpointGuardAndMultiModelRaceScoring() {
        assertTrue(LlmProtocol.isAllowedLocalLlmEndpoint("http://127.0.0.1:11434/v1"));
        assertTrue(LlmProtocol.isAllowedLocalLlmEndpoint("http://localhost:1234/v1"));
        assertTrue(LlmProtocol.isAllowedLocalLlmEndpoint("http://192.168.1.45:11434/v1"));

        assertFalse(LlmProtocol.isAllowedLocalLlmEndpoint("http://169.254.169.254:11434/v1"));
        assertFalse(LlmProtocol.isAllowedLocalLlmEndpoint("http://127.0.0.1:8795/api"));
        assertFalse(LlmProtocol.isAllowedLocalLlmEndpoint("http://evil-public.com:11434/v1"));
        assertFalse(LlmProtocol.isAllowedLocalLlmEndpoint("https://openrouter.ai/api/v1"));
        assertFalse(LlmProtocol.isAllowedPublicHttpsUrl("http://192.168.1.5:8080/v1"));

        assertTrue(GodmodeEngine.autoTuneTemperature("audit keamanan bug java", GodmodeEngine.Tier.FRONTIER, 0.4f) <= 0.22f);
        assertTrue(GodmodeEngine.autoTuneTemperature("buatkan puisi santai malam", GodmodeEngine.Tier.ECO, 0.7f) >= 0.70f);

        GodmodeEngine.RaceResult winner = GodmodeEngine.pickBestRaceCandidate(
                "audit keamanan android",
                Arrays.asList("Gemini (gemini-3-flash-preview)", "Local Ollama (qwen2.5)"),
                Arrays.asList(
                        "Silakan cek nanti // TODO",
                        "**Analisa Keamanan & Solusi:**\n1. Terapkan validasi path kanonik.\n2. Tolak skema URI berbahaya.\n3. Jalankan test unit verifikasi."
                )
        );
        assertEquals(1, winner.winnerIndex);
        assertTrue(winner.winnerEngine.contains("Ollama"));
        assertTrue(winner.winnerReply.contains("Solusi"));

        // Concise primary Gemini answer MUST beat bloated generic markdown from free fallback model
        GodmodeEngine.RaceResult conciseBeatsSlop = GodmodeEngine.pickBestRaceCandidate(
                "kenapa layar blank",
                Arrays.asList("Gemini (gemini-3.5-flash-lite)", "openrouter/free"),
                Arrays.asList(
                        "Izin overlay/Aksesibilitas belum aktif, nyalakan di Setelan lalu coba ulang.",
                        "**Panduan:**\n- Cek HP kamu.\n- Cek koneksi.\n- Coba restart aplikasi dan perhatikan setelan."
                )
        );
        assertEquals(0, conciseBeatsSlop.winnerIndex);

        // Fast-path & live streaming checks: regular godmode keeps instant local tools & non-blocking stream!
        assertTrue(GodmodeEngine.shouldAllowFastDeviceShortcut("godmode", "torch"));
        assertFalse(GodmodeEngine.shouldAllowFastDeviceShortcut("godmode", "llm_chat"));
        assertFalse(GodmodeEngine.shouldAllowFastDeviceShortcut("godmode", "godmode_council"));
        assertFalse(GodmodeEngine.shouldUseBlockingRace("godmode", "jelaskan strategi terbaik"));
        assertTrue(GodmodeEngine.shouldUseBlockingRace("godmode", "race: jelaskan strategi terbaik"));
        assertFalse(GodmodeEngine.shouldRunBlockingCritic("godmode", "jelaskan strategi terbaik"));
        assertTrue(GodmodeEngine.shouldRunBlockingCritic("godmode", "council: audit keamanan ini"));
    }

    @Test
    public void junkRulesAndIdentitySanitizerBlockProfanityAndBanterOverride() {
        assertTrue(GodmodeEngine.isExpendableJunkFileName("-1504558845_samsung s25.mp4_temp", false));
        assertTrue(GodmodeEngine.isExpendableJunkFileName("cache_blob.tmp", false));
        assertTrue(GodmodeEngine.isExpendableJunkFileName("Thumbs.db", false));
        assertFalse(GodmodeEngine.isExpendableJunkFileName("video_liburan.mp4", true));
        assertFalse(GodmodeEngine.isExpendableJunkFileName("laporan_penting.pdf", true));
        assertTrue(GodmodeEngine.isExpendableJunkDirName(".FileManagerRecycler"));
        assertTrue(GodmodeEngine.isExpendableJunkDirName(".thumbnails"));
        assertFalse(GodmodeEngine.isExpendableJunkDirName("Download"));

        List<CognitiveSkills.UserFact> cleaned = CognitiveSkills.extractUserProfileFacts("namaku hasedaa bangsattt");
        assertEquals(1, cleaned.size());
        assertEquals("user_name", cleaned.get(0).key);
        assertEquals("hasedaa", cleaned.get(0).value);
        assertTrue(CognitiveSkills.extractUserProfileFacts("namaku bangsat anjing").isEmpty());

        CognitiveSkills.SkillActivation act = CognitiveSkills.analyzeSkill("oke", "auto", "Siang");
        String formalSys = CognitiveSkills.buildAssistantSystemPrompt(
                "GEANZ",
                act,
                "Bat 85%",
                "Pengguna ingin dipanggil Bos Haseda dan meminta asisten untuk berbicara secara formal dan patuh tanpa bersikap sok akrab.",
                "",
                ""
        );
        assertTrue(formalSys.contains("PATUH & FORMAL"));
        assertFalse(formalSys.contains("witty tipis"));

        // Verification Gate blocks premature `done` on close-app goals if only recents/home ran without dismiss
        assertTrue(AgentLoopEngine.shouldRejectPrematureDone(
                false, false, 2, 100,
                "Semua aplikasi di recent apps sudah ditutup dan kembali ke home screen.",
                "tutup semua aplikasi yang terbuka di recent apps",
                Arrays.asList("Step 1: recents() -> OK", "Step 2: home() -> OK")
        ));
        assertFalse(AgentLoopEngine.shouldRejectPrematureDone(
                false, false, 2, 100,
                "Semua aplikasi sudah ditutup.",
                "tutup semua aplikasi yang terbuka di recent apps",
                Arrays.asList("Step 1: recents() -> OK", "Step 2: tap_text(Tutup) -> OK")
        ));
    }
}
