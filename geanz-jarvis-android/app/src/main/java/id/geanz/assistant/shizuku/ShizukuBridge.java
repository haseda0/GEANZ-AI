package id.geanz.assistant.shizuku;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import id.geanz.assistant.BuildConfig;
import rikka.shizuku.Shizuku;

/**
 * Safe controller for RikkaApps/Shizuku-API 13.1.5 UserService binding and privileged actions.
 */
public final class ShizukuBridge {

    public interface StatusListener {
        void onStatusChanged();
    }

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile IGeanzShellService shellService;
    private volatile boolean binderAlive = false;
    private volatile boolean forceRebindNext = false;
    private volatile StatusListener statusListener;
    private volatile CountDownLatch connectLatch;

    private final Shizuku.UserServiceArgs userServiceArgs;

    private final Shizuku.OnBinderReceivedListener binderReceivedListener = () -> {
        binderAlive = true;
        if (hasPermission()) {
            ensureConnectedAsync();
        }
        notifyListener();
    };

    private final Shizuku.OnBinderDeadListener binderDeadListener = () -> {
        binderAlive = false;
        shellService = null;
        notifyListener();
    };

    private final Shizuku.OnRequestPermissionResultListener permListener = (requestCode, grantResult) -> {
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            ensureConnectedAsync();
        }
        notifyListener();
    };

    private final ServiceConnection serviceConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            if (binder != null && binder.pingBinder()) {
                shellService = IGeanzShellService.Stub.asInterface(binder);
            }
            if (connectLatch != null) connectLatch.countDown();
            notifyListener();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            shellService = null;
            notifyListener();
        }
    };

    public ShizukuBridge(Context context) {
        this.appContext = context.getApplicationContext();
        this.userServiceArgs = new Shizuku.UserServiceArgs(new ComponentName(appContext, GeanzShellService.class))
                .daemon(true)
                .processNameSuffix("shizuku_shell")
                .debuggable(BuildConfig.DEBUG)
                .version(BuildConfig.VERSION_CODE);
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener, mainHandler);
            Shizuku.addBinderDeadListener(binderDeadListener, mainHandler);
            Shizuku.addRequestPermissionResultListener(permListener, mainHandler);
            binderAlive = Shizuku.pingBinder();
        } catch (Throwable ignored) {
        }
    }

    public void setStatusListener(StatusListener listener) {
        this.statusListener = listener;
    }

    private void notifyListener() {
        StatusListener l = statusListener;
        if (l != null) mainHandler.post(l::onStatusChanged);
    }

    public boolean isShizukuInstalled() {
        try {
            appContext.getPackageManager().getPackageInfo("moe.shizuku.privileged.api", 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean isBinderAlive() {
        try {
            binderAlive = Shizuku.pingBinder();
        } catch (Throwable ignored) {
            binderAlive = false;
        }
        return binderAlive;
    }

    public boolean hasPermission() {
        if (!isBinderAlive()) return false;
        try {
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable e) {
            return false;
        }
    }

    public boolean requestPermission() {
        if (!isBinderAlive()) return false;
        try {
            if (hasPermission()) {
                ensureConnectedAsync();
                return true;
            }
            if (!Shizuku.shouldShowRequestPermissionRationale()) {
                Shizuku.requestPermission(4096);
                return true;
            }
            Shizuku.requestPermission(4096);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    public String getStatusCode() {
        if (!isShizukuInstalled()) return "not_installed";
        if (!isBinderAlive()) return "stopped";
        if (!hasPermission()) return "need_permission";
        IGeanzShellService cur = shellService;
        return (cur != null && cur.asBinder().pingBinder()) ? "ready" : "authorized";
    }

    public String getStatusLabel() {
        switch (getStatusCode()) {
            case "ready": return "Shizuku Aktif (Penuh)";
            case "authorized": return "Shizuku Siap";
            case "need_permission": return "Perlu Izin Shizuku";
            case "stopped": return "Shizuku Belum Berjalan";
            default: return "Shizuku Tidak Terpasang";
        }
    }

    public void ensureConnectedAsync() {
        if (!hasPermission()) return;
        IGeanzShellService cur = shellService;
        if (cur != null && cur.asBinder().pingBinder()) return;
        mainHandler.post(() -> bindServiceInternal(forceRebindNext, null));
    }

    private void bindServiceInternal(boolean evictStale, CountDownLatch latch) {
        if (evictStale) {
            forceRebindNext = false;
            try {
                Shizuku.unbindUserService(userServiceArgs, serviceConn, true);
            } catch (Throwable ignored) {
            }
            mainHandler.postDelayed(() -> {
                try {
                    Shizuku.bindUserService(userServiceArgs, serviceConn);
                } catch (Throwable ignored) {
                    if (latch != null) latch.countDown();
                }
            }, 120L);
            return;
        }
        try {
            Shizuku.bindUserService(userServiceArgs, serviceConn);
        } catch (Throwable ignored) {
            if (latch != null) latch.countDown();
        }
    }

    private final Object bindLock = new Object();

    private IGeanzShellService awaitService() {
        IGeanzShellService cur = shellService;
        if (cur != null && cur.asBinder().pingBinder()) return cur;
        if (!hasPermission()) return null;
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            ensureConnectedAsync();
            return shellService;
        }
        CountDownLatch latch;
        boolean evict = false;
        boolean shouldTriggerBind = false;
        synchronized (bindLock) {
            cur = shellService;
            if (cur != null && cur.asBinder().pingBinder()) return cur;
            CountDownLatch existing = connectLatch;
            if (existing != null && existing.getCount() > 0) {
                latch = existing;
            } else {
                latch = new CountDownLatch(1);
                connectLatch = latch;
                evict = forceRebindNext;
                shouldTriggerBind = true;
            }
        }
        if (shouldTriggerBind) {
            final boolean fEvict = evict;
            mainHandler.post(() -> bindServiceInternal(fEvict, latch));
        }
        try {
            latch.await(4, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        synchronized (bindLock) {
            if (connectLatch == latch) {
                connectLatch = null;
            }
        }
        cur = shellService;
        if (cur == null || !cur.asBinder().pingBinder()) {
            shellService = null;
            forceRebindNext = true;
            return null;
        }
        return cur;
    }

    /** Actionable guidance when daemon+permission are ready but UserService binder timed out (common on ColorOS/Realme). */
    public String getUserServiceBlockedHint() {
        if (!isShizukuInstalled()) return "Aplikasi Shizuku belum terpasang.";
        if (!isBinderAlive()) return "Layanan Shizuku belum berjalan. Buka Shizuku lalu ketuk Mulai.";
        if (!hasPermission()) return "Izin Shizuku belum disetujui untuk GEANZ.";
        return "UserService Shizuku gagal terhubung (jika memakai Realme/OPPO/ColorOS, aktifkan Opsi Developer -> 'Nonaktifkan pemantauan izin' lalu mulai ulang Shizuku).";
    }

    /** Actively binds (evicting stale UserService records if needed) and verifies live UID 2000 IPC execution. */
    public ShellResult verifyAndWarmConnection() {
        if (!isShizukuInstalled()) {
            return new ShellResult(false, -1, "Aplikasi Shizuku belum terpasang.");
        }
        if (!isBinderAlive()) {
            return new ShellResult(false, -1, "Layanan Shizuku belum berjalan. Buka Shizuku lalu ketuk Mulai.");
        }
        if (!hasPermission()) {
            requestPermission();
            return new ShellResult(false, -1, "Menunggu persetujuan izin Shizuku pada popup.");
        }
        ShellResult probe = exec("getprop ro.product.model", 4);
        if (!probe.ok) {
            forceRebindNext = true;
            shellService = null;
            probe = exec("getprop ro.product.model", 4);
        }
        if (probe.ok) {
            notifyListener();
            return new ShellResult(true, 0, "Shizuku & UserService AKTIF PENUH (" + probe.output.trim() + ", UID 2000).");
        }
        return probe;
    }

    public ShellResult exec(String command, int timeoutSec) {
        if (!isShizukuInstalled()) {
            return new ShellResult(false, -1, "Aplikasi Shizuku belum terpasang.");
        }
        if (!isBinderAlive()) {
            return new ShellResult(false, -1, "Layanan Shizuku belum berjalan. Buka aplikasi Shizuku lalu ketuk Mulai.");
        }
        if (!hasPermission()) {
            requestPermission();
            return new ShellResult(false, -1, "Menunggu persetujuan izin Shizuku. Tekan Izinkan pada popup lalu ulangi perintah.");
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            IGeanzShellService svc = awaitService();
            if (svc == null) {
                forceRebindNext = true;
                if (attempt == 0 && isBinderAlive()) continue;
                return new ShellResult(false, -1, getUserServiceBlockedHint());
            }
            try {
                String raw = svc.execWithTimeout(command, timeoutSec);
                if (raw != null && raw.startsWith("EXIT=")) {
                    int nl = raw.indexOf('\n');
                    String head = nl > 0 ? raw.substring(5, nl).trim() : raw.substring(5).trim();
                    String body = nl > 0 ? raw.substring(nl + 1).trim() : "";
                    int code = Integer.parseInt(head);
                    return new ShellResult(code == 0, code, body);
                }
                return new ShellResult(false, -1, raw == null ? "Tanpa respons" : raw);
            } catch (Throwable e) {
                shellService = null;
                forceRebindNext = true;
                if (attempt == 0 && isBinderAlive()) {
                    continue;
                }
                return new ShellResult(false, -1, "Shizuku IPC error: " + e.getMessage());
            }
        }
        return new ShellResult(false, -1, "Shizuku IPC error.");
    }

    public ShellResult grantLiveControlViaShizuku(boolean enableAccessibility) {
        if (!isShizukuInstalled()) {
            return new ShellResult(false, -1, "Shizuku belum terpasang.");
        }
        if (!isBinderAlive()) {
            return new ShellResult(false, -1, "Layanan Shizuku belum berjalan.");
        }
        if (!hasPermission()) {
            requestPermission();
            return new ShellResult(false, -1, "Izin Shizuku perlu disetujui.");
        }
        String pkg = appContext.getPackageName();
        exec("cmd appops set " + pkg + " SYSTEM_ALERT_WINDOW allow", 5);
        exec("cmd appops set " + pkg + " ACCESS_RESTRICTED_SETTINGS allow", 5);
        exec("pm grant " + pkg + " android.permission.POST_NOTIFICATIONS", 5);
        if (enableAccessibility) {
            String comp = pkg + "/id.geanz.assistant.device.GeanzAccessibilityService";
            ShellResult curRes = exec("settings get secure enabled_accessibility_services", 5);
            String cur = curRes.ok && curRes.output != null ? curRes.output.trim() : "";
            String next;
            if (cur.isEmpty() || "null".equalsIgnoreCase(cur)) {
                next = comp;
            } else if ((":" + cur + ":").contains(":" + comp + ":")) {
                next = cur;
            } else {
                next = cur + ":" + comp;
            }
            exec("settings put secure enabled_accessibility_services \"" + next + "\"", 5);
            exec("settings put secure accessibility_enabled 1", 5);
        }
        return exec("cmd appops set " + pkg + " SYSTEM_ALERT_WINDOW allow", 5);
    }

    public byte[] captureScreenPng() {
        if (!hasPermission()) return new byte[0];
        for (int attempt = 0; attempt < 2; attempt++) {
            IGeanzShellService svc = awaitService();
            if (svc == null) return new byte[0];
            try {
                byte[] data = svc.captureScreenPng();
                return data == null ? new byte[0] : data;
            } catch (Throwable e) {
                shellService = null;
                if (attempt > 0 || !isBinderAlive()) return new byte[0];
            }
        }
        return new byte[0];
    }

    public boolean injectDualTouch(
            int x1a, int y1a, int x2a, int y2a, int durMs,
            int x1b, int y1b, int x2b, int y2b, int bMode, int delayBMs
    ) {
        if (!hasPermission()) return false;
        for (int attempt = 0; attempt < 2; attempt++) {
            IGeanzShellService svc = awaitService();
            if (svc == null) return false;
            try {
                return svc.injectDualTouch(x1a, y1a, x2a, y2a, durMs, x1b, y1b, x2b, y2b, bMode, delayBMs);
            } catch (Throwable e) {
                shellService = null;
                if (attempt > 0 || !isBinderAlive()) return false;
            }
        }
        return false;
    }

    public void destroy() {
        try {
            Shizuku.removeBinderReceivedListener(binderReceivedListener);
            Shizuku.removeBinderDeadListener(binderDeadListener);
            Shizuku.removeRequestPermissionResultListener(permListener);
            if (shellService != null) {
                Shizuku.unbindUserService(userServiceArgs, serviceConn, true);
            }
        } catch (Throwable ignored) {
        }
    }

    public static final class ShellResult {
        public final boolean ok;
        public final int exitCode;
        public final String output;

        public ShellResult(boolean ok, int exitCode, String output) {
            this.ok = ok;
            this.exitCode = exitCode;
            this.output = output;
        }
    }
}
