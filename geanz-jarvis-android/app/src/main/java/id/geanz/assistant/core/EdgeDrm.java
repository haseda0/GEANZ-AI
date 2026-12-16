package id.geanz.assistant.core;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Pure Java Microsoft Edge Neural TTS Sec-MS-GEC v2 token generator,
 * SSML builder, and streaming sentence chunker.
 */
public final class EdgeDrm {

    public static final String TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4";
    public static final String CHROMIUM_FULL_VERSION = "143.0.3650.75";
    public static final String CHROMIUM_MAJOR_VERSION = "143";
    public static final String SEC_MS_GEC_VERSION = "2-" + CHROMIUM_FULL_VERSION;

    private static final double WIN_EPOCH = 11644473600.0;
    private static final double WINDOW_SECONDS = 300.0;
    private static final double SECONDS_TO_TICKS = 1e7;
    private static final long U32 = 0xFFFFFFFFL;

    private static volatile double clockSkewSeconds = 0.0;

    private static final long[] SHA256_INITIAL = {
            0x6A09E667L, 0xBB67AE85L, 0x3C6EF372L, 0xA54FF53AL,
            0x510E527FL, 0x9B05688CL, 0x1F83D9ABL, 0x5BE0CD19L
    };

    private static final long[] SHA256_STATE = {
            0xFD9FBEA2L, 0x91243CE7L, 0xBE499094L, 0xCD2E1E0AL,
            0x6C006F49L, 0x04BD35ABL, 0xFEB0A7E4L, 0x03EFFBD2L
    };

    private static final long[] SHA256_SCHEDULE = {
            0xEB24BF9EL, 0x1558691FL, 0xA0C09EE2L, 0x0CFA32BAL,
            0xA622EE8CL, 0xD1DD9491L, 0xC0DD25A0L, 0xF9E70AB6L,
            0xF0C31573L, 0x7058CE4EL, 0x7188E606L, 0x00E5AB33L,
            0xD258B060L, 0x72766564L
    };

    private static final long[] SHA256_ROUND_CONSTANTS = {
            0x428A2F98L, 0x71374491L, 0xB5C0FBCFL, 0xE9B5DBA5L, 0x3956C25BL, 0x59F111F1L, 0x923F82A4L, 0xAB1C5ED5L,
            0xD807AA98L, 0x12835B01L, 0x243185BEL, 0x550C7DC3L, 0x72BE5D74L, 0x80DEB1FEL, 0x9BDC06A7L, 0xC19BF174L,
            0xE49B69C1L, 0xEFBE4786L, 0x0FC19DC6L, 0x240CA1CCL, 0x2DE92C6FL, 0x4A7484AAL, 0x5CB0A9DCL, 0x76F988DAL,
            0x983E5152L, 0xA831C66DL, 0xB00327C8L, 0xBF597FC7L, 0xC6E00BF3L, 0xD5A79147L, 0x06CA6351L, 0x14292967L,
            0x27B70A85L, 0x2E1B2138L, 0x4D2C6DFCL, 0x53380D13L, 0x650A7354L, 0x766A0ABBL, 0x81C2C92EL, 0x92722C85L,
            0xA2BFE8A1L, 0xA81A664BL, 0xC24B8B70L, 0xC76C51A3L, 0xD192E819L, 0xD6990624L, 0xF40E3585L, 0x106AA070L,
            0x19A4C116L, 0x1E376C08L, 0x2748774CL, 0x34B0BCB5L, 0x391C0CB3L, 0x4ED8AA4AL, 0x5B9CCA4FL, 0x682E6FF3L,
            0x748F82EEL, 0x78A5636FL, 0x84C87814L, 0x8CC70208L, 0x90BEFFFAL, 0xA4506CEBL, 0xBEF9A3F7L, 0xC67178F2L
    };

    private static final long SHA256_ADJUSTMENT = 0xC9DC06A7L;
    private static final long SHA256_SIGMA0_ADJUSTMENT = 0x059C0B80L;
    private static final long SHA256_SIGMA1_ADJUSTMENT = 0x000B92C0L;
    private static final long[] SHA256_BLOCK_CONSTANTS = buildBlockConstants();

    private static final long[][] CS64_COEFFS = {
            {0xE82E91B1L, 0xB32700D0L},
            {0x44DE24C6L, 0x88DFF51DL},
            {0x3BEB65BCL, 0x29514038L},
            {0xC89C5933L, 0xB328CBDFL},
            {0x8D1EC211L, 0xD405B4D5L},
            {0x314EF5D5L, 0x26E55F3CL},
            {0xE92491B1L, 0x607801C6L},
            {0xF0A5B9D5L, 0x82B2C1FBL},
            {0x06064CF3L, 0xFA51A3DAL},
            {0xDA79FA60L, 0x207CC464L},
            {0xBED20560L, 0x3C3C74F3L},
            {0x89F9C9F8L, 0xD2D14B61L},
            {0x35FA38C6L, 0xBB04A2C1L},
            {0xCB49E3C6L, 0xC5626167L}
    };
    private static final long CS64_FACTOR = 0x82893933L;
    private static final long CS64_ADJUST0 = 0xF2F90B1AL;
    private static final long CS64_ADJUST1 = 0x0B1A0000L;

    private EdgeDrm() {}

    private static long[] buildBlockConstants() {
        long[] c = Arrays.copyOf(SHA256_ROUND_CONSTANTS, SHA256_ROUND_CONSTANTS.length);
        c[14] = SHA256_ADJUSTMENT;
        return c;
    }

    public static void adjClockSkewSeconds(double deltaSeconds) {
        clockSkewSeconds += deltaSeconds;
    }

    public static double getCurrentUnixSeconds() {
        return (System.currentTimeMillis() / 1000.0) + clockSkewSeconds;
    }

    public static String generateSecMsGecV2() {
        return generateSecMsGecV2(getCurrentUnixSeconds());
    }

    public static String generateSecMsGecV2(double unixTimestampSeconds) {
        double ticks = unixTimestampSeconds + WIN_EPOCH;
        ticks -= (ticks % WINDOW_SECONDS);
        ticks *= SECONDS_TO_TICKS;
        String input = String.format(Locale.US, "%.0f%s", ticks, TRUSTED_CLIENT_TOKEN);
        byte[] data = input.getBytes(StandardCharsets.US_ASCII);
        byte[] digest = customSha256Digest(data);
        long[] cs64 = cs64Digest(data, digest);
        byte[] csBytes = new byte[]{
                (byte) (cs64[0] & 0xFF), (byte) ((cs64[0] >>> 8) & 0xFF),
                (byte) ((cs64[0] >>> 16) & 0xFF), (byte) ((cs64[0] >>> 24) & 0xFF),
                (byte) (cs64[1] & 0xFF), (byte) ((cs64[1] >>> 8) & 0xFF),
                (byte) ((cs64[1] >>> 16) & 0xFF), (byte) ((cs64[1] >>> 24) & 0xFF)
        };
        return toUpperHex(csBytes) + "-" + toUpperHex(digest);
    }

    private static long rotr(long v, int n) {
        long x = v & U32;
        return ((x >>> n) | (x << (32 - n))) & U32;
    }

    private static long rol16(long v) {
        long x = v & U32;
        return ((x << 16) | (x >>> 16)) & U32;
    }

    private static long sigma0(long x) {
        return (rotr(x, 7) ^ rotr(x, 18) ^ ((x & U32) >>> 3)) & U32;
    }

    private static long sigma1(long x) {
        return (rotr(x, 17) ^ rotr(x, 19) ^ ((x & U32) >>> 10)) & U32;
    }

    private static void expandSchedule(long[] w, int start) {
        for (int i = start; i < 64; i++) {
            w[i] = (sigma1(w[i - 2]) + w[i - 7] + sigma0(w[i - 15]) + w[i - 16]) & U32;
        }
    }

    private static long[] sha256Rounds(long[] state, long[] w, int firstRound) {
        long a = state[0], b = state[1], c = state[2], d = state[3];
        long e = state[4], f = state[5], g = state[6], h = state[7];
        long[] constants = (firstRound == 14) ? SHA256_BLOCK_CONSTANTS : SHA256_ROUND_CONSTANTS;
        for (int i = firstRound; i < 64; i++) {
            long s1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
            long ch = g ^ (e & (f ^ g));
            long t1 = (h + s1 + ch + constants[i] + w[i]) & U32;
            long s0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
            long maj = (a & b) | (c & (a | b));
            long t2 = (s0 + maj) & U32;
            h = g;
            g = f;
            f = e;
            e = (d + t1) & U32;
            d = c;
            c = b;
            b = a;
            a = (t1 + t2) & U32;
        }
        return new long[]{a, b, c, d, e, f, g, h};
    }

    private static long[] customSha256Init(byte[] prefix7) {
        long[] w = new long[64];
        w[14] = ((prefix7[0] & 0xFFL) << 16) | ((prefix7[1] & 0xFFL) << 8) | (prefix7[2] & 0xFFL);
        w[15] = ((prefix7[3] & 0xFFL) << 24) | ((prefix7[4] & 0xFFL) << 16)
                | ((prefix7[5] & 0xFFL) << 8) | (prefix7[6] & 0xFFL);
        for (int i = 16; i < 30; i++) {
            long v = SHA256_SCHEDULE[i - 16];
            if (i - 2 >= 14) {
                long s1 = sigma1(w[i - 2]);
                v += (i == 16) ? (s1 ^ SHA256_SIGMA1_ADJUSTMENT) : s1;
            }
            if (i - 7 >= 14) {
                v += w[i - 7];
            }
            if (i - 15 >= 14) {
                long s0 = sigma0(w[i - 15]);
                v += (i == 29) ? (s0 ^ SHA256_SIGMA0_ADJUSTMENT) : s0;
            }
            w[i] = v & U32;
        }
        w[30] = (sigma1(w[28]) + w[23] + sigma0(w[15]) + w[14]
                + SHA256_ADJUSTMENT - SHA256_ROUND_CONSTANTS[14]) & U32;
        expandSchedule(w, 31);
        long[] working = sha256Rounds(SHA256_STATE, w, 14);
        long[] out = new long[8];
        for (int i = 0; i < 8; i++) {
            out[i] = (SHA256_INITIAL[i] + working[i]) & U32;
        }
        return out;
    }

    private static byte[] customSha256Digest(byte[] data) {
        if (data.length < 7) throw new IllegalArgumentException("Salt must be >= 7 bytes");
        long bitLen = (57L + data.length) * 8L;
        int remLen = data.length - 7;
        int zeroPad = (55 - (remLen % 64) + 64) % 64;
        byte[] padded = new byte[remLen + 1 + zeroPad + 8];
        System.arraycopy(data, 7, padded, 0, remLen);
        padded[remLen] = (byte) 0x80;
        for (int i = 0; i < 8; i++) {
            padded[padded.length - 8 + i] = (byte) ((bitLen >>> (56 - i * 8)) & 0xFF);
        }

        long[] state = customSha256Init(data);
        long[] w = new long[64];
        for (int off = 0; off < padded.length; off += 64) {
            for (int i = 0; i < 16; i++) {
                int p = off + i * 4;
                w[i] = ((padded[p] & 0xFFL) << 24) | ((padded[p + 1] & 0xFFL) << 16)
                        | ((padded[p + 2] & 0xFFL) << 8) | (padded[p + 3] & 0xFFL);
            }
            expandSchedule(w, 16);
            long[] working = sha256Rounds(state, w, 0);
            for (int i = 0; i < 8; i++) {
                state[i] = (state[i] + working[i]) & U32;
            }
        }
        byte[] out = new byte[32];
        for (int i = 0; i < 8; i++) {
            long s = state[i];
            out[i * 4] = (byte) ((s >>> 24) & 0xFF);
            out[i * 4 + 1] = (byte) ((s >>> 16) & 0xFF);
            out[i * 4 + 2] = (byte) ((s >>> 8) & 0xFF);
            out[i * 4 + 3] = (byte) (s & 0xFF);
        }
        return out;
    }

    private static long[] cs64Digest(byte[] data, byte[] digest) {
        long keyA = ((digest[0] & 0xFFL) | ((digest[1] & 0xFFL) << 8)
                | ((digest[2] & 0xFFL) << 16) | ((digest[3] & 0xFFL) << 24)) | 1L;
        long keyB = ((digest[4] & 0xFFL) | ((digest[5] & 0xFFL) << 8)
                | ((digest[6] & 0xFFL) << 16) | ((digest[7] & 0xFFL) << 24)) | 1L;
        long f0 = (keyA * CS64_FACTOR) & U32;
        long f1 = (keyB * CS64_FACTOR) & U32;

        byte[] zeroData = new byte[data.length + 1];
        System.arraycopy(data, 0, zeroData, 1, data.length);
        int padZero = (4 - (zeroData.length % 4)) % 4;
        byte[] wordBytes = Arrays.copyOf(zeroData, zeroData.length + padZero);
        int rawWords = wordBytes.length / 4;
        int evenWords = (rawWords % 2 == 0) ? rawWords : (rawWords + 1);

        int totalLen = CS64_COEFFS.length + evenWords;
        long[] terms = new long[totalLen];
        long[] offsets = new long[totalLen];
        for (int i = 0; i < CS64_COEFFS.length; i++) {
            terms[i] = (CS64_COEFFS[i][0] * (i % 2 == 0 ? f0 : f1)) & U32;
            offsets[i] = CS64_COEFFS[i][1];
        }
        for (int i = 0; i < evenWords; i++) {
            long word = 0L;
            if (i < rawWords) {
                int p = i * 4;
                word = (wordBytes[p] & 0xFFL) | ((wordBytes[p + 1] & 0xFFL) << 8)
                        | ((wordBytes[p + 2] & 0xFFL) << 16) | ((wordBytes[p + 3] & 0xFFL) << 24);
            }
            long term = word * (i % 2 == 0 ? keyA : keyB);
            long offset = rol16(word) * (i % 2 == 0 ? 0xEF0569FBL : 0xC31713DBL);
            if (i == 0) {
                term += CS64_ADJUST0 * f0;
                offset += CS64_ADJUST1;
            }
            terms[CS64_COEFFS.length + i] = term & U32;
            offsets[CS64_COEFFS.length + i] = offset & U32;
        }

        long swapAcc = 0, swapLast = 0, state = 0, acc = 0;
        for (int i = 0; i < totalLen; i += 2) {
            long x = terms[i];
            long y = terms[i + 1];
            long t = rol16((offsets[i] + x) & U32);
            long q = (t * 0x76F50F34L) & U32;
            swapAcc = (swapAcc + ((rol16(q) * 0xC3EFEA97L + q) & U32)) & U32;

            t = rol16((offsets[i + 1] + y) & U32);
            q = (t * 0x1881CE3CL) & U32;
            swapLast = (rol16(q) * 0x35BD1EC9L + q) & U32;
            swapAcc = (swapAcc + swapLast) & U32;

            state = (state * keyA + x) & U32;
            state = (rol16(state) * 0xCF98B111L) & U32;
            state = (rol16(state) * 0x87085B9FL) & U32;
            state = (rol16(state) * 0x12CEB96DL) & U32;
            state = (rol16(state) * 0x257E1D83L) & U32;
            acc += state;

            t = (state * keyB + y) & U32;
            t = (rol16(t) * 0xA27416F5L) & U32;
            t = (rol16(t) * 0xD38396FFL) & U32;
            state = (rol16((rol16(t) * 0x7C932B89L) & U32) * 0xBFA49F69L) & U32;
            acc = (acc + state) & U32;
        }
        return new long[]{(swapLast ^ state) & U32, (swapAcc ^ acc) & U32};
    }

    private static String toUpperHex(byte[] bytes) {
        final char[] hex = "0123456789ABCDEF".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0F];
        }
        return new String(out);
    }

    public static String escapeXml(String raw) {
        if (raw == null) return "";
        return raw.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    public static String buildSsml(String voiceName, String rate, String text) {
        String v = (voiceName == null || voiceName.trim().isEmpty()) ? "id-ID-GadisNeural" : voiceName.trim();
        String r = (rate == null || rate.trim().isEmpty()) ? "+6%" : rate.trim();
        String lang = v.length() >= 5 && v.charAt(2) == '-' ? v.substring(0, 5) : "id-ID";
        return "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='" + lang + "'>"
                + "<voice name='" + escapeXml(v) + "'>"
                + "<prosody pitch='+0Hz' rate='" + escapeXml(r) + "' volume='+0%'>"
                + escapeXml(text)
                + "</prosody></voice></speak>";
    }

    public static String cleanForSpeech(String markdown) {
        if (markdown == null) return "";
        String s = markdown
                .replaceAll("\\[\\[SARAN[^\\]]*\\]?\\]?", " ")
                .replaceAll("```[\\s\\S]*?```", " Kode sudah ditampilkan di layar. ")
                .replaceAll("`([^`]+)`", "$1")
                .replaceAll("https?://\\S+", "")
                .replaceAll("\\[([^\\]]+)]\\([^)]+\\)", "$1")
                .replaceAll("[*_#<>~|\\\\]", " ")
                .replaceAll("(?m)^\\s*[-•]+\\s+", "")
                .replaceAll("\\s+", " ")
                .trim();
        return s;
    }

    public static List<String> splitSpeechSentences(String cleanText, int maxChunkLen) {
        List<String> out = new ArrayList<>();
        if (cleanText == null || cleanText.trim().isEmpty()) return out;
        String src = cleanText.trim();
        int cap = Math.max(60, maxChunkLen);
        int pos = 0;
        while (pos < src.length()) {
            int limit = Math.min(src.length(), pos + cap);
            if (limit == src.length()) {
                String tail = src.substring(pos).trim();
                if (!tail.isEmpty()) out.add(tail);
                break;
            }
            int cut = -1;
            for (int i = pos + 20; i <= limit; i++) {
                char c = src.charAt(i - 1);
                if (c == '.' || c == '!' || c == '?' || c == '\n') {
                    cut = i;
                    if (i - pos >= 48) break;
                }
            }
            if (cut < 0) {
                for (int i = limit; i > pos + 24; i--) {
                    char c = src.charAt(i - 1);
                    if (c == ',' || c == ';' || c == ':' || c == ' ') {
                        cut = i;
                        break;
                    }
                }
            }
            if (cut <= pos) cut = limit;
            String chunk = src.substring(pos, cut).trim();
            if (!chunk.isEmpty()) out.add(chunk);
            pos = cut;
        }
        return out;
    }
}
