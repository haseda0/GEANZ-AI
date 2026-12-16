package id.geanz.assistant.voice;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import id.geanz.assistant.core.EdgeDrm;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

/**
 * Native Microsoft Edge Neural TTS client using OkHttp WebSocket + Sec-MS-GEC v2.
 */
public final class EdgeTtsClient {

    private static final String WSS_BASE =
            "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"
                    + "?TrustedClientToken=" + EdgeDrm.TRUSTED_CLIENT_TOKEN;
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/" + EdgeDrm.CHROMIUM_MAJOR_VERSION
                    + ".0.0.0 Safari/537.36 Edg/" + EdgeDrm.CHROMIUM_MAJOR_VERSION + ".0.0.0";
    private static final SecureRandom RNG = new SecureRandom();

    private final OkHttpClient client;

    public EdgeTtsClient(OkHttpClient sharedClient) {
        this.client = sharedClient.newBuilder()
                .connectTimeout(7, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .build();
    }

    public byte[] synthesizeMp3(String text, String voiceId, String rate, int timeoutMs) {
        if (text == null || text.trim().isEmpty()) return null;
        String connId = UUID.randomUUID().toString().replace("-", "");
        String reqId = UUID.randomUUID().toString().replace("-", "");
        String url = WSS_BASE
                + "&ConnectionId=" + connId
                + "&Sec-MS-GEC=" + EdgeDrm.generateSecMsGecV2()
                + "&Sec-MS-GEC-Version=" + EdgeDrm.SEC_MS_GEC_VERSION;

        byte[] muidBytes = new byte[16];
        RNG.nextBytes(muidBytes);
        StringBuilder muidHex = new StringBuilder(32);
        for (byte b : muidBytes) muidHex.append(String.format(Locale.US, "%02X", b));

        Request req = new Request.Builder()
                .url(url)
                .header("Pragma", "no-cache")
                .header("Cache-Control", "no-cache")
                .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
                .header("User-Agent", USER_AGENT)
                .header("Accept-Language", "id-ID,id;q=0.9,en-US;q=0.8")
                .header("Cookie", "muid=" + muidHex + ";")
                .build();

        final CompletableFuture<byte[]> done = new CompletableFuture<>();
        final ByteArrayOutputStream audioOut = new ByteArrayOutputStream();
        final WebSocket[] wsHolder = new WebSocket[1];

        WebSocket ws = client.newWebSocket(req, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket webSocket, Response response) {
                try {
                    String ts = edgeDateString();
                    String cfg = "X-Timestamp:" + ts + "\r\n"
                            + "Content-Type:application/json; charset=utf-8\r\n"
                            + "Path:speech.config\r\n\r\n"
                            + "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{"
                            + "\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"false\"},"
                            + "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}";
                    webSocket.send(cfg);

                    String ssml = EdgeDrm.buildSsml(voiceId, rate, text);
                    String ssmlMsg = "X-RequestId:" + reqId + "\r\n"
                            + "Content-Type:application/ssml+xml\r\n"
                            + "X-Timestamp:" + ts + "Z\r\n"
                            + "Path:ssml\r\n\r\n"
                            + ssml;
                    webSocket.send(ssmlMsg);
                } catch (Throwable t) {
                    done.completeExceptionally(t);
                    try { webSocket.close(1000, "err"); } catch (Throwable ignored) {}
                }
            }

            @Override
            public void onMessage(WebSocket webSocket, String message) {
                if (message != null && (message.contains("Path:turn.end") || message.contains("Path: turn.end"))) {
                    byte[] bytes = audioOut.toByteArray();
                    done.complete(bytes.length > 0 ? bytes : null);
                    try { webSocket.close(1000, "done"); } catch (Throwable ignored) {}
                }
            }

            @Override
            public void onMessage(WebSocket webSocket, ByteString bytes) {
                if (bytes == null || bytes.size() < 2) return;
                byte[] raw = bytes.toByteArray();
                int hdrLen = ((raw[0] & 0xFF) << 8) | (raw[1] & 0xFF);
                if (2 + hdrLen > raw.length) return;
                String hdr = new String(raw, 2, hdrLen, StandardCharsets.US_ASCII);
                if (hdr.contains("Path:audio") || hdr.contains("Path: audio")) {
                    int audioOff = 2 + hdrLen;
                    if (raw.length > audioOff) {
                        audioOut.write(raw, audioOff, raw.length - audioOff);
                    }
                }
            }

            @Override
            public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                if (response != null) {
                    String srvDate = response.header("Date");
                    adjustClockSkewFromHttpDate(srvDate);
                }
                done.completeExceptionally(t instanceof Exception ? t : new IOException(String.valueOf(t)));
            }

            @Override
            public void onClosed(WebSocket webSocket, int code, String reason) {
                if (!done.isDone()) {
                    byte[] bytes = audioOut.toByteArray();
                    done.complete(bytes.length > 0 ? bytes : null);
                }
            }
        });
        wsHolder[0] = ws;

        try {
            return done.get(Math.max(3000, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (Throwable e) {
            if (wsHolder[0] != null) {
                try { wsHolder[0].cancel(); } catch (Throwable ignored) {}
            }
            return null;
        }
    }

    private static String edgeDateString() {
        SimpleDateFormat sdf = new SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(new Date());
    }

    private static void adjustClockSkewFromHttpDate(String rfcDate) {
        if (rfcDate == null || rfcDate.trim().isEmpty()) return;
        try {
            SimpleDateFormat sdf = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", Locale.US);
            Date serverDate = sdf.parse(rfcDate);
            if (serverDate != null) {
                double delta = (serverDate.getTime() / 1000.0) - EdgeDrm.getCurrentUnixSeconds();
                EdgeDrm.adjClockSkewSeconds(delta);
            }
        } catch (Exception ignored) {
        }
    }
}
