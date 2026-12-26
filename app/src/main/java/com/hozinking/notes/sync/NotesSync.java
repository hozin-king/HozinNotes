package com.hozinking.notes.sync;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Base64;

import com.hozinking.notes.data.db.AppDatabase;
import com.hozinking.notes.data.db.NoteDao;
import com.hozinking.notes.data.db.NoteEntity;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Sinkronisasi teks catatan ke Cloudflare Worker + D1 (stopwatch-db yang
 * sudah ada, tabel notes_sync_*). Terpisah dari backend chat.
 *
 * Keamanan: kata sandi sinkron milik pengguna sendiri. Dari kata sandi itu
 * diturunkan di perangkat: id akun, token auth, dan kunci AES-256-GCM
 * (PBKDF2). Teks catatan dienkripsi SEBELUM dikirim; server hanya menyimpan
 * ciphertext. Kata sandi tidak pernah dikirim.
 *
 * Lokal tetap jalan offline: sinkron hanya berjalan saat dipanggil dan
 * kegagalan jaringan tidak mengubah catatan lokal.
 *
 * Konflik aman: push memakai baseRev. Bila server sudah berubah dari yang
 * diketahui perangkat ini, versi lokal disimpan sebagai catatan baru
 * "(konflik)" dan versi server diterapkan — tidak ada yang hilang.
 * Catatan terkunci (locked) tidak disinkronkan.
 */
public final class NotesSync {

    private static final String PREFS = "notes_sync";
    private static final String KEY_PASS = "passphrase";
    private static final String KEY_SEQ = "last_seq";
    private static final String KEY_LAST = "last_sync_at";
    private static final String KEY_URL = "worker_url";

    /** URL Worker sinkron; sesuaikan sesudah deploy (atau timpa via prefs). */
    public static final String DEFAULT_BASE_URL =
            "https://hozin-notes-sync.muchammadhozin.workers.dev";

    private NotesSync() {
    }

    public static String baseUrl(Context ctx) {
        String custom = prefs(ctx).getString(KEY_URL, null);
        if (custom != null && !custom.trim().isEmpty()) {
            return custom.trim().replaceAll("/+$", "");
        }
        return DEFAULT_BASE_URL;
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isConfigured(Context ctx) {
        String p = prefs(ctx).getString(KEY_PASS, null);
        return p != null && p.length() >= 6;
    }

    public static void setPassphrase(Context ctx, String pass) {
        prefs(ctx).edit().putString(KEY_PASS, pass).apply();
    }

    public static long lastSyncAt(Context ctx) {
        return prefs(ctx).getLong(KEY_LAST, 0);
    }

    public static final class Result {
        public int pushed;
        public int pulled;
        public int conflicts;
        public String error;
    }

    // ---- turunan kata sandi (semua di perangkat) ----

    private static String sha256Hex(String s) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256")
                .digest(s.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static SecretKeySpec deriveKey(String pass, String account) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(pass.toCharArray(),
                ("hozin-notes-sync:" + account).getBytes(StandardCharsets.UTF_8),
                120_000, 256);
        byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).getEncoded();
        return new SecretKeySpec(key, "AES");
    }

    private static String[] encrypt(SecretKeySpec key, String plain) throws Exception {
        byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
        byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        return new String[]{
                Base64.encodeToString(ct, Base64.NO_WRAP),
                Base64.encodeToString(iv, Base64.NO_WRAP)};
    }

    private static String decrypt(SecretKeySpec key, String cipherB64, String ivB64)
            throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128,
                Base64.decode(ivB64, Base64.NO_WRAP)));
        return new String(c.doFinal(Base64.decode(cipherB64, Base64.NO_WRAP)),
                StandardCharsets.UTF_8);
    }

    // ---- peta lokal uuid <-> noteId (SQLite sampingan, tanpa migrasi Room) ----

    private static final class MapDb extends SQLiteOpenHelper {
        MapDb(Context ctx) {
            super(ctx, "notes_sync_map.db", null, 1);
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE sync_map (" +
                    "uuid TEXT PRIMARY KEY, noteId INTEGER NOT NULL, " +
                    "hash TEXT, rev INTEGER NOT NULL DEFAULT 0)");
            db.execSQL("CREATE INDEX idx_sync_map_note ON sync_map(noteId)");
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int o, int n) {
        }
    }

    private static final class MapRow {
        String uuid;
        long noteId;
        String hash;
        long rev;
    }

    // ---- payload catatan (teks saja; folder/gambar/audio tetap lokal) ----

    private static JSONObject payloadOf(NoteEntity n) throws Exception {
        JSONObject o = new JSONObject();
        o.put("title", n.title == null ? "" : n.title);
        o.put("content", n.content == null ? "" : n.content);
        o.put("color", n.color);
        o.put("pinned", n.pinned);
        o.put("archived", n.archived);
        o.put("trashed", n.trashed);
        o.put("isChecklist", n.isChecklist);
        o.put("contentHtml", n.contentHtml);
        o.put("createdAt", n.createdAt);
        o.put("updatedAt", n.updatedAt);
        o.put("reminderTime", n.reminderTime);
        o.put("reminderRepeat", n.reminderRepeat);
        o.put("manualOrder", n.manualOrder);
        return o;
    }

    private static void applyPayload(NoteEntity n, JSONObject o) {
        n.title = o.optString("title", "");
        n.content = o.optString("content", "");
        n.color = o.optInt("color", 0);
        n.pinned = o.optBoolean("pinned", false);
        n.archived = o.optBoolean("archived", false);
        n.trashed = o.optBoolean("trashed", false);
        n.isChecklist = o.optBoolean("isChecklist", false);
        n.contentHtml = o.optBoolean("contentHtml", false);
        n.createdAt = o.optLong("createdAt", System.currentTimeMillis());
        n.updatedAt = o.optLong("updatedAt", System.currentTimeMillis());
        n.reminderTime = o.optLong("reminderTime", 0);
        n.reminderRepeat = o.optInt("reminderRepeat", 0);
        n.manualOrder = o.optDouble("manualOrder", -n.createdAt);
    }

    // ---- HTTP ----

    private static JSONObject http(String method, String url, String token,
                                   JSONObject body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        if (token != null) c.setRequestProperty("Authorization", "Bearer " + token);
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = c.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = c.getResponseCode();
        BufferedReader r = new BufferedReader(new InputStreamReader(
                code >= 400 ? c.getErrorStream() : c.getInputStream(),
                StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = r.readLine()) != null) sb.append(line);
        JSONObject o = new JSONObject(sb.length() == 0 ? "{}" : sb.toString());
        if (code >= 400) {
            throw new Exception(o.optString("error", "http_" + code));
        }
        return o;
    }

    /** Jalankan sinkron dua arah. Panggil dari utas latar. */
    public static Result syncNow(Context ctx) {
        Result res = new Result();
        try {
            String pass = prefs(ctx).getString(KEY_PASS, null);
            if (pass == null || pass.length() < 6) {
                res.error = "Kata sandi sinkron belum diatur";
                return res;
            }
            String account = sha256Hex("hozin-notes-account:" + pass).substring(0, 32);
            String token = sha256Hex("hozin-notes-auth:" + pass);
            SecretKeySpec key = deriveKey(pass, account);
            String base = baseUrl(ctx);

            JSONObject reg = new JSONObject();
            reg.put("account", account);
            reg.put("token", token);
            http("POST", base + "/register", null, reg);

            NoteDao dao = AppDatabase.get(ctx).noteDao();
            MapDb mapDb = new MapDb(ctx);
            SQLiteDatabase db = mapDb.getWritableDatabase();
            try {
                Map<String, MapRow> byUuid = new HashMap<>();
                Map<Long, MapRow> byNote = new HashMap<>();
                try (Cursor cur = db.rawQuery(
                        "SELECT uuid, noteId, hash, rev FROM sync_map", null)) {
                    while (cur.moveToNext()) {
                        MapRow m = new MapRow();
                        m.uuid = cur.getString(0);
                        m.noteId = cur.getLong(1);
                        m.hash = cur.getString(2);
                        m.rev = cur.getLong(3);
                        byUuid.put(m.uuid, m);
                        byNote.put(m.noteId, m);
                    }
                }

                // 1) Tarik perubahan server.
                long since = prefs(ctx).getLong(KEY_SEQ, 0);
                JSONObject pull = http("GET",
                        base + "/pull?account=" + account + "&since=" + since, token, null);
                JSONArray items = pull.optJSONArray("items");
                if (items != null) {
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.getJSONObject(i);
                        String uuid = it.getString("uuid");
                        long rev = it.optLong("rev", 0);
                        boolean deleted = it.optInt("deleted", 0) == 1;
                        MapRow m = byUuid.get(uuid);
                        if (m != null && m.rev >= rev) continue;
                        if (deleted) {
                            if (m != null) {
                                dao.deleteForever(m.noteId);
                                db.delete("sync_map", "uuid=?", new String[]{uuid});
                                byUuid.remove(uuid);
                                byNote.remove(m.noteId);
                                res.pulled++;
                            }
                            continue;
                        }
                        JSONObject payload = new JSONObject(decrypt(key,
                                it.getString("cipher"), it.getString("iv")));
                        String hash = sha256Hex(payload.toString());
                        if (m == null) {
                            NoteEntity n = new NoteEntity();
                            applyPayload(n, payload);
                            long id = dao.insert(n);
                            saveMap(db, uuid, id, hash, rev);
                            MapRow nm = new MapRow();
                            nm.uuid = uuid; nm.noteId = id; nm.hash = hash; nm.rev = rev;
                            byUuid.put(uuid, nm);
                            byNote.put(id, nm);
                            res.pulled++;
                        } else {
                            NoteEntity local = dao.getById(m.noteId);
                            if (local == null) {
                                NoteEntity n = new NoteEntity();
                                applyPayload(n, payload);
                                long id = dao.insert(n);
                                saveMap(db, uuid, id, hash, rev);
                                m.noteId = id; m.hash = hash; m.rev = rev;
                                byNote.put(id, m);
                                res.pulled++;
                            } else if (hash.equals(m.hash)) {
                                saveMap(db, uuid, m.noteId, hash, rev);
                                m.rev = rev;
                            } else {
                                // Lokal berubah sejak basis DAN server berubah:
                                // simpan lokal sebagai salinan konflik, terapkan server.
                                String localHash = sha256Hex(payloadOf(local).toString());
                                if (!localHash.equals(m.hash)) {
                                    NoteEntity copy = new NoteEntity();
                                    applyPayload(copy, payloadOf(local));
                                    copy.title = (copy.title == null ? "" : copy.title)
                                            + " (konflik)";
                                    copy.updatedAt = System.currentTimeMillis();
                                    dao.insert(copy);
                                    res.conflicts++;
                                }
                                applyPayload(local, payload);
                                dao.update(local);
                                saveMap(db, uuid, m.noteId, hash, rev);
                                m.hash = hash; m.rev = rev;
                                res.pulled++;
                            }
                        }
                    }
                }
                prefs(ctx).edit().putLong(KEY_SEQ, pull.optLong("seq", since)).apply();

                // 2) Dorong perubahan lokal (termasuk tombstone hapus permanen).
                List<NoteEntity> all = dao.getAllForBackup();
                Map<Long, NoteEntity> localById = new HashMap<>();
                for (NoteEntity n : all) localById.put(n.id, n);

                JSONArray pushItems = new JSONArray();
                Map<String, String> pushHash = new HashMap<>();
                Map<String, Long> pushNoteId = new HashMap<>();
                for (NoteEntity n : all) {
                    if (n.locked) continue;
                    JSONObject payload = payloadOf(n);
                    String hash = sha256Hex(payload.toString());
                    MapRow m = byNote.get(n.id);
                    if (m != null && hash.equals(m.hash)) continue;
                    String uuid = m != null ? m.uuid : UUID.randomUUID().toString();
                    String[] enc = encrypt(key, payload.toString());
                    JSONObject it = new JSONObject();
                    it.put("uuid", uuid);
                    it.put("cipher", enc[0]);
                    it.put("iv", enc[1]);
                    it.put("updatedAt", n.updatedAt);
                    it.put("deleted", false);
                    it.put("baseRev", m != null ? m.rev : 0);
                    pushItems.put(it);
                    pushHash.put(uuid, hash);
                    pushNoteId.put(uuid, n.id);
                }
                for (MapRow m : byUuid.values()) {
                    if (!localById.containsKey(m.noteId) && m.rev > 0) {
                        JSONObject it = new JSONObject();
                        it.put("uuid", m.uuid);
                        it.put("cipher", "");
                        it.put("iv", "");
                        it.put("updatedAt", System.currentTimeMillis());
                        it.put("deleted", true);
                        it.put("baseRev", m.rev);
                        pushItems.put(it);
                        pushHash.put(m.uuid, null);
                        pushNoteId.put(m.uuid, m.noteId);
                    }
                }

                if (pushItems.length() > 0) {
                    JSONObject body = new JSONObject();
                    body.put("items", pushItems);
                    JSONObject resp = http("POST",
                            base + "/push?account=" + account, token, body);
                    JSONArray accepted = resp.optJSONArray("accepted");
                    if (accepted != null) {
                        for (int i = 0; i < accepted.length(); i++) {
                            JSONObject a = accepted.getJSONObject(i);
                            String uuid = a.getString("uuid");
                            String hash = pushHash.get(uuid);
                            if (hash == null) {
                                db.delete("sync_map", "uuid=?", new String[]{uuid});
                            } else {
                                saveMap(db, uuid, pushNoteId.get(uuid), hash,
                                        a.optLong("rev", 0));
                            }
                            res.pushed++;
                        }
                    }
                    JSONArray conflicts = resp.optJSONArray("conflicts");
                    if (conflicts != null) res.conflicts += conflicts.length();
                    // Konflik push diselesaikan pada sinkron berikutnya lewat
                    // jalur tarik (salinan konflik), tanpa kehilangan data.
                }
            } finally {
                db.close();
                mapDb.close();
            }
            prefs(ctx).edit().putLong(KEY_LAST, System.currentTimeMillis()).apply();
        } catch (Exception e) {
            res.error = e.getMessage() == null ? e.toString() : e.getMessage();
        }
        return res;
    }

    private static void saveMap(SQLiteDatabase db, String uuid, long noteId,
                                String hash, long rev) {
        ContentValues v = new ContentValues();
        v.put("uuid", uuid);
        v.put("noteId", noteId);
        v.put("hash", hash);
        v.put("rev", rev);
        db.insertWithOnConflict("sync_map", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }
}
