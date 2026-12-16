package id.geanz.assistant.core;

/**
 * Optional JNI bridge to Rust `libgeanz_jni.so`.
 * Fails safely when running on pure-JVM unit tests where native `.so` libraries are absent,
 * allowing seamless fallback to pure-Java implementations.
 */
public final class NativeBridge {

    private static final boolean AVAILABLE;

    static {
        boolean loaded = false;
        try {
            System.loadLibrary("geanz_jni");
            loaded = true;
        } catch (UnsatisfiedLinkError | SecurityException ignored) {
            loaded = false;
        }
        AVAILABLE = loaded;
    }

    private NativeBridge() {}

    /** True when native `libgeanz_jni.so` is loaded in this process. */
    public static boolean isAvailable() {
        return AVAILABLE;
    }

    public static boolean isAllowedAndroidShell(String command) {
        if (!AVAILABLE || command == null) {
            return ShellCommandPolicy.isAllowedPureJava(command);
        }
        return nativeIsAllowedAndroidShell(command);
    }

    public static boolean isAllowedPublicHttpsUrl(String rawUrl) {
        if (!AVAILABLE || rawUrl == null) {
            return LlmProtocol.isAllowedPublicHttpsUrlPureJava(rawUrl);
        }
        return nativeIsAllowedPublicHttpsUrl(rawUrl);
    }

    public static String redactSensitiveText(String input) {
        if (!AVAILABLE || input == null) return input;
        String res = nativeRedactSensitiveText(input);
        return res != null ? res : input;
    }

    public static String[] extractCompactUiTree(String xml, int maxChars) {
        if (!AVAILABLE || xml == null) return null;
        String payload = nativeExtractCompactUiTree(xml, maxChars);
        if (payload == null) return null;
        int nl = payload.indexOf('\n');
        if (nl < 0) return new String[]{payload, ""};
        return new String[]{payload.substring(0, nl), payload.substring(nl + 1)};
    }

    public static int[] bezierSwipePoints(float x1, float y1, float x2, float y2, int steps, float curveBias) {
        if (!AVAILABLE) return null;
        return nativeBezierSwipePoints(x1, y1, x2, y2, steps, curveBias);
    }

    public static int[] analyzeArgbGrid(int[] pixels, int width, int height) {
        if (!AVAILABLE || pixels == null || width <= 4 || height <= 4) return null;
        return nativeAnalyzeArgbGrid(pixels, width, height);
    }

    public static int computeGridDiffPct(int[] prev, int[] curr) {
        if (!AVAILABLE || prev == null || curr == null || prev.length == 0 || prev.length != curr.length) {
            return -2;
        }
        return nativeComputeGridDiffPct(prev, curr);
    }

    public static int[] analyzeMobaFrame(int[] pixels, int width, int height) {
        if (!AVAILABLE || pixels == null || width < 16 || height < 16) return null;
        return nativeAnalyzeMobaFrame(pixels, width, height);
    }

    public static int[] downsampleRgbaToArgb(byte[] rgba, int srcW, int srcH, int dstW, int dstH) {
        if (!AVAILABLE || rgba == null || srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return null;
        return nativeDownsampleRgbaToArgb(rgba, srcW, srcH, dstW, dstH);
    }

    public static long computeDHash(int[] pixels, int width, int height) {
        if (!AVAILABLE || pixels == null || width < 9 || height < 8) return 0L;
        return nativeComputeDHash(pixels, width, height);
    }

    public static int dHashDiffPct(long a, long b) {
        if (!AVAILABLE) return -2;
        return nativeDHashDiffPct(a, b);
    }

    public static String extractUserFactsRaw(String text) {
        if (!AVAILABLE || text == null || text.trim().isEmpty()) return null;
        return nativeExtractUserFacts(text);
    }

    public static native boolean nativeIsAllowedAndroidShell(String command);

    public static native boolean nativeIsAllowedPublicHttpsUrl(String rawUrl);

    public static native String nativeRedactSensitiveText(String input);

    public static native String nativeExtractCompactUiTree(String xml, int maxChars);

    public static native int[] nativeBezierSwipePoints(float x1, float y1, float x2, float y2, int steps, float curveBias);

    public static native int[] nativeAnalyzeArgbGrid(int[] pixels, int width, int height);

    public static native int nativeComputeGridDiffPct(int[] prev, int curr[]);

    public static native int[] nativeAnalyzeMobaFrame(int[] pixels, int width, int height);

    public static native int[] nativeDownsampleRgbaToArgb(byte[] rgba, int srcW, int srcH, int dstW, int dstH);

    public static native long nativeComputeDHash(int[] pixels, int width, int height);

    public static native int nativeDHashDiffPct(long a, long b);

    public static native String nativeExtractUserFacts(String text);
}
