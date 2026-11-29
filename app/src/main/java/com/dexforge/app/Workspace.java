package com.dexforge.app;

import android.content.Context;

import java.io.*;
import java.util.*;

/** Struktur folder kerja + utilitas berkas. */
public class Workspace {
    public final File root, base, smaliRoot, replaceDir, deletedList, outDir;

    public Workspace(Context c) {
        root = new File(c.getFilesDir(), "work");
        base = new File(root, "base.apk");
        smaliRoot = new File(root, "smali");
        replaceDir = new File(root, "replace");
        deletedList = new File(root, "deleted.txt");
        outDir = new File(c.getCacheDir(), "out");
        root.mkdirs();
        replaceDir.mkdirs();
        smaliRoot.mkdirs();
        outDir.mkdirs();
    }

    public void reset() {
        deleteRec(root);
        deleteRec(outDir);
        root.mkdirs();
        replaceDir.mkdirs();
        smaliRoot.mkdirs();
        outDir.mkdirs();
    }

    // ---- penggantian & penghapusan entri APK ----

    public File replacementFile(String entry) {
        return new File(replaceDir, entry);
    }

    /** nama entri -> berkas pengganti */
    public Map<String, File> replacements() {
        Map<String, File> m = new TreeMap<>();
        collect(replaceDir, "", m);
        return m;
    }

    private void collect(File dir, String prefix, Map<String, File> m) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) collect(f, prefix + f.getName() + "/", m);
            else m.put(prefix + f.getName(), f);
        }
    }

    public Set<String> readDeleted() {
        Set<String> s = new TreeSet<>();
        if (!deletedList.exists()) return s;
        try (BufferedReader r = new BufferedReader(new FileReader(deletedList))) {
            String l;
            while ((l = r.readLine()) != null) if (!l.isEmpty()) s.add(l);
        } catch (IOException ignored) {
        }
        return s;
    }

    public void writeDeleted(Set<String> s) {
        try (PrintWriter w = new PrintWriter(new FileWriter(deletedList))) {
            for (String x : s) w.println(x);
        } catch (IOException ignored) {
        }
    }

    // ---- util ----

    public static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) deleteRec(c);
        f.delete();
    }

    public static void copy(InputStream in, File dst) throws IOException {
        File p = dst.getParentFile();
        if (p != null) p.mkdirs();
        try (InputStream i = in; OutputStream o = new BufferedOutputStream(new FileOutputStream(dst))) {
            byte[] b = new byte[65536];
            int n;
            while ((n = i.read(b)) > 0) o.write(b, 0, n);
        }
    }

    public static void copy(File src, OutputStream out) throws IOException {
        try (InputStream i = new FileInputStream(src); OutputStream o = out) {
            byte[] b = new byte[65536];
            int n;
            while ((n = i.read(b)) > 0) o.write(b, 0, n);
        }
    }

    public static String readText(File f) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (InputStream i = new FileInputStream(f)) {
            byte[] b = new byte[65536];
            int n;
            while ((n = i.read(b)) > 0) bo.write(b, 0, n);
        }
        return new String(bo.toByteArray(), "UTF-8");
    }

    public static void writeText(File f, String s) throws IOException {
        try (OutputStream o = new FileOutputStream(f)) {
            o.write(s.getBytes("UTF-8"));
        }
    }

    /** true bila berkas tampak biner (ada byte NUL di 4 KB pertama). */
    public static boolean looksBinary(File f) {
        try (InputStream i = new FileInputStream(f)) {
            byte[] b = new byte[4096];
            int n = i.read(b);
            for (int k = 0; k < n; k++) if (b[k] == 0) return true;
        } catch (IOException e) {
            return true;
        }
        return false;
    }

    public static String human(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format(Locale.US, "%.1f KB", n / 1024.0);
        return String.format(Locale.US, "%.1f MB", n / 1048576.0);
    }
}
