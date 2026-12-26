package com.hozinking.notes.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.res.Configuration;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.hozinking.notes.R;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;

/**
 * Daftar Aset: catatan kodename aset FF22LAN & BUSSID di dalam Hozin Notes.
 *
 * Kinerja: data TSV (18.059 baris) diimpor sekali ke SQLite terindeks,
 * pencarian memakai query SQL ber-LIMIT dan daftar RecyclerView berpaging
 * (60 baris per halaman) — tidak ada pemuatan semua baris ke memori,
 * tidak ada pustaka tambahan, ukuran APK hanya bertambah data TSV-nya.
 *
 * UI mengikuti identitas kaca Hozin Notes yang sudah ada: latar gradien
 * tema aplikasi, kaca dipakai seperlunya (kepala, pencarian, tab segmen),
 * baris daftar datar dengan garis pemisah agar hierarkinya jelas.
 */
public class AsetCatatanActivity extends AppCompatActivity {

    private static final int PAGE = 60;
    private static final String[] GAMES = {"ff22lan", "bussid"};
    private static final String[] GAME_LABELS = {"FF22LAN", "BUSSID"};

    // Pratinjau ringan: satu atlas WebP 480x192 (10 thumbnail 96px, ~11 KB)
    // untuk contoh tekstur/minimap/terrain/mesh; aset lain ikon jenis teks.
    private static final java.util.Map<String,Integer> PRATINJAU = new java.util.HashMap<>();
    static {
        String[] kode = {"6b486fde189898a44a21af96f6feb0dc","1b736daafc0032b479be8b842197948c",
            "65450c899c5b051459e4f581f5940a70","0444c72f9e10cab46a7e5f2beb345410",
            "15c561ecff652bf4da6f798b02c85827","5e339f923d8a33d46ac15500b23e4477",
            "b8b5eb458e2f2e240adb05576259e4d4","ef05c60c0311d7e43aac3a0e5a69a0a4",
            "dfd505783b7cea345a96910e8b443136","c2dcec6d388ebb243b5725bd9ff16cfa",
            "puddles","asphalt_repair_cracks","Asphalt_Refl_Norm"};
        for (int i = 0; i < kode.length; i++) PRATINJAU.put(kode[i], i);
    }
    private Bitmap atlas;
    private Bitmap thumbnail(String kodename) {
        Integer idx = PRATINJAU.get(kodename);
        if (idx == null) return null;
        try {
            if (atlas == null) atlas = BitmapFactory.decodeStream(getAssets().open("pratinjau.webp"));
            if (atlas == null) return null;
            return Bitmap.createBitmap(atlas, (idx % 5) * 96, (idx / 5) * 96, 96, 96);
        } catch (Exception e) { return null; }
    }
    private AsetDb db;
    private final Handler main = new Handler(Looper.getMainLooper());
    private int game = 0;
    private String jenis = null; // null = semua
    private String query = "";
    private boolean loading = false;
    private boolean endReached = false;

    private TextView info;
    private TextView empty;
    private LinearLayout chipRow;
    private TextView[] tabViews;
    private AsetAdapter adapter;
    private int ink, inkSoft, accent;

    static final class Row {
        final String jenis, nama, kodename, info;
        Row(String j, String n, String k, String i) { jenis = j; nama = n; kodename = k; info = i; }
    }

    /** SQLite kecil: satu tabel, indeks (game, nama) dan (game, kodename). */
    static final class AsetDb extends SQLiteOpenHelper {
        AsetDb(Context c) { super(c, "daftar-aset.db", null, 2); }
        @Override public void onCreate(SQLiteDatabase d) {
            d.execSQL("CREATE TABLE aset(game TEXT, jenis TEXT, nama TEXT, kodename TEXT, info TEXT)");
            d.execSQL("CREATE INDEX idx_aset_nama ON aset(game, nama)");
            d.execSQL("CREATE INDEX idx_aset_kode ON aset(game, kodename)");
            d.execSQL("CREATE INDEX idx_aset_jenis ON aset(game, jenis)");
        }
        @Override public void onUpgrade(SQLiteDatabase d, int o, int n) { d.execSQL("DROP TABLE IF EXISTS aset"); onCreate(d); }
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        boolean night = (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        ink = night ? 0xFFF1F4FB : 0xFF151A2B;
        inkSoft = night ? 0xFF98A1B5 : 0xFF5B6478;
        accent = 0xFF8B5CF6;
        db = new AsetDb(this);
        setContentView(buildUi());
        info.setText("Menyiapkan daftar aset…");
        Executors.newSingleThreadExecutor().execute(() -> {
            ensureImported();
            main.post(() -> { refreshTabs(); buildChips(); reload(); });
        });
    }

    // ---------- data ----------

    private void ensureImported() {
        SQLiteDatabase d = db.getWritableDatabase();
        try (Cursor c = d.rawQuery("SELECT COUNT(*) FROM aset", null)) {
            if (c.moveToFirst() && c.getInt(0) > 0) return;
        }
        d.beginTransaction();
        try {
            for (String g : GAMES) {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(
                        getAssets().open(g + ".tsv"), StandardCharsets.UTF_8))) {
                    String line;
                    ContentValues v = new ContentValues();
                    while ((line = r.readLine()) != null) {
                        String[] p = line.split("\t", -1);
                        if (p.length < 3) continue;
                        v.clear();
                        v.put("game", g);
                        v.put("jenis", p[0].trim());
                        v.put("nama", p[1].trim());
                        v.put("kodename", p[2].trim());
                        v.put("info", p.length > 3 ? p[3].trim() : "");
                        d.insert("aset", null, v);
                    }
                }
            }
            d.setTransactionSuccessful();
        } catch (Exception ignored) {
        } finally {
            d.endTransaction();
        }
    }

    private String whereSql(List<String> args) {
        StringBuilder w = new StringBuilder("game=?");
        args.add(GAMES[game]);
        if (jenis != null) { w.append(" AND jenis=?"); args.add(jenis); }
        if (!query.isEmpty()) {
            w.append(" AND (nama LIKE ? OR kodename LIKE ? OR jenis LIKE ?)");
            String like = "%" + query + "%";
            args.add(like); args.add(like); args.add(like);
        }
        return w.toString();
    }

    private void reload() {
        endReached = false;
        adapter.rows.clear();
        adapter.notifyDataSetChanged();
        loadPage(true);
    }

    private void loadPage(boolean first) {
        if (loading || endReached) return;
        loading = true;
        final int offset = adapter.rows.size();
        final String q = query, j = jenis;
        final int g = game;
        Executors.newSingleThreadExecutor().execute(() -> {
            List<Row> page = new ArrayList<>();
            int total = 0;
            try {
                SQLiteDatabase d = db.getReadableDatabase();
                List<String> args = new ArrayList<>();
                String where = whereSql(args);
                try (Cursor c = d.rawQuery("SELECT COUNT(*) FROM aset WHERE " + where,
                        args.toArray(new String[0]))) {
                    if (c.moveToFirst()) total = c.getInt(0);
                }
                List<String> args2 = new ArrayList<>(args);
                args2.add(String.valueOf(PAGE));
                args2.add(String.valueOf(offset));
                try (Cursor c = d.rawQuery(
                        "SELECT jenis,nama,kodename,info FROM aset WHERE " + where
                                + " ORDER BY nama LIMIT ? OFFSET ?",
                        args2.toArray(new String[0]))) {
                    while (c.moveToNext()) {
                        page.add(new Row(c.getString(0), c.getString(1),
                                c.getString(2), c.getString(3)));
                    }
                }
            } catch (Exception ignored) { }
            final int totalF = total;
            main.post(() -> {
                loading = false;
                if (g != game || !q.equals(query) || (j == null ? jenis != null : !j.equals(jenis))) return;
                int start = adapter.rows.size();
                adapter.rows.addAll(page);
                adapter.notifyItemRangeInserted(start, page.size());
                endReached = page.size() < PAGE;
                info.setText(String.format(Locale.US, "%s · %,d aset%s · ketuk baris = salin kodename",
                        GAME_LABELS[game], totalF,
                        jenis != null ? " · " + jenis : ""));
                empty.setVisibility(totalF == 0 ? View.VISIBLE : View.GONE);
                if (totalF == 0) {
                    empty.setText(query.isEmpty()
                            ? "Belum ada data aset."
                            : "Tidak ada aset cocok dengan \"" + query + "\". Coba kata lain atau ganti tab.");
                }
            });
        });
    }

    private List<String> jenisList() {
        List<String> out = new ArrayList<>();
        try (Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT jenis, COUNT(*) n FROM aset WHERE game=? GROUP BY jenis ORDER BY n DESC",
                new String[]{GAMES[game]})) {
            while (c.moveToNext()) out.add(c.getString(0));
        } catch (Exception ignored) { }
        return out;
    }

    private int countGame(int g) {
        try (Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT COUNT(*) FROM aset WHERE game=?", new String[]{GAMES[g]})) {
            if (c.moveToFirst()) return c.getInt(0);
        } catch (Exception ignored) { }
        return 0;
    }

    // ---------- UI ----------

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private GradientDrawable glass(int fill, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        g.setStroke(dp(1), 0x66FFFFFF);
        return g;
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(14), dp(16), dp(10));

        // Kepala: tombol kembali + judul + keterangan singkat.
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageButton back = new ImageButton(this);
        back.setImageResource(R.drawable.ic_back);
        back.setBackgroundResource(android.R.drawable.list_selector_background);
        back.setContentDescription("Kembali");
        back.setColorFilter(ink);
        back.setPadding(dp(8), dp(8), dp(8), dp(8));
        back.setOnClickListener(v -> finish());
        head.addView(back, new LinearLayout.LayoutParams(dp(44), dp(44)));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("Daftar Aset");
        title.setTextColor(ink);
        title.setTextSize(22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titles.addView(title);
        TextView sub = new TextView(this);
        sub.setText("Kodename aset hasil ekstrak. Cari namanya, ketuk untuk menyalin kodename.");
        sub.setTextColor(inkSoft);
        sub.setTextSize(13);
        titles.addView(sub);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, -2, 1);
        tp.leftMargin = dp(6);
        head.addView(titles, tp);
        root.addView(head);

        // Tab segmen kaca: FF22LAN | BUSSID, dengan jumlah aset nyata.
        LinearLayout seg = new LinearLayout(this);
        seg.setBackground(glass(0x2EFFFFFF, 16));
        seg.setPadding(dp(4), dp(4), dp(4), dp(4));
        tabViews = new TextView[2];
        for (int i = 0; i < 2; i++) {
            final int idx = i;
            TextView t = new TextView(this);
            t.setGravity(Gravity.CENTER);
            t.setTextSize(15);
            t.setPadding(0, dp(10), 0, dp(10));
            t.setOnClickListener(v -> {
                if (game == idx) return;
                game = idx;
                jenis = null;
                refreshTabs();
                buildChips();
                reload();
            });
            tabViews[i] = t;
            seg.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        }
        LinearLayout.LayoutParams segLp = new LinearLayout.LayoutParams(-1, -2);
        segLp.topMargin = dp(16);
        root.addView(seg, segLp);
        refreshTabs();

        // Pencarian kaca.
        LinearLayout searchBox = new LinearLayout(this);
        searchBox.setGravity(Gravity.CENTER_VERTICAL);
        searchBox.setBackground(glass(0x40FFFFFF, 16));
        searchBox.setPadding(dp(14), 0, dp(14), 0);
        TextView mag = new TextView(this);
        mag.setText("⌕");
        mag.setTextColor(inkSoft);
        mag.setTextSize(20);
        searchBox.addView(mag);
        EditText cari = new EditText(this);
        cari.setHint("Cari nama aset, kodename, atau jenis…");
        cari.setTextColor(ink);
        cari.setHintTextColor(inkSoft);
        cari.setTextSize(15);
        cari.setBackground(null);
        cari.setSingleLine(true);
        cari.setPadding(dp(10), dp(13), 0, dp(13));
        cari.addTextChangedListener(new TextWatcher() {
            private Runnable pending;
            @Override public void afterTextChanged(Editable e) {
                if (pending != null) main.removeCallbacks(pending);
                pending = () -> {
                    query = e.toString().trim();
                    reload();
                };
                main.postDelayed(pending, 220); // debounce: query SQL tidak tiap huruf
            }
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
        });
        searchBox.addView(cari, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(-1, -2);
        sbLp.topMargin = dp(12);
        root.addView(searchBox, sbLp);

        // Chip jenis (dari data nyata per game).
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        chipRow = new LinearLayout(this);
        chipRow.setPadding(0, dp(12), 0, dp(2));
        hsv.addView(chipRow);
        root.addView(hsv);

        info = new TextView(this);
        info.setTextColor(inkSoft);
        info.setTextSize(12.5f);
        info.setPadding(dp(2), dp(10), dp(2), dp(8));
        root.addView(info);

        // Daftar: satu wadah kaca, baris datar berpemisah.
        FrameLayout listBox = new FrameLayout(this);
        listBox.setBackground(glass(0x2EFFFFFF, 20));
        RecyclerView rv = new RecyclerView(this);
        LinearLayoutManager lm = new LinearLayoutManager(this);
        rv.setLayoutManager(lm);
        rv.setHasFixedSize(true);
        adapter = new AsetAdapter();
        rv.setAdapter(adapter);
        rv.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrolled(@NonNull RecyclerView r, int dx, int dy) {
                if (dy > 0 && lm.findLastVisibleItemPosition() >= adapter.rows.size() - 12) {
                    loadPage(false);
                }
            }
        });
        listBox.addView(rv, new FrameLayout.LayoutParams(-1, -1));
        empty = new TextView(this);
        empty.setTextColor(inkSoft);
        empty.setTextSize(14);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(24), dp(24), dp(24), dp(24));
        empty.setVisibility(View.GONE);
        listBox.addView(empty, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        root.addView(listBox, new LinearLayout.LayoutParams(-1, 0, 1));
        return root;
    }

    private void refreshTabs() {
        for (int i = 0; i < 2; i++) {
            boolean active = i == game;
            int n = countGame(i);
            tabViews[i].setText(n > 0
                    ? String.format(Locale.US, "%s · %,d", GAME_LABELS[i], n)
                    : GAME_LABELS[i]);
            tabViews[i].setTextColor(active ? Color.WHITE : inkSoft);
            tabViews[i].setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            tabViews[i].setBackground(active ? glass(accent, 12) : null);
        }
    }

    private void buildChips() {
        chipRow.removeAllViews();
        List<String> all = new ArrayList<>();
        all.add(null);
        all.addAll(jenisList());
        for (String j : all) {
            boolean active = (j == null && jenis == null) || (j != null && j.equals(jenis));
            TextView chip = new TextView(this);
            chip.setText(j == null ? "Semua" : j);
            chip.setTextSize(13);
            chip.setTextColor(active ? Color.WHITE : ink);
            chip.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            chip.setBackground(glass(active ? accent : 0x33FFFFFF, 999));
            chip.setPadding(dp(14), dp(7), dp(14), dp(7));
            chip.setOnClickListener(v -> {
                jenis = j;
                buildChips();
                reload();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.rightMargin = dp(8);
            chipRow.addView(chip, lp);
        }
    }

    /** Keterangan kira-kira isi aset, diturunkan dari jenis + nama hasil ekstrak. */
    static String describe(Row r) {
        String n = r.nama.toLowerCase(Locale.US);
        String j = r.jenis;
        if (j.equals("Audio") || j.equals("AudioClip")) {
            if (n.contains("lobby")) return "Musik latar lobby";
            if (n.startsWith("bgm") || n.contains("music")) return "Musik latar permainan";
            if (n.contains("gacha")) return "Musik layar gacha";
            if (n.contains("voice") || n.contains("vo_")) return "Suara karakter";
            if (n.contains("ui") || n.contains("click") || n.contains("button")) return "Suara antarmuka";
            if (n.contains("weapon") || n.contains("gun") || n.contains("shoot") || n.contains("fire")) return "Suara senjata";
            if (n.contains("foot") || n.contains("step")) return "Suara langkah";
            if (n.contains("pet")) return "Suara pet";
            return "Klip suara permainan";
        }
        if (j.equals("Tekstur") || j.equals("Texture2D") || j.equals("Sprite")) {
            if (n.contains("minimap")) return "Gambar minimap area permainan";
            if (n.contains("lightmap")) return "Peta cahaya terrain/map";
            if (n.endsWith("_n") || n.contains("_normal")) return "Tekstur normal (relief permukaan)";
            if (n.endsWith("_s") || n.endsWith("_m") || n.endsWith("_sa")) return "Tekstur pendukung material (kilap/logam)";
            if (n.contains("ui") || n.contains("_bg")) return "Gambar latar antarmuka";
            if (n.contains("head") || n.contains("face") || n.contains("hair")) return "Tekstur kepala/wajah karakter";
            if (n.contains("backpack")) return "Tekstur tas/ransel";
            if (n.contains("vehicle") || n.contains("suv") || n.contains("car") || n.contains("bus")) return "Tekstur kendaraan";
            if (n.contains("weapon") || n.contains("gun")) return "Tekstur senjata";
            if (n.contains("road") || n.contains("asphalt")) return "Tekstur jalan/aspal";
            if (n.contains("tree") || n.contains("leaf") || n.contains("grass")) return "Tekstur alam (pohon/daun/rumput)";
            if (n.contains("house") || n.contains("building") || n.contains("wall")) return "Tekstur bangunan";
            return "Gambar tekstur permukaan model";
        }
        if (j.equals("Mesh 3D") || j.equals("Mesh")) {
            if (n.contains("lod")) return "Model 3D dengan tingkat detail (LOD)";
            if (n.contains("house") || n.contains("building") || n.contains("town")) return "Model 3D bangunan map";
            if (n.contains("vehicle") || n.contains("car") || n.contains("bus") || n.contains("moto")) return "Model 3D kendaraan";
            if (n.contains("weapon") || n.contains("gun")) return "Model 3D senjata";
            if (n.contains("tree") || n.contains("rock")) return "Model 3D alam map";
            if (n.contains("body") || n.contains("head")) return "Model 3D bagian karakter/kendaraan";
            return "Model 3D (mesh) aset permainan";
        }
        if (j.equals("GameObject")) {
            if (n.contains("passenger")) return "Objek penumpang/NPC";
            if (n.contains("driver")) return "Objek pengemudi";
            if (n.contains("bus") || n.contains("vehicle")) return "Objek kendaraan di scene";
            if (n.contains("house") || n.contains("building")) return "Objek bangunan di scene";
            return "Objek scene (prefab) permainan";
        }
        if (j.equals("Material")) return "Material: warna, kilap, dan pantulan permukaan";
        if (j.equals("PhysicMaterial")) return "Material fisika: gesekan dan pantulan tabrakan";
        if (j.equals("MonoScript")) return "Skrip logika permainan (kelas kode)";
        if (j.equals("MonoBehaviour")) return "Data komponen logika pada objek";
        if (j.equals("AnimationClip")) return "Animasi gerakan model/karakter";
        return "Aset " + j.toLowerCase(Locale.US) + " permainan";
    }

    /** Panduan edit per jenis aset: berkas ini enaknya diedit bagaimana. */
    static String editHint(Row r) {
        String j = r.jenis;
        if (j.equals("Tekstur") || j.equals("Texture2D") || j.equals("Sprite") || j.equals("Cubemap"))
            return "Edit: ganti gambar ukuran & format sama persis, jangan ubah dimensi";
        if (j.equals("Mesh 3D") || j.equals("Mesh"))
            return "Edit: ekspor OBJ, ubah bentuk, impor lagi jumlah titik/segitiga sama";
        if (j.equals("Audio") || j.equals("AudioClip"))
            return "Edit: ganti bunyi durasi & ukuran berkas sama persis";
        if (j.equals("Material"))
            return "Edit: ubah warna/kilap/pantulan, teksturnya jangan diganti nama";
        if (j.equals("GameObject"))
            return "Edit: jangan hapus/renama, ubah lewat tekstur/material/mesh anaknya";
        if (j.equals("MonoScript") || j.equals("MonoBehaviour"))
            return "Jangan diedit dari aset: ini logika, ubah lewat server/kode";
        if (j.equals("AnimationClip") || j.equals("AnimatorController") || j.equals("Avatar"))
            return "Edit berisiko: struktur tulang/klip harus sama persis";
        if (j.equals("PhysicMaterial"))
            return "Edit: angka gesekan/pantulan saja, kecil-kecil dulu";
        if (j.equals("Prefab Bus"))
            return "Edit: kecepatan di prefab ini, cadangan .bak dulu";
        return "Edit: cadangan dulu, ukuran & struktur berkas dipertahankan";
    }

    private void copy(String label, String value) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText(label, value));
        Toast.makeText(this, label + " disalin: " + value, Toast.LENGTH_SHORT).show();
    }

    private final class AsetAdapter extends RecyclerView.Adapter<AsetAdapter.Holder> {
        final List<Row> rows = new ArrayList<>();

        final class Holder extends RecyclerView.ViewHolder {
            final TextView nama, kode, meta, desc;
            final ImageView thumb;
            final ImageButton copyBtn;
            Holder(View v, TextView n, TextView k, TextView m, TextView d, ImageButton b, ImageView t) {
                super(v); nama = n; kode = k; meta = m; desc = d; copyBtn = b; thumb = t;
            }
        }

        @NonNull @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            LinearLayout row = new LinearLayout(parent.getContext());
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(16), dp(11), dp(8), dp(11));
            row.setBackgroundResource(android.R.drawable.list_selector_background);

            ImageView thumb = new ImageView(parent.getContext());
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumb.setBackground(glass(0x33FFFFFF, 10));
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(dp(48), dp(48));
            tlp.rightMargin = dp(12);
            row.addView(thumb, tlp);
            LinearLayout texts = new LinearLayout(parent.getContext());
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView nama = new TextView(parent.getContext());
            nama.setTextColor(ink);
            nama.setTextSize(15);
            nama.setTypeface(Typeface.DEFAULT_BOLD);
            nama.setSingleLine(true);
            nama.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(nama);
            TextView desc = new TextView(parent.getContext());
            desc.setTextColor(inkSoft);
            desc.setTextSize(12);
            desc.setSingleLine(true);
            desc.setEllipsize(TextUtils.TruncateAt.END);
            TextView kode = new TextView(parent.getContext());
            kode.setTextColor(inkSoft);
            kode.setTextSize(12.5f);
            kode.setTypeface(Typeface.MONOSPACE);
            kode.setSingleLine(true);
            kode.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            texts.addView(kode);
            texts.addView(desc);
            row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1));

            TextView meta = new TextView(parent.getContext());
            meta.setTextColor(inkSoft);
            meta.setTextSize(11.5f);
            meta.setGravity(Gravity.END);
            meta.setPadding(dp(8), 0, dp(2), 0);
            row.addView(meta);

            ImageButton copyBtn = new ImageButton(parent.getContext());
            copyBtn.setImageResource(R.drawable.ic_copy);
            copyBtn.setBackgroundResource(android.R.drawable.list_selector_background);
            copyBtn.setContentDescription("Salin kodename");
            copyBtn.setColorFilter(inkSoft);
            copyBtn.setPadding(dp(10), dp(10), dp(10), dp(10));
            row.addView(copyBtn, new LinearLayout.LayoutParams(dp(44), dp(44)));

            // Garis pemisah tipis di bawah baris.
            LinearLayout wrap = new LinearLayout(parent.getContext());
            wrap.setOrientation(LinearLayout.VERTICAL);
            wrap.addView(row);
            View divider = new View(parent.getContext());
            divider.setBackgroundColor(0x26FFFFFF);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, dp(1));
            dlp.leftMargin = dp(16);
            wrap.addView(divider, dlp);
            wrap.setLayoutParams(new RecyclerView.LayoutParams(-1, -2));
            return new Holder(wrap, nama, kode, meta, desc, copyBtn, thumb);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int pos) {
            Row r = rows.get(pos);
            h.nama.setText(r.nama.isEmpty() ? "(tanpa nama)" : r.nama);
            h.kode.setText(r.kodename);
            h.desc.setText(describe(r) + " · " + editHint(r));
            h.meta.setText(r.info.isEmpty() ? r.jenis : r.jenis + "\n" + r.info);
            Bitmap bm = thumbnail(r.kodename);
            if (bm == null) bm = thumbnail(r.nama);
            h.thumb.setImageBitmap(bm);
            h.thumb.setVisibility(bm == null ? View.GONE : View.VISIBLE);
            h.itemView.setOnClickListener(v -> copy("Kodename", r.kodename));
            h.itemView.setOnLongClickListener(v -> { copy("Nama aset", r.nama); return true; });
            h.copyBtn.setOnClickListener(v -> copy("Kodename", r.kodename));
        }

        @Override public int getItemCount() { return rows.size(); }
    }
}
