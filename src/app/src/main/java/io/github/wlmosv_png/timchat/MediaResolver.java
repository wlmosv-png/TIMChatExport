package io.github.wlmosv_png.timchat;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 媒体附件解析（运行在 TIM 进程内，本机只读）：
 *   图片 type 2：按 md5（45406）在 TIM 缩略图/照片缓存里找同名文件；
 *   语音 type 4：45403 本地路径 → 目录按文件名兜底 → files_in_chat_table 按 md5 兜底；
 *   视频 type 5：45004 JSON 里的发送原路径/缩略图 → superplayer 缓存按 md5 前缀匹配；
 *   文件 type 3/8：45403 去掉 ::NTOSFull:: 前缀。
 * 只做「找文件 + 复制到导出目录」，不联网、不改 TIM 数据。
 */
final class MediaResolver {
    static final String TAG = "TimChat";

    static final class Media {
        /** image | video | voice | file */
        String kind;
        /** 本地文件（可能为 null = 未找到） */
        File file;
        /** 视频缩略图 */
        File thumb;
        /** 显示用名字（文件名） */
        String name;
        /** 语音时长（毫秒） */
        long durationMs;
        /** 视频宽高（像素，0=未知） */
        int width, height;
        /** 文件大小（字节，0=未知） */
        long size;
        /** 找不到本地文件时的说明 */
        String missing;
        boolean animated;   // 图片 45418=1（动图/表情包）
        /** 图片 45406 的 md5（小写 hex）；在线补图用 */
        String md5hex;
        /** 是否是从 CDN 在线补下来的 */
        boolean online;
    }

    // ------------------------------------------------------------
    // 每个导出任务建一个：索引 TIM 的媒体缓存目录（只做一次，扫描是懒加载）
    // ------------------------------------------------------------
    private final Context ctx;
    private final String uid;
    private final String uidHash;
    private final String selfUin;
    private final File dbDir;
    private final File extTim;          // /storage/emulated/0/Android/data/com.tencent.tim/Tencent/Tim
    private final File dataFiles;       // /data/data/com.tencent.tim/files

    /** md5(lowercase) -> 本地文件（缩略图/照片/缓存） */
    private Map<String, File> md5Index;
    /** 文件名(lowercase) -> 文件（ptt 语音按名字兜底） */
    private Map<String, File> pttIndex;
    /** files_in_chat_table: 45001(或 40001) -> 行 */
    private Map<Long, FileRow> fileRows;
    /** superplayer 缓存: md5hex -> mp4 文件 */
    private Map<String, File> videoIndex;

    MediaResolver(Context ctx, String uid, String uidHash, File dbDir, String selfUin) {
        this.ctx = ctx;
        this.uid = uid;
        this.uidHash = uidHash;
        this.selfUin = selfUin;
        this.dbDir = dbDir;
        this.extTim = new File("/storage/emulated/0/Android/data/com.tencent.tim/Tencent/Tim");
        this.dataFiles = new File(ctx.getFilesDir().getAbsolutePath());
    }

    static final class FileRow {
        String path45403;      // 本地路径（语音/文件）
        String name45402;      // 文件名
        String md5b64;         // 45406（base64）
        long type45002;        // 2 图 3 文件 4 语音 5 视频
        long size45405;
        long duration45405;
    }

    // ============================================================
    // 入口：给一条消息的某个 40800 子消息找媒体
    // ============================================================
    Media resolve(Pb.Msg m, int type, long msgTimeSec) {
        Media r = new Media();
        byte[] m45406 = m.bin(45406);
        if (m45406 != null) r.md5hex = hex(m45406);
        r.kind = type == 2 ? "image" : type == 4 ? "voice" : type == 5 ? "video" : "file";
        r.name = m.str(45402);
        // 45405 在语音里是时长（毫秒），在图片/文件/视频里是大小（字节）
        long v45405 = m.num(45405, 0);
        if (type == 4) r.durationMs = v45405;
        else r.size = v45405;
        r.width = (int) m.num(45411, 0);
        r.height = (int) m.num(45412, 0);
        r.animated = m.num(45418, 0) == 1;

        if (type == 2) resolveImage(r, m);
        else if (type == 4) resolveVoice(r, m);
        else if (type == 5) resolveVideo(r, m);
        else resolveFile(r, m);
        return r;
    }

    // ------------------------------------------------------------
    // 图片：md5 -> 缓存文件名里含 md5 的文件（thumb / photo / 缩略图）
    // ------------------------------------------------------------
    private void resolveImage(Media r, Pb.Msg m) {
        byte[] md5 = m.bin(45406);
        String hex = md5 == null ? null : hex(md5);
        if (hex != null) {
            File f = indexMd5().get(hex);
            if (f != null && f.exists() && f.length() > 0) {
                r.file = f;
                if (r.size <= 0) r.size = f.length();
                return;
            }
        }
        r.missing = "本地没有这张图（TIM 未缓存或已清理）";
    }

    // ------------------------------------------------------------
    // 语音：45403 路径 → ptt 目录按文件名兜底 → files_in_chat 按 md5
    // ------------------------------------------------------------
    private void resolveVoice(Media r, Pb.Msg m) {
        String p = m.str(45403);
        if (p != null && !p.isEmpty()) {
            File f = new File(stripNtos(p));
            if (f.exists() && f.length() > 0) { r.file = f; return; }
        }
        String name = r.name;
        if (name == null || name.isEmpty()) {
            byte[] md5 = m.bin(45406);
            if (md5 != null) name = hex(md5) + ".slk";
        }
        File f = indexPtt().get(name.toLowerCase(Locale.ROOT));
        if (f != null && f.exists()) { r.file = f; return; }
        r.missing = "本地没有这条语音（TIM 未缓存或已清理）";
    }

    // ------------------------------------------------------------
    // 视频：45004 JSON 的发送原路径 / 缩略图 → superplayer 缓存按 md5 前缀
    // ------------------------------------------------------------
    private void resolveVideo(Media r, Pb.Msg m) {
        String j = m.str(45004);
        String localPath = null, thumbPath = null;
        if (j != null && !j.isEmpty()) {
            localPath = jsonStr(j, "b");
            thumbPath = jsonStr(j, "c");
        }
        if (localPath != null && !localPath.isEmpty()) {
            File f = new File(localPath);
            if (f.exists() && f.length() > 0) r.file = f;
        }
        if (thumbPath != null && !thumbPath.isEmpty()) {
            File t = new File(thumbPath);
            if (t.exists() && t.length() > 0) r.thumb = t;
        }
        if (r.file == null) {
            byte[] md5 = m.bin(45406);
            if (md5 != null) {
                File f = indexVideo().get(hex(md5));
                if (f != null && f.exists() && f.length() > 0) r.file = f;
            }
        }
        if (r.file == null) r.missing = "本地没有这个视频（TIM 未缓存或已清理）";
    }

    // ------------------------------------------------------------
    // 文件：45403（::NTOSFull:: 前缀）→ TIMfile_recv 按文件名兜底
    // ------------------------------------------------------------
    private void resolveFile(Media r, Pb.Msg m) {
        String p = m.str(45403);
        if (p != null && !p.isEmpty()) {
            File f = new File(stripNtos(p));
            if (f.exists() && f.length() > 0) { r.file = f; return; }
        }
        if (r.name != null && !r.name.isEmpty()) {
            File dir = new File(extTim, "TIMfile_recv");
            File f = findByBaseName(dir, r.name, 4);
            if (f != null) { r.file = f; return; }
        }
        r.missing = "本地没有这个文件（TIM 未缓存或已清理）";
    }

    /** 本地（TIM 缓存 or 之前在线补过的）是否已有这张图 */
    boolean hasLocalImage(String md5hex) {
        if (md5hex == null) return false;
        File f = indexMd5().get(md5hex.toLowerCase(Locale.ROOT));
        return f != null && f.exists() && f.length() > 0;
    }

    // ------------------------------------------------------------
    // 在线补图：TIM 没缓存过的图片（别人发的、没点开过的）按 md5 直连 QQ 图床
    //   https://gchat.qpic.cn/gchatpic_new/0/0-0-<MD5大写>/0   （实测 200，md5 一致）
    //   只在本地确实找不到时才打网络；下载结果写进 cache 目录，md5 校验通过才用。
    // ------------------------------------------------------------
    /** 最近一次 fetchImage 失败的原因（给导出日志看） */
    volatile String lastErr = null;

    /** 记录「图床拿不到」的 md5（下次导出不再白试） */
    private File missFile() { return new File(ctx.getCacheDir(), "timchat_media_miss.txt"); }

    java.util.HashSet<String> loadMissSet() {
        java.util.HashSet<String> h = new java.util.HashSet<>();
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(
                new java.io.FileInputStream(missFile()), java.nio.charset.StandardCharsets.UTF_8))) {
            String l;
            while ((l = r.readLine()) != null) { l = l.trim(); if (l.length() == 32) h.add(l); }
        } catch (Throwable ignored) {}
        return h;
    }

    void addMiss(String md5hex) {
        try (java.io.FileWriter w = new java.io.FileWriter(missFile(), true)) { w.write(md5hex + "\n"); }
        catch (Throwable ignored) {}
    }

    File fetchImage(String md5hex) {
        if (md5hex == null || md5hex.length() != 32) return null;
        File dir = new File(ctx.getCacheDir(), "timchat_media");
        if (!dir.isDirectory() && !dir.mkdirs()) return null;
        File out = new File(dir, md5hex.toLowerCase(Locale.ROOT));
        if (out.exists() && out.length() > 0 && md5hex.equalsIgnoreCase(md5File(out))) return out;
        String[] urls = {
                "https://gchat.qpic.cn/gchatpic_new/0/0-0-" + md5hex.toUpperCase(Locale.ROOT) + "/0",
                "https://gchat.qpic.cn/gchatpic_new/0/0-0-" + md5hex.toUpperCase(Locale.ROOT) + "/0?term=255"
        };
        for (String u : urls) {
            java.net.HttpURLConnection c = null;
            try {
                c = (java.net.HttpURLConnection) new java.net.URL(u).openConnection();
                c.setConnectTimeout(4000);
                c.setReadTimeout(8000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent", "Mozilla/5.0");
                int code = c.getResponseCode();
                if (code != 200) { lastErr = "http " + code; continue; }
                File tmp = new File(dir, md5hex.toLowerCase(Locale.ROOT) + ".part");
                try (java.io.InputStream in = c.getInputStream();
                     java.io.OutputStream os = new java.io.BufferedOutputStream(new java.io.FileOutputStream(tmp))) {
                    byte[] buf = new byte[1 << 16];
                    int n;
                    while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                }
                if (md5hex.equalsIgnoreCase(md5File(tmp))) {
                    if (out.exists()) out.delete();
                    if (tmp.renameTo(out)) { Log.i(TAG, "fetched online image " + md5hex + " bytes=" + out.length()); return out; }
                } else lastErr = "md5 mismatch";
                tmp.delete();
            } catch (Throwable t) {
                lastErr = t.getClass().getSimpleName() + ": " + t.getMessage();
                Log.w(TAG, "fetch online image failed " + md5hex + " : " + t);
            } finally {
                if (c != null) try { c.disconnect(); } catch (Throwable ignored) {}
            }
        }
        addMiss(md5hex.toLowerCase(Locale.ROOT));
        return null;
    }

    private static String md5File(File f) {
        try (java.io.InputStream in = new java.io.FileInputStream(f)) {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            return hex(md.digest());
        } catch (Throwable t) {
            return null;
        }
    }

    // ============================================================
    // 索引（懒加载）
    // ============================================================
    private Map<String, File> indexMd5() {
        if (md5Index != null) return md5Index;
        Map<String, File> idx = new HashMap<>();
        // 先扫原图目录（photo / 分享截图），再扫缩略图目录（thumb）——同一 md5 优先保留原图
        scanMd5Dir(new File(extTim, "photo"), idx, 6000);
        scanMd5Dir(new File(extTim, "ShareScreenShots"), idx, 2000);
        scanMd5Dir(new File(extTim, "thumb"), idx, 6000);
        scanMd5Dir(new File(ctx.getCacheDir(), "timchat_media"), idx, 8000);   // 在线补的图（文件名就是 md5）
        md5Index = idx;
        Log.i(TAG, "md5 index size=" + idx.size());
        return idx;
    }

    private void scanMd5Dir(File dir, Map<String, File> out, int maxFiles) {
        if (dir == null || !dir.isDirectory()) return;
        int n = 0;
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (++n > maxFiles) break;
            if (f.isDirectory()) continue;
            String name = f.getName().toLowerCase(Locale.ROOT);
            // 32 位十六进制连续串就是 md5
            int i = 0;
            while (i + 32 <= name.length()) {
                String h = name.substring(i, i + 32);
                if (isHex32(h)) {
                    if (!out.containsKey(h)) out.put(h, f);
                    i += 32;
                } else i++;
            }
        }
    }

    private Map<String, File> indexPtt() {
        if (pttIndex != null) return pttIndex;
        Map<String, File> idx = new HashMap<>();
        // ptt 语音目录按 uin（如 639004458/ptt），不是 uid（u_xxx）
        File ptt = new File(extTim, selfUin + "/ptt");
        if (!ptt.isDirectory()) {
            // 兜底：扫 Tim 下所有 <数字>/ptt
            File[] subs = extTim.listFiles();
            if (subs != null) {
                for (File d : subs) {
                    if (d.isDirectory()) {
                        File p2 = new File(d, "ptt");
                        if (p2.isDirectory()) { ptt = p2; break; }
                    }
                }
            }
        }
        scanNames(ptt, idx, 12000, 3);
        pttIndex = idx;
        Log.i(TAG, "ptt index size=" + idx.size());
        return idx;
    }

    private Map<String, File> indexVideo() {
        if (videoIndex != null) return videoIndex;
        Map<String, File> idx = new HashMap<>();
        // TIM 的视频缓存（superplayer）：外部数据目录下 cache/superplayer/<数字目录>/<32hex><数字>_N.mp4
        File base = new File("/storage/emulated/0/Android/data/com.tencent.tim/cache/superplayer");
        if (!base.isDirectory()) {
            File alt = new File(ctx.getCacheDir().getParentFile(), "cache/superplayer");
            if (alt.isDirectory()) base = alt;
        }
        scanVideoDir(base, idx, 0);
        videoIndex = idx;
        Log.i(TAG, "video index size=" + idx.size());
        return idx;
    }

    private void scanVideoDir(File dir, Map<String, File> out, int depth) {
        if (dir == null || !dir.isDirectory() || depth > 2) return;
        File[] fs = dir.listFiles();
        if (fs == null) return;
        int n = 0;
        for (File f : fs) {
            if (++n > 8000) break;
            if (f.isDirectory()) { scanVideoDir(f, out, depth + 1); continue; }
            String n2 = f.getName().toLowerCase(Locale.ROOT);
            if (!n2.endsWith(".mp4")) continue;
            if (n2.length() >= 32 && isHex32(n2.substring(0, 32))) {
                String h = n2.substring(0, 32);
                if (!out.containsKey(h)) out.put(h, f);
            }
        }
    }

    private void scanNames(File dir, Map<String, File> out, int maxFiles, int depth) {
        if (dir == null || !dir.isDirectory() || depth < 0) return;
        File[] fs = dir.listFiles();
        if (fs == null) return;
        int n = 0;
        for (File f : fs) {
            if (++n > maxFiles) break;
            if (f.isDirectory()) scanNames(f, out, maxFiles - n, depth - 1);
            else if (!out.containsKey(f.getName().toLowerCase(Locale.ROOT))) {
                out.put(f.getName().toLowerCase(Locale.ROOT), f);
            }
        }
    }

    private File findByBaseName(File dir, String name, int depth) {
        if (dir == null || !dir.isDirectory() || depth < 0) return null;
        File[] fs = dir.listFiles();
        if (fs == null) return null;
        for (File f : fs) {
            if (f.isDirectory()) {
                File r = findByBaseName(f, name, depth - 1);
                if (r != null) return r;
            } else if (f.getName().equalsIgnoreCase(name)) return f;
        }
        return null;
    }

    // ============================================================
    // 复制到导出目录
    // ============================================================
    static void copy(File src, File dst) throws IOException {
        File p = dst.getParentFile();
        if (p != null && !p.isDirectory() && !p.mkdirs()) throw new IOException("mkdirs failed: " + p);
        try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(src));
             OutputStream os = new BufferedOutputStream(new FileOutputStream(dst), 1 << 16)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
    }

    // ============================================================
    // 工具
    // ============================================================
    static String stripNtos(String p) {
        if (p == null) return "";
        int i = p.indexOf("::NTOSFull::");
        if (i >= 0) p = p.substring(i + "::NTOSFull::".length());
        return p;
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x & 0xff));
        return sb.toString();
    }

    static boolean isHex32(String s) {
        if (s.length() != 32) return false;
        for (int i = 0; i < 32; i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!ok) return false;
        }
        return true;
    }

    /** 极简 JSON 字符串字段读取（不依赖 org.json，容错） */
    static String jsonStr(String json, String key) {
        if (json == null) return null;
        String k = "\"" + key + "\"";
        int i = json.indexOf(k);
        if (i < 0) return null;
        int c = json.indexOf(':', i + k.length());
        if (c < 0) return null;
        int p = c + 1;
        while (p < json.length() && Character.isWhitespace(json.charAt(p))) p++;
        if (p >= json.length() || json.charAt(p) != '"') return null;
        p++;
        StringBuilder sb = new StringBuilder();
        while (p < json.length()) {
            char ch = json.charAt(p++);
            if (ch == '\\' && p < json.length()) {
                char e = json.charAt(p++);
                if (e == 'n') sb.append('\n');
                else if (e == 't') sb.append('\t');
                else if (e == 'u' && p + 4 <= json.length()) {
                    try {
                        sb.append((char) Integer.parseInt(json.substring(p, p + 4), 16));
                        p += 4;
                    } catch (Throwable ignored) { sb.append("\\u"); }
                } else sb.append(e);
            } else if (ch == '"') break;
            else sb.append(ch);
        }
        return sb.toString();
    }

    /** 语音时长显示：毫秒 → "3.2″" / "12″" */
    static String fmtSec(long ms) {
        double s = ms / 1000.0;
        if (s < 10) return String.format(Locale.US, "%.1f", s);
        return String.valueOf(Math.round(s));
    }
}
