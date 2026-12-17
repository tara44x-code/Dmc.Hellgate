package org.dmcrecomp.port;

import android.content.Context;
import android.net.Uri;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Backup and restore of the game's writable data (saves, configs) kept in
 * filesDir/UserData by the engine. Runs on a background thread; never while the game runs.
 */
public final class SaveBackup {

    private static final String DIR = "UserData";
    private static final String MARK = "dmc-hellgate-backup.txt";

    private SaveBackup() { }

    public static File userDataDir(Context ctx) {
        return new File(ctx.getFilesDir(), DIR);
    }

    /** Zips UserData into the document at {@code out}. Returns the number of files written. */
    public static int backup(Context ctx, Uri out) throws IOException {
        File root = userDataDir(ctx);
        if (!root.isDirectory()) return 0;
        int[] count = { 0 };
        try (OutputStream os = ctx.getContentResolver().openOutputStream(out, "wt")) {
            if (os == null) throw new IOException("cannot open the destination file");
            try (ZipOutputStream zos = new ZipOutputStream(os)) {
                zos.putNextEntry(new ZipEntry(MARK));
                zos.write("Dmc.Hellgate save backup (UserData)\n".getBytes("UTF-8"));
                zos.closeEntry();
                addDir(zos, root, "", count);
            }
        }
        return count[0];
    }

    private static void addDir(ZipOutputStream zos, File dir, String prefix, int[] count) throws IOException {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        byte[] buf = new byte[65536];
        for (File f : kids) {
            String name = prefix + f.getName();
            if (f.isDirectory()) {
                addDir(zos, f, name + "/", count);
            } else if (f.isFile()) {
                zos.putNextEntry(new ZipEntry(DIR + "/" + name));
                try (InputStream in = new FileInputStream(f)) {
                    int n;
                    while ((n = in.read(buf)) > 0) zos.write(buf, 0, n);
                }
                zos.closeEntry();
                count[0]++;
            }
        }
    }

    /**
     * Restores a backup made by {@link #backup}. Extracts to a temporary folder first; only
     * when that succeeds the current UserData becomes UserData.bak and the new one takes its
     * place. Entries that try to leave the folder are rejected.
     */
    public static int restore(Context ctx, Uri in) throws IOException {
        File files = ctx.getFilesDir();
        File tmp = new File(files, DIR + ".restore");
        deleteTree(tmp);
        if (!tmp.mkdirs()) throw new IOException("cannot create a temporary folder");
        int count = 0;
        boolean marked = false;
        String tmpCanon = tmp.getCanonicalPath() + File.separator;
        try (InputStream is = ctx.getContentResolver().openInputStream(in)) {
            if (is == null) throw new IOException("cannot open the backup file");
            try (ZipInputStream zis = new ZipInputStream(is)) {
                ZipEntry e;
                byte[] buf = new byte[65536];
                while ((e = zis.getNextEntry()) != null) {
                    String name = e.getName();
                    if (MARK.equals(name)) { marked = true; continue; }
                    if (e.isDirectory() || !name.startsWith(DIR + "/")) continue;
                    File dst = new File(tmp, name.substring(DIR.length() + 1));
                    if (!dst.getCanonicalPath().startsWith(tmpCanon)) {
                        throw new IOException("unsafe path in backup: " + name);
                    }
                    File parent = dst.getParentFile();
                    if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                        throw new IOException("cannot create " + parent);
                    }
                    try (OutputStream os = new FileOutputStream(dst)) {
                        int n;
                        while ((n = zis.read(buf)) > 0) os.write(buf, 0, n);
                    }
                    count++;
                }
            }
        }
        if (!marked || count == 0) {
            deleteTree(tmp);
            throw new IOException("this is not a Dmc.Hellgate save backup");
        }
        File cur = new File(files, DIR);
        File bak = new File(files, DIR + ".bak");
        deleteTree(bak);
        if (cur.exists() && !cur.renameTo(bak)) throw new IOException("cannot move the current saves aside");
        if (!tmp.renameTo(cur)) {
            bak.renameTo(cur);   /* put the old saves back */
            throw new IOException("cannot put the restored saves in place");
        }
        return count;
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
