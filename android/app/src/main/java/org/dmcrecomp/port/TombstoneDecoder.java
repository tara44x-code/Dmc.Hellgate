package org.dmcrecomp.port;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Minimal reader for Android's protobuf tombstone (system/core/debuggerd/proto/tombstone.proto).
 * Prints the signal, fault address, the crashing thread's registers and its backtrace frames
 * (relative PC, library, function), which is what is needed to locate an engine crash.
 *
 *   Tombstone: tid=6, signal_info=10, abort_message=14, threads=16 (map<uint32, Thread>)
 *   Signal:    number=1, name=2, code=3, code_name=4, has_fault_address=8, fault_address=9
 *   Thread:    id=1, name=2, registers=3, current_backtrace=4
 *   Register:  name=1, u64=2
 *   Frame:     rel_pc=1, pc=2, sp=3, function_name=4, function_offset=5, file_name=6, build_id=8
 */
final class TombstoneDecoder {

    private TombstoneDecoder() { }

    /* ---- tiny protobuf reader ---- */
    private static final class Field {
        int num, type;
        long varint;
        int off, len;   /* for length-delimited */
    }

    private static List<Field> fields(byte[] b, int off, int len) {
        List<Field> out = new ArrayList<>();
        int p = off, end = Math.min(b.length, off + len);
        try {
            while (p < end) {
                long key = 0; int shift = 0;
                while (true) { int x = b[p++] & 0xFF; key |= (long) (x & 0x7F) << shift; if (x < 0x80) break; shift += 7; }
                Field f = new Field();
                f.num = (int) (key >>> 3);
                f.type = (int) (key & 7);
                if (f.type == 0) {
                    long v = 0; shift = 0;
                    while (true) { int x = b[p++] & 0xFF; v |= (long) (x & 0x7F) << shift; if (x < 0x80) break; shift += 7; }
                    f.varint = v;
                } else if (f.type == 2) {
                    long l = 0; shift = 0;
                    while (true) { int x = b[p++] & 0xFF; l |= (long) (x & 0x7F) << shift; if (x < 0x80) break; shift += 7; }
                    f.off = p; f.len = (int) l; p += (int) l;
                } else if (f.type == 1) {
                    long v = 0;
                    for (int i = 0; i < 8; i++) v |= (long) (b[p + i] & 0xFF) << (8 * i);
                    f.varint = v; p += 8;
                } else if (f.type == 5) {
                    long v = 0;
                    for (int i = 0; i < 4; i++) v |= (long) (b[p + i] & 0xFF) << (8 * i);
                    f.varint = v; p += 4;
                } else {
                    break;
                }
                if (p > end) break;
                out.add(f);
            }
        } catch (ArrayIndexOutOfBoundsException ignored) { }
        return out;
    }

    private static String str(byte[] b, Field f) {
        return new String(b, f.off, Math.max(0, Math.min(f.len, b.length - f.off)), StandardCharsets.UTF_8);
    }

    private static String base(String path) {
        int i = path.lastIndexOf('/');
        return i >= 0 ? path.substring(i + 1) : path;
    }

    static String decode(byte[] b, int maxFrames) {
        StringBuilder sb = new StringBuilder();
        long tid = -1;
        List<Field> top = fields(b, 0, b.length);
        for (Field f : top) {
            if (f.num == 6 && f.type == 0) tid = f.varint;
            if (f.num == 10 && f.type == 2) {
                String name = "", code = "";
                long fault = -1;
                for (Field s : fields(b, f.off, f.len)) {
                    if (s.num == 2 && s.type == 2) name = str(b, s);
                    if (s.num == 4 && s.type == 2) code = str(b, s);
                    if (s.num == 9 && s.type == 0) fault = s.varint;
                }
                sb.append("signal: ").append(name).append(' ').append(code);
                if (fault != -1) sb.append(String.format(Locale.US, "  fault addr 0x%x", fault));
                sb.append('\n');
            }
            if (f.num == 14 && f.type == 2 && f.len > 0) sb.append("abort: ").append(str(b, f)).append('\n');
        }
        sb.append("crashing tid: ").append(tid).append('\n');

        for (Field f : top) {
            if (f.num != 16 || f.type != 2) continue;
            long key = -1;
            Field thread = null;
            for (Field e : fields(b, f.off, f.len)) {
                if (e.num == 1 && e.type == 0) key = e.varint;
                if (e.num == 2 && e.type == 2) thread = e;
            }
            if (key != tid || thread == null) continue;
            String tname = "?";
            StringBuilder regs = new StringBuilder();
            List<String> frames = new ArrayList<>();
            for (Field t : fields(b, thread.off, thread.len)) {
                if (t.num == 2 && t.type == 2) tname = str(b, t);
                if (t.num == 3 && t.type == 2) {
                    String rn = ""; long rv = 0;
                    for (Field r : fields(b, t.off, t.len)) {
                        if (r.num == 1 && r.type == 2) rn = str(b, r);
                        if (r.num == 2) rv = r.varint;
                    }
                    if (rn.equals("pc") || rn.equals("lr") || rn.equals("sp") || rn.equals("x29")) {
                        regs.append(String.format(Locale.US, "%s=0x%x ", rn, rv));
                    }
                }
                if (t.num == 4 && t.type == 2 && frames.size() < maxFrames) {
                    long rel = 0, sp = 0, foff = 0;
                    String fn = "", file = "";
                    for (Field fr : fields(b, t.off, t.len)) {
                        if (fr.num == 1) rel = fr.varint;
                        if (fr.num == 3) sp = fr.varint;
                        if (fr.num == 4 && fr.type == 2) fn = str(b, fr);
                        if (fr.num == 5) foff = fr.varint;
                        if (fr.num == 6 && fr.type == 2) file = base(str(b, fr));
                    }
                    frames.add(String.format(Locale.US, "#%02d rel 0x%x sp 0x%x %s %s%s", frames.size(), rel, sp, file,
                            fn, fn.isEmpty() ? "" : "+" + foff));
                }
            }
            sb.append("thread: ").append(tname).append('\n').append(regs).append('\n');
            for (String s : frames) sb.append(s).append('\n');
        }
        return sb.toString();
    }
}
