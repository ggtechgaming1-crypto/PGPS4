package com.ggtech.pgps4;

import java.io.*;
import java.nio.charset.StandardCharsets;

// Read only a few fields of AOSP debuggerd/proto/tombstone.proto.
// Do not export the original trace, memory dumps, user paths or command line.
final class CaptainTrace {
    private final byte[] data;
    private int pos;
    private final int end;

    private CaptainTrace(byte[] bytes, int start, int limit) {
        data = bytes; pos = start; end = limit;
    }

    private long number() throws IOException {
        long value = 0;
        for (int shift = 0; shift <= 63 && pos < end; shift += 7) {
            int octet = data[pos++] & 255;
            if (shift == 63 && octet > 1) throw new IOException();
            value |= ((long)(octet & 127)) << shift;
            if (octet < 128) return value;
        }
        throw new IOException();
    }

    // Each visit receives a bounded slice, never a copy of a nested dump.
    private interface Part { void read(int key, long value, CaptainTrace sub) throws IOException; }
    private void visit(Part part) throws IOException {
        int offset = pos;
        try {
            int count = 0;
            while (pos < end) {
                long tag = number();
                if (tag < 8 || tag > 0xffffffffL || ++count > 100000) throw new IOException();
                int field = (int)(tag >>> 3);
                int wire = (int)(tag & 7);
                if (wire == 0) { part.read(field, number(), null); continue; }
                long size;
                if (wire == 2) size = number();
                else if (wire == 1) size = 8;
                else if (wire == 5) size = 4;
                else throw new IOException();
                if (size < 0 || size > end - pos) throw new IOException();
                int next = pos + (int)size;
                if (wire == 2) part.read(field, 0, new CaptainTrace(data, pos, next));
                pos = next;
            }
        } finally { pos = offset; }
    }

    private String label() {
        if (end - pos > 512) return "?";
        String s = new String(data, pos, end-pos, StandardCharsets.UTF_8);
        return s.substring(s.lastIndexOf('/')+1).replaceAll("[^a-zA-Z0-9._:+-]", "_");
    }

    private static String frame(CaptainTrace f) throws IOException {
        long[] pc = {0};
        String[] name = {"?"};
        f.visit((k,n,b) -> {
            if (k == 1) pc[0] = n;
            if (k == 6 && b != null) name[0] = b.label();
        });
        return name[0] + "+0x" + Long.toHexString(pc[0]);
    }

    static String summary(InputStream in) throws IOException {
        if (in == null) return "No native trace";
        byte[] data = new byte[4 * 1024 * 1024];
        int size = 0;
        while (size < data.length) {
            int n = in.read(data, size, data.length-size);
            if (n <= 0) break;
            size += n;
        }
        if (size == 0 || (size == data.length && in.read() >= 0)) return "Trace empty or over 4 MiB";
        CaptainTrace root = new CaptainTrace(data, 0, size);
        long[] tid = {-1}, sig = {-1};
        root.visit((k,n,b) -> {
            if (k == 6) tid[0] = n;
            if (k == 10 && b != null) b.visit((i,v,c) -> { if (i == 1) sig[0] = v; });
        });
        if (tid[0] <= 0) return "No fault thread";
        StringBuilder out = new StringBuilder("signal=" + sig[0]);
        root.visit((k,n,b) -> {
            if (k != 16 || b == null) return;
            long[] key = {-1};
            CaptainTrace[] thread = {null};
            b.visit((i,v,c) -> {
                if (i == 1) key[0] = v;
                if (i == 2) thread[0] = c;
            });
            if (key[0] != tid[0] || thread[0] == null || out.length() > 64) return;
            int[] frames = {0};
            thread[0].visit((i,v,c) -> {
                if (c == null) return;
                if (i == 2 && out.length() < 4096) out.append(" thread=").append(c.label());
                if (i == 4 && frames[0]++ < 6) out.append("\n").append(frame(c));
            });
        });
        return out.toString();
    }
}
