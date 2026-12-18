package io.github.wlmosv_png.timchat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简 protobuf 读取器（只读，不依赖 protobuf 库）。
 * NTQQ 的消息内容（c2c_msg_table / group_msg_table 的 [40800] 列）是一棵
 * 以列号当字段号的 protobuf 树，这里只把它读成 Map<字段号, List<值>>。
 */
final class Pb {
    private Pb() {}

    static final class Msg {
        final Map<Integer, List<Object>> f = new LinkedHashMap<>();

        List<Object> all(int n) { return f.get(n); }

        long num(int n, long def) {
            List<Object> l = f.get(n);
            if (l == null) return def;
            for (Object o : l) if (o instanceof Long) return (Long) o;
            return def;
        }

        byte[] bin(int n) {
            List<Object> l = f.get(n);
            if (l == null) return null;
            for (Object o : l) if (o instanceof byte[]) return (byte[]) o;
            return null;
        }

        List<byte[]> bins(int n) {
            List<Object> l = f.get(n);
            if (l == null) return new ArrayList<>();
            List<byte[]> out = new ArrayList<>();
            for (Object o : l) if (o instanceof byte[]) out.add((byte[]) o);
            return out;
        }

        String str(int n) {
            byte[] b = bin(n);
            if (b == null) return null;
            return new String(b, StandardCharsets.UTF_8);
        }
    }

    private static long varint(byte[] b, int[] pos, int end) {
        long v = 0;
        int shift = 0;
        while (pos[0] < end) {
            int c = b[pos[0]++] & 0xff;
            v |= (long) (c & 0x7f) << shift;
            if ((c & 0x80) == 0) return v;
            shift += 7;
            if (shift > 63) break;
        }
        throw new IllegalArgumentException("bad varint");
    }

    static Msg parse(byte[] b) {
        Msg m = new Msg();
        if (b == null || b.length == 0) return m;
        int pos[] = {0};
        int end = b.length;
        try {
            while (pos[0] < end) {
                long tag = varint(b, pos, end);
                int field = (int) (tag >>> 3);
                int wt = (int) (tag & 7);
                if (wt == 0) {
                    long v = varint(b, pos, end);
                    m.f.computeIfAbsent(field, k -> new ArrayList<>()).add(v);
                } else if (wt == 2) {
                    long len = varint(b, pos, end);
                    if (len < 0 || pos[0] + len > end) break;
                    byte[] v = new byte[(int) len];
                    System.arraycopy(b, pos[0], v, 0, (int) len);
                    pos[0] += (int) len;
                    m.f.computeIfAbsent(field, k -> new ArrayList<>()).add(v);
                } else if (wt == 5) {
                    if (pos[0] + 4 > end) break;
                    pos[0] += 4;
                } else if (wt == 1) {
                    if (pos[0] + 8 > end) break;
                    pos[0] += 8;
                } else {
                    break; // 不认识的 wire type，停止
                }
            }
        } catch (Throwable ignored) {
            // 解析到坏数据就到此为止，保留已读出的字段
        }
        return m;
    }
}
