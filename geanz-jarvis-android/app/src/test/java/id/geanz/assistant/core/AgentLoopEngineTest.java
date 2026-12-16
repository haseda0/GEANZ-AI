package id.geanz.assistant.core;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class AgentLoopEngineTest {

    @Test
    public void defaultsToHundredStepsAndClampsBounds() {
        assertEquals(100, AgentLoopEngine.DEFAULT_MAX_STEPS);
        assertEquals(20, AgentLoopEngine.MAX_PLAN_TOOLS);
        assertEquals(100, AgentLoopEngine.clampMaxSteps(0));
        assertEquals(100, AgentLoopEngine.clampMaxSteps(-5));
        assertEquals(10, AgentLoopEngine.clampMaxSteps(3));
        assertEquals(100, AgentLoopEngine.clampMaxSteps(100));
        assertEquals(200, AgentLoopEngine.clampMaxSteps(999));
    }

    @Test
    public void parsesSingleActionAndMicroBatchActionsCappedAtFour() {
        String singleRaw = "{\"action\":\"type_and_send\",\"target\":\"Ketik pesan\",\"text\":\"Semangat ya!\",\"x\":500,\"y\":2100,\"reason\":\"Ketik dan langsung kirim\"}";
        AgentLoopEngine.AgentDecision single = AgentLoopEngine.parseDecision(singleRaw);
        assertTrue(single.valid);
        assertEquals(1, single.actions.size());
        assertEquals("type_and_send", single.actions.get(0).action);
        assertEquals("Ketik pesan", single.actions.get(0).target);
        assertEquals("Semangat ya!", single.actions.get(0).text);
        assertEquals(500, single.actions.get(0).x);
        assertEquals(2100, single.actions.get(0).y);

        String batchRaw = "Baik, saya jalankan beruntun:\n```json\n"
                + "{\"actions\":["
                + "{\"action\":\"tap_text\",\"target\":\"Cari\"},"
                + "{\"action\":\"type\",\"target\":\"Cari\",\"text\":\"Margaretha\"},"
                + "{\"action\":\"tap_text\",\"target\":\"Margaretha\"},"
                + "{\"action\":\"type_and_send\",\"target\":\"Ketik pesan\",\"text\":\"Semangat!\"},"
                + "{\"action\":\"back\",\"reason\":\"Ekstra ke-5 harus dipotong\"}"
                + "],\"reason\":\"Buka chat dan kirim\"}\n```";
        AgentLoopEngine.AgentDecision batch = AgentLoopEngine.parseDecision(batchRaw);
        assertTrue(batch.valid);
        assertEquals(4, batch.actions.size());
        assertEquals("tap_text", batch.actions.get(0).action);
        assertEquals("type_and_send", batch.actions.get(3).action);
    }

    @Test
    public void slidesLongHistoryForHundredStepExecution() {
        List<String> full = new ArrayList<>();
        for (int i = 1; i <= 40; i++) {
            full.add("Step " + i + ": tap_text(Btn" + i + ") -> OK");
        }
        String compact = AgentLoopEngine.formatHistoryWindow(full, 14);
        assertTrue(compact.contains("26 langkah awal"));
        assertFalse(compact.contains("Step 1: tap_text(Btn1)"));
        assertTrue(compact.contains("Step 27: tap_text(Btn27)"));
        assertTrue(compact.contains("Step 40: tap_text(Btn40)"));
    }

    @Test
    public void detectsStagnationLoopAndForcesVisualRecoveryBeforeAbort() {
        AgentLoopEngine.ProgressTracker tracker = new AgentLoopEngine.ProgressTracker();
        String sameTree = "Pkg=com.whatsapp\n[1] <ImageView> desc=\"Kirim\" @(990,2200)";

        for (int i = 1; i <= 2; i++) {
            AgentLoopEngine.LoopCheck chk = tracker.record("com.whatsapp", sameTree, "tap_text|Kirim|", true);
            assertFalse(chk.loopWarning);
            assertFalse(chk.shouldAbort);
        }

        AgentLoopEngine.LoopCheck third = tracker.record("com.whatsapp", sameTree, "tap_text|Kirim|", true);
        assertTrue(third.loopWarning);
        assertFalse(third.shouldAbort);
        assertTrue(third.warningHint.contains("PERINGATAN LOOP"));

        AgentLoopEngine.LoopCheck fourth = tracker.record("com.whatsapp", sameTree, "tap_text|Kirim|", true);
        AgentLoopEngine.LoopCheck fifth = tracker.record("com.whatsapp", sameTree, "tap_text|Kirim|", true);
        assertFalse(fourth.shouldAbort);
        assertFalse(fifth.shouldAbort);

        AgentLoopEngine.LoopCheck sixth = tracker.record("com.whatsapp", sameTree, "tap_text|Kirim|", true);
        assertTrue(sixth.shouldAbort);
        assertFalse(sixth.abortReason.isEmpty());
    }

    @Test
    public void detectsTwoStepPingPongOscillationBetweenScreens() {
        AgentLoopEngine.ProgressTracker tracker = new AgentLoopEngine.ProgressTracker();
        String homeTree = "Pkg=com.android.settings\n[1] <TextView> text=\"SIM\" @(300,600)";
        String simTree = "Pkg=com.android.phone\n[1] <TextView> text=\"Kartu SIM\" @(300,300)";

        assertFalse(tracker.record("com.android.settings", homeTree, "tap_text|SIM|", true).loopWarning);
        assertFalse(tracker.record("com.android.phone", simTree, "back||", true).loopWarning);
        assertFalse(tracker.record("com.android.settings", homeTree, "tap_text|SIM|", true).loopWarning);
        assertFalse(tracker.record("com.android.phone", simTree, "back||", true).loopWarning);

        // 3rd cycle back on Home -> triggers oscillation warning
        AgentLoopEngine.LoopCheck warn = tracker.record("com.android.settings", homeTree, "tap_text|SIM|", true);
        assertTrue(warn.loopWarning);
        assertFalse(warn.shouldAbort);
        assertTrue(warn.warningHint.contains("OSILASI"));

        // Further unresolved cycles eventually abort cleanly
        tracker.record("com.android.phone", simTree, "back||", true);
        tracker.record("com.android.settings", homeTree, "tap_text|SIM|", true);
        AgentLoopEngine.LoopCheck stop = tracker.record("com.android.phone", simTree, "back||", true);
        assertTrue(stop.shouldAbort);
        assertFalse(stop.abortReason.isEmpty());
    }

    @Test
    public void detectsPackagePingPongEvenWhenDynamicUiTextChanges() {
        AgentLoopEngine.ProgressTracker tracker = new AgentLoopEngine.ProgressTracker();
        for (int i = 1; i <= 2; i++) {
            assertFalse(tracker.record("com.android.settings", "Clock 03:0" + i, "tap_xy|k|" + i, true).loopWarning);
            assertFalse(tracker.record("com.oplus.wirelesssettings", "WiFi Scan #" + i, "back||", true).loopWarning);
        }
        AgentLoopEngine.LoopCheck warn = tracker.record("com.android.settings", "Clock 03:09", "tap_xy|k|3", true);
        assertTrue(warn.loopWarning);
        assertTrue(warn.warningHint.contains("OSILASI"));
    }

    @Test
    public void decidesSmartScreenshotCapture() {
        assertTrue(AgentLoopEngine.shouldCaptureScreenshot(1, true, 1200, false, false));
        assertFalse(AgentLoopEngine.shouldCaptureScreenshot(2, true, 1200, false, false));
        assertTrue(AgentLoopEngine.shouldCaptureScreenshot(2, false, 1200, false, false));
        assertTrue(AgentLoopEngine.shouldCaptureScreenshot(2, true, 120, false, false));
        assertTrue(AgentLoopEngine.shouldCaptureScreenshot(3, true, 1200, true, false));
        assertTrue(AgentLoopEngine.shouldCaptureScreenshot(3, true, 1200, false, true));
        assertTrue(AgentLoopEngine.shouldCaptureScreenshot(5, true, 1200, false, false));
    }

    @Test
    public void breaksMicroBatchAfterScreenTransitionActions() {
        assertTrue(AgentLoopEngine.shouldObserveAfterAction("open_app"));
        assertTrue(AgentLoopEngine.shouldObserveAfterAction("home"));
        assertTrue(AgentLoopEngine.shouldObserveAfterAction("back"));
        assertTrue(AgentLoopEngine.shouldObserveAfterAction("scroll"));
        assertTrue(AgentLoopEngine.shouldObserveAfterAction("swipe"));
        assertFalse(AgentLoopEngine.shouldObserveAfterAction("tap_xy"));
        assertFalse(AgentLoopEngine.shouldObserveAfterAction("type"));
    }

    @Test
    public void resolvesNormalizedVisionCoordinatesAcrossAnyResolution() {
        String raw = "{\"action\":\"tap_xy\",\"rx\":500,\"ry\":750,\"rx2\":250,\"ry2\":100,\"reason\":\"Ketuk tombol game\"}";
        AgentLoopEngine.AgentDecision d = AgentLoopEngine.parseDecision(raw);
        assertTrue(d.valid);
        AgentLoopEngine.AgentAction act = d.actions.get(0);
        int[] pt = AgentLoopEngine.resolvePrimaryPoint(act, 1080, 2400);
        assertEquals(540, pt[0]);
        assertEquals(1800, pt[1]);

        int[] endPt = AgentLoopEngine.resolveEndPoint(act, 1080, 2400);
        assertEquals(270, endPt[0]);
        assertEquals(240, endPt[1]);

        // Raw pixel coordinates still take precedence when rx/ry are omitted.
        AgentLoopEngine.AgentAction rawAct = new AgentLoopEngine.AgentAction("tap_xy", "", "", 320, 910, 0, 0, -1, -1, -1, -1, "");
        int[] directPt = AgentLoopEngine.resolvePrimaryPoint(rawAct, 1080, 2400);
        assertEquals(320, directPt[0]);
        assertEquals(910, directPt[1]);
    }

    @Test
    public void includesCoordinatesInActionSignature() {
        AgentLoopEngine.AgentAction a1 = new AgentLoopEngine.AgentAction("tap_xy", "btn", "", 100, 200, 0, 0, 0, 0, 0, 0, "");
        AgentLoopEngine.AgentAction a2 = new AgentLoopEngine.AgentAction("tap_xy", "btn", "", 520, 880, 0, 0, 0, 0, 0, 0, "");
        assertNotEquals(a1.signature(), a2.signature());
    }

    @Test
    public void parsesGameActionsDurationRepeatAndLandscapeCoords() {
        String raw = "{\"actions\":["
                + "{\"action\":\"joystick\",\"rx\":160,\"ry\":740,\"rx2\":160,\"ry2\":480,\"duration\":1500,\"reason\":\"Jalan maju\"},"
                + "{\"action\":\"drag\",\"rx\":600,\"ry\":500,\"rx2\":720,\"ry2\":500,\"duration_ms\":420,\"reason\":\"Putar kamera\"},"
                + "{\"action\":\"burst\",\"rx\":860,\"ry\":720,\"repeat\":6,\"reason\":\"Tembak beruntun\"}"
                + "],\"reason\":\"Kombo Delta Force\"}";
        AgentLoopEngine.AgentDecision dec = AgentLoopEngine.parseDecision(raw);
        assertTrue(dec.valid);
        assertEquals(3, dec.actions.size());

        AgentLoopEngine.AgentAction joy = dec.actions.get(0);
        assertEquals("joystick", joy.action);
        assertEquals(1500, joy.durationMs);
        assertEquals(1, joy.repeat);
        int[] p1 = AgentLoopEngine.resolvePrimaryPoint(joy, 2400, 1080);
        int[] p2 = AgentLoopEngine.resolveEndPoint(joy, 2400, 1080);
        assertEquals(384, p1[0]);
        assertEquals(799, p1[1]);
        assertEquals(384, p2[0]);
        assertEquals(518, p2[1]);

        AgentLoopEngine.AgentAction drag = dec.actions.get(1);
        assertEquals(420, drag.durationMs);
        assertFalse(AgentLoopEngine.shouldObserveAfterAction("joystick"));
        assertFalse(AgentLoopEngine.shouldObserveAfterAction("drag"));

        AgentLoopEngine.AgentAction burst = dec.actions.get(2);
        assertEquals(6, burst.repeat);
        assertNotEquals(joy.signature(), drag.signature());
    }

    @Test
    public void allowsLongerMovementSequenceWhenUiTreeEmptyForGames() {
        AgentLoopEngine.ProgressTracker tracker = new AgentLoopEngine.ProgressTracker();
        for (int i = 1; i <= 4; i++) {
            AgentLoopEngine.LoopCheck chk = tracker.record("com.garena.game.df", "", "joystick|maju", true);
            assertFalse("Game cycle " + i + " should not warn early", chk.loopWarning);
            assertFalse(chk.shouldAbort);
        }
        AgentLoopEngine.LoopCheck fifth = tracker.record("com.garena.game.df", "", "joystick|maju", true);
        assertTrue(fifth.loopWarning);
        assertFalse(fifth.shouldAbort);
    }

    @Test
    public void parsesDualFingerProGameActionsInLandscape() {
        String dualRaw = "{\"action\":\"move_aim\",\"rx\":170,\"ry\":740,\"rx2\":170,\"ry2\":480,\"rx3\":620,\"ry3\":480,\"rx4\":760,\"ry4\":460,\"duration\":1200,\"reason\":\"Maju sambil putar kamera\"}";
        AgentLoopEngine.AgentDecision dec = AgentLoopEngine.parseDecision(dualRaw);
        assertTrue(dec.valid);
        AgentLoopEngine.AgentAction act = dec.actions.get(0);
        assertEquals("move_aim", act.action);
        int[] s2 = AgentLoopEngine.resolveSecondaryStartPoint(act, 2400, 1080);
        int[] e2 = AgentLoopEngine.resolveSecondaryEndPoint(act, 2400, 1080);
        assertEquals(1488, s2[0]);
        assertEquals(518, s2[1]);
        assertEquals(1824, e2[0]);
        assertEquals(497, e2[1]);
        assertFalse(AgentLoopEngine.shouldObserveAfterAction("move_aim"));
        assertFalse(AgentLoopEngine.shouldObserveAfterAction("strafe_fire"));
    }

    @Test
    public void detectsVisualStagnationWithSlightlyJitteredMenuTaps() {
        AgentLoopEngine.ProgressTracker tracker = new AgentLoopEngine.ProgressTracker();
        AgentLoopEngine.AgentAction tapA = new AgentLoopEngine.AgentAction("tap_xy", "", "", 960, 480, -1, -1, 410, 450, -1, -1, 0, 1, "tap");
        AgentLoopEngine.AgentAction tapB = new AgentLoopEngine.AgentAction("tap_xy", "", "", 975, 490, -1, -1, 418, 459, -1, -1, 0, 1, "tap2");
        assertEquals(tapA.loopBucketSignature(), tapB.loopBucketSignature());

        assertFalse(tracker.record("com.garena.game.df", "", tapA.loopBucketSignature(), true, 0).loopWarning);
        assertFalse(tracker.record("com.garena.game.df", "", tapB.loopBucketSignature(), true, 1).loopWarning);
        AgentLoopEngine.LoopCheck third = tracker.record("com.garena.game.df", "", tapA.loopBucketSignature(), true, 0);
        assertTrue(third.loopWarning);
        assertTrue(third.warningHint.contains("DEPLOY"));

        tracker.record("com.garena.game.df", "", tapB.loopBucketSignature(), true, 0);
        tracker.record("com.garena.game.df", "", tapA.loopBucketSignature(), true, 1);
        AgentLoopEngine.LoopCheck sixth = tracker.record("com.garena.game.df", "", tapB.loopBucketSignature(), true, 0);
        assertTrue(sixth.shouldAbort);
    }
}
