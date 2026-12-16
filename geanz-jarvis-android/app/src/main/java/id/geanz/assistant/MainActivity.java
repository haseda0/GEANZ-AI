package id.geanz.assistant;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;

import id.geanz.assistant.core.AgentLoopEngine;
import id.geanz.assistant.core.IntentRouter;
import id.geanz.assistant.core.LiveAgentBus;
import id.geanz.assistant.core.LlmClient;
import id.geanz.assistant.core.LlmProtocol;
import id.geanz.assistant.data.MemoryDb;
import id.geanz.assistant.device.DeviceActions;
import id.geanz.assistant.device.GeanzAccessibilityService;
import id.geanz.assistant.device.GeanzNotificationService;
import id.geanz.assistant.device.ProactiveAdvisor;
import id.geanz.assistant.live.GeanzLiveService;
import id.geanz.assistant.live.LiveCommandRunner;
import id.geanz.assistant.shizuku.ShizukuBridge;
import id.geanz.assistant.voice.NeuralVoiceEngine;

public class MainActivity extends AppCompatActivity {

    private WebView webView;
    private LiveCommandRunner runner;
    private SharedPreferences prefs;
    private MemoryDb memoryDb;
    private DeviceActions deviceActions;
    private ShizukuBridge shizukuBridge;
    private LlmClient llmClient;
    private NeuralVoiceEngine voiceEngine;

    private ExecutorService executor;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private SpeechRecognizer speechRecognizer;
    private volatile boolean isListening = false;
    private volatile boolean wakeMode = false;
    private volatile boolean isManualSpeechTrigger = false;
    private volatile boolean isForeground = false;
    private volatile boolean hasPausedOnce = false;
    private volatile boolean pendingVoiceLaunch = false;
    private int wakeErrorStreak = 0;

    private MediaRecorder hdRecorder;
    private File hdAudioFile;
    private volatile boolean isRecordingHd = false;
    private final Runnable hdMeterTicker = new Runnable() {
        @Override
        public void run() {
            if (!isRecordingHd || hdRecorder == null) return;
            try {
                int amp = hdRecorder.getMaxAmplitude();
                double norm = Math.max(0.05, Math.min(1.0, amp / 18000.0));
                emitAudioLevel(norm);
            } catch (Throwable ignored) {
            }
            mainHandler.postDelayed(this, 75);
        }
    };

    private volatile int safeTopDp = 28;
    private volatile int safeBottomDp = 16;
    private Uri pendingCameraUri;

    private ActivityResultLauncher<String> micPermLauncher;
    private ActivityResultLauncher<String> hdMicPermLauncher;
    private ActivityResultLauncher<String> notifPermLauncher;
    private ActivityResultLauncher<String> imagePickerLauncher;
    private ActivityResultLauncher<Uri> cameraLauncher;
    private ActivityResultLauncher<Intent> speechDialogLauncher;
    private ActivityResultLauncher<Intent> projectionLauncher;

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        WindowInsetsControllerCompat ic = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (ic != null) {
            ic.setAppearanceLightStatusBars(false);
            ic.setAppearanceLightNavigationBars(false);
        }

        setContentView(R.layout.activity_main);

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.rootContainer), (v, windowInsets) -> {
            Insets insets = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout() | WindowInsetsCompat.Type.ime()
            );
            float density = Math.max(1f, getResources().getDisplayMetrics().density);
            safeTopDp = Math.round(insets.top / density);
            safeBottomDp = Math.round(insets.bottom / density);
            injectSafeInsets();
            return WindowInsetsCompat.CONSUMED;
        });

        runner = LiveCommandRunner.getInstance(this);
        prefs = runner.getPrefs();
        String bootTheme = normalizeThemeId(prefs.getString("ui_theme", "classic"));
        applySystemBarStyleInternal(isLightThemeId(bootTheme), defaultBgHexForTheme(bootTheme));
        memoryDb = runner.getMemoryDb();
        deviceActions = runner.getDeviceActions();
        shizukuBridge = runner.getShizukuBridge();
        llmClient = runner.getLlmClient();
        voiceEngine = runner.getVoiceEngine();
        executor = runner.getExecutor();
        wakeMode = prefs.getBoolean("wake_mode", false);
        LiveAgentBus.getInstance().setWakeEnabled(wakeMode);
        pendingVoiceLaunch = shouldStartVoiceFromIntent(getIntent());

        runner.setUiSink(new LiveCommandRunner.UiSink() {
            @Override public void onPhase(String phase) { emitPhase(phase); }
            @Override public void onAgentStep(String stepText) { emitAgentStep(stepText); }
            @Override public void onAudioLevel(double level) { emitAudioLevel(level); }
            @Override public void onSpeakingStart() {
                if (isListening && speechRecognizer != null) {
                    isListening = false;
                    mainHandler.post(() -> {
                        try { speechRecognizer.cancel(); } catch (Exception ignored) {}
                    });
                }
                emitPhase("speaking");
            }
            @Override public void onSpeakingEnd() {
                emitPhase("idle");
                if (wakeMode && isForeground && !isListening && !isRecordingHd) {
                    scheduleWakeListen(750);
                }
            }
            @Override public void onShizukuStateChanged() { emitShizukuStatus(); }
            @Override public void onFullControlChanged() { emitFullControlStatus(); }
            @Override public void onProactiveBanner(JSONObject banner) { emitEvent("proactiveBanner", banner.toString()); }
            @Override public void onStreamStart(String eng, String text) {
                try {
                    JSONObject obj = new JSONObject();
                    obj.put("engine", eng);
                    obj.put("text", text);
                    emitEvent("streamStart", obj.toString());
                } catch (Exception ignored) {}
            }
            @Override public void onStreamChunk(String text) {
                try {
                    JSONObject obj = new JSONObject();
                    obj.put("text", text);
                    emitEvent("streamChunk", obj.toString());
                } catch (Exception ignored) {}
            }
            @Override public void onMemoriesUpdated(JSONArray memories) {
                try {
                    JSONObject ev = new JSONObject();
                    ev.put("memories", memories);
                    emitEvent("memoriesUpdated", ev.toString());
                } catch (Exception ignored) {}
            }
            @Override public void onCommandResult(JSONObject payload) {
                emitEvent("commandResult", payload.toString());
            }
            @Override public void onToast(String message) {
                emitEvent("toast", "{\"msg\":\"" + LlmProtocol.escapeJson(message) + "\"}");
            }
        });

        initLaunchers();
        if (prefs.getBoolean("live_agent_enabled", true)) {
            GeanzLiveService.startOrUpdate(this);
        }

        webView = findViewById(R.id.cockpitWebView);
        applySystemBarStyleInternal(isLightThemeId(bootTheme), defaultBgHexForTheme(bootTheme));
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setAllowFileAccessFromFileURLs(false);
        ws.setAllowUniversalAccessFromFileURLs(false);
        ws.setAllowContentAccess(false);
        ws.setBuiltInZoomControls(false);
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                injectSafeInsets();
                emitShizukuStatus();
                emitFullControlStatus();
                emitProactiveBannerAsync();
                if (pendingVoiceLaunch) {
                    pendingVoiceLaunch = false;
                    mainHandler.postDelayed(() -> triggerVoiceInputSafe(true), 280);
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                String u = request.getUrl().toString();
                return !u.startsWith("file:///android_asset/web/");
            }
        });
        webView.addJavascriptInterface(new GeanzBridge(), "GeanzAndroid");
        webView.loadUrl("file:///android_asset/web/index.html");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (shouldStartVoiceFromIntent(intent)) {
            mainHandler.postDelayed(() -> triggerVoiceInputSafe(true), 200);
        }
    }

    private boolean shouldStartVoiceFromIntent(Intent intent) {
        if (intent == null) return false;
        return intent.getBooleanExtra("start_voice", false)
                || Intent.ACTION_ASSIST.equals(intent.getAction());
    }

    private void triggerVoiceInputSafe(boolean manual) {
        isManualSpeechTrigger = manual;
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            beginSpeechRecognition();
        } else {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO);
        }
    }

    @SuppressWarnings("deprecation")
    private MediaRecorder createLegacyMediaRecorder() {
        return new MediaRecorder();
    }

    private void injectSafeInsets() {
        emitJs("window.GeanzApp && window.GeanzApp.onInsets && window.GeanzApp.onInsets(" + safeTopDp + "," + safeBottomDp + ")");
    }

    private void syncVoiceEngineConfig() {
        if (runner != null) runner.syncVoiceEngineConfig();
    }

    @Override
    protected void onResume() {
        super.onResume();
        isForeground = true;
        wakeMode = prefs.getBoolean("wake_mode", false);
        LiveAgentBus.getInstance().setWakeEnabled(wakeMode);
        LiveAgentBus.getInstance().setMainForeground(true);
        if (prefs.getBoolean("live_agent_enabled", true)) {
            GeanzLiveService.startOrUpdate(this);
        }
        if (shizukuBridge != null && shizukuBridge.hasPermission()) {
            shizukuBridge.ensureConnectedAsync();
        }
        emitShizukuStatus();
        emitFullControlStatus();
        emitProactiveBannerAsync();
        if (hasPausedOnce) {
            hasPausedOnce = false;
            emitEvent("refreshOverview", "{}");
        }
        if (wakeMode && !isListening && !isRecordingHd
                && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            scheduleWakeListen(450);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        isForeground = false;
        hasPausedOnce = true;
        mainHandler.removeCallbacksAndMessages(null);
        isListening = false;
        resetSpeechRecognizer();
        cancelHdRecordingInternal();
        LiveAgentBus.getInstance().setMainForeground(false);
    }

    private void initLaunchers() {
        micPermLauncher = registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
            if (granted) {
                beginSpeechRecognition();
            } else {
                wakeMode = false;
                prefs.edit().putBoolean("wake_mode", false).apply();
                emitPhase("idle");
                emitEvent("wakeState", "{\"enabled\":false}");
                emitEvent("toast", "{\"msg\":\"Izin mikrofon ditolak. Aktifkan di Pengaturan Aplikasi.\"}");
            }
        });

        hdMicPermLauncher = registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
            if (granted) {
                startHdRecordingInternal();
            } else {
                emitPhase("idle");
                emitEvent("hdRecordingAborted", "{}");
                emitEvent("toast", "{\"msg\":\"Izin mikrofon diperlukan untuk Suara HD Gemini.\"}");
            }
        });

        notifPermLauncher = registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
            if (prefs.getBoolean("live_agent_enabled", true)) {
                GeanzLiveService.startOrUpdate(this);
            }
            emitFullControlStatus();
        });

        imagePickerLauncher = registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> {
            if (uri == null) return;
            executor.execute(() -> handlePickedImage(uri));
        });

        cameraLauncher = registerForActivityResult(new ActivityResultContracts.TakePicture(), success -> {
            if (success && pendingCameraUri != null) {
                final Uri uri = pendingCameraUri;
                executor.execute(() -> handlePickedImage(uri));
            }
        });

        speechDialogLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            emitPhase("idle");
            if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                ArrayList<String> matches = result.getData().getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
                if (matches != null && !matches.isEmpty() && !matches.get(0).trim().isEmpty()) {
                    emitEvent("voiceTranscript", "{\"text\":\"" + LlmProtocol.escapeJson(matches.get(0)) + "\"}");
                }
            }
        });

        projectionLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                Intent svcIntent = new Intent(MainActivity.this, GeanzLiveService.class);
                svcIntent.setAction(GeanzLiveService.ACTION_START_PROJECTION);
                svcIntent.putExtra(GeanzLiveService.EXTRA_PROJ_CODE, result.getResultCode());
                svcIntent.putExtra(GeanzLiveService.EXTRA_PROJ_DATA, result.getData());
                androidx.core.content.ContextCompat.startForegroundService(MainActivity.this, svcIntent);
                emitEvent("toast", "{\"msg\":\"Turbo Vision Game 30fps aktif!\"}");
                mainHandler.postDelayed(() -> emitFullControlStatus(), 450);
            } else {
                emitEvent("toast", "{\"msg\":\"Izin Turbo Vision dilewati (tetap memakai Shizuku/A11y).\"}");
                emitFullControlStatus();
            }
        });
    }

    private void handlePickedImage(Uri uri) {
        try {
            byte[] rawBytes;
            try (InputStream is = getContentResolver().openInputStream(uri)) {
                if (is == null) return;
                ByteArrayOutputStream tmp = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                int total = 0;
                while ((n = is.read(buf)) != -1) {
                    tmp.write(buf, 0, n);
                    total += n;
                    if (total > 16 * 1024 * 1024) {
                        emitEvent("toast", "{\"msg\":\"Ukuran gambar melebihi batas 16 MB.\"}");
                        return;
                    }
                }
                rawBytes = tmp.toByteArray();
            }
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.length, bounds);
            int maxDim = 1080;
            int sample = 1;
            int w = bounds.outWidth;
            int h = bounds.outHeight;
            while ((w / sample) > maxDim * 2 || (h / sample) > maxDim * 2) {
                sample *= 2;
            }
            BitmapFactory.Options decodeOpts = new BitmapFactory.Options();
            decodeOpts.inSampleSize = sample;
            Bitmap orig = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.length, decodeOpts);
            if (orig == null) return;
            Bitmap scaled = orig;
            if (orig.getWidth() > maxDim || orig.getHeight() > maxDim) {
                float r = Math.min((float) maxDim / orig.getWidth(), (float) maxDim / orig.getHeight());
                scaled = Bitmap.createScaledBitmap(orig,
                        Math.max(1, Math.round(orig.getWidth() * r)),
                        Math.max(1, Math.round(orig.getHeight() * r)),
                        true);
                orig.recycle();
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, 82, bos);
            scaled.recycle();
            String b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
            JSONObject payload = new JSONObject();
            payload.put("base64", b64);
            payload.put("mime", "image/jpeg");
            payload.put("preview", "data:image/jpeg;base64," + b64);
            emitEvent("visionReady", payload.toString());
        } catch (Throwable e) {
            emitEvent("toast", "{\"msg\":\"Gagal membaca gambar: " + LlmProtocol.escapeJson(e.getMessage()) + "\"}");
        }
    }

    private void startHdRecordingInternal() {
        mainHandler.post(() -> {
            if (isRecordingHd) return;
            stopSpeechNow();
            if (voiceEngine != null) voiceEngine.stop();
            MediaRecorder mr = null;
            try {
                hdAudioFile = File.createTempFile("geanz_voice_", ".m4a", getCacheDir());
                mr = Build.VERSION.SDK_INT >= 31
                        ? new MediaRecorder(this)
                        : createLegacyMediaRecorder();
                mr.setAudioSource(MediaRecorder.AudioSource.MIC);
                mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                mr.setAudioEncodingBitRate(32000);
                mr.setAudioSamplingRate(16000);
                mr.setMaxDuration(35000);
                mr.setOutputFile(hdAudioFile.getAbsolutePath());
                mr.prepare();
                mr.start();
                hdRecorder = mr;
                isRecordingHd = true;
                emitPhase("listening");
                emitEvent("hdRecordingState", "{\"recording\":true}");
                emitEvent("interim", "{\"text\":\"Merekam Suara HD Gemini... tekan lagi untuk kirim\"}");
                mainHandler.post(hdMeterTicker);
            } catch (Throwable e) {
                if (mr != null) {
                    try { mr.release(); } catch (Throwable ignored) {}
                }
                if (hdAudioFile != null && hdAudioFile.exists()) {
                    hdAudioFile.delete();
                }
                hdAudioFile = null;
                isRecordingHd = false;
                emitPhase("idle");
                emitEvent("hdRecordingState", "{\"recording\":false}");
                emitEvent("hdRecordingAborted", "{}");
                emitEvent("toast", "{\"msg\":\"Gagal merekam audio: " + LlmProtocol.escapeJson(e.getMessage()) + "\"}");
            }
        });
    }

    private void cancelHdRecordingInternal() {
        mainHandler.removeCallbacks(hdMeterTicker);
        isRecordingHd = false;
        MediaRecorder mr = hdRecorder;
        hdRecorder = null;
        if (mr != null) {
            try { mr.stop(); } catch (Throwable ignored) {}
            try { mr.release(); } catch (Throwable ignored) {}
        }
        if (hdAudioFile != null && hdAudioFile.exists()) {
            hdAudioFile.delete();
        }
        emitEvent("hdRecordingState", "{\"recording\":false}");
    }

    private void finishHdRecordingAndSend(final boolean withVoice, final String mode) {
        mainHandler.removeCallbacks(hdMeterTicker);
        isRecordingHd = false;
        emitEvent("hdRecordingState", "{\"recording\":false}");
        emitEvent("interim", "{\"text\":\"\"}");
        emitAudioLevel(0.0);

        MediaRecorder mr = hdRecorder;
        File file = hdAudioFile;
        hdRecorder = null;
        hdAudioFile = null;
        if (mr != null) {
            try { mr.stop(); } catch (Throwable ignored) {}
            try { mr.release(); } catch (Throwable ignored) {}
        }
        if (file == null || !file.exists() || file.length() < 600) {
            if (file != null) file.delete();
            emitPhase("idle");
            emitEvent("hdRecordingAborted", "{}");
            emitEvent("toast", "{\"msg\":\"Rekaman suara terlalu singkat.\"}");
            return;
        }
        executor.execute(() -> {
            byte[] bytes;
            try (FileInputStream fis = new FileInputStream(file)) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = fis.read(buf)) != -1) bos.write(buf, 0, n);
                bytes = bos.toByteArray();
            } catch (Throwable e) {
                file.delete();
                emitPhase("idle");
                emitEvent("hdRecordingAborted", "{}");
                emitEvent("toast", "{\"msg\":\"Gagal membaca audio rekaman.\"}");
                return;
            }
            file.delete();
            String audioB64 = Base64.encodeToString(bytes, Base64.NO_WRAP);
            runner.submitCommand("[Perintah Suara HD]", withVoice, mode, null, null, audioB64, "audio/mp4");
        });
    }

    private void scheduleWakeListen(long delayMs) {
        mainHandler.postDelayed(() -> {
            if (wakeMode && isForeground && !isListening && !isRecordingHd) {
                isManualSpeechTrigger = false;
                beginSpeechRecognition();
            }
        }, delayMs);
    }

    private void launchFallbackSpeechDialog() {
        try {
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "id-ID");
            i.putExtra(RecognizerIntent.EXTRA_PROMPT, "Katakan perintah untuk GEANZ...");
            speechDialogLauncher.launch(i);
        } catch (Exception e) {
            emitEvent("toast", "{\"msg\":\"Popup suara sistem tidak tersedia di perangkat ini.\"}");
        }
    }

    private void stopSpeechNow() {
        isListening = false;
        mainHandler.post(() -> {
            if (speechRecognizer != null) {
                try { speechRecognizer.cancel(); } catch (Exception ignored) {}
            }
            emitPhase("idle");
        });
    }

    private void resetSpeechRecognizer() {
        if (speechRecognizer != null) {
            try { speechRecognizer.destroy(); } catch (Exception ignored) {}
            speechRecognizer = null;
        }
    }

    private static String speechErrorMessage(int code) {
        switch (code) {
            case SpeechRecognizer.ERROR_AUDIO: return "Mikrofon sibuk/gagal merekam";
            case SpeechRecognizer.ERROR_CLIENT: return "Klien suara bermasalah";
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS: return "Izin mikrofon belum aktif";
            case SpeechRecognizer.ERROR_NETWORK:
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT: return "Butuh internet untuk suara sistem (pakai Mic HD Gemini atau cek Wi-Fi)";
            case SpeechRecognizer.ERROR_NO_MATCH: return "Suara tidak terdengar jelas";
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY: return "Layanan suara sedang sibuk";
            case SpeechRecognizer.ERROR_SERVER: return "Server suara sedang bermasalah";
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT: return "Belum ada suara masuk";
            default: return "Layanan pengenal suara kode " + code;
        }
    }

    private void beginSpeechRecognition() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            if (!wakeMode) {
                emitEvent("toast", "{\"msg\":\"SpeechRecognizer tidak aktif, gunakan Mic HD Gemini!\"}");
            } else {
                wakeMode = false;
                prefs.edit().putBoolean("wake_mode", false).apply();
                emitEvent("wakeState", "{\"enabled\":false}");
                emitEvent("toast", "{\"msg\":\"SpeechRecognizer tidak aktif di perangkat.\"}");
            }
            return;
        }
        mainHandler.post(() -> {
            if (isListening) return;
            if (speechRecognizer == null) {
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
                speechRecognizer.setRecognitionListener(new RecognitionListener() {
                    @Override public void onReadyForSpeech(Bundle params) {
                        isListening = true;
                        emitPhase("listening");
                    }
                    @Override public void onBeginningOfSpeech() {}
                    @Override public void onRmsChanged(float rmsdB) {
                        double level = Math.max(0.0, Math.min(1.0, (rmsdB + 2.0) / 12.0));
                        emitAudioLevel(level);
                    }
                    @Override public void onBufferReceived(byte[] buffer) {}
                    @Override public void onEndOfSpeech() { isListening = false; }
                    @Override public void onError(int error) {
                        isListening = false;
                        emitPhase("idle");
                        emitEvent("interim", "{\"text\":\"\"}");
                        boolean softIdle = (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT);
                        if (wakeMode && isForeground) {
                            if (softIdle) {
                                wakeErrorStreak = 0;
                                scheduleWakeListen(420);
                            } else if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY && wakeErrorStreak < 3) {
                                wakeErrorStreak++;
                                resetSpeechRecognizer();
                                scheduleWakeListen(850);
                            } else {
                                wakeErrorStreak++;
                                if (wakeErrorStreak >= 6) {
                                    wakeMode = false;
                                    prefs.edit().putBoolean("wake_mode", false).apply();
                                    emitEvent("wakeState", "{\"enabled\":false}");
                                    emitEvent("toast", "{\"msg\":\"Hands-Free berhenti: " + LlmProtocol.escapeJson(speechErrorMessage(error)) + "\"}");
                                } else {
                                    scheduleWakeListen(1000);
                                }
                            }
                            return;
                        }
                        if (!softIdle) {
                            if (error == SpeechRecognizer.ERROR_CLIENT || error == SpeechRecognizer.ERROR_SERVER || error == 11 || error == 12 || error == 13) {
                                launchFallbackSpeechDialog();
                            } else {
                                emitEvent("toast", "{\"msg\":\"" + LlmProtocol.escapeJson(speechErrorMessage(error)) + "\"}");
                            }
                        }
                    }
                    @Override public void onResults(Bundle results) {
                        isListening = false;
                        wakeErrorStreak = 0;
                        ArrayList<String> matches = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        String text = (matches != null && !matches.isEmpty()) ? matches.get(0).trim() : "";
                        emitEvent("interim", "{\"text\":\"\"}");
                        if (text.isEmpty()) {
                            emitPhase("idle");
                            if (wakeMode && isForeground) scheduleWakeListen(450);
                            return;
                        }
                        boolean requireWake = wakeMode && !isManualSpeechTrigger;
                        isManualSpeechTrigger = false;
                        if (requireWake) {
                            String assistantName = prefs.getString("assistant_name", "GEANZ");
                            String wakeCmd = IntentRouter.extractWakeCommand(text, assistantName);
                            if (wakeCmd == null) {
                                emitPhase("idle");
                                emitEvent("toast", "{\"msg\":\"Menunggu panggilan 'Hai " + LlmProtocol.escapeJson(assistantName) + "...'\"}");
                                if (isForeground) scheduleWakeListen(420);
                                return;
                            }
                            if ("__WAKE_PING__".equals(wakeCmd)) {
                                String hi = "Hai! Ada yang bisa aku bantu sekarang?";
                                emitEvent("commandResult", "{\"reply\":\"" + LlmProtocol.escapeJson(hi) + "\",\"engine\":\"Wake Word\"}");
                                if (prefs.getBoolean("voice_reply", true) && voiceEngine != null) {
                                    voiceEngine.speakFull(hi);
                                } else {
                                    emitPhase("idle");
                                }
                                return;
                            }
                            emitEvent("voiceTranscript", "{\"text\":\"" + LlmProtocol.escapeJson(wakeCmd) + "\"}");
                        } else {
                            emitEvent("voiceTranscript", "{\"text\":\"" + LlmProtocol.escapeJson(text) + "\"}");
                        }
                    }
                    @Override public void onPartialResults(Bundle partialResults) {
                        ArrayList<String> matches = partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        if (matches != null && !matches.isEmpty()) {
                            emitEvent("interim", "{\"text\":\"" + LlmProtocol.escapeJson(matches.get(0)) + "\"}");
                        }
                    }
                    @Override public void onEvent(int eventType, Bundle params) {}
                });
            }
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "id-ID");
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
            intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L);
            intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L);
            speechRecognizer.startListening(intent);
        });
    }

    private void emitPhase(String phase) {
        emitEvent("phase", "{\"phase\":\"" + LlmProtocol.escapeJson(phase) + "\"}");
    }

    private void emitAudioLevel(double level) {
        emitJs("window.GeanzApp && window.GeanzApp.onAudioLevel(" + String.format(Locale.US, "%.3f", level) + ")");
    }

    private void emitProactiveBannerAsync() {
        if (runner != null) runner.emitProactiveBannerAsync();
    }

    private void emitFullControlStatus() {
        try {
            emitEvent("controlStatus", buildFullControlStatusJson().toString());
        } catch (Exception ignored) {
        }
    }

    private JSONObject buildFullControlStatusJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("accessibility", GeanzAccessibilityService.isActive(this));
            obj.put("notifications", GeanzNotificationService.isConnected(this));
            obj.put("writeSettings", Settings.System.canWrite(this));
            obj.put("usageStats", deviceActions.hasUsageStatsPermission());
            obj.put("allFiles", deviceActions.hasAllFilesPermission());
            obj.put("shizukuCode", shizukuBridge.getStatusCode());
            obj.put("shizukuLabel", shizukuBridge.getStatusLabel());
            obj.put("shizukuReady", shizukuBridge.hasPermission());
            obj.put("liveAgentActive", LiveAgentBus.getInstance().snapshot().liveServiceActive || prefs.getBoolean("live_agent_enabled", true));
            obj.put("overlayGranted", Settings.canDrawOverlays(this));
            obj.put("projectionActive", id.geanz.assistant.device.MediaProjectionCapturer.isActive());
        } catch (Exception ignored) {
        }
        return obj;
    }

    private void emitShizukuStatus() {
        if (shizukuBridge == null) return;
        try {
            JSONObject obj = new JSONObject();
            obj.put("code", shizukuBridge.getStatusCode());
            obj.put("label", shizukuBridge.getStatusLabel());
            obj.put("ready", shizukuBridge.hasPermission());
            emitEvent("shizukuState", obj.toString());
            emitFullControlStatus();
        } catch (Exception ignored) {
        }
    }

    private void emitAgentStep(String stepText) {
        emitEvent("agentStep", "{\"text\":\"" + LlmProtocol.escapeJson(stepText) + "\"}");
    }

    private void emitEvent(String name, String jsonPayload) {
        emitJs("window.GeanzApp && window.GeanzApp.onNativeEvent('" + name + "', " + jsonPayload + ")");
    }

    private void emitJs(String script) {
        mainHandler.post(() -> {
            if (webView != null) {
                webView.evaluateJavascript(script, null);
            }
        });
    }

    public final class GeanzBridge {

        @JavascriptInterface
        public String getOverviewJson() {
            JSONObject out = new JSONObject();
            try {
                JSONObject cfg = new JSONObject();
                cfg.put("assistant_name", prefs.getString("assistant_name", "GEANZ"));
                cfg.put("gemini_key", LlmProtocol.maskSecret(prefs.getString("gemini_key", "")));
                cfg.put("openai_key", LlmProtocol.maskSecret(prefs.getString("openai_key", "")));
                cfg.put("openai_base", prefs.getString("openai_base", "https://openrouter.ai/api/v1"));
                cfg.put("openai_model", prefs.getString("openai_model", "nvidia/nemotron-3.5-super-vl:free"));
                cfg.put("agent_max_steps", AgentLoopEngine.clampMaxSteps(prefs.getInt("agent_max_steps", AgentLoopEngine.DEFAULT_MAX_STEPS)));
                cfg.put("voice_reply", prefs.getBoolean("voice_reply", true));
                cfg.put("tts_voice", prefs.getString("tts_voice", "id-ID-GadisNeural"));
                cfg.put("wake_mode", wakeMode);
                cfg.put("remote_enabled", prefs.getBoolean("remote_enabled", false));
                cfg.put("remote_url", prefs.getString("remote_url", ""));
                cfg.put("remote_pin", LlmProtocol.maskSecret(prefs.getString("remote_pin", "")));
                cfg.put("remote_tls_pin", prefs.getString("remote_tls_pin", ""));
                cfg.put("ui_theme", normalizeThemeId(prefs.getString("ui_theme", "classic")));
                cfg.put("ui_accent", sanitizeHexColor(prefs.getString("ui_accent", "")));
                cfg.put("ui_accent2", sanitizeHexColor(prefs.getString("ui_accent2", "")));
                cfg.put("ui_warmth", Math.max(0, Math.min(60, prefs.getInt("ui_warmth", 0))));

                out.put("config", cfg);
                out.put("telemetry", deviceActions.getTelemetryJson());
                out.put("memories", memoryDb.listMemoriesJson("", 30));
                out.put("logs", memoryDb.listChatLogsJson(40));
                out.put("ttsReady", voiceEngine != null && voiceEngine.isReady());
                out.put("sttReady", SpeechRecognizer.isRecognitionAvailable(MainActivity.this));
                out.put("shizukuCode", shizukuBridge.getStatusCode());
                out.put("shizukuLabel", shizukuBridge.getStatusLabel());
                out.put("versionName", BuildConfig.VERSION_NAME);
                out.put("controls", buildFullControlStatusJson());
                out.put("proactive", ProactiveAdvisor.scanProactiveInitiative(MainActivity.this, deviceActions));
                out.put("safeTopDp", safeTopDp);
                out.put("safeBottomDp", safeBottomDp);
            } catch (Exception ignored) {
            }
            return out.toString();
        }

        @JavascriptInterface
        public String getTelemetryJson() {
            return deviceActions.getTelemetryJson().toString();
        }

        @JavascriptInterface
        public void requestShizukuPermission() {
            if (!shizukuBridge.isShizukuInstalled()) {
                emitEvent("toast", "{\"msg\":\"Shizuku belum terpasang di HP ini.\"}");
                return;
            }
            if (!shizukuBridge.isBinderAlive()) {
                deviceActions.openApp("shizuku");
                emitEvent("toast", "{\"msg\":\"Buka Shizuku lalu aktifkan Wireless Debugging / Mulai.\"}");
                return;
            }
            if (shizukuBridge.hasPermission()) {
                emitEvent("toast", "{\"msg\":\"Menyambungkan & memverifikasi Shizuku UserService...\"}");
                executor.execute(() -> {
                    ShizukuBridge.ShellResult ver = shizukuBridge.verifyAndWarmConnection();
                    mainHandler.post(() -> {
                        emitShizukuStatus();
                        emitFullControlStatus();
                        emitEvent("toast", "{\"msg\":\"" + LlmProtocol.escapeJson(ver.output) + "\"}");
                    });
                });
                return;
            }
            shizukuBridge.requestPermission();
        }

        @JavascriptInterface
        public void openPermission(String kind) {
            mainHandler.post(() -> deviceActions.openPermissionScreen(kind));
        }

        @JavascriptInterface
        public void stopAgent() {
            runner.stopAgent();
        }

        @JavascriptInterface
        public void toggleTurboVision() {
            if (id.geanz.assistant.device.MediaProjectionCapturer.isActive()) {
                Intent stopProj = new Intent(MainActivity.this, GeanzLiveService.class);
                stopProj.setAction(GeanzLiveService.ACTION_STOP_PROJECTION);
                startService(stopProj);
                emitEvent("toast", "{\"msg\":\"Turbo Vision dimatikan.\"}");
                mainHandler.postDelayed(() -> emitFullControlStatus(), 300);
                return;
            }
            mainHandler.post(() -> {
                android.media.projection.MediaProjectionManager mgr =
                        (android.media.projection.MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
                if (mgr != null && projectionLauncher != null) {
                    projectionLauncher.launch(mgr.createScreenCaptureIntent());
                } else {
                    emitEvent("toast", "{\"msg\":\"MediaProjection tidak didukung di perangkat ini.\"}");
                }
            });
        }

        @JavascriptInterface
        public void setWakeMode(boolean enabled) {
            wakeMode = enabled;
            wakeErrorStreak = 0;
            prefs.edit().putBoolean("wake_mode", enabled).apply();
            LiveAgentBus.getInstance().setWakeEnabled(enabled);
            emitEvent("wakeState", "{\"enabled\":" + enabled + "}");
            if (enabled) {
                if (prefs.getBoolean("live_agent_enabled", true)) {
                    GeanzLiveService.startOrUpdate(MainActivity.this);
                }
                triggerVoiceInputSafe(false);
            } else {
                stopSpeechNow();
            }
        }

        @JavascriptInterface
        public void toggleLiveAgent() {
            boolean next = !prefs.getBoolean("live_agent_enabled", true);
            prefs.edit().putBoolean("live_agent_enabled", next).apply();
            if (next) {
                if (Build.VERSION.SDK_INT >= 33
                        && ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
                    mainHandler.post(() -> notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS));
                }
                if (!Settings.canDrawOverlays(MainActivity.this) && shizukuBridge.hasPermission()) {
                    runner.grantLivePermissionsAsync(false);
                }
                GeanzLiveService.startOrUpdate(MainActivity.this);
                emitEvent("toast", "{\"msg\":\"Agen Live Always-On diaktifkan!\"}");
            } else {
                GeanzLiveService.stopServiceSafe(MainActivity.this);
                emitEvent("toast", "{\"msg\":\"Agen Live dimatikan.\"}");
            }
            mainHandler.postDelayed(() -> emitFullControlStatus(), 300);
        }

        @JavascriptInterface
        public void autoGrantLiveControl(boolean includeAccessibility) {
            if (!shizukuBridge.hasPermission()) {
                requestShizukuPermission();
                return;
            }
            runner.grantLivePermissionsAsync(includeAccessibility);
            mainHandler.postDelayed(() -> {
                if (prefs.getBoolean("live_agent_enabled", true)) {
                    GeanzLiveService.startOrUpdate(MainActivity.this);
                }
                emitFullControlStatus();
            }, 900);
        }

        @JavascriptInterface
        public void toggleHdRecording(boolean withVoice, String mode) {
            if (isRecordingHd) {
                finishHdRecordingAndSend(withVoice, mode);
            } else {
                if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    startHdRecordingInternal();
                } else {
                    mainHandler.post(() -> hdMicPermLauncher.launch(Manifest.permission.RECORD_AUDIO));
                }
            }
        }

        @JavascriptInterface
        public void testPcConnection(String urlOverride) {
            testPcConnectionWithPin(urlOverride, "");
        }

        @JavascriptInterface
        public void testPcConnectionWithPin(String urlOverride, String tlsPinOverride) {
            executor.execute(() -> {
                String target = (urlOverride != null && !urlOverride.trim().isEmpty())
                        ? urlOverride.trim()
                        : prefs.getString("remote_url", "");
                String effectivePin = (tlsPinOverride != null && !tlsPinOverride.trim().isEmpty())
                        ? tlsPinOverride.trim()
                        : prefs.getString("remote_tls_pin", "");
                llmClient.setRemoteTlsPin(effectivePin);
                boolean ok = llmClient.pingRemotePc(target);
                if (!ok) {
                    String errNow = llmClient.getLastRemoteError();
                    if (errNow == null || (!errNow.contains("SHA-256 TLS") && !errNow.contains("Sertifikat HTTPS"))) {
                        String recovered = llmClient.discoverLanPcUrl("");
                        if (!recovered.isEmpty()) {
                            ok = true;
                            target = recovered;
                            prefs.edit().putString("remote_url", target).apply();
                        }
                    }
                }
                JSONObject res = new JSONObject();
                try {
                    res.put("ok", ok);
                    res.put("url", target);
                    res.put("error", ok ? "" : llmClient.getLastRemoteError());
                } catch (Exception ignored) {}
                emitEvent("pcStatus", res.toString());
            });
        }

        @JavascriptInterface
        public void autoDiscoverPc() {
            executor.execute(() -> {
                llmClient.setRemoteTlsPin(prefs.getString("remote_tls_pin", ""));
                String found = llmClient.discoverLanPcUrl(prefs.getString("remote_url", ""));
                if (!found.isEmpty()) {
                    prefs.edit().putString("remote_url", found).apply();
                }
                JSONObject res = new JSONObject();
                try {
                    res.put("ok", !found.isEmpty());
                    res.put("url", found);
                    res.put("error", found.isEmpty() ? llmClient.getLastRemoteError() : "");
                } catch (Exception ignored) {}
                emitEvent("pcDiscovered", res.toString());
            });
        }

        @JavascriptInterface
        public void openDefaultAssistantSettings() {
            mainHandler.post(() -> deviceActions.openAssistantSettings());
        }

        @JavascriptInterface
        public void openExternalUrl(String url) {
            if (!LlmProtocol.isAllowedRemoteUrl(url)) return;
            mainHandler.post(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url.trim())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                } catch (Exception e) {
                    emitEvent("toast", "{\"msg\":\"Tidak ada browser yang bisa membuka URL tersebut.\"}");
                }
            });
        }

        @JavascriptInterface
        public void copyText(String text) {
            mainHandler.post(() -> deviceActions.copyClipboard(text == null ? "" : text));
        }

        @JavascriptInterface
        public void replaySpeech(String text) {
            if (voiceEngine == null || text == null || text.trim().isEmpty()) return;
            syncVoiceEngineConfig();
            voiceEngine.speakFull(text);
        }

        @JavascriptInterface
        public void previewVoice(String voiceId) {
            if (voiceEngine == null) return;
            prefs.edit().putString("tts_voice", voiceId).apply();
            syncVoiceEngineConfig();
            voiceEngine.speakFull("Halo Haseda, ini suara neural baru GEANZ Assistant. Terdengar jernih dan natural kan?");
        }

        @JavascriptInterface
        public void sendCommand(String text, boolean withVoice, String mode, String imageBase64, String imageMime) {
            final String input = text == null ? "" : text.trim();
            final boolean hasImg = imageBase64 != null && !imageBase64.isEmpty();
            if (input.isEmpty() && !hasImg) return;
            final String userDisplay = hasImg ? (input.isEmpty() ? "[Analisa Foto]" : input + " [+Foto]") : input;

            runner.submitCommand(userDisplay, withVoice, mode, imageBase64, imageMime, null, null);
        }

        @JavascriptInterface
        public void startListening() {
            if (isListening) return;
            if (voiceEngine != null) voiceEngine.stop();
            triggerVoiceInputSafe(true);
        }

        @JavascriptInterface
        public void stopListening() {
            wakeMode = false;
            prefs.edit().putBoolean("wake_mode", false).apply();
            emitEvent("wakeState", "{\"enabled\":false}");
            stopSpeechNow();
            cancelHdRecordingInternal();
        }

        @JavascriptInterface
        public void stopSpeaking() {
            if (voiceEngine != null) voiceEngine.stop();
            emitPhase("idle");
            if (wakeMode && isForeground && !isRecordingHd) scheduleWakeListen(450);
        }

        @JavascriptInterface
        public void pickImage() {
            mainHandler.post(() -> imagePickerLauncher.launch("image/*"));
        }

        @JavascriptInterface
        public void captureCamera() {
            mainHandler.post(() -> {
                try {
                    File camDir = new File(getCacheDir(), "camera");
                    if (!camDir.exists()) camDir.mkdirs();
                    File camFile = new File(camDir, "vision_cam.jpg");
                    pendingCameraUri = FileProvider.getUriForFile(
                            MainActivity.this,
                            getPackageName() + ".fileprovider",
                            camFile
                    );
                    cameraLauncher.launch(pendingCameraUri);
                } catch (Exception e) {
                    emitEvent("toast", "{\"msg\":\"Gagal membuka kamera: " + LlmProtocol.escapeJson(e.getMessage()) + "\"}");
                }
            });
        }

        @JavascriptInterface
        public String addMemory(String content, String tags) {
            memoryDb.addMemory(content, tags);
            return memoryDb.listMemoriesJson("", 30).toString();
        }

        @JavascriptInterface
        public String deleteMemory(long id) {
            memoryDb.deleteMemory(id);
            return memoryDb.listMemoriesJson("", 30).toString();
        }

        @JavascriptInterface
        public void clearChatHistory() {
            memoryDb.clearChatLogs();
        }

        @JavascriptInterface
        public String saveConfigJson(String rawJson) {
            try {
                JSONObject patch = new JSONObject(rawJson);
                SharedPreferences.Editor e = prefs.edit();
                if (patch.has("assistant_name")) {
                    String n = patch.optString("assistant_name", "").trim();
                    if (!n.isEmpty()) e.putString("assistant_name", n);
                }
                if (patch.has("gemini_key")) {
                    String gk = patch.optString("gemini_key", "").trim();
                    if (!LlmProtocol.shouldPreserveMasked(gk)) {
                        e.putString("gemini_key", gk);
                        boolean userCleared = gk.isEmpty();
                        e.putBoolean("gemini_key_user_cleared", userCleared);
                        llmClient.setBackupGeminiKeys(userCleared ? "" : BuildConfig.DEFAULT_BACKUP_GEMINI_KEYS);
                    }
                }
                if (patch.has("openai_key")) {
                    String ok = patch.optString("openai_key", "").trim();
                    if (!LlmProtocol.shouldPreserveMasked(ok)) e.putString("openai_key", ok);
                }
                if (patch.has("openai_base")) {
                    String ob = LlmProtocol.normalizeBaseUrl(patch.optString("openai_base", ""));
                    if (ob.isEmpty() || LlmProtocol.isAllowedRemoteUrl(ob)) {
                        e.putString("openai_base", ob);
                    }
                }
                if (patch.has("openai_model")) {
                    e.putString("openai_model", patch.optString("openai_model", "").trim());
                }
                if (patch.has("agent_max_steps")) {
                    e.putInt("agent_max_steps", AgentLoopEngine.clampMaxSteps(patch.optInt("agent_max_steps", AgentLoopEngine.DEFAULT_MAX_STEPS)));
                }
                if (patch.has("voice_reply")) {
                    e.putBoolean("voice_reply", patch.optBoolean("voice_reply", true));
                }
                if (patch.has("tts_voice")) {
                    String tv = patch.optString("tts_voice", "").trim();
                    if (!tv.isEmpty()) e.putString("tts_voice", tv);
                }
                if (patch.has("remote_enabled")) {
                    e.putBoolean("remote_enabled", patch.optBoolean("remote_enabled", false));
                }
                if (patch.has("remote_url")) {
                    String ru = patch.optString("remote_url", "").trim();
                    if (ru.isEmpty() || LlmProtocol.isAllowedRemoteUrl(ru)) {
                        e.putString("remote_url", LlmProtocol.normalizeBaseUrl(ru));
                    }
                }
                if (patch.has("remote_pin")) {
                    String rp = patch.optString("remote_pin", "").trim();
                    if (!LlmProtocol.shouldPreserveMasked(rp)) e.putString("remote_pin", rp);
                }
                if (patch.has("remote_tls_pin")) {
                    String normalizedPin = LlmClient.normalizeSha256Pin(patch.optString("remote_tls_pin", ""));
                    e.putString("remote_tls_pin", normalizedPin);
                    llmClient.setRemoteTlsPin(normalizedPin);
                }
                if (patch.has("ui_theme")) {
                    e.putString("ui_theme", normalizeThemeId(patch.optString("ui_theme", "classic")));
                }
                if (patch.has("ui_accent")) {
                    e.putString("ui_accent", sanitizeHexColor(patch.optString("ui_accent", "")));
                }
                if (patch.has("ui_accent2")) {
                    e.putString("ui_accent2", sanitizeHexColor(patch.optString("ui_accent2", "")));
                }
                if (patch.has("ui_warmth")) {
                    int warmth = Math.max(0, Math.min(60, patch.optInt("ui_warmth", 0)));
                    e.putInt("ui_warmth", warmth);
                }
                e.apply();
                String appliedTheme = normalizeThemeId(prefs.getString("ui_theme", "classic"));
                mainHandler.post(() -> applySystemBarStyleInternal(
                        isLightThemeId(appliedTheme),
                        defaultBgHexForTheme(appliedTheme)));
                syncVoiceEngineConfig();
            } catch (Exception ignored) {
            }
            return getOverviewJson();
        }

        @JavascriptInterface
        public void setSystemBarStyle(boolean lightIcons, String bgHex) {
            mainHandler.post(() -> applySystemBarStyleInternal(lightIcons, bgHex));
        }
    }

    private static String normalizeThemeId(String raw) {
        if (raw == null) return "classic";
        switch (raw.trim().toLowerCase()) {
            case "obsidian":
            case "dark":
                return "obsidian";
            case "emerald":
                return "emerald";
            case "gold":
            case "sapphire":
                return "gold";
            case "champagne":
            case "ivory":
            case "light":
                return "champagne";
            case "classic":
            case "mode1":
            default:
                return "classic";
        }
    }

    private static String sanitizeHexColor(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        return s.matches("^#[0-9a-fA-F]{6}$") ? s.toUpperCase() : "";
    }

    private static boolean isLightThemeId(String themeId) {
        String norm = normalizeThemeId(themeId);
        return "classic".equals(norm) || "champagne".equals(norm);
    }

    private static String defaultBgHexForTheme(String themeId) {
        switch (normalizeThemeId(themeId)) {
            case "obsidian":  return "#0A0F1A";
            case "emerald":   return "#081412";
            case "gold":      return "#0E1015";
            case "champagne": return "#F5F1E9";
            default:          return "#EEF3FF";
        }
    }

    private void applySystemBarStyleInternal(boolean lightIcons, String bgHex) {
        WindowInsetsControllerCompat ic = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (ic != null) {
            ic.setAppearanceLightStatusBars(lightIcons);
            ic.setAppearanceLightNavigationBars(lightIcons);
        }
        String validHex = sanitizeHexColor(bgHex);
        if (!validHex.isEmpty()) {
            try {
                int c = Color.parseColor(validHex);
                getWindow().getDecorView().setBackgroundColor(c);
                if (webView != null) webView.setBackgroundColor(c);
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mainHandler.removeCallbacksAndMessages(null);
        if (runner != null) {
            runner.setUiSink(null);
        }
        LiveAgentBus.getInstance().setMainForeground(false);
        cancelHdRecordingInternal();
        resetSpeechRecognizer();
        if (webView != null) {
            try {
                webView.removeJavascriptInterface("GeanzAndroid");
                webView.stopLoading();
                webView.loadUrl("about:blank");
                webView.clearHistory();
                webView.removeAllViews();
                webView.destroy();
            } catch (Throwable ignored) {
            }
            webView = null;
        }
    }
}
