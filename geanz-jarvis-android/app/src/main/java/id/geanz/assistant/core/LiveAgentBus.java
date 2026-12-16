package id.geanz.assistant.core;

import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-JVM thread-safe state and event bus coordinating MainActivity, GeanzLiveService,
 * GeanzNotificationService, and autonomous UI execution across app boundaries.
 */
public final class LiveAgentBus {

    public interface Listener {
        void onStateChanged(Snapshot snapshot);
        void onAgentStep(String stepText);
        void onIncomingAlert(String appName, String sender, String preview);
        void onCommandFinished(String userPrompt, String reply, String engine, String tool);
    }

    public static final class Snapshot {
        public final boolean liveServiceActive;
        public final boolean mainForeground;
        public final boolean wakeEnabled;
        public final boolean overlayVisible;
        public final String phase;
        public final String stepText;
        public final String lastAlertText;

        public Snapshot(
                boolean liveServiceActive,
                boolean mainForeground,
                boolean wakeEnabled,
                boolean overlayVisible,
                String phase,
                String stepText,
                String lastAlertText
        ) {
            this.liveServiceActive = liveServiceActive;
            this.mainForeground = mainForeground;
            this.wakeEnabled = wakeEnabled;
            this.overlayVisible = overlayVisible;
            this.phase = phase == null ? "idle" : phase;
            this.stepText = stepText == null ? "" : stepText;
            this.lastAlertText = lastAlertText == null ? "" : lastAlertText;
        }
    }

    private static final LiveAgentBus INSTANCE = new LiveAgentBus();

    public static LiveAgentBus getInstance() {
        return INSTANCE;
    }

    private final CopyOnWriteArraySet<Listener> listeners = new CopyOnWriteArraySet<>();
    public final AtomicBoolean agentCancelled = new AtomicBoolean(false);

    private volatile boolean liveServiceActive = false;
    private volatile boolean mainForeground = false;
    private volatile boolean wakeEnabled = false;
    private volatile boolean overlayVisible = false;
    private volatile String phase = "idle";
    private volatile String stepText = "";
    private volatile String lastAlertText = "";

    private LiveAgentBus() {}

    public void addListener(Listener listener) {
        if (listener != null) listeners.add(listener);
    }

    public void removeListener(Listener listener) {
        if (listener != null) listeners.remove(listener);
    }

    public Snapshot snapshot() {
        return new Snapshot(
                liveServiceActive,
                mainForeground,
                wakeEnabled,
                overlayVisible,
                phase,
                stepText,
                lastAlertText
        );
    }

    public boolean shouldBackgroundWakeListen() {
        return liveServiceActive && wakeEnabled && !mainForeground;
    }

    public void setLiveServiceActive(boolean active) {
        liveServiceActive = active;
        if (!active) {
            overlayVisible = false;
        }
        notifyState();
    }

    public void setMainForeground(boolean fg) {
        mainForeground = fg;
        notifyState();
    }

    public void setWakeEnabled(boolean enabled) {
        wakeEnabled = enabled;
        notifyState();
    }

    public void setOverlayVisible(boolean visible) {
        overlayVisible = visible;
        notifyState();
    }

    public void setPhase(String nextPhase) {
        phase = (nextPhase == null || nextPhase.trim().isEmpty()) ? "idle" : nextPhase.trim();
        if ("idle".equals(phase)) {
            stepText = "";
        }
        notifyState();
    }

    public void publishStep(String step) {
        stepText = step == null ? "" : step.trim();
        Snapshot snap = snapshot();
        for (Listener l : listeners) {
            try {
                l.onAgentStep(stepText);
                l.onStateChanged(snap);
            } catch (Throwable ignored) {
            }
        }
    }

    public void publishIncomingAlert(String appName, String sender, String preview) {
        String label = (sender == null || sender.trim().isEmpty()) ? appName : sender;
        lastAlertText = (label == null ? "" : label + ": ") + (preview == null ? "" : preview);
        for (Listener l : listeners) {
            try {
                l.onIncomingAlert(appName == null ? "" : appName, sender == null ? "" : sender, preview == null ? "" : preview);
            } catch (Throwable ignored) {
            }
        }
    }

    public void publishCommandFinished(String userPrompt, String reply, String engine, String tool) {
        for (Listener l : listeners) {
            try {
                l.onCommandFinished(
                        userPrompt == null ? "" : userPrompt,
                        reply == null ? "" : reply,
                        engine == null ? "GEANZ" : engine,
                        tool == null ? "" : tool
                );
            } catch (Throwable ignored) {
            }
        }
    }

    private void notifyState() {
        Snapshot snap = snapshot();
        for (Listener l : listeners) {
            try {
                l.onStateChanged(snap);
            } catch (Throwable ignored) {
            }
        }
    }
}
