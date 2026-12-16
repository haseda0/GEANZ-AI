package id.geanz.assistant.device;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.Display;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * Low-RAM (~1 MB recycled GPU surface) hardware frame capturer via MediaProjection.
 * Eliminates full-res 1080p Java Bitmap copies and slow `/system/bin/screencap` process forks
 * for real-time 30-60ms Mobile Legends & FPS radar ticks.
 */
public final class MediaProjectionCapturer {

    public static final class GridCapture {
        public final int[] pixels;
        public final int width;
        public final int height;
        public final int displayW;
        public final int displayH;

        public GridCapture(int[] pixels, int width, int height, int displayW, int displayH) {
            this.pixels = pixels;
            this.width = width;
            this.height = height;
            this.displayW = displayW;
            this.displayH = displayH;
        }
    }

    private static volatile MediaProjection projection;
    private static volatile VirtualDisplay virtualDisplay;
    private static volatile ImageReader imageReader;
    private static HandlerThread handlerThread;
    private static Handler handler;
    private static final Object LOCK = new Object();

    private static int capW = 0;
    private static int capH = 0;
    private static int realW = 1080;
    private static int realH = 2400;

    private MediaProjectionCapturer() {}

    public static boolean isActive() {
        return projection != null && imageReader != null && virtualDisplay != null;
    }

    public static void start(Context ctx, int resultCode, Intent data) {
        if (ctx == null || data == null) return;
        synchronized (LOCK) {
            stop();
            try {
                MediaProjectionManager mgr = (MediaProjectionManager) ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                if (mgr == null) return;
                MediaProjection mp = mgr.getMediaProjection(resultCode, data);
                if (mp == null) return;

                DisplayManager dmSvc = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
                Display disp = dmSvc != null ? dmSvc.getDisplay(Display.DEFAULT_DISPLAY) : null;
                DisplayMetrics metrics = new DisplayMetrics();
                if (disp != null) disp.getRealMetrics(metrics);
                else metrics = ctx.getResources().getDisplayMetrics();

                realW = Math.max(480, metrics.widthPixels);
                realH = Math.max(480, metrics.heightPixels);
                int maxSide = Math.max(realW, realH);
                float scale = maxSide > 640 ? (640f / maxSide) : 1f;
                capW = Math.max(64, Math.round(realW * scale) & ~1);
                capH = Math.max(64, Math.round(realH * scale) & ~1);

                handlerThread = new HandlerThread("geanz-mp-capture");
                handlerThread.start();
                handler = new Handler(handlerThread.getLooper());

                imageReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2);
                mp.registerCallback(new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        stop();
                    }
                }, handler);

                virtualDisplay = mp.createVirtualDisplay(
                        "GEANZ-TurboVision",
                        capW,
                        capH,
                        Math.max(120, metrics.densityDpi / 2),
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        imageReader.getSurface(),
                        null,
                        handler
                );
                projection = mp;
            } catch (Throwable t) {
                stop();
            }
        }
    }

    /** Rebuilds VirtualDisplay dimensions seamlessly if game switches portrait <-> landscape. */
    public static void syncOrientationIfNeeded(Context ctx) {
        if (!isActive() || ctx == null) return;
        DisplayManager dmSvc = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        Display disp = dmSvc != null ? dmSvc.getDisplay(Display.DEFAULT_DISPLAY) : null;
        if (disp == null) return;
        DisplayMetrics m = new DisplayMetrics();
        disp.getRealMetrics(m);
        boolean dispLand = m.widthPixels > m.heightPixels;
        boolean capLand = capW > capH;
        if (m.widthPixels > 0 && m.heightPixels > 0 && dispLand != capLand) {
            synchronized (LOCK) {
                if (!isActive() || projection == null || imageReader == null || virtualDisplay == null) return;
                realW = m.widthPixels;
                realH = m.heightPixels;
                int maxSide = Math.max(realW, realH);
                float scale = maxSide > 640 ? (640f / maxSide) : 1f;
                int nextW = Math.max(64, Math.round(realW * scale) & ~1);
                int nextH = Math.max(64, Math.round(realH * scale) & ~1);
                try {
                    imageReader.close();
                    imageReader = ImageReader.newInstance(nextW, nextH, PixelFormat.RGBA_8888, 2);
                    virtualDisplay.resize(nextW, nextH, Math.max(120, m.densityDpi / 2));
                    virtualDisplay.setSurface(imageReader.getSurface());
                    capW = nextW;
                    capH = nextH;
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Captures tiny stride-sampled ARGB grid straight from GPU ImageReader with ZERO JPEG/Base64 allocation. */
    public static GridCapture captureCompactGrid(int dstW, int dstH) {
        ImageReader reader = imageReader;
        if (!isActive() || reader == null) return null;
        Image img = null;
        try {
            img = reader.acquireLatestImage();
            if (img == null) return null;
            Image.Plane[] planes = img.getPlanes();
            if (planes == null || planes.length == 0) return null;
            ByteBuffer buf = planes[0].getBuffer();
            int pixelStride = planes[0].getPixelStride();
            int rowStride = planes[0].getRowStride();
            int srcW = img.getWidth();
            int srcH = img.getHeight();
            int outW = Math.max(16, Math.min(srcW, dstW));
            int outH = Math.max(16, Math.min(srcH, dstH));
            int[] out = new int[outW * outH];
            for (int dy = 0; dy < outH; dy++) {
                int sy = (dy * srcH) / outH;
                int rowOff = sy * rowStride;
                for (int dx = 0; dx < outW; dx++) {
                    int sx = (dx * srcW) / outW;
                    int off = rowOff + sx * pixelStride;
                    int r = buf.get(off) & 0xFF;
                    int g = buf.get(off + 1) & 0xFF;
                    int b = buf.get(off + 2) & 0xFF;
                    out[dy * outW + dx] = (0xFF << 24) | (r << 16) | (g << 8) | b;
                }
            }
            return new GridCapture(out, outW, outH, realW, realH);
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (img != null) {
                try { img.close(); } catch (Throwable ignored) {}
            }
        }
    }

    /** Single-copy compact JPEG capture straight from the 640px GPU buffer. */
    public static String captureJpegBase64(int quality) {
        ImageReader reader = imageReader;
        if (!isActive() || reader == null) return "";
        Image img = null;
        Bitmap bmp = null;
        try {
            img = reader.acquireLatestImage();
            if (img == null) return "";
            Image.Plane[] planes = img.getPlanes();
            if (planes == null || planes.length == 0) return "";
            ByteBuffer buf = planes[0].getBuffer();
            int pixelStride = planes[0].getPixelStride();
            int rowStride = planes[0].getRowStride();
            int srcW = img.getWidth();
            int srcH = img.getHeight();
            int rowPadding = rowStride - pixelStride * srcW;
            int bmpW = srcW + Math.max(0, rowPadding / Math.max(1, pixelStride));
            bmp = Bitmap.createBitmap(bmpW, srcH, Bitmap.Config.ARGB_8888);
            bmp.copyPixelsFromBuffer(buf);
            Bitmap crop = bmpW > srcW ? Bitmap.createBitmap(bmp, 0, 0, srcW, srcH) : bmp;
            ByteArrayOutputStream bos = new ByteArrayOutputStream(65536);
            crop.compress(Bitmap.CompressFormat.JPEG, Math.max(45, Math.min(92, quality)), bos);
            if (crop != bmp) crop.recycle();
            return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (bmp != null) {
                try { bmp.recycle(); } catch (Throwable ignored) {}
            }
            if (img != null) {
                try { img.close(); } catch (Throwable ignored) {}
            }
        }
    }

    public static void stop() {
        synchronized (LOCK) {
            if (virtualDisplay != null) {
                try { virtualDisplay.release(); } catch (Throwable ignored) {}
                virtualDisplay = null;
            }
            if (imageReader != null) {
                try { imageReader.close(); } catch (Throwable ignored) {}
                imageReader = null;
            }
            if (projection != null) {
                try { projection.stop(); } catch (Throwable ignored) {}
                projection = null;
            }
            if (handlerThread != null) {
                try { handlerThread.quitSafely(); } catch (Throwable ignored) {}
                handlerThread = null;
                handler = null;
            }
        }
    }
}
