package id.geanz.assistant.data;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import id.geanz.assistant.core.AgentSkillMemory;
import id.geanz.assistant.core.CognitiveSkills;
import id.geanz.assistant.core.NativeBridge;

public final class MemoryDb extends SQLiteOpenHelper {

    private static final String DB_NAME = "geanz_mobile.db";
    private static final int DB_VERSION = 10;
    private volatile String activeFtsModule = "";

    public static final class ChatTurn {
        public final String role;
        public final String content;

        public ChatTurn(String role, String content) {
            this.role = role == null ? "user" : role;
            this.content = content == null ? "" : content;
        }
    }

    public MemoryDb(Context context) {
        super(context, DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS memories (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "content TEXT NOT NULL," +
                "tags TEXT DEFAULT ''," +
                "importance INTEGER DEFAULT 1," +
                "created_at TEXT NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS user_profile (" +
                "key TEXT PRIMARY KEY," +
                "value TEXT NOT NULL," +
                "importance INTEGER DEFAULT 3," +
                "updated_at TEXT NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS chat_logs (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "role TEXT NOT NULL," +
                "content TEXT NOT NULL," +
                "tool TEXT DEFAULT ''," +
                "created_at TEXT NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS agent_lessons (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "kind TEXT NOT NULL DEFAULT 'tip'," +
                "app_pkg TEXT DEFAULT ''," +
                "trigger_text TEXT DEFAULT ''," +
                "failed_action TEXT DEFAULT ''," +
                "root_cause TEXT DEFAULT ''," +
                "working_solution TEXT NOT NULL," +
                "success_count INTEGER DEFAULT 1," +
                "last_used_at TEXT NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS hud_profiles (" +
                "pkg TEXT NOT NULL," +
                "label TEXT NOT NULL," +
                "rx INTEGER NOT NULL," +
                "ry INTEGER NOT NULL," +
                "kind TEXT DEFAULT 'button'," +
                "confidence INTEGER DEFAULT 2," +
                "updated_at TEXT NOT NULL," +
                "PRIMARY KEY (pkg, label))");
        ensureFtsTable(db);
        seedPretrainedArenaKnowledge(db);
    }

    private void ensureFtsTable(SQLiteDatabase db) {
        if (!activeFtsModule.isEmpty()) return;
        for (String mod : new String[]{"fts5", "fts4"}) {
            try {
                db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING " + mod
                        + "(content, tags, content='memories', content_rowid='id')");
                activeFtsModule = mod;
                return;
            } catch (Throwable ignored) {
                try {
                    db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING " + mod + "(content, tags)");
                    activeFtsModule = mod;
                    return;
                } catch (Throwable ignored2) {
                }
            }
        }
        activeFtsModule = "like";
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            try {
                db.execSQL("ALTER TABLE memories ADD COLUMN importance INTEGER DEFAULT 1");
            } catch (Exception ignored) {
            }
        }
        onCreate(db);
        if (oldVersion < 3) {
            try {
                db.execSQL("DELETE FROM memories WHERE LOWER(content) LIKE '%''cinta''%' OR LOWER(content) LIKE '%\"cinta\"%' OR LOWER(content) LIKE '%nama cinta%'");
            } catch (Exception ignored) {
            }
        }
        if (oldVersion < 4) {
            try {
                db.execSQL("DELETE FROM agent_lessons WHERE working_solution LIKE '%875,705%' OR failed_action='ui_agent' AND root_cause LIKE '%429%'");
            } catch (Exception ignored) {
            }
        }
        if (oldVersion < 5) {
            try {
                db.execSQL("DELETE FROM agent_lessons WHERE root_cause LIKE '%429%' OR root_cause LIKE '%parser alat UI%' OR root_cause LIKE '%Format aksi agen kosong%' OR working_solution LIKE '%parser alat UI%'");
            } catch (Exception ignored) {
            }
        }
        if (oldVersion < 6) {
            seedPretrainedArenaKnowledge(db);
        }
        if (oldVersion < 7) {
            try {
                db.execSQL("DELETE FROM memories WHERE tags != 'manual' AND (LOWER(content) LIKE '%shizuku belum aktif%' OR LOWER(content) LIKE '%informasi palsu%')");
                db.execSQL("DELETE FROM agent_lessons WHERE working_solution LIKE '%Gagal menghubungkan UserService Shizuku%'");
            } catch (Exception ignored) {
            }
        }
        if (oldVersion < 10) {
            sanitizePoisonedIdentityData(db);
            try {
                db.execSQL("DELETE FROM agent_lessons WHERE working_solution LIKE '%recents()%'");
            } catch (Exception ignored) {
            }
        }
    }

    private void sanitizePoisonedIdentityData(SQLiteDatabase db) {
        try {
            // Clean profanity from user_profile.user_name (e.g. 'hasedaa bangsattt' -> 'Hasedaa')
            try (Cursor c = db.rawQuery("SELECT value FROM user_profile WHERE key = 'user_name' LIMIT 1", null)) {
                if (c.moveToFirst()) {
                    String rawName = c.getString(0);
                    String cleanName = CognitiveSkills.sanitizeUserFactValue("user_name", rawName);
                    if (cleanName.isEmpty()) {
                        db.delete("user_profile", "key = ?", new String[]{"user_name"});
                    } else if (!cleanName.equals(rawName)) {
                        String nice = cleanName.equalsIgnoreCase("haseda") || cleanName.equalsIgnoreCase("hasedaa")
                                ? "Haseda" : cleanName;
                        ContentValues ucv = new ContentValues();
                        ucv.put("value", nice);
                        ucv.put("updated_at", nowIso());
                        db.update("user_profile", ucv, "key = ?", new String[]{"user_name"});
                    }
                }
            }
            // Purge poisoned profanity & conflicting auto-distilled identity hallucinations
            ensureFtsTable(db);
            try (Cursor mc = db.rawQuery(
                    "SELECT id, content, tags FROM memories WHERE LOWER(COALESCE(tags,'')) != 'manual'", null)) {
                while (mc.moveToNext()) {
                    long mid = mc.getLong(0);
                    String low = (mc.getString(1) == null ? "" : mc.getString(1)).toLowerCase(Locale.ROOT);
                    boolean isPoison = low.contains("bangsat") || low.contains("ngntot") || low.contains("ngentot")
                            || low.contains("seperti kasidah")
                            || low.equals("nama pengguna adalah lan")
                            || low.startsWith("nama pengguna adalah dahlan")
                            || low.startsWith("nama/panggilan user adalah hasedaa")
                            || low.contains("memanggil ai dengan nama")
                            || low.contains("nama panggilan pengguna adalah lan")
                            || low.contains("pengguna bernama lan")
                            || low.contains("user memanggil ai");
                    if (isPoison) {
                        syncFtsRow(db, mid, null, null, true);
                        db.delete("memories", "id = ?", new String[]{String.valueOf(mid)});
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** Seeds distilled lessons & calibrated HUD targets produced by geanz-virtual-arena training. */
    private static void seedPretrainedArenaKnowledge(SQLiteDatabase db) {
        String now = nowIso();
        // Pre-trained Reflexion & Shortcut lessons across FPS, MOBA, messaging & direct system access
        seedLessonIfAbsent(db, now, "shortcut", "com.garena.game.df",
                "mainkan delta force deploy lobby", "wait",
                "Agen menunggu di layar lobby atau peta deploy terlalu lama",
                "Jika tombol MULAI/DEPLOY kuning-biru terlihat di kanan bawah (rx=840, ry=900) atau layar DEWAN STRATEGI, ketuk langsung rx=840, ry=900 lalu masuk mode tempur.", 5);
        seedLessonIfAbsent(db, now, "shortcut", "com.garena.game.df",
                "mainkan delta force tembak bergerak 2 jari", "tap_xy",
                "Tap statis pada layar 3D FPS tidak memutar kamera maupun menembak akurat",
                "Saat bertempur 3D di Delta Force gunakan aksi dual-touch move_aim (joystick rx=190,ry=740 -> rx2=190,ry2=540 + aim rx3=640,ry3=500 -> rx4=730,ry4=490) dan move_fire/strafe_fire (fire rx=830,ry=690).", 6);
        seedLessonIfAbsent(db, now, "reflexion", "com.garena.game.df",
                "terhalang tembok tebing kontras tinggi saat bergerak", "joystick",
                "Karakter menabrak tembok sehingga arah kamera harus diputar dulu",
                "Jika radar visual lokal mendeteksi tembok/halangan depan, putar kamera tajam ke arah lane terbuka (recommendedTurn) memakai move_aim berdurasi 750ms sebelum sprint lagi.", 4);
        seedLessonIfAbsent(db, now, "shortcut", "com.dts.freefireth",
                "mainkan free fire pro 2 jari", "tap_xy",
                "Tap tunggal di tengah layar gagal membidik target bergerak",
                "Gunakan joystick rx=170,ry=735, tombol tembak rx=870,ry=725, ADS rx=915,ry=515, dan curved_aim halus 240ms ke penanda merah.", 4);
        seedLessonIfAbsent(db, now, "shortcut", "com.tencent.ig",
                "mainkan pubg mobile pro", "tap_xy",
                "Kontrol kamera 3D membutuhkan drag kanan kontinu",
                "Gunakan move_aim + strafe_fire pada joystick rx=170,ry=735 dan tembak rx=870,ry=725; tekan DEPLOY/MULAI bila masih di lobby.", 4);
        seedLessonIfAbsent(db, now, "shortcut", "com.mobile.legends",
                "mainkan mobile legends moba", "wait",
                "Skill combo dan gerak tidak berjalan paralel",
                "Gerakkan analog kiri (rx=165,ry=745) beruntun dengan attack (rx=895,ry=795) serta skill1/skill2/skill3 via micro-batch maksimal 3 aksi.", 4);
        seedLessonIfAbsent(db, now, "tip", "com.whatsapp",
                "kirim chat balas pesan whatsapp cepat", "tap_xy",
                "Koordinat tombol kirim berubah antar resolusi",
                "Utamakan type_and_send; bila teks sudah masuk kotak input dan tombol Kirim hijau terlihat di UI tree, pakai tap_text 'Kirim' atau back sebelum keluar.", 4);
        seedLessonIfAbsent(db, now, "tip", "system",
                "baca file sms kontak panggilan kalender data hp shizuku", "ui_agent",
                "Membuka UI File Manager / Kontak secara visual jauh lebih lambat dibanding query langsung",
                "Gunakan read_phone_file, search_phone_files, read_phone_data (contacts|sms|call_log|calendar), atau check_shizuku langsung (<200ms).", 5);

        // Pre-calibrated game HUD targets (CONFLICT_IGNORE preserves manual user calibrations)
        seedHudIfAbsent(db, now, "com.garena.game.df", "joystick", 190, 740, "joystick", 3);
        seedHudIfAbsent(db, now, "com.garena.game.df", "sprint", 190, 465, "hold", 3);
        seedHudIfAbsent(db, now, "com.garena.game.df", "fire", 830, 690, "fire", 3);
        seedHudIfAbsent(db, now, "com.garena.game.df", "fire_left", 115, 555, "fire", 3);
        seedHudIfAbsent(db, now, "com.garena.game.df", "ads", 915, 515, "ads", 3);
        seedHudIfAbsent(db, now, "com.garena.game.df", "reload", 745, 765, "button", 3);
        seedHudIfAbsent(db, now, "com.garena.game.df", "jump", 910, 685, "button", 3);
        seedHudIfAbsent(db, now, "com.garena.game.df", "crouch", 805, 885, "button", 3);
        seedHudIfAbsent(db, now, "com.garena.game.df", "deploy", 840, 900, "button", 3);

        seedHudIfAbsent(db, now, "com.dts.freefireth", "joystick", 170, 735, "joystick", 3);
        seedHudIfAbsent(db, now, "com.dts.freefireth", "fire", 870, 725, "fire", 3);
        seedHudIfAbsent(db, now, "com.dts.freefireth", "ads", 915, 515, "ads", 3);
        seedHudIfAbsent(db, now, "com.dts.freefireth", "reload", 730, 885, "button", 3);

        seedHudIfAbsent(db, now, "com.mobile.legends", "joystick", 165, 745, "joystick", 3);
        seedHudIfAbsent(db, now, "com.mobile.legends", "attack", 895, 795, "fire", 3);
        seedHudIfAbsent(db, now, "com.mobile.legends", "skill1", 755, 825, "button", 3);
        seedHudIfAbsent(db, now, "com.mobile.legends", "skill2", 805, 675, "button", 3);
        seedHudIfAbsent(db, now, "com.mobile.legends", "skill3", 900, 610, "button", 3);
    }

    private static void seedLessonIfAbsent(
            SQLiteDatabase db,
            String now,
            String kind,
            String appPkg,
            String triggerText,
            String failedAction,
            String rootCause,
            String workingSolution,
            int successCount
    ) {
        try (Cursor c = db.rawQuery(
                "SELECT 1 FROM agent_lessons WHERE app_pkg = ? AND trigger_text = ? LIMIT 1",
                new String[]{appPkg, triggerText})) {
            if (c.moveToFirst()) return;
        } catch (Exception ignored) {
        }
        ContentValues cv = new ContentValues();
        cv.put("kind", kind);
        cv.put("app_pkg", appPkg);
        cv.put("trigger_text", triggerText);
        cv.put("failed_action", failedAction);
        cv.put("root_cause", rootCause);
        cv.put("working_solution", workingSolution);
        cv.put("success_count", successCount);
        cv.put("last_used_at", now);
        db.insert("agent_lessons", null, cv);
    }

    private static void seedHudIfAbsent(
            SQLiteDatabase db,
            String now,
            String pkg,
            String label,
            int rx,
            int ry,
            String kind,
            int confidence
    ) {
        ContentValues cv = new ContentValues();
        cv.put("pkg", pkg);
        cv.put("label", label);
        cv.put("rx", rx);
        cv.put("ry", ry);
        cv.put("kind", kind);
        cv.put("confidence", confidence);
        cv.put("updated_at", now);
        db.insertWithOnConflict("hud_profiles", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
    }

    private static String nowIso() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
    }

    public long addMemory(String content, String tags) {
        return upsertSmartMemory(content, tags, 1);
    }

    /** Mem0-style deduplicating upsert: updates matching fact instead of bloating duplicate entries. */
    public long upsertSmartMemory(String content, String tags, int importance) {
        if (content == null || content.trim().isEmpty()) return -1;
        String clean = redactSensitiveText(content.trim());
        String tagClean = tags == null ? "" : tags.trim();
        if (AgentSkillMemory.isPoisonedPersonaMemory(clean) && !"manual".equalsIgnoreCase(tagClean)) {
            return -1;
        }
        String lowClean = clean.toLowerCase(Locale.ROOT);
        if (!"manual".equalsIgnoreCase(tagClean) && !"user".equalsIgnoreCase(tagClean)) {
            if (lowClean.contains("bangsat") || lowClean.contains("ngntot") || lowClean.contains("ngentot")
                    || lowClean.contains("anjing") || lowClean.contains("kasidah")) {
                return -1;
            }
            if (lowClean.startsWith("nama pengguna adalah ") || lowClean.startsWith("nama panggilan pengguna adalah ")) {
                String existingName = getProfileValue("user_name", "");
                String extracted = CognitiveSkills.sanitizeUserFactValue("user_name",
                        clean.replaceFirst("(?i)^nama(?:\\s+panggilan)?\\s+pengguna\\s+adalah\\s+", ""));
                if (extracted.isEmpty() || (!existingName.isEmpty() && !existingName.equalsIgnoreCase(extracted))) {
                    return -1;
                }
            }
        }
        int imp = Math.max(1, Math.min(3, importance));
        SQLiteDatabase db = getWritableDatabase();

        String normalized = clean.toLowerCase(Locale.ROOT);
        String prefix = normalized.length() > 26 ? normalized.substring(0, 26) : normalized;
        Cursor existing = db.rawQuery(
                "SELECT id, content FROM memories ORDER BY id DESC LIMIT 40", null);
        long updateId = -1;
        try {
            while (existing.moveToNext()) {
                long eid = existing.getLong(0);
                String eLow = existing.getString(1).toLowerCase(Locale.ROOT);
                if (eLow.equals(normalized) || (prefix.length() >= 14 && eLow.startsWith(prefix))) {
                    updateId = eid;
                    break;
                }
            }
        } finally {
            existing.close();
        }

        ContentValues cv = new ContentValues();
        cv.put("content", clean);
        cv.put("tags", tagClean);
        cv.put("importance", imp);
        cv.put("created_at", nowIso());
        if (updateId >= 0) {
            db.update("memories", cv, "id = ?", new String[]{String.valueOf(updateId)});
            syncFtsRow(db, updateId, clean, tagClean, false);
            return updateId;
        }
        long id = db.insert("memories", null, cv);
        syncFtsRow(db, id, clean, tagClean, false);
        db.execSQL("DELETE FROM memories WHERE id NOT IN (SELECT id FROM memories ORDER BY importance DESC, id DESC LIMIT 180)");
        return id;
    }

    private void syncFtsRow(SQLiteDatabase db, long id, String content, String tags, boolean deleteOnly) {
        if (id <= 0) return;
        ensureFtsTable(db);
        if (!"fts5".equals(activeFtsModule) && !"fts4".equals(activeFtsModule)) return;
        try {
            db.execSQL("DELETE FROM memories_fts WHERE rowid = ?", new Object[]{id});
            if (!deleteOnly && content != null) {
                db.execSQL("INSERT INTO memories_fts(rowid, content, tags) VALUES(?, ?, ?)",
                        new Object[]{id, content, tags == null ? "" : tags});
            }
        } catch (Throwable ignored) {
        }
    }

    public void deleteMemory(long id) {
        SQLiteDatabase db = getWritableDatabase();
        syncFtsRow(db, id, null, null, true);
        db.delete("memories", "id = ?", new String[]{String.valueOf(id)});
    }

    public void upsertProfileFact(String key, String value, int importance) {
        if (key == null || key.trim().isEmpty() || value == null || value.trim().isEmpty()) return;
        String cleanKey = key.trim().toLowerCase(Locale.ROOT);
        String cleanVal = CognitiveSkills.sanitizeUserFactValue(cleanKey, redactSensitiveText(value.trim()));
        if (cleanVal.isEmpty() || cleanVal.contains("[KEY_DISENSOR]") || cleanVal.contains("[OTP_DISENSOR]")) return;
        SQLiteDatabase db = getWritableDatabase();
        if ("user_name".equals(cleanKey)) {
            try {
                ensureFtsTable(db);
                try (Cursor oc = db.rawQuery(
                        "SELECT id, content FROM memories WHERE LOWER(COALESCE(tags,'')) IN ('fact','profile','preference','auto','')",
                        null)) {
                    while (oc.moveToNext()) {
                        String low = (oc.getString(1) == null ? "" : oc.getString(1)).toLowerCase(Locale.ROOT);
                        if ((low.startsWith("nama pengguna adalah ") || low.startsWith("nama/panggilan user adalah ")
                                || low.startsWith("nama panggilan pengguna adalah "))
                                && !low.contains(cleanVal.toLowerCase(Locale.ROOT))) {
                            long oid = oc.getLong(0);
                            syncFtsRow(db, oid, null, null, true);
                            db.delete("memories", "id = ?", new String[]{String.valueOf(oid)});
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        ContentValues cv = new ContentValues();
        cv.put("key", cleanKey);
        cv.put("value", cleanVal);
        cv.put("importance", Math.max(1, Math.min(3, importance)));
        cv.put("updated_at", nowIso());
        db.insertWithOnConflict("user_profile", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    /** Extracts & stores user identity/preferences immediately (0ms, no length barrier). */
    public List<CognitiveSkills.UserFact> extractAndSaveUserFacts(String prompt) {
        List<CognitiveSkills.UserFact> facts = CognitiveSkills.extractUserProfileFacts(prompt);
        if (facts.isEmpty()) return facts;
        for (CognitiveSkills.UserFact f : facts) {
            upsertProfileFact(f.key, f.value, f.importance);
            upsertSmartMemory(f.summary, "profile", f.importance);
        }
        return facts;
    }

    public String getProfileValue(String key, String defVal) {
        if (key == null || key.trim().isEmpty()) return defVal;
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.rawQuery("SELECT value FROM user_profile WHERE key = ? LIMIT 1",
                new String[]{key.trim().toLowerCase(Locale.ROOT)})) {
            if (c.moveToFirst()) return c.getString(0);
        } catch (Throwable ignored) {
        }
        return defVal;
    }

    /** Always-injected core user identity block (immune to 180-char clipping and chat turnover). */
    public String buildCoreIdentityPrompt() {
        SQLiteDatabase db = getReadableDatabase();
        StringBuilder sb = new StringBuilder();
        try (Cursor c = db.rawQuery(
                "SELECT key, value FROM user_profile ORDER BY importance DESC, updated_at DESC LIMIT 16", null)) {
            while (c.moveToNext()) {
                if (sb.length() == 0) {
                    sb.append("PROFIL PERMANEN PENGGUNA (selalu ingat & gunakan secara alami):\n");
                }
                sb.append("- ").append(c.getString(0)).append(": ").append(c.getString(1)).append("\n");
            }
        } catch (Throwable ignored) {
        }
        return sb.toString().trim();
    }

    public JSONObject exportUserProfileJson() {
        JSONObject out = new JSONObject();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.rawQuery("SELECT key, value, importance FROM user_profile", null)) {
            while (c.moveToNext()) {
                JSONObject item = new JSONObject();
                item.put("value", c.getString(1));
                item.put("importance", c.getInt(2));
                out.put(c.getString(0), item);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    public void mergeUserProfileJson(JSONObject remoteProfile) {
        if (remoteProfile == null) return;
        java.util.Iterator<String> it = remoteProfile.keys();
        while (it.hasNext()) {
            String k = it.next();
            JSONObject obj = remoteProfile.optJSONObject(k);
            if (obj != null) {
                String v = obj.optString("value", "").trim();
                int imp = obj.optInt("importance", 2);
                if (!v.isEmpty()) upsertProfileFact(k, v, imp);
            } else {
                String v = remoteProfile.optString(k, "").trim();
                if (!v.isEmpty()) upsertProfileFact(k, v, 2);
            }
        }
    }

    public JSONArray listMemoriesJson(String query, int limit) {
        JSONArray arr = new JSONArray();
        SQLiteDatabase db = getReadableDatabase();
        ensureFtsTable(db);
        String q = query == null ? "" : query.trim();
        Cursor c;
        if (q.isEmpty()) {
            c = db.rawQuery("SELECT id, content, tags, created_at FROM memories ORDER BY importance DESC, id DESC LIMIT ?",
                    new String[]{String.valueOf(limit)});
        } else {
            Cursor ftsCursor = null;
            if ("fts5".equals(activeFtsModule) || "fts4".equals(activeFtsModule)) {
                String ftsQuery = buildSafeFtsMatchQuery(q);
                if (!ftsQuery.isEmpty()) {
                    try {
                        ftsCursor = db.rawQuery(
                                "SELECT rowid, content, tags, '' FROM memories_fts WHERE memories_fts MATCH ? LIMIT ?",
                                new String[]{ftsQuery, String.valueOf(limit)});
                    } catch (Throwable ignored) {
                        ftsCursor = null;
                    }
                }
            }
            if (ftsCursor != null) {
                c = ftsCursor;
            } else {
                String like = "%" + q + "%";
                c = db.rawQuery("SELECT id, content, tags, created_at FROM memories WHERE content LIKE ? OR tags LIKE ? ORDER BY id DESC LIMIT ?",
                        new String[]{like, like, String.valueOf(limit)});
            }
        }
        try {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("id", c.getLong(0));
                o.put("content", c.getString(1));
                o.put("tags", c.getString(2));
                o.put("created_at", c.getString(3));
                arr.put(o);
            }
        } catch (JSONException ignored) {
        } finally {
            c.close();
        }
        return arr;
    }

    private static String buildSafeFtsMatchQuery(String raw) {
        String norm = raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9\\s]+", " ").trim();
        if (norm.isEmpty()) return "";
        String[] toks = norm.split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (String t : toks) {
            if (t.length() < 2) continue;
            if (sb.length() > 0) sb.append(" OR ");
            sb.append(t).append('*');
        }
        return sb.toString();
    }

    public String buildMemoryContext(int limit) {
        return buildRelevantMemoryContext("", limit);
    }

    /** Hybrid FTS + Mem0-style retrieval: always surfaces core user profile + ranked relevant facts. */
    public String buildRelevantMemoryContext(String query, int limit) {
        String coreProfile = buildCoreIdentityPrompt();
        if (limit <= 0) return coreProfile;
        List<CognitiveSkills.MemoryEntry> candidates = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        ensureFtsTable(db);
        if (query != null && !query.trim().isEmpty()
                && ("fts5".equals(activeFtsModule) || "fts4".equals(activeFtsModule))) {
            String mq = buildSafeFtsMatchQuery(query);
            if (!mq.isEmpty()) {
                try (Cursor fc = db.rawQuery(
                        "SELECT content, tags, 3 FROM memories_fts WHERE memories_fts MATCH ? LIMIT ?",
                        new String[]{mq, String.valueOf(Math.max(12, limit * 2))})) {
                    while (fc.moveToNext()) {
                        String txt = fc.getString(0);
                        if (!AgentSkillMemory.isPoisonedPersonaMemory(txt)) {
                            candidates.add(new CognitiveSkills.MemoryEntry(txt, fc.getString(1), fc.getInt(2)));
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        Cursor c = db.rawQuery(
                "SELECT content, tags, COALESCE(importance, 1) FROM memories ORDER BY importance DESC, id DESC LIMIT ?",
                new String[]{String.valueOf(Math.max(30, limit * 5))}
        );
        try {
            while (c.moveToNext()) {
                String txt = c.getString(0);
                if (AgentSkillMemory.isPoisonedPersonaMemory(txt)) continue;
                candidates.add(new CognitiveSkills.MemoryEntry(txt, c.getString(1), c.getInt(2)));
            }
        } finally {
            c.close();
        }
        StringBuilder full = new StringBuilder();
        if (!coreProfile.isEmpty()) {
            full.append(coreProfile);
        }
        if (!candidates.isEmpty()) {
            List<CognitiveSkills.MemoryEntry> ranked = CognitiveSkills.rankMemoryEntries(candidates, query, limit);
            List<String> parts = new ArrayList<>(ranked.size());
            for (CognitiveSkills.MemoryEntry e : ranked) {
                parts.add("- " + (e.tags.isEmpty() ? "" : "[" + e.tags + "] ") + e.content);
            }
            if (full.length() > 0) full.append("\n\n");
            full.append("Memori jangka panjang & pelajaran AI tentang pengguna:\n").append(String.join("\n", parts));
        }
        return full.toString().trim();
    }

    /** Returns ordered recent conversation turns (`user` / `model`) for true multi-turn LLM APIs. */
    public List<ChatTurn> listRecentChatTurns(int limit) {
        List<ChatTurn> out = new ArrayList<>();
        if (limit <= 0) return out;
        JSONArray arr = listChatLogsJson(limit);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String role = "assistant".equalsIgnoreCase(o.optString("role")) ? "model" : "user";
            String content = o.optString("content", "").trim();
            if (content.isEmpty()) continue;
            if (content.length() > 650) content = content.substring(0, 650) + "...";
            out.add(new ChatTurn(role, content));
        }
        return out;
    }

    public void addChatLog(String role, String content, String tool) {
        if (content == null || content.trim().isEmpty()) return;
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("role", role);
        cv.put("content", content.trim());
        cv.put("tool", tool == null ? "" : tool);
        cv.put("created_at", nowIso());
        db.insert("chat_logs", null, cv);
        db.execSQL("DELETE FROM chat_logs WHERE id NOT IN (SELECT id FROM chat_logs ORDER BY id DESC LIMIT 120)");
    }

    public JSONArray listChatLogsJson(int limit) {
        JSONArray arr = new JSONArray();
        SQLiteDatabase db = getReadableDatabase();
        Cursor c = db.rawQuery(
                "SELECT id, role, content, tool, created_at FROM (SELECT * FROM chat_logs ORDER BY id DESC LIMIT ?) ORDER BY id ASC",
                new String[]{String.valueOf(limit)}
        );
        try {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("id", c.getLong(0));
                o.put("role", c.getString(1));
                o.put("content", c.getString(2));
                o.put("tool", c.getString(3));
                o.put("created_at", c.getString(4));
                arr.put(o);
            }
        } catch (JSONException ignored) {
        } finally {
            c.close();
        }
        return arr;
    }

    public String buildRecentChatContext(int limit) {
        JSONArray arr = listChatLogsJson(limit);
        if (arr.length() == 0) return "";
        StringBuilder sb = new StringBuilder("Percakapan terakhir:\n");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) {
                String c = o.optString("content");
                if (c.length() > 180) c = c.substring(0, 180) + "...";
                sb.append(o.optString("role")).append(": ").append(c).append("\n");
            }
        }
        return sb.toString().trim();
    }

    public void clearChatLogs() {
        getWritableDatabase().delete("chat_logs", null, null);
    }

    public long recordLesson(
            String kind,
            String appPkg,
            String triggerText,
            String failedAction,
            String rootCause,
            String workingSolution
    ) {
        if (workingSolution == null || workingSolution.trim().isEmpty()) return -1;
        String sol = redactSensitiveText(workingSolution.trim());
        String pkg = appPkg == null ? "" : appPkg.trim();
        String k = kind == null ? "tip" : kind.trim().toLowerCase(Locale.ROOT);
        String trig = redactSensitiveText(triggerText == null ? "" : triggerText.trim());
        String fail = failedAction == null ? "" : failedAction.trim();
        String cause = redactSensitiveText(rootCause == null ? "" : rootCause.trim());

        SQLiteDatabase db = getWritableDatabase();
        String solNorm = sol.toLowerCase(Locale.ROOT);
        String prefix = solNorm.length() > 36 ? solNorm.substring(0, 36) : solNorm;
        long existingId = -1;
        int prevCount = 0;

        Cursor c = db.rawQuery(
                "SELECT id, working_solution, success_count FROM agent_lessons WHERE app_pkg = ? ORDER BY id DESC LIMIT 25",
                new String[]{pkg}
        );
        try {
            while (c.moveToNext()) {
                String exSol = c.getString(1).toLowerCase(Locale.ROOT);
                if (exSol.equals(solNorm) || (prefix.length() >= 16 && exSol.startsWith(prefix))) {
                    existingId = c.getLong(0);
                    prevCount = c.getInt(2);
                    break;
                }
            }
        } finally {
            c.close();
        }

        ContentValues cv = new ContentValues();
        cv.put("kind", k);
        cv.put("app_pkg", pkg);
        cv.put("trigger_text", trig);
        cv.put("failed_action", fail);
        cv.put("root_cause", cause);
        cv.put("working_solution", sol);
        cv.put("success_count", prevCount + 1);
        cv.put("last_used_at", nowIso());
        if (existingId >= 0) {
            db.update("agent_lessons", cv, "id = ?", new String[]{String.valueOf(existingId)});
            return existingId;
        }
        long id = db.insert("agent_lessons", null, cv);
        db.execSQL("DELETE FROM agent_lessons WHERE id NOT IN (SELECT id FROM agent_lessons ORDER BY success_count DESC, id DESC LIMIT 160)");
        return id;
    }

    public List<AgentSkillMemory.LessonEntry> listLessonsForContext(String query, String activePkg, int limit) {
        List<AgentSkillMemory.LessonEntry> all = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        Cursor c = db.rawQuery(
                "SELECT id, kind, app_pkg, trigger_text, failed_action, root_cause, working_solution, success_count "
                        + "FROM agent_lessons ORDER BY success_count DESC, id DESC LIMIT 60",
                null
        );
        try {
            while (c.moveToNext()) {
                all.add(new AgentSkillMemory.LessonEntry(
                        c.getLong(0), c.getString(1), c.getString(2),
                        c.getString(3), c.getString(4), c.getString(5),
                        c.getString(6), c.getInt(7)
                ));
            }
        } finally {
            c.close();
        }
        return AgentSkillMemory.rankLessons(all, query, activePkg, limit);
    }

    /** Decrements lesson confidence when a reused fix fails; removes persistently unreliable lessons. */
    public void demoteLesson(long id) {
        if (id <= 0) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            db.execSQL("UPDATE agent_lessons SET success_count = success_count - 1 WHERE id = ?", new Object[]{id});
            db.execSQL("DELETE FROM agent_lessons WHERE id = ? AND success_count <= -2", new Object[]{id});
        } catch (Throwable ignored) {
        }
    }

    private static String redactSensitiveText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String work = NativeBridge.isAvailable() ? NativeBridge.redactSensitiveText(raw) : raw;
        String maskedKeys = work.replaceAll("(AIza|AQ\\.|sk-|gsk_|xoxb-|ghp_)[A-Za-z0-9_.\\-]{8,}", "$1[KEY_DISENSOR]");
        String low = maskedKeys.toLowerCase(Locale.ROOT);
        if (low.contains("otp") || low.contains("kode verifikasi") || low.contains("verification code")
                || low.contains("pin ") || low.contains("pin:") || low.contains("cvv")
                || low.contains("password") || low.contains("kata sandi")) {
            return maskedKeys.replaceAll("\\b\\d{4,8}\\b", "[OTP_DISENSOR]");
        }
        return maskedKeys;
    }

    public void recordHudTargets(String pkg, List<AgentSkillMemory.HudTarget> targets) {
        if (pkg == null || pkg.trim().isEmpty() || targets == null || targets.isEmpty()) return;
        String cleanPkg = pkg.trim();
        SQLiteDatabase db = getWritableDatabase();
        String now = nowIso();
        db.beginTransaction();
        try {
            for (AgentSkillMemory.HudTarget t : targets) {
                if (t == null || t.label.isEmpty()) continue;
                ContentValues cv = new ContentValues();
                cv.put("pkg", cleanPkg);
                cv.put("label", t.label);
                cv.put("rx", t.rx);
                cv.put("ry", t.ry);
                cv.put("kind", t.kind);
                cv.put("confidence", t.confidence);
                cv.put("updated_at", now);
                db.insertWithOnConflict("hud_profiles", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public List<AgentSkillMemory.HudTarget> getHudProfile(String pkg) {
        List<AgentSkillMemory.HudTarget> out = new ArrayList<>();
        if (pkg == null || pkg.trim().isEmpty()) return out;
        SQLiteDatabase db = getReadableDatabase();
        Cursor c = db.rawQuery(
                "SELECT label, rx, ry, kind, confidence FROM hud_profiles WHERE pkg = ?",
                new String[]{pkg.trim()}
        );
        try {
            while (c.moveToNext()) {
                out.add(new AgentSkillMemory.HudTarget(
                        c.getString(0), c.getInt(1), c.getInt(2), c.getString(3), c.getInt(4)
                ));
            }
        } finally {
            c.close();
        }
        return out;
    }

    public String buildLearningReportMarkdown() {
        List<AgentSkillMemory.LessonEntry> top = listLessonsForContext("", "", 12);
        SQLiteDatabase db = getReadableDatabase();
        int hudCount = 0;
        Cursor hc = db.rawQuery("SELECT COUNT(*) FROM hud_profiles", null);
        try {
            if (hc.moveToFirst()) hudCount = hc.getInt(0);
        } finally {
            hc.close();
        }
        StringBuilder sb = new StringBuilder();
        sb.append("### Otak Belajar Mandiri & Pengalaman GEANZ\n");
        sb.append("- **Pelajaran / Solusi Error tersimpan:** ").append(top.size()).append(" entri aktif\n");
        sb.append("- **Tombol HUD Game terkalibrasi:** ").append(hudCount).append(" titik\n");
        if (top.isEmpty()) {
            sb.append("\nBelum ada pelajaran khusus tersimpan. Saat saya menyelesaikan tugas sulit, menemukan solusi error, atau kamu mengajari (`ajarkan skill baru: ...`), hasilnya akan disimpan permanen di sini.");
        } else {
            sb.append("\n**Pelajaran & Solusi Teratas:**\n");
            for (AgentSkillMemory.LessonEntry l : top) {
                sb.append("- **[").append(l.kind.toUpperCase(Locale.ROOT)).append(" · ")
                        .append(l.appPkg.isEmpty() ? "umum" : l.appPkg).append("]** ");
                if (!l.rootCause.isEmpty()) {
                    sb.append("_Masalah:_ ").append(l.rootCause).append(" -> ");
                }
                sb.append(l.workingSolution).append(" _(").append(l.successCount).append("x)_\n");
            }
        }
        return sb.toString().trim();
    }
}
