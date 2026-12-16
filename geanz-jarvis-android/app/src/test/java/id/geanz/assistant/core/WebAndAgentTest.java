package id.geanz.assistant.core;

import org.junit.Test;
import java.util.List;
import static org.junit.Assert.*;

public class WebAndAgentTest {

    @Test
    public void parsesGoogleNewsRssItemsCleanly() {
        String sampleRss = "<rss><channel>" +
                "<item><title>Berita Teknologi AI Terbaru - Kompas</title><link>https://example.com/1</link><pubDate>Sun, 06 Dec 2026</pubDate></item>" +
                "<item><title>Update Ekonomi Nasional &amp; Pasar - Tempo</title><link>https://example.com/2</link><pubDate>Sun, 06 Dec 2026</pubDate></item>" +
                "</channel></rss>";
        List<WebResearch.NewsItem> items = WebResearch.parseRssXml(sampleRss, 5);
        assertEquals(2, items.size());
        assertEquals("Berita Teknologi AI Terbaru - Kompas", items.get(0).title);
        assertEquals("Update Ekonomi Nasional & Pasar - Tempo", items.get(1).title);
        assertEquals("https://example.com/1", items.get(0).link);
    }

    @Test
    public void extractsCleanTextFromHtml() {
        String html = "<html><head><style>.x{color:red}</style><script>alert(1)</script></head>" +
                "<body><h1>Judul Berita</h1><p>Isi paragraf <b>penting</b> hari ini.</p></body></html>";
        String txt = WebResearch.extractReadableText(html, 500);
        assertTrue(txt.contains("Judul Berita"));
        assertTrue(txt.contains("Isi paragraf penting hari ini."));
        assertFalse(txt.contains("alert(1)"));
        assertFalse(txt.contains("color:red"));
    }

    @Test
    public void parsesMultiStepAgentPlanAndPrevToken() {
        String raw = "```json\n" +
                "{\"steps\":[{\"tool\":\"web_research\",\"arg\":\"berita AI Indonesia\"}," +
                "{\"tool\":\"whatsapp_send\",\"arg\":\"Margaretha|{{PREV}}\"}],\"reply\":\"Siap mencari berita dan membuka WhatsApp.\"}\n" +
                "```";
        AgentPlan plan = AgentPlan.parseFromLlm(raw);
        assertNotNull(plan);
        assertEquals(2, plan.steps.size());
        assertEquals("web_research", plan.steps.get(0).tool);
        assertEquals("berita AI Indonesia", plan.steps.get(0).arg);
        assertEquals("whatsapp_send", plan.steps.get(1).tool);
        assertEquals("Margaretha|{{PREV}}", plan.steps.get(1).arg);
        assertEquals("Margaretha|Ringkasan hari ini", AgentPlan.applyPrev("Margaretha|{{PREV}}", "Ringkasan hari ini"));

        String proseWrapped = "Baik, saya jalankan sekarang.\n```json\n{\"steps\":[{\"tool\":\"ui_agent\",\"arg\":\"buka YouTube dan putar video teratas\"}]}\n```";
        AgentPlan wrappedPlan = AgentPlan.parseFromLlm(proseWrapped);
        assertNotNull(wrappedPlan);
        assertEquals("ui_agent", wrappedPlan.steps.get(0).tool);
    }
}
