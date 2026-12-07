package dev.local.sharebridge.core;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Minimal protobuf (proto2 wire format) writer and reader. Enough for the Quick Share messages. */
public final class Pb {
    private Pb() {}

    public static final class W {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        private void rawVarint(long v) {
            while ((v & ~0x7FL) != 0) {
                out.write((int) ((v & 0x7F) | 0x80));
                v >>>= 7;
            }
            out.write((int) v);
        }

        private void tag(int field, int wireType) { rawVarint(((long) field << 3) | wireType); }

        public W varint(int field, long v) { tag(field, 0); rawVarint(v); return this; }

        public W bool(int field, boolean v) { return varint(field, v ? 1 : 0); }

        public W bytes(int field, byte[] v) {
            tag(field, 2);
            rawVarint(v.length);
            out.write(v, 0, v.length);
            return this;
        }

        public W string(int field, String v) { return bytes(field, v.getBytes(StandardCharsets.UTF_8)); }

        public W msg(int field, W m) { return bytes(field, m.toByteArray()); }

        public byte[] toByteArray() { return out.toByteArray(); }
    }

    public static final class R {
        private final Map<Integer, List<Object>> fields = new HashMap<>();

        public R(byte[] data) {
            int[] pos = {0};
            while (pos[0] < data.length) {
                long key = readVarint(data, pos);
                int field = (int) (key >>> 3);
                int wt = (int) (key & 7);
                Object val;
                switch (wt) {
                    case 0:
                        val = readVarint(data, pos);
                        break;
                    case 1: {
                        long v = 0;
                        for (int i = 0; i < 8; i++) v |= (data[pos[0] + i] & 0xFFL) << (8 * i);
                        pos[0] += 8;
                        val = v;
                        break;
                    }
                    case 2: {
                        int len = (int) readVarint(data, pos);
                        if (len < 0 || pos[0] + len > data.length) throw new IllegalArgumentException("bad length");
                        byte[] b = new byte[len];
                        System.arraycopy(data, pos[0], b, 0, len);
                        pos[0] += len;
                        val = b;
                        break;
                    }
                    case 5: {
                        long v = 0;
                        for (int i = 0; i < 4; i++) v |= (data[pos[0] + i] & 0xFFL) << (8 * i);
                        pos[0] += 4;
                        val = v;
                        break;
                    }
                    default:
                        throw new IllegalArgumentException("unsupported wire type " + wt);
                }
                fields.computeIfAbsent(field, k -> new ArrayList<>()).add(val);
            }
        }

        private static long readVarint(byte[] d, int[] pos) {
            long result = 0;
            int shift = 0;
            while (true) {
                if (pos[0] >= d.length) throw new IllegalArgumentException("truncated varint");
                byte b = d[pos[0]++];
                result |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return result;
                shift += 7;
                if (shift > 63) throw new IllegalArgumentException("varint too long");
            }
        }

        public boolean has(int f) { return fields.containsKey(f); }

        public long getLong(int f, long def) {
            List<Object> l = fields.get(f);
            if (l == null) return def;
            Object o = l.get(l.size() - 1);
            return o instanceof Long ? (Long) o : def;
        }

        public int getInt(int f, int def) { return (int) getLong(f, def); }

        public boolean getBool(int f) { return getLong(f, 0) != 0; }

        public byte[] getBytes(int f) {
            List<Object> l = fields.get(f);
            if (l == null) return null;
            Object o = l.get(l.size() - 1);
            return o instanceof byte[] ? (byte[]) o : null;
        }

        public String getString(int f) {
            byte[] b = getBytes(f);
            return b == null ? null : new String(b, StandardCharsets.UTF_8);
        }

        public R getMsg(int f) {
            byte[] b = getBytes(f);
            return b == null ? null : new R(b);
        }

        public List<R> getMsgs(int f) {
            List<Object> l = fields.get(f);
            if (l == null) return Collections.emptyList();
            List<R> r = new ArrayList<>();
            for (Object o : l) if (o instanceof byte[]) r.add(new R((byte[]) o));
            return r;
        }
    }
}
