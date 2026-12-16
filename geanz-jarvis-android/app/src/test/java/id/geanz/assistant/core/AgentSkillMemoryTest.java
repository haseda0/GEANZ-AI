package id.geanz.assistant.core;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public class AgentSkillMemoryTest {

    @Test
    public void ranksPackageMatchedReflexionLessonsHighest() {
        AgentSkillMemory.LessonEntry genericTip = new AgentSkillMemory.LessonEntry(
                1, "tip", "", "buka youtube", "", "", "Pakai open_app lalu type_and_send", 2
        );
        AgentSkillMemory.LessonEntry deltaFix = new AgentSkillMemory.LessonEntry(
                2, "reflexion", "com.garena.game.df", "main delta force",
                "tap_xy @(500,500)", "Layar landscape dan tombol Start di kanan bawah",
                "Ketuk tombol Mulai di rx=850, ry=880 lalu pakai move_fire", 3
        );
        List<AgentSkillMemory.LessonEntry> ranked = AgentSkillMemory.rankLessons(
                Arrays.asList(genericTip, deltaFix),
                "mainkan delta force dan tembak",
                "com.garena.game.df",
                3
        );
        assertEquals(2, ranked.size());
        assertEquals(2L, ranked.get(0).id);
    }

    @Test
    public void mergesBaselineHudWithCalibratedCoordinates() {
        List<AgentSkillMemory.HudTarget> custom = AgentSkillMemory.parseHudSpec("fire:880,715;ads:920,480");
        assertEquals(2, custom.size());

        List<AgentSkillMemory.HudTarget> merged = AgentSkillMemory.mergeHudTargets("com.garena.game.df", custom);
        AgentSkillMemory.HudTarget fire = null;
        AgentSkillMemory.HudTarget joystick = null;
        for (AgentSkillMemory.HudTarget t : merged) {
            if ("fire".equals(t.label)) fire = t;
            if ("joystick".equals(t.label)) joystick = t;
        }
        assertNotNull(fire);
        assertEquals(880, fire.rx);
        assertEquals(3, fire.confidence);
        assertNotNull(joystick);
        assertEquals(190, joystick.rx);
        assertEquals(2, joystick.confidence);

        List<AgentSkillMemory.HudTarget> baseDf = AgentSkillMemory.getBaselineGameHud("com.garena.game.df");
        AgentSkillMemory.HudTarget baseFire = null;
        AgentSkillMemory.HudTarget baseReload = null;
        for (AgentSkillMemory.HudTarget t : baseDf) {
            if ("fire".equals(t.label)) baseFire = t;
            if ("reload".equals(t.label)) baseReload = t;
        }
        assertNotNull(baseFire);
        assertEquals(830, baseFire.rx);
        assertEquals(690, baseFire.ry);
        assertNotNull(baseReload);
        assertEquals(745, baseReload.rx);
        assertEquals(765, baseReload.ry);
    }

    @Test
    public void detectsRecoverableFailuresAndFiltersPoisonedMemory() {
        assertTrue(AgentSkillMemory.detectErrorSignal("ui_agent", "Agen berhenti lebih awal karena layar tidak berubah."));
        assertTrue(AgentSkillMemory.detectErrorSignal("device_mode", "Layanan Shizuku belum berjalan."));
        assertFalse(AgentSkillMemory.detectErrorSignal("device_mode", "Mode Dewa (Smooth 120Hz) diaktifkan!"));

        assertTrue(AgentSkillMemory.isPoisonedPersonaMemory("Pengguna menyapa dirinya dengan nama 'Cinta'."));
        assertFalse(AgentSkillMemory.isPoisonedPersonaMemory("Pengguna menyukai mode gaming 120Hz untuk Delta Force."));
    }
}
