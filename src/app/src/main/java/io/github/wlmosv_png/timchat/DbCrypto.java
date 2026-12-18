package io.github.wlmosv_png.timchat;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.spec.KeySpec;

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
 */
final class DbCrypto {
    private DbCrypto() {}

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

    /**
     * 解密整库到 dst（标准明文 SQLite 文件）。
     * @return 解出的页数
     */
    static int decrypt(File src, File dst, String uidHash) throws Exception {
        String key = keyHex(src, uidHash);
        char[] pass = key.toCharArray();

        try (FileInputStream in = new FileInputStream(src)) {
            byte[] hdr = new byte[HDR];
            if (readFully(in, hdr, 0, HDR) < HDR) throw new IOException("file too short");
            byte[] salt = new byte[SALT_LEN];
            if (readFully(in, salt, 0, SALT_LEN) < SALT_LEN) throw new IOException("no salt");

            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512");
            KeySpec spec = new PBEKeySpec(pass, salt, KDF_ITER, 256);
            byte[] dk = skf.generateSecret(spec).getEncoded();
            SecretKeySpec aesKey = new SecretKeySpec(dk, "AES");
            Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");

            byte[] page = new byte[PAGE];
            byte[] iv = new byte[IV_LEN];
            int pages = 0;

            try (BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(dst), 1 << 16)) {
                while (true) {
                    int n;
                    if (pages == 0) {
                        System.arraycopy(salt, 0, page, 0, SALT_LEN);
                        n = readFully(in, page, SALT_LEN, PAGE - SALT_LEN) + SALT_LEN;
                    } else {
                        n = readFully(in, page, 0, PAGE);
                    }
                    if (n < PAGE) break; // 尾页不完整，丢弃

                    int ctOff, ctLen;
                    if (pages == 0) {
                        ctOff = SALT_LEN;
                        ctLen = PAGE - SALT_LEN - RESERVE;
                    } else {
                        ctOff = 0;
                        ctLen = PAGE - RESERVE;
                    }
                    System.arraycopy(page, PAGE - RESERVE, iv, 0, IV_LEN);
                    cipher.init(Cipher.DECRYPT_MODE, aesKey, new IvParameterSpec(iv));
                    byte[] pt = cipher.doFinal(page, ctOff, ctLen);

                    if (pages == 0) out.write(SQLITE_HDR);
                    out.write(pt);
                    out.write(ZEROS);
                    pages++;
                }
            }
            return pages;
        }
    }
}
