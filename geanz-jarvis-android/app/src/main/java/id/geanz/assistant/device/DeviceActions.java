package id.geanz.assistant.device;

import android.app.ActivityManager;
import android.app.AppOpsManager;
import android.app.usage.StorageStats;
import android.app.usage.StorageStatsManager;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.media.MediaScannerConnection;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.StatFs;
import android.database.Cursor;
import android.provider.AlarmClock;
import android.provider.CallLog;
import android.provider.CalendarContract;
import android.provider.ContactsContract;
import android.provider.MediaStore;
import android.provider.Settings;
import android.provider.Telephony;
import android.util.Base64;
import android.view.KeyEvent;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import id.geanz.assistant.core.GameVisionAnalyzer;
import id.geanz.assistant.core.GodmodeEngine;
import id.geanz.assistant.core.ShizukuUiTree;
import id.geanz.assistant.shizuku.ShizukuBridge;

public final class DeviceActions {

    private static final Map<String, String> APP_ALIASES = new HashMap<>();
    static {
        APP_ALIASES.put("wa", "com.whatsapp");
        APP_ALIASES.put("whatsapp", "com.whatsapp");
        APP_ALIASES.put("ig", "com.instagram.android");
        APP_ALIASES.put("instagram", "com.instagram.android");
        APP_ALIASES.put("yt", "com.google.android.youtube");
        APP_ALIASES.put("youtube", "com.google.android.youtube");
        APP_ALIASES.put("brave", "com.brave.browser");
        APP_ALIASES.put("chrome", "com.android.chrome");
        APP_ALIASES.put("chatgpt", "com.openai.chatgpt");
        APP_ALIASES.put("claude", "com.anthropic.claude");
        APP_ALIASES.put("dana", "id.dana");
        APP_ALIASES.put("livin", "id.bmri.livin");
        APP_ALIASES.put("wondr", "id.bni.wondr");
        APP_ALIASES.put("gopay", "com.gojek.gopay");
        APP_ALIASES.put("shopee", "com.shopee.id");
        APP_ALIASES.put("maps", "com.google.android.apps.maps");
        APP_ALIASES.put("gmail", "com.google.android.gm");
        APP_ALIASES.put("termux", "com.termux");
        APP_ALIASES.put("canta", "io.github.samolego.canta");
        APP_ALIASES.put("hail", "com.aistra.hail");
        APP_ALIASES.put("sd maid", "eu.darken.sdmse");
        APP_ALIASES.put("app manager", "io.github.muntashirakon.AppManager");
        APP_ALIASES.put("shizuku", "moe.shizuku.privileged.api");
        APP_ALIASES.put("catatan", "com.coloros.note");
        APP_ALIASES.put("notes", "com.coloros.note");
        APP_ALIASES.put("kalkulator", "com.coloros.calculator");
        APP_ALIASES.put("files", "com.google.android.apps.nbu.files");
        APP_ALIASES.put("mochi", "com.mochi.tracker");
        APP_ALIASES.put("geanz dex", "com.geanz.dex");
        APP_ALIASES.put("tiktok", "com.ss.android.ugc.trill");
        APP_ALIASES.put("tokopedia", "com.tokopedia.tkpd");
        APP_ALIASES.put("grab", "com.grabtaxi.passenger");
        APP_ALIASES.put("gojek", "com.gojek.app");
        APP_ALIASES.put("spotify", "com.spotify.music");
        APP_ALIASES.put("telegram", "org.telegram.messenger");
        APP_ALIASES.put("capcut", "com.lemon.lvoverseas");
        APP_ALIASES.put("canva", "com.canva.editor");
        APP_ALIASES.put("discord", "com.discord");
        APP_ALIASES.put("perplexity", "ai.perplexity.app.android");
        APP_ALIASES.put("lazada", "com.lazada.android");
        APP_ALIASES.put("netflix", "com.netflix.mediaclient");
        APP_ALIASES.put("galeri", "com.coloros.gallery3d");
        APP_ALIASES.put("jam", "com.coloros.alarmclock");
        APP_ALIASES.put("kalender", "com.coloros.calendar");
        APP_ALIASES.put("pesan", "com.google.android.apps.messaging");
        APP_ALIASES.put("kontak", "com.google.android.contacts");
        APP_ALIASES.put("delta", "com.garena.game.df");
        APP_ALIASES.put("delta force", "com.garena.game.df");
        APP_ALIASES.put("garena delta", "com.garena.game.df");
        APP_ALIASES.put("garena delta force", "com.garena.game.df");
        APP_ALIASES.put("free fire", "com.dts.freefireth");
        APP_ALIASES.put("ff", "com.dts.freefireth");
        APP_ALIASES.put("ml", "com.mobile.legends");
        APP_ALIASES.put("mlbb", "com.mobile.legends");
        APP_ALIASES.put("mobile legends", "com.mobile.legends");
        APP_ALIASES.put("pubg", "com.tencent.ig");
        APP_ALIASES.put("pubg mobile", "com.tencent.ig");
    }

    private static final long APP_LIST_CACHE_TTL_MS = 5 * 60 * 1000L;

    private final Context context;
    private ShizukuBridge shizukuBridge;
    private boolean torchOn = false;
    private volatile String cachedAppNamesCompact = "";
    private volatile int cachedAppNamesLimit = -1;
    private volatile long cachedAppNamesAtMs = 0L;

    public DeviceActions(Context context) {
        this.context = context.getApplicationContext();
    }

    public void attachShizuku(ShizukuBridge bridge) {
        this.shizukuBridge = bridge;
    }

    public ShizukuBridge getShizukuBridge() {
        return shizukuBridge;
    }

    public JSONObject getTelemetryJson() {
        JSONObject obj = new JSONObject();
        try {
            Intent batIntent = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            int level = -1;
            int scale = 100;
            int status = -1;
            double tempC = 0.0;
            if (batIntent != null) {
                level = batIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                scale = Math.max(1, batIntent.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
                status = batIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                tempC = batIntent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0;
            }
            int pct = level >= 0 ? Math.round((level * 100f) / scale) : 0;
            boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;

            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            if (am != null) am.getMemoryInfo(mi);
            long totalRamMb = mi.totalMem / (1024L * 1024L);
            long availRamMb = mi.availMem / (1024L * 1024L);
            long ramUsedPct = totalRamMb > 0 ? Math.round(((totalRamMb - availRamMb) * 100.0) / totalRamMb) : 0;

            StatFs stat = new StatFs(Environment.getDataDirectory().getPath());
            long totalGb = Math.round(stat.getTotalBytes() / (1024.0 * 1024.0 * 1024.0));
            long availGb = Math.round(stat.getAvailableBytes() / (1024.0 * 1024.0 * 1024.0));

            obj.put("batteryPct", pct);
            obj.put("batteryTempC", String.format(Locale.US, "%.1f", tempC));
            obj.put("charging", charging);
            obj.put("ramTotalMb", totalRamMb);
            obj.put("ramAvailMb", availRamMb);
            obj.put("ramUsedPct", ramUsedPct);
            obj.put("storageAvailGb", availGb);
            obj.put("storageTotalGb", totalGb);
            obj.put("network", getNetworkLabel());
        } catch (Exception ignored) {
        }
        return obj;
    }

    public String getNetworkLabel() {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return "Offline";
        Network nw = cm.getActiveNetwork();
        if (nw == null) return "Offline";
        NetworkCapabilities caps = cm.getNetworkCapabilities(nw);
        if (caps == null) return "Offline";
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "Wi-Fi";
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return "Seluler";
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "LAN";
        return "Online";
    }

    public String buildStatusSummary() {
        JSONObject t = getTelemetryJson();
        return String.format(Locale.US,
                "Status HP saat ini: Baterai %d%%%s (suhu %s°C), RAM tersedia %d MB dari %d MB (terpakai %d%%), Storage tersisa %d GB dari %d GB, Jaringan %s.",
                t.optInt("batteryPct"),
                t.optBoolean("charging") ? " (mengisi)" : "",
                t.optString("batteryTempC", "0.0"),
                t.optLong("ramAvailMb"),
                t.optLong("ramTotalMb"),
                t.optLong("ramUsedPct"),
                t.optLong("storageAvailGb"),
                t.optLong("storageTotalGb"),
                t.optString("network", "Offline"));
    }

    public String setTorch(String mode) {
        try {
            CameraManager cm = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return "Layanan kamera tidak tersedia.";
            String flashCam = null;
            for (String id : cm.getCameraIdList()) {
                Boolean hasFlash = cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                if (Boolean.TRUE.equals(hasFlash)) {
                    flashCam = id;
                    break;
                }
            }
            if (flashCam == null) return "Perangkat tidak memiliki lampu flash.";
            boolean next = "on".equals(mode) ? true : ("off".equals(mode) ? false : !torchOn);
            cm.setTorchMode(flashCam, next);
            torchOn = next;
            return next ? "Lampu senter dinyalakan." : "Lampu senter dimatikan.";
        } catch (Exception e) {
            return "Gagal mengontrol senter: " + e.getMessage();
        }
    }

    public String adjustVolume(String action) {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return "AudioManager tidak tersedia.";
        int dir = "down".equals(action) ? AudioManager.ADJUST_LOWER
                : ("mute".equals(action) ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_RAISE);
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI);
        int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        int pct = Math.round((cur * 100f) / max);
        return "Volume media diatur ke " + pct + "%.";
    }

    public String openSystemPanel(String which) {
        try {
            Intent intent;
            switch (which) {
                case "wifi":
                    intent = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                            ? new Intent(Settings.Panel.ACTION_WIFI)
                            : new Intent(Settings.ACTION_WIFI_SETTINGS);
                    break;
                case "bluetooth":
                    intent = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
                    break;
                case "battery":
                    intent = new Intent(Intent.ACTION_POWER_USAGE_SUMMARY);
                    break;
                case "display":
                    intent = new Intent(Settings.ACTION_DISPLAY_SETTINGS);
                    break;
                default:
                    intent = new Intent(Settings.ACTION_SETTINGS);
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return "Membuka pengaturan " + which + ".";
        } catch (Exception e) {
            Intent fallback = new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(fallback);
            return "Membuka Pengaturan HP.";
        }
    }

    public String openAssistantSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
            return "Membuka pengaturan Aplikasi Asisten Digital HP.";
        } catch (Exception e) {
            Intent i = new Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
            return "Membuka pengaturan Aplikasi Default HP.";
        }
    }

    public String openApp(String queryRaw) {
        String q = (queryRaw == null ? "" : queryRaw).trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return "Sebutkan nama aplikasi yang ingin dibuka.";

        if (q.contains("pengaturan") || q.equals("setting") || q.equals("settings")) {
            Intent i = new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
            return "Membuka Pengaturan HP.";
        }
        if (q.equals("kamera") || q.equals("camera")) {
            Intent i = new Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
            return "Membuka Kamera.";
        }

        PackageManager pm = context.getPackageManager();
        String mappedPkg = APP_ALIASES.get(q);
        if (mappedPkg != null) {
            Intent li = pm.getLaunchIntentForPackage(mappedPkg);
            if (li != null) {
                li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(li);
                return "Membuka " + queryRaw.trim() + ".";
            }
        }

        Intent main = new Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = pm.queryIntentActivities(main, 0);
        ResolveInfo best = null;
        int bestScore = 0;
        String bestLabel = "";
        for (ResolveInfo ri : apps) {
            String label = ri.loadLabel(pm).toString();
            String lowLabel = label.toLowerCase(Locale.ROOT);
            String pkg = ri.activityInfo.packageName.toLowerCase(Locale.ROOT);
            int score = 0;
            if (lowLabel.equals(q)) score = 100;
            else if (lowLabel.startsWith(q)) score = 80;
            else if (lowLabel.contains(q)) score = 60;
            else if (pkg.contains(q)) score = 40;
            if (score > bestScore) {
                bestScore = score;
                best = ri;
                bestLabel = label;
            }
        }

        if (best == null && q.length() >= 4) {
            String bestAliasPkg = null;
            int bestDist = 3;
            for (Map.Entry<String, String> e : APP_ALIASES.entrySet()) {
                String k = e.getKey();
                if (k.length() < 4) continue;
                int dist = levenshteinDistance(q, k);
                int maxAllowed = k.length() <= 5 ? 1 : 2;
                if (dist <= maxAllowed && dist < bestDist && pm.getLaunchIntentForPackage(e.getValue()) != null) {
                    bestDist = dist;
                    bestAliasPkg = e.getValue();
                }
            }
            if (bestAliasPkg != null) {
                Intent li = pm.getLaunchIntentForPackage(bestAliasPkg);
                if (li != null) {
                    li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(li);
                    return "Membuka " + queryRaw.trim() + ".";
                }
            }
            bestDist = 3;
            for (ResolveInfo ri : apps) {
                String label = ri.loadLabel(pm).toString();
                String lowLabel = label.toLowerCase(Locale.ROOT).trim();
                if (lowLabel.length() < 4) continue;
                int dist = levenshteinDistance(q, lowLabel);
                int maxAllowed = lowLabel.length() <= 5 ? 1 : 2;
                if (dist <= maxAllowed && dist < bestDist) {
                    bestDist = dist;
                    best = ri;
                    bestLabel = label;
                }
            }
        }

        if (best != null) {
            Intent li = pm.getLaunchIntentForPackage(best.activityInfo.packageName);
            if (li != null) {
                li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    context.startActivity(li);
                    return "Membuka " + bestLabel + ".";
                } catch (Exception e) {
                    return "Tidak dapat membuka " + bestLabel + ": " + e.getMessage();
                }
            }
        }
        return "Aplikasi '" + queryRaw.trim() + "' tidak ditemukan atau belum terpasang.";
    }

    private static int levenshteinDistance(String a, String b) {
        int n = a.length();
        int m = b.length();
        if (Math.abs(n - m) > 3) return 99;
        int[] prev = new int[m + 1];
        int[] curr = new int[m + 1];
        for (int j = 0; j <= m; j++) prev[j] = j;
        for (int i = 1; i <= n; i++) {
            curr[0] = i;
            char ca = a.charAt(i - 1);
            for (int j = 1; j <= m; j++) {
                int cost = (ca == b.charAt(j - 1)) ? 0 : 1;
                curr[j] = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev;
            prev = curr;
            curr = tmp;
        }
        return prev[m];
    }

    public String listInstalledAppNamesCompact(int limit) {
        int clampedLimit = Math.max(5, limit);
        long now = System.currentTimeMillis();
        if (!cachedAppNamesCompact.isEmpty()
                && cachedAppNamesLimit == clampedLimit
                && (now - cachedAppNamesAtMs) < APP_LIST_CACHE_TTL_MS) {
            return cachedAppNamesCompact;
        }
        PackageManager pm = context.getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = pm.queryIntentActivities(main, 0);
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        for (ResolveInfo ri : apps) {
            String lbl = ri.loadLabel(pm).toString().trim();
            if (!lbl.isEmpty()) names.add(lbl);
            if (names.size() >= clampedLimit) break;
        }
        String joined = String.join(", ", names);
        cachedAppNamesCompact = joined;
        cachedAppNamesLimit = clampedLimit;
        cachedAppNamesAtMs = now;
        return joined;
    }

    public String setAlarm(String spec) {
        try {
            String[] parts = spec.split("\\|", 2);
            String[] hm = parts[0].split(":");
            int h = Integer.parseInt(hm[0]);
            int m = Integer.parseInt(hm[1]);
            String label = parts.length > 1 ? parts[1] : "GEANZ Alarm";
            Intent i = new Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, h)
                    .putExtra(AlarmClock.EXTRA_MINUTES, m)
                    .putExtra(AlarmClock.EXTRA_MESSAGE, label)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
            return String.format(Locale.US, "Alarm disetel untuk pukul %02d:%02d (%s).", h, m, label);
        } catch (Exception e) {
            return "Gagal menyetel alarm: " + e.getMessage();
        }
    }

    public String setTimer(String spec) {
        try {
            String[] parts = spec.split("\\|", 2);
            int sec = Integer.parseInt(parts[0]);
            String label = parts.length > 1 ? parts[1] : "Timer GEANZ";
            Intent i = new Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, sec)
                    .putExtra(AlarmClock.EXTRA_MESSAGE, label)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
            return "Timer " + sec + " detik dimulai (" + label + ").";
        } catch (Exception e) {
            return "Gagal menyetel timer: " + e.getMessage();
        }
    }

    public String openInBrowser(String targetRaw) {
        String raw = (targetRaw == null ? "" : targetRaw).trim();
        if (!id.geanz.assistant.core.LlmProtocol.isSafeExternalBrowserTarget(raw)) {
            return "Diblokir: skema URL eksternal tidak diizinkan demi keamanan.";
        }
        String[] parts = raw.split("\\|", 2);
        String s = parts[0].trim();
        String browserHint = parts.length > 1 ? parts[1].trim().toLowerCase(Locale.ROOT) : "";
        if (s.isEmpty() || "browser".equalsIgnoreCase(s) || "brave".equalsIgnoreCase(s) || "chrome".equalsIgnoreCase(s)) {
            if (browserHint.isEmpty() && ("brave".equalsIgnoreCase(s) || "chrome".equalsIgnoreCase(s))) {
                browserHint = s.toLowerCase(Locale.ROOT);
            }
            s = "google";
        }

        String low = s.toLowerCase(Locale.ROOT);
        String url;
        if (low.startsWith("http://") || low.startsWith("https://")) {
            url = s;
        } else if (low.equals("youtube") || low.equals("yt") || low.equals("yutub")) {
            url = "https://www.youtube.com";
        } else if (low.equals("google")) {
            url = "https://www.google.com";
        } else if (low.equals("chatgpt")) {
            url = "https://chatgpt.com";
        } else if (low.equals("instagram") || low.equals("ig")) {
            url = "https://www.instagram.com";
        } else if (low.equals("tiktok")) {
            url = "https://www.tiktok.com";
        } else if (low.equals("facebook") || low.equals("fb")) {
            url = "https://www.facebook.com";
        } else if (low.equals("github")) {
            url = "https://github.com";
        } else if (low.equals("whatsapp") || low.equals("wa web") || low.equals("whatsapp web")) {
            url = "https://web.whatsapp.com";
        } else if (low.contains(".") && !low.contains(" ")) {
            url = "https://" + s;
        } else {
            url = "https://www.google.com/search?q=" + Uri.encode(s);
        }

        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        String openedWith = "browser";
        if (!browserHint.isEmpty()) {
            String browserPkg = resolveBrowserPackage(browserHint);
            if (browserPkg != null) {
                i.setPackage(browserPkg);
                if (i.resolveActivity(context.getPackageManager()) != null) {
                    openedWith = browserHint.substring(0, 1).toUpperCase(Locale.ROOT) + browserHint.substring(1);
                } else {
                    i.setPackage(null);
                }
            }
        }
        try {
            context.startActivity(i);
            return "Membuka " + s + " di " + openedWith + ".";
        } catch (Exception e) {
            return "Tidak ada browser tersedia untuk membuka URL tersebut.";
        }
    }

    private String resolveBrowserPackage(String browserHint) {
        String h = (browserHint == null ? "" : browserHint).trim().toLowerCase(Locale.ROOT);
        if (h.isEmpty()) return null;
        PackageManager pm = context.getPackageManager();
        String mapped = APP_ALIASES.get(h);
        if (mapped != null && pm.getLaunchIntentForPackage(mapped) != null) {
            return mapped;
        }
        if ("firefox".equals(h) && pm.getLaunchIntentForPackage("org.mozilla.firefox") != null) return "org.mozilla.firefox";
        if ("edge".equals(h) && pm.getLaunchIntentForPackage("com.microsoft.emmx") != null) return "com.microsoft.emmx";
        if ("opera".equals(h) && pm.getLaunchIntentForPackage("com.opera.browser") != null) return "com.opera.browser";
        Intent browserIntent = new Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"));
        List<ResolveInfo> browsers = pm.queryIntentActivities(browserIntent, 0);
        for (ResolveInfo ri : browsers) {
            String pkg = ri.activityInfo.packageName.toLowerCase(Locale.ROOT);
            String lbl = ri.loadLabel(pm).toString().toLowerCase(Locale.ROOT);
            if (pkg.contains(h) || lbl.contains(h)) {
                return ri.activityInfo.packageName;
            }
        }
        return null;
    }

    public String googleSearch(String query) {
        String url = "https://www.google.com/search?q=" + Uri.encode(query);
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
            return "Mencari di Google: " + query;
        } catch (Exception e) {
            return "Tidak dapat membuka browser untuk pencarian Google.";
        }
    }

    public String youtubeSearch(String query) {
        String url = "https://www.youtube.com/results?search_query=" + Uri.encode(query);
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
            return "Membuka pencarian YouTube: " + query;
        } catch (Exception e) {
            return "Tidak dapat membuka YouTube/browser di perangkat ini.";
        }
    }

    public String mapsSearch(String query) {
        try {
            Uri uri = Uri.parse("geo:0,0?q=" + Uri.encode(query));
            Intent i = new Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (i.resolveActivity(context.getPackageManager()) != null) {
                context.startActivity(i);
            } else {
                Intent web = new Intent(Intent.ACTION_VIEW, Uri.parse("https://maps.google.com/?q=" + Uri.encode(query)))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(web);
            }
            return "Membuka Google Maps untuk: " + query;
        } catch (Exception e) {
            return "Tidak ada aplikasi peta atau browser yang tersedia.";
        }
    }

    public String dialNumber(String phone) {
        try {
            Intent i = new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(phone)))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
            return "Membuka layar panggilan untuk " + phone + ".";
        } catch (Exception e) {
            return "Layar panggilan telepon tidak tersedia di perangkat ini.";
        }
    }

    /** Resolves a phone number for a contact name in local Contacts for instant wa.me/tel intents. */
    public String resolveContactPhone(String nameQuery) {
        String q = nameQuery == null ? "" : nameQuery.trim().toLowerCase(Locale.ROOT);
        if (q.length() < 2 || !hasOrGrantPermission("android.permission.READ_CONTACTS")) return "";
        String prefix = q.substring(0, Math.min(5, q.length()));
        String fallbackMatch = "";
        try (Cursor c = context.getContentResolver().query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                new String[]{
                        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        ContactsContract.CommonDataKinds.Phone.NUMBER
                },
                null,
                null,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC")) {
            if (c != null) {
                int iName = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME);
                int iNum = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER);
                while (c.moveToNext()) {
                    String name = iName >= 0 ? safeStr(c.getString(iName)).toLowerCase(Locale.ROOT) : "";
                    String num = iNum >= 0 ? safeStr(c.getString(iNum)) : "";
                    String digits = num.replaceAll("[^0-9]", "");
                    if (digits.startsWith("0")) digits = "62" + digits.substring(1);
                    if (digits.length() < 8) continue;
                    if (name.contains(q)) return digits;
                    if (fallbackMatch.isEmpty() && prefix.length() >= 4 && name.contains(prefix)) {
                        fallbackMatch = digits;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return fallbackMatch;
    }

    public String whatsappSend(String spec) {
        String[] parts = spec.split("\\|", 2);
        String target = parts.length > 0 ? parts[0].trim() : "";
        String msg = parts.length > 1 ? parts[1].trim() : "";
        String digits = target.replaceAll("[^0-9]", "");
        if (digits.startsWith("0")) digits = "62" + digits.substring(1);

        // Priority 1: Fast background RemoteInput reply if sender is in active notifications
        if (digits.length() < 8 && !msg.isEmpty() && !target.isEmpty()
                && GeanzNotificationService.findReplyableNotification(context, target) != null) {
            return GeanzNotificationService.directReply(context, target, msg);
        }
        // Priority 2: Resolve contact phone number so wa.me opens their chat directly (skipping Chooser!)
        if (digits.length() < 8 && !target.isEmpty()) {
            String resolved = resolveContactPhone(target);
            if (resolved.length() >= 8) digits = resolved;
        }

        if (digits.length() >= 8) {
            String url = "https://wa.me/" + Uri.encode(digits) + "?text=" + Uri.encode(msg);
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
            return "Membuka chat WhatsApp ke " + (target.isEmpty() ? digits : target) + " (" + digits + ", siap tekan Kirim).";
        }

        // Recipient not in active notifications or contacts: launch WhatsApp chooser with message pre-filled
        String payload = msg.isEmpty() ? target : msg;
        Intent sendIntent = new Intent(Intent.ACTION_SEND);
        sendIntent.setType("text/plain");
        sendIntent.putExtra(Intent.EXTRA_TEXT, payload);
        sendIntent.setPackage("com.whatsapp");
        sendIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(sendIntent);
            String who = target.isEmpty() ? "kontak pilihanmu" : target;
            return "Membuka WhatsApp dengan draf pesan siap pilih kontak " + who + ".";
        } catch (Exception e) {
            return "WhatsApp tidak ditemukan untuk membuka draf pesan.";
        }
    }

    public String copyClipboard(String text) {
        String safe = text == null ? "" : text;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            ClipboardManager cb = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cb != null) {
                cb.setPrimaryClip(ClipData.newPlainText("GEANZ Assistant", safe));
                return "Teks berhasil disalin ke clipboard.";
            }
            return "Clipboard tidak tersedia.";
        }
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final boolean[] ok = {false};
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                ClipboardManager cb = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cb != null) {
                    cb.setPrimaryClip(ClipData.newPlainText("GEANZ Assistant", safe));
                    ok[0] = true;
                }
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(1200, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
        }
        return ok[0] ? "Teks berhasil disalin ke clipboard." : "Clipboard tidak tersedia.";
    }

    public boolean hasAllFilesPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            return true;
        }
        return shizukuBridge != null && shizukuBridge.hasPermission();
    }

    public String listStorageFiles(String queryRaw) {
        String clean = (queryRaw == null ? "" : queryRaw).trim();
        String rel = "Download";
        String low = clean.toLowerCase(Locale.ROOT);
        if (low.contains("dokumen") || low.contains("document")) rel = "Documents";
        else if (low.contains("foto") || low.contains("gambar") || low.contains("picture")) rel = "Pictures";
        else if (low.contains("dcim") || low.contains("kamera")) rel = "DCIM";
        else if (low.contains("musik") || low.contains("music")) rel = "Music";

        java.io.File target = new java.io.File(Environment.getExternalStorageDirectory(), rel);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager() && target.exists()) {
            java.io.File[] files = target.listFiles();
            if (files == null || files.length == 0) return "Folder **" + rel + "** kosong.";
            java.util.Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            StringBuilder sb = new StringBuilder("**Isi Folder " + rel + ":**\n");
            int count = 0;
            for (java.io.File f : files) {
                sb.append("- ").append(f.isDirectory() ? "[Folder] " : "").append("**").append(f.getName()).append("**");
                if (f.isFile()) sb.append(" (").append(formatBytes(f.length())).append(")");
                sb.append("\n");
                if (++count >= 18) break;
            }
            return sb.toString().trim();
        }
        if (shizukuBridge != null && shizukuBridge.hasPermission()) {
            String path = "/sdcard/" + rel.replace("\"", "").replace("..", "");
            ShizukuBridge.ShellResult res = shizukuBridge.exec("ls -lht \"" + path + "\"", 8);
            if (res.ok && !res.output.isEmpty()) {
                String[] lines = res.output.split("\\n");
                StringBuilder headOut = new StringBuilder();
                for (int i = 0; i < Math.min(22, lines.length); i++) {
                    if (i > 0) headOut.append('\n');
                    headOut.append(lines[i]);
                }
                return "**Isi Folder " + rel + " (Shizuku Live):**\n```\n" + headOut + "\n```";
            }
        }
        openPermissionScreen("files");
        return "Aktifkan izin **Akses Semua File** atau **Shizuku** agar GEANZ bisa membaca isi folder " + rel + ".";
    }

    public String findLargeFiles() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            List<java.io.File> found = new ArrayList<>();
            collectFilesDepth(Environment.getExternalStorageDirectory(), found, 0);
            found.sort((a, b) -> Long.compare(b.length(), a.length()));
            if (found.isEmpty()) return "Tidak ada file besar ditemukan.";
            StringBuilder sb = new StringBuilder("**File Terbesar di Penyimpanan Internal:**\n");
            for (int i = 0; i < Math.min(12, found.size()); i++) {
                java.io.File f = found.get(i);
                sb.append("- **").append(formatBytes(f.length())).append("** — `").append(f.getName()).append("` (")
                        .append(f.getParentFile() != null ? f.getParentFile().getName() : "").append(")\n");
            }
            return sb.toString().trim();
        }
        if (shizukuBridge != null && shizukuBridge.hasPermission()) {
            List<String[]> entries = new ArrayList<>();
            for (String sub : new String[]{"Download", "Documents", "DCIM", "Pictures", "Movies", "Music"}) {
                ShizukuBridge.ShellResult res = shizukuBridge.exec("ls -l \"/sdcard/" + sub + "\"", 6);
                if (!res.ok || res.output.isEmpty()) continue;
                for (String ln : res.output.split("\\n")) {
                    String t = ln.trim();
                    if (t.isEmpty() || t.startsWith("total ") || t.startsWith("d")) continue;
                    String[] cols = t.split("\\s+", 8);
                    if (cols.length >= 8) {
                        try {
                            long sz = Long.parseLong(cols[4]);
                            entries.add(new String[]{String.valueOf(sz), sub + "/" + cols[7]});
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            }
            if (!entries.isEmpty()) {
                entries.sort((a, b) -> Long.compare(Long.parseLong(b[0]), Long.parseLong(a[0])));
                StringBuilder out = new StringBuilder("**File Terbesar di `/sdcard` (Shizuku):**\n");
                for (int i = 0; i < Math.min(12, entries.size()); i++) {
                    long sz = Long.parseLong(entries.get(i)[0]);
                    out.append("- **").append(formatBytes(sz)).append("** — `").append(entries.get(i)[1]).append("`\n");
                }
                return out.toString().trim();
            }
        }
        openPermissionScreen("files");
        return "Aktifkan **Shizuku** atau **Akses Semua File** untuk memindai file terbesar di HP.";
    }

    public String organizeDownloadsFolder() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            java.io.File dl = new java.io.File(Environment.getExternalStorageDirectory(), "Download");
            java.io.File[] items = dl.listFiles();
            if (items == null || items.length == 0) return "Folder Download sudah kosong.";
            int moved = 0;
            for (java.io.File f : items) {
                if (!f.isFile()) continue;
                String folder = classifyFileCategory(f.getName());
                java.io.File destDir = new java.io.File(dl, folder);
                if (!destDir.exists()) destDir.mkdirs();
                java.io.File dest = new java.io.File(destDir, f.getName());
                if (!dest.exists() && f.renameTo(dest)) moved++;
            }
            return moved == 0
                    ? "Semua file di folder Download sudah tertata rapi."
                    : "Berhasil merapikan **" + moved + " file** di `/sdcard/Download` ke folder kategori (Dokumen, Gambar, APK, Arsip, Video, Lainnya).";
        }
        if (shizukuBridge != null && shizukuBridge.hasPermission()) {
            ShizukuBridge.ShellResult lsRes = shizukuBridge.exec("ls -1 /sdcard/Download", 8);
            if (lsRes.ok) {
                int moved = 0;
                for (String rawName : lsRes.output.split("\\n")) {
                    String name = rawName.trim();
                    if (name.isEmpty() || name.contains("'") || name.contains("\n")
                            || name.equals("APK") || name.equals("Dokumen") || name.equals("Gambar")
                            || name.equals("Video") || name.equals("Arsip") || name.equals("Lainnya")) {
                        continue;
                    }
                    if (!name.contains(".")) continue;
                    String folder = classifyFileCategory(name);
                    shizukuBridge.exec("mkdir -p '/sdcard/Download/" + folder + "'", 5);
                    ShizukuBridge.ShellResult mv = shizukuBridge.exec(
                            "mv '/sdcard/Download/" + name + "' '/sdcard/Download/" + folder + "/'", 5);
                    if (mv.ok) moved++;
                }
                return moved == 0
                        ? "Semua file di folder Download sudah tertata rapi."
                        : "Merapikan **" + moved + " file** di `/sdcard/Download` selesai via Shizuku.";
            }
            return lsRes.output;
        }
        openPermissionScreen("files");
        return "Aktifkan **Shizuku** atau **Akses Semua File** agar GEANZ bisa merapikan folder Download.";
    }

    private static void collectFilesDepth(java.io.File dir, List<java.io.File> out, int depth) {
        if (dir == null || depth > 4 || out.size() > 600) return;
        String name = dir.getName();
        if ("Android".equals(name)) return;
        java.io.File[] children = dir.listFiles();
        if (children == null) return;
        for (java.io.File f : children) {
            if (f.isFile() && f.length() > 1024L * 1024L) out.add(f);
            else if (f.isDirectory()) collectFilesDepth(f, out, depth + 1);
        }
    }

    private static String classifyFileCategory(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".apk")) return "APK";
        if (n.endsWith(".pdf") || n.endsWith(".doc") || n.endsWith(".docx") || n.endsWith(".xls")
                || n.endsWith(".xlsx") || n.endsWith(".ppt") || n.endsWith(".pptx") || n.endsWith(".txt") || n.endsWith(".csv"))
            return "Dokumen";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") || n.endsWith(".webp") || n.endsWith(".gif"))
            return "Gambar";
        if (n.endsWith(".mp4") || n.endsWith(".mkv") || n.endsWith(".mov")) return "Video";
        if (n.endsWith(".zip") || n.endsWith(".rar") || n.endsWith(".7z") || n.endsWith(".gz")) return "Arsip";
        return "Lainnya";
    }

    private static String formatBytes(long bytes) {
        if (bytes >= 1024L * 1024L * 1024L) return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        if (bytes >= 1024L * 1024L) return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        return Math.max(1, bytes / 1024L) + " KB";
    }

    public String readClipboardText() {
        ClipboardManager cb = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cb == null || !cb.hasPrimaryClip()) return "";
        ClipData data = cb.getPrimaryClip();
        if (data == null || data.getItemCount() == 0) return "";
        CharSequence cs = data.getItemAt(0).coerceToText(context);
        return cs == null ? "" : cs.toString().trim();
    }

    public String mediaControl(String action) {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return "AudioManager tidak tersedia.";
        int keyCode = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
        String label = "Play / Jeda";
        if ("next".equals(action)) {
            keyCode = KeyEvent.KEYCODE_MEDIA_NEXT;
            label = "Lagu Berikutnya";
        } else if ("prev".equals(action)) {
            keyCode = KeyEvent.KEYCODE_MEDIA_PREVIOUS;
            label = "Lagu Sebelumnya";
        }
        long now = android.os.SystemClock.uptimeMillis();
        am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
        am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
        return "Kontrol media dikirim: " + label + ".";
    }

    public String sysToggle(String what) {
        if (shizukuBridge == null) return "Shizuku belum siap.";
        String cmd;
        String okMsg;
        String fallbackPanel = "";
        switch (what) {
            case "wifi_on":
                cmd = "svc wifi enable";
                okMsg = "Wi-Fi dinyalakan via Shizuku.";
                fallbackPanel = "wifi";
                break;
            case "wifi_off":
                cmd = "svc wifi disable";
                okMsg = "Wi-Fi dimatikan via Shizuku.";
                fallbackPanel = "wifi";
                break;
            case "data_on":
                cmd = "svc data enable";
                okMsg = "Data seluler dinyalakan via Shizuku.";
                break;
            case "data_off":
                cmd = "svc data disable";
                okMsg = "Data seluler dimatikan via Shizuku.";
                break;
            case "bt_on":
                if (shizukuBridge.exec("cmd bluetooth_manager enable", 6).ok) {
                    return "Bluetooth dinyalakan via Shizuku.";
                }
                cmd = "svc bluetooth enable";
                okMsg = "Bluetooth dinyalakan via Shizuku.";
                fallbackPanel = "bluetooth";
                break;
            case "bt_off":
                if (shizukuBridge.exec("cmd bluetooth_manager disable", 6).ok) {
                    return "Bluetooth dimatikan via Shizuku.";
                }
                cmd = "svc bluetooth disable";
                okMsg = "Bluetooth dimatikan via Shizuku.";
                fallbackPanel = "bluetooth";
                break;
            case "dark_on":
                cmd = "cmd uimode night yes";
                okMsg = "Mode Gelap diaktifkan.";
                fallbackPanel = "display";
                break;
            case "dark_off":
                cmd = "cmd uimode night no";
                okMsg = "Mode Terang diaktifkan.";
                fallbackPanel = "display";
                break;
            case "saver_on":
                cmd = "settings put global low_power 1";
                okMsg = "Penghemat baterai diaktifkan.";
                fallbackPanel = "battery";
                break;
            case "saver_off":
                cmd = "settings put global low_power 0";
                okMsg = "Penghemat baterai dimatikan.";
                fallbackPanel = "battery";
                break;
            default:
                return "Opsi sistem '" + what + "' tidak dikenal.";
        }
        ShizukuBridge.ShellResult res = shizukuBridge.exec(cmd, 8);
        if (res.ok) return okMsg;
        if (!fallbackPanel.isEmpty() && !shizukuBridge.hasPermission()) {
            openSystemPanel(fallbackPanel);
            return res.output + "\n(Membuka panel pengaturan terkait sebagai alternatif.)";
        }
        return res.output;
    }

    public String setBrightnessPercent(String pctRaw) {
        int pct;
        try {
            pct = Math.max(5, Math.min(100, Integer.parseInt(pctRaw.trim())));
        } catch (Exception e) {
            pct = 65;
        }
        int val = Math.round((pct / 100f) * 255f);
        if (Settings.System.canWrite(context)) {
            try {
                Settings.System.putInt(context.getContentResolver(),
                        Settings.System.SCREEN_BRIGHTNESS_MODE,
                        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
                Settings.System.putInt(context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, val);
                return "Kecerahan layar diatur ke " + pct + "%.";
            } catch (Throwable ignored) {
            }
        }
        if (shizukuBridge != null && shizukuBridge.hasPermission()) {
            ShizukuBridge.ShellResult res = shizukuBridge.exec(
                    "settings put system screen_brightness_mode 0; settings put system screen_brightness " + val, 6);
            return res.ok ? ("Kecerahan layar diatur ke " + pct + "% via Shizuku.") : res.output;
        }
        openPermissionScreen("write_settings");
        return "Aktifkan izin Ubah Setelan Sistem (WRITE_SETTINGS) yang baru dibuka agar GEANZ bisa mengatur kecerahan otomatis.";
    }

    public String performGlobalNavigation(String action) {
        String a = (action == null ? "" : action.trim().toLowerCase(Locale.ROOT));
        GeanzAccessibilityService a11y = GeanzAccessibilityService.getInstance();
        if (a11y != null) {
            if ("scroll_down".equals(a) && a11y.scroll("down")) return "Layar digulir ke bawah.";
            if ("scroll_up".equals(a) && a11y.scroll("up")) return "Layar digulir ke atas.";
            if (a11y.performGlobalNav(a)) {
                if ("lock".equals(a)) return "Layar HP dikunci.";
                if ("notifications".equals(a)) return "Panel notifikasi dibuka.";
                if ("quick_settings".equals(a)) return "Panel Quick Settings dibuka.";
                if ("back".equals(a)) return "Menekan tombol Kembali.";
                if ("home".equals(a)) return "Kembali ke layar Beranda.";
                if ("recents".equals(a)) return "Membuka daftar aplikasi terakhir.";
                return "Navigasi " + a + " dijalankan.";
            }
        }
        if (shizukuBridge != null && shizukuBridge.hasPermission()) {
            String cmd = null;
            if ("lock".equals(a)) cmd = "input keyevent 26";
            else if ("back".equals(a)) cmd = "input keyevent 4";
            else if ("home".equals(a)) cmd = "input keyevent 3";
            else if ("recents".equals(a)) cmd = "input keyevent 187";
            else if ("notifications".equals(a)) cmd = "cmd statusbar expand-notifications";
            else if ("quick_settings".equals(a)) cmd = "cmd statusbar expand-settings";
            else if ("scroll_down".equals(a)) cmd = "input swipe 540 1750 540 620 300";
            else if ("scroll_up".equals(a)) cmd = "input swipe 540 620 540 1750 300";
            if (cmd != null) {
                ShizukuBridge.ShellResult r = shizukuBridge.exec(cmd, 5);
                if (r.ok) return "Navigasi " + a + " dijalankan via Shizuku.";
            }
        }
        openPermissionScreen("accessibility");
        return "Aktifkan **GEANZ Pilot Kontrol Layar** di Pengaturan Aksesibilitas agar kontrol layar penuh aktif tanpa Shizuku.";
    }

    public boolean hasUsageStatsPermission() {
        try {
            AppOpsManager appOps = (AppOpsManager) context.getSystemService(Context.APP_OPS_SERVICE);
            int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ? appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.getPackageName())
                    : appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.getPackageName());
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Throwable e) {
            return false;
        }
    }

    public String getAppUsageSummary() {
        if (hasUsageStatsPermission()) {
            try {
                UsageStatsManager usm = (UsageStatsManager) context.getSystemService(Context.USAGE_STATS_SERVICE);
                if (usm == null) return "";
                long now = System.currentTimeMillis();
                long start = now - 24L * 3600L * 1000L;
                List<UsageStats> stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, start, now);
                if (stats != null && !stats.isEmpty()) {
                    stats.sort((a, b) -> Long.compare(b.getTotalTimeInForeground(), a.getTotalTimeInForeground()));
                    PackageManager pm = context.getPackageManager();
                    StringBuilder sb = new StringBuilder("**Penggunaan Aplikasi 24 Jam Terakhir:**\n");
                    int shown = 0;
                    for (UsageStats u : stats) {
                        long mins = u.getTotalTimeInForeground() / 60_000L;
                        if (mins <= 0) continue;
                        String label = u.getPackageName();
                        try {
                            label = pm.getApplicationLabel(pm.getApplicationInfo(label, 0)).toString();
                        } catch (Throwable ignored) {}
                        sb.append("- **").append(label).append("**: ").append(mins).append(" menit\n");
                        if (++shown >= 8) break;
                    }
                    if (shown > 0) return sb.toString().trim();
                }
            } catch (Throwable ignored) {
            }
        }
        if (shizukuBridge != null && shizukuBridge.hasPermission()) {
            ShizukuBridge.ShellResult res = shizukuBridge.exec("dumpsys usagestats", 12);
            if (res.ok && !res.output.isEmpty()) {
                StringBuilder filtered = new StringBuilder();
                int count = 0;
                for (String ln : res.output.split("\\n")) {
                    if (ln.contains("package=") && ln.contains("totalTimeUsed=")) {
                        filtered.append(ln).append('\n');
                        if (++count >= 60) break;
                    }
                }
                if (filtered.length() > 0) {
                    return formatUsageSummaryFromDumpsys(filtered.toString());
                }
            }
        }
        openPermissionScreen("usage");
        return "Aktifkan **Akses Data Penggunaan** untuk GEANZ Assistant agar bisa membaca durasi pemakaian aplikasi.";
    }

    private String formatUsageSummaryFromDumpsys(String raw) {
        PackageManager pm = context.getPackageManager();
        java.util.regex.Pattern pat = java.util.regex.Pattern.compile(
                "package=([^\\s]+)\\s+totalTimeUsed=\"([^\"]+)\".*?appLaunchCount=(\\d+)");
        java.util.LinkedHashMap<String, String> seen = new java.util.LinkedHashMap<>();
        for (String line : raw.split("\\n")) {
            java.util.regex.Matcher m = pat.matcher(line);
            if (!m.find()) continue;
            String pkg = m.group(1);
            String dur = m.group(2);
            String launches = m.group(3);
            if (seen.containsKey(pkg) || "00.00".equals(dur)) continue;
            String label = pkg;
            try {
                label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
            } catch (Throwable ignored) {}
            seen.put(pkg, "- **" + label + "**: " + formatColonOrDotDuration(dur) + " (" + launches + "x buka)");
            if (seen.size() >= 10) break;
        }
        if (seen.isEmpty()) return "Belum ada data pemakaian aplikasi signifikan hari ini.";
        return "**Pemakaian Aplikasi Teratas (Shizuku Live):**\n" + String.join("\n", seen.values());
    }

    private static String formatColonOrDotDuration(String rawDur) {
        if (rawDur == null || rawDur.trim().isEmpty()) return "";
        try {
            String[] p = rawDur.trim().split("[:.]");
            if (p.length >= 3) return Integer.parseInt(p[0]) + " jam " + Integer.parseInt(p[1]) + " mnt";
            if (p.length == 2) return Integer.parseInt(p[0]) + " mnt " + Integer.parseInt(p[1]) + " dtk";
        } catch (NumberFormatException ignored) {
        }
        return rawDur;
    }

    public void openPermissionScreen(String kind) {
        try {
            Intent i;
            switch (kind == null ? "" : kind) {
                case "accessibility":
                    i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
                    break;
                case "overlay":
                    i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + context.getPackageName()));
                    break;
                case "app_notifications":
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.getPackageName());
                    } else {
                        i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.getPackageName()));
                    }
                    break;
                case "notifications":
                    i = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
                    break;
                case "write_settings":
                    i = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + context.getPackageName()));
                    break;
                case "usage":
                    i = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
                    break;
                case "files":
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:" + context.getPackageName()));
                    } else {
                        i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.getPackageName()));
                    }
                    break;
                default:
                    i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.getPackageName()));
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
        } catch (Throwable e) {
            Intent fallback = new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(fallback);
        }
    }

    public String cleanSystemCaches() {
        return runUnifiedCacheCleanup(false);
    }

    private static final class CachedAppEntry {
        final String pkg;
        final String label;
        final long cacheMb;

        CachedAppEntry(String pkg, String label, long cacheMb) {
            this.pkg = pkg;
            this.label = label;
            this.cacheMb = cacheMb;
        }
    }

    private static final class JunkCleanStats {
        long thumbBytes;
        int thumbFiles;
        long recyclerBytes;
        int recyclerFiles;
        long tempBytes;
        int tempFiles;

        long totalBytes() {
            return thumbBytes + recyclerBytes + tempBytes;
        }

        int totalFiles() {
            return thumbFiles + recyclerFiles + tempFiles;
        }
    }

    private long deleteDirectoryContentsBytes(File dir, int maxDepth, int[] deletedCountOut) {
        if (dir == null || !dir.exists() || maxDepth < 0) return 0L;
        File[] children = dir.listFiles();
        if (children == null) return 0L;
        long freed = 0L;
        for (File f : children) {
            if (f.isDirectory()) {
                freed += deleteDirectoryContentsBytes(f, maxDepth - 1, deletedCountOut);
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            } else {
                long sz = Math.max(0L, f.length());
                if (f.delete()) {
                    freed += sz;
                    if (deletedCountOut != null && deletedCountOut.length > 0) {
                        deletedCountOut[0]++;
                    }
                }
            }
        }
        return freed;
    }

    private JunkCleanStats cleanStorageJunkDirect(boolean deepMode) {
        JunkCleanStats stats = new JunkCleanStats();
        try {
            File extRoot = Environment.getExternalStorageDirectory();
            if (extRoot == null || !extRoot.canRead()) return stats;

            String[] thumbDirs = {
                    "Pictures/.thumbnails",
                    "Movies/.thumbnails",
                    "DCIM/.thumbnails",
                    "Music/.thumbnails"
            };
            for (String rel : thumbDirs) {
                File td = new File(extRoot, rel);
                if (td.exists() && td.isDirectory()) {
                    int[] cnt = new int[1];
                    stats.thumbBytes += deleteDirectoryContentsBytes(td, 2, cnt);
                    stats.thumbFiles += cnt[0];
                }
            }

            String[] recyclerDirs = {
                    ".FileManagerRecycler",
                    "Download/.FileManagerRecycler",
                    "Movies/.FileManagerRecycler",
                    "Pictures/.FileManagerRecycler",
                    "DCIM/.FileManagerRecycler",
                    "Documents/.FileManagerRecycler",
                    ".tmp",
                    ".sstmp",
                    ".Trash",
                    ".Recycle"
            };
            for (String rel : recyclerDirs) {
                File rd = new File(extRoot, rel);
                if (rd.exists() && rd.isDirectory()) {
                    int[] cnt = new int[1];
                    stats.recyclerBytes += deleteDirectoryContentsBytes(rd, 3, cnt);
                    stats.recyclerFiles += cnt[0];
                }
            }

            // Also scan top-level root & main folders for matching recycler dirs or *_temp / *.tmp junk
            File[] rootChildren = extRoot.listFiles();
            if (rootChildren != null) {
                for (File top : rootChildren) {
                    if (top.isDirectory() && GodmodeEngine.isExpendableJunkDirName(top.getName())) {
                        int[] cnt = new int[1];
                        stats.recyclerBytes += deleteDirectoryContentsBytes(top, 3, cnt);
                        stats.recyclerFiles += cnt[0];
                    } else if (top.isFile() && GodmodeEngine.isExpendableJunkFileName(top.getName(), deepMode)) {
                        long sz = Math.max(0L, top.length());
                        if (top.delete()) {
                            stats.tempBytes += sz;
                            stats.tempFiles++;
                        }
                    }
                }
            }

            String[] scanDirs = {"Download", "Documents", "Movies", "Pictures"};
            for (String rel : scanDirs) {
                File sd = new File(extRoot, rel);
                File[] files = sd.exists() ? sd.listFiles() : null;
                if (files == null) continue;
                for (File f : files) {
                    if (f.isDirectory() && GodmodeEngine.isExpendableJunkDirName(f.getName())) {
                        int[] cnt = new int[1];
                        stats.recyclerBytes += deleteDirectoryContentsBytes(f, 3, cnt);
                        stats.recyclerFiles += cnt[0];
                    } else if (f.isFile() && GodmodeEngine.isExpendableJunkFileName(f.getName(), deepMode)) {
                        long sz = Math.max(0L, f.length());
                        if (f.delete()) {
                            stats.tempBytes += sz;
                            stats.tempFiles++;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return stats;
    }

    private List<CachedAppEntry> queryTopCachedApps(int limit, long minCacheMb) {
        List<CachedAppEntry> result = new ArrayList<>();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return result;
        boolean ssmQueried = false;
        try {
            StorageStatsManager ssm = (StorageStatsManager) context.getSystemService(Context.STORAGE_STATS_SERVICE);
            PackageManager pm = context.getPackageManager();
            if (ssm != null && pm != null) {
                List<ApplicationInfo> apps = pm.getInstalledApplications(0);
                String selfPkg = context.getPackageName();
                for (ApplicationInfo app : apps) {
                    if (app == null || selfPkg.equals(app.packageName)) continue;
                    boolean isUserOrLaunchable = (app.flags & ApplicationInfo.FLAG_SYSTEM) == 0
                            || pm.getLaunchIntentForPackage(app.packageName) != null;
                    if (!isUserOrLaunchable) continue;
                    try {
                        StorageStats stats = ssm.queryStatsForPackage(app.storageUuid, app.packageName, Process.myUserHandle());
                        ssmQueried = true;
                        long cacheMb = stats.getCacheBytes() / (1024L * 1024L);
                        if (cacheMb >= minCacheMb) {
                            CharSequence lbl = app.loadLabel(pm);
                            String cleanLbl = lbl != null ? lbl.toString().trim() : app.packageName;
                            result.add(new CachedAppEntry(app.packageName, cleanLbl, cacheMb));
                        }
                    } catch (Throwable ignored) {
                    }
                }
                Collections.sort(result, (a, b) -> Long.compare(b.cacheMb, a.cacheMb));
                if (result.size() > limit) {
                    return new ArrayList<>(result.subList(0, limit));
                }
            }
        } catch (Throwable ignored) {
        }
        if (!ssmQueried && result.isEmpty()) {
            try {
                PackageManager pm = context.getPackageManager();
                String[] commonHeavy = {
                        "com.brave.browser", "com.android.chrome", "com.google.android.youtube",
                        "com.whatsapp", "com.instagram.android", "com.zhiliaoapp.musically",
                        "com.garena.game.df", "com.mobile.legends"
                };
                for (String pkg : commonHeavy) {
                    if (result.size() >= limit) break;
                    if (pm != null && pm.getLaunchIntentForPackage(pkg) != null) {
                        ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                        String lbl = ai.loadLabel(pm).toString().trim();
                        result.add(new CachedAppEntry(pkg, lbl.isEmpty() ? pkg : lbl, 0L));
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return result;
    }

    private List<String> clearAppCachesViaAccessibility(List<CachedAppEntry> targets) {
        List<String> cleaned = new ArrayList<>();
        GeanzAccessibilityService acc = GeanzAccessibilityService.getInstance();
        if (acc == null || targets == null || targets.isEmpty()) return cleaned;
        try {
            for (CachedAppEntry item : targets) {
                if (Thread.currentThread().isInterrupted()) break;
                Intent appInfo = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", item.pkg, null));
                appInfo.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                context.startActivity(appInfo);

                boolean enteredStorage = false;
                for (int w = 0; w < 8; w++) {
                    Thread.sleep(190L);
                    if (acc.clickFirstButtonMatching(
                            "Penggunaan penyimpanan", "Penyimpanan & cache", "Penyimpanan",
                            "Storage usage", "Storage & cache", "Storage")) {
                        enteredStorage = true;
                        break;
                    }
                }
                if (!enteredStorage) continue;

                for (int w = 0; w < 7; w++) {
                    Thread.sleep(180L);
                    if (acc.clickClearCacheSafeButton()) {
                        cleaned.add(item.cacheMb > 0 ? (item.label + " (~" + item.cacheMb + " MB)") : item.label);
                        Thread.sleep(190L);
                        break;
                    }
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {
        } finally {
            try {
                Intent back = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
                if (back != null) {
                    back.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    context.startActivity(back);
                }
            } catch (Throwable ignored) {
            }
        }
        return cleaned;
    }

    private String runUnifiedCacheCleanup(boolean deepMode) {
        long ramBefore = getAvailRamMb();
        long storeBefore = getFreeStorageMb();
        clearLocalAppCache(context.getCacheDir());
        clearLocalAppCache(context.getExternalCacheDir());
        JunkCleanStats junkStats = cleanStorageJunkDirect(deepMode);
        System.gc();

        boolean shizukuOk = false;
        if (shizukuBridge != null && shizukuBridge.hasPermission()) {
            String shCmd = deepMode
                    ? "pm trim-caches 4096G; am kill-all; rm -rf /sdcard/.FileManagerRecycler/* /sdcard/.tmp/* /sdcard/.sstmp/* /data/local/tmp/geanz_ui.xml /data/local/tmp/geanz_shot.png"
                    : "pm trim-caches 4096G";
            ShizukuBridge.ShellResult res = shizukuBridge.exec(shCmd, 15);
            shizukuOk = res.ok;
            if (shizukuOk && deepMode) {
                cleanTempExtensionsViaShizuku("/sdcard/Download");
                cleanTempExtensionsViaShizuku("/sdcard/Documents");
            }
        }

        List<String> accCleaned = Collections.emptyList();
        boolean accLive = GeanzAccessibilityService.getInstance() != null;
        if (!shizukuOk && accLive) {
            List<CachedAppEntry> heavyApps = queryTopCachedApps(deepMode ? 5 : 3, deepMode ? 8L : 14L);
            if (!heavyApps.isEmpty()) {
                accCleaned = clearAppCachesViaAccessibility(heavyApps);
            }
        }

        try { Thread.sleep(220L); } catch (InterruptedException ignored) {}
        long ramAfter = getAvailRamMb();
        long storeAfter = getFreeStorageMb();
        long ramDelta = Math.max(0L, ramAfter - ramBefore);
        long storeDelta = Math.max(0L, storeAfter - storeBefore);
        long thumbMb = Math.max(0L, (junkStats.thumbBytes + junkStats.tempBytes) / (1024L * 1024L));
        long reportedFreedMb = Math.max(storeDelta, Math.max(0L, junkStats.totalBytes() / (1024L * 1024L)));

        StringBuilder out = new StringBuilder();
        out.append(shizukuOk
                ? "### Pembersihan Menyeluruh Selesai (Shizuku + Storage)\n"
                : "### Pembersihan Penuh HP Selesai\n");
        if (junkStats.recyclerFiles > 0) {
            out.append("- **Sampah File Manager Recycler & Temp Dir**: **")
                    .append(formatBytes(junkStats.recyclerBytes))
                    .append("** (").append(junkStats.recyclerFiles).append(" file dihapus)\n");
        }
        if (junkStats.thumbFiles > 0 || junkStats.tempFiles > 0) {
            out.append("- **Thumbnail & File Temp/Sampah (`.tmp`/`*_temp`)**: **")
                    .append(formatBytes(junkStats.thumbBytes + junkStats.tempBytes))
                    .append("** (").append(junkStats.thumbFiles + junkStats.tempFiles).append(" file dihapus)\n");
        }
        if (junkStats.totalFiles() == 0) {
            out.append("- **Sampah Recycler & Temp Storage**: bersih (+" + thumbMb + " MB)\n");
        }
        if (shizukuOk) {
            out.append("- **Cache sistem seluruh app**: di-trim via Shizuku `pm trim-caches`"
                    + (deepMode ? " + pembersihan proses background" : "") + "\n");
        } else if (!accCleaned.isEmpty()) {
            out.append("- **Cache aplikasi dibersihkan via Aksesibilitas**: ")
                    .append(String.join(", ", accCleaned)).append('\n');
        } else if (accLive) {
            out.append("- **Cache aplikasi berat**: tidak ada app dengan cache >= ")
                    .append(deepMode ? 8 : 14).append(" MB tersisa.\n");
        } else {
            out.append("- **Catatan cache aplikasi lain**: Shizuku/Aksesibilitas sedang nonaktif (hanya file sampah storage yang dihapus).\n");
        }
        out.append("- **RAM Bebas**: ").append(ramBefore).append(" MB -> **").append(ramAfter)
                .append(" MB** (+").append(ramDelta).append(" MB)\n");
        out.append("- **Ruang Penyimpanan**: ").append(storeBefore).append(" MB -> **").append(storeAfter)
                .append(" MB** (+").append(reportedFreedMb).append(" MB terbebas)");
        return out.toString();
    }

    public String listTopRunningApps() {
        if (shizukuBridge == null) return "Shizuku belum siap.";
        ShizukuBridge.ShellResult memRes = shizukuBridge.exec("dumpsys meminfo", 8);
        ShizukuBridge.ShellResult psRes = shizukuBridge.exec("ps -eo %cpu,rss,name --sort=-rss", 6);
        StringBuilder out = new StringBuilder();
        if (memRes.ok && !memRes.output.isEmpty()) {
            for (String ln : memRes.output.split("\\n")) {
                if (ln.contains("Total RAM:") || ln.contains("Free RAM:")
                        || ln.contains("Used RAM:") || ln.contains("Lost RAM:")) {
                    out.append(ln.trim()).append('\n');
                }
            }
        }
        if (psRes.ok && !psRes.output.isEmpty()) {
            String[] lines = psRes.output.split("\\n");
            for (int i = 0; i < Math.min(12, lines.length); i++) {
                out.append(lines[i]).append('\n');
            }
        }
        if (out.length() == 0) return memRes.ok ? psRes.output : memRes.output;
        return "**Proses & Memori Teratas (Shizuku Live):**\n```\n" + out.toString().trim() + "\n```";
    }

    public String forceStopAppByQuery(String appQuery) {
        String q = (appQuery == null ? "" : appQuery).trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return "Sebutkan nama aplikasi yang ingin ditutup paksa.";
        if ("all".equals(q) || "all_apps".equals(q) || "semua".equals(q)
                || "semua aplikasi".equals(q) || "recent".equals(q) || "recents".equals(q)) {
            return closeAllOpenApps();
        }
        if (shizukuBridge == null) return "Shizuku belum siap.";

        String pkg = APP_ALIASES.get(q);
        String resolvedLabel = appQuery.trim();
        PackageManager pm = context.getPackageManager();
        if (pkg == null) {
            Intent main = new Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> apps = pm.queryIntentActivities(main, 0);
            int bestScore = 0;
            for (ResolveInfo ri : apps) {
                String label = ri.loadLabel(pm).toString();
                String lowLabel = label.toLowerCase(Locale.ROOT);
                String p = ri.activityInfo.packageName;
                int score = lowLabel.equals(q) ? 100 : (lowLabel.contains(q) ? 70 : (p.toLowerCase(Locale.ROOT).contains(q) ? 45 : 0));
                if (score > bestScore) {
                    bestScore = score;
                    pkg = p;
                    resolvedLabel = label;
                }
            }
        }
        if (pkg == null) return "Aplikasi '" + appQuery.trim() + "' tidak ditemukan.";
        if ("id.geanz.assistant".equals(pkg) || "com.android.systemui".equals(pkg) || "moe.shizuku.privileged.api".equals(pkg)) {
            return "Menolak menutup paksa paket inti sistem (" + pkg + ").";
        }
        ShizukuBridge.ShellResult res = shizukuBridge.exec("am force-stop " + pkg, 8);
        return res.ok ? ("Aplikasi **" + resolvedLabel + "** (`" + pkg + "`) dihentikan paksa via Shizuku.") : res.output;
    }

    public String captureScreenAnyJpegBase64() {
        return captureScreenAnyJpegBase64(1080, 76);
    }

    public String captureScreenAnyJpegBase64(int maxDim, int quality) {
        GeanzAccessibilityService a11y = GeanzAccessibilityService.getInstance();
        if (a11y != null) {
            String viaA11y = a11y.captureScreenJpegBase64(maxDim, quality);
            if (!viaA11y.isEmpty()) return viaA11y;
        }
        return captureScreenJpegBase64(maxDim, quality);
    }

    public String captureScreenJpegBase64() {
        return captureScreenJpegBase64(1080, 78);
    }

    public String captureScreenJpegBase64(int maxDim, int quality) {
        if (shizukuBridge == null || !shizukuBridge.hasPermission()) return "";
        byte[] raw = shizukuBridge.captureScreenPng();
        if (raw.length < 256) return "";
        // Zero-redecode fast path: GeanzShellService already emits a scaled compact JPEG when raw capture succeeds.
        boolean alreadyJpeg = (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xD8;
        if (alreadyJpeg && maxDim >= 1024 && quality >= 65 && quality <= 85 && raw.length <= 320_000) {
            return Base64.encodeToString(raw, Base64.NO_WRAP);
        }
        Bitmap orig = BitmapFactory.decodeByteArray(raw, 0, raw.length);
        if (orig == null) return "";
        try {
            int clampedMax = Math.max(480, Math.min(1440, maxDim));
            int clampedQual = Math.max(45, Math.min(95, quality));
            Bitmap scaled = orig;
            if (orig.getWidth() > clampedMax || orig.getHeight() > clampedMax) {
                float r = Math.min((float) clampedMax / orig.getWidth(), (float) clampedMax / orig.getHeight());
                scaled = Bitmap.createScaledBitmap(orig,
                        Math.max(1, Math.round(orig.getWidth() * r)),
                        Math.max(1, Math.round(orig.getHeight() * r)),
                        true);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, clampedQual, bos);
            if (scaled != orig) scaled.recycle();
            orig.recycle();
            return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable e) {
            return "";
        }
    }

    public ShizukuUiTree.DumpResult dumpShizukuUiTree(int maxChars) {
        if (shizukuBridge == null || !shizukuBridge.hasPermission()) {
            return new ShizukuUiTree.DumpResult("", "", java.util.Collections.emptyList());
        }
        ShizukuBridge.ShellResult dumpRes = shizukuBridge.exec(
                "uiautomator dump --compressed /data/local/tmp/geanz_ui.xml", 6
        );
        if (!dumpRes.ok) {
            dumpRes = shizukuBridge.exec("uiautomator dump /data/local/tmp/geanz_ui.xml", 6);
        }
        ShizukuBridge.ShellResult res = shizukuBridge.exec("cat /data/local/tmp/geanz_ui.xml", 4);
        shizukuBridge.exec("rm -f /data/local/tmp/geanz_ui.xml", 3);
        if (!res.ok || res.output == null || !res.output.contains("<node")) {
            return new ShizukuUiTree.DumpResult("", "", java.util.Collections.emptyList());
        }
        return ShizukuUiTree.parse(res.output, maxChars);
    }

    /** Returns foreground package via fast Accessibility service first, then Shizuku fallback. */
    public String getCurrentAppPackage() {
        GeanzAccessibilityService a11y = GeanzAccessibilityService.getInstance();
        if (a11y != null) {
            String pkg = a11y.getActivePackage();
            if (pkg != null && !pkg.trim().isEmpty()) {
                return pkg.trim();
            }
        }
        return getTopPackageViaShizuku();
    }

    /** Fast non-destructive package query via Shizuku without shell pipes/redirection. */
    public String getTopPackageViaShizuku() {
        if (shizukuBridge == null || !shizukuBridge.hasPermission()) return "";
        java.util.regex.Pattern pkgPat = java.util.regex.Pattern
                .compile("([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)/[a-zA-Z0-9_.$]+");
        // Hardware-measured on Android 15 RMX3661: `dumpsys activity activities` (~179ms) is >2x faster than `window windows` (~401ms).
        ShizukuBridge.ShellResult actRes = shizukuBridge.exec("dumpsys activity activities", 3);
        if (actRes.ok && actRes.output != null) {
            for (String ln : actRes.output.split("\\n")) {
                if (ln.contains("topResumedActivity") || ln.contains("mResumedActivity") || ln.contains("ResumedActivity")) {
                    java.util.regex.Matcher m = pkgPat.matcher(ln);
                    if (m.find()) return m.group(1);
                }
            }
        }
        ShizukuBridge.ShellResult winRes = shizukuBridge.exec("dumpsys window windows", 4);
        if (winRes.ok && winRes.output != null) {
            for (String ln : winRes.output.split("\\n")) {
                if (ln.contains("mCurrentFocus") || ln.contains("mFocusedApp")) {
                    java.util.regex.Matcher m = pkgPat.matcher(ln);
                    if (m.find()) return m.group(1);
                }
            }
        }
        return "";
    }

    public String learnDeviceEcosystem() {
        PackageManager pm = context.getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = pm.queryIntentActivities(main, 0);

        List<String> socialAndChat = new ArrayList<>();
        List<String> gamesAndMedia = new ArrayList<>();
        List<String> toolsAndAi = new ArrayList<>();
        java.util.Set<String> seenPkgs = new java.util.HashSet<>();

        for (ResolveInfo ri : apps) {
            String pkg = ri.activityInfo == null ? "" : ri.activityInfo.packageName;
            if (pkg.isEmpty() || !seenPkgs.add(pkg)) continue;
            String label = ri.loadLabel(pm).toString().replace('\n', ' ').trim();
            String low = (label + " " + pkg).toLowerCase(Locale.ROOT);
            if (low.contains("whatsapp") || low.contains("telegram") || low.contains("instagram")
                    || low.contains("tiktok") || low.contains("discord") || low.contains("gmail")) {
                socialAndChat.add(label + " (`" + pkg + "`)");
            } else if (low.contains("game") || low.contains("rubik") || low.contains("cube")
                    || low.contains("ronin") || low.contains("youtube") || low.contains("spotify")
                    || low.contains("netflix") || low.contains("pubg") || low.contains("mobilelegends")) {
                gamesAndMedia.add(label + " (`" + pkg + "`)");
            } else if (low.contains("geanz") || low.contains("gpt") || low.contains("claude")
                    || low.contains("perplexity") || low.contains("shizuku") || low.contains("termux")
                    || low.contains("chrome") || low.contains("brave") || low.contains("canta")
                    || low.contains("hail") || low.contains("app manager")) {
                toolsAndAi.add(label + " (`" + pkg + "`)");
            }
        }

        android.util.DisplayMetrics dm = context.getResources().getDisplayMetrics();
        boolean a11yOk = GeanzAccessibilityService.isActive(context);
        boolean notifOk = GeanzNotificationService.isConnected(context);
        boolean shizukuOk = shizukuBridge != null && shizukuBridge.hasPermission();

        StringBuilder sb = new StringBuilder();
        sb.append("### Pemetaan Perangkat & Ekosistem Selesai\n");
        sb.append("- **Perangkat:** ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
                .append(" (Android ").append(Build.VERSION.RELEASE)
                .append(", Layar ").append(dm.widthPixels).append("x").append(dm.heightPixels).append(")\n");
        sb.append("- **Total App Launcher:** ").append(seenPkgs.size()).append(" aplikasi terdeteksi\n");
        sb.append("- **Jalur Kontrol:** Shizuku=").append(shizukuOk ? "Aktif" : "Mati")
                .append(", Aksesibilitas=").append(a11yOk ? "Aktif" : "Mati")
                .append(", Notifikasi=").append(notifOk ? "Aktif" : "Mati")
                .append(", Semua File=").append(hasAllFilesPermission() ? "Aktif" : "Mati").append("\n\n");
        if (!toolsAndAi.isEmpty()) {
            sb.append("**Produktivitas, AI & Sistem:** ").append(joinTruncated(toolsAndAi, 10)).append("\n");
        }
        if (!gamesAndMedia.isEmpty()) {
            sb.append("**Game & Hiburan:** ").append(joinTruncated(gamesAndMedia, 10)).append("\n");
        }
        if (!socialAndChat.isEmpty()) {
            sb.append("**Komunikasi & Sosial:** ").append(joinTruncated(socialAndChat, 10)).append("\n");
        }
        sb.append("\nProfil perangkat dan daftar aplikasi sudah dipelajari & disimpan ke Memori agar perintah buka/scroll/otomasi lebih cepat dan tepat.");
        return sb.toString().trim();
    }

    private static String joinTruncated(List<String> items, int cap) {
        int n = Math.min(cap, items.size());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(", ");
            sb.append(items.get(i));
        }
        if (items.size() > cap) sb.append(" (+" + (items.size() - cap) + " lagi)");
        return sb.toString();
    }

    private long getAvailRamMb() {
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                return mi.availMem / (1024L * 1024L);
            }
        } catch (Throwable ignored) {}
        return 0L;
    }

    private long getFreeStorageMb() {
        try {
            StatFs sf = new StatFs(Environment.getDataDirectory().getPath());
            return sf.getAvailableBytes() / (1024L * 1024L);
        } catch (Throwable ignored) {}
        return 0L;
    }

    private void clearLocalAppCache(File dir) {
        if (dir == null || !dir.exists()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            if (f.isDirectory()) {
                clearLocalAppCache(f);
            }
            if (f.getName().endsWith(".tmp") || f.getName().endsWith(".log") || !f.getPath().contains("models")) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    public String applyPerformanceMode(String modeRaw) {
        String m = (modeRaw == null ? "dewa" : modeRaw.trim().toLowerCase(Locale.ROOT));
        if (m.contains("game") || m.contains("gaming") || m.contains("turbo")) {
            m = "gaming";
        } else if (m.contains("hemat") || m.contains("saver") || m.contains("irit")) {
            m = "hemat";
        } else if (m.contains("normal") || m.contains("standar") || m.contains("reset") || m.contains("seimbang")) {
            m = "normal";
        } else {
            m = "dewa";
        }

        long ramBefore = getAvailRamMb();
        long storeBefore = getFreeStorageMb();
        boolean hasShizuku = shizukuBridge != null && shizukuBridge.hasPermission();

        if (!hasShizuku) {
            if ("hemat".equals(m)) {
                setBrightnessPercent("38");
                openSystemPanel("battery");
                return "Kecerahan diturunkan ke 38% & panel Baterai dibuka. Aktifkan **Shizuku** agar Mode Hemat mengubah refresh rate 60Hz dan low-power penuh.";
            }
            setBrightnessPercent("gaming".equals(m) ? "82" : "75");
            return "Shizuku belum aktif: kecerahan sudah disetel, tetapi penguncian 120Hz, skala animasi 0.25x, dan pembersihan RAM butuh **Shizuku** aktif.";
        }

        StringBuilder cmd = new StringBuilder();
        String desc;
        switch (m) {
            case "gaming":
                cmd.append("settings put system peak_refresh_rate 120.0; ")
                        .append("settings put system min_refresh_rate 120.0; ")
                        .append("settings put system user_refresh_rate 120; ")
                        .append("settings put secure min_refresh_rate 120.0; ")
                        .append("settings put secure peak_refresh_rate 120.0; ")
                        .append("settings put secure oplus_customize_screen_refresh_rate 3; ")
                        .append("settings put secure refresh_rate_mode 2; ")
                        .append("settings put global window_animation_scale 0.25; ")
                        .append("settings put global transition_animation_scale 0.25; ")
                        .append("settings put global animator_duration_scale 0.25; ")
                        .append("settings put global cached_apps_freezer enabled; ")
                        .append("settings put global low_power 0; ")
                        .append("cmd notification set_dnd priority; ")
                        .append("am kill-all; pm trim-caches 4096G");
                setBrightnessPercent("82");
                desc = "Layar dikunci **120Hz**, animasi **0.25x** responsif, DND Prioritas aktif, RAM & cache dibersihkan, kecerahan **82%**.";
                break;
            case "hemat":
                cmd.append("settings put system peak_refresh_rate 60.0; ")
                        .append("settings put system min_refresh_rate 60.0; ")
                        .append("settings put system user_refresh_rate 60; ")
                        .append("settings put secure min_refresh_rate 60.0; ")
                        .append("settings put secure peak_refresh_rate 60.0; ")
                        .append("settings put secure oplus_customize_screen_refresh_rate 2; ")
                        .append("settings put secure refresh_rate_mode 0; ")
                        .append("settings put global window_animation_scale 0.5; ")
                        .append("settings put global transition_animation_scale 0.5; ")
                        .append("settings put global animator_duration_scale 0.5; ")
                        .append("settings put global low_power 1; ")
                        .append("cmd notification set_dnd off");
                setBrightnessPercent("38");
                desc = "Layar **60Hz** hemat daya, mode Hemat Daya aktif, kecerahan **38%**.";
                break;
            case "normal":
                cmd.append("settings put system min_refresh_rate 0.0; ")
                        .append("settings put system peak_refresh_rate 120.0; ")
                        .append("settings put system user_refresh_rate 120; ")
                        .append("settings put secure oplus_customize_screen_refresh_rate 3; ")
                        .append("settings put secure refresh_rate_mode 2; ")
                        .append("settings put global window_animation_scale 0.5; ")
                        .append("settings put global transition_animation_scale 0.5; ")
                        .append("settings put global animator_duration_scale 0.5; ")
                        .append("settings put global low_power 0; ")
                        .append("cmd notification set_dnd off");
                desc = "Refresh rate adaptif hingga **120Hz**, skala animasi **0.5x**, Hemat Daya & DND dimatikan.";
                break;
            case "dewa":
            default:
                cmd.append("settings put system peak_refresh_rate 120.0; ")
                        .append("settings put system min_refresh_rate 120.0; ")
                        .append("settings put system user_refresh_rate 120; ")
                        .append("settings put secure min_refresh_rate 120.0; ")
                        .append("settings put secure peak_refresh_rate 120.0; ")
                        .append("settings put secure oplus_customize_screen_refresh_rate 3; ")
                        .append("settings put secure refresh_rate_mode 2; ")
                        .append("settings put global window_animation_scale 0.25; ")
                        .append("settings put global transition_animation_scale 0.25; ")
                        .append("settings put global animator_duration_scale 0.25; ")
                        .append("settings put global cached_apps_freezer enabled; ")
                        .append("settings put global low_power 0; ")
                        .append("am kill-all; pm trim-caches 4096G");
                desc = "Layar dikunci **120Hz Smooth**, animasi super cepat **0.25x**, freezer app aktif, proses latar dibersihkan & cache sistem di-trim.";
                break;
        }

        shizukuBridge.exec(cmd.toString(), 18);
        try { Thread.sleep(250L); } catch (InterruptedException ignored) {}
        long ramAfter = getAvailRamMb();
        long storeAfter = getFreeStorageMb();
        long ramDelta = Math.max(0L, ramAfter - ramBefore);
        long storeDelta = Math.max(0L, storeAfter - storeBefore);
        String title = m.equals("dewa") ? "Dewa (Smooth 120Hz)"
                : (m.equals("gaming") ? "Gaming Pro"
                : (m.equals("hemat") ? "Hemat Baterai" : "Normal Seimbang"));
        return "Mode **" + title + "** diaktifkan!\n- " + desc
                + "\n- RAM bebas: **" + ramAfter + " MB** (+" + ramDelta + " MB)"
                + "\n- Ruang penyimpanan bebas: **" + storeAfter + " MB** (+" + storeDelta + " MB)";
    }

    public String deepCleanPhone() {
        return runUnifiedCacheCleanup(true);
    }

    /** Closes all open/recent apps cleanly via Accessibility Recents (and Shizuku when ready) and verifies remaining cards. */
    public String closeAllOpenApps() {
        boolean hasShizuku = shizukuBridge != null && shizukuBridge.hasPermission();
        GeanzAccessibilityService acc = GeanzAccessibilityService.getInstance();
        if (!hasShizuku && acc == null) {
            return "Gagal menutup aplikasi terbuka: aktifkan **Pilot Kontrol Layar (Aksesibilitas)** atau **Shizuku** di tab **Setelan → Kontrol Penuh**.";
        }

        List<String> shizukuStopped = new ArrayList<>();
        if (hasShizuku) {
            shizukuStopped.addAll(forceStopRecentUserPackagesViaShizuku());
        }
        if (acc == null) {
            return shizukuStopped.isEmpty()
                    ? "Perintah `am kill-all` dijalankan via Shizuku, tetapi Aksesibilitas nonaktif sehingga kartu di Recent Apps tidak dapat diverifikasi visual."
                    : "Menghentikan **" + shizukuStopped.size() + " aplikasi** via Shizuku (" + String.join(", ", shizukuStopped) + ").";
        }

        long ramBefore = getAvailRamMb();
        List<String> beforeOtherNames = new ArrayList<>();
        List<String> afterOtherNames = new ArrayList<>();
        try {
            acc.performGlobalNav("recents");
            GeanzAccessibilityService.RecentsSnapshot initial = null;
            for (int attempt = 0; attempt < 7; attempt++) {
                Thread.sleep(210L);
                GeanzAccessibilityService.RecentsSnapshot snap = acc.inspectRecentsSnapshot();
                if (snap.inRecents) {
                    initial = snap;
                    if (!snap.cards.isEmpty() || snap.hasClearAllButton || attempt >= 3) break;
                }
            }
            if (initial == null || !initial.inRecents) {
                return shizukuStopped.isEmpty()
                        ? "Gagal membuka layar Recent Apps untuk menutup aplikasi."
                        : "Menghentikan **" + shizukuStopped.size() + " aplikasi** via Shizuku (" + String.join(", ", shizukuStopped) + "), gagal verifikasi layar Recent Apps.";
            }

            beforeOtherNames.addAll(extractOtherRecentsNames(initial.cards));
            if (beforeOtherNames.isEmpty()) {
                return shizukuStopped.isEmpty()
                        ? "Tidak ada aplikasi lain yang sedang terbuka di Recent Apps."
                        : "Menghentikan **" + shizukuStopped.size() + " aplikasi** via Shizuku (" + String.join(", ", shizukuStopped) + "); Recent Apps sudah kosong.";
            }

            if (initial.hasClearAllButton) {
                acc.clickRecentsClearAllButton();
                Thread.sleep(900L);
            }

            GeanzAccessibilityService.RecentsSnapshot postClear = acc.inspectRecentsSnapshot();
            if (!postClear.inRecents) {
                acc.performGlobalNav("recents");
                for (int w = 0; w < 5; w++) {
                    Thread.sleep(200L);
                    GeanzAccessibilityService.RecentsSnapshot s2 = acc.inspectRecentsSnapshot();
                    if (s2.inRecents) {
                        postClear = s2;
                        break;
                    }
                }
            }

            // Fallback: swipe away any remaining non-GEANZ cards one-by-one (up to 6 attempts)
            for (int sw = 0; sw < 6 && postClear.inRecents; sw++) {
                GeanzAccessibilityService.RecentsTaskCard swipeTarget = findNextClosableCard(postClear.cards);
                if (swipeTarget == null) break;
                int[] sz = acc.getLiveDisplaySize();
                int cx = Math.max(120, Math.min(sz[0] - 120, swipeTarget.bounds.centerX()));
                int startY = Math.min(swipeTarget.bounds.bottom - 100, Math.round(sz[1] * 0.60f));
                int endY = Math.max(80, Math.round(sz[1] * 0.08f));
                acc.swipe(cx, Math.max(startY, Math.round(sz[1] * 0.45f)), cx, endY, 240);
                Thread.sleep(420L);
                postClear = acc.inspectRecentsSnapshot();
                if (!postClear.inRecents) break;
            }

            if (postClear.inRecents) {
                afterOtherNames.addAll(extractOtherRecentsNames(postClear.cards));
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (Throwable ex) {
            return "Gagal menutup aplikasi di Recent Apps: " + ex.getMessage();
        } finally {
            try {
                Intent back = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
                if (back != null) {
                    back.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    context.startActivity(back);
                }
            } catch (Throwable ignored) {
            }
        }

        List<String> closedNames = computeClosedAppNames(beforeOtherNames, afterOtherNames);
        long ramAfter = getAvailRamMb();
        long ramDelta = Math.max(0L, ramAfter - ramBefore);
        String ramNote = " RAM bebas: **" + ramAfter + " MB**" + (ramDelta > 0 ? " (+" + ramDelta + " MB)." : ".");

        if (afterOtherNames.isEmpty()) {
            return "Berhasil menutup **" + beforeOtherNames.size() + " aplikasi** yang terbuka ("
                    + String.join(", ", beforeOtherNames) + ") dan terverifikasi Recent Apps sudah bersih." + ramNote;
        }
        if (!closedNames.isEmpty()) {
            return "Berhasil menutup **" + closedNames.size() + " aplikasi** (" + String.join(", ", closedNames)
                    + "), masih tersisa **" + afterOtherNames.size() + "** yang tertahan/terkunci di Recent Apps ("
                    + String.join(", ", afterOtherNames) + ")." + ramNote;
        }
        return "Gagal menutup aplikasi di Recent Apps: masih terbuka " + String.join(", ", afterOtherNames)
                + " (kemungkinan terkunci di layar Recent Apps).";
    }

    private List<String> forceStopRecentUserPackagesViaShizuku() {
        List<String> stopped = new ArrayList<>();
        if (shizukuBridge == null || !shizukuBridge.hasPermission()) return stopped;
        ShizukuBridge.ShellResult res = shizukuBridge.exec("dumpsys activity recents", 6);
        java.util.LinkedHashSet<String> pkgs = new java.util.LinkedHashSet<>();
        if (res.ok && res.output != null) {
            java.util.regex.Pattern p = java.util.regex.Pattern.compile("([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)/[a-zA-Z0-9_.$]+");
            for (String ln : res.output.split("\\n")) {
                if (!ln.contains("realActivity=") && !ln.contains("baseIntent=")) continue;
                java.util.regex.Matcher m = p.matcher(ln);
                if (!m.find()) continue;
                String pkg = m.group(1);
                String low = pkg.toLowerCase(Locale.ROOT);
                if (pkg.equals(context.getPackageName())
                        || low.contains("launcher") || low.contains("systemui")
                        || low.contains("shizuku") || low.contains("haseda.ronin")
                        || low.contains("settings") || low.contains("inputmethod") || low.contains("ime")) {
                    continue;
                }
                pkgs.add(pkg);
            }
        }
        if (!pkgs.isEmpty()) {
            StringBuilder cmd = new StringBuilder();
            for (String pkg : pkgs) {
                if (cmd.length() > 0) cmd.append("; ");
                cmd.append("am force-stop ").append(pkg);
                stopped.add(pkg);
                if (stopped.size() >= 12) break;
            }
            cmd.append("; am kill-all");
            shizukuBridge.exec(cmd.toString(), 10);
        } else {
            shizukuBridge.exec("am kill-all", 6);
        }
        return stopped;
    }

    private static boolean isSelfOrSystemRecentsTitle(String title) {
        if (title == null) return false;
        String low = title.trim().toLowerCase(Locale.ROOT);
        return low.contains("geanz") || low.equals("beranda") || low.equals("home")
                || low.contains("ronin") || low.contains("system launcher") || low.contains("peluncur");
    }

    private static List<String> extractOtherRecentsNames(List<GeanzAccessibilityService.RecentsTaskCard> cards) {
        List<String> names = new ArrayList<>();
        if (cards == null) return names;
        for (GeanzAccessibilityService.RecentsTaskCard c : cards) {
            if (c == null) continue;
            String t = c.title == null ? "" : c.title.trim();
            if (!t.isEmpty() && !isSelfOrSystemRecentsTitle(t)) {
                names.add(t);
            }
        }
        return names;
    }

    private static GeanzAccessibilityService.RecentsTaskCard findNextClosableCard(List<GeanzAccessibilityService.RecentsTaskCard> cards) {
        if (cards == null) return null;
        for (GeanzAccessibilityService.RecentsTaskCard c : cards) {
            if (c != null && !isSelfOrSystemRecentsTitle(c.title)) {
                return c;
            }
        }
        return null;
    }

    private static List<String> computeClosedAppNames(List<String> before, List<String> after) {
        List<String> afterPool = new ArrayList<>(after);
        List<String> closed = new ArrayList<>();
        for (String b : before) {
            if (!afterPool.remove(b)) {
                closed.add(b);
            }
        }
        return closed;
    }

    private void cleanTempExtensionsViaShizuku(String dirPath) {
        if (shizukuBridge == null || !shizukuBridge.hasPermission()) return;
        ShizukuBridge.ShellResult ls = shizukuBridge.exec("ls -1 \"" + dirPath + "\"", 6);
        if (!ls.ok || ls.output.isEmpty()) return;
        for (String line : ls.output.split("\\n")) {
            String f = line.trim();
            if (f.isEmpty() || f.contains("'") || f.contains("..")) continue;
            if (GodmodeEngine.isExpendableJunkFileName(f, true)) {
                shizukuBridge.exec("rm -f '" + dirPath + "/" + f + "'", 4);
            }
        }
    }

    public String applyDeviceSetting(String specRaw) {
        String spec = (specRaw == null ? "" : specRaw.trim().toLowerCase(Locale.ROOT));
        if (spec.isEmpty()) return "Sebutkan pengaturan yang ingin diubah (misal: rotasi, refresh rate 120Hz, timeout layar, DND, volume).";

        boolean hasShizuku = shizukuBridge != null && shizukuBridge.hasPermission();

        if ("screenshot_save".equals(spec)) {
            return saveScreenshotToGallery();
        }
        if (spec.startsWith("vol_")) {
            String[] parts = spec.split("_");
            if (parts.length >= 3) {
                int pct;
                try { pct = Math.max(0, Math.min(100, Integer.parseInt(parts[2]))); }
                catch (Exception e) { pct = 70; }
                AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
                if (am == null) return "AudioManager tidak tersedia.";
                int stream = AudioManager.STREAM_MUSIC;
                String label = "Media";
                if ("ring".equals(parts[1])) { stream = AudioManager.STREAM_RING; label = "Dering"; }
                else if ("alarm".equals(parts[1])) { stream = AudioManager.STREAM_ALARM; label = "Alarm"; }
                else if ("notif".equals(parts[1])) { stream = AudioManager.STREAM_NOTIFICATION; label = "Notifikasi"; }
                int max = am.getStreamMaxVolume(stream);
                int target = Math.max(0, Math.min(max, Math.round((pct / 100f) * max)));
                am.setStreamVolume(stream, target, 0);
                return "Volume **" + label + "** diatur ke **" + pct + "%** (" + target + "/" + max + ").";
            }
        }
        if ("rotasi_on".equals(spec) || "rotasi_off".equals(spec)) {
            int v = "rotasi_on".equals(spec) ? 1 : 0;
            if (Settings.System.canWrite(context)) {
                Settings.System.putInt(context.getContentResolver(), Settings.System.ACCELEROMETER_ROTATION, v);
                return "Rotasi layar otomatis **" + (v == 1 ? "diaktifkan" : "dimatikan") + "**.";
            }
            if (hasShizuku) {
                shizukuBridge.exec("settings put system accelerometer_rotation " + v, 6);
                return "Rotasi layar otomatis **" + (v == 1 ? "diaktifkan" : "dimatikan") + "** via Shizuku.";
            }
            openPermissionScreen("write_settings");
            return "Aktifkan izin Ubah Setelan Sistem atau Shizuku untuk mengubah rotasi otomatis.";
        }
        if ("autobright_on".equals(spec) || "autobright_off".equals(spec)) {
            int v = "autobright_on".equals(spec) ? 1 : 0;
            if (Settings.System.canWrite(context)) {
                Settings.System.putInt(context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE, v);
                return "Kecerahan otomatis **" + (v == 1 ? "diaktifkan" : "dimatikan") + "**.";
            }
            if (hasShizuku) {
                shizukuBridge.exec("settings put system screen_brightness_mode " + v, 6);
                return "Kecerahan otomatis **" + (v == 1 ? "diaktifkan" : "dimatikan") + "** via Shizuku.";
            }
            openPermissionScreen("write_settings");
            return "Aktifkan izin Ubah Setelan Sistem atau Shizuku untuk mengatur kecerahan otomatis.";
        }
        if (spec.startsWith("timeout_")) {
            int sec = 60;
            try { sec = Math.max(15, Math.min(1800, Integer.parseInt(spec.substring(8)))); } catch (Exception ignored) {}
            int ms = sec * 1000;
            if (Settings.System.canWrite(context)) {
                Settings.System.putInt(context.getContentResolver(), Settings.System.SCREEN_OFF_TIMEOUT, ms);
                return "Waktu layar mati otomatis diatur ke **" + sec + " detik**.";
            }
            if (hasShizuku) {
                shizukuBridge.exec("settings put system screen_off_timeout " + ms, 6);
                return "Waktu layar mati otomatis diatur ke **" + sec + " detik** via Shizuku.";
            }
            openPermissionScreen("write_settings");
            return "Aktifkan izin Ubah Setelan Sistem atau Shizuku untuk mengubah screen timeout.";
        }
        if ("dnd_on".equals(spec) || "dnd_off".equals(spec)) {
            if (!hasShizuku) return "Aktifkan **Shizuku** agar GEANZ dapat mengubah mode Jangan Ganggu otomatis.";
            boolean on = "dnd_on".equals(spec);
            shizukuBridge.exec("cmd notification set_dnd " + (on ? "priority" : "off"), 6);
            return "Mode Jangan Ganggu (DND) **" + (on ? "diaktifkan (Prioritas)" : "dimatikan") + "**.";
        }
        if (spec.startsWith("hz_")) {
            if (!hasShizuku) return "Aktifkan **Shizuku** untuk mengubah refresh rate layar.";
            int hz = 120;
            try { hz = Integer.parseInt(spec.substring(3)); } catch (Exception ignored) {}
            String oplusCode = hz <= 60 ? "2" : (hz <= 90 ? "1" : "3");
            String modeCode = hz <= 60 ? "0" : "2";
            shizukuBridge.exec(
                    "settings put system peak_refresh_rate " + hz + ".0; "
                            + "settings put system min_refresh_rate " + hz + ".0; "
                            + "settings put system user_refresh_rate " + hz + "; "
                            + "settings put secure min_refresh_rate " + hz + ".0; "
                            + "settings put secure peak_refresh_rate " + hz + ".0; "
                            + "settings put secure oplus_customize_screen_refresh_rate " + oplusCode + "; "
                            + "settings put secure refresh_rate_mode " + modeCode,
                    8);
            return "Refresh rate layar diatur ke **" + hz + " Hz** via Shizuku.";
        }
        if (spec.startsWith("anim_")) {
            if (!hasShizuku) return "Aktifkan **Shizuku** untuk mengubah kecepatan skala animasi sistem.";
            float scale = 0.5f;
            try { scale = Math.max(0f, Math.min(2f, Float.parseFloat(spec.substring(5)))); } catch (Exception ignored) {}
            String s = String.format(Locale.US, "%.2f", scale);
            shizukuBridge.exec(
                    "settings put global window_animation_scale " + s + "; "
                            + "settings put global transition_animation_scale " + s + "; "
                            + "settings put global animator_duration_scale " + s,
                    6);
            return "Skala animasi sistem (window/transisi/animator) diatur ke **" + s + "x**.";
        }
        return "Pengaturan '" + spec + "' tidak dikenali.";
    }

    private String saveScreenshotToGallery() {
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "GEANZ");
        if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        String baseName = "GEANZ_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());

        if (shizukuBridge != null && shizukuBridge.hasPermission()) {
            byte[] raw = shizukuBridge.captureScreenPng();
            if (raw != null && raw.length > 0) {
                boolean isJpeg = raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xD8;
                File outFile = new File(dir, baseName + (isJpeg ? ".jpg" : ".png"));
                String mime = isJpeg ? "image/jpeg" : "image/png";
                try (FileOutputStream fos = new FileOutputStream(outFile)) {
                    fos.write(raw);
                    fos.flush();
                    MediaScannerConnection.scanFile(context, new String[]{outFile.getAbsolutePath()}, new String[]{mime}, null);
                    return "Screenshot disimpan ke Galeri: `" + outFile.getAbsolutePath() + "`";
                } catch (Throwable ignored) {}
            }
        }
        String b64 = captureScreenAnyJpegBase64();
        if (!b64.isEmpty()) {
            String jpgName = "GEANZ_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".jpg";
            File jpgFile = new File(dir, jpgName);
            try (FileOutputStream fos = new FileOutputStream(jpgFile)) {
                byte[] jpg = Base64.decode(b64, Base64.DEFAULT);
                fos.write(jpg);
                fos.flush();
                MediaScannerConnection.scanFile(context, new String[]{jpgFile.getAbsolutePath()}, new String[]{"image/jpeg"}, null);
                return "Screenshot disimpan ke Galeri: `" + jpgFile.getAbsolutePath() + "`";
            } catch (Throwable ignored) {}
        }
        return "Gagal mengambil screenshot. Pastikan Shizuku atau Pilot Kontrol Layar aktif.";
    }

    public static final class VisionFrame {
        public final String base64;
        public final GameVisionAnalyzer.FrameInsight insight;
        public final int width;
        public final int height;
        public final long dHash;

        public VisionFrame(String base64, GameVisionAnalyzer.FrameInsight insight, int width, int height) {
            this(base64, insight, width, height, 0L);
        }

        public VisionFrame(String base64, GameVisionAnalyzer.FrameInsight insight, int width, int height, long dHash) {
            this.base64 = base64 == null ? "" : base64;
            this.insight = insight;
            this.width = width;
            this.height = height;
            this.dHash = dHash;
        }
    }

    /** Zero-cost instant clock/date string on device (Tier 0, 0ms). */
    public String getLocalClockSummary() {
        SimpleDateFormat fmt = new SimpleDateFormat("EEEE, dd MMMM yyyy · HH:mm:ss", new Locale("id", "ID"));
        return "Sekarang pukul **" + fmt.format(new Date()) + "**.";
    }

    /** Temporarily disables UI transitions via Shizuku so autonomous UI actions never stall 400ms/screen. */
    public void setFastAgentAnimations(boolean enable) {
        if (shizukuBridge == null || !shizukuBridge.hasPermission()) return;
        String scale = enable ? "0.0" : "0.25";
        shizukuBridge.exec(
                "settings put global window_animation_scale " + scale + "; "
                        + "settings put global transition_animation_scale " + scale + "; "
                        + "settings put global animator_duration_scale " + scale,
                4);
    }

    /** Zero-JPEG ultra-fast pixel grid capture for MOBA/FPS local reflex ticks (~5-40ms via MediaProjection). */
    public MediaProjectionCapturer.GridCapture captureLocalGameGrid(int dstW, int dstH) {
        if (MediaProjectionCapturer.isActive()) {
            MediaProjectionCapturer.syncOrientationIfNeeded(context);
            MediaProjectionCapturer.GridCapture mpGrid = MediaProjectionCapturer.captureCompactGrid(dstW, dstH);
            if (mpGrid != null) return mpGrid;
        }
        GeanzAccessibilityService a11y = GeanzAccessibilityService.getInstance();
        if (a11y != null) {
            int[] sz = a11y.getLiveDisplaySize();
            int[] px = a11y.captureLocalPixelGrid(dstW, dstH);
            if (px != null && px.length == dstW * dstH) {
                return new MediaProjectionCapturer.GridCapture(px, dstW, dstH, sz[0], sz[1]);
            }
        }
        String b64 = captureScreenJpegBase64(640, 62);
        if (!b64.isEmpty()) {
            try {
                byte[] raw = Base64.decode(b64, Base64.DEFAULT);
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inSampleSize = 4;
                Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
                if (bmp != null) {
                    Bitmap tiny = Bitmap.createScaledBitmap(bmp, dstW, dstH, false);
                    int[] px = new int[dstW * dstH];
                    tiny.getPixels(px, 0, dstW, 0, 0, dstW, dstH);
                    int dw = bmp.getWidth();
                    int dh = bmp.getHeight();
                    if (tiny != bmp) tiny.recycle();
                    bmp.recycle();
                    return new MediaProjectionCapturer.GridCapture(px, dstW, dstH, dw, dh);
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /**
     * Single-decode Vision capture: uses hardware MediaProjection when active, computes local radar
     * insight & 64-bit dHash on one Bitmap pass without triple JPEG/Base64 churn.
     */
    public VisionFrame captureVisionFrame(int maxDim, int quality, boolean drawCoordGrid, boolean computeInsight) {
        String rawB64 = "";
        if (MediaProjectionCapturer.isActive()) {
            MediaProjectionCapturer.syncOrientationIfNeeded(context);
            rawB64 = MediaProjectionCapturer.captureJpegBase64(quality);
        }
        if (rawB64.isEmpty()) {
            rawB64 = captureScreenAnyJpegBase64(maxDim, quality);
        }
        if (rawB64.isEmpty()) {
            return new VisionFrame("", null, 0, 0, 0L);
        }
        Bitmap bmp = null;
        Bitmap small = null;
        try {
            byte[] raw = Base64.decode(rawB64, Base64.DEFAULT);
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inMutable = drawCoordGrid;
            opts.inPreferredConfig = drawCoordGrid ? Bitmap.Config.ARGB_8888 : Bitmap.Config.RGB_565;
            bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
            if (bmp == null) {
                return new VisionFrame(rawB64, null, 0, 0, 0L);
            }
            int bw = bmp.getWidth();
            int bh = bmp.getHeight();

            GameVisionAnalyzer.FrameInsight insight = null;
            long dHash = 0L;
            if (computeInsight || bw > 32) {
                int sw = Math.max(16, Math.min(160, bw / 4));
                int sh = Math.max(16, Math.min(90, bh / 4));
                small = Bitmap.createScaledBitmap(bmp, sw, sh, false);
                int[] px = new int[sw * sh];
                small.getPixels(px, 0, sw, 0, 0, sw, sh);
                dHash = GameVisionAnalyzer.computeDHash64(px, sw, sh);
                if (computeInsight) {
                    insight = GameVisionAnalyzer.analyzeArgbGrid(px, sw, sh);
                }
            }
            if (!drawCoordGrid || bw <= 0 || bh <= 0) {
                return new VisionFrame(rawB64, insight, bw, bh, dHash);
            }

            Canvas canvas = new Canvas(bmp);
            Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            linePaint.setColor(Color.argb(95, 0, 235, 255));
            linePaint.setStrokeWidth(Math.max(1.2f, Math.min(bw, bh) * 0.0022f));

            Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            bgPaint.setColor(Color.argb(175, 10, 15, 30));

            Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            textPaint.setColor(Color.argb(240, 103, 232, 249));
            float textSize = Math.max(13f, Math.min(20f, Math.min(bw, bh) * 0.030f));
            textPaint.setTextSize(textSize);
            textPaint.setFakeBoldText(true);

            for (int tick = 100; tick <= 900; tick += 100) {
                float gx = (tick / 1000f) * bw;
                float gy = (tick / 1000f) * bh;
                canvas.drawLine(gx, 0f, gx, bh, linePaint);
                canvas.drawLine(0f, gy, bw, gy, linePaint);

                String lbl = String.valueOf(tick);
                float tw = textPaint.measureText(lbl);
                float padX = 3f;
                float topY = textSize + 4f;
                canvas.drawRoundRect(new RectF(gx - tw * 0.5f - padX, 2f, gx + tw * 0.5f + padX, topY + 2f), 4f, 4f, bgPaint);
                canvas.drawText(lbl, gx - tw * 0.5f, topY - 1f, textPaint);
                if (tick >= 200) {
                    canvas.drawRoundRect(new RectF(2f, gy - textSize * 0.65f, tw + padX * 2f + 2f, gy + textSize * 0.45f), 4f, 4f, bgPaint);
                    canvas.drawText(lbl, 2f + padX, gy + textSize * 0.30f, textPaint);
                }
            }

            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, Math.max(45, Math.min(95, quality)), bos);
            String griddedB64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
            return new VisionFrame(griddedB64, insight, bw, bh, dHash);
        } catch (Throwable ignored) {
            return new VisionFrame(rawB64, null, 0, 0, 0L);
        } finally {
            if (small != null && small != bmp) {
                try { small.recycle(); } catch (Throwable ignored) {}
            }
            if (bmp != null) {
                try { bmp.recycle(); } catch (Throwable ignored) {}
            }
        }
    }

    /** Fast ~5ms local pixel radar checking wall obstacles, enemy red markers, and dark loading splash screens. */
    public GameVisionAnalyzer.FrameInsight analyzeGameScreenInsight(String b64) {
        if (b64 == null || b64.isEmpty()) {
            return new GameVisionAnalyzer.FrameInsight(false, false, false, -1, -1, 0, 25, 0);
        }
        try {
            byte[] raw = Base64.decode(b64, Base64.DEFAULT);
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = 8;
            Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
            if (bmp == null) {
                return new GameVisionAnalyzer.FrameInsight(false, false, false, -1, -1, 0, 25, 0);
            }
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            int[] pixels = new int[w * h];
            bmp.getPixels(pixels, 0, w, 0, 0, w, h);
            bmp.recycle();
            return GameVisionAnalyzer.analyzeArgbGrid(pixels, w, h);
        } catch (Throwable ignored) {
            return new GameVisionAnalyzer.FrameInsight(false, false, false, -1, -1, 0, 25, 0);
        }
    }

    /** Quickly checks whether a captured JPEG screenshot is almost completely dark (e.g., black splash loading screen). */
    public boolean isBase64FrameMostlyDark(String b64) {
        if (b64 == null || b64.isEmpty()) return false;
        try {
            byte[] raw = Base64.decode(b64, Base64.DEFAULT);
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = 16;
            Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
            if (bmp == null) return false;
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            int total = 0;
            long sumLuma = 0L;
            int stepX = Math.max(1, w / 6);
            int stepY = Math.max(1, h / 6);
            for (int y = stepY / 2; y < h; y += stepY) {
                for (int x = stepX / 2; x < w; x += stepX) {
                    int px = bmp.getPixel(x, y);
                    int r = (px >> 16) & 0xFF;
                    int g = (px >> 8) & 0xFF;
                    int b = px & 0xFF;
                    sumLuma += (r * 3 + g * 6 + b) / 10;
                    total++;
                }
            }
            bmp.recycle();
            return total > 0 && (sumLuma / total) < 12;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Deep telemetry & bottleneck report used by `auto_troubleshoot` to diagnose lag, errors, or service disconnects. */
    public String buildDiagnosticsReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("### Diagnosa Sistem & Performa HP\n");
        sb.append(buildStatusSummary()).append("\n");
        boolean hasA11y = GeanzAccessibilityService.isActive(context);
        boolean hasNotif = GeanzNotificationService.isConnected(context);
        boolean hasShizuku = shizukuBridge != null && shizukuBridge.hasPermission();
        sb.append("- **Izin Kontrol:** Shizuku=").append(hasShizuku ? "Aktif" : "Mati")
                .append(", Aksesibilitas=").append(hasA11y ? "Aktif" : "Mati")
                .append(", Notifikasi=").append(hasNotif ? "Aktif" : "Mati").append("\n");
        if (hasShizuku) {
            String anim = shizukuBridge.exec("settings get global animator_duration_scale", 4).output.trim();
            String hz = shizukuBridge.exec("settings get system peak_refresh_rate", 4).output.trim();
            String lowpwr = shizukuBridge.exec("settings get global low_power", 4).output.trim();
            sb.append("- **Profil Tampilan & Daya:** `anim=").append(anim)
                    .append(" hz=").append(hz).append(" lowpwr=").append(lowpwr).append("`\n");
            sb.append(listTopRunningApps());
        } else {
            sb.append("- _Catatan:_ Aktifkan **Shizuku** agar GEANZ bisa membaca proses RAM teratas & menyetel refresh rate/animasi langsung.");
        }
        return sb.toString().trim();
    }

    /** Connects, warms, and verifies live Shizuku UID 2000 shell access, returning immediate status. */
    public String connectAndVerifyShizuku() {
        if (shizukuBridge == null) {
            return "Bridge Shizuku belum siap.";
        }
        ShizukuBridge.ShellResult res = shizukuBridge.verifyAndWarmConnection();
        String localCap = "\n- Aksesibilitas=" + (GeanzAccessibilityService.isActive(context) ? "Aktif" : "Mati")
                + ", Notifikasi=" + (GeanzNotificationService.isConnected(context) ? "Aktif" : "Mati")
                + ", Overlay=" + (Settings.canDrawOverlays(context) ? "Aktif" : "Mati") + ".";
        if (res.ok) {
            shizukuBridge.grantLiveControlViaShizuku(true);
            return res.output + localCap;
        }
        return res.output + localCap;
    }

    /** Direct owner file/folder reader across internal storage with Shizuku shell fallback. */
    public String readPhoneFile(String rawPath) {
        String clean = (rawPath == null ? "" : rawPath).trim().replace("\"", "");
        if (clean.isEmpty()) {
            return listStorageFiles("");
        }
        if (clean.contains("..")) {
            return "Path tidak valid (traversal `..` ditolak).";
        }
        File root = Environment.getExternalStorageDirectory();
        File target = resolveOwnerFile(root, clean);
        try {
            String canonRoot = root != null ? root.getCanonicalPath() : "/storage/emulated/0";
            String canonTarget = target != null ? target.getCanonicalPath() : clean;
            if (!id.geanz.assistant.core.GodmodeEngine.isSafeOwnerReadPath(canonRoot, canonTarget)) {
                return "Diblokir: akses baca terbatas pada penyimpanan pengguna dan tidak boleh membuka file rahasia sistem.";
            }
        } catch (Exception e) {
            return "Path tidak valid atau tidak dapat diverifikasi keamanannya.";
        }
        if (target != null && target.exists() && target.canRead()) {
            if (target.isDirectory()) {
                return formatDirectoryListing(target, 60);
            }
            return formatFileContents(target);
        }
        if (shizukuBridge != null && shizukuBridge.hasPermission()) {
            String shPath = target != null ? target.getAbsolutePath() : clean;
            if (!shPath.startsWith("/")) {
                shPath = "/sdcard/" + shPath;
            }
            String qPath = quoteSafeShellArg(shPath);
            ShizukuBridge.ShellResult realRes = shizukuBridge.exec("realpath " + qPath, 3);
            String resolvedSh = (realRes.ok && realRes.output != null && !realRes.output.trim().isEmpty())
                    ? realRes.output.trim().split("\\r?\\n")[0].trim()
                    : shPath;
            if (!id.geanz.assistant.core.GodmodeEngine.isSafeOwnerReadPath("/storage/emulated/0", resolvedSh)) {
                return "Diblokir: symlink/path Shizuku mengarah ke area terlarang atau file sensitif.";
            }
            ShizukuBridge.ShellResult statRes = shizukuBridge.exec("stat " + qPath, 4);
            if (statRes.ok && statRes.output != null && statRes.output.toLowerCase(Locale.ROOT).contains("directory")) {
                ShizukuBridge.ShellResult lsRes = shizukuBridge.exec("ls -la " + qPath, 5);
                if (lsRes.ok && lsRes.output != null && !lsRes.output.trim().isEmpty()) {
                    return "**Isi Folder `" + shPath + "`:**\n```\n" + trimOutput(lsRes.output, 8000) + "\n```";
                }
            }
            ShizukuBridge.ShellResult headRes = shizukuBridge.exec("head -n 180 " + qPath, 5);
            if (headRes.ok && headRes.output != null) {
                return "**Isi File `" + shPath + "`:**\n```\n" + trimOutput(headRes.output, 12000) + "\n```";
            }
            return "Gagal membaca `" + shPath + "` (" + headRes.output + ").";
        }
        return "File `" + clean + "` tidak ditemukan atau izin penyimpanan penuh belum diberikan.";
    }

    /** Recursively searches files in `/sdcard/` matching a keyword, with Shizuku `find` fallback. */
    public String searchPhoneFiles(String rawQuery) {
        String query = (rawQuery == null ? "" : rawQuery).trim();
        if (query.isEmpty()) {
            return listStorageFiles("");
        }
        String lowQuery = query.toLowerCase(Locale.ROOT);
        File root = Environment.getExternalStorageDirectory();
        List<File> matches = new ArrayList<>();
        searchFilesRecursive(root, lowQuery, matches, 0);
        if (!matches.isEmpty()) {
            matches.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            StringBuilder sb = new StringBuilder("**Hasil Pencarian File (`" + query + "` — " + matches.size() + "):**\n");
            SimpleDateFormat fmt = new SimpleDateFormat("dd/MM HH:mm", Locale.US);
            for (int i = 0; i < Math.min(35, matches.size()); i++) {
                File f = matches.get(i);
                sb.append("- `").append(f.getAbsolutePath()).append("` (")
                        .append(formatBytes(f.length())).append(", ")
                        .append(fmt.format(new Date(f.lastModified()))).append(")\n");
            }
            return sb.toString().trim();
        }
        if (shizukuBridge != null && shizukuBridge.hasPermission()) {
            String safeTerm = query.replaceAll("[`$;|&><\"'\\\\\\r\\n]", "");
            if (!safeTerm.isEmpty()) {
                ShizukuBridge.ShellResult findRes = shizukuBridge.exec(
                        "find /sdcard -maxdepth 5 -iname " + quoteSafeShellArg("*" + safeTerm + "*"),
                        7
                );
                if (findRes.ok && findRes.output != null && !findRes.output.trim().isEmpty()) {
                    return "**Hasil Pencarian File (`" + safeTerm + "`):**\n```\n" + trimOutput(findRes.output, 8000) + "\n```";
                }
            }
        }
        return "Tidak ditemukan file yang cocok dengan `" + query + "`.";
    }

    /**
     * Reads structured owner data (`contacts`, `sms`, `call_log`, `calendar`, `apps`, or `all`).
     * Automatically ensures declared runtime permissions via Shizuku `pm grant` when connected.
     */
    public String readPhoneData(String rawSpec) {
        String spec = (rawSpec == null ? "" : rawSpec).trim();
        String kind = "all";
        String filter = "";
        int sep = spec.indexOf('|');
        if (sep >= 0) {
            kind = spec.substring(0, sep).trim().toLowerCase(Locale.ROOT);
            filter = spec.substring(sep + 1).trim();
        } else if (!spec.isEmpty()) {
            String low = spec.toLowerCase(Locale.ROOT);
            if (low.startsWith("contacts") || low.startsWith("kontak")) {
                kind = "contacts";
                filter = spec.replaceFirst("(?i)^(?:contacts|kontak)\\s*", "").trim();
            } else if (low.startsWith("sms") || low.startsWith("pesan")) {
                kind = "sms";
                filter = spec.replaceFirst("(?i)^(?:sms|pesan(?:\\s+sms)?)\\s*", "").trim();
            } else if (low.startsWith("call") || low.startsWith("panggilan") || low.startsWith("telepon")) {
                kind = "call_log";
                filter = spec.replaceFirst("(?i)^(?:call_log|calls?|panggilan|telepon)\\s*", "").trim();
            } else if (low.startsWith("calendar") || low.startsWith("kalender") || low.startsWith("jadwal") || low.startsWith("agenda")) {
                kind = "calendar";
                filter = spec.replaceFirst("(?i)^(?:calendar|kalender|jadwal|agenda)\\s*", "").trim();
            } else if (low.startsWith("apps") || low.startsWith("aplikasi")) {
                kind = "apps";
            } else if (low.equals("all") || low.equals("semua")) {
                kind = "all";
            } else {
                filter = spec;
            }
        }

        switch (kind) {
            case "contacts": return queryContacts(filter, 30);
            case "sms": return querySms(filter, 25);
            case "call_log": return queryCallLog(filter, 25);
            case "calendar": return queryCalendar(filter, 25);
            case "apps": return "**Aplikasi Terpasang:** " + listInstalledAppNamesCompact(80);
            default: {
                StringBuilder out = new StringBuilder();
                out.append(queryContacts(filter, 8)).append("\n\n");
                out.append(querySms(filter, 8)).append("\n\n");
                out.append(queryCallLog(filter, 8)).append("\n\n");
                out.append(queryCalendar(filter, 8));
                return out.toString().trim();
            }
        }
    }

    private boolean hasOrGrantPermission(String permission) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        if (context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
            return true;
        }
        if (shizukuBridge != null && shizukuBridge.hasPermission()) {
            shizukuBridge.exec("pm grant " + context.getPackageName() + " " + permission, 4);
            return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
        }
        return false;
    }

    private String queryContacts(String filter, int limit) {
        if (!hasOrGrantPermission("android.permission.READ_CONTACTS")) {
            return queryContentFallback("Kontak", "content://com.android.contacts/data/phones", "display_name:data1");
        }
        String lowFilter = filter.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        int count = 0;
        try (Cursor c = context.getContentResolver().query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                new String[]{
                        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        ContactsContract.CommonDataKinds.Phone.NUMBER
                },
                null,
                null,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC")) {
            if (c != null) {
                int iName = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME);
                int iNum = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER);
                while (c.moveToNext() && count < limit) {
                    String name = iName >= 0 ? safeStr(c.getString(iName)) : "";
                    String num = iNum >= 0 ? safeStr(c.getString(iNum)) : "";
                    if (!lowFilter.isEmpty()
                            && !name.toLowerCase(Locale.ROOT).contains(lowFilter)
                            && !num.toLowerCase(Locale.ROOT).contains(lowFilter)) {
                        continue;
                    }
                    sb.append("- **").append(name.isEmpty() ? "(Tanpa Nama)" : name).append("**: `").append(num).append("`\n");
                    count++;
                }
            }
        } catch (Throwable e) {
            return "Gagal membaca kontak: " + e.getMessage();
        }
        if (count == 0) return filter.isEmpty() ? "**Kontak:** kosong." : "**Kontak (`" + filter + "`):** tidak ditemukan.";
        return "**Kontak (" + count + "):**\n" + sb.toString().trim();
    }

    private String querySms(String filter, int limit) {
        if (!hasOrGrantPermission("android.permission.READ_SMS")) {
            return queryContentFallback("SMS", "content://sms", "address:body:date");
        }
        String lowFilter = filter.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        int count = 0;
        SimpleDateFormat fmt = new SimpleDateFormat("dd/MM HH:mm", Locale.US);
        try (Cursor c = context.getContentResolver().query(
                Telephony.Sms.CONTENT_URI,
                new String[]{Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE},
                null,
                null,
                Telephony.Sms.DATE + " DESC")) {
            if (c != null) {
                int iAddr = c.getColumnIndex(Telephony.Sms.ADDRESS);
                int iBody = c.getColumnIndex(Telephony.Sms.BODY);
                int iDate = c.getColumnIndex(Telephony.Sms.DATE);
                while (c.moveToNext() && count < limit) {
                    String addr = iAddr >= 0 ? safeStr(c.getString(iAddr)) : "";
                    String body = iBody >= 0 ? safeStr(c.getString(iBody)).replace("\n", " ") : "";
                    long ts = iDate >= 0 ? c.getLong(iDate) : 0L;
                    if (!lowFilter.isEmpty()
                            && !addr.toLowerCase(Locale.ROOT).contains(lowFilter)
                            && !body.toLowerCase(Locale.ROOT).contains(lowFilter)) {
                        continue;
                    }
                    if (body.length() > 140) body = body.substring(0, 140) + "...";
                    sb.append("- [").append(ts > 0 ? fmt.format(new Date(ts)) : "-").append("] **")
                            .append(addr).append("**: ").append(body).append("\n");
                    count++;
                }
            }
        } catch (Throwable e) {
            return "Gagal membaca SMS: " + e.getMessage();
        }
        if (count == 0) return filter.isEmpty() ? "**SMS:** kosong." : "**SMS (`" + filter + "`):** tidak ditemukan.";
        return "**SMS Terbaru (" + count + "):**\n" + sb.toString().trim();
    }

    private String queryCallLog(String filter, int limit) {
        if (!hasOrGrantPermission("android.permission.READ_CALL_LOG")) {
            return queryContentFallback("Log Panggilan", "content://call_log/calls", "name:number:duration:date");
        }
        String lowFilter = filter.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        int count = 0;
        SimpleDateFormat fmt = new SimpleDateFormat("dd/MM HH:mm", Locale.US);
        try (Cursor c = context.getContentResolver().query(
                CallLog.Calls.CONTENT_URI,
                new String[]{CallLog.Calls.CACHED_NAME, CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION},
                null,
                null,
                CallLog.Calls.DATE + " DESC")) {
            if (c != null) {
                int iName = c.getColumnIndex(CallLog.Calls.CACHED_NAME);
                int iNum = c.getColumnIndex(CallLog.Calls.NUMBER);
                int iType = c.getColumnIndex(CallLog.Calls.TYPE);
                int iDate = c.getColumnIndex(CallLog.Calls.DATE);
                int iDur = c.getColumnIndex(CallLog.Calls.DURATION);
                while (c.moveToNext() && count < limit) {
                    String name = iName >= 0 ? safeStr(c.getString(iName)) : "";
                    String num = iNum >= 0 ? safeStr(c.getString(iNum)) : "";
                    if (!lowFilter.isEmpty()
                            && !name.toLowerCase(Locale.ROOT).contains(lowFilter)
                            && !num.toLowerCase(Locale.ROOT).contains(lowFilter)) {
                        continue;
                    }
                    int t = iType >= 0 ? c.getInt(iType) : 0;
                    String typeStr = t == CallLog.Calls.INCOMING_TYPE ? "Masuk"
                            : (t == CallLog.Calls.OUTGOING_TYPE ? "Keluar"
                            : (t == CallLog.Calls.MISSED_TYPE ? "Tak Terjawab" : "Lainnya"));
                    long ts = iDate >= 0 ? c.getLong(iDate) : 0L;
                    long dur = iDur >= 0 ? c.getLong(iDur) : 0L;
                    sb.append("- [").append(ts > 0 ? fmt.format(new Date(ts)) : "-").append("] **")
                            .append(name.isEmpty() ? num : name + " (" + num + ")").append("** — ")
                            .append(typeStr).append(", ").append(dur).append("s\n");
                    count++;
                }
            }
        } catch (Throwable e) {
            return "Gagal membaca riwayat panggilan: " + e.getMessage();
        }
        if (count == 0) return filter.isEmpty() ? "**Riwayat Panggilan:** kosong." : "**Riwayat Panggilan (`" + filter + "`):** tidak ditemukan.";
        return "**Riwayat Panggilan (" + count + "):**\n" + sb.toString().trim();
    }

    private String queryCalendar(String filter, int limit) {
        if (!hasOrGrantPermission("android.permission.READ_CALENDAR")) {
            return queryContentFallback("Kalender", "content://com.android.calendar/events", "title:dtstart:eventLocation");
        }
        String lowFilter = filter.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        int count = 0;
        SimpleDateFormat fmt = new SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.US);
        try (Cursor c = context.getContentResolver().query(
                CalendarContract.Events.CONTENT_URI,
                new String[]{CalendarContract.Events.TITLE, CalendarContract.Events.DTSTART, CalendarContract.Events.EVENT_LOCATION},
                null,
                null,
                CalendarContract.Events.DTSTART + " DESC")) {
            if (c != null) {
                int iTitle = c.getColumnIndex(CalendarContract.Events.TITLE);
                int iStart = c.getColumnIndex(CalendarContract.Events.DTSTART);
                int iLoc = c.getColumnIndex(CalendarContract.Events.EVENT_LOCATION);
                while (c.moveToNext() && count < limit) {
                    String title = iTitle >= 0 ? safeStr(c.getString(iTitle)) : "";
                    String loc = iLoc >= 0 ? safeStr(c.getString(iLoc)) : "";
                    if (!lowFilter.isEmpty()
                            && !title.toLowerCase(Locale.ROOT).contains(lowFilter)
                            && !loc.toLowerCase(Locale.ROOT).contains(lowFilter)) {
                        continue;
                    }
                    long start = iStart >= 0 ? c.getLong(iStart) : 0L;
                    sb.append("- [").append(start > 0 ? fmt.format(new Date(start)) : "-").append("] **")
                            .append(title).append("**")
                            .append(loc.isEmpty() ? "" : " @ " + loc).append("\n");
                    count++;
                }
            }
        } catch (Throwable e) {
            return "Gagal membaca kalender: " + e.getMessage();
        }
        if (count == 0) return "**Kalender:** belum ada agenda tersimpan.";
        return "**Agenda Kalender (" + count + "):**\n" + sb.toString().trim();
    }

    private String queryContentFallback(String title, String uri, String projection) {
        if (shizukuBridge != null && shizukuBridge.hasPermission()) {
            ShizukuBridge.ShellResult res = shizukuBridge.exec(
                    "content query --uri " + uri + " --projection " + projection,
                    5
            );
            if (res.ok && res.output != null && !res.output.trim().isEmpty()) {
                return "**" + title + " (via Shizuku):**\n```\n" + trimOutput(res.output, 6000) + "\n```";
            }
        }
        return "**" + title + ":** izin runtime belum diberikan.";
    }

    private static File resolveOwnerFile(File root, String clean) {
        if (clean.startsWith("/storage/emulated/0")) {
            return new File(clean);
        }
        if (clean.startsWith("/sdcard")) {
            return new File(clean.replaceFirst("^/sdcard", root.getAbsolutePath()));
        }
        if (clean.startsWith("/")) {
            return new File(clean);
        }
        File direct = new File(root, clean);
        if (direct.exists()) return direct;
        File dl = new File(new File(root, "Download"), clean);
        if (dl.exists()) return dl;
        File doc = new File(new File(root, "Documents"), clean);
        if (doc.exists()) return doc;
        return direct;
    }

    private static String formatDirectoryListing(File dir, int maxItems) {
        File[] children = dir.listFiles();
        if (children == null || children.length == 0) {
            return "**Folder `" + dir.getAbsolutePath() + "`:** kosong.";
        }
        StringBuilder sb = new StringBuilder("**Isi Folder `" + dir.getAbsolutePath() + "` (" + children.length + "):**\n");
        for (int i = 0; i < Math.min(maxItems, children.length); i++) {
            File f = children[i];
            sb.append("- ").append(f.isDirectory() ? "[DIR] " : "")
                    .append("`").append(f.getName()).append("`")
                    .append(f.isDirectory() ? "" : " (" + formatBytes(f.length()) + ")")
                    .append("\n");
        }
        return sb.toString().trim();
    }

    private static String formatFileContents(File target) {
        long len = target.length();
        String name = target.getName().toLowerCase(Locale.ROOT);
        boolean knownText = name.endsWith(".txt") || name.endsWith(".md") || name.endsWith(".json")
                || name.endsWith(".csv") || name.endsWith(".log") || name.endsWith(".xml")
                || name.endsWith(".yaml") || name.endsWith(".yml") || name.endsWith(".ini")
                || name.endsWith(".conf") || name.endsWith(".py") || name.endsWith(".js")
                || name.endsWith(".java") || name.endsWith(".rs") || name.endsWith(".kt")
                || name.endsWith(".html") || name.endsWith(".css") || name.endsWith(".sh")
                || name.endsWith(".sql");
        if (!knownText && len > 256 * 1024L) {
            return "**Info File `" + target.getAbsolutePath() + "`:** " + formatBytes(len) + " (file biner/besar).";
        }
        try (FileInputStream fis = new FileInputStream(target)) {
            byte[] probe = new byte[Math.min(512, (int) Math.max(0, Math.min(len, 512)))];
            int probeRead = probe.length > 0 ? fis.read(probe) : 0;
            for (int i = 0; i < probeRead; i++) {
                if (probe[i] == 0) {
                    return "**Info File Biner `" + target.getAbsolutePath() + "`:** " + formatBytes(len);
                }
            }
        } catch (Throwable ignored) {
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(target), StandardCharsets.UTF_8))) {
            char[] buf = new char[2048];
            int n;
            while ((n = br.read(buf)) > 0 && sb.length() < 12000) {
                sb.append(buf, 0, Math.min(n, 12000 - sb.length()));
            }
        } catch (Throwable e) {
            return "Gagal membaca `" + target.getAbsolutePath() + "`: " + e.getMessage();
        }
        return "**Isi File `" + target.getAbsolutePath() + "` (" + formatBytes(len) + "):**\n```\n"
                + sb.toString() + (len > 12000 ? "\n...(dipotong di 12 KB)" : "") + "\n```";
    }

    private static void searchFilesRecursive(File dir, String lowQuery, List<File> out, int depth) {
        if (dir == null || depth > 5 || out.size() >= 60) return;
        String dirName = dir.getName();
        if ((".thumbnails".equals(dirName) || ".cache".equals(dirName)) && !lowQuery.contains("thumb")) {
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            if (out.size() >= 60) return;
            String n = f.getName();
            if (n.toLowerCase(Locale.ROOT).contains(lowQuery)) {
                out.add(f);
            }
            if (f.isDirectory() && !"Android".equals(n)) {
                searchFilesRecursive(f, lowQuery, out, depth + 1);
            }
        }
    }

    private static String quoteSafeShellArg(String raw) {
        String clean = (raw == null ? "" : raw).replace("'", "").replace("\r", "").replace("\n", "");
        return "'" + clean + "'";
    }

    private static String trimOutput(String s, int maxChars) {
        String t = s == null ? "" : s.trim();
        return t.length() <= maxChars ? t : t.substring(0, maxChars) + "\n...(dipotong)";
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }
}
