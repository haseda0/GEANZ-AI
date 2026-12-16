package id.geanz.assistant.device;

import android.content.Context;
import android.os.Build;
import android.os.Environment;

import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import id.geanz.assistant.core.CognitiveSkills;
import id.geanz.assistant.shizuku.ShizukuBridge;

/**
 * Proactive Context Radar modeled on Proactive_AI_Agent & OpenDroid habit/state observation.
 */
public final class ProactiveAdvisor {

    private ProactiveAdvisor() {}

    public static JSONObject scanProactiveInitiative(Context ctx, DeviceActions dev) {
        JSONObject out = new JSONObject();
        try {
            JSONObject tel = dev.getTelemetryJson();
            int bat = tel.optInt("batteryPct", 100);
            boolean charging = tel.optBoolean("charging", false);
            long ramUsedPct = tel.optLong("ramUsedPct", 0);
            long diskAvailGb = tel.optLong("storageAvailGb", 50);
            double temp = 0.0;
            try { temp = Double.parseDouble(tel.optString("batteryTempC", "0")); } catch (Exception ignored) {}

            List<GeanzNotificationService.NotifRecord> notifs = GeanzNotificationService.snapshotRecent("", 12);
            int notifCount = notifs.size();
            int dlLooseCount = countLooseDownloadFiles(dev);
            int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
            String window = CognitiveSkills.describeTimeWindow(hour);

            String title;
            String reason;
            String pLabel;
            String pCmd;
            String sLabel = "Briefing AI";
            String sCmd = "briefing pintar sekarang";

            if (bat > 0 && bat <= 25 && !charging) {
                title = "Baterai Tinggal " + bat + "%";
                reason = "HP sedang tidak diisi daya. Mau aktifkan Hemat Baterai dan turunkan kecerahan layar ke 45%?";
                pLabel = "Hemat Baterai";
                pCmd = "otak super: baterai tinggal " + bat + "%, tolong aktifkan penghemat baterai dan atur kecerahan ke 45%";
            } else if (temp >= 41.0) {
                title = "Suhu HP Hangat (" + tel.optString("batteryTempC") + "°C)";
                reason = "Ada potensi proses berat di background. Cek aplikasi paling boros RAM?";
                pLabel = "Cek App Berat";
                pCmd = "cek aplikasi berat";
            } else if (dlLooseCount >= 5) {
                title = dlLooseCount + " File Belum Tertata di Download";
                reason = "GEANZ siap mengelompokkan file APK, dokumen, gambar, dan arsip otomatis ke folder rapi.";
                pLabel = "Rapikan Download";
                pCmd = "rapikan folder download";
            } else if (ramUsedPct >= 78) {
                title = "RAM Terpakai " + ramUsedPct + "%";
                reason = "Bersihkan cache sistem via Shizuku supaya HP kembali enteng & responsif.";
                pLabel = "Bersihkan Cache";
                pCmd = "bersihkan cache hp";
            } else if (notifCount >= 3) {
                String topApp = notifs.get(0).appName;
                title = notifCount + " Notifikasi Masuk (" + topApp + ")";
                reason = "Mau GEANZ rangkum mana pesan paling penting dan siapkan draf balasannya?";
                pLabel = "Prioritaskan Notif";
                pCmd = "otak super: analisa semua notifikasi masuk hari ini, pilah yang penting dan sarankan tindak lanjut terbaik";
            } else if (diskAvailGb > 0 && diskAvailGb <= 15) {
                title = "Penyimpanan Tersisa " + diskAvailGb + " GB";
                reason = "Pindai file berukuran besar untuk membebaskan ruang penyimpanan.";
                pLabel = "Cari File Jumbo";
                pCmd = "cari file paling besar di hp";
            } else {
                title = "Inisiatif " + window + " · GEANZ Siap";
                reason = "Minta briefing cerdas kondisi HP, notifikasi, jadwal/memori, dan berita terbaru hari ini.";
                pLabel = "Briefing Pintar";
                pCmd = "briefing pintar sekarang";
                sLabel = "Saran Fokus";
                sCmd = "otak super: berdasarkan memori dan pemakaian HPku, kasih 1 rekomendasi fokus paling berdampak sekarang";
            }

            out.put("hasSuggestion", true);
            out.put("title", title);
            out.put("reason", reason);
            out.put("primaryLabel", pLabel);
            out.put("primaryCommand", pCmd);
            out.put("secondaryLabel", sLabel);
            out.put("secondaryCommand", sCmd);
            out.put("notifCount", notifCount);
            out.put("downloadLooseCount", dlLooseCount);
        } catch (Exception ignored) {
        }
        return out;
    }

    public static String buildLiveSituationSnapshot(Context ctx, DeviceActions dev) {
        StringBuilder sb = new StringBuilder();
        Calendar cal = Calendar.getInstance();
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        String timeStr = new SimpleDateFormat("EEEE, dd MMM yyyy HH:mm", new Locale("id", "ID")).format(new Date());
        sb.append("Waktu lokal: ").append(timeStr).append(" (").append(CognitiveSkills.describeTimeWindow(hour)).append(")\n");
        sb.append(dev.buildStatusSummary()).append("\n");

        boolean hasA11y = GeanzAccessibilityService.isActive(ctx);
        boolean hasNotif = GeanzNotificationService.isConnected(ctx);
        ShizukuBridge sh = dev.getShizukuBridge();
        boolean hasShizuku = sh != null && sh.hasPermission();
        sb.append("Izin kontrol aktif: Shizuku=").append(hasShizuku ? "Aktif" : "Nonaktif")
                .append(", Notifikasi=").append(hasNotif ? "Aktif" : "Nonaktif")
                .append(", Aksesibilitas=").append(hasA11y ? "Aktif" : "Nonaktif").append("\n");

        int dlCount = countLooseDownloadFiles(dev);
        if (dlCount > 0) {
            sb.append("File lepas belum dirapikan di Download: ").append(dlCount).append(" file.\n");
        }

        List<GeanzNotificationService.NotifRecord> recents = GeanzNotificationService.snapshotRecent("", 6);
        if (!recents.isEmpty()) {
            sb.append("Cuplikan Notifikasi Masuk Terkini:\n");
            for (GeanzNotificationService.NotifRecord r : recents) {
                sb.append("- ").append(r.appName).append(" | ").append(r.title).append(": ").append(r.body).append("\n");
            }
        }
        return sb.toString().trim();
    }

    private static int countLooseDownloadFiles(DeviceActions dev) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
                File dl = new File(Environment.getExternalStorageDirectory(), "Download");
                File[] list = dl.listFiles();
                if (list == null) return 0;
                int c = 0;
                for (File f : list) {
                    if (f.isFile()) c++;
                }
                return c;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }
}
