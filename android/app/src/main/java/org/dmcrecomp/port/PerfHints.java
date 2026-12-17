package org.dmcrecomp.port;

import android.content.Context;
import android.os.Build;
import android.os.PerformanceHintManager;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Android Dynamic Performance Framework (ADPF) for the game threads.
 *
 * The engine's busiest threads (game thread, render thread, DXVK submission) are picked by CPU
 * time from /proc/self/task, put in one PerformanceHintManager session with the target frame
 * time, and every poll the measured frame time is reported. The CPU governor then raises clocks
 * before a frame runs late instead of after, which is what removes most short FPS dips.
 */
final class PerfHints {

    private static final String TAG = "HellgatePerf";
    private static final int MAX_THREADS = 6;

    private final PerformanceHintManager phm;
    private PerformanceHintManager.Session session;
    private long targetNs = 16_666_666L;
    private long lastPickMs = 0L;
    private final Map<Integer, Long> lastCpu = new HashMap<>();
    private String chosen = "";

    PerfHints(Context ctx) {
        PerformanceHintManager m = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                m = (PerformanceHintManager) ctx.getSystemService(Context.PERFORMANCE_HINT_SERVICE);
            } catch (Throwable t) {
                m = null;
            }
        }
        phm = m;
    }

    boolean available() {
        return phm != null && phm.getPreferredUpdateRateNanos() > 0;
    }

    String describe() {
        return session == null ? "ADPF: off" : ("ADPF: " + chosen);
    }

    void setTargetFps(int fps) {
        targetNs = fps > 0 ? 1_000_000_000L / fps : 8_333_333L;   /* uncapped: aim for 120 */
        if (session != null) {
            try { session.updateTargetWorkDuration(targetNs); } catch (Throwable ignored) { }
        }
    }

    /** Call every ~500 ms while playing, with the measured average frame time. */
    void tick(long frameNs) {
        if (phm == null) return;
        long now = SystemClock.uptimeMillis();
        if (session == null || now - lastPickMs > 30_000L) {
            lastPickMs = now;
            repick();
        }
        if (session != null && frameNs > 0) {
            try { session.reportActualWorkDuration(frameNs); } catch (Throwable t) { close(); }
        }
    }

    void close() {
        if (session != null) {
            try { session.close(); } catch (Throwable ignored) { }
            session = null;
        }
        lastCpu.clear();
        chosen = "";
    }

    /** Busiest threads of this process since the last pick (utime + stime). */
    private void repick() {
        File[] tasks = new File("/proc/self/task").listFiles();
        if (tasks == null) return;
        List<long[]> busy = new ArrayList<>();
        Map<Integer, String> names = new HashMap<>();
        Map<Integer, Long> nowCpu = new HashMap<>();
        for (File t : tasks) {
            int tid;
            try { tid = Integer.parseInt(t.getName()); } catch (NumberFormatException e) { continue; }
            long cpu = readCpu(new File(t, "stat"));
            if (cpu < 0) continue;
            nowCpu.put(tid, cpu);
            Long prev = lastCpu.get(tid);
            long delta = (prev == null) ? 0 : cpu - prev;
            String name = readLine(new File(t, "comm"));
            names.put(tid, name);
            /* skip Android's own UI/system threads */
            if (name.startsWith("RenderThread") || name.startsWith("hwui") || name.startsWith("binder")
                    || name.startsWith("Jit") || name.startsWith("HeapTask") || name.startsWith("Finalizer")
                    || name.startsWith("Signal") || name.startsWith("HellgateScan")) continue;
            busy.add(new long[] { tid, delta });
        }
        boolean firstSample = lastCpu.isEmpty();
        lastCpu.clear();
        lastCpu.putAll(nowCpu);
        if (firstSample) return;              /* need two samples for a delta */
        busy.sort((a, b) -> Long.compare(b[1], a[1]));
        List<Integer> pick = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (long[] b : busy) {
            if (pick.size() >= MAX_THREADS || b[1] <= 0) break;
            pick.add((int) b[0]);
            if (sb.length() > 0) sb.append(", ");
            sb.append(names.get((int) b[0]));
        }
        if (pick.isEmpty()) return;
        int[] tids = new int[pick.size()];
        for (int i = 0; i < tids.length; i++) tids[i] = pick.get(i);
        if (session != null) {
            try { session.close(); } catch (Throwable ignored) { }
            session = null;
        }
        try {
            session = phm.createHintSession(tids, targetNs);
            chosen = sb.toString();
            Log.i(TAG, "hint session on " + chosen + " target " + targetNs + " ns");
        } catch (Throwable t) {
            session = null;
            Log.w(TAG, "hint session failed: " + t);
        }
    }

    private static long readCpu(File stat) {
        String s = readLine(stat);
        int close = s.lastIndexOf(')');
        if (close < 0) return -1;
        String[] f = s.substring(close + 2).split(" ");
        /* after ") " : state(0) ppid(1) ... utime(11) stime(12) */
        if (f.length < 13) return -1;
        try {
            return Long.parseLong(f[11]) + Long.parseLong(f[12]);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String readLine(File f) {
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            String l = br.readLine();
            return l == null ? "" : l.trim();
        } catch (Exception e) {
            return "";
        }
    }
}
