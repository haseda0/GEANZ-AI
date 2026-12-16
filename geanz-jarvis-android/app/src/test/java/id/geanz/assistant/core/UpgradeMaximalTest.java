package id.geanz.assistant.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import id.geanz.assistant.data.MemoryDb;
import id.geanz.assistant.device.PhoneAgentLoop;

/**
 * TDD tests verifying zero-LLM profile extraction, multi-turn conversation arrays,
 * SPKI/leaf TLS pinning helpers, and hardened shell command policy.
 */
public class UpgradeMaximalTest {

    @Test
    public void extractsShortUserIdentityAndPreferencesAtZeroCost() {
        List<CognitiveSkills.UserFact> shortFacts = CognitiveSkills.extractUserProfileFacts("namaku Lan");
        assertEquals(1, shortFacts.size());
        assertEquals("user_name", shortFacts.get(0).key);
        assertEquals("Lan", shortFacts.get(0).value);
        assertEquals(3, shortFacts.get(0).importance);

        List<CognitiveSkills.UserFact> richFacts = CognitiveSkills.extractUserProfileFacts(
                "panggil aku Bos Haseda dong, hero favoritku Gusion");
        assertTrue(richFacts.stream().anyMatch(f -> "user_name".equals(f.key) && "Bos Haseda".equals(f.value)));
        assertTrue(richFacts.stream().anyMatch(f -> "favorite_hero".equals(f.key) && "Gusion".equals(f.value)));

        assertTrue(CognitiveSkills.extractUserProfileFacts("siapa namaku").isEmpty());
        assertTrue(CognitiveSkills.extractUserProfileFacts("namaku siapa ya?").isEmpty());
    }

    @Test
    public void buildsTrueMultiTurnGeminiAndOpenAiPayloadsWithoutDuplicateTail() throws Exception {
        List<MemoryDb.ChatTurn> turns = Arrays.asList(
                new MemoryDb.ChatTurn("user", "namaku Lan"),
                new MemoryDb.ChatTurn("model", "Siap Lan, sudah aku catat ya!"),
                new MemoryDb.ChatTurn("user", "lanjut bantu cek jadwal")
        );
        JSONArray gContents = LlmClient.buildGeminiContents(turns, "lanjut bantu cek jadwal", null, null, null, null);
        assertEquals(3, gContents.length());
        assertEquals("user", gContents.getJSONObject(0).getString("role"));
        assertEquals("model", gContents.getJSONObject(1).getString("role"));
        assertEquals("user", gContents.getJSONObject(2).getString("role"));
        assertEquals("lanjut bantu cek jadwal",
                gContents.getJSONObject(2).getJSONArray("parts").getJSONObject(0).getString("text"));

        JSONArray oMsgs = LlmClient.buildOpenAiMessages("SYSTEM PROMPT", turns, "lanjut bantu cek jadwal", null, null);
        assertEquals(4, oMsgs.length());
        assertEquals("system", oMsgs.getJSONObject(0).getString("role"));
        assertEquals("assistant", oMsgs.getJSONObject(2).getString("role"));
        assertEquals("user", oMsgs.getJSONObject(3).getString("role"));
    }

    @Test
    public void hardenedShellPolicyBlocksExploitPatternsAndAllowsLegitOps() {
        assertNotNull(ShellCommandPolicy.validate("find /sdcard -exec sh -c id \\;"));
        assertNotNull(ShellCommandPolicy.validate("sqlite3 /data/data/db .shell"));
        assertNotNull(ShellCommandPolicy.validate("content delete --uri content://settings/system"));
        assertNotNull(ShellCommandPolicy.validate("grep -f /etc/hosts /sdcard/a.txt"));
        assertNotNull(ShellCommandPolicy.validate("cmd evil_service x"));
        assertNotNull(ShellCommandPolicy.validate("rm -rf /sdcard/Android/data/id.geanz.assistant/cache/../../../../sdcard/DCIM"));

        assertNull(ShellCommandPolicy.validate("find /sdcard/Download -maxdepth 3"));
        assertNull(ShellCommandPolicy.validate("content query --uri content://contacts/phones"));
        assertNull(ShellCommandPolicy.validate("cmd bluetooth_manager enable"));
        assertNull(ShellCommandPolicy.validate("rm -f /data/local/tmp/geanz_ui.xml"));
    }

    @Test
    public void shizukuUiTreeExcludesPasswordNodesEvenWhenXmlInjected() {
        String xml = "<hierarchy>"
                + "<node text=\"123456\" password=\"true\" class=\"android.widget.EditText\" package=\"com.demo\" clickable=\"true\" editable=\"true\" bounds=\"[10,10][200,80]\" />"
                + "<node text=\"Masuk\" class=\"android.widget.Button\" package=\"com.demo\" clickable=\"true\" editable=\"false\" bounds=\"[10,120][200,200]\" />"
                + "</hierarchy>";
        ShizukuUiTree.DumpResult dump = ShizukuUiTree.parse(xml, 2000);
        assertFalse(dump.compactTree.contains("123456"));
        assertEquals(1, dump.nodes.size());
        assertEquals("Masuk", dump.nodes.get(0).text);
    }

    @Test
    public void intentRouterHandlesInstantClockCloseAllAndMlbbDirectPlay() {
        IntentRouter.Route clock = IntentRouter.route("jam berapa sekarang?");
        assertEquals("local_clock", clock.tool);

        IntentRouter.Route closeAll = IntentRouter.route("tutup semua aplikasi dong");
        assertEquals("close_all_apps", closeAll.tool);

        IntentRouter.Route mlbb = IntentRouter.route("main mobile legends dong");
        assertEquals("game_coach_play", mlbb.tool);

        IntentRouter.Route stretched = IntentRouter.route("maiiin mlbb sekarangg");
        assertEquals("game_coach_play", stretched.tool);

        assertTrue(PhoneAgentLoop.isMobaPackage("com.mobile.legends"));
        assertTrue(GameVisionAnalyzer.isGameCombatCommand("bantu main mlbb dan menangkan"));
    }

    @Test
    public void pureJvmMobaVisionAndDHashDetectAcceptInMatchAndChange() {
        int w = 100;
        int h = 50;
        int[] acceptFrame = new int[w * h];
        int bg = (0xFF << 24) | (35 << 16) | (45 << 8) | 60;
        Arrays.fill(acceptFrame, bg);
        for (int y = 33; y <= 38; y++) {
            for (int x = 42; x <= 57; x++) {
                acceptFrame[y * w + x] = (0xFF << 24) | (30 << 16) | (205 << 8) | 235;
            }
        }
        GameVisionAnalyzer.MobaInsight accept = GameVisionAnalyzer.analyzeMobaArgbGrid(acceptFrame, w, h);
        assertEquals(GameVisionAnalyzer.MOBA_PHASE_MATCH_FOUND, accept.phase);
        assertEquals(GameVisionAnalyzer.MOBA_ACT_TAP_ACCEPT, accept.recommendedAction);

        int[] inMatch = new int[w * h];
        Arrays.fill(inMatch, (0xFF << 24) | (55 << 16) | (75 << 8) | 55);
        for (int y = 2; y <= 11; y++) {
            for (int x = 3; x <= 19; x++) inMatch[y * w + x] = (0xFF << 24) | (30 << 16) | (165 << 8) | 190;
        }
        for (int y = 37; y <= 44; y++) {
            for (int x = 86; x <= 93; x++) inMatch[y * w + x] = (0xFF << 24) | (210 << 16) | (175 << 8) | 70;
        }
        for (int y = 39; y <= 43; y++) {
            for (int x = 72; x <= 78; x++) inMatch[y * w + x] = (0xFF << 24) | (60 << 16) | (190 << 8) | 240;
        }
        for (int y = 18; y <= 20; y++) {
            for (int x = 60; x <= 66; x++) inMatch[y * w + x] = (0xFF << 24) | (240 << 16) | (35 << 8) | 35;
        }
        GameVisionAnalyzer.MobaInsight combat = GameVisionAnalyzer.analyzeMobaArgbGrid(inMatch, w, h);
        assertEquals(GameVisionAnalyzer.MOBA_PHASE_IN_MATCH, combat.phase);
        assertTrue(combat.hasEnemyTarget);
        assertTrue(combat.skill1Ready);
        assertEquals(GameVisionAnalyzer.MOBA_ACT_COMBAT_ATTACK, combat.recommendedAction);

        assertEquals(0, GameVisionAnalyzer.dHashDiffPct(combat.dHash, combat.dHash));
    }

    @Test
    public void smartReplyChatRoutingCapturesTargetAndShortReply() {
        IntentRouter.Route exactReply = IntentRouter.route("balas chat Margareth: bentar aku jalan ya");
        assertEquals("reply_notification", exactReply.tool);
        assertEquals("Margareth|bentar aku jalan ya", exactReply.arg);

        IntentRouter.Route autoTarget = IntentRouter.route("balas chat margaret");
        assertEquals("smart_reply_chat", autoTarget.tool);
        assertEquals("margaret", autoTarget.arg);

        IntentRouter.Route stretchedShort = IntentRouter.route("balssss");
        assertEquals("smart_reply_chat", stretchedShort.tool);
        assertEquals("", stretchedShort.arg);

        IntentRouter.Route angryShort = IntentRouter.route("balass pesanyaaa bangsattt");
        assertEquals("smart_reply_chat", angryShort.tool);
        assertEquals("", angryShort.arg);

        IntentRouter.Route explainGuard = IntentRouter.route("kenapa balas chat margaret lama?");
        assertEquals("llm_chat", explainGuard.tool);
    }

    @Test
    public void fastUiScreenshotSkipsHeavyCaptureWhenRichA11yTreeExists() {
        assertFalse(AgentLoopEngine.shouldCaptureFastUiScreenshot(1, true, 550, false, false, false));
        assertFalse(AgentLoopEngine.shouldCaptureFastUiScreenshot(5, true, 550, false, false, false));
        assertTrue(AgentLoopEngine.shouldCaptureFastUiScreenshot(1, true, 120, false, false, false));
        assertTrue(AgentLoopEngine.shouldCaptureFastUiScreenshot(2, false, 900, false, false, false));
        assertTrue(AgentLoopEngine.shouldCaptureFastUiScreenshot(2, true, 900, true, false, false));
        assertTrue(AgentLoopEngine.shouldCaptureFastUiScreenshot(2, true, 900, false, false, true));
    }

    @Test
    public void geminiConfigAppliesZeroThinkingBudgetAcrossFlashLiteAndUiSteps() throws Exception {
        JSONObject flashLite = LlmClient.buildGeminiGenerationConfig(
                "gemini-3.5-flash-lite", 0.35f, false, true, 520, false, true);
        assertEquals(520, flashLite.getInt("maxOutputTokens"));
        assertEquals(0, flashLite.getJSONObject("thinkingConfig").getInt("thinkingBudget"));

        JSONObject uiJson = LlmClient.buildGeminiGenerationConfig(
                "gemini-3.5-flash", 0.2f, true, true, 380, false, true);
        assertEquals("application/json", uiJson.getString("responseMimeType"));
        assertEquals(0, uiJson.getJSONObject("thinkingConfig").getInt("thinkingBudget"));

        JSONObject superMode = LlmClient.buildGeminiGenerationConfig(
                "gemini-3.5-flash", 0.5f, false, false, 1400, false, true);
        assertFalse(superMode.has("thinkingConfig"));

        JSONObject retryNoThink = LlmClient.buildGeminiGenerationConfig(
                "gemini-3.5-flash-lite", 0.35f, false, true, 520, false, false);
        assertFalse(retryNoThink.has("thinkingConfig"));
    }

    @Test
    public void suggestionFollowupConfirmAndCommandNormalizationWork() {
        assertTrue(CognitiveSkills.isShortConfirmCommand("jalankann"));
        assertTrue(CognitiveSkills.isShortConfirmCommand("iyaaaaa"));
        assertTrue(CognitiveSkills.isShortConfirmCommand("gass"));
        assertFalse(CognitiveSkills.isShortConfirmCommand("jelaskan dulu maksudnya"));

        String normalized = CognitiveSkills.normalizeSuggestedCommand(
                "send_whatsapp_message(contact=\"Margareth\", message=\"Otw bentar lagi ya!\")");
        assertEquals("balas Margareth: Otw bentar lagi ya!", normalized);
    }
}
