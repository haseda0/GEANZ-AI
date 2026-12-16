package id.geanz.assistant.core;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class IntentRouter {

    public static final class Route {
        public final String tool;
        public final String arg;

        public Route(String tool, String arg) {
            this.tool = tool;
            this.arg = arg;
        }
    }

    private static final Pattern WAKE_PREFIX = Pattern.compile(
            "^(?:(?:hai|halo|hay|hey|hei|oke|ok|hi|tolong|coba)\\s+)?(?:jarvis|geanz|gians|gans|jens|genz|jeans|genes)\\b[,:\\s\\-]*",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );
    private static final Pattern POLITE_PREFIX = Pattern.compile(
            "^(?:tolong|coba|mohon|please)\\s+",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern REMOTE_PREFIX = Pattern.compile(
            "^(?:di\\s+laptop|laptop|di\\s+pc|pc)\\s*:\\s*(.+)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );
    private static final Pattern GODMODE_PREFIX = Pattern.compile(
            "^(?:godmode|god\\s*mode|council|swarm)\\s*:\\s*(.+)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );
    private static final Pattern REMEMBER_PREFIX = Pattern.compile(
            "^(?:ingat|catat|simpan\\s+memori|remember)\\s*:?\\s+(.+)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );
    private static final Pattern RECALL_PATTERN = Pattern.compile(
            "^(?:apa\\s+yang\\s+kamu\\s+ingat(?:\\s+tentang)?|ingat\\s+tentang|cari\\s+memori|recall)\\s*:?\\s*(.*)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern ALARM_PATTERN = Pattern.compile(
            "^(?:pasang|set|buat)?\\s*alarm\\s*(?:jam|pukul)?\\s*(\\d{1,2})[:.](\\d{2})(?:\\s+(.*))?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern TIMER_PATTERN = Pattern.compile(
            "^(?:pasang|set|buat)?\\s*timer\\s*(?:selama)?\\s*(\\d+)\\s*(detik|menit|jam)(?:\\s+(.*))?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern WA_PATTERN = Pattern.compile(
            "^(?:kirim\\s+wa|chat\\s+wa|wa|whatsapp)(?:\\s+ke)?\\s+([+0-9][0-9\\-\\s]{7,18})\\s+(.+)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );
    private static final Pattern YT_PATTERN = Pattern.compile(
            "^(?:cari\\s+(?:di\\s+)?youtube|youtube\\s*:?|putar\\s+(?:di\\s+)?youtube)\\s+(.+)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern GOOGLE_PATTERN = Pattern.compile(
            "^(?:cari\\s+(?:di\\s+)?google|google\\s*:?|browsing)\\s+(.+)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern MAPS_PATTERN = Pattern.compile(
            "^(?:cari\\s+(?:di\\s+)?maps|maps\\s*:?|arah\\s+ke|rute\\s+ke|navigasi\\s+ke)\\s+(.+)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern DIAL_PATTERN = Pattern.compile(
            "^(?:telepon|telpon|panggil)\\s+([+0-9][0-9\\-\\s]{6,18})$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern URL_EXTRACT_PATTERN = Pattern.compile(
            "(https?://[^\\s]+)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CLIPBOARD_READ_PATTERN = Pattern.compile(
            "^(?:baca|ringkas|analisa|jelaskan)\\s+(?:isi\\s+)?clipboard$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CLIPBOARD_PATTERN = Pattern.compile(
            "^(?:salin\\s+ke\\s+clipboard|copy\\s+clipboard|salin)\\s*:?\\s+(.+)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );
    private static final Pattern TORCH_ON_PATTERN = Pattern.compile(
            "^(?:nyalakan|hidupkan|buka|aktifkan)\\s+(?:lampu\\s+)?(?:senter|flash|flashlight)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern TORCH_OFF_PATTERN = Pattern.compile(
            "^(?:matikan|tutup|nonaktifkan)\\s+(?:lampu\\s+)?(?:senter|flash|flashlight)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern VOLUME_PATTERN = Pattern.compile(
            "^(?:(keraskan|naikkan|besarkan|kecilkan|turunkan|pelankan|mute|senyapkan)\\s+(?:volume|suara)(?:\\s+hp)?)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern PANEL_PATTERN = Pattern.compile(
            "^(?:buka\\s+)?(?:pengaturan|setting|settings)\\s+(wifi|wi-fi|bluetooth|baterai|battery|layar|display)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SYS_TOGGLE_PATTERN = Pattern.compile(
            "^(nyalakan|hidupkan|aktifkan|matikan|nonaktifkan)\\s+(wifi|wi-fi|data(?:\\s+seluler)?|internet|bluetooth|mode\\s+gelap|dark\\s+mode|mode\\s+terang|hemat\\s+baterai|penghemat\\s+baterai)(?:\\s+(?:hp|di\\s+hp))?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern DARK_MODE_SHORT = Pattern.compile(
            "^(mode\\s+gelap|dark\\s+mode|mode\\s+terang|light\\s+mode)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern BRIGHTNESS_PATTERN = Pattern.compile(
            "^(?:atur\\s+|set\\s+)?(?:kecerahan|brightness)(?:\\s+layar)?(?:\\s+ke)?\\s+(\\d{1,3})%?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern MEDIA_CTRL_PATTERN = Pattern.compile(
            "^(?:(next|lanjut|lewati|ganti)\\s+(?:lagu|musik|track)|(lagu|musik)\\s+sebelumnya|previous\\s+track|(jeda|pause|stop|putar|play)\\s+(?:lagu|musik))$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CLEAN_CACHE_PATTERN = Pattern.compile(
            "^(?:bersihkan|bersihin|hapus|clear)\\s+(?:cache|sampah)(?:\\s+(?:hp|sistem|aplikasi))?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern TOP_APPS_PATTERN = Pattern.compile(
            "^(?:cek|lihat|daftar)\\s+(?:aplikasi\\s+berat|aplikasi\\s+berjalan|proses\\s+berat|aplikasi\\s+boros(?:\\s+ram)?)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern FORCE_STOP_PATTERN = Pattern.compile(
            "^(?:paksa\\s+berhenti|tutup\\s+paksa|force\\s+stop)\\s+(.+)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SCREEN_VISION_PATTERN = Pattern.compile(
            "^(?:lihat|analisa|baca|scan|jelaskan)\\s+(?:isi\\s+)?layar(?:ku|nya|\\s+ini)?(.*)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern READ_NOTIFS_PATTERN = Pattern.compile(
            "^(?:cek|lihat|baca|rangkum|ada)\\s+(?:semua\\s+|isi\\s+)?(?:notif(?:ikasi)?|pesan(?:\\s+wa|\\s+whatsapp)?)(?:\\s+(?:masuk|terbaru|hari\\s+ini))?(?:\\s+(?:dari|tentang)\\s+(.*))?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern REPLY_NOTIF_PATTERN = Pattern.compile(
            "^(?:balas|reply)\\s+(?:notif(?:ikasi)?|pesan|chat)?\\s*(?:dari\\s+)?([^:|]+?)\\s*[:|]\\s*(.+)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );
    private static final Pattern SMART_REPLY_PATTERN = Pattern.compile(
            "^(?:(?:lu+|km|kamu|tolong|coba|gass?|gas)\\s+(?:yang\\s+|yg\\s+)?)?(?:balas+(?:in)?|bal+s+|bls|reply)(?:\\s+(?:notif(?:ikasi)?|pesan(?:n?ya)?|chat(?:n?ya)?|wa|whatsapp))?(?:\\s+(?:dari|ke|buat|untuk)\\s+|\\s+)?([a-z0-9_. ]+)?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern GLOBAL_NAV_PATTERN = Pattern.compile(
            "^(kunci\\s+layar|scroll\\s+(?:ke\\s+)?(?:bawah|atas)|gulir\\s+(?:ke\\s+)?(?:bawah|atas)|buka\\s+panel\\s+notifikasi|tampilkan\\s+notifikasi|buka\\s+quick\\s+settings|tekan\\s+kembali|kembali\\s+ke\\s+beranda)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern APP_USAGE_PATTERN = Pattern.compile(
            "^(?:cek|lihat|info|statistik)\\s+(?:pemakaian|penggunaan)\\s+(?:aplikasi|hp)|^screen\\s*time$|^aplikasi\\s+paling\\s+sering\\s+dipakai$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern UI_AGENT_PATTERN = Pattern.compile(
            "^(?:jalankan\\s+otomatis|otomatiskan|kontrol\\s+layar)\\s*:?\\s*(.+)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );
    private static final Pattern LARGE_FILES_PATTERN = Pattern.compile(
            "^(?:cari|cek|lihat)\\s+(?:file|berkas)\\s+(?:paling\\s+)?(?:besar|jumbo|ged[ae])(?:\\s+di\\s+hp)?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern LIST_FILES_PATTERN = Pattern.compile(
            "^(?:cek|lihat|daftar)\\s+(?:isi\\s+)?(?:folder|file)\\s*(.*)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern READ_FILE_PATTERN = Pattern.compile(
            "^(?:baca(?:in)?|buka(?:in)?|tampilkan\\s+isi|lihatin\\s+isi)\\s+(?:file|berkas)\\s+(.+)$|^(/sdcard/[^\\s]+|/storage/emulated/0/[^\\s]+)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SEARCH_FILES_PATTERN = Pattern.compile(
            "^(?:cari(?:in|kan)?|temukan)\\s+(?:file|berkas|dokumen|foto|video)\\s+(.+)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern READ_DATA_PATTERN = Pattern.compile(
            "^(?:cek(?:in)?|lihat(?:in)?|baca(?:in)?|daftar|cari(?:kan)?|tampilkan)\\s+(?:semua\\s+|data\\s+)?(kontak|nomor\\s+(?:hp|telepon)|sms|pesan\\s+sms|log\\s+panggilan|riwayat\\s+panggilan|telepon\\s+terakhir|kalender|jadwal|agenda|semua\\s+data\\s+hp)(?:\\s+(.*))?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern ORGANIZE_DOWNLOADS_PATTERN = Pattern.compile(
            "^(?:rapikan|rapihin|susun|bereskan|sortir)\\s+(?:folder\\s+|semua\\s+|file\\s+|berkas\\s+)*(?:download|unduhan|yang\\s+berantakan|berantakan|di\\s+hp).*$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern BRIEFING_PATTERN = Pattern.compile(
            "^(?:briefing(?:\\s+pintar|\\s+pagi|\\s+hari\\s+ini)?(?:\\s+sekarang)?|kasih\\s+saran\\s+terbaik(?:\\s+buatku)?|apa\\s+yang\\s+harus\\s+aku\\s+lakukan\\s+sekarang|inisiatif\\s+geanz)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern LEARN_DEVICE_PATTERN = Pattern.compile(
            "^(?:pelajari|kenali|pindai|scan|petakan)\\s+(?:(?:isi|aplikasi|ekosistem)(?:\\s+di)?\\s+)?(?:hp|perangkat|ponsel)(?:\\s+(?:ini|ku|saya))?(?:\\s+.*)?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern OPEN_IN_BROWSER_PATTERN = Pattern.compile(
            "^(?:buka(?:in|kan)?|open)\\s+(.+?)\\s+(?:di|lewat|pakai|pake|via)\\s+(?:(?:aplikasi|app)\\s+)?(browser|bros+er|bbros+er|brows+er|peramban|brave+e*|chrome+e*|firefox|edge|opera)(?:\\s+(?:browser|bros+er|bbros+er|brows+er))?(?:\\s+(?:dong|deh|sih|yah?|nih|plis|please|coba|yuk))?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern OPEN_APP_PATTERN = Pattern.compile(
            "^(?:buka(?:in|kan)?|jalank(?:an)?|open)\\s+(.+)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern OPEN_APP_NON_APP_WORD = Pattern.compile(
            "(?:\\?|\\b(?:di|ke|dari|lewat|via|pakai|pake|dengan|untuk|buat|tentang|sama|dan|atau|lalu|terus|trus|kemudian|sambil|supaya|biar|karena|kalau|klo|jika|browser|bros+er|bbros+er|brows+er|peramban|internet|web)\\b)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CASUAL_TAIL_PATTERN = Pattern.compile(
            "\\s+(?:dong|deh|sih|yah?|nih|aja|saja|lah|plis|please|yuk|coba)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern STATUS_QUERY_PATTERN = Pattern.compile(
            "^(?:cek|lihat|info|status|berapa)\\s+.*\\b(?:baterai|battery|ram|penyimpanan|storage|memori\\s+hp|suhu|hp|perangkat)\\b.*$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern EXPLAIN_GUARD_PATTERN = Pattern.compile(
            "^(?:jelaskan|apa(?:kah)?\\s+(?:itu|fungsi|arti|maksud|tujuan|yang\\s+(?:bisa|dilakukan|kamu|lo))|mengapa|kenapa|bagaimana|gimana|mana\\b|perbedaan|bandingkan)\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern DEVICE_MODE_PATTERN = Pattern.compile(
            "^(?:(?:aktifkan|nyalakan|ubah\\s+ke|ganti\\s+ke|pakai|set|masuk(?:\\s+ke)?)\\s+)?(?:mode\\s+(dewa|gaming|game|turbo|hemat(?:\\s+daya|\\s+baterai)?|normal|standar|seimbang)|(?:tampilan|layar|hp)\\s+smooth(?:\\s+(?:120\\s*hz|maksimal|mode\\s+dewa))?)(?:\\s+(?:hp|sekarang|dong))?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CLOSE_ALL_APPS_SIGNAL = Pattern.compile(
            "(?:\\b(?:tutup|close|closing|hentikan)\\s+(?:semua\\s+)?(?:(?:aplikasi|app|apps)(?:\\s+(?:yang\\s+)?(?:terbuka|kebuka|jalan|berjalan|di\\s+latar\\s+belakang|latar\\s+belakang|background|satu[- ]satu))?|recent\\s*apps?)|\\bbersihkan\\s+recent\\s*apps?\\b|\\b(?:tutup|close|closing)\\s+semua(?:\\s+(?:aplikasi|app|apps|sekarang|satu[- ]satu))?\\b|\\baplikasi\\b.*\\b(?:terbuka|kebuka)\\b.*\\b(?:tutup|close|closing)\\b)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern DEEP_CLEAN_PATTERN = Pattern.compile(
            "^(?:bersihkan|bersihin|deep\\s*clean|optimalkan)\\s+(?:hp\\s+total|total\\s+hp|semua\\s+sampah(?:\\s+dan\\s+ram)?|ram\\s+dan\\s+(?:sampah|cache)|hp\\s+menyeluruh)|^deep\\s*clean(?:\\s+hp)?$|^optimalkan\\s+(?:performa\\s+)?hp$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CONVERSATIONAL_LEAD_PATTERN = Pattern.compile(
            "^(?:(?:oke+|ok+|baik(?:lah)?|siap|nah|eh|coba|tolong|mohon|ayo+|gass?)(?:\\s+(?:lakukan|tolong|coba|langsung))?\\s+)+",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern BROAD_DEEP_CLEAN_SIGNAL = Pattern.compile(
            "(?:\\b(?:pembersihan|bersih(?:kan|in)|hapus|sapu|clear|deep\\s*clean)\\b.*\\b(?:penuh|menyeluruh|mendalam|total|semua\\s+(?:sampah|cache|aplikasi|fitur)|recycler|filerecycler|sampah[- ]?sampah|file\\s+(?:sampah|korup|temp)|_temp)\\b|\\b(?:cari|pindai|scan)\\b.*\\b(?:sampah|recycler|cache)\\b.*\\b(?:bersih(?:kan|in)|hapus|sapu)\\b)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern LOCAL_CLOCK_PATTERN = Pattern.compile(
            "^(?:sekarang\\s+)?(?:jam|pukul|waktu)\\s+(?:berapa|skrg|sekarang)(?:\\s+(?:sekarang|di\\s+hp|ya))?\\??$|^(?:hari|tanggal)\\s+(?:apa|berapa)(?:\\s+(?:sekarang|hari\\s+ini))?\\??$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SETTING_ROTATE_PATTERN = Pattern.compile(
            "^(?:(aktifkan|nyalakan|matikan|nonaktifkan)\\s+(?:rotasi\\s+otomatis|auto[- ]?rotate|rotasi\\s+layar))$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SETTING_DND_PATTERN = Pattern.compile(
            "^(?:(aktifkan|nyalakan|matikan|nonaktifkan)\\s+(?:mode\\s+)?(?:jangan\\s+ganggu|dnd))$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SETTING_AUTOBRIGHT_PATTERN = Pattern.compile(
            "^(?:(aktifkan|nyalakan|matikan|nonaktifkan)\\s+kecerahan\\s+otomatis)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SETTING_HZ_PATTERN = Pattern.compile(
            "^(?:set|atur|ubah|jadikan)\\s+(?:refresh\\s+rate|layar)(?:\\s+ke)?\\s*(60|90|120)\\s*hz$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SETTING_ANIM_PATTERN = Pattern.compile(
            "^(?:set|atur|ubah)\\s+(?:skala\\s+|kecepatan\\s+)?animasi(?:\\s+(?:sistem|ke))?\\s*(0(?:\\.\\d+)?|1(?:\\.0)?|2(?:\\.0)?|mati)x?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SETTING_TIMEOUT_PATTERN = Pattern.compile(
            "^(?:set|atur|ubah)\\s+(?:layar\\s+mati|screen\\s+timeout|timeout\\s+layar)(?:\\s+otomatis)?(?:\\s+ke)?\\s+(\\d{1,3})\\s*(detik|dtk|menit|mnt)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SETTING_VOL_STREAM_PATTERN = Pattern.compile(
            "^(?:atur|set)\\s+volume\\s+(media|musik|dering|ring|alarm|notifikasi|notif)(?:\\s+ke)?\\s+(\\d{1,3})%?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SCREENSHOT_SAVE_PATTERN = Pattern.compile(
            "^(?:ambil|simpan)\\s+screenshot(?:\\s+(?:sekarang|ke\\s+galeri))?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern QUESTION_GAME_GUARD = Pattern.compile(
            "\\b(apakah|kenapa|mengapa|bagaimana|gimana|ngapain|jawab|ngerti|paham|bukan\\s+suruh|jangan\\s+(?:buka|main|gerak))\\b|\\?",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern DIRECT_COMBAT_PATTERN = Pattern.compile(
            "^(?:maju\\s+dan\\s+serang|serang(?:\\s+musuh.*)?|tembak(?:\\s+musuh.*)?|(?:aku\\s+suruh\\s+)?(?:kamu|km|lu)\\s+(?:yang\\s+)?main(?:kan)?.*|main(?:kan)?\\s+(?:full\\s+(?:kontrol|control).*|.*selayaknya\\s+pro|.*dan\\s+menangkan.*))$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern GAME_PRO_PATTERN = Pattern.compile(
            "^(?:mode\\s+pro|bermain\\s+pro|main\\s+pro|pilot\\s+pro|kalibrasi\\s+(?:kontrol\\s+)?game)\\s*:?\\s*(.+)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern TROUBLESHOOT_PATTERN = Pattern.compile(
            "^(?:diagnosa(?:\\s+dan\\s+perbaiki)?|perbaiki\\s+masalah|atasi\\s+(?:lag|lemot|error|bug|patah-patah|panas)|troubleshoot)\\s*(.*)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern TEACH_SKILL_PATTERN = Pattern.compile(
            "^(?:ajarkan\\s+skill(?:\\s+baru)?|pelajari\\s+cara|simpan\\s+(?:tips|skill)(?:\\s+game)?)\\s*:?\\s*(.+)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );
    private static final Pattern BRAIN_STATS_PATTERN = Pattern.compile(
            "^(?:apa\\s+yang\\s+sudah\\s+kamu\\s+pelajari|cek\\s+(?:ilmu|pengalaman|skill\\s+belajar)(?:\\s+geanz)?|lihat\\s+pengalaman\\s+belajar)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SHIZUKU_PATTERN = Pattern.compile(
            "^(?:aktif(?:kan|in)|nyala(?:kan|in)|hidup(?:kan|in)|sambung(?:kan|in)|hubung(?:kan|in)|konek(?:kan|in)?|cek(?:in)?|tes(?:in)?|perbaiki|refresh|restart|muat\\s+ulang)\\s+(?:akses\\s+|layanan\\s+)?(?:shizuku|shizku|shizuku\\s+bridge|userservice\\s+shizuku)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern PLAY_GAME_PATTERN = Pattern.compile(
            "^(?:main(?:kan|in)?|maenin|bermain|play|gerak(?:kan)?|tembak|serang|push\\s+rank|auto(?:\\s+play)?)\\s+(?:game\\s+)?(.+)$",
            Pattern.CASE_INSENSITIVE
    );

    private IntentRouter() {}

    public static String stripWakePrefix(String raw) {
        String s = raw == null ? "" : raw.trim();
        for (int i = 0; i < 3; i++) {
            String next = WAKE_PREFIX.matcher(s).replaceFirst("").trim();
            next = POLITE_PREFIX.matcher(next).replaceFirst("").trim();
            if (next.equals(s)) {
                break;
            }
            s = next;
        }
        return s.replaceAll("^[\\s,.:;!?-]+|[\\s.!?,;:]+$", "").trim();
    }

    public static String extractWakeCommand(String raw, String assistantName) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        String trimmed = raw.trim();
        String custom = (assistantName == null ? "" : assistantName.trim().toLowerCase(Locale.ROOT));
        String wakeNames = "jarvis|geanz|gians|gans|jens|genz|jeans|genes" +
                (!custom.isEmpty() && !"geanz".equals(custom) && !"jarvis".equals(custom) ? "|" + Pattern.quote(custom) : "");
        Pattern p = Pattern.compile(
                "^(?:(?:hai|halo|hay|hey|hei|oke|ok|hi)\\s+)?(?:" + wakeNames + ")\\b[,:\\s\\-]*(.*)$",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.DOTALL
        );
        Matcher m = p.matcher(trimmed);
        if (!m.matches()) {
            return null;
        }
        String rest = m.group(1) == null ? "" : m.group(1).trim();
        rest = POLITE_PREFIX.matcher(rest).replaceFirst("").replaceAll("^[\\s,.:;!?-]+|[\\s.!?,;:]+$", "").trim();
        return rest.isEmpty() ? "__WAKE_PING__" : rest;
    }

    public static String normalizePhone(String rawPhone) {
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < rawPhone.length(); i++) {
            char c = rawPhone.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            }
        }
        String d = digits.toString();
        if (d.startsWith("0")) {
            d = "62" + d.substring(1);
        }
        return d;
    }

    private static String stripCasualTail(String text) {
        String s = text == null ? "" : text.trim();
        for (int i = 0; i < 2; i++) {
            String next = CASUAL_TAIL_PATTERN.matcher(s).replaceFirst("").trim();
            if (next.equals(s)) break;
            s = next;
        }
        return s;
    }

    private static String normalizeBrowserHint(String rawBrowser) {
        String b = (rawBrowser == null ? "" : rawBrowser).trim().toLowerCase(Locale.ROOT);
        if (b.startsWith("brave")) return "brave";
        if (b.startsWith("chrom")) return "chrome";
        if ("firefox".equals(b) || "edge".equals(b) || "opera".equals(b)) return b;
        return "";
    }

    public static Route route(String input) {
        String clean = stripWakePrefix(input);
        if (clean.isEmpty()) {
            return new Route("llm_chat", "");
        }
        String cleanNoTail = stripCasualTail(clean);

        if (LOCAL_CLOCK_PATTERN.matcher(cleanNoTail).matches()) {
            return new Route("local_clock", clean);
        }

        Matcher mRemote = REMOTE_PREFIX.matcher(clean);
        if (mRemote.matches()) {
            return new Route("remote_pc", mRemote.group(1).trim());
        }

        Matcher mGod = GODMODE_PREFIX.matcher(clean);
        if (mGod.matches()) {
            return new Route("godmode_council", mGod.group(1).trim());
        }

        Matcher mRemember = REMEMBER_PREFIX.matcher(clean);
        if (mRemember.matches()) {
            return new Route("remember", mRemember.group(1).trim());
        }

        Matcher mRecall = RECALL_PATTERN.matcher(clean);
        if (mRecall.matches()) {
            return new Route("recall", mRecall.group(1).trim());
        }

        String lower = clean.toLowerCase(Locale.ROOT);
        if (TORCH_ON_PATTERN.matcher(clean).matches()) {
            return new Route("torch", "on");
        }
        if (TORCH_OFF_PATTERN.matcher(clean).matches()) {
            return new Route("torch", "off");
        }
        if (lower.equals("senter") || lower.equals("flash") || lower.equals("flashlight")) {
            return new Route("torch", "toggle");
        }

        Matcher mVol = VOLUME_PATTERN.matcher(clean);
        if (mVol.matches()) {
            String verb = mVol.group(1).toLowerCase(Locale.ROOT);
            if (verb.startsWith("kecil") || verb.startsWith("turun") || verb.startsWith("pelan")) {
                return new Route("volume_control", "down");
            }
            if (verb.startsWith("mute") || verb.startsWith("senyap")) {
                return new Route("volume_control", "mute");
            }
            return new Route("volume_control", "up");
        }

        Matcher mPanel = PANEL_PATTERN.matcher(clean);
        if (mPanel.matches()) {
            String target = mPanel.group(1).toLowerCase(Locale.ROOT).replace("-", "");
            if ("baterai".equals(target)) target = "battery";
            if ("layar".equals(target)) target = "display";
            return new Route("system_panel", target);
        }

        Matcher mToggle = SYS_TOGGLE_PATTERN.matcher(clean);
        if (mToggle.matches()) {
            boolean on = mToggle.group(1).toLowerCase(Locale.ROOT).matches("^(?:nyalakan|hidupkan|aktifkan)$");
            String what = mToggle.group(2).toLowerCase(Locale.ROOT).replace("-", "");
            if (what.contains("wifi")) return new Route("sys_toggle", on ? "wifi_on" : "wifi_off");
            if (what.contains("data") || what.contains("internet")) return new Route("sys_toggle", on ? "data_on" : "data_off");
            if (what.contains("bluetooth")) return new Route("sys_toggle", on ? "bt_on" : "bt_off");
            if (what.contains("gelap") || what.contains("dark")) return new Route("sys_toggle", on ? "dark_on" : "dark_off");
            if (what.contains("terang")) return new Route("sys_toggle", on ? "dark_off" : "dark_on");
            if (what.contains("baterai")) return new Route("sys_toggle", on ? "saver_on" : "saver_off");
        }

        if (DARK_MODE_SHORT.matcher(clean).matches()) {
            boolean light = lower.contains("terang") || lower.contains("light");
            return new Route("sys_toggle", light ? "dark_off" : "dark_on");
        }

        Matcher mBright = BRIGHTNESS_PATTERN.matcher(clean);
        if (mBright.matches()) {
            int pct = Math.max(5, Math.min(100, Integer.parseInt(mBright.group(1))));
            return new Route("brightness", String.valueOf(pct));
        }

        Matcher mMedia = MEDIA_CTRL_PATTERN.matcher(clean);
        if (mMedia.matches()) {
            if (mMedia.group(1) != null) return new Route("media_control", "next");
            if (mMedia.group(2) != null || lower.contains("previous")) return new Route("media_control", "prev");
            return new Route("media_control", "playpause");
        }

        if (CLEAN_CACHE_PATTERN.matcher(clean).matches()) {
            return new Route("clean_cache", "");
        }

        Matcher mDevMode = DEVICE_MODE_PATTERN.matcher(cleanNoTail);
        if (mDevMode.matches()) {
            String rawMode = mDevMode.group(1) == null ? "dewa" : mDevMode.group(1).toLowerCase(Locale.ROOT);
            if (rawMode.contains("game") || rawMode.contains("gaming") || rawMode.contains("turbo")) return new Route("device_mode", "gaming");
            if (rawMode.contains("hemat")) return new Route("device_mode", "hemat");
            if (rawMode.contains("normal") || rawMode.contains("standar") || rawMode.contains("seimbang")) return new Route("device_mode", "normal");
            return new Route("device_mode", "dewa");
        }

        String cleanAction = CONVERSATIONAL_LEAD_PATTERN.matcher(cleanNoTail).replaceFirst("").trim();
        String lowAction = cleanAction.toLowerCase(Locale.ROOT);
        boolean isQueryOrNegative = (input != null && input.contains("?"))
                || EXPLAIN_GUARD_PATTERN.matcher(cleanAction).find()
                || lowAction.contains("jangan ")
                || lowAction.contains("bukan suruh");
        if (!isQueryOrNegative && CLOSE_ALL_APPS_SIGNAL.matcher(cleanAction).find()) {
            return new Route("close_all_apps", "");
        }

        if (DEEP_CLEAN_PATTERN.matcher(cleanNoTail).matches()) {
            return new Route("deep_clean_hp", "");
        }
        if (!isQueryOrNegative && !lowAction.contains("bukan ")
                && BROAD_DEEP_CLEAN_SIGNAL.matcher(cleanAction).find()) {
            return new Route("deep_clean_hp", "");
        }

        Matcher mRot = SETTING_ROTATE_PATTERN.matcher(cleanNoTail);
        if (mRot.matches()) {
            boolean on = mRot.group(1).toLowerCase(Locale.ROOT).matches("^(?:aktifkan|nyalakan)$");
            return new Route("device_setting", on ? "rotasi_on" : "rotasi_off");
        }

        Matcher mDnd = SETTING_DND_PATTERN.matcher(cleanNoTail);
        if (mDnd.matches()) {
            boolean on = mDnd.group(1).toLowerCase(Locale.ROOT).matches("^(?:aktifkan|nyalakan)$");
            return new Route("device_setting", on ? "dnd_on" : "dnd_off");
        }

        Matcher mAb = SETTING_AUTOBRIGHT_PATTERN.matcher(cleanNoTail);
        if (mAb.matches()) {
            boolean on = mAb.group(1).toLowerCase(Locale.ROOT).matches("^(?:aktifkan|nyalakan)$");
            return new Route("device_setting", on ? "autobright_on" : "autobright_off");
        }

        Matcher mHz = SETTING_HZ_PATTERN.matcher(cleanNoTail);
        if (mHz.matches()) {
            return new Route("device_setting", "hz_" + mHz.group(1));
        }

        Matcher mAnim = SETTING_ANIM_PATTERN.matcher(cleanNoTail);
        if (mAnim.matches()) {
            String v = mAnim.group(1).toLowerCase(Locale.ROOT);
            return new Route("device_setting", "anim_" + ("mati".equals(v) ? "0" : v));
        }

        Matcher mTimeout = SETTING_TIMEOUT_PATTERN.matcher(cleanNoTail);
        if (mTimeout.matches()) {
            int n = Integer.parseInt(mTimeout.group(1));
            int sec = mTimeout.group(2).toLowerCase(Locale.ROOT).startsWith("m") ? n * 60 : n;
            return new Route("device_setting", "timeout_" + sec);
        }

        Matcher mVolStream = SETTING_VOL_STREAM_PATTERN.matcher(cleanNoTail);
        if (mVolStream.matches()) {
            String k = mVolStream.group(1).toLowerCase(Locale.ROOT);
            String streamKey = k.startsWith("m") ? "media" : (k.startsWith("a") ? "alarm" : (k.startsWith("n") ? "notif" : "ring"));
            return new Route("device_setting", "vol_" + streamKey + "_" + mVolStream.group(2));
        }

        if (SCREENSHOT_SAVE_PATTERN.matcher(cleanNoTail).matches()) {
            return new Route("device_setting", "screenshot_save");
        }

        String cleanNorm = stripCasualTail(GameVisionAnalyzer.normalizeStretchedWords(cleanNoTail));
        if (SHIZUKU_PATTERN.matcher(cleanNoTail).matches()) {
            return new Route("check_shizuku", "");
        }

        boolean looksQuestionOrScold = QUESTION_GAME_GUARD.matcher(cleanNorm).find();

        if (!looksQuestionOrScold) {
            Matcher mGamePro = GAME_PRO_PATTERN.matcher(cleanNorm);
            if (mGamePro.matches()) {
                return new Route("game_coach_play", mGamePro.group(1).trim());
            }

            if (DIRECT_COMBAT_PATTERN.matcher(cleanNorm).matches()) {
                return new Route("game_coach_play", cleanNorm);
            }
        }

        Matcher mTrouble = TROUBLESHOOT_PATTERN.matcher(cleanNoTail);
        if (mTrouble.matches()) {
            String topic = mTrouble.group(1) == null ? "" : mTrouble.group(1).trim();
            return new Route("auto_troubleshoot", topic.isEmpty() ? clean : topic);
        }

        Matcher mTeach = TEACH_SKILL_PATTERN.matcher(clean);
        if (mTeach.matches()) {
            return new Route("learn_skill_note", mTeach.group(1).trim());
        }

        if (BRAIN_STATS_PATTERN.matcher(cleanNoTail).matches()) {
            return new Route("agent_brain_stats", "");
        }

        if (!looksQuestionOrScold) {
            Matcher mPlayGame = PLAY_GAME_PATTERN.matcher(cleanNorm);
            if (mPlayGame.matches()) {
                String gArg = mPlayGame.group(1) == null ? "" : mPlayGame.group(1).toLowerCase(Locale.ROOT);
                if (cleanNorm.contains("gamenya") || cleanNorm.contains("game ini")
                        || gArg.contains("mobile legend") || gArg.contains("mlbb") || gArg.equals("ml")) {
                    return new Route("game_coach_play", clean);
                }
                return new Route("ui_agent", clean);
            }
        }

        if (TOP_APPS_PATTERN.matcher(clean).matches()) {
            return new Route("top_apps", "");
        }

        Matcher mForce = FORCE_STOP_PATTERN.matcher(clean);
        if (mForce.matches()) {
            return new Route("force_stop", mForce.group(1).trim());
        }

        Matcher mScreen = SCREEN_VISION_PATTERN.matcher(clean);
        if (mScreen.matches()) {
            String extra = mScreen.group(1) == null ? "" : mScreen.group(1).trim();
            return new Route("screen_vision", extra.isEmpty() ? "Jelaskan apa yang sedang tampil di layar HP ini dengan ringkas dan bermanfaat." : extra);
        }

        Matcher mUiAgent = UI_AGENT_PATTERN.matcher(clean);
        if (mUiAgent.matches()) {
            return new Route("ui_agent", mUiAgent.group(1).trim());
        }

        Matcher mReplyNotif = REPLY_NOTIF_PATTERN.matcher(clean);
        if (mReplyNotif.matches()) {
            return new Route("reply_notification", mReplyNotif.group(1).trim() + "|" + mReplyNotif.group(2).trim());
        }

        Matcher mSmartReply = SMART_REPLY_PATTERN.matcher(cleanNorm);
        if (mSmartReply.matches() && !QUESTION_GAME_GUARD.matcher(cleanNorm).find()) {
            String who = mSmartReply.group(1) == null ? "" : mSmartReply.group(1).trim();
            String cleanedWho = who.replaceAll("(?i)\\b(?:nya|bangsat|anjing|tolol|bego|goblok|cuk|cok|lah|dong|deh|sih|nih|ya|cepat|sekarang|langsung|aja)\\b", "").trim();
            return new Route("smart_reply_chat", cleanedWho);
        }

        Matcher mReadNotif = READ_NOTIFS_PATTERN.matcher(clean);
        if (mReadNotif.matches()) {
            return new Route("read_notifications", mReadNotif.group(1) == null ? "" : mReadNotif.group(1).trim());
        }

        if (GLOBAL_NAV_PATTERN.matcher(clean).matches()) {
            if (lower.contains("kunci")) return new Route("global_nav", "lock");
            if (lower.contains("bawah")) return new Route("global_nav", "scroll_down");
            if (lower.contains("atas")) return new Route("global_nav", "scroll_up");
            if (lower.contains("notifikasi")) return new Route("global_nav", "notifications");
            if (lower.contains("quick")) return new Route("global_nav", "quick_settings");
            if (lower.contains("beranda")) return new Route("global_nav", "home");
            return new Route("global_nav", "back");
        }

        if (APP_USAGE_PATTERN.matcher(clean).matches()) {
            return new Route("app_usage", "");
        }

        if (ORGANIZE_DOWNLOADS_PATTERN.matcher(clean).matches()) {
            return new Route("organize_downloads", "");
        }

        if (BRIEFING_PATTERN.matcher(clean).matches()) {
            return new Route("smart_briefing", clean);
        }

        if (LEARN_DEVICE_PATTERN.matcher(clean).matches()) {
            return new Route("learn_device", clean);
        }

        if (LARGE_FILES_PATTERN.matcher(clean).matches()) {
            return new Route("find_large_files", "");
        }

        Matcher mReadFile = READ_FILE_PATTERN.matcher(clean);
        if (mReadFile.matches()) {
            String pathArg = mReadFile.group(1) != null ? mReadFile.group(1) : mReadFile.group(2);
            return new Route("read_phone_file", pathArg == null ? "" : pathArg.trim());
        }

        Matcher mSearchFile = SEARCH_FILES_PATTERN.matcher(cleanNoTail);
        if (mSearchFile.matches()) {
            return new Route("search_phone_files", mSearchFile.group(1).trim());
        }

        Matcher mData = READ_DATA_PATTERN.matcher(cleanNoTail);
        if (mData.matches()) {
            String kindRaw = mData.group(1).toLowerCase(Locale.ROOT);
            String query = mData.group(2) == null ? "" : mData.group(2).trim();
            String kind = "all";
            if (kindRaw.contains("kontak") || kindRaw.contains("nomor")) kind = "contacts";
            else if (kindRaw.contains("sms")) kind = "sms";
            else if (kindRaw.contains("panggilan") || kindRaw.contains("telepon")) kind = "call_log";
            else if (kindRaw.contains("kalender") || kindRaw.contains("jadwal") || kindRaw.contains("agenda")) kind = "calendar";
            return new Route("read_phone_data", query.isEmpty() ? kind : (kind + "|" + query));
        }

        Matcher mFiles = LIST_FILES_PATTERN.matcher(clean);
        if (mFiles.matches()) {
            return new Route("list_files", mFiles.group(1) == null ? "" : mFiles.group(1).trim());
        }

        Matcher mAlarm = ALARM_PATTERN.matcher(clean);
        if (mAlarm.matches()) {
            int hour = Integer.parseInt(mAlarm.group(1));
            int minute = Integer.parseInt(mAlarm.group(2));
            if (hour >= 0 && hour <= 23 && minute >= 0 && minute <= 59) {
                String label = mAlarm.group(3) == null ? "GEANZ Alarm" : mAlarm.group(3).trim();
                if (label.isEmpty()) label = "GEANZ Alarm";
                return new Route("set_alarm", hour + ":" + String.format(Locale.US, "%02d", minute) + "|" + label);
            }
        }

        Matcher mTimer = TIMER_PATTERN.matcher(clean);
        if (mTimer.matches()) {
            long amount;
            try {
                amount = Long.parseLong(mTimer.group(1));
            } catch (NumberFormatException e) {
                amount = 60L;
            }
            String unit = mTimer.group(2).toLowerCase(Locale.ROOT);
            long mult = unit.equals("jam") ? 3600L : (unit.equals("menit") ? 60L : 1L);
            int seconds = (int) Math.max(1L, Math.min(86_400L * 7L, amount * mult));
            String label = mTimer.group(3) == null ? "Timer GEANZ" : mTimer.group(3).trim();
            if (label.isEmpty()) label = "Timer GEANZ";
            return new Route("set_timer", seconds + "|" + label);
        }

        Matcher mWa = WA_PATTERN.matcher(clean);
        if (mWa.matches()) {
            String phone = normalizePhone(mWa.group(1));
            String msg = mWa.group(2).trim();
            if (!phone.isEmpty() && !msg.isEmpty()) {
                return new Route("whatsapp_send", phone + "|" + msg);
            }
        }

        Matcher mYt = YT_PATTERN.matcher(clean);
        if (mYt.matches()) {
            return new Route("youtube_search", mYt.group(1).trim());
        }

        Matcher mGoogle = GOOGLE_PATTERN.matcher(clean);
        if (mGoogle.matches()) {
            return new Route("google_search", mGoogle.group(1).trim());
        }

        Matcher mMaps = MAPS_PATTERN.matcher(clean);
        if (mMaps.matches()) {
            return new Route("maps_search", mMaps.group(1).trim());
        }

        Matcher mDial = DIAL_PATTERN.matcher(clean);
        if (mDial.matches()) {
            return new Route("dial_number", mDial.group(1).replaceAll("[^+0-9]", ""));
        }

        if (CLIPBOARD_READ_PATTERN.matcher(clean).matches()) {
            return new Route("clipboard_analyze", clean);
        }

        Matcher mUrl = URL_EXTRACT_PATTERN.matcher(clean);
        if (mUrl.find() && !lower.contains("di laptop")) {
            return new Route("read_url", mUrl.group(1) + "|" + clean);
        }

        Matcher mClip = CLIPBOARD_PATTERN.matcher(clean);
        if (mClip.matches()) {
            return new Route("clipboard_copy", mClip.group(1).trim());
        }

        if (!EXPLAIN_GUARD_PATTERN.matcher(clean).find() && STATUS_QUERY_PATTERN.matcher(clean).matches()) {
            return new Route("device_status", clean);
        }

        if (lower.equals("status") || lower.equals("status hp") || lower.equals("diagnostik hp")) {
            return new Route("device_status", clean);
        }

        Matcher mOpenBrowser = OPEN_IN_BROWSER_PATTERN.matcher(cleanNoTail);
        if (mOpenBrowser.matches()) {
            String site = stripCasualTail(mOpenBrowser.group(1).trim());
            String browserHint = normalizeBrowserHint(mOpenBrowser.group(2));
            if (!site.isEmpty()) {
                return new Route("open_browser", browserHint.isEmpty() ? site : (site + "|" + browserHint));
            }
        }

        Matcher mOpen = OPEN_APP_PATTERN.matcher(cleanNoTail);
        if (mOpen.matches()) {
            String target = stripCasualTail(
                    mOpen.group(1).trim()
                            .replaceFirst("^(?i)(?:aplikasi|app)\\s+", "")
            ).trim();
            if (!target.isEmpty()
                    && !OPEN_APP_NON_APP_WORD.matcher(target).find()
                    && target.split("\\s+").length <= 3) {
                return new Route("open_app", target.toLowerCase(Locale.ROOT));
            }
        }

        return new Route("llm_chat", clean);
    }
}
