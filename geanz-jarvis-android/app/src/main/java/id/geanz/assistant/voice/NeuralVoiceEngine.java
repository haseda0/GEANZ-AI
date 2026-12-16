package id.geanz.assistant.voice;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import id.geanz.assistant.core.EdgeDrm;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Dual-tier Neural TTS Engine with prefetching sentence pipeline + seamless offline Android TTS fallback.
 */
public final class NeuralVoiceEngine {

    public interface VoiceEvents {
        void onSpeakingStart();
        void onSpeakingLevel(double level);
        void onSpeakingEnd();
    }

    private static final class AudioTask {
        final int session;
        final String text;
        final Future<File> audioFuture;

        AudioTask(int session, String text, Future<File> audioFuture) {
            this.session = session;
            this.text = text;
            this.audioFuture = audioFuture;
        }
    }

    private static final AudioTask END_SENTINEL = new AudioTask(-1, "", null);

    private final Context appContext;
    private final OkHttpClient okHttp;
    private final EdgeTtsClient edgeTtsClient;
    private final VoiceEvents events;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService prefetchPool = Executors.newFixedThreadPool(2);
    private final ExecutorService playerLoopExecutor = Executors.newSingleThreadExecutor();
    private final BlockingQueue<AudioTask> playbackQueue = new LinkedBlockingQueue<>();
    private final AtomicInteger sessionGen = new AtomicInteger(1);

    private TextToSpeech systemTts;
    private volatile boolean systemTtsReady = false;
    private volatile MediaPlayer activePlayer;
    private volatile boolean speakingNow = false;
    private volatile boolean released = false;

    private volatile String voiceId = "id-ID-GadisNeural";
    private volatile String geminiKey = "";

    private final Runnable pulseTicker = new Runnable() {
        private double phase = 0;

        @Override
        public void run() {
            if (!speakingNow || released) return;
            phase += 0.45;
            double level = 0.35 + Math.abs(Math.sin(phase) * 0.55);
            events.onSpeakingLevel(level);
            mainHandler.postDelayed(this, 65);
        }
    };

    public NeuralVoiceEngine(Context context, OkHttpClient sharedClient, VoiceEvents events) {
        this.appContext = context.getApplicationContext();
        this.okHttp = sharedClient;
        this.edgeTtsClient = new EdgeTtsClient(sharedClient);
        this.events = events;
        initSystemTts();
        startPlayerLoop();
        prefetchPool.execute(this::cleanupOrphanCacheFiles);
    }

    private void cleanupOrphanCacheFiles() {
        try {
            File dir = appContext.getCacheDir();
            if (dir == null || !dir.exists()) return;
            File[] files = dir.listFiles();
            if (files == null) return;
            long cutoff = System.currentTimeMillis() - 60_000L;
            for (File f : files) {
                String n = f.getName();
                if ((n.startsWith("geanz_tts_") || n.startsWith("geanz_voice_")) && f.lastModified() < cutoff) {
                    f.delete();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public void configure(String selectedVoiceId, String geminiApiKey) {
        this.voiceId = (selectedVoiceId == null || selectedVoiceId.trim().isEmpty())
                ? "id-ID-GadisNeural" : selectedVoiceId.trim();
        this.geminiKey = geminiApiKey == null ? "" : geminiApiKey.trim();
    }

    public boolean isReady() {
        return true;
    }

    public boolean isSystemTtsReady() {
        return systemTtsReady;
    }

    private void initSystemTts() {
        systemTts = new TextToSpeech(appContext, status -> {
            if (status == TextToSpeech.SUCCESS) {
                int lang = systemTts.setLanguage(new Locale("id", "ID"));
                systemTtsReady = lang != TextToSpeech.LANG_MISSING_DATA && lang != TextToSpeech.LANG_NOT_SUPPORTED;
                if (!systemTtsReady) {
                    systemTts.setLanguage(Locale.US);
                    systemTtsReady = true;
                }
                systemTts.setSpeechRate(1.04f);
                systemTts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String utteranceId) {
                        notifyStart();
                    }
                    @Override public void onDone(String utteranceId) {
                        notifyEnd();
                    }
                    @Override public void onError(String utteranceId) {
                        notifyEnd();
                    }
                });
            }
        });
    }

    private void startPlayerLoop() {
        playerLoopExecutor.execute(() -> {
            while (!released) {
                try {
                    AudioTask task = playbackQueue.take();
                    if (task == END_SENTINEL || task.session != sessionGen.get()) {
                        if (playbackQueue.isEmpty() && speakingNow) notifyEnd();
                        continue;
                    }
                    File audioFile = null;
                    try {
                        audioFile = task.audioFuture.get(16, TimeUnit.SECONDS);
                    } catch (Throwable ignored) {
                    }
                    if (task.session != sessionGen.get() || released) {
                        if (audioFile != null) audioFile.delete();
                        continue;
                    }
                    if (audioFile != null && audioFile.exists() && audioFile.length() > 128) {
                        notifyStart();
                        playAudioFileBlocking(audioFile, task.session);
                        audioFile.delete();
                    } else {
                        speakFallbackAndroidSync(task.text, task.session);
                    }
                    if (playbackQueue.isEmpty() && task.session == sessionGen.get()) {
                        notifyEnd();
                    }
                } catch (InterruptedException ie) {
                    break;
                } catch (Throwable ignored) {
                }
            }
        });
    }

    public int beginNewStream() {
        stopInternal(false);
        return sessionGen.incrementAndGet();
    }

    public void enqueueSentence(int sessionId, String rawSentence) {
        if (released || sessionId != sessionGen.get()) return;
        String clean = EdgeDrm.cleanForSpeech(rawSentence);
        if (clean.isEmpty()) return;

        final String curVoice = this.voiceId;
        final String curGKey = this.geminiKey;
        if ("android-local".equals(curVoice)) {
            playbackQueue.offer(new AudioTask(sessionId, clean, CompletableFutureHelper.completed(null)));
            return;
        }
        Future<File> fut = prefetchPool.submit(() -> synthesizeToTempFile(clean, curVoice, curGKey, sessionId));
        playbackQueue.offer(new AudioTask(sessionId, clean, fut));
    }

    public void speakFull(String markdownText) {
        int sess = beginNewStream();
        String clean = EdgeDrm.cleanForSpeech(markdownText);
        if (clean.isEmpty()) {
            notifyEnd();
            return;
        }
        if (clean.length() > 700) clean = clean.substring(0, 700);
        if ("android-local".equals(voiceId)) {
            enqueueSentence(sess, clean);
            return;
        }
        List<String> parts = EdgeDrm.splitSpeechSentences(clean, 150);
        if (parts.isEmpty()) {
            notifyEnd();
            return;
        }
        for (String p : parts) {
            enqueueSentence(sess, p);
        }
    }

    public void stop() {
        stopInternal(true);
    }

    private void stopInternal(boolean notifyIdle) {
        sessionGen.incrementAndGet();
        List<AudioTask> drained = new ArrayList<>();
        playbackQueue.drainTo(drained);
        for (AudioTask t : drained) {
            if (t != null && t.audioFuture != null) {
                if (t.audioFuture.isDone() && !t.audioFuture.isCancelled()) {
                    try {
                        File f = t.audioFuture.get(5, TimeUnit.MILLISECONDS);
                        if (f != null && f.exists()) f.delete();
                    } catch (Throwable ignored) {}
                } else {
                    t.audioFuture.cancel(true);
                }
            }
        }
        playbackQueue.offer(END_SENTINEL);
        MediaPlayer mp = activePlayer;
        activePlayer = null;
        if (mp != null) {
            try {
                if (mp.isPlaying()) mp.stop();
            } catch (Throwable ignored) {}
            try { mp.release(); } catch (Throwable ignored) {}
        }
        if (systemTts != null) {
            try { systemTts.stop(); } catch (Throwable ignored) {}
        }
        if (notifyIdle) notifyEnd();
    }

    private File synthesizeToTempFile(String cleanText, String vId, String gKey, int sess) {
        if (sess != sessionGen.get()) return null;
        try {
            if (vId.startsWith("gemini:") && !gKey.isEmpty()) {
                byte[] wav = synthesizeGeminiTtsWav(cleanText, vId.substring("gemini:".length()), gKey);
                if (wav != null && wav.length > 64) {
                    return writeTempAudio(wav, ".wav");
                }
            }
            String edgeVoice = vId.startsWith("gemini:") ? "id-ID-GadisNeural" : vId;
            byte[] mp3 = edgeTtsClient.synthesizeMp3(cleanText, edgeVoice, "+6%", 11000);
            if (mp3 != null && mp3.length > 128) {
                return writeTempAudio(mp3, ".mp3");
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private File writeTempAudio(byte[] bytes, String ext) throws Exception {
        File f = File.createTempFile("geanz_tts_", ext, appContext.getCacheDir());
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(bytes);
        }
        return f;
    }

    private void playAudioFileBlocking(File file, int sess) {
        final Object lock = new Object();
        final boolean[] finished = {false};
        MediaPlayer mp = new MediaPlayer();
        activePlayer = mp;
        try {
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            mp.setDataSource(file.getAbsolutePath());
            mp.setOnCompletionListener(m -> {
                synchronized (lock) {
                    finished[0] = true;
                    lock.notifyAll();
                }
            });
            mp.setOnErrorListener((m, what, extra) -> {
                synchronized (lock) {
                    finished[0] = true;
                    lock.notifyAll();
                }
                return true;
            });
            mp.prepare();
            if (sess != sessionGen.get()) return;
            mp.start();
            synchronized (lock) {
                long deadline = System.currentTimeMillis() + 35000L;
                while (!finished[0] && sess == sessionGen.get() && !released) {
                    long rem = deadline - System.currentTimeMillis();
                    if (rem <= 0) break;
                    lock.wait(Math.min(rem, 400));
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (activePlayer == mp) activePlayer = null;
            try { mp.release(); } catch (Throwable ignored) {}
        }
    }

    private void speakFallbackAndroidSync(String text, int sess) {
        if (!systemTtsReady || systemTts == null || sess != sessionGen.get()) return;
        final Object lock = new Object();
        final boolean[] done = {false};
        final String uid = "g_fb_" + System.nanoTime();
        systemTts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String utteranceId) {
                if (uid.equals(utteranceId)) notifyStart();
            }
            @Override public void onDone(String utteranceId) {
                if (!uid.equals(utteranceId)) return;
                synchronized (lock) { done[0] = true; lock.notifyAll(); }
            }
            @Override public void onError(String utteranceId) {
                if (!uid.equals(utteranceId)) return;
                synchronized (lock) { done[0] = true; lock.notifyAll(); }
            }
        });
        int speakRes = systemTts.speak(text, TextToSpeech.QUEUE_FLUSH, null, uid);
        if (speakRes != TextToSpeech.SUCCESS) {
            return;
        }
        synchronized (lock) {
            long deadline = System.currentTimeMillis() + 25000L;
            while (!done[0] && sess == sessionGen.get() && !released) {
                long rem = deadline - System.currentTimeMillis();
                if (rem <= 0) break;
                try { lock.wait(Math.min(rem, 400)); } catch (InterruptedException ignored) { break; }
            }
        }
    }

    private byte[] synthesizeGeminiTtsWav(String text, String prebuiltVoice, String gKey) {
        try {
            JSONObject reqJson = new JSONObject();
            reqJson.put("contents", new JSONArray().put(
                    new JSONObject().put("parts", new JSONArray().put(new JSONObject().put("text", text)))
            ));
            JSONObject voiceCfg = new JSONObject().put("prebuiltVoiceConfig",
                    new JSONObject().put("voiceName", prebuiltVoice.isEmpty() ? "Kore" : prebuiltVoice));
            JSONObject speechCfg = new JSONObject().put("voiceConfig", voiceCfg);
            JSONObject genCfg = new JSONObject()
                    .put("responseModalities", new JSONArray().put("AUDIO"))
                    .put("speechConfig", speechCfg);
            reqJson.put("generationConfig", genCfg);

            Request req = new Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash-preview-tts:generateContent")
                    .header("Content-Type", "application/json; charset=UTF-8")
                    .header("x-goog-api-key", gKey)
                    .post(RequestBody.create(reqJson.toString(), MediaType.get("application/json; charset=utf-8")))
                    .build();

            try (Response resp = okHttp.newBuilder().readTimeout(18, TimeUnit.SECONDS).build().newCall(req).execute()) {
                if (!resp.isSuccessful() || resp.body() == null) return null;
                JSONObject root = new JSONObject(resp.body().string());
                JSONArray cands = root.optJSONArray("candidates");
                if (cands == null || cands.length() == 0) return null;
                String b64 = cands.getJSONObject(0).getJSONObject("content")
                        .getJSONArray("parts").getJSONObject(0).getJSONObject("inlineData").getString("data");
                byte[] pcm = Base64.decode(b64, Base64.DEFAULT);
                return wrapPcm24kMonoWav(pcm, 24000, 1, 16);
            }
        } catch (Throwable e) {
            return null;
        }
    }

    private static byte[] wrapPcm24kMonoWav(byte[] pcm, int sampleRate, int channels, int bitsPerSample) {
        int byteRate = sampleRate * channels * bitsPerSample / 8;
        int totalDataLen = pcm.length + 36;
        byte[] wav = new byte[44 + pcm.length];
        wav[0] = 'R'; wav[1] = 'I'; wav[2] = 'F'; wav[3] = 'F';
        wav[4] = (byte) (totalDataLen & 0xff);
        wav[5] = (byte) ((totalDataLen >> 8) & 0xff);
        wav[6] = (byte) ((totalDataLen >> 16) & 0xff);
        wav[7] = (byte) ((totalDataLen >> 24) & 0xff);
        wav[8] = 'W'; wav[9] = 'A'; wav[10] = 'V'; wav[11] = 'E';
        wav[12] = 'f'; wav[13] = 'm'; wav[14] = 't'; wav[15] = ' ';
        wav[16] = 16; wav[17] = 0; wav[18] = 0; wav[19] = 0;
        wav[20] = 1; wav[21] = 0;
        wav[22] = (byte) channels; wav[23] = 0;
        wav[24] = (byte) (sampleRate & 0xff);
        wav[25] = (byte) ((sampleRate >> 8) & 0xff);
        wav[26] = (byte) ((sampleRate >> 16) & 0xff);
        wav[27] = (byte) ((sampleRate >> 24) & 0xff);
        wav[28] = (byte) (byteRate & 0xff);
        wav[29] = (byte) ((byteRate >> 8) & 0xff);
        wav[30] = (byte) ((byteRate >> 16) & 0xff);
        wav[31] = (byte) ((byteRate >> 24) & 0xff);
        wav[32] = (byte) (channels * bitsPerSample / 8); wav[33] = 0;
        wav[34] = (byte) bitsPerSample; wav[35] = 0;
        wav[36] = 'd'; wav[37] = 'a'; wav[38] = 't'; wav[39] = 'a';
        wav[40] = (byte) (pcm.length & 0xff);
        wav[41] = (byte) ((pcm.length >> 8) & 0xff);
        wav[42] = (byte) ((pcm.length >> 16) & 0xff);
        wav[43] = (byte) ((pcm.length >> 24) & 0xff);
        System.arraycopy(pcm, 0, wav, 44, pcm.length);
        return wav;
    }

    private void notifyStart() {
        if (!speakingNow) {
            speakingNow = true;
            mainHandler.post(() -> {
                events.onSpeakingStart();
                mainHandler.removeCallbacks(pulseTicker);
                mainHandler.post(pulseTicker);
            });
        }
    }

    private void notifyEnd() {
        if (speakingNow) {
            speakingNow = false;
            mainHandler.post(() -> {
                mainHandler.removeCallbacks(pulseTicker);
                events.onSpeakingLevel(0.0);
                events.onSpeakingEnd();
            });
        }
    }

    public void shutdown() {
        released = true;
        stopInternal(false);
        prefetchPool.shutdownNow();
        playerLoopExecutor.shutdownNow();
        if (systemTts != null) {
            try {
                systemTts.stop();
                systemTts.shutdown();
            } catch (Throwable ignored) {}
        }
    }

    private static final class CompletableFutureHelper {
        static Future<File> completed(File val) {
            java.util.concurrent.CompletableFuture<File> f = new java.util.concurrent.CompletableFuture<>();
            f.complete(val);
            return f;
        }
    }
}
