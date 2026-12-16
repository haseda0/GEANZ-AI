package id.geanz.assistant.core;

import org.junit.Test;
import java.util.List;
import static org.junit.Assert.*;

public class EdgeDrmTest {

    @Test
    public void matchesOfficialEdgeTtsV2DrmVectors() {
        Object[][] vectors = {
                {0.0, "52BC7A17B50DFEC9-28C4394775C8751CD2F6859C030C06DB1489ACAB3B3A7651831FC26895177ED6"},
                {1700000000.0, "2CD23A2CA0B2595A-F3C846C370E05F9CC83ACC5F995C5F5D87A4D0F14CE8936A0F902E64099E38A2"},
                {1792999699.0, "438AE531E72CDC9F-FE2EB3B79D67BC38FC68D019BCD7293CBC9F13E91DCCE404EB7840B7D6137E94"},
                {1792999700.0, "438AE531E72CDC9F-FE2EB3B79D67BC38FC68D019BCD7293CBC9F13E91DCCE404EB7840B7D6137E94"},
                {1792999999.0, "781C1B76C9F739B3-1A772624F17530DF13FBF300637917F70D55C163861ADEC2DA70A248A0DE438A"},
                {1793000299.0, "2D53AE79BABA1836-B8B1E1EB63A0281B58B809609078BF1D6D5147978D4835960D423F7C73F4B098"},
                {2000000000.0, "2D62557F1142BC5D-FD9C30C68FF194A5EE6B45FEFC5E2BA1D1239F88A90569AB55CFFFAA7799F40E"},
                {1234567890.0, "BA405D1577B8E0CE-61F01E88539977A1A1E969572D82EECFA45FB1E5DEBD122D6ACBAF0054F959E5"},
                {1479341423.0, "B207AA6A4983A0C8-E1241EA0432F3D41EF96374F8AD279E84B2D2D8E528DA37D33AF9DCD9D3CE23C"}
        };
        for (Object[] row : vectors) {
            double ts = (Double) row[0];
            String expected = (String) row[1];
            assertEquals("Mismatch at timestamp " + ts, expected, EdgeDrm.generateSecMsGecV2(ts));
        }
    }

    @Test
    public void cleansMarkdownAndSplitsSentencesNaturally() {
        String md = "**Halo Haseda!** Cek info ini:\n- Poin pertama selesai.\n```java\nint x = 1;\n```\nLihat https://example.com untuk detail.";
        String clean = EdgeDrm.cleanForSpeech(md);
        assertFalse(clean.contains("**"));
        assertFalse(clean.contains("int x"));
        assertFalse(clean.contains("https://"));
        assertTrue(clean.contains("Halo Haseda!"));

        List<String> parts = EdgeDrm.splitSpeechSentences(
                "Kalimat pertama cukup panjang untuk menjadi satu segmen suara alami. Kalimat kedua juga jelas dan siap dibacakan segera!",
                95
        );
        assertEquals(2, parts.size());
        assertTrue(parts.get(0).endsWith("."));
        assertTrue(parts.get(1).endsWith("!"));
    }
}
