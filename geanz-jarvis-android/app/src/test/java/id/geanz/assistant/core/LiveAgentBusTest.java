package id.geanz.assistant.core;

import org.junit.Test;
import static org.junit.Assert.*;

public class LiveAgentBusTest {

    @Test
    public void coordinatesForegroundAndBackgroundWakeHandoff() {
        LiveAgentBus bus = LiveAgentBus.getInstance();
        bus.setLiveServiceActive(false);
        bus.setMainForeground(false);
        bus.setWakeEnabled(false);

        assertFalse(bus.shouldBackgroundWakeListen());

        bus.setLiveServiceActive(true);
        bus.setWakeEnabled(true);
        assertTrue(bus.shouldBackgroundWakeListen());

        bus.setMainForeground(true);
        assertFalse("Background wake must yield when MainActivity is foreground", bus.shouldBackgroundWakeListen());

        bus.setMainForeground(false);
        assertTrue("Background wake must resume when MainActivity pauses", bus.shouldBackgroundWakeListen());

        bus.setWakeEnabled(false);
        assertFalse(bus.shouldBackgroundWakeListen());
    }

    @Test
    public void notifiesObserversOfStepAndIncomingAlert() {
        LiveAgentBus bus = LiveAgentBus.getInstance();
        final String[] lastStep = {""};
        final String[] lastAlert = {""};
        LiveAgentBus.Listener l = new LiveAgentBus.Listener() {
            @Override public void onStateChanged(LiveAgentBus.Snapshot snapshot) {}
            @Override public void onAgentStep(String stepText) { lastStep[0] = stepText; }
            @Override public void onIncomingAlert(String appName, String sender, String preview) {
                lastAlert[0] = appName + "|" + sender + "|" + preview;
            }
            @Override public void onCommandFinished(String userPrompt, String reply, String engine, String tool) {}
        };
        bus.addListener(l);
        try {
            bus.publishStep("Langkah 2: Membuka YouTube");
            assertEquals("Langkah 2: Membuka YouTube", lastStep[0]);

            bus.publishIncomingAlert("WhatsApp", "Budi", "OTW sekarang");
            assertEquals("WhatsApp|Budi|OTW sekarang", lastAlert[0]);
            assertTrue(bus.snapshot().lastAlertText.contains("OTW sekarang"));
        } finally {
            bus.removeListener(l);
            bus.setPhase("idle");
        }
    }
}
