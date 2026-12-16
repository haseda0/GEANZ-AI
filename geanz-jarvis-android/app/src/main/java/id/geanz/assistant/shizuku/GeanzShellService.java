package id.geanz.assistant.shizuku;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.input.InputManager;
import android.os.Binder;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;

import androidx.annotation.Keep;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import id.geanz.assistant.core.ShellCommandPolicy;

/**
 * Shizuku UserService running with privileged shell/root UID (RikkaApps/Shizuku-API).
 */
public class GeanzShellService extends IGeanzShellService.Stub {

    private final Context shellContext;
    private final Object touchInjectLock = new Object();
    private final AtomicLong touchEpoch = new AtomicLong(0L);
    private final AtomicInteger allowedAppUid = new AtomicInteger(-1);
    private volatile Object cachedInputManager;
    private volatile Method cachedInjectMethod;
    private volatile Method cachedSetDisplayMethod;
    private volatile int activeTouchDeviceId = 0;
    private volatile int activeInjectMode = 1;

    private void verifyAuthorizedCaller() {
        int callerUid = Binder.getCallingUid();
        int myUid = android.os.Process.myUid();
        if (callerUid == myUid || callerUid == android.os.Process.ROOT_UID || callerUid == android.os.Process.SHELL_UID) {
            return;
        }
        int appUid = resolveAllowedAppUid();
        if (appUid > 0 && callerUid == appUid) {
            return;
        }
        throw new SecurityException("Unauthorized Binder caller UID: " + callerUid);
    }

    private int resolveAllowedAppUid() {
        int cached = allowedAppUid.get();
        if (cached > 0) return cached;
        Context ctx = shellContext;
        if (ctx != null) {
            try {
                int uid = ctx.getPackageManager().getPackageUid("id.geanz.assistant", 0);
                if (uid > 0) {
                    allowedAppUid.set(uid);
                    return uid;
                }
            } catch (Throwable ignored) {
            }
            try {
                int uid = ctx.getApplicationInfo().uid;
                if (uid > 0) {
                    allowedAppUid.set(uid);
                    return uid;
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) {
                int uid = ((Context) app).getPackageManager().getPackageUid("id.geanz.assistant", 0);
                if (uid > 0) {
                    allowedAppUid.set(uid);
                    return uid;
                }
            }
        } catch (Throwable ignored) {
        }
        android.util.Log.w("GeanzShell", "resolveAllowedAppUid failed: shellContext=" + shellContext);
        return -1;
    }

    @Keep
    public GeanzShellService() {
        this.shellContext = null;
    }

    @Keep
    public GeanzShellService(Context context) {
        this.shellContext = context;
    }

    @Override
    public void destroy() {
        System.exit(0);
    }

    @Override
    public String exec(String command) {
        return execWithTimeout(command, 8);
    }

    @Override
    public String execWithTimeout(String command, int timeoutSeconds) {
        verifyAuthorizedCaller();
        if (command == null || command.trim().isEmpty()) {
            return "ERR: Perintah kosong.";
        }
        List<List<String>> steps;
        try {
            steps = ShellCommandPolicy.tokenizeAllowedSteps(command);
        } catch (IllegalArgumentException ex) {
            return "ERR: " + ex.getMessage();
        }
        int timeout = Math.max(2, Math.min(25, timeoutSeconds));
        long deadlineMs = SystemClock.uptimeMillis() + timeout * 1000L;
        StringBuilder mergedOut = new StringBuilder();
        int lastExit = 0;

        for (List<String> step : steps) {
            long remMs = Math.max(1000L, deadlineMs - SystemClock.uptimeMillis());
            List<String> argv = new ArrayList<>(step);
            String bin = argv.get(0);
            File sysBin = new File("/system/bin", bin);
            if (sysBin.exists()) {
                argv.set(0, sysBin.getAbsolutePath());
            } else {
                File xBin = new File("/system/xbin", bin);
                if (xBin.exists()) {
                    argv.set(0, xBin.getAbsolutePath());
                }
            }
            Process proc = null;
            try {
                ProcessBuilder pb = new ProcessBuilder(argv);
                pb.redirectErrorStream(true);
                proc = pb.start();
                final Process fProc = proc;
                final ByteArrayOutputStream bos = new ByteArrayOutputStream();
                Thread reader = new Thread(() -> {
                    byte[] buf = new byte[4096];
                    try (InputStream is = fProc.getInputStream()) {
                        int n;
                        int total = 0;
                        while ((n = is.read(buf)) != -1) {
                            if (total < 131072) {
                                int take = Math.min(n, 131072 - total);
                                bos.write(buf, 0, take);
                                total += take;
                            }
                        }
                    } catch (Exception ignored) {}
                }, "shizuku-exec-read");
                reader.start();
                boolean finished = proc.waitFor(remMs, TimeUnit.MILLISECONDS);
                if (!finished) {
                    proc.destroyForcibly();
                    reader.join(400);
                    return "TIMEOUT (" + timeout + "s)\n" + new String(bos.toByteArray(), StandardCharsets.UTF_8).trim();
                }
                reader.join(800);
                int code = proc.exitValue();
                if (code != 0) {
                    lastExit = code;
                }
                String out = new String(bos.toByteArray(), StandardCharsets.UTF_8).trim();
                if (!out.isEmpty()) {
                    if (mergedOut.length() > 0) mergedOut.append('\n');
                    mergedOut.append(out);
                }
            } catch (Exception e) {
                return "ERR: " + e.getMessage();
            } finally {
                if (proc != null) {
                    try { proc.destroyForcibly(); } catch (Exception ignored) {}
                }
            }
        }
        return "EXIT=" + lastExit + "\n" + mergedOut.toString().trim();
    }

    @Override
    public byte[] captureScreenPng() {
        verifyAuthorizedCaller();
        // Fast path: raw RGBA screencap (~320ms on device vs ~6900ms with `-p` PNG compression)
        byte[] fastRaw = captureViaExec("/system/bin/screencap", 16 * 1024 * 1024);
        byte[] encoded = encodeRawScreencapToCompactJpeg(fastRaw, 1280, 74);
        if (encoded.length > 0) {
            return encoded;
        }
        // Fallback: standard PNG capture
        byte[] rawPng = captureViaExec("/system/bin/screencap", "-p", 8 * 1024 * 1024);
        if (rawPng.length <= 750_000) return rawPng;
        Bitmap bmp = BitmapFactory.decodeByteArray(rawPng, 0, rawPng.length);
        if (bmp == null) return new byte[0];
        ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, 76, jpeg);
        bmp.recycle();
        return jpeg.toByteArray();
    }

    private byte[] captureViaExec(String binPath, int maxBytes) {
        return captureViaExecInternal(new String[]{binPath}, maxBytes);
    }

    private byte[] captureViaExec(String binPath, String arg1, int maxBytes) {
        return captureViaExecInternal(new String[]{binPath, arg1}, maxBytes);
    }

    private byte[] captureViaExecInternal(String[] argv, int maxBytes) {
        Process proc = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(argv);
            proc = pb.start();
            final Process fProc = proc;
            final ByteArrayOutputStream bos = new ByteArrayOutputStream(maxBytes > 1_000_000 ? 1_048_576 : 65_536);
            Thread reader = new Thread(() -> {
                byte[] buf = new byte[65536];
                try (InputStream is = fProc.getInputStream()) {
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        bos.write(buf, 0, n);
                        if (bos.size() > maxBytes) break;
                    }
                } catch (Exception ignored) {}
            }, "shizuku-cap-read");
            reader.start();
            boolean finished = proc.waitFor(5, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                reader.join(300);
                return new byte[0];
            }
            reader.join(600);
            if (proc.exitValue() != 0) return new byte[0];
            return bos.toByteArray();
        } catch (Exception e) {
            return new byte[0];
        } finally {
            if (proc != null) {
                try { proc.destroyForcibly(); } catch (Exception ignored) {}
            }
        }
    }

    private static byte[] encodeRawScreencapToCompactJpeg(byte[] raw, int maxDim, int quality) {
        if (raw == null || raw.length < 1024) return new byte[0];
        Bitmap bmp = null;
        try {
            ByteBuffer hdr = ByteBuffer.wrap(raw, 0, 16).order(ByteOrder.LITTLE_ENDIAN);
            int w = hdr.getInt();
            int h = hdr.getInt();
            int fmt = hdr.getInt();
            if (w <= 0 || h <= 0 || w > 8192 || h > 8192 || fmt != 1) {
                return new byte[0];
            }
            long expectedPixels = (long) w * (long) h * 4L;
            if (expectedPixels > 64_000_000L) return new byte[0];
            int pixelBytes = (int) expectedPixels;
            int headerLen = -1;
            if (raw.length == pixelBytes + 16) headerLen = 16;
            else if (raw.length == pixelBytes + 12) headerLen = 12;
            else if (raw.length > pixelBytes + 16 && raw.length < pixelBytes + 128) headerLen = 16;
            if (headerLen < 0) return new byte[0];

            // Stride-sample directly into compact RGB_565 target size (~1 MB vs ~14 MB full-res ARGB copy)
            float ratio = (w > maxDim || h > maxDim)
                    ? Math.min((float) maxDim / w, (float) maxDim / h)
                    : 1.0f;
            int dstW = Math.max(1, Math.round(w * ratio));
            int dstH = Math.max(1, Math.round(h * ratio));
            int[] sampled = new int[dstW * dstH];
            for (int dy = 0; dy < dstH; dy++) {
                int sy = Math.min(h - 1, (dy * h) / dstH);
                int rowOff = headerLen + sy * w * 4;
                int dstRow = dy * dstW;
                for (int dx = 0; dx < dstW; dx++) {
                    int sx = Math.min(w - 1, (dx * w) / dstW);
                    int off = rowOff + sx * 4;
                    int r = raw[off] & 0xFF;
                    int g = raw[off + 1] & 0xFF;
                    int b = raw[off + 2] & 0xFF;
                    sampled[dstRow + dx] = (0xFF << 24) | (r << 16) | (g << 8) | b;
                }
            }
            bmp = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.RGB_565);
            bmp.setPixels(sampled, 0, dstW, 0, 0, dstW, dstH);
            ByteArrayOutputStream jpeg = new ByteArrayOutputStream(65536);
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, jpeg);
            return jpeg.toByteArray();
        } catch (Throwable t) {
            return new byte[0];
        } finally {
            if (bmp != null) {
                try { bmp.recycle(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * Injects hardware SOURCE_TOUCHSCREEN MotionEvents using shell UID (INJECT_EVENTS).
     * bMode: 0=single A (delayBMs=holdMs after glide), 1=dual simultaneous (A=joystick glide+hold, B=swipe/hold),
     * 2=dual combat hold fire (A=joystick, B=continuous fire/micro-track), 3=dual combat burst fire,
     * 4=single A curved aim swipe (delayBMs=arcOffsetPx).
     */
    @Override
    public boolean injectDualTouch(
            int x1a, int y1a, int x2a, int y2a, int durMs,
            int x1b, int y1b, int x2b, int y2b, int bMode, int delayBMs
    ) {
        verifyAuthorizedCaller();
        if (x1a < 0 || y1a < 0) return false;
        final long myEpoch = touchEpoch.incrementAndGet();
        final int totalDur = Math.max(40, Math.min(2000, durMs));
        final boolean hasB = (bMode == 1 || bMode == 2 || bMode == 3) && x1b >= 0 && y1b >= 0;
        final int delayB = Math.max(0, Math.min(totalDur - 24, delayBMs));
        final int frameMs = 16;

        synchronized (touchInjectLock) {
            if (!ensureInputInjector()) return false;
            MotionEvent.PointerProperties[] oneProp = new MotionEvent.PointerProperties[]{makeFingerProp(0)};
            MotionEvent.PointerProperties[] twoProps = new MotionEvent.PointerProperties[]{makeFingerProp(0), makeFingerProp(1)};
            MotionEvent.PointerCoords[] oneCoord = new MotionEvent.PointerCoords[]{makeFingerCoord(x1a, y1a)};
            MotionEvent.PointerCoords[] twoCoords = new MotionEvent.PointerCoords[]{
                    makeFingerCoord(x1a, y1a), makeFingerCoord(x1b, y1b)
            };

            long downTime = SystemClock.uptimeMillis();
            long lastEventTime = downTime;
            boolean downSent = false;
            boolean bActive = false;
            float curAx = x1a;
            float curAy = y1a;
            float curBx = x1b;
            float curBy = y1b;
            try {
                if (!emitMotion(downTime, downTime, MotionEvent.ACTION_DOWN, 1, oneProp, oneCoord,
                        activeTouchDeviceId, activeInjectMode)) {
                    resetInjectedPointers();
                    downTime = SystemClock.uptimeMillis();
                    lastEventTime = downTime;
                    boolean recovered = emitMotion(downTime, downTime, MotionEvent.ACTION_DOWN, 1,
                            oneProp, oneCoord, activeTouchDeviceId, activeInjectMode);
                    if (!recovered) {
                        int[][] fallbacks = {{-1, 1}, {-1, 0}, {0, 0}};
                        for (int[] cand : fallbacks) {
                            downTime = SystemClock.uptimeMillis();
                            lastEventTime = downTime;
                            if (emitMotion(downTime, downTime, MotionEvent.ACTION_DOWN, 1,
                                    oneProp, oneCoord, cand[0], cand[1])) {
                                activeTouchDeviceId = cand[0];
                                activeInjectMode = cand[1];
                                recovered = true;
                                break;
                            }
                        }
                    }
                    if (!recovered) {
                        android.util.Log.w("GeanzShell", "injectDualTouch ACTION_DOWN rejected on all modes");
                        return false;
                    }
                }
                downSent = true;

                // Single curved/linear swipe or joystick hold without Finger B
                final int aGlideMs = (bMode == 4)
                        ? totalDur
                        : (bMode == 0
                        ? (delayB > 0 ? Math.max(55, totalDur - delayB) : totalDur)
                        : Math.min(95, Math.max(48, totalDur / 4)));

                long elapsed = 0;
                while (elapsed < totalDur) {
                    if (touchEpoch.get() != myEpoch) break;
                    SystemClock.sleep(frameMs);
                    long now = Math.max(lastEventTime + 1L, SystemClock.uptimeMillis());
                    elapsed = now - downTime;
                    if (elapsed > totalDur) elapsed = totalDur;

                    float ta = aGlideMs <= 0 ? 1.0f : Math.min(1.0f, elapsed / (float) aGlideMs);
                    float easedA = 1.0f - (1.0f - ta) * (1.0f - ta);
                    curAx = x1a + (x2a - x1a) * easedA;
                    curAy = y1a + (y2a - y1a) * easedA;
                    if (bMode == 4 && delayBMs != 0) {
                        float arc = (float) Math.sin(Math.PI * Math.min(1.0f, elapsed / (float) totalDur));
                        curAy += delayBMs * arc;
                    }

                    if (hasB && elapsed >= delayB) {
                        boolean wantDownB = true;
                        if (bMode == 3) {
                            long bElapsed = elapsed - delayB;
                            long cycle = bElapsed % 240L;
                            wantDownB = cycle < 170L;
                        }
                        int bWindow = Math.max(32, totalDur - delayB);
                        float tb = Math.min(1.0f, (elapsed - delayB) / (float) bWindow);
                        curBx = x1b + (x2b - x1b) * tb;
                        curBy = y1b + (y2b - y1b) * tb;

                        if (wantDownB && !bActive) {
                            twoCoords[0].x = curAx;
                            twoCoords[0].y = curAy;
                            twoCoords[1].x = curBx;
                            twoCoords[1].y = curBy;
                            if (emitMotion(downTime, now,
                                    MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                                    2, twoProps, twoCoords)) {
                                bActive = true;
                                lastEventTime = now;
                            }
                        } else if (!wantDownB && bActive) {
                            twoCoords[0].x = curAx;
                            twoCoords[0].y = curAy;
                            twoCoords[1].x = curBx;
                            twoCoords[1].y = curBy;
                            if (emitMotion(downTime, now,
                                    MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                                    2, twoProps, twoCoords)) {
                                bActive = false;
                                lastEventTime = now;
                            }
                        } else if (bActive) {
                            twoCoords[0].x = curAx;
                            twoCoords[0].y = curAy;
                            twoCoords[1].x = curBx;
                            twoCoords[1].y = curBy;
                            emitMotion(downTime, now, MotionEvent.ACTION_MOVE, 2, twoProps, twoCoords);
                            lastEventTime = now;
                        } else {
                            oneCoord[0].x = curAx;
                            oneCoord[0].y = curAy;
                            emitMotion(downTime, now, MotionEvent.ACTION_MOVE, 1, oneProp, oneCoord);
                            lastEventTime = now;
                        }
                    } else {
                        oneCoord[0].x = curAx;
                        oneCoord[0].y = curAy;
                        emitMotion(downTime, now, MotionEvent.ACTION_MOVE, 1, oneProp, oneCoord);
                        lastEventTime = now;
                    }
                }
                return true;
            } catch (Throwable t) {
                return false;
            } finally {
                if (downSent) {
                    long upNow = Math.max(lastEventTime + 1L, SystemClock.uptimeMillis());
                    if (bActive) {
                        twoCoords[0].x = curAx;
                        twoCoords[0].y = curAy;
                        twoCoords[1].x = curBx;
                        twoCoords[1].y = curBy;
                        emitMotion(downTime, upNow,
                                MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                                2, twoProps, twoCoords);
                        upNow = Math.max(upNow + 2L, SystemClock.uptimeMillis());
                    }
                    oneCoord[0].x = curAx;
                    oneCoord[0].y = curAy;
                    emitMotion(downTime, upNow, MotionEvent.ACTION_UP, 1, oneProp, oneCoord);
                }
            }
        }
    }

    private boolean ensureInputInjector() {
        if (cachedInputManager != null && cachedInjectMethod != null) return true;
        try {
            Object im = null;
            if (shellContext != null) {
                im = shellContext.getSystemService(Context.INPUT_SERVICE);
            }
            if (im == null) {
                try {
                    Class<?> globalCls = Class.forName("android.hardware.input.InputManagerGlobal");
                    im = globalCls.getMethod("getInstance").invoke(null);
                } catch (Throwable ignored) {
                }
            }
            if (im == null) {
                im = InputManager.class.getMethod("getInstance").invoke(null);
            }
            if (im == null) return false;
            Method inject = im.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
            Method setDisp = null;
            try {
                setDisp = InputEvent.class.getMethod("setDisplayId", int.class);
            } catch (Throwable ignored) {
            }
            cachedInputManager = im;
            cachedInjectMethod = inject;
            cachedSetDisplayMethod = setDisp;
            return true;
        } catch (Throwable t) {
            android.util.Log.w("GeanzShell", "ensureInputInjector failed: " + t.getMessage());
            return false;
        }
    }

    private boolean emitMotion(
            long downTime, long eventTime, int action, int count,
            MotionEvent.PointerProperties[] props, MotionEvent.PointerCoords[] coords
    ) {
        return emitMotion(downTime, eventTime, action, count, props, coords, activeTouchDeviceId, 0);
    }

    private boolean emitMotion(
            long downTime, long eventTime, int action, int count,
            MotionEvent.PointerProperties[] props, MotionEvent.PointerCoords[] coords,
            int deviceId, int injectMode
    ) {
        MotionEvent ev = null;
        try {
            ev = MotionEvent.obtain(
                    downTime, eventTime, action, count, props, coords,
                    0, 0, 1.0f, 1.0f, deviceId, 0,
                    InputDevice.SOURCE_TOUCHSCREEN, 0
            );
            if (cachedSetDisplayMethod != null) {
                try {
                    cachedSetDisplayMethod.invoke(ev, 0);
                } catch (Throwable ignored) {
                }
            }
            Object ok = cachedInjectMethod.invoke(cachedInputManager, ev, injectMode);
            return ok instanceof Boolean && (Boolean) ok;
        } catch (Throwable t) {
            android.util.Log.w("GeanzShell", "emitMotion err(" + deviceId + "," + injectMode + "): " + t.getMessage());
            return false;
        } finally {
            if (ev != null) ev.recycle();
        }
    }

    /** Clears stranded virtual pointers ({0}, {1}, or {0,1} on DeviceId(-1)/0) from InputDispatcher. */
    private void resetInjectedPointers() {
        MotionEvent.PointerProperties[] twoProps = new MotionEvent.PointerProperties[]{makeFingerProp(0), makeFingerProp(1)};
        MotionEvent.PointerProperties[] oneProp0 = new MotionEvent.PointerProperties[]{makeFingerProp(0)};
        MotionEvent.PointerProperties[] oneProp1 = new MotionEvent.PointerProperties[]{makeFingerProp(1)};
        MotionEvent.PointerCoords[] twoCoords = new MotionEvent.PointerCoords[]{makeFingerCoord(10, 10), makeFingerCoord(20, 20)};
        MotionEvent.PointerCoords[] oneCoord = new MotionEvent.PointerCoords[]{makeFingerCoord(10, 10)};
        for (int devId : new int[]{-1, 0}) {
            long t = SystemClock.uptimeMillis();
            emitMotion(t, t,
                    MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    2, twoProps, twoCoords, devId, 1);
            emitMotion(t, t + 1L, MotionEvent.ACTION_UP, 1, oneProp0, oneCoord, devId, 1);
            emitMotion(t, t + 2L, MotionEvent.ACTION_UP, 1, oneProp1, oneCoord, devId, 1);
            emitMotion(t, t + 3L, MotionEvent.ACTION_CANCEL, 2, twoProps, twoCoords, devId, 1);
        }
    }

    private static MotionEvent.PointerProperties makeFingerProp(int id) {
        MotionEvent.PointerProperties p = new MotionEvent.PointerProperties();
        p.id = id;
        p.toolType = MotionEvent.TOOL_TYPE_FINGER;
        return p;
    }

    private static MotionEvent.PointerCoords makeFingerCoord(float x, float y) {
        MotionEvent.PointerCoords c = new MotionEvent.PointerCoords();
        c.x = x;
        c.y = y;
        c.pressure = 1.0f;
        c.size = 0.08f;
        c.touchMajor = 48.0f;
        c.touchMinor = 48.0f;
        return c;
    }
}
