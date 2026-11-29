package com.dexforge.app;

import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.FileProvider;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final int MODE_APK = 0, MODE_SMALI = 1, MODE_INFO = 2;

    private Workspace ws;
    private ApkEngine eng;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private TextView logView, projectInfo, pathView;
    private ScrollView logScroll;
    private EditText filter;
    private RowAdapter adapter;

    private int mode = MODE_APK;
    private File smaliDir;
    private List<ApkEngine.EntryInfo> entries = new ArrayList<>();
    private File lastSigned;
    private File pendingSource;
    private String pendingEntry;
    private boolean busy;
    private volatile List<String> flags = new ArrayList<>();
    private volatile Set<String> billingPaths = new java.util.HashSet<>();

    private final ActivityResultLauncher<String[]> pickApk = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri != null) importApk(uri);
            });
    private final ActivityResultLauncher<String[]> pickReplace = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri != null && pendingEntry != null) replaceEntry(pendingEntry, uri);
            });
    private final ActivityResultLauncher<String> saveApk = registerForActivityResult(
            new ActivityResultContracts.CreateDocument("application/vnd.android.package-archive"), this::saveTo);
    private final ActivityResultLauncher<String> saveAny = registerForActivityResult(
            new ActivityResultContracts.CreateDocument("application/octet-stream"), this::saveTo);

    // ------------------------------------------------------------------ siklus

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_main);
        ws = new Workspace(this);
        eng = new ApkEngine(this, ws);

        logView = findViewById(R.id.logText);
        logScroll = findViewById(R.id.logScroll);
        projectInfo = findViewById(R.id.projectInfo);
        pathView = findViewById(R.id.pathText);
        filter = findViewById(R.id.filter);
        RecyclerView list = findViewById(R.id.list);
        list.setLayoutManager(new LinearLayoutManager(this));
        adapter = new RowAdapter();
        list.setAdapter(adapter);

        findViewById(R.id.btnOpen).setOnClickListener(v -> pickApk.launch(new String[]{"*/*"}));
        findViewById(R.id.btnDecompile).setOnClickListener(v -> chooseDexToDecompile());
        findViewById(R.id.btnAssemble).setOnClickListener(v -> assembleAll());
        findViewById(R.id.btnSearch).setOnClickListener(v -> searchDialog());
        findViewById(R.id.btnBuild).setOnClickListener(v -> build());
        findViewById(R.id.btnInstall).setOnClickListener(v -> install());

        findViewById(R.id.modeApk).setOnClickListener(v -> setMode(MODE_APK));
        findViewById(R.id.modeSmali).setOnClickListener(v -> setMode(MODE_SMALI));
        findViewById(R.id.modeInfo).setOnClickListener(v -> setMode(MODE_INFO));

        filter.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int c, int d) {
            }

            public void onTextChanged(CharSequence s, int a, int c, int d) {
            }

            public void afterTextChanged(Editable e) {
                refresh();
            }
        });

        smaliDir = ws.smaliRoot;
        if (ws.base.exists()) {
            loadEntries();
            io.execute(() -> {
                flags = eng.scanFlags(ws.base);
                if (ws.smaliRoot.listFiles() != null && ws.smaliRoot.listFiles().length > 0)
                    billingPaths = eng.scanSmaliBillingFiles(ws.smaliRoot);
                ui.post(this::refresh);
            });
        }
        refresh();
        log("DexForge siap. Buka APK untuk memulai.");
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh(); // berkas bisa berubah setelah kembali dari editor
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        io.shutdownNow();
    }

    // -------------------------------------------------------------- util UI

    private void log(String s) {
        ui.post(() -> {
            logView.append(s + "\n");
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void toast(String s) {
        ui.post(() -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show());
    }

    private interface Job {
        void run() throws Exception;
    }

    /** Jalankan pekerjaan berat di thread latar; satu pekerjaan pada satu waktu. */
    private void runJob(String title, Job job) {
        if (busy) {
            toast("Masih mengerjakan tugas sebelumnya…");
            return;
        }
        busy = true;
        log("▶ " + title);
        io.execute(() -> {
            try {
                job.run();
            } catch (Throwable t) {
                log("✖ " + t.getClass().getSimpleName() + ": " + t.getMessage());
            } finally {
                ui.post(() -> {
                    busy = false;
                    loadEntriesQuiet();
                    refresh();
                });
            }
        });
    }

    private boolean needApk() {
        if (!ws.base.exists()) {
            toast("Buka APK dulu");
            return false;
        }
        return true;
    }

    private boolean hasFlagHit() {
        for (String f : flags) if (f.startsWith("⚠")) return true;
        return false;
    }

    private void setMode(int m) {
        mode = m;
        refresh();
    }

    // ------------------------------------------------------------ impor APK

    private void importApk(Uri uri) {
        runJob("Membuka APK", () -> {
            ws.reset();
            Workspace.copy(getContentResolver().openInputStream(uri), ws.base);
            smaliDir = ws.smaliRoot;
            lastSigned = null;
            flags = new ArrayList<>();
            List<ApkEngine.EntryInfo> es = eng.listEntries(ws.base);
            ui.post(() -> entries = es);
            log("APK dimuat: " + Workspace.human(ws.base.length()) + ", " + es.size() + " entri");
            log("Memindai indikator pembelian/pembayaran/iklan…");
            flags = eng.scanFlags(ws.base);
            for (String f : flags) log(f);
        });
    }

    private void loadEntries() {
        try {
            entries = eng.listEntries(ws.base);
        } catch (IOException e) {
            entries = new ArrayList<>();
            log("Gagal membaca APK: " + e.getMessage());
        }
    }

    private void loadEntriesQuiet() {
        if (ws.base.exists()) loadEntries();
    }

    // -------------------------------------------------------------- daftar

    private void refresh() {
        String q = filter.getText().toString().toLowerCase();
        List<Row> rows = new ArrayList<>();
        Set<String> deleted = ws.readDeleted();
        java.util.Map<String, File> repl = ws.replacements();

        if (!ws.base.exists()) {
            projectInfo.setText("Belum ada APK dibuka");
            pathView.setText("");
            rows.add(Row.info("Tekan “Buka APK” lalu pilih berkas .apk"));
        } else {
            projectInfo.setText("APK: " + Workspace.human(ws.base.length()) + " · " + entries.size()
                    + " entri · diganti " + repl.size() + " · dihapus " + deleted.size()
                    + (hasFlagHit() ? "\n⚠ Terdeteksi pembelian/pembayaran/iklan — lihat tab Info" : ""));
            if (mode == MODE_APK) {
                pathView.setText("Isi APK (ketuk entri untuk aksi)");
                for (ApkEngine.EntryInfo e : entries) {
                    if (!q.isEmpty() && !e.name.toLowerCase().contains(q)) continue;
                    String tag = deleted.contains(e.name) ? "  [DIHAPUS]" : repl.containsKey(e.name) ? "  [DIGANTI]" : "";
                    rows.add(Row.entry(e.name, Workspace.human(e.size) + tag, deleted.contains(e.name) ? "🗑" : "📄"));
                }
                for (String n : repl.keySet()) {
                    boolean exists = false;
                    for (ApkEngine.EntryInfo e : entries) if (e.name.equals(n)) { exists = true; break; }
                    if (!exists && (q.isEmpty() || n.toLowerCase().contains(q)))
                        rows.add(Row.entry(n, "baru  [DITAMBAH]", "➕"));
                }
            } else if (mode == MODE_SMALI) {
                String rel = smaliDir.getAbsolutePath().substring(ws.root.getAbsolutePath().length());
                pathView.setText(rel);
                if (!smaliDir.equals(ws.smaliRoot)) rows.add(Row.up());
                File[] fs = smaliDir.listFiles();
                if (fs == null || fs.length == 0) {
                    if (smaliDir.equals(ws.smaliRoot))
                        rows.add(Row.info("Belum ada smali. Tekan “Dekompilasi DEX”."));
                } else {
                    Arrays.sort(fs, (a, c) -> {
                        if (a.isDirectory() != c.isDirectory()) return a.isDirectory() ? -1 : 1;
                        return a.getName().compareTo(c.getName());
                    });
                    String smaliRootAbs = ws.smaliRoot.getAbsolutePath();
                    for (File f : fs) {
                        if (!q.isEmpty() && !f.getName().toLowerCase().contains(q)) continue;
                        String relf = f.getAbsolutePath().substring(smaliRootAbs.length() + 1);
                        boolean billing = billingPaths.contains(relf);
                        rows.add(f.isDirectory() ? Row.dir(f, billing) : Row.file(f, billing));
                    }
                }
            } else {
                pathView.setText("Informasi APK");
                for (String s : flags) rows.add(Row.info(s));
                for (String s : eng.info(ws.base, entries)) rows.add(Row.info(s));
            }
        }
        adapter.set(rows);
    }

    // ---------------------------------------------------------- aksi entri

    private void entryActions(String name) {
        Set<String> deleted = ws.readDeleted();
        File r = ws.replacementFile(name);
        List<String> labels = new ArrayList<>();
        labels.add("Edit sebagai teks");
        labels.add("Ekstrak / simpan ke penyimpanan");
        labels.add("Ganti dengan berkas…");
        labels.add(deleted.contains(name) ? "Batalkan penghapusan" : "Hapus dari APK");
        if (r.exists()) labels.add("Kembalikan ke asli");
        new AlertDialog.Builder(this).setTitle(name)
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    String l = labels.get(which);
                    if (l.startsWith("Edit")) editEntry(name);
                    else if (l.startsWith("Ekstrak")) extractEntry(name);
                    else if (l.startsWith("Ganti")) {
                        pendingEntry = name;
                        pickReplace.launch(new String[]{"*/*"});
                    } else if (l.startsWith("Hapus") || l.startsWith("Batalkan")) {
                        Set<String> s = ws.readDeleted();
                        if (!s.remove(name)) s.add(name);
                        ws.writeDeleted(s);
                        refresh();
                    } else if (l.startsWith("Kembalikan")) {
                        r.delete();
                        refresh();
                    }
                }).show();
    }

    private void editEntry(String name) {
        runJob("Menyiapkan " + name, () -> {
            File r = ws.replacementFile(name);
            boolean fresh = !r.exists();
            if (fresh) eng.extractEntry(name, r);
            if (Workspace.looksBinary(r)) {
                // jangan tinggalkan salinan yang tidak diubah sebagai "pengganti"
                if (fresh) r.delete();
                throw new IOException(name + " berformat biner (mis. AndroidManifest.xml terkompilasi); tidak bisa diedit sebagai teks");
            }
            ui.post(() -> openEditor(r));
        });
    }

    private void extractEntry(String name) {
        runJob("Mengekstrak " + name, () -> {
            File tmp = new File(ws.outDir, "extract.bin");
            File r = ws.replacementFile(name);
            if (r.exists()) Workspace.copy(new java.io.FileInputStream(r), tmp);
            else eng.extractEntry(name, tmp);
            pendingSource = tmp;
            String base = name.contains("/") ? name.substring(name.lastIndexOf('/') + 1) : name;
            ui.post(() -> saveAny.launch(base));
        });
    }

    private void replaceEntry(String name, Uri uri) {
        runJob("Mengganti " + name, () -> {
            Workspace.copy(getContentResolver().openInputStream(uri), ws.replacementFile(name));
            Set<String> s = ws.readDeleted();
            if (s.remove(name)) ws.writeDeleted(s);
            log(name + " diganti (" + Workspace.human(ws.replacementFile(name).length()) + ")");
        });
    }

    private void saveTo(Uri uri) {
        if (uri == null || pendingSource == null) return;
        File src = pendingSource;
        runJob("Menyimpan berkas", () -> {
            Workspace.copy(src, getContentResolver().openOutputStream(uri));
            log("Tersimpan.");
        });
    }

    // -------------------------------------------------------------- editor

    private void openEditor(File f) {
        Intent i = new Intent(this, EditorActivity.class);
        i.putExtra(EditorActivity.EXTRA_PATH, f.getAbsolutePath());
        startActivity(i);
    }

    // ------------------------------------------------------------- DEX/smali

    private void chooseDexToDecompile() {
        if (!needApk()) return;
        List<String> dex = new ArrayList<>();
        for (ApkEngine.EntryInfo e : entries) if (ApkEngine.isDexName(e.name)) dex.add(e.name);
        if (dex.isEmpty()) {
            toast("APK tidak berisi classes.dex");
            return;
        }
        boolean[] checked = new boolean[dex.size()];
        Arrays.fill(checked, true);
        new AlertDialog.Builder(this).setTitle("Dekompilasi DEX")
                .setMultiChoiceItems(dex.toArray(new String[0]), checked, (d, i, c) -> checked[i] = c)
                .setPositiveButton("Mulai", (d, w) -> {
                    List<String> sel = new ArrayList<>();
                    for (int i = 0; i < checked.length; i++) if (checked[i]) sel.add(dex.get(i));
                    runJob("Dekompilasi " + sel, () -> {
                        for (String s : sel) eng.decompile(s, this::log);
                        Set<String> bp = eng.scanSmaliBillingFiles(ws.smaliRoot);
                        if (!bp.isEmpty()) log("⚠ " + bp.size() + " berkas/folder smali menyinggung billing/IAP (lihat penanda 💰 di daftar Smali)");
                        ui.post(() -> {
                            billingPaths = bp;
                            mode = MODE_SMALI;
                            smaliDir = ws.smaliRoot;
                        });
                    });
                }).setNegativeButton("Batal", null).show();
    }

    private void assembleAll() {
        if (!needApk()) return;
        File[] dirs = ws.smaliRoot.listFiles();
        if (dirs == null || dirs.length == 0) {
            toast("Belum ada smali; dekompilasi dulu");
            return;
        }
        runJob("Merakit smali → DEX", () -> {
            for (File d : dirs) if (d.isDirectory()) eng.assemble(d.getName(), this::log);
            log("Selesai. Tekan “Bangun & Tanda Tangan” untuk membuat APK.");
        });
    }

    private void searchDialog() {
        if (!needApk()) return;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(p, p / 2, p, 0);
        EditText find = new EditText(this);
        find.setHint("Cari…");
        find.setSingleLine();
        EditText rep = new EditText(this);
        rep.setHint("Ganti dengan… (kosongkan untuk hanya mencari)");
        rep.setSingleLine();
        CheckBox cs = new CheckBox(this);
        cs.setText("Peka huruf besar/kecil");
        cs.setChecked(true);
        box.addView(find);
        box.addView(rep);
        box.addView(cs);
        new AlertDialog.Builder(this).setTitle("Cari/Ganti di semua .smali").setView(box)
                .setPositiveButton("Jalankan", (d, w) -> {
                    String f = find.getText().toString();
                    if (f.isEmpty()) return;
                    String r = rep.getText().toString();
                    boolean replace = !r.isEmpty();
                    runJob((replace ? "Ganti '" : "Cari '") + f + "'", () -> {
                        int n = eng.searchReplace(f, replace ? r : null, cs.isChecked(), this::log);
                        log(n + " kecocokan" + (replace ? " diganti" : ""));
                    });
                }).setNegativeButton("Batal", null).show();
    }

    // ------------------------------------------------------ bangun / instal

    private void build() {
        if (!needApk()) return;
        runJob("Membangun APK", () -> {
            File f = eng.buildAndSign(this::log);
            lastSigned = f;
            ui.post(() -> new AlertDialog.Builder(this).setTitle("APK siap")
                    .setMessage(Workspace.human(f.length()) + " — simpan atau instal sekarang?")
                    .setPositiveButton("Simpan…", (d, w) -> {
                        pendingSource = f;
                        saveApk.launch("modified.apk");
                    })
                    .setNeutralButton("Instal", (d, w) -> install())
                    .setNegativeButton("Tutup", null).show());
        });
    }

    private void install() {
        File f = lastSigned != null ? lastSigned : new File(ws.outDir, "signed.apk");
        if (!f.exists()) {
            toast("Bangun APK dulu");
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            toast("Izinkan DexForge memasang aplikasi, lalu ulangi");
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName())));
            return;
        }
        Uri u = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", f);
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(u, "application/vnd.android.package-archive");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
    }

    // ============================================================== adapter

    private static class Row {
        static final int INFO = 0, ENTRY = 1, DIR = 2, FILE = 3, UP = 4;
        int kind;
        String title, sub, icon;
        File file;

        static Row info(String t) {
            Row r = new Row();
            r.kind = INFO;
            r.title = t;
            r.sub = "";
            r.icon = "";
            return r;
        }

        static Row entry(String n, String s, String ic) {
            Row r = new Row();
            r.kind = ENTRY;
            r.title = n;
            r.sub = s;
            r.icon = ic;
            return r;
        }

        static Row dir(File f, boolean billing) {
            Row r = new Row();
            r.kind = DIR;
            r.title = f.getName() + (billing ? "  💰" : "");
            r.sub = billing ? "folder · menyinggung billing/IAP" : "folder";
            r.icon = "📁";
            r.file = f;
            return r;
        }

        static Row file(File f, boolean billing) {
            Row r = new Row();
            r.kind = FILE;
            r.title = f.getName() + (billing ? "  💰" : "");
            r.sub = Workspace.human(f.length()) + (billing ? "  ⚠ billing/IAP" : "");
            r.icon = "📄";
            r.file = f;
            return r;
        }

        static Row up() {
            Row r = new Row();
            r.kind = UP;
            r.title = "..";
            r.sub = "naik satu folder";
            r.icon = "⬆";
            return r;
        }
    }

    private class RowAdapter extends RecyclerView.Adapter<RowAdapter.VH> {
        private List<Row> rows = new ArrayList<>();

        void set(List<Row> r) {
            rows = r;
            notifyDataSetChanged();
        }

        @Override
        public VH onCreateViewHolder(ViewGroup p, int t) {
            return new VH(LayoutInflater.from(p.getContext()).inflate(R.layout.row_item, p, false));
        }

        @Override
        public void onBindViewHolder(VH h, int pos) {
            Row r = rows.get(pos);
            h.icon.setText(r.icon);
            h.title.setText(r.title);
            h.sub.setText(r.sub);
            h.sub.setVisibility(r.sub.isEmpty() ? View.GONE : View.VISIBLE);
            if (r.kind == Row.INFO) h.title.setSingleLine(false);
            else h.title.setSingleLine(true);
            h.itemView.setOnClickListener(v -> click(r));
        }

        @Override
        public int getItemCount() {
            return rows.size();
        }

        class VH extends RecyclerView.ViewHolder {
            final TextView icon, title, sub;

            VH(View v) {
                super(v);
                icon = v.findViewById(R.id.rowIcon);
                title = v.findViewById(R.id.rowTitle);
                sub = v.findViewById(R.id.rowSub);
            }
        }
    }

    private void click(Row r) {
        switch (r.kind) {
            case Row.ENTRY:
                entryActions(r.title);
                break;
            case Row.DIR:
                smaliDir = r.file;
                refresh();
                break;
            case Row.UP:
                File p = smaliDir.getParentFile();
                if (p != null && p.getAbsolutePath().startsWith(ws.smaliRoot.getAbsolutePath())) smaliDir = p;
                else smaliDir = ws.smaliRoot;
                refresh();
                break;
            case Row.FILE:
                if (r.file.length() > 3 * 1024 * 1024) toast("Berkas terlalu besar untuk editor (>3 MB)");
                else if (Workspace.looksBinary(r.file)) toast("Berkas biner tidak dapat diedit");
                else openEditor(r.file);
                break;
            default:
                break;
        }
    }

    @Override
    public void onBackPressed() {
        if (mode == MODE_SMALI && !smaliDir.equals(ws.smaliRoot)) {
            smaliDir = smaliDir.getParentFile();
            refresh();
        } else {
            super.onBackPressed();
        }
    }
}
