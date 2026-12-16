package id.geanz.assistant.core;

import org.junit.Test;
import static org.junit.Assert.*;

public class CognitiveSkillsTest {

    @Test
    public void extractsProactiveSuggestionChipsWithoutLeakingToSpeechOrBody() {
        String raw = "Sebaiknya bersihkan cache terlebih dahulu karena RAM sudah tinggi.\n\n"
                + "[[SARAN: Bersih Cache | bersihkan cache hp]]\n"
                + "[[SARAN: Cek App Berat | cek aplikasi berat]]\n"
                + "[[SARAN: Abaikan Keempat | extra]]\n"
                + "[[SARAN: Tidak Dipakai | overflow]]";

        CognitiveSkills.ParsedReply parsed = CognitiveSkills.extractSuggestions(raw);
        assertFalse(parsed.cleanMarkdown.contains("[[SARAN"));
        assertTrue(parsed.cleanMarkdown.contains("Sebaiknya bersihkan cache"));
        assertEquals(3, parsed.suggestions.size());
        assertEquals("Bersih Cache", parsed.suggestions.get(0).label);
        assertEquals("bersihkan cache hp", parsed.suggestions.get(0).command);
        assertEquals("Cek App Berat", parsed.suggestions.get(1).label);
    }

    @Test
    public void routesCognitiveSkillPlaybooksAccurately() {
        assertEquals("SYSTEMATIC_DEBUGGER", CognitiveSkills.selectCognitiveSkillName("kenapa kode Java ini error NullPointer?", "auto"));
        assertEquals("CODING_ARCHITECT", CognitiveSkills.selectCognitiveSkillName("tolong buatkan arsitektur script inventory game unity C#", "auto"));
        assertEquals("BRAINSTORM_PARTNER", CognitiveSkills.selectCognitiveSkillName("kasih ide konsep fitur baru biar aplikasi makin keren", "auto"));
        assertEquals("FIRST_PRINCIPLES_CHIEF", CognitiveSkills.selectCognitiveSkillName("kasih saran strategi bisnis terbaik untukku", "auto"));
        assertEquals("FIRST_PRINCIPLES_CHIEF", CognitiveSkills.selectCognitiveSkillName("halo jelaskan singkat", "super"));
        assertEquals("RESEARCH_SYNTHESIS", CognitiveSkills.selectCognitiveSkillName("apapun", "research"));
        assertEquals("CREATIVE_HUMANIZER", CognitiveSkills.selectCognitiveSkillName("tolong buatkan caption instagram yang santai dan gak lebay", "auto"));
        assertEquals("DEVICE_TRIAGE_STRATEGIST", CognitiveSkills.selectCognitiveSkillName("cek kenapa baterai boros dan notifikasi numpuk di hp", "auto"));
        assertEquals("AUTONOMOUS_AGENT_STRATEGIST", CognitiveSkills.selectCognitiveSkillName("jalankan otomatis buka whatsapp lalu kirim pesan ke budi", "auto"));
        assertEquals("CASUAL_BANTER", CognitiveSkills.selectCognitiveSkillName("halo apa kabar", "auto"));
    }

    @Test
    public void autoGateDisablesHeavySkillsAndChipsForCasualChat() {
        CognitiveSkills.SkillActivation casual = CognitiveSkills.analyzeSkill("wkwk lagi ngapain bro, santai dulu", "auto");
        assertEquals("CASUAL_BANTER", casual.skillName);
        assertFalse(casual.shouldEmitSkill);
        assertFalse(casual.allowSuggestionChips);
        assertTrue(casual.temperature >= 0.6f);
        assertTrue(casual.playbook.toLowerCase().contains("renyah"));

        CognitiveSkills.SkillActivation expert = CognitiveSkills.analyzeSkill("kenapa build gradle error missing dependency?", "auto");
        assertEquals("SYSTEMATIC_DEBUGGER", expert.skillName);
        assertTrue(expert.shouldEmitSkill);
        assertTrue(expert.allowSuggestionChips);
        assertTrue(expert.temperature <= 0.35f);
    }

    @Test
    public void extractsReflexionLessonsAndRanksRelevantMemories() {
        String lesson = CognitiveSkills.detectUserCorrectionLesson("jangan terlalu kaku dan jangan panggil aku cintaku ya bro");
        assertTrue(lesson.toLowerCase().contains("jangan"));

        assertEquals("", CognitiveSkills.detectUserCorrectionLesson("halo geanz apa kabar hari ini?"));

        java.util.List<CognitiveSkills.MemoryEntry> entries = java.util.Arrays.asList(
                new CognitiveSkills.MemoryEntry("User suka kopi hitam setiap pagi", "preference", 1),
                new CognitiveSkills.MemoryEntry("Sedang mengembangkan game Unity bernama Haseda Ronin", "fact", 2),
                new CognitiveSkills.MemoryEntry("Hindari bahasa kaku atau panggilan lebay saat mengobrol", "lesson", 3)
        );
        java.util.List<CognitiveSkills.MemoryEntry> ranked = CognitiveSkills.rankMemoryEntries(entries, "tolong optimasi script player di unity game ronin", 2);
        assertEquals(2, ranked.size());
        assertTrue(ranked.get(0).content.contains("Haseda Ronin"));
        assertTrue(ranked.get(1).tags.equals("lesson"));
    }

    @Test
    public void buildsNaturalCasualPromptVsSpecialistSkillPrompt() {
        CognitiveSkills.SkillActivation casual = CognitiveSkills.analyzeSkill("halo bro", "auto", "Malam");
        String casualSys = CognitiveSkills.buildAssistantSystemPrompt("GEANZ", casual, "Baterai 80%", "", "", "");
        assertFalse(casualSys.contains("Chief-of-Staff"));
        assertFalse(casualSys.contains("[[SARAN:"));
        assertTrue(casualSys.contains("renyah"));

        CognitiveSkills.SkillActivation expert = CognitiveSkills.analyzeSkill("kenapa Unity C# crash saat start?", "auto", "Malam");
        String expertSys = CognitiveSkills.buildAssistantSystemPrompt("GEANZ", expert, "Baterai 80%", "", "", "");
        assertTrue(expertSys.contains("SKILL AKTIF"));
        assertTrue(expertSys.contains("[[SARAN:"));
    }

    @Test
    public void describesIndonesianTimeWindows() {
        assertEquals("Dini Hari", CognitiveSkills.describeTimeWindow(2));
        assertEquals("Pagi", CognitiveSkills.describeTimeWindow(8));
        assertEquals("Siang", CognitiveSkills.describeTimeWindow(13));
        assertEquals("Sore", CognitiveSkills.describeTimeWindow(17));
        assertEquals("Malam", CognitiveSkills.describeTimeWindow(22));
    }

    @Test
    public void doesNotTriggerAutonomousAgentOnGameQuestionsOrFeedback() {
        assertNotEquals("AUTONOMOUS_AGENT_STRATEGIST",
                CognitiveSkills.selectCognitiveSkillName("lu ngertii ngk sih cara main delta force jawab", "auto"));
        assertNotEquals("AUTONOMOUS_AGENT_STRATEGIST",
                CognitiveSkills.selectCognitiveSkillName("gue tanya bukan suruh main delta force", "auto"));
        assertEquals("AUTONOMOUS_AGENT_STRATEGIST",
                CognitiveSkills.selectCognitiveSkillName("tolong mainkan delta force dengan mode pro", "auto"));
    }
}
