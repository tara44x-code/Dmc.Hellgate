package org.dmcrecomp.port;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.ApplicationExitInfo;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Build;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Dmc.Hellgate crash report: when the app closed because of an error last time, the next
 * start shows what happened (Java stack trace, or Android's exit reason for native crashes,
 * freezes and low-memory kills) with a Copy button, so it can be sent without a PC or adb.
 */
public final class CrashReport {

    private static final String FILE = "hellgate_last_crash.txt";
    private static final String PREFS = "hellgate_crash";
    private static final String KEY_LAST_EXIT_TS = "last_exit_ts";
    /** Set (in the launcher prefs) right before the app ends itself on purpose. */
    public static final String KEY_INTENTIONAL_EXIT = "intentional_exit_ms";

    private CrashReport() { }

    /** Saves the stack trace of any uncaught Java exception, then lets Android handle it. */
    public static void install(final Context ctx) {
        final Context app = ctx.getApplicationContext();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, ex) -> {
            try {
                StringWriter sw = new StringWriter();
                PrintWriter pw = new PrintWriter(sw);
                pw.println("Thread: " + thread.getName());
                ex.printStackTrace(pw);
                pw.flush();
                File f = new File(app.getFilesDir(), FILE);
                try (FileOutputStream out = new FileOutputStream(f)) {
                    out.write((header(app) + sw).getBytes(StandardCharsets.UTF_8));
                }
            } catch (Throwable ignored) {
                /* never fail inside the crash handler */
            }
            if (previous != null) previous.uncaughtException(thread, ex);
        });
    }

    private static String header(Context ctx) {
        String ver = "?";
        try {
            ver = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Exception ignored) { }
        String soc = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) ? Build.SOC_MODEL : Build.HARDWARE;
        return "Dmc.Hellgate " + ver + " | page " + android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE)
                + " | " + Build.MANUFACTURER + " " + Build.MODEL
                + " | Android " + Build.VERSION.RELEASE + " | " + soc + "\n"
                + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()) + "\n\n";
    }

    /** Shows the report of the last abnormal exit, once. Call from onCreate after setContentView. */
    public static void showIfAny(final Activity act) {
        StringBuilder report = new StringBuilder();

        File f = new File(act.getFilesDir(), FILE);
        if (f.isFile()) {
            report.append(readText(f, 120));
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }

        String exit = lastAbnormalExit(act);
        if (exit != null) {
            if (report.length() > 0) report.append("\n\n");
            report.append(exit);
        }
        if (report.length() == 0) return;

        final String text = report.toString();
        TextView tv = new TextView(act);
        tv.setText(text);
        tv.setTextIsSelectable(true);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(10);
        int pad = (int) (16 * act.getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad, pad, pad);
        ScrollView sv = new ScrollView(act);
        sv.addView(tv);

        new AlertDialog.Builder(act, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("التطبيق تسكّر المرة الماضية بسبب خطأ")
                .setView(sv)
                .setPositiveButton("نسخ التقرير", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("Dmc.Hellgate crash", text));
                        Toast.makeText(act, "انسخ، دزّه بالمحادثة", Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("إغلاق", null)
                .show();
    }

    /** Android's record of why the previous process ended, if it was not a normal exit. */
    private static String lastAbnormalExit(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return null;
            List<ApplicationExitInfo> list = am.getHistoricalProcessExitReasons(null, 0, 1);
            if (list == null || list.isEmpty()) return null;
            ApplicationExitInfo e = list.get(0);

            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            long seen = sp.getLong(KEY_LAST_EXIT_TS, 0L);
            if (e.getTimestamp() <= seen) return null;
            sp.edit().putLong(KEY_LAST_EXIT_TS, e.getTimestamp()).apply();

            long intentional = ctx.getSharedPreferences("dmc_recomp_launcher", Context.MODE_PRIVATE)
                    .getLong(KEY_INTENTIONAL_EXIT, 0L);
            if (intentional > 0 && Math.abs(e.getTimestamp() - intentional) < 15000L) return null;
            int r = e.getReason();
            String name;
            switch (r) {
                case ApplicationExitInfo.REASON_CRASH:        name = "CRASH (Java)"; break;
                case ApplicationExitInfo.REASON_CRASH_NATIVE: name = "CRASH_NATIVE (engine / C code)"; break;
                case ApplicationExitInfo.REASON_ANR:          name = "ANR (not responding)"; break;
                case ApplicationExitInfo.REASON_LOW_MEMORY:   name = "LOW_MEMORY (killed by Android)"; break;
                case ApplicationExitInfo.REASON_SIGNALED:     name = "SIGNALED"; break;
                case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: name = "INITIALIZATION_FAILURE"; break;
                default: return null;   /* normal exit, user swipe, update, ... */
            }
            StringBuilder sb = new StringBuilder();
            sb.append("Android exit reason: ").append(name).append('\n');
            sb.append("Page size: ").append(android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE))
              .append(" | ").append(Build.MODEL).append(" | Android ").append(Build.VERSION.RELEASE).append('\n');
            sb.append("Status: ").append(e.getStatus())
              .append(" | PSS ").append(e.getPss() / 1024).append(" MB")
              .append(" | RSS ").append(e.getRss() / 1024).append(" MB").append('\n');
            sb.append("Time: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(new Date(e.getTimestamp()))).append('\n');
            if (e.getDescription() != null) sb.append("Description: ").append(e.getDescription()).append('\n');
            String info = ctx.getSharedPreferences("dmc_recomp_launcher", Context.MODE_PRIVATE)
                    .getString("last_session_info", null);
            if (info != null) sb.append("Session: ").append(info).append('\n');
            if (r == ApplicationExitInfo.REASON_ANR) {
                try (InputStream in = e.getTraceInputStream()) {
                    if (in != null) sb.append('\n').append(readStream(in, 80));
                }
            } else if (r == ApplicationExitInfo.REASON_CRASH_NATIVE
                    && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                /* Android 12+: the tombstone (protobuf). Its text fields (signal, fault
                 * address, library and function names of the backtrace) are enough. */
                try (InputStream in = e.getTraceInputStream()) {
                    if (in != null) {
                        byte[] raw = readAll(in);
                        sb.append("\n--- crash ---\n").append(TombstoneDecoder.decode(raw, 60));
                        sb.append("\n--- other text ---\n")
                          .append(tombstoneStrings(new java.io.ByteArrayInputStream(raw), 40));
                    }
                }
            }
            String eng = engineLogTail(ctx);
            if (!eng.isEmpty()) sb.append("\n--- engine log ---\n").append(eng);
            String log = ownLogTail(120);
            if (!log.isEmpty()) sb.append("\n--- app log (last lines) ---\n").append(log);
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0 && bos.size() < 8 * 1024 * 1024) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    /** Printable text runs from a protobuf tombstone, in order, without repeats. */
    private static String tombstoneStrings(InputStream in, int maxLines) throws java.io.IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0 && bos.size() < 4 * 1024 * 1024) bos.write(buf, 0, n);
        byte[] b = bos.toByteArray();
        StringBuilder out = new StringBuilder();
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        int lines = 0, start = -1;
        for (int i = 0; i <= b.length && lines < maxLines; i++) {
            boolean printable = i < b.length && b[i] >= 0x20 && b[i] < 0x7F;
            if (printable) {
                if (start < 0) start = i;
            } else if (start >= 0) {
                if (i - start >= 5) {
                    String str = new String(b, start, i - start, StandardCharsets.US_ASCII);
                    if (seen.add(str)) {
                        out.append(str).append('\n');
                        lines++;
                    }
                }
                start = -1;
            }
        }
        return out.toString();
    }

    /** Important lines (errors, HLE/DISPATCH) plus the last lines of the captured engine log. */
    private static String engineLogTail(Context ctx) {
        File f = new File(ctx.getFilesDir(), "hellgate_engine.log");
        if (!f.isFile()) return "";
        java.util.ArrayDeque<String> tail = new java.util.ArrayDeque<>();
        java.util.ArrayList<String> important = new java.util.ArrayList<>();
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.contains("HLE_UNBOUND") || line.contains("DISPATCH") || line.startsWith("E/")
                        || line.startsWith("F/") || line.contains("Critical") || line.contains("Fatal")) {
                    if (important.size() < 30) important.add(line);
                }
                tail.addLast(line);
                if (tail.size() > 40) tail.removeFirst();
            }
        } catch (Exception e) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        if (!important.isEmpty()) {
            sb.append("[errors]\n");
            for (String l : important) sb.append(l).append('\n');
            sb.append("[last lines]\n");
        }
        for (String l : tail) sb.append(l).append('\n');
        return sb.toString();
    }

    /** Last lines of this app's own log (Android lets an app read its own lines). */
    private static String ownLogTail(int lines) {
        try {
            Process p = new ProcessBuilder("logcat", "-d", "-v", "time", "-t", String.valueOf(lines * 4))
                    .redirectErrorStream(true).start();
            java.util.ArrayDeque<String> tail = new java.util.ArrayDeque<>();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.contains("chatty") || line.contains("HellgateVideo")) continue;
                    tail.addLast(line);
                    if (tail.size() > lines) tail.removeFirst();
                }
            }
            p.destroy();
            StringBuilder sb = new StringBuilder();
            for (String l : tail) sb.append(l).append('\n');
            return sb.toString();
        } catch (Exception ex) {
            return "";
        }
    }

    private static String readText(File f, int maxLines) {
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            return readLines(br, maxLines);
        } catch (Exception e) {
            return "";
        }
    }

    private static String readStream(InputStream in, int maxLines) {
        try {
            return readLines(new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)), maxLines);
        } catch (Exception e) {
            return "";
        }
    }

    private static String readLines(BufferedReader br, int maxLines) throws java.io.IOException {
        StringBuilder sb = new StringBuilder();
        String line;
        int n = 0;
        while ((line = br.readLine()) != null && n < maxLines) {
            sb.append(line).append('\n');
            n++;
        }
        return sb.toString();
    }
}
