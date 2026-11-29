package com.dexforge.app;

import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.content.pm.ServiceInfo;
import android.os.Build;

import com.android.apksig.ApkSigner;

import org.jf.baksmali.Baksmali;
import org.jf.baksmali.BaksmaliOptions;
import org.jf.dexlib2.DexFileFactory;
import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.dexbacked.DexBackedDexFile;
import org.jf.smali.Smali;
import org.jf.smali.SmaliOptions;

import java.io.*;
import java.nio.charset.Charset;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Operasi APK/DEX: daftar entri, baksmali, smali, tulis ulang ZIP (aligned), tanda tangan. */
public class ApkEngine {

    public interface Logger {
        void log(String s);
    }

    public static class EntryInfo {
        public final String name;
        public final long size, csize;
        public final boolean stored;

        EntryInfo(String n, long s, long c, boolean st) {
            name = n;
            size = s;
            csize = c;
            stored = st;
        }
    }

    private static final Pattern DEX_NAME = Pattern.compile("^classes\\d*\\.dex$");

    private final Context ctx;
    private final Workspace ws;

    public ApkEngine(Context c, Workspace w) {
        ctx = c;
        ws = w;
    }

    public static boolean isDexName(String n) {
        return DEX_NAME.matcher(n).matches();
    }

    // ---------------------------------------------------------------- entri

    public List<EntryInfo> listEntries(File apk) throws IOException {
        List<EntryInfo> out = new ArrayList<>();
        try (ZipFile z = new ZipFile(apk)) {
            Enumeration<? extends ZipEntry> en = z.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                out.add(new EntryInfo(e.getName(), e.getSize(), e.getCompressedSize(),
                        e.getMethod() == ZipEntry.STORED));
            }
        }
        Collections.sort(out, new Comparator<EntryInfo>() {
            @Override
            public int compare(EntryInfo a, EntryInfo b) {
                return a.name.compareTo(b.name);
            }
        });
        return out;
    }

    public void extractEntry(String name, File dst) throws IOException {
        try (ZipFile z = new ZipFile(ws.base)) {
            ZipEntry e = z.getEntry(name);
            if (e == null) throw new FileNotFoundException(name);
            Workspace.copy(z.getInputStream(e), dst);
        }
    }

    // ----------------------------------------------------------------- DEX

    /** Versi header DEX (mis. 35, 37, 38, 39) -> API level untuk smali/baksmali agar versi keluaran sama. */
    private int apiForDex(File dex) {
        try (InputStream i = new FileInputStream(dex)) {
            byte[] h = new byte[8];
            if (i.read(h) == 8) {
                int v = (h[4] - '0') * 100 + (h[5] - '0') * 10 + (h[6] - '0');
                if (v >= 39) return 28;
                if (v >= 38) return 26;
                if (v >= 37) return 24;
            }
        } catch (IOException ignored) {
        }
        return 15;
    }

    public void decompile(String dexName, Logger log) throws Exception {
        File tmp = new File(ws.root, "tmp_" + dexName);
        extractEntry(dexName, tmp);
        int api = apiForDex(tmp);
        File out = new File(ws.smaliRoot, dexName.substring(0, dexName.length() - 4));
        Workspace.deleteRec(out);
        out.mkdirs();
        log.log("baksmali " + dexName + " (api " + api + ") …");
        DexBackedDexFile dex = DexFileFactory.loadDexFile(tmp, Opcodes.forApi(api));
        BaksmaliOptions bo = new BaksmaliOptions();
        bo.apiLevel = api;
        boolean ok = Baksmali.disassembleDexFile(dex, out, 2, bo);
        tmp.delete();
        if (!ok) throw new IOException("baksmali melaporkan kesalahan untuk " + dexName);
        log.log("selesai: " + countFiles(out) + " kelas -> smali/" + out.getName());
    }

    /** Rakit folder smali/<nama> menjadi replace/<nama>.dex. */
    public void assemble(String dirName, Logger log) throws Exception {
        File dir = new File(ws.smaliRoot, dirName);
        File outDex = ws.replacementFile(dirName + ".dex");
        outDex.getParentFile().mkdirs();
        // gunakan versi DEX asli bila ada
        int api = 15;
        File tmp = new File(ws.root, "tmp_ver.dex");
        try {
            extractEntry(dirName + ".dex", tmp);
            api = apiForDex(tmp);
        } catch (IOException ignored) {
        } finally {
            tmp.delete();
        }
        log.log("smali " + dirName + " (api " + api + ") …");
        SmaliOptions so = new SmaliOptions();
        so.outputDexFile = outDex.getAbsolutePath();
        so.apiLevel = api;
        so.jobs = 1;
        so.verboseErrors = true;
        boolean ok = Smali.assemble(so, Collections.singletonList(dir.getAbsolutePath()));
        if (!ok) {
            outDex.delete();
            throw new IOException("smali gagal: periksa sintaks (lihat Logcat untuk baris kesalahan)");
        }
        log.log("OK -> " + dirName + ".dex (" + Workspace.human(outDex.length()) + ")");
    }

    private int countFiles(File d) {
        int n = 0;
        File[] fs = d.listFiles();
        if (fs == null) return 0;
        for (File f : fs) n += f.isDirectory() ? countFiles(f) : 1;
        return n;
    }

    // ---------------------------------------------------- cari / ganti smali

    /** Cari teks di semua berkas .smali. Jika replace != null, ganti dan tulis kembali. Mengembalikan jumlah kecocokan. */
    public int searchReplace(String find, String replace, boolean caseSensitive, Logger log) throws IOException {
        int[] total = {0, 0};
        walk(ws.smaliRoot, find, replace, caseSensitive, log, total);
        if (total[1] > 0) log.log("(" + (total[0] - 150) + " hasil lain tidak ditampilkan)");
        return total[0];
    }

    private void walk(File d, String find, String rep, boolean cs, Logger log, int[] total) throws IOException {
        File[] fs = d.listFiles();
        if (fs == null) return;
        Arrays.sort(fs);
        for (File f : fs) {
            if (f.isDirectory()) {
                walk(f, find, rep, cs, log, total);
                continue;
            }
            if (!f.getName().endsWith(".smali") || f.length() > 8 * 1024 * 1024) continue;
            String text = Workspace.readText(f);
            String hay = cs ? text : text.toLowerCase(Locale.ROOT);
            String needle = cs ? find : find.toLowerCase(Locale.ROOT);
            int idx = hay.indexOf(needle);
            if (idx < 0) continue;
            int count = 0;
            StringBuilder sb = rep != null ? new StringBuilder() : null;
            int last = 0;
            String rel = f.getAbsolutePath().substring(ws.smaliRoot.getAbsolutePath().length() + 1);
            while (idx >= 0) {
                count++;
                total[0]++;
                if (total[0] <= 150) {
                    int ls = text.lastIndexOf('\n', idx) + 1;
                    int le = text.indexOf('\n', idx);
                    if (le < 0) le = text.length();
                    String line = text.substring(ls, le).trim();
                    if (line.length() > 90) line = line.substring(0, 90) + "…";
                    log.log(rel + ": " + line);
                } else {
                    total[1] = 1;
                }
                if (sb != null) {
                    sb.append(text, last, idx).append(rep);
                    last = idx + find.length();
                }
                idx = hay.indexOf(needle, idx + Math.max(1, needle.length()));
            }
            if (sb != null) {
                sb.append(text.substring(last));
                Workspace.writeText(f, sb.toString());
            }
        }
    }

    // ------------------------------------------------------ bangun + tanda tangan

    private static boolean isSignatureEntry(String n) {
        if (!n.startsWith("META-INF/")) return false;
        String u = n.toUpperCase(Locale.ROOT);
        return u.equals("META-INF/MANIFEST.MF") || u.endsWith(".SF") || u.endsWith(".RSA")
                || u.endsWith(".DSA") || u.endsWith(".EC");
    }

    private static boolean forceStore(String n) {
        return n.equals("resources.arsc") || n.endsWith(".so");
    }

    private static class Counting extends FilterOutputStream {
        long n;

        Counting(OutputStream o) {
            super(o);
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            n++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            n += len;
        }
    }

    /** Tulis ulang APK dengan penggantian/penghapusan, perataan 4 byte (4096 untuk .so). */
    public void rebuildUnsigned(File dst, Logger log) throws IOException {
        Set<String> deleted = ws.readDeleted();
        Map<String, File> repl = ws.replacements();
        Set<String> done = new HashSet<>();
        int replaced = 0, removed = 0;

        try (ZipFile zf = new ZipFile(ws.base);
             Counting cnt = new Counting(new BufferedOutputStream(new FileOutputStream(dst)));
             ZipOutputStream zo = new ZipOutputStream(cnt)) {
            zo.setLevel(6);
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String n = e.getName();
                if (e.isDirectory() || isSignatureEntry(n)) continue;
                if (deleted.contains(n)) {
                    removed++;
                    continue;
                }
                done.add(n);
                File r = repl.get(n);
                if (r != null) {
                    replaced++;
                    putFile(zo, cnt, n, r, forceStore(n));
                } else if (e.getMethod() == ZipEntry.STORED) {
                    putStoredFromZip(zo, cnt, n, zf, e);
                } else {
                    zo.closeEntry();
                    ZipEntry ne = new ZipEntry(n);
                    ne.setMethod(ZipEntry.DEFLATED);
                    zo.putNextEntry(ne);
                    pump(zf.getInputStream(e), zo);
                    zo.closeEntry();
                }
            }
            for (Map.Entry<String, File> me : repl.entrySet()) {
                if (done.contains(me.getKey()) || deleted.contains(me.getKey())) continue;
                if (isSignatureEntry(me.getKey())) continue;
                putFile(zo, cnt, me.getKey(), me.getValue(), forceStore(me.getKey()));
                replaced++;
                log.log("entri baru: " + me.getKey());
            }
        }
        log.log("APK ditulis ulang: " + replaced + " diganti/ditambah, " + removed + " dihapus");
    }

    private void putStoredFromZip(ZipOutputStream zo, Counting cnt, String n, ZipFile zf, ZipEntry e) throws IOException {
        ZipEntry ne = storedEntry(zo, cnt, n, e.getSize(), e.getCrc());
        zo.putNextEntry(ne);
        pump(zf.getInputStream(e), zo);
        zo.closeEntry();
    }

    private void putFile(ZipOutputStream zo, Counting cnt, String n, File f, boolean store) throws IOException {
        if (store) {
            CRC32 crc = new CRC32();
            try (InputStream i = new FileInputStream(f)) {
                byte[] b = new byte[65536];
                int k;
                while ((k = i.read(b)) > 0) crc.update(b, 0, k);
            }
            ZipEntry ne = storedEntry(zo, cnt, n, f.length(), crc.getValue());
            zo.putNextEntry(ne);
        } else {
            zo.closeEntry();
            ZipEntry ne = new ZipEntry(n);
            ne.setMethod(ZipEntry.DEFLATED);
            zo.putNextEntry(ne);
        }
        pump(new FileInputStream(f), zo);
        zo.closeEntry();
    }

    private ZipEntry storedEntry(ZipOutputStream zo, Counting cnt, String n, long size, long crc) throws IOException {
        zo.closeEntry(); // pastikan data descriptor entri sebelumnya sudah ditulis sebelum menghitung offset
        ZipEntry ne = new ZipEntry(n);
        ne.setMethod(ZipEntry.STORED);
        ne.setSize(size);
        ne.setCompressedSize(size);
        ne.setCrc(crc);
        int align = n.endsWith(".so") ? 4096 : 4;
        long hdr = 30 + n.getBytes(Charset.forName("UTF-8")).length;
        int pad = (int) ((align - ((cnt.n + hdr) % align)) % align);
        if (pad > 0) ne.setExtra(new byte[pad]);
        return ne;
    }

    private static void pump(InputStream in, OutputStream out) throws IOException {
        try (InputStream i = in) {
            byte[] b = new byte[65536];
            int n;
            while ((n = i.read(b)) > 0) out.write(b, 0, n);
        }
    }

    private byte[] asset(String name) throws IOException {
        try (InputStream i = ctx.getAssets().open(name)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = i.read(b)) > 0) bo.write(b, 0, n);
            return bo.toByteArray();
        }
    }

    public void sign(File unsigned, File signed, Logger log) throws Exception {
        PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(asset("key.pk8")));
        X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(asset("cert.der")));
        ApkSigner.SignerConfig sc = new ApkSigner.SignerConfig.Builder("dexforge", key,
                Collections.singletonList(cert)).build();
        signed.delete();
        new ApkSigner.Builder(Collections.singletonList(sc))
                .setInputApk(unsigned)
                .setOutputApk(signed)
                .setMinSdkVersion(23)
                .setV1SigningEnabled(true)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                .setCreatedBy("DexForge")
                .build()
                .sign();
        log.log("ditandatangani (v1+v2+v3): " + Workspace.human(signed.length()));
    }

    public File buildAndSign(Logger log) throws Exception {
        ws.outDir.mkdirs();
        File unsigned = new File(ws.outDir, "unsigned.apk");
        File signed = new File(ws.outDir, "signed.apk");
        rebuildUnsigned(unsigned, log);
        sign(unsigned, signed, log);
        unsigned.delete();
        return signed;
    }

    // -------------------------------------------- penanda IAP di dalam smali (per berkas)

    private static final String[] BILLING_MARKERS = {
            "Lcom/android/billingclient/", "Lcom/android/vending/billing/", "BillingClient",
            "SkuDetails", "ProductDetails", "INAPP_PURCHASE_DATA", "launchBillingFlow",
            "queryPurchases", "acknowledgePurchase", "consumeAsync", "querySkuDetails"
    };

    /**
     * Telusuri semua .smali di bawah smaliRoot dan tandai yang menyinggung billing/IAP.
     * Mengembalikan jalur relatif (berkas DAN folder leluhurnya) yang mengandung tanda tersebut,
     * supaya daftar folder juga bisa menampilkan penanda. Heuristik teks sederhana; bisa lolos
     * pada kode yang diobfuskasi berat.
     */
    public Set<String> scanSmaliBillingFiles(File smaliRoot) {
        Set<String> hits = new TreeSet<>();
        walkBilling(smaliRoot, smaliRoot, hits);
        return hits;
    }

    private void walkBilling(File root, File dir, Set<String> hits) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) {
                walkBilling(root, f, hits);
                continue;
            }
            if (!f.getName().endsWith(".smali") || f.length() > 8 * 1024 * 1024) continue;
            String text;
            try {
                text = Workspace.readText(f);
            } catch (IOException e) {
                continue;
            }
            boolean hit = false;
            for (String m : BILLING_MARKERS) {
                if (text.contains(m)) {
                    hit = true;
                    break;
                }
            }
            if (!hit) continue;
            String rel = f.getAbsolutePath().substring(root.getAbsolutePath().length() + 1);
            hits.add(rel);
            int idx;
            while ((idx = rel.lastIndexOf('/')) > 0) {
                rel = rel.substring(0, idx);
                hits.add(rel);
            }
        }
    }

    // ------------------------------------------------- penanda IAP / pembayaran / iklan

    private static final String[][] SIGS = {
            {"Pembelian dalam aplikasi / langganan (Google Play Billing)",
                    "Lcom/android/billingclient/", "Lcom/android/vending/billing/"},
            {"Pembayaran (Google Pay / Wallet)", "Lcom/google/android/gms/wallet/"},
            {"Gateway pembayaran pihak ketiga", "Lcom/paypal/", "Lcom/stripe/", "Lcom/midtrans/",
                    "Lcom/xendit/", "Lcom/razorpay/", "Lcom/braintreepayments/"},
            {"SDK iklan", "Lcom/google/android/gms/ads/", "Lcom/applovin/", "Lcom/unity3d/ads/",
                    "Lcom/facebook/ads/", "Lcom/ironsource/", "Lcom/vungle/", "Lcom/chartboost/", "Lcom/inmobi/"},
    };

    /**
     * Pemeriksaan heuristik (izin manifest + nama kelas di DEX). Aplikasi yang diobfuskasi bisa lolos.
     * Baris yang diawali "⚠" adalah temuan.
     */
    public List<String> scanFlags(File apk) {
        boolean[] hit = new boolean[SIGS.length];
        List<String> out = new ArrayList<>();
        PackageInfo pi = ctx.getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(),
                PackageManager.GET_PERMISSIONS);
        if (pi != null && pi.requestedPermissions != null) {
            for (String p : pi.requestedPermissions) {
                if (p.equals("com.android.vending.BILLING")) hit[0] = true;
                else if (p.equals("com.google.android.gms.permission.AD_ID")) hit[3] = true;
                else if (p.equals("com.android.vending.CHECK_LICENSE"))
                    out.add("⚠ Terdeteksi: verifikasi lisensi Google Play (izin CHECK_LICENSE)");
                else if (p.equals("android.permission.SEND_SMS"))
                    out.add("⚠ Terdeteksi: izin kirim SMS (berpotensi SMS berbayar)");
            }
        }
        try (ZipFile z = new ZipFile(apk)) {
            Enumeration<? extends ZipEntry> en = z.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (!isDexName(e.getName())) continue;
                try (InputStream in = z.getInputStream(e)) {
                    scanStream(in, hit);
                }
            }
        } catch (IOException ignored) {
        }
        for (int i = 0; i < SIGS.length; i++) if (hit[i]) out.add(0, "⚠ Terdeteksi: " + SIGS[i][0]);
        if (out.isEmpty())
            out.add("Tidak ditemukan indikator pembelian/pembayaran/iklan (pemeriksaan heuristik).");
        return out;
    }

    private void scanStream(InputStream in, boolean[] hit) throws IOException {
        final int chunk = 65536, keepMax = 64;
        byte[] buf = new byte[chunk + keepMax];
        int keep = 0, n;
        while ((n = in.read(buf, keep, chunk)) > 0) {
            int len = keep + n;
            for (int i = 0; i < SIGS.length; i++) {
                if (hit[i]) continue;
                for (int k = 1; k < SIGS[i].length && !hit[i]; k++) {
                    if (indexOf(buf, len, SIGS[i][k].getBytes(Charset.forName("UTF-8"))) >= 0) hit[i] = true;
                }
            }
            keep = Math.min(keepMax, len);
            System.arraycopy(buf, len - keep, buf, 0, keep);
        }
    }

    private static int indexOf(byte[] h, int len, byte[] p) {
        outer:
        for (int i = 0; i <= len - p.length; i++) {
            if (h[i] != p[0]) continue;
            for (int j = 1; j < p.length; j++) if (h[i + j] != p[j]) continue outer;
            return i;
        }
        return -1;
    }

    // ----------------------------------------------------------------- info

    public List<String> info(File apk, List<EntryInfo> entries) {
        List<String> l = new ArrayList<>();
        PackageManager pm = ctx.getPackageManager();
        int flags = PackageManager.GET_PERMISSIONS | PackageManager.GET_ACTIVITIES
                | PackageManager.GET_SERVICES | PackageManager.GET_RECEIVERS | PackageManager.GET_PROVIDERS;
        PackageInfo pi = pm.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
        l.add("Berkas: " + Workspace.human(apk.length()));
        if (pi == null) {
            l.add("Manifest tidak dapat dibaca oleh sistem (APK rusak/bukan APK).");
        } else {
            l.add("Paket: " + pi.packageName);
            l.add("Versi: " + pi.versionName + " (" + pi.versionCode + ")");
            if (pi.applicationInfo != null) {
                l.add("targetSdk: " + pi.applicationInfo.targetSdkVersion
                        + (Build.VERSION.SDK_INT >= 24 ? "   minSdk: " + pi.applicationInfo.minSdkVersion : ""));
            }
            if (pi.requestedPermissions != null) {
                l.add("Izin (" + pi.requestedPermissions.length + "):");
                for (String p : pi.requestedPermissions) l.add("  " + p);
            }
            if (pi.activities != null) {
                l.add("Activity (" + pi.activities.length + "):");
                for (ActivityInfo a : pi.activities) l.add("  " + a.name + (a.exported ? "  [exported]" : ""));
            }
            if (pi.services != null) {
                l.add("Service (" + pi.services.length + "):");
                for (ServiceInfo s : pi.services) l.add("  " + s.name + (s.exported ? "  [exported]" : ""));
            }
            if (pi.receivers != null) l.add("Receiver: " + pi.receivers.length);
            if (pi.providers != null) l.add("Provider: " + pi.providers.length);
        }
        int dex = 0;
        long dexBytes = 0;
        List<String> abis = new ArrayList<>();
        for (EntryInfo e : entries) {
            if (isDexName(e.name)) {
                dex++;
                dexBytes += e.size;
            }
            if (e.name.startsWith("lib/")) {
                String[] p = e.name.split("/");
                if (p.length > 2 && !abis.contains(p[1])) abis.add(p[1]);
            }
        }
        l.add("DEX: " + dex + " berkas, " + Workspace.human(dexBytes));
        l.add("ABI native: " + (abis.isEmpty() ? "-" : abis.toString()));
        l.add("Jumlah entri: " + entries.size());
        return l;
    }
}
