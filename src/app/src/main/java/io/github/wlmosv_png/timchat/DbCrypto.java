package io.github.wlmosv_png.timchat;

import android.util.Log;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.spec.KeySpec;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * NTQQ（TIM 4.x）nt_db 解密。
 *
 * 文件结构（实测 TIM 4.1.0）：
 *   0..1023      QQ 自定义头：偏移 0x20 起是 "QQ_NT DB" + 4 字节小端长度 + protobuf
 *                （protobuf field 2 = 8 字符随机串 rand）
 *   1024..       SQLCipher 4 页面（每页 4096）
 *   盐 = 文件偏移 1024 起的 16 字节
 *   key = md5( md5(uid) + rand )   （32 位十六进制字符串，作为口令）
 *   PBKDF2-HMAC-SHA512(口令, 盐, 4000, 32) -> AES-256 密钥
 *   每页：密文占 4096-48 字节（第 1 页跳过前 16 字节盐），页尾 48 字节 = IV(16) + HMAC-SHA1(20) + 填充
 *   加密算法 AES-256-CBC / NoPadding；第 1 页明文前 16 字节是标准 "SQLite format 3\0"
 *
 * WAL：TIM 用 WAL 模式（页头 write/read version=2）。刚收到/发出的消息先写进
 *   <db>-wal，主库在 checkpoint 之前看不到。只解密主库会永远少最近若干条，
 *   列表「同步了却没最新消息」正是这个原因。因此 decrypt() 在解完主库后，
 *   把同目录的 <db>-wal 里属于当前会话的帧按页号回放覆盖到明文副本，再把页头
 *   write/read version 复位为 1（让 SQLite 按普通库打开，数据已固化进文件）。
 */
final class DbCrypto {
    private DbCrypto() {}
    static final String TAG = "TimChat";

    static final int HDR = 1024;
    static final int PAGE = 4096;
    static final int RESERVE = 48;
    static final int SALT_LEN = 16;
    static final int IV_LEN = 16;
    static final int KDF_ITER = 4000;

    private static final byte[] SQLITE_HDR = "SQLite format 3\u0000".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ZEROS = new byte[RESERVE];
    private static final byte[] MAGIC = "QQ_NT DB".getBytes(StandardCharsets.US_ASCII);

    static String md5Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (byte b : d) sb.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static int readFully(FileInputStream in, byte[] buf, int off, int len) throws IOException {
        int got = 0;
        while (got < len) {
            int n = in.read(buf, off + got, len - got);
            if (n < 0) break;
            got += n;
        }
        return got;
    }

    /** 从 DB 文件头读 rand（protobuf field 2）。 */
    static String readRand(File db) throws IOException {
        byte[] head = new byte[HDR];
        try (FileInputStream in = new FileInputStream(db)) {
            if (readFully(in, head, 0, HDR) < HDR) throw new IOException("file too short: " + db);
        }
        int at = -1;
        outer:
        for (int i = 0; i <= HDR - MAGIC.length; i++) {
            for (int j = 0; j < MAGIC.length; j++) if (head[i + j] != MAGIC[j]) continue outer;
            at = i;
            break;
        }
        if (at < 0) throw new IOException("no QQ_NT DB header");
        int len = (head[at + 8] & 0xff) | ((head[at + 9] & 0xff) << 8)
                | ((head[at + 10] & 0xff) << 16) | ((head[at + 11] & 0xff) << 24);
        if (len <= 0 || len > 512 || at + 12 + len > HDR) throw new IOException("bad header len " + len);
        byte[] pb = new byte[len];
        System.arraycopy(head, at + 12, pb, 0, len);
        String rand = Pb.parse(pb).str(2);
        if (rand == null || rand.isEmpty()) throw new IOException("rand not found in header");
        return rand;
    }

    static String keyHex(File db, String uidHash) throws IOException {
        return md5Hex(uidHash + readRand(db));
    }

    private static SecretKeySpec deriveAesKey(File src, String uidHash) throws Exception {
        String key = keyHex(src, uidHash);
        byte[] head = new byte[HDR + SALT_LEN];
        try (FileInputStream in = new FileInputStream(src)) {
            if (readFully(in, head, 0, head.length) < head.length) throw new IOException("file too short");
        }
        byte[] salt = Arrays.copyOfRange(head, HDR, HDR + SALT_LEN);
        SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512");
        KeySpec spec = new PBEKeySpec(key.toCharArray(), salt, KDF_ITER, 256);
        return new SecretKeySpec(skf.generateSecret(spec).getEncoded(), "AES");
    }

    /** 解密单页图像（4096 密文/明文混合）为 4096 明文字节。 */
    private static byte[] decryptImage(byte[] img, int off0, boolean first, SecretKeySpec k) throws Exception {
        byte[] out = new byte[PAGE];
        int ctOff, ctLen;
        if (first) { ctOff = off0 + SALT_LEN; ctLen = PAGE - SALT_LEN - RESERVE; }
        else { ctOff = off0; ctLen = PAGE - RESERVE; }
        byte[] iv = Arrays.copyOfRange(img, off0 + PAGE - RESERVE, off0 + PAGE - RESERVE + IV_LEN);
        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, k, new IvParameterSpec(iv));
        byte[] pt = cipher.doFinal(img, ctOff, ctLen);
        if (first) {
            System.arraycopy(SQLITE_HDR, 0, out, 0, 16);
            System.arraycopy(pt, 0, out, 16, pt.length);
        } else {
            System.arraycopy(pt, 0, out, 0, pt.length);
        }
        return out;
    }

    /**
     * 解密整库到 dst（标准明文 SQLite 文件），并回放同目录的 <db>-wal（WAL 模式）。
     * @return 明文副本的页数
     */
    static int decrypt(File src, File dst, String uidHash) throws Exception {
        SecretKeySpec aesKey = deriveAesKey(src, uidHash);

        int pages = 0;
        try (FileInputStream in = new FileInputStream(src)) {
            byte[] hdr = new byte[HDR];
            if (readFully(in, hdr, 0, HDR) < HDR) throw new IOException("file too short");
            byte[] page = new byte[PAGE];
            // 第 1 页：先吃 16 字节盐再补齐到 4096
            byte[] salt = new byte[SALT_LEN];
            if (readFully(in, salt, 0, SALT_LEN) < SALT_LEN) throw new IOException("no salt");
            System.arraycopy(salt, 0, page, 0, SALT_LEN);
            try (BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(dst), 1 << 16)) {
                while (true) {
                    int n;
                    if (pages == 0) {
                        n = readFully(in, page, SALT_LEN, PAGE - SALT_LEN) + SALT_LEN;
                    } else {
                        n = readFully(in, page, 0, PAGE);
                    }
                    if (n < PAGE) break; // 尾页不完整，丢弃

                    byte[] pt;
                    if (pages == 0) {
                        int ctOff = SALT_LEN, ctLen = PAGE - SALT_LEN - RESERVE;
                        byte[] iv = Arrays.copyOfRange(page, PAGE - RESERVE, PAGE - RESERVE + IV_LEN);
                        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
                        cipher.init(Cipher.DECRYPT_MODE, aesKey, new IvParameterSpec(iv));
                        pt = cipher.doFinal(page, ctOff, ctLen);
                        out.write(SQLITE_HDR);
                        out.write(pt);
                        out.write(ZEROS);
                    } else {
                        int ctLen = PAGE - RESERVE;
                        byte[] iv = Arrays.copyOfRange(page, PAGE - RESERVE, PAGE - RESERVE + IV_LEN);
                        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
                        cipher.init(Cipher.DECRYPT_MODE, aesKey, new IvParameterSpec(iv));
                        pt = cipher.doFinal(page, 0, ctLen);
                        out.write(pt);
                        out.write(ZEROS);
                    }
                    pages++;
                }
            }
        }

        int finalPages = applyWal(src, dst, aesKey, pages);
        return finalPages;
    }

    /** 把 <db>-wal 当前会话的帧回放覆盖到明文 dst；返回最终页数。 */
    private static int applyWal(File src, File dst, SecretKeySpec aesKey, int mainPages) {
        File wal = new File(src.getParentFile(), src.getName() + "-wal");
        if (!wal.isFile()) return mainPages;
        byte[] w;
        try {
            long sz = wal.length();
            if (sz <= 32 || sz > (64L << 20)) return mainPages; // 空或异常巨大（>64MB）不动
            w = new byte[(int) sz];
            try (FileInputStream in = new FileInputStream(wal)) {
                if (readFully(in, w, 0, w.length) < w.length) return mainPages;
            }
        } catch (Throwable t) { return mainPages; }

        try {
            // WAL 头（大端）：magic, format, pagesize, checkpoint-seq, salt1, salt2, ck1, ck2
            int magic = be32(w, 0);
            if (magic != 0x377f0682 && magic != 0x377f0683) return mainPages;
            int ps = be32(w, 8);
            int ws1 = be32(w, 16);
            int ws2 = be32(w, 20);
            if (ps != PAGE) return mainPages;          // 页大小与主库不符，保守跳过
            int frameSz = 24 + ps;
            int nfr = (w.length - 32) / frameSz;
            if (nfr <= 0) return mainPages;

            RandomAccessFile raf = new RandomAccessFile(dst, "rw");
            try {
                int maxDb = mainPages;
                int applied = 0;
                int bad = 0;
                byte[] img = new byte[ps];
                for (int i = 0; i < nfr; i++) {
                    int ho = 32 + i * frameSz;
                    int pgno = be32(w, ho);
                    int dbsize = be32(w, ho + 4);
                    int fs1 = be32(w, ho + 8);
                    int fs2 = be32(w, ho + 12);
                    if (fs1 != ws1 || fs2 != ws2) continue;   // 旧会话帧，丢弃
                    if (pgno <= 0) continue;
                    System.arraycopy(w, ho + 24, img, 0, ps);
                    byte[] plain;
                    try {
                        // QQ 的 WAL 与主库同构：page1 帧同样带盐前缀，需 first=true；
                        // 其余页 first=false。单帧撕裂时跳过，绝不污染已回放的好数据。
                        plain = decryptImage(img, 0, pgno == 1, aesKey);
                    } catch (Throwable t) {
                        bad++;      // TIM 正在写导致撕裂帧：跳过
                        continue;
                    }
                    long pos = (long) (pgno - 1) * PAGE;
                    raf.seek(pos);
                    raf.write(plain);
                    if (dbsize > 0 && dbsize < (1 << 28)) maxDb = Math.max(maxDb, dbsize);
                    applied++;
                }
                if (applied <= 0) return mainPages;
                Log.i(TAG, "wal frames applied=" + applied + " skipped=" + bad);

                // 关闭 WAL 标志，让 SQLite 按普通库打开（数据已固化进文件）
                raf.seek(18);
                raf.writeByte(1);
                raf.seek(19);
                raf.writeByte(1);
                long target = (long) Math.max(maxDb, mainPages) * PAGE;
                raf.setLength(target);
                return (int) (target / PAGE);
            } finally {
                try { raf.close(); } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            return mainPages;
        }
    }

    private static int be32(byte[] b, int o) {
        return ((b[o] & 0xff) << 24) | ((b[o + 1] & 0xff) << 16)
                | ((b[o + 2] & 0xff) << 8) | (b[o + 3] & 0xff);
    }
}
