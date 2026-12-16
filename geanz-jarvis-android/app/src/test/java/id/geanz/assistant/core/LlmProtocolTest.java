package id.geanz.assistant.core;

import org.junit.Test;
import static org.junit.Assert.*;

public class LlmProtocolTest {

    @Test
    public void masksAndPreservesSecretsSafely() {
        assertEquals("", LlmProtocol.maskSecret(""));
        assertEquals("••••", LlmProtocol.maskSecret("short"));
        assertEquals("AI••••", LlmProtocol.maskSecret("AIzaSyABC123456789"));

        assertTrue(LlmProtocol.shouldPreserveMasked("••••"));
        assertTrue(LlmProtocol.shouldPreserveMasked("AI••••"));
        assertFalse(LlmProtocol.shouldPreserveMasked("AIzaSyNEWKEY12345"));
    }

    @Test
    public void escapesJsonAndValidatesUrls() {
        assertEquals("halo \\\"dunia\\\"\\nbaris\\\\2", LlmProtocol.escapeJson("halo \"dunia\"\nbaris\\2"));
        assertEquals("https://openrouter.ai/api/v1", LlmProtocol.normalizeBaseUrl("https://openrouter.ai/api/v1///"));
        assertTrue(LlmProtocol.isAllowedRemoteUrl("http://192.168.1.10:8795"));
        assertTrue(LlmProtocol.isAllowedRemoteUrl("https://jarvis.trycloudflare.com"));
        assertFalse(LlmProtocol.isAllowedRemoteUrl("javascript:alert(1)"));
        assertFalse(LlmProtocol.isAllowedRemoteUrl("file:///etc/passwd"));
        assertFalse(LlmProtocol.isAllowedRemoteUrl("http://evil-public-domain.com/api"));
        assertTrue(LlmProtocol.isAllowedRemoteUrl("http://10.46.199.42:8795"));
        assertTrue(LlmProtocol.isAllowedRemoteUrl("http://localhost:8795"));
    }

    @Test
    public void stripsMarkdownJsonFencesCleanly() {
        String raw = "```json\n{\"reply\":\"Halo!\"}\n```";
        assertEquals("{\"reply\":\"Halo!\"}", LlmProtocol.stripCodeFences(raw));

        String wrapped = "Baik saya kerjakan sekarang:\n```json\n{\"steps\":[{\"tool\":\"torch\",\"arg\":\"on\"}]}\n```";
        assertTrue(LlmProtocol.extractJsonPayload(wrapped).startsWith("{\"steps\""));
    }

    @Test
    public void collectsAndDeduplicatesMultiGeminiKeysCleanly() {
        assertEquals("AQ••••", LlmProtocol.maskSecret("AQ.Ab8RN6JzJRBoocZ123"));
        java.util.List<String> keys = LlmProtocol.collectGeminiKeys(
                "AQ.Ab8RN6JzJRBoocZ123, AQ.Ab8RN6Iwrf7Fuql456",
                "AQ.Ab8RN6JzJRBoocZ123\nAQ.Ab8RN6JP2Tuajin789"
        );
        assertEquals(3, keys.size());
        assertEquals("AQ.Ab8RN6JzJRBoocZ123", keys.get(0));
        assertEquals("AQ.Ab8RN6Iwrf7Fuql456", keys.get(1));
        assertEquals("AQ.Ab8RN6JP2Tuajin789", keys.get(2));
        assertTrue(LlmProtocol.collectGeminiKeys("", "").isEmpty());
    }

    @Test
    public void validatesHttpsLlmBaseAndBlocksPrivateWebResearchSsrf() {
        assertTrue(LlmProtocol.isAllowedPublicHttpsUrl("https://openrouter.ai/api/v1"));
        assertFalse(LlmProtocol.isAllowedPublicHttpsUrl("http://openrouter.ai/api/v1"));
        assertFalse(LlmProtocol.isAllowedPublicHttpsUrl("http://192.168.1.5:8080/v1"));

        assertTrue(LlmProtocol.isPublicWebUrl("https://news.google.com/rss"));
        assertFalse(LlmProtocol.isPublicWebUrl("http://127.0.0.1:8795/api/overview"));
        assertFalse(LlmProtocol.isPublicWebUrl("http://192.168.1.10/admin"));
        assertFalse(LlmProtocol.isPublicWebUrl("http://169.254.169.254/latest/meta-data"));
        assertFalse(LlmProtocol.isPublicWebUrl("http://localhost:8080"));
    }

    @Test
    public void classifiesSseStreamPrefixWithoutEarlyFenceMisclassification() {
        // Short ``` before "json" must remain pending rather than locking looksJsonPlan=false
        assertEquals(0, LlmProtocol.classifyStreamPlanPrefix("```", true));
        assertEquals(1, LlmProtocol.classifyStreamPlanPrefix("```json\n{", true));
        assertEquals(1, LlmProtocol.classifyStreamPlanPrefix("{\"steps\":", true));
        assertEquals(-1, LlmProtocol.classifyStreamPlanPrefix("Halo bos!", true));
        assertEquals(-1, LlmProtocol.classifyStreamPlanPrefix("```", false));
    }

    @Test
    public void extractsFirstBalancedJsonAndRepairsTrailingCommas() {
        String messy = "Oke dicoba:\n{\"action\":\"tap_xy\",\"rx\":500,\"ry\":600,}\nCatatan {extra prose}";
        String extracted = LlmProtocol.extractJsonPayload(messy);
        assertEquals("{\"action\":\"tap_xy\",\"rx\":500,\"ry\":600}", extracted);
        AgentLoopEngine.AgentDecision parsed = AgentLoopEngine.parseDecision(messy);
        assertTrue(parsed.valid);
        assertEquals(500, parsed.actions.get(0).rx);
    }
}
