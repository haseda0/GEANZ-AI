package id.geanz.assistant.live;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.RemoteInput;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;

import id.geanz.assistant.MainActivity;
import id.geanz.assistant.R;
import id.geanz.assistant.core.IntentRouter;
import id.geanz.assistant.core.LiveAgentBus;

/**
 * Always-on foreground Live Agent service providing:
 * 1) Draggable Floating Live Orb + Live Execution Ticker + Quick Command Card over any app
 * 2) Background "Hai Geanz" voice wake listener when MainActivity is minimized
 * 3) Persistent Notification with direct RemoteInput commands and one-tap controls
 */
public class GeanzLiveService extends Service implements LiveAgentBus.Listener {

    public static final String CHANNEL_ID = "geanz_live_agent_v1";
    public static final int NOTIF_ID = 7001;
    public static final String EXTRA_REMOTE_CMD = "geanz_live_remote_cmd";

    public static final String ACTION_START = "id.geanz.assistant.live.START";
    public static final String ACTION_STOP_SERVICE = "id.geanz.assistant.live.STOP_SERVICE";
    public static final String ACTION_REMOTE_INPUT = "id.geanz.assistant.live.REMOTE_INPUT";
    public static final String ACTION_TOGGLE_WAKE = "id.geanz.assistant.live.TOGGLE_WAKE";
    public static final String ACTION_STOP_AGENT = "id.geanz.assistant.live.STOP_AGENT";
    public static final String ACTION_REFRESH_OVERLAY = "id.geanz.assistant.live.REFRESH_OVERLAY";
    public static final String ACTION_START_PROJECTION = "id.geanz.assistant.live.START_PROJECTION";
    public static final String ACTION_STOP_PROJECTION = "id.geanz.assistant.live.STOP_PROJECTION";
    public static final String EXTRA_PROJ_CODE = "proj_code";
    public static final String EXTRA_PROJ_DATA = "proj_data";

    private Handler mainHandler;
    private LiveAgentBus bus;
    private LiveCommandRunner runner;
    private NotificationManager notifMgr;
    private WindowManager windowMgr;

    private WindowManager.LayoutParams orbParams;
    private LinearLayout rootOverlay;
    private FrameLayout orbButton;
    private ImageView orbIcon;
    private View statusDot;
    private LinearLayout tickerPill;
    private TextView tickerText;
    private TextView tickerStopBtn;
    private LinearLayout panelCard;
    private EditText panelInput;
    private TextView panelReplyText;
    private boolean panelExpanded = false;

    private SpeechRecognizer bgSpeechRecognizer;
    private volatile boolean bgListening = false;
    private volatile boolean bgDirectCapture = false;
    private int bgErrorStreak = 0;

    private final Runnable hideTickerTask = () -> {
        if (tickerPill != null && "idle".equals(bus.snapshot().phase)) {
            tickerPill.setVisibility(View.GONE);
        }
    };

    public static void startOrUpdate(Context context) {
        try {
            Intent i = new Intent(context.getApplicationContext(), GeanzLiveService.class);
            i.setAction(ACTION_START);
            ContextCompat.startForegroundService(context.getApplicationContext(), i);
        } catch (Throwable ignored) {
        }
    }

    public static void stopServiceSafe(Context context) {
        try {
            Intent i = new Intent(context.getApplicationContext(), GeanzLiveService.class);
            context.getApplicationContext().stopService(i);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        mainHandler = new Handler(Looper.getMainLooper());
        bus = LiveAgentBus.getInstance();
        runner = LiveCommandRunner.getInstance(this);
        notifMgr = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        windowMgr = (WindowManager) getSystemService(WINDOW_SERVICE);
        ensureNotificationChannel();
        bus.addListener(this);
        bus.setLiveServiceActive(true);
        if (runner != null && runner.getShizukuBridge() != null && runner.getShizukuBridge().hasPermission()) {
            runner.getShizukuBridge().ensureConnectedAsync();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        promoteToForeground(buildNotification(bus.snapshot()));
        syncOverlayAttachment();

        String act = intent != null ? intent.getAction() : null;
        if (ACTION_STOP_SERVICE.equals(act)) {
            runner.getPrefs().edit().putBoolean("live_agent_enabled", false).apply();
            stopBgListening();
            removeOverlay();
            bus.setLiveServiceActive(false);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        } else if (ACTION_STOP_AGENT.equals(act)) {
            runner.stopAgent();
            runner.stopSpeaking();
        } else if (ACTION_TOGGLE_WAKE.equals(act)) {
            boolean next = !bus.snapshot().wakeEnabled;
            runner.getPrefs().edit().putBoolean("wake_mode", next).apply();
            bus.setWakeEnabled(next);
            if (!next) {
                stopBgListening();
            } else {
                maybeScheduleBackgroundWake(300);
            }
        } else if (ACTION_REMOTE_INPUT.equals(act) && intent != null) {
            Bundle remote = RemoteInput.getResultsFromIntent(intent);
            if (remote != null) {
                CharSequence cs = remote.getCharSequence(EXTRA_REMOTE_CMD);
                String cmd = cs == null ? "" : cs.toString().trim();
                if (!cmd.isEmpty()) {
                    submitLiveCommand(cmd);
                }
            }
        } else if (ACTION_REFRESH_OVERLAY.equals(act)) {
            syncOverlayAttachment();
        } else if (ACTION_START_PROJECTION.equals(act) && intent != null) {
            int code = intent.getIntExtra(EXTRA_PROJ_CODE, 0);
            Intent projData = intent.getParcelableExtra(EXTRA_PROJ_DATA);
            if (projData != null) {
                promoteWithProjection(buildNotification(bus.snapshot()));
                id.geanz.assistant.device.MediaProjectionCapturer.start(this, code, projData);
            }
        } else if (ACTION_STOP_PROJECTION.equals(act)) {
            id.geanz.assistant.device.MediaProjectionCapturer.stop();
            promoteToForeground(buildNotification(bus.snapshot()));
        }

        maybeScheduleBackgroundWake(450);
        return START_STICKY;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        clampOverlayToLiveBounds();
    }

    private int[] getLiveDisplayBounds() {
        try {
            DisplayManager dmSvc = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            Display disp = dmSvc != null ? dmSvc.getDisplay(Display.DEFAULT_DISPLAY) : null;
            if (disp != null) {
                DisplayMetrics realDm = new DisplayMetrics();
                disp.getRealMetrics(realDm);
                if (realDm.widthPixels > 0 && realDm.heightPixels > 0) {
                    return new int[]{realDm.widthPixels, realDm.heightPixels};
                }
            }
        } catch (Throwable ignored) {
        }
        DisplayMetrics dm = getResources().getDisplayMetrics();
        return new int[]{Math.max(480, dm.widthPixels), Math.max(480, dm.heightPixels)};
    }

    private void clampOverlayToLiveBounds() {
        if (orbParams == null || windowMgr == null || rootOverlay == null) return;
        int[] sz = getLiveDisplayBounds();
        int screenW = sz[0];
        int screenH = sz[1];
        orbParams.x = Math.max(0, Math.min(screenW - dp(62), orbParams.x));
        orbParams.y = Math.max(dp(76), Math.min(screenH - dp(84), orbParams.y));
        try {
            windowMgr.updateViewLayout(rootOverlay, orbParams);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onDestroy() {
        id.geanz.assistant.device.MediaProjectionCapturer.stop();
        stopBgListening();
        removeOverlay();
        if (mainHandler != null) mainHandler.removeCallbacksAndMessages(null);
        if (bus != null) {
            bus.removeListener(this);
            bus.setLiveServiceActive(false);
        }
        super.onDestroy();
    }

    private void promoteToForeground(Notification notif) {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                boolean hasMicPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                        == PackageManager.PERMISSION_GRANTED;
                int fgsType = hasMicPerm
                        ? (ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE | ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                        : ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
                if (id.geanz.assistant.device.MediaProjectionCapturer.isActive()) {
                    fgsType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
                }
                startForeground(NOTIF_ID, notif, fgsType);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Throwable e) {
            try {
                startForeground(NOTIF_ID, notif);
            } catch (Throwable ignored) {
            }
        }
    }

    private void promoteWithProjection(Notification notif) {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                boolean hasMicPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                        == PackageManager.PERMISSION_GRANTED;
                int fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION | ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
                if (hasMicPerm) {
                    fgsType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                }
                startForeground(NOTIF_ID, notif, fgsType);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Throwable e) {
            promoteToForeground(notif);
        }
    }

    private void ensureNotificationChannel() {
        if (notifMgr == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID,
                "GEANZ Live Agent",
                NotificationManager.IMPORTANCE_LOW
        );
        ch.setDescription("Status agen selalu aktif, perintah cepat notifikasi, & kontrol layar.");
        ch.setShowBadge(false);
        notifMgr.createNotificationChannel(ch);
    }

    private Notification buildNotification(LiveAgentBus.Snapshot s) {
        Intent openIntent = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 10, openIntent, PendingIntent.FLAG_IMMUTABLE);

        Intent remoteIntent = new Intent(this, GeanzLiveService.class).setAction(ACTION_REMOTE_INPUT);
        int mutFlag = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent remotePi = PendingIntent.getService(this, 11, remoteIntent, mutFlag);
        RemoteInput ri = new RemoteInput.Builder(EXTRA_REMOTE_CMD)
                .setLabel("Suruh GEANZ lakukan...")
                .build();
        NotificationCompat.Action cmdAction = new NotificationCompat.Action.Builder(
                android.R.drawable.ic_menu_send,
                "Ketik Perintah",
                remotePi
        ).addRemoteInput(ri).build();

        Intent wakeIntent = new Intent(this, GeanzLiveService.class).setAction(ACTION_TOGGLE_WAKE);
        PendingIntent wakePi = PendingIntent.getService(this, 12, wakeIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String wakeBtnLabel = s.wakeEnabled ? "Matikan Hai Geanz" : "Nyalakan Hai Geanz";

        boolean busy = "thinking".equals(s.phase) || "executing".equals(s.phase) || "speaking".equals(s.phase);
        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_geanz_notif)
                .setContentTitle(s.wakeEnabled ? "GEANZ Live · Mendengarkan 'Hai Geanz'" : "GEANZ Live Agent Siap")
                .setContentText(!s.stepText.isEmpty() ? s.stepText
                        : (s.overlayVisible ? "Orb mengambang aktif di semua aplikasi" : "Ketik perintah dari sini atau buka aplikasi"))
                .setContentIntent(openPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .addAction(cmdAction)
                .addAction(android.R.drawable.ic_btn_speak_now, wakeBtnLabel, wakePi);

        if (busy) {
            Intent stopAgentIntent = new Intent(this, GeanzLiveService.class).setAction(ACTION_STOP_AGENT);
            PendingIntent stopPi = PendingIntent.getService(this, 13, stopAgentIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            b.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Agen", stopPi);
        }
        return b.build();
    }

    private void updateNotification(LiveAgentBus.Snapshot s) {
        if (notifMgr != null) {
            notifMgr.notify(NOTIF_ID, buildNotification(s));
        }
    }

    private void syncOverlayAttachment() {
        mainHandler.post(() -> {
            boolean wantOverlay = runner.getPrefs().getBoolean("live_overlay_enabled", true);
            boolean canDraw = Settings.canDrawOverlays(this);
            if (wantOverlay && canDraw) {
                attachOverlayIfNeeded();
            } else {
                removeOverlay();
            }
        });
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private GradientDrawable pillBg(int color, int strokeColor, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(dp(radiusDp));
        gd.setStroke(dp(1), strokeColor);
        return gd;
    }

    private void attachOverlayIfNeeded() {
        if (windowMgr == null || rootOverlay != null) return;
        try {
            int[] liveBounds = getLiveDisplayBounds();
            int screenW = liveBounds[0];
            int screenH = liveBounds[1];
            int overlayType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;

            orbParams = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    overlayType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
            );
            orbParams.gravity = Gravity.TOP | Gravity.START;
            orbParams.x = Math.max(0, Math.min(screenW - dp(62),
                    runner.getPrefs().getInt("orb_x", Math.max(0, screenW - dp(68)))));
            orbParams.y = Math.max(dp(76), Math.min(screenH - dp(84),
                    runner.getPrefs().getInt("orb_y", Math.round(screenH * 0.38f))));

            rootOverlay = new LinearLayout(this);
            rootOverlay.setOrientation(LinearLayout.VERTICAL);
            rootOverlay.setGravity(Gravity.END);

            LinearLayout topRow = new LinearLayout(this);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);

            // Live Ticker Pill (shows agent steps, reply previews, or incoming WhatsApp alert)
            tickerPill = new LinearLayout(this);
            tickerPill.setOrientation(LinearLayout.HORIZONTAL);
            tickerPill.setGravity(Gravity.CENTER_VERTICAL);
            tickerPill.setPadding(dp(12), dp(7), dp(10), dp(7));
            tickerPill.setBackground(pillBg(Color.parseColor("#EE141E33"), Color.parseColor("#5538BDF8"), 18));
            LinearLayout.LayoutParams tpLp = new LinearLayout.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT
            );
            tpLp.rightMargin = dp(8);
            tickerPill.setLayoutParams(tpLp);
            tickerPill.setVisibility(View.GONE);

            tickerText = new TextView(this);
            tickerText.setTextColor(Color.WHITE);
            tickerText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            tickerText.setMaxWidth(dp(185));
            tickerText.setSingleLine(true);
            tickerText.setEllipsize(TextUtils.TruncateAt.END);
            tickerPill.addView(tickerText);

            tickerStopBtn = new TextView(this);
            tickerStopBtn.setText(" Stop");
            tickerStopBtn.setTextColor(Color.parseColor("#FDA4AF"));
            tickerStopBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            tickerStopBtn.setSingleLine(true);
            tickerStopBtn.setPadding(dp(8), dp(2), dp(4), dp(2));
            tickerStopBtn.setOnClickListener(v -> {
                runner.stopAgent();
                runner.stopSpeaking();
            });
            tickerPill.addView(tickerStopBtn);
            topRow.addView(tickerPill);

            // Draggable Obsidian Precision Floating Orb
            orbButton = new FrameLayout(this);
            int orbSize = dp(52);
            orbButton.setLayoutParams(new LinearLayout.LayoutParams(orbSize, orbSize));
            GradientDrawable orbBg = new GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    new int[]{Color.parseColor("#F2132342"), Color.parseColor("#F5060B18")}
            );
            orbBg.setShape(GradientDrawable.OVAL);
            orbBg.setStroke(dp(2), Color.parseColor("#A667E8F9"));
            orbButton.setBackground(orbBg);
            orbButton.setElevation(dp(10));

            orbIcon = new ImageView(this);
            orbIcon.setImageResource(R.drawable.ic_geanz_orb);
            orbIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            int glyphSize = dp(30);
            FrameLayout.LayoutParams gLp = new FrameLayout.LayoutParams(
                    glyphSize, glyphSize, Gravity.CENTER);
            orbButton.addView(orbIcon, gLp);

            statusDot = new View(this);
            int dotSize = dp(11);
            FrameLayout.LayoutParams dLp = new FrameLayout.LayoutParams(dotSize, dotSize, Gravity.TOP | Gravity.END);
            dLp.topMargin = dp(4);
            dLp.rightMargin = dp(4);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(Color.parseColor("#38BDF8"));
            dotBg.setStroke(dp(1), Color.WHITE);
            statusDot.setBackground(dotBg);
            orbButton.addView(statusDot, dLp);

            attachOrbTouchHandler(screenW, screenH);
            topRow.addView(orbButton);
            rootOverlay.addView(topRow);

            // Expandable Mini Command Card over any app
            panelCard = buildFloatingPanelCard();
            panelCard.setVisibility(View.GONE);
            rootOverlay.addView(panelCard);

            windowMgr.addView(rootOverlay, orbParams);
            bus.setOverlayVisible(true);
            refreshOrbVisuals(bus.snapshot());
        } catch (Throwable ignored) {
            rootOverlay = null;
            bus.setOverlayVisible(false);
        }
    }

    private LinearLayout buildFloatingPanelCard() {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        boolean isLandscape = dm.widthPixels > dm.heightPixels;
        int cardWidth = Math.min(dp(280), Math.max(dp(220), dm.widthPixels - dp(40)));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(11), dp(isLandscape ? 9 : 12), dp(11), dp(isLandscape ? 9 : 12));
        card.setBackground(pillBg(Color.parseColor("#F50B101B"), Color.parseColor("#6638BDF8"), 20));
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(cardWidth, WindowManager.LayoutParams.WRAP_CONTENT);
        cLp.topMargin = dp(isLandscape ? 5 : 8);
        card.setLayoutParams(cLp);

        TextView head = new TextView(this);
        head.setText("GEANZ Live Agent");
        head.setTextColor(Color.parseColor("#7DD3FC"));
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        head.setTypeface(head.getTypeface(), android.graphics.Typeface.BOLD);
        card.addView(head);

        panelReplyText = new TextView(this);
        panelReplyText.setTextColor(Color.parseColor("#E6ECF7"));
        panelReplyText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        panelReplyText.setMaxLines(isLandscape ? 2 : 4);
        panelReplyText.setEllipsize(TextUtils.TruncateAt.END);
        panelReplyText.setPadding(0, dp(3), 0, dp(5));
        panelReplyText.setText("Suruh apa saja — jalan langsung di layar ini.");
        card.addView(panelReplyText);

        panelInput = new EditText(this);
        panelInput.setHint("Ketik perintah (mis. buka YouTube cari...)");
        panelInput.setHintTextColor(Color.parseColor("#94A3B8"));
        panelInput.setTextColor(Color.parseColor("#F8FAFC"));
        panelInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        panelInput.setPadding(dp(10), dp(isLandscape ? 6 : 8), dp(10), dp(isLandscape ? 6 : 8));
        panelInput.setBackground(pillBg(Color.parseColor("#162033"), Color.parseColor("#475569"), 12));
        panelInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
        panelInput.setSingleLine(true);
        panelInput.setOnEditorActionListener((v, actionId, ev) -> {
            boolean isEnterKey = ev != null && ev.getAction() == android.view.KeyEvent.ACTION_DOWN
                    && ev.getKeyCode() == android.view.KeyEvent.KEYCODE_ENTER;
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE || isEnterKey) {
                submitPanelCommand();
                return true;
            }
            return false;
        });
        card.addView(panelInput);

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams r1Lp = new LinearLayout.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
        r1Lp.topMargin = dp(isLandscape ? 6 : 8);
        row1.setLayoutParams(r1Lp);

        row1.addView(makeChipBtn("Kirim", "#0284C7", v -> submitPanelCommand()));
        row1.addView(makeChipBtn("Mic Live", "#0F766E", v -> triggerDirectOverlaySpeech()));
        row1.addView(makeChipBtn("Layar", "#6366F1", v -> {
            collapsePanel();
            runner.submitCommand("lihat layarku ada apa", true, "auto");
        }));
        card.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams r2Lp = new LinearLayout.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
        r2Lp.topMargin = dp(5);
        row2.setLayoutParams(r2Lp);

        row2.addView(makeChipBtn("Notif", "#334155", v -> {
            collapsePanel();
            runner.submitCommand("cek notifikasi masuk", true, "auto");
        }));
        row2.addView(makeChipBtn("Godmode", "#B45309", v -> {
            String raw = panelInput != null ? panelInput.getText().toString().trim() : "";
            if (panelInput != null && !raw.isEmpty()) panelInput.setText("");
            collapsePanel();
            String godPrompt = raw.isEmpty()
                    ? "evaluasi kondisi HP, notifikasi penting, dan berikan 1 prioritas terbaik"
                    : id.geanz.assistant.core.GodmodeEngine.parseVoiceOrTextCommand(raw).cleanPrompt;
            runner.submitCommand(godPrompt, true, "godmode");
        }));
        row2.addView(makeChipBtn("App", "#1E293B", v -> {
            collapsePanel();
            Intent openIntent = new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(openIntent);
        }));
        row2.addView(makeChipBtn("Tutup", "#881337", v -> collapsePanel()));
        card.addView(row2);

        return card;
    }

    private Button makeChipBtn(String label, String hexBg, View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        b.setBackground(pillBg(Color.parseColor(hexBg), Color.parseColor("#33FFFFFF"), 10));
        b.setPadding(dp(5), dp(4), dp(5), dp(4));
        b.setMinimumHeight(dp(34));
        b.setMinHeight(dp(34));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, WindowManager.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(3);
        lp.rightMargin = dp(3);
        b.setLayoutParams(lp);
        b.setOnClickListener(onClick);
        return b;
    }

    private void submitPanelCommand() {
        if (panelInput == null) return;
        String cmd = panelInput.getText().toString().trim();
        if (cmd.isEmpty()) return;
        panelInput.setText("");
        collapsePanel();
        submitLiveCommand(cmd);
    }

    private void submitLiveCommand(String rawCmd) {
        id.geanz.assistant.core.GodmodeEngine.ParsedCommand parsed =
                id.geanz.assistant.core.GodmodeEngine.parseVoiceOrTextCommand(rawCmd);
        runner.submitCommand(parsed.cleanPrompt, true, parsed.explicitGodmode ? "godmode" : "auto");
    }

    private void expandPanel() {
        if (panelCard == null || orbParams == null || windowMgr == null || rootOverlay == null) return;
        panelExpanded = true;
        panelCard.setVisibility(View.VISIBLE);
        orbParams.flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        try {
            windowMgr.updateViewLayout(rootOverlay, orbParams);
            panelInput.requestFocus();
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(panelInput, InputMethodManager.SHOW_IMPLICIT);
        } catch (Throwable ignored) {
        }
    }

    private void collapsePanel() {
        if (panelCard == null || orbParams == null || windowMgr == null || rootOverlay == null) return;
        panelExpanded = false;
        panelCard.setVisibility(View.GONE);
        orbParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null && panelInput != null) imm.hideSoftInputFromWindow(panelInput.getWindowToken(), 0);
            windowMgr.updateViewLayout(rootOverlay, orbParams);
        } catch (Throwable ignored) {
        }
    }

    private void attachOrbTouchHandler(int initialScreenW, int initialScreenH) {
        final int touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        orbButton.setOnTouchListener(new View.OnTouchListener() {
            int initX, initY;
            float downRawX, downRawY;
            boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent ev) {
                if (orbParams == null || windowMgr == null || rootOverlay == null) return false;
                int[] bounds = getLiveDisplayBounds();
                int liveW = bounds[0] > 0 ? bounds[0] : initialScreenW;
                int liveH = bounds[1] > 0 ? bounds[1] : initialScreenH;
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        initX = orbParams.x;
                        initY = orbParams.y;
                        downRawX = ev.getRawX();
                        downRawY = ev.getRawY();
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = ev.getRawX() - downRawX;
                        float dy = ev.getRawY() - downRawY;
                        if (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop) moved = true;
                        if (moved) {
                            orbParams.x = Math.max(0, Math.min(liveW - dp(56), initX + Math.round(dx)));
                            orbParams.y = Math.max(dp(76), Math.min(liveH - dp(80), initY + Math.round(dy)));
                            try {
                                windowMgr.updateViewLayout(rootOverlay, orbParams);
                            } catch (Throwable ignored) {}
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!moved) {
                            if (panelExpanded) collapsePanel();
                            else expandPanel();
                        } else {
                            int mid = liveW / 2;
                            orbParams.x = orbParams.x + dp(26) < mid ? dp(8) : Math.max(0, liveW - dp(62));
                            orbParams.y = Math.max(dp(24), Math.min(liveH - dp(80), orbParams.y));
                            runner.getPrefs().edit().putInt("orb_x", orbParams.x).putInt("orb_y", orbParams.y).apply();
                            try {
                                windowMgr.updateViewLayout(rootOverlay, orbParams);
                            } catch (Throwable ignored) {}
                        }
                        return true;
                }
                return false;
            }
        });
    }

    private void removeOverlay() {
        if (windowMgr != null && rootOverlay != null) {
            try {
                windowMgr.removeView(rootOverlay);
            } catch (Throwable ignored) {
            }
        }
        rootOverlay = null;
        orbButton = null;
        orbIcon = null;
        tickerPill = null;
        panelCard = null;
        panelExpanded = false;
        bus.setOverlayVisible(false);
    }

    private void refreshOrbVisuals(LiveAgentBus.Snapshot s) {
        if (rootOverlay != null) {
            boolean hideOverMain = s.mainForeground && !panelExpanded;
            rootOverlay.setVisibility(hideOverMain ? View.GONE : View.VISIBLE);
        }
        if (statusDot != null && statusDot.getBackground() instanceof GradientDrawable) {
            int dotColor;
            if ("listening".equals(s.phase) || bgListening) {
                dotColor = Color.parseColor("#10B981");
            } else if ("thinking".equals(s.phase) || "executing".equals(s.phase)) {
                dotColor = Color.parseColor("#F59E0B");
            } else if ("speaking".equals(s.phase)) {
                dotColor = Color.parseColor("#EC4899");
            } else if (s.wakeEnabled) {
                dotColor = Color.parseColor("#22D3EE");
            } else {
                dotColor = Color.parseColor("#94A3B8");
            }
            ((GradientDrawable) statusDot.getBackground()).setColor(dotColor);
        }

        if (tickerPill != null && tickerText != null && tickerStopBtn != null) {
            boolean busy = "thinking".equals(s.phase) || "executing".equals(s.phase) || "speaking".equals(s.phase);
            if (busy && !s.stepText.isEmpty()) {
                mainHandler.removeCallbacks(hideTickerTask);
                tickerText.setText(s.stepText);
                tickerStopBtn.setVisibility(View.VISIBLE);
                tickerPill.setVisibility(View.VISIBLE);
            } else if ("listening".equals(s.phase) && !s.mainForeground) {
                mainHandler.removeCallbacks(hideTickerTask);
                tickerText.setText("Mendengarkan perintah...");
                tickerStopBtn.setVisibility(View.GONE);
                tickerPill.setVisibility(View.VISIBLE);
            } else if (!busy && !panelExpanded) {
                mainHandler.postDelayed(hideTickerTask, 2800);
            }
        }
    }

    private void triggerDirectOverlaySpeech() {
        collapsePanel();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            showTickerTransient("Izin mikrofon belum aktif.");
            return;
        }
        bgDirectCapture = true;
        startBgRecognitionNow();
    }

    private void showTickerTransient(String text) {
        mainHandler.post(() -> {
            if (tickerPill == null || tickerText == null) return;
            mainHandler.removeCallbacks(hideTickerTask);
            tickerText.setText(text);
            if (tickerStopBtn != null) tickerStopBtn.setVisibility(View.GONE);
            tickerPill.setVisibility(View.VISIBLE);
            mainHandler.postDelayed(hideTickerTask, 4200);
        });
    }

    private void maybeScheduleBackgroundWake(long delayMs) {
        if (mainHandler == null) return;
        mainHandler.postDelayed(() -> {
            LiveAgentBus.Snapshot s = bus.snapshot();
            if (!bus.shouldBackgroundWakeListen()) return;
            if ("thinking".equals(s.phase) || "executing".equals(s.phase) || "speaking".equals(s.phase)) return;
            if (bgListening) return;
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                return;
            }
            bgDirectCapture = false;
            startBgRecognitionNow();
        }, delayMs);
    }

    private void startBgRecognitionNow() {
        mainHandler.post(() -> {
            if (bgListening || !SpeechRecognizer.isRecognitionAvailable(this)) return;
            try {
                if (bgSpeechRecognizer == null) {
                    bgSpeechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
                    bgSpeechRecognizer.setRecognitionListener(new RecognitionListener() {
                        @Override public void onReadyForSpeech(Bundle params) {
                            bgListening = true;
                            if (bgDirectCapture) bus.setPhase("listening");
                            refreshOrbVisuals(bus.snapshot());
                        }
                        @Override public void onBeginningOfSpeech() {}
                        @Override public void onRmsChanged(float rmsdB) {}
                        @Override public void onBufferReceived(byte[] buffer) {}
                        @Override public void onEndOfSpeech() {
                            bgListening = false;
                        }
                        @Override public void onError(int error) {
                            bgListening = false;
                            boolean wasDirect = bgDirectCapture;
                            bgDirectCapture = false;
                            if (wasDirect) bus.setPhase("idle");
                            boolean soft = (error == SpeechRecognizer.ERROR_NO_MATCH
                                    || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT);
                            if (bus.shouldBackgroundWakeListen()) {
                                if (soft) {
                                    bgErrorStreak = 0;
                                    maybeScheduleBackgroundWake(450);
                                } else {
                                    bgErrorStreak++;
                                    if (bgErrorStreak % 3 == 0 || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                                        destroyBgRecognizer();
                                    }
                                    if (bgErrorStreak == 4) {
                                        showTickerTransient("Mic/Jaringan sibuk, coba dengar ulang sebentar lagi...");
                                    }
                                    long backoff = Math.min(20_000L, 1200L * bgErrorStreak);
                                    maybeScheduleBackgroundWake(backoff);
                                }
                            }
                        }
                        @Override public void onResults(Bundle results) {
                            bgListening = false;
                            bgErrorStreak = 0;
                            boolean wasDirect = bgDirectCapture;
                            bgDirectCapture = false;
                            ArrayList<String> matches = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                            String text = (matches != null && !matches.isEmpty()) ? matches.get(0).trim() : "";
                            if (text.isEmpty()) {
                                if (wasDirect) bus.setPhase("idle");
                                maybeScheduleBackgroundWake(450);
                                return;
                            }
                            if (wasDirect) {
                                submitLiveCommand(text);
                                return;
                            }
                            String assistantName = runner.getPrefs().getString("assistant_name", "GEANZ");
                            String wakeCmd = IntentRouter.extractWakeCommand(text, assistantName);
                            if (wakeCmd == null) {
                                maybeScheduleBackgroundWake(420);
                                return;
                            }
                            if ("__WAKE_PING__".equals(wakeCmd)) {
                                String hi = "Hai! Aku aktif di latar belakang, mau aku kerjakan apa?";
                                showTickerTransient(hi);
                                if (runner.getPrefs().getBoolean("voice_reply", true)) {
                                    runner.getVoiceEngine().speakFull(hi);
                                } else {
                                    maybeScheduleBackgroundWake(450);
                                }
                                return;
                            }
                            submitLiveCommand(wakeCmd);
                        }
                        @Override public void onPartialResults(Bundle partialResults) {}
                        @Override public void onEvent(int eventType, Bundle params) {}
                    });
                }
                Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "id-ID");
                intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false);
                intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
                intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1600L);
                bgSpeechRecognizer.startListening(intent);
            } catch (Throwable e) {
                bgListening = false;
                bgDirectCapture = false;
            }
        });
    }

    private void destroyBgRecognizer() {
        if (bgSpeechRecognizer != null) {
            try { bgSpeechRecognizer.destroy(); } catch (Throwable ignored) {}
            bgSpeechRecognizer = null;
        }
    }

    private void stopBgListening() {
        bgListening = false;
        bgDirectCapture = false;
        mainHandler.post(() -> {
            if (bgSpeechRecognizer != null) {
                try { bgSpeechRecognizer.cancel(); } catch (Throwable ignored) {}
                destroyBgRecognizer();
            }
        });
    }

    @Override
    public void onStateChanged(LiveAgentBus.Snapshot snapshot) {
        mainHandler.post(() -> {
            updateNotification(snapshot);
            refreshOrbVisuals(snapshot);
            if (snapshot.mainForeground || !snapshot.wakeEnabled || "speaking".equals(snapshot.phase)) {
                if (!bgDirectCapture) {
                    stopBgListening();
                }
            } else if (snapshot.liveServiceActive && "idle".equals(snapshot.phase)) {
                maybeScheduleBackgroundWake(550);
            }
        });
    }

    @Override
    public void onAgentStep(String stepText) {
        mainHandler.post(() -> {
            refreshOrbVisuals(bus.snapshot());
            updateNotification(bus.snapshot());
        });
    }

    @Override
    public void onIncomingAlert(String appName, String sender, String preview) {
        String who = (sender != null && !sender.isEmpty()) ? sender : appName;
        String shortPrev = preview == null ? "" : (preview.length() > 38 ? preview.substring(0, 38) + "..." : preview);
        showTickerTransient("Pesan " + who + ": " + shortPrev);
        if (panelReplyText != null) {
            mainHandler.post(() -> panelReplyText.setText("Terbaru (" + who + "): " + shortPrev));
        }
    }

    @Override
    public void onCommandFinished(String userPrompt, String reply, String engine, String tool) {
        mainHandler.post(() -> {
            String plain = reply == null ? "" : reply
                    .replace("### ", "")
                    .replace("**", "")
                    .replace("`", "")
                    .trim();
            if (panelReplyText != null && !plain.isEmpty()) {
                panelReplyText.setText(plain.length() > 140 ? plain.substring(0, 140) + "..." : plain);
            }
            String shortReply = plain.replace("\n", " ").trim();
            if (shortReply.length() > 48) shortReply = shortReply.substring(0, 48) + "...";
            if (!shortReply.isEmpty() && !bus.snapshot().mainForeground) {
                showTickerTransient(shortReply);
            }
            if (bus.shouldBackgroundWakeListen() && "idle".equals(bus.snapshot().phase)) {
                maybeScheduleBackgroundWake(600);
            }
        });
    }
}
