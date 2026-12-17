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
        return "Dmc.Hellgate " + ver + " | " + Build.MANUFACTURER + " " + Build.MODEL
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
        tv.setTextSize(11);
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
            sb.append("Status: ").append(e.getStatus())
              .append(" | PSS ").append(e.getPss() / 1024).append(" MB")
              .append(" | RSS ").append(e.getRss() / 1024).append(" MB").append('\n');
            sb.append("Time: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(new Date(e.getTimestamp()))).append('\n');
            if (e.getDescription() != null) sb.append("Description: ").append(e.getDescription()).append('\n');
            if (r == ApplicationExitInfo.REASON_ANR) {
                try (InputStream in = e.getTraceInputStream()) {
                    if (in != null) sb.append('\n').append(readStream(in, 80));
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            return null;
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
