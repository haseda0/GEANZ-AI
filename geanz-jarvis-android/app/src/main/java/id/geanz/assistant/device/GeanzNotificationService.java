package id.geanz.assistant.device;

import android.app.Notification;
import android.app.RemoteInput;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

import id.geanz.assistant.core.LiveAgentBus;

/**
 * Notification Listener & Direct RemoteInput Reply Engine.
 */
public class GeanzNotificationService extends NotificationListenerService {

    public static final class NotifRecord {
        public final String key;
        public final String packageName;
        public final String appName;
        public final String title;
        public final String body;
        public final long timeMs;
        public final Notification.Action replyAction;
        public final RemoteInput[] remoteInputs;

        NotifRecord(String key, String packageName, String appName, String title, String body,
                    long timeMs, Notification.Action replyAction, RemoteInput[] remoteInputs) {
            this.key = key;
            this.packageName = packageName;
            this.appName = appName;
            this.title = title;
            this.body = body;
            this.timeMs = timeMs;
            this.replyAction = replyAction;
            this.remoteInputs = remoteInputs;
        }

        public boolean canDirectReply() {
            return replyAction != null && replyAction.actionIntent != null
                    && remoteInputs != null && remoteInputs.length > 0;
        }
    }

    private static final int MAX_HISTORY = 40;
    private static final Deque<NotifRecord> BUFFER = new ArrayDeque<>();
    private static volatile GeanzNotificationService instance;

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        instance = this;
        try {
            StatusBarNotification[] active = getActiveNotifications();
            if (active != null) {
                for (StatusBarNotification sbn : active) {
                    recordNotification(sbn);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onListenerDisconnected() {
        instance = null;
        super.onListenerDisconnected();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        recordNotification(sbn);
    }

    private void recordNotification(StatusBarNotification sbn) {
        if (sbn == null || sbn.getNotification() == null) return;
        String pkg = sbn.getPackageName();
        if (pkg == null || pkg.equals(getPackageName()) || "android".equals(pkg)) return;

        Notification n = sbn.getNotification();
        if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;

        Bundle extras = n.extras;
        if (extras == null) return;
        CharSequence titleCs = extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence textCs = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        if (textCs == null || textCs.length() == 0) {
            textCs = extras.getCharSequence(Notification.EXTRA_TEXT);
        }
        String title = titleCs == null ? "" : titleCs.toString().trim();
        String body = textCs == null ? "" : textCs.toString().trim();
        if (title.isEmpty() && body.isEmpty()) return;

        Notification.Action bestAction = null;
        RemoteInput[] bestInputs = null;
        if (n.actions != null) {
            for (Notification.Action act : n.actions) {
                if (act != null && act.getRemoteInputs() != null && act.getRemoteInputs().length > 0) {
                    bestAction = act;
                    bestInputs = act.getRemoteInputs();
                    break;
                }
            }
        }

        String appName = resolveAppLabel(pkg);
        NotifRecord rec = new NotifRecord(
                sbn.getKey(),
                pkg,
                appName,
                title,
                body,
                sbn.getPostTime() > 0 ? sbn.getPostTime() : System.currentTimeMillis(),
                bestAction,
                bestInputs
        );

        synchronized (BUFFER) {
            for (NotifRecord existing : BUFFER) {
                if (existing.key.equals(rec.key) && existing.title.equals(rec.title) && existing.body.equals(rec.body)) {
                    return;
                }
            }
            BUFFER.addFirst(rec);
            while (BUFFER.size() > MAX_HISTORY) {
                BUFFER.removeLast();
            }
        }
        boolean isChatMsg = rec.canDirectReply()
                || "com.whatsapp".equals(pkg)
                || "com.whatsapp.w4b".equals(pkg)
                || "org.telegram.messenger".equals(pkg)
                || "com.google.android.apps.messaging".equals(pkg);
        if (isChatMsg) {
            LiveAgentBus.getInstance().publishIncomingAlert(appName, title, body);
        }
    }

    private String resolveAppLabel(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            return pm.getApplicationLabel(ai).toString();
        } catch (Throwable e) {
            return pkg;
        }
    }

    public static boolean isConnected(Context ctx) {
        if (instance != null) return true;
        try {
            String flat = Settings.Secure.getString(ctx.getContentResolver(), "enabled_notification_listeners");
            if (flat == null || flat.isEmpty()) return false;
            ComponentName cn = new ComponentName(ctx, GeanzNotificationService.class);
            TextUtils.SimpleStringSplitter sp = new TextUtils.SimpleStringSplitter(':');
            sp.setString(flat);
            while (sp.hasNext()) {
                if (cn.flattenToString().equalsIgnoreCase(sp.next())) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static List<NotifRecord> snapshotRecent(String filterQuery, int limit) {
        List<NotifRecord> out = new ArrayList<>();
        String q = filterQuery == null ? "" : filterQuery.trim().toLowerCase(Locale.ROOT);
        synchronized (BUFFER) {
            for (NotifRecord r : BUFFER) {
                if (!q.isEmpty()) {
                    String hay = (r.appName + " " + r.packageName + " " + r.title + " " + r.body).toLowerCase(Locale.ROOT);
                    if (!hay.contains(q)) continue;
                }
                out.add(r);
                if (out.size() >= limit) break;
            }
        }
        return out;
    }

    public static String formatNotificationsSummary(Context ctx, String filterQuery) {
        if (!isConnected(ctx)) {
            return "Akses Notifikasi belum aktif. Buka **Setelan → Akses Notifikasi** agar GEANZ bisa membaca & membalas pesan masuk.";
        }
        // Pull fresh active notifications if service instance is alive
        GeanzNotificationService svc = instance;
        if (svc != null) {
            try {
                StatusBarNotification[] active = svc.getActiveNotifications();
                if (active != null) {
                    for (StatusBarNotification sbn : active) svc.recordNotification(sbn);
                }
            } catch (Throwable ignored) {
            }
        }
        List<NotifRecord> list = snapshotRecent(filterQuery, 10);
        if (list.isEmpty()) {
            return filterQuery == null || filterQuery.trim().isEmpty()
                    ? "Belum ada notifikasi masuk yang tercatat."
                    : "Tidak ada notifikasi yang cocok dengan '" + filterQuery.trim() + "'.";
        }
        SimpleDateFormat fmt = new SimpleDateFormat("HH:mm", Locale.getDefault());
        StringBuilder sb = new StringBuilder("**Notifikasi Terbaru:**\n");
        for (NotifRecord r : list) {
            sb.append("- **").append(r.appName).append("** (").append(fmt.format(new Date(r.timeMs))).append(") — **")
                    .append(r.title).append("**: ").append(r.body);
            if (r.canDirectReply()) sb.append(" *(bisa dibalas langsung)*");
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    public static NotifRecord findReplyableNotification(Context ctx, String targetFilter) {
        GeanzNotificationService svc = instance;
        if (svc != null) {
            try {
                StatusBarNotification[] active = svc.getActiveNotifications();
                if (active != null) {
                    for (StatusBarNotification sbn : active) svc.recordNotification(sbn);
                }
            } catch (Throwable ignored) {
            }
        }
        String q = targetFilter == null ? "" : targetFilter.trim().toLowerCase(Locale.ROOT);
        synchronized (BUFFER) {
            if (q.isEmpty()) {
                for (NotifRecord r : BUFFER) {
                    if (r.canDirectReply() && ("com.whatsapp".equals(r.packageName) || "com.whatsapp.w4b".equals(r.packageName))) {
                        return r;
                    }
                }
                for (NotifRecord r : BUFFER) {
                    if (r.canDirectReply()) return r;
                }
                return null;
            }
            for (NotifRecord r : BUFFER) {
                if (!r.canDirectReply()) continue;
                String hay = (r.appName + " " + r.title + " " + r.body).toLowerCase(Locale.ROOT);
                if (hay.contains(q)) return r;
            }
            // Fuzzy prefix match (e.g. "margaret" matches "Margareth")
            if (q.length() >= 4) {
                String prefix = q.substring(0, Math.min(6, q.length()));
                for (NotifRecord r : BUFFER) {
                    if (!r.canDirectReply()) continue;
                    String titleLow = (r.title == null ? "" : r.title).toLowerCase(Locale.ROOT);
                    if (titleLow.contains(prefix)) return r;
                }
            }
        }
        return null;
    }

    public static String directReply(Context ctx, String targetFilter, String messageText) {
        if (!isConnected(ctx)) {
            return "Akses Notifikasi belum aktif. Aktifkan di **Setelan → Akses Notifikasi** dulu.";
        }
        if (messageText == null || messageText.trim().isEmpty()) {
            return "Tulis isi pesan balasan yang ingin dikirim.";
        }
        NotifRecord r = findReplyableNotification(ctx, targetFilter);
        if (r != null) {
            try {
                Intent intent = new Intent();
                Bundle bundle = new Bundle();
                for (RemoteInput ri : r.remoteInputs) {
                    bundle.putCharSequence(ri.getResultKey(), messageText.trim());
                }
                RemoteInput.addResultsToIntent(r.remoteInputs, intent, bundle);
                r.replyAction.actionIntent.send(ctx, 0, intent);
                return "Balasan terkirim langsung ke **" + r.title + "** (" + r.appName + "): \"" + messageText.trim() + "\".";
            } catch (Throwable e) {
                return "Gagal mengirim balasan otomatis: " + e.getMessage();
            }
        }
        return "Tidak ditemukan notifikasi aktif dari '" + targetFilter + "' yang memiliki tombol balas cepat.";
    }
}
