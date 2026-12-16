package id.geanz.assistant.core;

import org.junit.Test;
import static org.junit.Assert.*;

public class IntentRouterTest {

    @Test
    public void stripsWakePrefixAndRoutesStatus() {
        IntentRouter.Route r = IntentRouter.route("Hai Jarvis, cek baterai dan RAM HP dong");
        assertEquals("device_status", r.tool);
    }

    @Test
    public void routesOpenAppCleanly() {
        IntentRouter.Route r = IntentRouter.route("Ok Geanz tolong buka WhatsApp");
        assertEquals("open_app", r.tool);
        assertEquals("whatsapp", r.arg);

        IntentRouter.Route r2 = IntentRouter.route("buka aplikasi Canta");
        assertEquals("open_app", r2.tool);
        assertEquals("canta", r2.arg);

        IntentRouter.Route r3 = IntentRouter.route("Buka YouTube dong");
        assertEquals("open_app", r3.tool);
        assertEquals("youtube", r3.arg);

        IntentRouter.Route r4 = IntentRouter.route("Buka YouTube dong di browser");
        assertEquals("open_browser", r4.tool);
        assertEquals("YouTube", r4.arg);

        IntentRouter.Route r5 = IntentRouter.route("Buka YouTube di Brave dong");
        assertEquals("open_browser", r5.tool);
        assertEquals("YouTube|brave", r5.arg);

        IntentRouter.Route r6 = IntentRouter.route("buka youtube di bravee bbrosser");
        assertEquals("open_browser", r6.tool);
        assertEquals("youtube|brave", r6.arg);

        IntentRouter.Route r7 = IntentRouter.route("buka catatan keuangan yang ada di catatan");
        assertEquals("llm_chat", r7.tool);
    }

    @Test
    public void routesAlarmAndTimer() {
        IntentRouter.Route alarm = IntentRouter.route("pasang alarm jam 06:30 bangun pagi");
        assertEquals("set_alarm", alarm.tool);
        assertEquals("6:30|bangun pagi", alarm.arg);

        IntentRouter.Route timerMin = IntentRouter.route("pasang timer 10 menit");
        assertEquals("set_timer", timerMin.tool);
        assertEquals("600|Timer GEANZ", timerMin.arg);

        IntentRouter.Route timerSec = IntentRouter.route("timer 45 detik");
        assertEquals("set_timer", timerSec.tool);
        assertEquals("45|Timer GEANZ", timerSec.arg);
    }

    @Test
    public void routesSearchAndWhatsapp() {
        IntentRouter.Route yt = IntentRouter.route("cari di youtube lo-fi chill");
        assertEquals("youtube_search", yt.tool);
        assertEquals("lo-fi chill", yt.arg);

        IntentRouter.Route gg = IntentRouter.route("google cuaca jakarta hari ini");
        assertEquals("google_search", gg.tool);
        assertEquals("cuaca jakarta hari ini", gg.arg);

        IntentRouter.Route wa = IntentRouter.route("kirim wa ke 081234567890 halo bro");
        assertEquals("whatsapp_send", wa.tool);
        assertEquals("6281234567890|halo bro", wa.arg);
    }

    @Test
    public void routesMemoryAndRemoteAndChat() {
        IntentRouter.Route rem = IntentRouter.route("ingat: wifi rumah passnya 12345");
        assertEquals("remember", rem.tool);
        assertEquals("wifi rumah passnya 12345", rem.arg);

        IntentRouter.Route rec = IntentRouter.route("apa yang kamu ingat tentang wifi");
        assertEquals("recall", rec.tool);
        assertEquals("wifi", rec.arg);

        IntentRouter.Route pc = IntentRouter.route("di laptop: buka chrome");
        assertEquals("remote_pc", pc.tool);
        assertEquals("buka chrome", pc.arg);

        IntentRouter.Route chat = IntentRouter.route("jelaskan perbedaan RAM dan ZRAM di Android");
        assertEquals("llm_chat", chat.tool);
        assertEquals("jelaskan perbedaan RAM dan ZRAM di Android", chat.arg);
    }

    @Test
    public void extractsWakeWordHandsFreeSafely() {
        assertEquals("cek baterai hp", IntentRouter.extractWakeCommand("Hai Geanz cek baterai hp", "GEANZ"));
        assertEquals("buka WhatsApp", IntentRouter.extractWakeCommand("Halo Jarvis, tolong buka WhatsApp", "GEANZ"));
        assertEquals("__WAKE_PING__", IntentRouter.extractWakeCommand("Hai Geanz", "GEANZ"));
        assertEquals("__WAKE_PING__", IntentRouter.extractWakeCommand("halo jarvis", "GEANZ"));
        assertNull(IntentRouter.extractWakeCommand("wah cuaca di luar mendung nih", "GEANZ"));
        assertNull(IntentRouter.extractWakeCommand("", "GEANZ"));
    }

    @Test
    public void routesTorchVolumePanelsMapsAndDial() {
        assertEquals("torch", IntentRouter.route("nyalakan senter").tool);
        assertEquals("on", IntentRouter.route("nyalakan senter").arg);
        assertEquals("off", IntentRouter.route("matikan senter").arg);
        assertEquals("toggle", IntentRouter.route("senter").arg);

        assertEquals("volume_control", IntentRouter.route("keraskan suara").tool);
        assertEquals("up", IntentRouter.route("keraskan suara").arg);
        assertEquals("down", IntentRouter.route("kecilkan volume").arg);
        assertEquals("mute", IntentRouter.route("mute suara hp").arg);

        assertEquals("system_panel", IntentRouter.route("buka pengaturan wifi").tool);
        assertEquals("wifi", IntentRouter.route("buka pengaturan wifi").arg);
        assertEquals("bluetooth", IntentRouter.route("pengaturan bluetooth").arg);
        assertEquals("battery", IntentRouter.route("pengaturan baterai").arg);

        IntentRouter.Route maps = IntentRouter.route("arah ke Stasiun Gambir");
        assertEquals("maps_search", maps.tool);
        assertEquals("Stasiun Gambir", maps.arg);

        IntentRouter.Route dial = IntentRouter.route("telepon 08123456789");
        assertEquals("dial_number", dial.tool);
        assertEquals("08123456789", dial.arg);

        IntentRouter.Route clipRead = IntentRouter.route("ringkas isi clipboard");
        assertEquals("clipboard_analyze", clipRead.tool);

        IntentRouter.Route urlRead = IntentRouter.route("ringkas artikel https://id.wikipedia.org/wiki/Indonesia");
        assertEquals("read_url", urlRead.tool);
        assertTrue(urlRead.arg.startsWith("https://id.wikipedia.org/wiki/Indonesia|"));
    }

    @Test
    public void routesShizukuMediaAndScreenVisionCommands() {
        assertEquals("sys_toggle", IntentRouter.route("matikan wifi").tool);
        assertEquals("wifi_off", IntentRouter.route("matikan wifi").arg);
        assertEquals("dark_on", IntentRouter.route("aktifkan mode gelap").arg);
        assertEquals("saver_on", IntentRouter.route("aktifkan hemat baterai").arg);

        assertEquals("brightness", IntentRouter.route("atur kecerahan layar ke 75%").tool);
        assertEquals("75", IntentRouter.route("atur kecerahan layar ke 75%").arg);

        assertEquals("media_control", IntentRouter.route("lanjut lagu").tool);
        assertEquals("next", IntentRouter.route("lanjut lagu").arg);
        assertEquals("playpause", IntentRouter.route("jeda musik").arg);

        assertEquals("clean_cache", IntentRouter.route("bersihkan cache hp").tool);
        assertEquals("top_apps", IntentRouter.route("cek aplikasi berat").tool);
        assertEquals("force_stop", IntentRouter.route("paksa berhenti Instagram").tool);
        assertEquals("Instagram", IntentRouter.route("paksa berhenti Instagram").arg);
        assertEquals("screen_vision", IntentRouter.route("lihat layarku ada error apa").tool);

        assertEquals("read_notifications", IntentRouter.route("cek notifikasi masuk").tool);
        assertEquals("", IntentRouter.route("cek notifikasi masuk").arg);
        assertEquals("WhatsApp", IntentRouter.route("cek pesan wa dari WhatsApp").arg);
        IntentRouter.Route rep = IntentRouter.route("balas chat dari Margaretha: oke siap otw");
        assertEquals("reply_notification", rep.tool);
        assertEquals("Margaretha|oke siap otw", rep.arg);

        assertEquals("global_nav", IntentRouter.route("kunci layar").tool);
        assertEquals("lock", IntentRouter.route("kunci layar").arg);
        assertEquals("scroll_down", IntentRouter.route("scroll ke bawah").arg);
        assertEquals("app_usage", IntentRouter.route("cek pemakaian aplikasi").tool);
        assertEquals("ui_agent", IntentRouter.route("otomatiskan buka YouTube dan putar musik lofi").tool);
        assertEquals("find_large_files", IntentRouter.route("cari file paling besar di hp").tool);
        assertEquals("organize_downloads", IntentRouter.route("rapikan folder download").tool);
        assertEquals("organize_downloads", IntentRouter.route("susun file yang berantakan jadi rapi").tool);
        assertEquals("list_files", IntentRouter.route("cek folder download").tool);
        assertEquals("smart_briefing", IntentRouter.route("briefing pintar sekarang").tool);
        assertEquals("smart_briefing", IntentRouter.route("kasih saran terbaik buatku").tool);
        assertEquals("learn_device", IntentRouter.route("pelajari hp ini agar enak scroll").tool);
        assertEquals("learn_device", IntentRouter.route("kenali aplikasi di perangkat saya").tool);
    }

    @Test
    public void routesModeDewaDeepCleanSettingsAndGameControl() {
        IntentRouter.Route dewa = IntentRouter.route("aktifkan mode dewa");
        assertEquals("device_mode", dewa.tool);
        assertEquals("dewa", dewa.arg);

        IntentRouter.Route smooth = IntentRouter.route("tampilan smooth 120hz");
        assertEquals("device_mode", smooth.tool);
        assertEquals("dewa", smooth.arg);

        IntentRouter.Route gameMode = IntentRouter.route("mode gaming");
        assertEquals("device_mode", gameMode.tool);
        assertEquals("gaming", gameMode.arg);

        IntentRouter.Route hematMode = IntentRouter.route("aktifkan mode hemat daya");
        assertEquals("device_mode", hematMode.tool);
        assertEquals("hemat", hematMode.arg);

        assertEquals("sys_toggle", IntentRouter.route("aktifkan hemat baterai").tool);

        assertEquals("deep_clean_hp", IntentRouter.route("bersihkan total hp").tool);
        assertEquals("deep_clean_hp", IntentRouter.route("deep clean").tool);

        IntentRouter.Route rot = IntentRouter.route("aktifkan rotasi otomatis");
        assertEquals("device_setting", rot.tool);
        assertEquals("rotasi_on", rot.arg);

        IntentRouter.Route dnd = IntentRouter.route("aktifkan jangan ganggu");
        assertEquals("device_setting", dnd.tool);
        assertEquals("dnd_on", dnd.arg);

        IntentRouter.Route hz = IntentRouter.route("set refresh rate 120hz");
        assertEquals("device_setting", hz.tool);
        assertEquals("hz_120", hz.arg);

        IntentRouter.Route anim = IntentRouter.route("atur skala animasi 0.25x");
        assertEquals("device_setting", anim.tool);
        assertEquals("anim_0.25", anim.arg);

        IntentRouter.Route timeout = IntentRouter.route("atur layar mati 2 menit");
        assertEquals("device_setting", timeout.tool);
        assertEquals("timeout_120", timeout.arg);

        IntentRouter.Route vol = IntentRouter.route("atur volume media 85%");
        assertEquals("device_setting", vol.tool);
        assertEquals("vol_media_85", vol.arg);

        IntentRouter.Route shot = IntentRouter.route("ambil screenshot sekarang");
        assertEquals("device_setting", shot.tool);
        assertEquals("screenshot_save", shot.arg);

        IntentRouter.Route playDelta = IntentRouter.route("mainkan delta force dan maju");
        assertEquals("ui_agent", playDelta.tool);

        IntentRouter.Route openDelta = IntentRouter.route("buka delta force");
        assertEquals("open_app", openDelta.tool);
        assertEquals("delta force", openDelta.arg);

        IntentRouter.Route proGame = IntentRouter.route("mode pro delta force");
        assertEquals("game_coach_play", proGame.tool);
        assertEquals("delta force", proGame.arg);

        IntentRouter.Route trouble = IntentRouter.route("diagnosa dan perbaiki hp lemot");
        assertEquals("auto_troubleshoot", trouble.tool);
        assertEquals("hp lemot", trouble.arg);

        IntentRouter.Route teach = IntentRouter.route("ajarkan skill baru: di delta force pakai strafe_fire");
        assertEquals("learn_skill_note", teach.tool);
        assertTrue(teach.arg.contains("strafe_fire"));

        assertEquals("agent_brain_stats", IntentRouter.route("apa yang sudah kamu pelajari").tool);

        // Combat slang phrases trigger Pro Game Coach directly; questions never accidentally launch games
        assertEquals("game_coach_play", IntentRouter.route("majuuu dan serang").tool);
        assertEquals("game_coach_play", IntentRouter.route("serangggg").tool);
        assertEquals("game_coach_play", IntentRouter.route("aku suruh km mainkan full kontrol").tool);
        assertEquals("game_coach_play", IntentRouter.route("mainkan dan menangkan selayaknya pro").tool);

        assertEquals("llm_chat", IntentRouter.route("lu ngertii ngk sih cara mainnyaa jawab").tool);
        assertEquals("llm_chat", IntentRouter.route("gue tanyaa bukan suruh main").tool);
        assertEquals("llm_chat", IntentRouter.route("lu ngapain ngebuka game tadi").tool);

        // Natural deep phone cleanup & recycler cleanup route deterministically to deep_clean_hp
        assertEquals("deep_clean_hp", IntentRouter.route("Oke lakukan pembersihan penuh pada handphone ini cari cicak-cica yang sampah-sampah bersihkan").tool);
        assertEquals("deep_clean_hp", IntentRouter.route("bersihkan mendalam semua aplikasi semua sampah").tool);
        assertEquals("deep_clean_hp", IntentRouter.route("hapus sampah recycler dan temp sekarang").tool);
        assertEquals("llm_chat", IntentRouter.route("apa fungsi pembersihan penuh godmode?").tool);

        // Close all open/recent apps routes deterministically to close_all_apps while questions stay llm_chat
        assertEquals("close_all_apps", IntentRouter.route("close semua aplikasi yang terbuka sekarang").tool);
        assertEquals("close_all_apps", IntentRouter.route("bukan OLX maksudku aplikasi kan kebuka nih banyak nih di closing satu-satu anjing").tool);
        assertEquals("close_all_apps", IntentRouter.route("tutup semua recent apps").tool);
        assertEquals("llm_chat", IntentRouter.route("mana yang udah ketutup masih kebuka semua").tool);
    }
}
