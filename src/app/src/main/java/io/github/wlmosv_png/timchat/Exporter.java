package io.github.wlmosv_png.timchat;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 导出引擎（运行在 TIM 进程内）。
 *
 * 流程：解密 nt_msg.db → 收集会话/名字 → 生成"应用内查看"缓存（推给本模块 App 的 ContentProvider）
 *      → 按 ExportConfig 流式写入各格式文件 → 写到 Download/TIMChatExport/ → 广播完成结果。
 */
final class Exporter {
    private Exporter() {}

    static final String TAG = "TimChat";
    static final String VIEW_AUTH = "io.github.wlmosv_png.timchat.view";
    static final String REL = "Download/TIMChatExport/";
    static final String ACTION_DONE = "io.github.wlmosv_png.timchat.action.DONE";

    static final String[] FMT_ALL = {"txt", "md", "html", "json", "jsonl", "csv"};

    /** 增量导出水位：每个会话上次导出到的 (maxMsgId, maxTs)，存在 TIM 自己的 prefs 里 */
    static final String STATE_PREFS = "timchat_export_state";
    /** 媒体目录名（在导出根下） */
    static final String MEDIA_DIR = "media";

    static final class Chat {
        String id, name, preview;
        boolean group;
        long count, minT, maxT;
    }

    // ============================================================
    // 入口
    // ============================================================
    static void run(final Context ctx, final String cfgJson, final Runnable onFinish) {
        final Handler h = new Handler(Looper.getMainLooper());
        Thread t = new Thread(() -> {
            long t0 = System.currentTimeMillis();
            try {
                String summary = export(ctx, ExportConfig.fromJson(cfgJson));
                Log.i(TAG, summary);
                ExportUi.hide();
                h.post(() -> Toast.makeText(ctx, summary, Toast.LENGTH_LONG).show());
                sendDone(ctx, true, summary, System.currentTimeMillis() - t0, "export");
            } catch (Throwable e) {
                Log.e(TAG, "export failed", e);
                final String em = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                ExportUi.hide();
                h.post(() -> Toast.makeText(ctx, "导出失败：" + em, Toast.LENGTH_LONG).show());
                sendDone(ctx, false, em, System.currentTimeMillis() - t0, "export");
            } finally {
                if (onFinish != null) try { onFinish.run(); } catch (Throwable ignored) {}
            }
        }, "timchat-export");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 只刷新「应用内查看」缓存（App 用它做列表实时刷新）：
     * 解密 → 收集会话 → 写 chats.tsv + chat_*.tsv（全量），不写任何导出文件、不清 Download。
     * 与导出共用同一把 exporting 锁，避免两个任务同时写查看缓存互相覆盖。
     */
    static void refreshCache(final Context ctx, final Runnable onFinish) {
        final Handler h = new Handler(Looper.getMainLooper());
        Thread t = new Thread(() -> {
            long t0 = System.currentTimeMillis();
            try {
                String summary = refresh(ctx);
                Log.i(TAG, summary);
                ExportUi.hide();
                boolean ok = !summary.startsWith("同步未完成");
                h.post(() -> Toast.makeText(ctx, summary, Toast.LENGTH_SHORT).show());
                sendDone(ctx, ok, summary, System.currentTimeMillis() - t0, "refresh");
            } catch (Throwable e) {
                Log.e(TAG, "refresh failed", e);
                final String em = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                ExportUi.hide();
                h.post(() -> Toast.makeText(ctx, "同步失败：" + em, Toast.LENGTH_LONG).show());
                sendDone(ctx, false, em, System.currentTimeMillis() - t0, "refresh");
            } finally {
                if (onFinish != null) try { onFinish.run(); } catch (Throwable ignored) {}
            }
        }, "timchat-refresh");
        t.setDaemon(true);
        t.start();
    }

    private static void sendDone(Context ctx, boolean ok, String msg, long ms, String type) {
        try {
            Intent i = new Intent(ACTION_DONE);
            i.setPackage("io.github.wlmosv_png.timchat");
            i.putExtra("ok", ok);
            i.putExtra("msg", msg);
            i.putExtra("ms", ms);
            i.putExtra("type", type == null ? "export" : type);
            ctx.sendBroadcast(i);
        } catch (Throwable ignored) {}
    }

    // ============================================================
    // 主流程
    // ============================================================
    /**
     * TIM 在后台会随时写/回写 nt_msg.db；我们解密的是磁盘上的明文副本，
     * 偶尔会正好读到写了一半的页 → SQLite 报 malformed。
     * 这种情况重试 2 次即可（几秒后 TIM 的写事务结束，再读就一致了）。
     */
    private static String export(Context ctx, ExportConfig cfg) throws Exception {
        Throwable last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return exportOnce(ctx, cfg);
            } catch (Throwable t) {
                if (!isCorrupt(t)) throw t;
                last = t;
                Log.w(TAG, "db snapshot inconsistent (attempt " + (attempt + 1) + "), retry");
                try { Thread.sleep(700); } catch (InterruptedException ignored) {}
            }
        }
        throw new IOException("TIM 正在写数据库，读取不一致，请稍后再试");
    }

    private static boolean isCorrupt(Throwable t) {
        Throwable x = t;
        int depth = 0;
        while (x != null && depth++ < 6) {
            if (x instanceof android.database.sqlite.SQLiteDatabaseCorruptException) return true;
            String m = x.getMessage();
            if (m != null) {
                String lm = m.toLowerCase(Locale.ROOT);
                if (lm.contains("malformed") || lm.contains("sqlite_corrupt")
                        || lm.contains("database disk image is malformed")) return true;
            }
            x = x.getCause();
        }
        return false;
    }

    /** 解密后先做一次 quick_check：发现页损坏（读到撕裂页）就立刻重来，不浪费后面 20 秒。 */
    private static boolean quickCheck(SQLiteDatabase db) {
        Cursor c = null;
        try {
            c = db.rawQuery("PRAGMA quick_check", null);
            if (c.moveToFirst()) {
                String r = c.getString(0);
                return r != null && r.equalsIgnoreCase("ok");
            }
            return false;
        } catch (Throwable t) {
            return false;
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
    }

    /** 与 export 同一套损坏重试：TIM 正在写库时读到撕裂页，隔几百毫秒重来。 */
    private static String refresh(Context ctx) throws Exception {
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return refreshOnce(ctx);
            } catch (Throwable t) {
                if (!isCorrupt(t)) throw t;
                Log.w(TAG, "db snapshot inconsistent (attempt " + (attempt + 1) + "), retry");
                try { Thread.sleep(700); } catch (InterruptedException ignored) {}
            }
        }
        throw new IOException("TIM 正在写数据库，读取不一致，请稍后再试");
    }

    /**
     * 只生成「应用内查看」缓存的一遍：解密 nt_msg.db → 名字表 → 收集会话 →
     * 预览 → 写 chats.tsv + 每个会话的 chat_*.tsv（全量）。不碰任何导出文件。
     */
    private static String refreshOnce(Context ctx) throws Exception {
        File files = ctx.getFilesDir();
        // ---- 账号 uid ----
        String uid = null, selfUin = null;
        File[] ufs = new File(files, "uid").listFiles();
        if (ufs != null) {
            for (File f : ufs) {
                String n = f.getName();
                int k = n.indexOf("###");
                if (k > 0) {
                    selfUin = n.substring(0, k);
                    uid = n.substring(k + 3);
                    break;
                }
            }
        }
        if (uid == null) throw new IOException("找不到账号 uid（files/uid）");

        String uidHash = DbCrypto.md5Hex(uid);
        String pathHash = DbCrypto.md5Hex(uidHash + "nt_kernel");
        File dbDir = new File(new File(new File(files.getParentFile(), "databases"), "nt_db"),
                "nt_qq_" + pathHash);
        File ntMsg = new File(dbDir, "nt_msg.db");
        if (!ntMsg.exists()) throw new IOException("找不到 nt_msg.db");

        File work = new File(ctx.getCacheDir(), "timchat");
        deleteTree(work);
        if (!work.mkdirs()) throw new IOException("无法创建临时目录");
        File plainMsg = new File(work, "msg.db");
        DbCrypto.decrypt(ntMsg, plainMsg, uidHash);

        // ---- 名字表 ----
        final HashMap<String, String> nameByUid = new HashMap<>();
        File prof = new File(dbDir, "profile_info.db");
        if (prof.exists()) {
            try {
                File pp = new File(work, "profile.db");
                DbCrypto.decrypt(prof, pp, uidHash);
                SQLiteDatabase pdb = SQLiteDatabase.openDatabase(pp.getAbsolutePath(), null,
                        SQLiteDatabase.OPEN_READONLY);
                Cursor c = pdb.rawQuery("SELECT [1000],[1002],[20002],[20009] FROM profile_info_v6", null);
                while (c.moveToNext()) {
                    String u = c.getString(0);
                    String uin = c.isNull(1) ? "" : String.valueOf(c.getLong(1));
                    String nick = c.getString(2);
                    String remark = c.getString(3);
                    String nm = (remark != null && !remark.trim().isEmpty()) ? remark : nick;
                    if (u != null && nm != null && !nm.isEmpty()) nameByUid.put(u, nm);
                }
                c.close();
                pdb.close();
                pp.delete();
            } catch (Throwable t) {
                Log.w(TAG, "profile db failed", t);
            }
        }

        final HashMap<String, String> groupName = new HashMap<>();
        File gdb = new File(dbDir, "group_info.db");
        if (gdb.exists()) {
            try {
                File gp = new File(work, "group.db");
                DbCrypto.decrypt(gdb, gp, uidHash);
                SQLiteDatabase g = SQLiteDatabase.openDatabase(gp.getAbsolutePath(), null,
                        SQLiteDatabase.OPEN_READONLY);
                Cursor c = g.rawQuery("SELECT [60001],[60007] FROM group_list", null);
                while (c.moveToNext()) {
                    String uin = c.isNull(0) ? null : String.valueOf(c.getLong(0));
                    String nm = c.getString(1);
                    if (uin != null) groupName.put(uin, nm == null ? "" : nm);
                }
                c.close();
                try {
                    Cursor ti = g.rawQuery("PRAGMA table_info(group_list)", null);
                    StringBuilder cols = new StringBuilder();
                    while (ti.moveToNext()) cols.append(ti.getString(1)).append(',');
                    ti.close();
                    Log.i(TAG, "group_list cols=" + cols + " rows=" + groupName.size() + " has877=" + groupName.containsKey("87709706"));
                } catch (Throwable ignored) {}
                g.close();
                gp.delete();
            } catch (Throwable t) {
                Log.w(TAG, "group db failed", t);
            }
        }

        SQLiteDatabase db = SQLiteDatabase.openDatabase(plainMsg.getAbsolutePath(), null,
                SQLiteDatabase.OPEN_READONLY);
        if (!quickCheck(db)) {
            try { db.close(); } catch (Throwable ignored) {}
            throw new android.database.sqlite.SQLiteDatabaseCorruptException("quick_check failed (torn page)");
        }

        ArrayList<Chat> all = new ArrayList<>();
        String finalUid = uid, finalSelfUin = selfUin;
        collectChats(db, "c2c_msg_table", false, all, nameByUid, groupName, finalSelfUin, finalUid);
        collectChats(db, "group_msg_table", true, all, nameByUid, groupName, finalSelfUin, finalUid);
        all.sort((a, b) -> Long.compare(b.maxT, a.maxT));
        ExportUi.progress(20);
        ExportUi.log("会话 " + all.size() + " 个 · 写查看缓存 …");
        ExportUi.detail("写查看缓存 · " + all.size() + " 个会话");

        for (Chat ch : all) {
            try {
                Cursor c = db.rawQuery("SELECT [40800] FROM " + (ch.group ? "group_msg_table" : "c2c_msg_table")
                        + " WHERE [40021]=? AND [40800] IS NOT NULL ORDER BY [40050] DESC, [40001] DESC LIMIT 1",
                        new String[]{ch.id});
                if (c.moveToFirst()) {
                    String tx = MsgCodec.decode(c.getBlob(0));
                    if (tx != null) ch.preview = tx.replace('\n', ' ');
                }
                c.close();
            } catch (Throwable ignored) {}
            if (ch.preview == null) ch.preview = "";
            if (ch.preview.length() > 60) ch.preview = ch.preview.substring(0, 60) + "…";
        }

        // ---- 写查看缓存：先写每个会话全量消息，最后写索引（App 轮询索引发变化才会刷新列表） ----
        long cached = 0, cachedErr = 0;
        int rfIdx = 0, rfTotal = Math.max(1, all.size());
        ExportUi.progress(20);
        ExportUi.log("同步 " + all.size() + " 个会话 …");
        ExportUi.detail("同步 · 0/" + all.size());
        for (Chat ch : all) {
            rfIdx++;
            if ((rfIdx & 3) == 0 || rfIdx == rfTotal) {
                ExportUi.progress(20 + (int) (75L * rfIdx / rfTotal));
                ExportUi.log("会话 " + rfIdx + "/" + rfTotal + " · " + escTerm(ch.name));
            }
            String cacheUri = "content://" + VIEW_AUTH + "/chat/" + Uri.encode(ch.id);
            OutputStream cacheOs = null;
            try {
                cacheOs = ctx.getContentResolver().openOutputStream(Uri.parse(cacheUri), "w");
            } catch (Throwable t) {
                Log.w(TAG, "open cache stream failed: " + ch.id, t);
            }
            if (cacheOs == null) { cachedErr++; continue; }
            long n = 0;
            try (BufferedWriter cacheW = new BufferedWriter(
                    new OutputStreamWriter(cacheOs, StandardCharsets.UTF_8), 1 << 16)) {
                String table = ch.group ? "group_msg_table" : "c2c_msg_table";
                Cursor c = db.rawQuery("SELECT [40001],[40020],[40050],[40040],[40093],[40800],[40030] FROM "
                        + table + " WHERE [40021]=? ORDER BY [40050] ASC, [40001] ASC", new String[]{ch.id});
                while (c.moveToNext()) {
                    long mid = c.getLong(0);
                    String suid = c.getString(1);
                    long ts = c.getLong(2);
                    int sendFlag = c.getInt(3);
                    String snap = c.getString(4);
                    byte[] blob = c.isNull(5) ? null : c.getBlob(5);
                    long uin = c.isNull(6) ? 0 : c.getLong(6);

                    boolean mine = (suid != null && suid.equals(finalUid)) || sendFlag == 1;
                    String text = MsgCodec.decode(blob);
                    if (text == null) text = "";
                    if (blob == null && text.isEmpty()) continue;   // 无内容的占位行

                    String sender;
                    if (mine) sender = "我";
                    else if (ch.group) {
                        String nm = suid == null ? null : nameByUid.get(suid);
                        if ((nm == null || nm.isEmpty()) && snap != null && !snap.isEmpty()) nm = snap;
                        if (nm == null || nm.isEmpty()) nm = suid == null ? String.valueOf(uin) : suid;
                        sender = nm;
                    } else sender = ch.name;

                    cacheW.write(ts + "\t" + tsv(sender) + "\t" + tsv(text) + "\n");
                    n++;
                }
                c.close();
                cached += n;
            } catch (Throwable t) {
                Log.w(TAG, "write cache failed: " + ch.id, t);
            } finally {
                try { cacheOs.close(); } catch (Throwable ignored) {}
            }
        }
        ExportUi.progress(97);
        ExportUi.log("写入会话索引 …");
        ExportUi.detail("④ 写入查看索引");
        boolean idxOk = writeChatsIndex(ctx, all);
        try { db.close(); } catch (Throwable ignored) {}
        deleteTree(work);
        ExportUi.progress(100);
        ExportUi.log("同步完成 · " + cached + " 条消息");
        if (idxOk && cachedErr == 0) {
            return "已同步 " + all.size() + " 个会话、" + cached + " 条消息";
        }
        String why = !idxOk ? "索引写入失败" : (cachedErr + " 个会话写入失败");
        return "同步未完成：" + why + "，请先打开本 App 再同步";
    }

    private static String exportOnce(Context ctx, ExportConfig cfg) throws Exception {
        File files = ctx.getFilesDir();
        // ---- 账号 uid ----
        String uid = null, selfUin = null;
        File[] ufs = new File(files, "uid").listFiles();
        if (ufs != null) {
            for (File f : ufs) {
                String n = f.getName();
                int k = n.indexOf("###");
                if (k > 0) {
                    selfUin = n.substring(0, k);
                    uid = n.substring(k + 3);
                    break;
                }
            }
        }
        if (uid == null) throw new IOException("找不到账号 uid（files/uid）");

        String uidHash = DbCrypto.md5Hex(uid);
        String pathHash = DbCrypto.md5Hex(uidHash + "nt_kernel");
        File dbDir = new File(new File(new File(files.getParentFile(), "databases"), "nt_db"),
                "nt_qq_" + pathHash);
        File ntMsg = new File(dbDir, "nt_msg.db");
        if (!ntMsg.exists()) throw new IOException("找不到 nt_msg.db");

        File work = new File(ctx.getCacheDir(), "timchat");
        deleteTree(work);
        if (!work.mkdirs()) throw new IOException("无法创建临时目录");
        File plainMsg = new File(work, "msg.db");

        long t0 = System.currentTimeMillis();
        ExportUi.progress(2);
        ExportUi.log("解密 nt_msg.db …");
        ExportUi.detail("① 解密数据库");
        DbCrypto.decrypt(ntMsg, plainMsg, uidHash);
        Log.i(TAG, "decrypted in " + (System.currentTimeMillis() - t0) + "ms");
        ExportUi.progress(8);
        ExportUi.log("解密完成 · " + (System.currentTimeMillis() - t0) + "ms");

        // ---- 名字表 ----
        final HashMap<String, String> nameByUid = new HashMap<>();
        File prof = new File(dbDir, "profile_info.db");
        if (prof.exists()) {
            try {
                File pp = new File(work, "profile.db");
                DbCrypto.decrypt(prof, pp, uidHash);
                SQLiteDatabase pdb = SQLiteDatabase.openDatabase(pp.getAbsolutePath(), null,
                        SQLiteDatabase.OPEN_READONLY);
                Cursor c = pdb.rawQuery("SELECT [1000],[1002],[20002],[20009] FROM profile_info_v6", null);
                while (c.moveToNext()) {
                    String u = c.getString(0);
                    String uin = c.isNull(1) ? "" : String.valueOf(c.getLong(1));
                    String nick = c.getString(2);
                    String remark = c.getString(3);
                    String nm = (remark != null && !remark.trim().isEmpty()) ? remark : nick;
                    if (u != null && nm != null && !nm.isEmpty()) nameByUid.put(u, nm);
                }
                c.close();
                pdb.close();
                pp.delete();
            } catch (Throwable t) {
                Log.w(TAG, "profile db failed", t);
            }
        }

        final HashMap<String, String> groupName = new HashMap<>();
        File gdb = new File(dbDir, "group_info.db");
        if (gdb.exists()) {
            try {
                File gp = new File(work, "group.db");
                DbCrypto.decrypt(gdb, gp, uidHash);
                SQLiteDatabase g = SQLiteDatabase.openDatabase(gp.getAbsolutePath(), null,
                        SQLiteDatabase.OPEN_READONLY);
                Cursor c = g.rawQuery("SELECT [60001],[60007] FROM group_list", null);
                while (c.moveToNext()) {
                    String uin = c.isNull(0) ? null : String.valueOf(c.getLong(0));
                    String nm = c.getString(1);
                    if (uin != null) groupName.put(uin, nm == null ? "" : nm);
                }
                c.close();
                try {
                    Cursor ti = g.rawQuery("PRAGMA table_info(group_list)", null);
                    StringBuilder cols = new StringBuilder();
                    while (ti.moveToNext()) cols.append(ti.getString(1)).append(',');
                    ti.close();
                    Log.i(TAG, "group_list cols=" + cols + " rows=" + groupName.size() + " has877=" + groupName.containsKey("87709706"));
                } catch (Throwable ignored) {}
                g.close();
                gp.delete();
            } catch (Throwable t) {
                Log.w(TAG, "group db failed", t);
            }
        }

        SQLiteDatabase db = SQLiteDatabase.openDatabase(plainMsg.getAbsolutePath(), null,
                SQLiteDatabase.OPEN_READONLY);
        if (!quickCheck(db)) {
            try { db.close(); } catch (Throwable ignored) {}
            throw new android.database.sqlite.SQLiteDatabaseCorruptException("quick_check failed (torn page)");
        }

        ArrayList<Chat> all = new ArrayList<>();
        String finalUid = uid, finalSelfUin = selfUin;
        collectChats(db, "c2c_msg_table", false, all, nameByUid, groupName, finalSelfUin, finalUid);
        collectChats(db, "group_msg_table", true, all, nameByUid, groupName, finalSelfUin, finalUid);
        all.sort((a, b) -> Long.compare(b.maxT, a.maxT));
        ExportUi.progress(12);
        ExportUi.log("会话 " + all.size() + " 个 · 扫描消息…");
        ExportUi.detail("② 扫描会话列表 · " + all.size() + " 个");

        // 预览（最后一条消息文本）—— 仅给查看缓存用
        for (Chat ch : all) {
            try {
                Cursor c = db.rawQuery("SELECT [40800] FROM " + (ch.group ? "group_msg_table" : "c2c_msg_table")
                        + " WHERE [40021]=? AND [40800] IS NOT NULL ORDER BY [40050] DESC, [40001] DESC LIMIT 1",
                        new String[]{ch.id});
                if (c.moveToFirst()) {
                    String tx = MsgCodec.decode(c.getBlob(0));
                    if (tx != null) ch.preview = tx.replace('\n', ' ');
                }
                c.close();
            } catch (Throwable ignored) {}
            if (ch.preview == null) ch.preview = "";
            if (ch.preview.length() > 60) ch.preview = ch.preview.substring(0, 60) + "…";
        }

        // ---- 要导出的会话 ----
        ArrayList<Chat> sel = new ArrayList<>();
        long selMsgs = 0;
        for (Chat ch : all) {
            if (cfg.chatIds == null || cfg.chatIds.contains(ch.id)) sel.add(ch);
        }
        try {
            StringBuilder sb = new StringBuilder();
            for (Chat ch : sel) sb.append(ch.id).append('=').append(ch.name).append(';');
            Log.i(TAG, "sel chats: " + sb);
        } catch (Throwable ignored) {}
        // 时间预筛选（会话级别）
        if (cfg.from > 0 || cfg.to > 0) {
            ArrayList<Chat> f = new ArrayList<>();
            for (Chat ch : sel) {
                if (cfg.to > 0 && ch.minT > cfg.to) continue;
                if (cfg.from > 0 && ch.maxT < cfg.from) continue;
                f.add(ch);
            }
            sel = f;
        }

        // ---- 增量导出水位（上次导出到的位置）----
        // 存在 TIM 自己的 SharedPreferences 里（导出器跑在 TIM 进程内）
        File wmFile = new File(ctx.getFilesDir(), "timchat_wm.json");
        HashMap<String, Long> wmId = new HashMap<>();     // chatId -> 上次导出到的最大 msgId
        HashMap<String, Long> wmTs = new HashMap<>();     // chatId -> 上次导出到的最大时间
        if (cfg.incremental) {
            try {
                JSONObject st = new JSONObject(wmFile.exists() ? readText(wmFile) : "{}");
                for (Iterator<String> it = st.keys(); it.hasNext(); ) {
                    String k = it.next();
                    JSONArray a = st.optJSONArray(k);
                    if (a != null && a.length() >= 2) {
                        wmId.put(k, a.optLong(0, 0));
                        wmTs.put(k, a.optLong(1, 0));
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "read watermark failed", t);
            }
        }
        boolean incrActive = cfg.incremental && !wmId.isEmpty();

        // ---- 媒体解析器（只在勾选「同时导出媒体」时才建索引）----
        MediaResolver media = cfg.media ? new MediaResolver(ctx, uid, uidHash, dbDir, selfUin) : null;
        NtMedia nt = cfg.media ? new NtMedia(ctx) : null;
        int mediaCopied = 0, mediaMissed = 0, mediaSeq = 0, mediaOnline = 0, ntOnline = 0;
        HashMap<String, String> mediaDedup = new HashMap<>();   // md5 -> 已复制的相对路径

        // ---- 输出目录（临时）----
        // 每次导出前清空：上一次导出留下、本次没选的格式（如上次的 txt）不能被当成本次产物再上传/显示
        File outDir = new File(work, "out");
        deleteTree(outDir);
        if (!outDir.mkdirs()) throw new IOException("无法创建输出目录");

        boolean wantTxt = cfg.formats.contains("txt");
        boolean wantMd = cfg.formats.contains("md");
        boolean wantHtml = cfg.formats.contains("html");
        boolean wantJson = cfg.formats.contains("json");
        boolean wantJsonl = cfg.formats.contains("jsonl");
        boolean wantCsv = cfg.formats.contains("csv");
        File mediaDir = null;
        if (cfg.media) {
            mediaDir = new File(outDir, MEDIA_DIR);
            mediaDir.mkdirs();
        }
        // 媒体索引（模块 App 的「导出内容」页读）：
        // ts 	 chat 	 chatId 	 sender 	 kind 	 rel 	 missing 	 size 	 dur 	 w 	 h 	 name 	 mine
        Writer wMedia = null;
        try {
            if (cfg.media) {
                wMedia = new BufferedWriter(new OutputStreamWriter(
                        ctx.getContentResolver().openOutputStream(
                                Uri.parse("content://" + VIEW_AUTH + "/media.tsv"), "w"),
                        StandardCharsets.UTF_8), 1 << 16);
            }
        } catch (Throwable t) {
            Log.w(TAG, "open media.tsv failed", t);
            wMedia = null;
        }
        long mediaIndexed = 0;

        SimpleDateFormat dayF = new SimpleDateFormat("yyyy.MM.dd", Locale.CHINA);
        SimpleDateFormat timeF = new SimpleDateFormat("HH:mm:ss", Locale.CHINA);
        SimpleDateFormat fullF = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA);

        // ---- 合并格式的 writer ----
        Writer wMd = null, wJson = null, wJsonl = null, wCsv = null, wHtml = null, wHtmlChat = null;
        try {
            if (wantMd) wMd = newWriter(new File(outDir, "TIMChatExport.md"));
            if (wantJson) { wJson = newWriter(new File(outDir, "TIMChatExport.json")); wJson.write("[\n"); }
            if (wantJsonl) wJsonl = newWriter(new File(outDir, "TIMChatExport.jsonl"));
            if (wantCsv) { wCsv = newWriter(new File(outDir, "TIMChatExport.csv")); wCsv.write('\uFEFF' + "chat,chat_id,time,sender,type,text\n"); }
            File chatsDir = null;
            if (wantTxt || wantHtml) { chatsDir = new File(outDir, "chats"); chatsDir.mkdirs(); }
            if (wantHtml) {
                if (sel.size() == 1) {
                    // 只导出一个会话：TIMChatExport.html 直接就是这个会话的聊天页（不再经过「会话卡片」首页），
                    // 避免首页列出一堆点了没用的别的会话
                } else {
                    wHtml = newWriter(new File(outDir, "TIMChatExport.html"));
                    // 首页只放会话卡片（链接到 chats/xx.html），不再内嵌全部消息 → 秒开
                    StringBuilder nav = new StringBuilder();
                    int seq = 0;
                    for (Chat ch : all) {
                        seq++;
                        if (!sel.contains(ch)) continue;
                        String range = shortRange(ch.minT, ch.maxT);
                        String fn = String.format(Locale.US, "%02d_%s.p1.html", seq, safeName(ch.name));
                        String[] c = avatarColor(ch.name, ch.group);
                        nav.append("<a class=\"chatcard\" href=\"chats/").append(escHtml(fn)).append("\">")
                           .append("<span class=\"cc-av\" style=\"background:linear-gradient(140deg,").append(c[0]).append(",").append(c[1]).append(")\">")
                           .append(escHtml(firstChar(ch.name))).append("</span>")
                           .append("<span class=\"cc-mid\"><span class=\"cc-name\">").append(escHtml(ch.name)).append("</span>")
                           .append("<span class=\"cc-sub\">").append(ch.group ? "群聊" : "私聊").append(" · ").append(ch.count).append(" 条 · ")
                           .append(escHtml(range)).append("</span></span><span class=\"cc-go\">›</span></a>");
                    }
                    wHtml.write(htmlHead(fullF.format(new Date()), sel.size(), nav.toString()));
                }
            }
            boolean htmlOneChat = wantHtml && sel.size() == 1;
            htmlMediaPrefix = htmlOneChat ? "" : "../";

            if (wMd != null) {
                wMd.write("# TIM 聊天记录\n\n导出时间：" + fullF.format(new Date()) + "\n\n"
                        + "会话 " + sel.size() + " 个\n\n---\n\n");
            }

            boolean firstJson = true;
            int chatSeq = 0, fileSeq = 0;
            // 导出 + 查看缓存一起：不管选没选，都写查看缓存
            long cached = 0;
            String firstCacheErr = null;
            int chatIdx = 0, chatTotal = Math.max(1, all.size());
            final int HTML_CHUNK = 3000;   // 每页 3000 条（打开秒开）；筛选词/日期跨页保持
            ExportUi.progress(15);
            ExportUi.log(cfg.media ? "逐会话导出 + 媒体解析 …" : "逐会话导出 …");

            // ---- 不再用 QQ 图床 md5 直链补图（已 404），改为逐条消息时走 TIM 内核下载 ----
            // prefetchImages(ctx, db, media, all, sel, cfg);
            ExportUi.detail("③ 逐会话导出 · 0/" + chatTotal);
            long lastLogAt = 0;
            for (Chat ch : all) {
                boolean picked = sel.contains(ch);
                chatSeq++;
                chatIdx++;
                if ((chatIdx & 3) == 0 || chatIdx == chatTotal) {
                    int pct = 15 + (int) (80L * chatIdx / chatTotal);
                    ExportUi.progress(pct);
                    long nowL = System.currentTimeMillis();
                    if (nowL - lastLogAt > 400 || chatIdx == chatTotal) {
                        lastLogAt = nowL;
                        ExportUi.log("会话 " + chatIdx + "/" + chatTotal
                                + " · " + escTerm(ch.name) + " · " + ch.count + " 条");
                        ExportUi.detail("③ 会话 " + chatIdx + "/" + chatTotal + " · " + ch.count + " 条");
                    }
                }
                String cacheUri = "content://" + VIEW_AUTH + "/chat/" + Uri.encode(ch.id);

                Cursor c = null;
                Writer wTxt = null;
                OutputStream cacheOs = null;
                try {
                    boolean willExport = picked;
                    String hBase = null, hRange = null, hDay = null;
                    int hPart = 0, hRows = 0, hTotal = 0;
                    if (willExport) {
                        if (wMd != null) {
                            wMd.write("\n## " + escMd(ch.name) + "（" + (ch.group ? "群聊" : "私聊") + " · " + ch.count + " 条）\n\n");
                        }
                        if (wHtml != null || htmlOneChat) {
                            String range = shortRange(ch.minT, ch.maxT);
                            hBase = String.format(Locale.US, "%02d_%s", chatSeq, safeName(ch.name));
                            hPart = 0; hRows = 0;
                            hTotal = htmlOneChat ? 1 : Math.max(1, (int) ((ch.count + HTML_CHUNK - 1) / HTML_CHUNK));
                            hRange = range;
                        }
                        if (wantTxt) {
                            fileSeq++;
                            String fn = String.format(Locale.US, "%02d_%s.txt", fileSeq, safeName(ch.name));
                            wTxt = newWriter(new File(chatsDir, fn));
                            wTxt.write("════════════════════════════════\n 和「" + ch.name + "」的聊天记录\n 共 "
                                    + ch.count + " 条 · " + (ch.minT > 0 ? dayF.format(new Date(ch.minT * 1000L)) : "—")
                                    + " ~ " + dayF.format(new Date(ch.maxT * 1000L)) + "\n════════════════════════════════\n");
                        }
                    }

                    // 查看缓存输出流（失败不影响导出）
                    {
                        try {
                            cacheOs = ctx.getContentResolver().openOutputStream(Uri.parse(cacheUri), "w");
                        } catch (Throwable t) {
                            if (firstCacheErr == null) firstCacheErr = t.toString();
                            cacheOs = null;
                        }
                    }
                    Writer cacheW = cacheOs == null ? null : new BufferedWriter(
                            new OutputStreamWriter(cacheOs, StandardCharsets.UTF_8), 1 << 16);

                    String table = ch.group ? "group_msg_table" : "c2c_msg_table";
                    c = db.rawQuery("SELECT [40001],[40020],[40050],[40040],[40093],[40800],[40030] FROM "
                            + table + " WHERE [40021]=? ORDER BY [40050] ASC, [40001] ASC", new String[]{ch.id});
                    String lastDay = null;
                    long chatExported = 0;
                    long wmMid = incrActive ? (wmId.containsKey(ch.id) ? wmId.get(ch.id) : 0) : 0;
                    long wmTsV = incrActive ? (wmTs.containsKey(ch.id) ? wmTs.get(ch.id) : 0) : 0;
                    boolean incrHasWatermark = incrActive && (wmMid > 0 || wmTsV > 0);
                    long newMaxId = 0, newMaxTs = 0;
                    while (c.moveToNext()) {
                        long mid = c.getLong(0);
                        String suid = c.getString(1);
                        long ts = c.getLong(2);
                        int sendFlag = c.getInt(3);
                        String snap = c.getString(4);
                        byte[] blob = c.isNull(5) ? null : c.getBlob(5);
                        long uin = c.isNull(6) ? 0 : c.getLong(6);

                        boolean mine = (suid != null && suid.equals(finalUid)) || sendFlag == 1;
                        String text = MsgCodec.decode(blob);
                        if (text == null) text = "";
                        if (blob == null && text.isEmpty()) continue;   // 无内容的占位行

                        String sender;
                        if (mine) sender = "我";
                        else if (ch.group) {
                            String nm = suid == null ? null : nameByUid.get(suid);
                            if ((nm == null || nm.isEmpty()) && snap != null && !snap.isEmpty()) nm = snap;
                            if (nm == null || nm.isEmpty()) nm = suid == null ? String.valueOf(uin) : suid;
                            sender = nm;
                        } else sender = ch.name;

                        String cat = MsgCodec.category(blob);

                        // 应用内查看缓存（全量）
                        if (cacheW != null) {
                            cacheW.write(ts + "\t" + tsv(sender) + "\t" + tsv(text) + "\n");
                            cached++;
                        }

                        if (!picked) continue;
                        if (cfg.from > 0 && ts < cfg.from) continue;
                        if (cfg.to > 0 && ts > cfg.to) continue;
                        if (!cfg.allow(cat)) continue;
                        // 增量：上次导出过的（时间更早，或同一秒但 id 更小）不再重复导出
                        if (incrHasWatermark) {
                            if (ts < wmTsV) continue;
                            if (ts == wmTsV && mid <= wmMid) continue;
                        }

                        String day = ts > 0 ? dayF.format(new Date(ts * 1000L)) : "时间未知";
                        String time = ts > 0 ? timeF.format(new Date(ts * 1000L)) : "--:--:--";
                        if (!day.equals(lastDay)) {
                            if (wTxt != null) wTxt.write("\n——— " + day + " ———\n");
                            if (wMd != null) wMd.write("\n### " + day + "\n\n");

                            lastDay = day;
                        }

                        // ---- 媒体附件（勾选「同时导出媒体」时）----
                        String htmlMedia = "";      // 追加在 HTML 气泡里的内容
                        String extraNote = "";      // 附加在 TXT/MD 文本后的说明
                        String mediaRel = null;     // 相对导出目录的媒体路径（json 用）
                        if (cfg.media && blob != null) {
                            Pb.Msg wm = Pb.parse(blob);
                            List<byte[]> subs = wm.bins(40800);
                            for (byte[] sv : subs) {
                                Pb.Msg sm = Pb.parse(sv);
                                int mt = (int) sm.num(45002, -1);
                                if (mt != 2 && mt != 3 && mt != 4 && mt != 5) continue;
                                MediaResolver.Media md = media.resolve(sm, mt, ts);
                                // 本地没有：让 TIM 内核（QQNT，带 rkey）替我们下载这条消息的媒体
                                // （图片 md5 直链已失效：gchat.qpic.cn 返回 404，必须走内核）
                                if ((md.file == null || !md.file.exists()) && !cfg.offlineMedia && nt != null) {
                                    try {
                                        File of = nt.download(ch.id, ch.group, mid, mt, md.md5hex, md.name);
                                        if (of != null && of.exists() && of.length() > 0) {
                                            md.file = of; md.online = true; md.missing = null; ntOnline++;
                                            if (md.size <= 0) md.size = of.length();
                                        }
                                    } catch (Throwable ignored) {}
                                }
                                if (md.file != null && md.file.exists() && md.file.length() > 0) {
                                    try {
                                        // 去重：同一张图/同一个文件在多条消息里重复出现，只复制一份
                                        String key = md.kind + "|" + md.file.getAbsolutePath()
                                                + "|" + md.file.length();
                                        String rel = mediaDedup.get(key);
                                        if (rel != null && new File(outDir, rel).exists()) {
                                            // 已复制过：直接引用，不重复 I/O
                                            mediaRel = rel;
                                            String playRel = md.kind.equals("voice") ? voiceRel(ctx, outDir, rel) : rel;
                                            if (md.kind.equals("image")) {
                                                htmlMedia += "<img loading=\"lazy\" src=\"" + escHtml(htmlSrc(rel)) + "\" alt=\"图片\">";
                                            } else if (md.kind.equals("video")) {
                                                htmlMedia += videoBlock(outDir, rel, md.width, md.height);
                                            } else if (md.kind.equals("voice")) {
                                                htmlMedia += "<audio controls preload=\"metadata\" src=\"" + escHtml(htmlSrc(playRel)) + "\"></audio>";
                                            } else {
                                                htmlMedia += "<a class=\"filelink\" href=\"" + escHtml(htmlSrc(rel)) + "\" download>📎 "
                                                        + escHtml(md.name == null ? "文件" : md.name) + "</a>";
                                            }
                                            extraNote += " [" + md.kind + ": " + rel + "]";
                                            if (wMedia != null) {
                                                wMedia.write(mediaLine(ch.name, ch.id, ts, sender, md, playRel, false, mine));
                                                mediaIndexed++;
                                            }
                                            continue;
                                        }
                                        rel = mediaRelPath(md, mid, mediaSeq++);
                                        if ((mediaCopied & 31) == 0) {
                                            ExportUi.log("媒体 " + mediaCopied + " 个 · " + md.kind
                                                    + " · " + md.file.getName());
                                        }
                                        File dst = new File(outDir, rel);
                                        MediaResolver.copy(md.file, dst);
                                        mediaDedup.put(key, rel);
                                        mediaRel = rel;
                                        mediaCopied++;
                                        String playRel2 = md.kind.equals("voice") ? voiceRel(ctx, outDir, rel) : rel;
                                        if (wMedia != null) {
                                            wMedia.write(mediaLine(ch.name, ch.id, ts, sender, md, playRel2, false, mine));
                                            mediaIndexed++;
                                        }
                                        if (md.thumb != null && md.thumb.exists() && md.thumb.length() > 0) {
                                            String trel = rel + ".thumb.jpg";
                                            MediaResolver.copy(md.thumb, new File(outDir, trel));
                                            if (md.kind.equals("video")) {
                                                htmlMedia += videoBlock(outDir, rel, md.width, md.height);
                                            }
                                        } else if (md.kind.equals("image")) {
                                            htmlMedia += "<img loading=\"lazy\" src=\"" + escHtml(htmlSrc(rel)) + "\" alt=\"图片\">";
                                        } else if (md.kind.equals("video")) {
                                            htmlMedia += videoBlock(outDir, rel, md.width, md.height);
                                        } else if (md.kind.equals("voice")) {
                                            htmlMedia += "<audio controls preload=\"metadata\" src=\"" + escHtml(htmlSrc(playRel2)) + "\"></audio>";
                                        } else if (md.kind.equals("file")) {
                                            htmlMedia += "<a class=\"filelink\" href=\"" + escHtml(htmlSrc(rel)) + "\" download>📎 "
                                                    + escHtml(md.name == null ? "文件" : md.name) + "</a>";
                                        }
                                        extraNote += " [" + md.kind + ": " + rel + "]";
                                    } catch (Throwable t) {
                                        Log.w(TAG, "copy media failed: " + md.file, t);
                                        mediaMissed++;
                                    }
                                } else {
                                    mediaMissed++;
                                    if (wMedia != null) {
                                        wMedia.write(mediaLine(ch.name, ch.id, ts, sender, md, "", true, mine));
                                        mediaIndexed++;
                                    }
                                }
                            }
                        }

                        if (wTxt != null) wTxt.write(time + "  " + sender + "：" + text.replace("\n", "\n        ") + extraNote + "\n");
                        if (wMd != null) wMd.write("- `" + time + "` **" + escMd(sender) + "**：" + escMd(text).replace("\n", "  \n  ") + extraNote + "\n");
                        if ((wHtml != null || htmlOneChat) && picked) {
                            if (wHtmlChat == null || (!htmlOneChat && hRows >= HTML_CHUNK)) {
                                if (wHtmlChat != null) { wHtmlChat.write(htmlChatTail()); wHtmlChat.close(); wHtmlChat = null; }
                                hPart++; hRows = 0;
                                if (htmlOneChat) {
                                    // 单会话导出：直接写进根目录的 TIMChatExport.html（不分页）
                                    wHtmlChat = newWriter(new File(outDir, "TIMChatExport.html"));
                                    wHtmlChat.write(htmlChatHead(ch.name, ch.group, (int) ch.count, hRange,
                                            null, 1, 1, hBase));
                                } else {
                                    String hfn = hTotal > 1 ? hBase + ".p" + hPart + ".html" : hBase + ".html";
                                    wHtmlChat = newWriter(new File(chatsDir, hfn));
                                    wHtmlChat.write(htmlChatHead(ch.name, ch.group, (int) ch.count, hRange,
                                            "../TIMChatExport.html", hPart, hTotal, hBase));
                                }
                                hDay = null;   // 新的一页重新写日期分隔
                            }
                            if (!day.equals(hDay)) {
                                wHtmlChat.write("<div class=\"day\" data-dd=\"" + day + "\">" + day + "</div>");
                                hDay = day;
                            }
                            // 媒体消息（图片/视频/语音）：气泡里只放媒体本体，不再显示 [图片] / [语音 3″] 这些占位文字
                            String bubbleText = text;
                            boolean mediaOnly = !htmlMedia.isEmpty() && "media".equals(cat)
                                    && (bubbleText.equals("[图片]") || bubbleText.equals("[视频]") || bubbleText.startsWith("[语音"));
                            if (mediaOnly) bubbleText = "";
                            wHtmlChat.write("<div class=\"row" + (mine ? " me" : "") + "\" data-d=\"" + day + "\"><div class=\"meta\"><b>"
                                    + escHtml(sender) + "</b><span>" + time + "</span></div><div class=\"bubble\">"
                                    + (bubbleText.isEmpty() ? "" : escHtml(bubbleText).replace("\n", "<br>")) + htmlMedia + "</div></div>");
                            hRows++;
                        }
                        if (wJson != null || wJsonl != null) {
                            String jo = "{\"chat\":\"" + jesc(ch.name) + "\",\"chatId\":\"" + jesc(ch.id) + "\",\"group\":" + ch.group
                                    + ",\"id\":\"" + mid + "\",\"time\":" + ts + ",\"sender\":\"" + jesc(sender)
                                    + "\",\"category\":\"" + cat + "\",\"text\":\"" + jesc(text) + "\""
                                    + (mediaRel == null ? "" : ",\"media\":\"" + jesc(mediaRel) + "\"") + "}";
                            if (wJson != null) { if (!firstJson) wJson.write(",\n"); wJson.write(jo); firstJson = false; }
                            if (wJsonl != null) wJsonl.write(jo + "\n");
                        }
                        if (wCsv != null) {
                            wCsv.write(csv(ch.name) + "," + csv(ch.id) + "," + csv(fullF.format(new Date(ts * 1000L)))
                                    + "," + csv(sender) + "," + csv(cat) + "," + csv(text) + "\n");
                        }
                        chatExported++;
                        if (mid > newMaxId) newMaxId = mid;
                        if (ts > newMaxTs) newMaxTs = ts;
                    }
                    if (cacheW != null) cacheW.close();
                    if (wTxt != null) {
                        if (picked) wTxt.write("\n—— 本次导出 " + chatExported + " 条 ——\n");
                        wTxt.close();
                    }
                    if (wHtmlChat != null) { wHtmlChat.write(htmlChatTail()); wHtmlChat.close(); wHtmlChat = null; }
                    hPart = 0; hTotal = 0; hRows = 0; hBase = null;
                    if (picked) { selMsgs += chatExported; }
                    // 增量水位：记录这个会话导出到的最大 (msgId, ts)
                    if (cfg.incremental && picked && (newMaxId > 0 || newMaxTs > 0)) {
                        long oldId = wmId.containsKey(ch.id) ? wmId.get(ch.id) : 0;
                        long oldTs = wmTs.containsKey(ch.id) ? wmTs.get(ch.id) : 0;
                        if (newMaxTs > oldTs || (newMaxTs == oldTs && newMaxId > oldId)) {
                            wmId.put(ch.id, newMaxId);
                            wmTs.put(ch.id, newMaxTs);
                        }
                    }
                } finally {
                    if (c != null) try { c.close(); } catch (Throwable ignored) {}
                    if (wTxt != null) try { wTxt.close(); } catch (Throwable ignored) {}
                }
            }

            // ---- 收尾：关闭合并格式 ----
            if (wMd != null) wMd.close();
            if (wJson != null) { wJson.write("\n]\n"); wJson.close(); }
            if (wJsonl != null) wJsonl.close();
            if (wCsv != null) wCsv.close();
            if (wHtml != null) { wHtml.write(htmlIndexTail()); wHtml.close(); }

            ExportUi.progress(96);
            ExportUi.log("写入会话索引 …");
        ExportUi.detail("④ 写入查看索引");
            if (wMedia != null) {
                try { wMedia.close(); } catch (Throwable ignored) {}
                wMedia = null;
            }
            // ---- 写入 应用内查看 的会话索引 ----
            writeChatsIndex(ctx, all);

            // ---- 保存增量水位（只有勾选增量导出时才更新）----
            if (cfg.incremental) {
                try {
                    JSONObject st = new JSONObject();
                    for (String k : wmId.keySet()) {
                        JSONArray a = new JSONArray();
                        a.put(wmId.get(k));
                        a.put(wmTs.get(k));
                        st.put(k, a);
                    }
                    writeText(wmFile, st.toString());
                    Log.i(TAG, "watermark saved: " + wmId.size() + " chats");
                } catch (Throwable t) {
                    Log.w(TAG, "save watermark failed", t);
                }
            }

            // ---- 增量：把本次新生成的内容合并进已有的导出文件 ----
            // 做法：先从 MediaStore 读回上次的 TIMChatExport.*（只读），和本次临时文件合并，
            // 再按普通全量流程上传覆盖。这样「不再清空重来」，旧消息都还在。
            if (incrActive) {
                Log.i(TAG, "incremental merge start");
                try {
                    mergeOldExports(ctx, outDir, cfg);
                    Log.i(TAG, "incremental merge done");
                } catch (Throwable t) {
                    Log.w(TAG, "merge old exports failed", t);
                }
            }

            // ---- 上传到 Downloads ----
            ArrayList<File> produced = new ArrayList<>();
            collectFiles(outDir, outDir, produced);
            int uploaded = 0;
            ExportUi.progress(98);
            ExportUi.log("写入 Download/TIMChatExport · " + produced.size() + " 个文件");
            ExportUi.detail("⑤ 写入 Download · " + produced.size() + " 文件");

            // 媒体文件数量很大时逐个 MediaStore insert 会非常慢（几千次 Binder 调用），
            // 这时把 media/ 单独打成一个 zip 上传（1 次 insert），HTML 里仍然按相对路径引用，
            // 用户解压 zip 后 HTML 就能直接显示图片。
            boolean mediaZip = false;
            ArrayList<File> toUpload = new ArrayList<>();
            File mediaZipFile = null;
            int mediaFileCount = 0;
            for (File f : produced) {
                if (f.getAbsolutePath().contains(File.separator + MEDIA_DIR + File.separator)) mediaFileCount++;
            }
            if (mediaFileCount > 1500 && !cfg.zip) {
                mediaZip = true;
                ExportUi.log("媒体 " + mediaFileCount + " 个 → 打包成 zip");
                mediaZipFile = new File(work, "TIMChatExport-media.zip");
                zipMediaDir(outDir, mediaZipFile);
                for (File f : produced) {
                    if (!f.getAbsolutePath().contains(File.separator + MEDIA_DIR + File.separator)) toUpload.add(f);
                }
            } else {
                toUpload = produced;
            }

            // 不论是否勾选「打包 zip」：散文件（html + media/**）一律写进 Download/TIMChatExport/
            // （App 内的 HTML 查看器读的就是这份；zip 只是额外再打一个压缩包）
            {
                // 在 media/ 放 .nomedia：让系统相册/媒体库不索引导出的图片/视频/语音（文件仍保存在 Download/TIMChatExport/media）
                try {
                    File nm = new File(work, ".nomedia");
                    if (!nm.exists()) { java.io.FileOutputStream fo = new java.io.FileOutputStream(nm); fo.close(); }
                    upload(ctx, REL + "media/", ".nomedia", "application/octet-stream", nm);
                } catch (Throwable ignored) {}
                int upTotal = Math.max(1, toUpload.size());
                int upIdx = 0;
                for (File f : toUpload) {
                    String rel = f.getParentFile().getAbsolutePath().substring(outDir.getAbsolutePath().length());
                    rel = rel.replace('\\', '/');
                    if (rel.startsWith("/")) rel = rel.substring(1);
                    String mime = mimeOf(f.getName());
                    // 媒体（media/**）用 octet-stream 写入 MediaStore：media_type=0 → 不进系统相册/媒体库；
                    // 文件扩展名不变（.jpg/.mp4/...），WebView / 浏览器按扩展名照常显示
                    if (rel.startsWith("media/") || rel.equals("media")) mime = "application/octet-stream";
                    upload(ctx, REL + (rel.isEmpty() ? "" : rel + "/"), f.getName(), mime, f);
                    uploaded++;
                    upIdx++;
                    if ((upIdx & 15) == 0 || upIdx == upTotal) {
                        ExportUi.progress(98 + (int) (1L * upIdx / upTotal));
                        ExportUi.log("写入 " + upIdx + "/" + upTotal + " · " + f.getName());
                    }
                    ExportUi.detail("⑤ 写入 " + upIdx + "/" + upTotal + " · " + f.getName());
                }
                if (mediaZip && mediaZipFile != null) {
                    upload(ctx, REL, "TIMChatExport-media.zip", "application/zip", mediaZipFile);
                    uploaded++;
                    ExportUi.log("媒体 zip 已写入");
                }
                java.util.ArrayList<File> keepNames = new java.util.ArrayList<>(toUpload);
                if (cfg.zip && produced.size() > 0) {
                    File zipFile = new File(work, "TIMChatExport.zip");
                    zipDir(outDir, zipFile);
                    String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
                    String zipName = "TIMChatExport-" + stamp + ".zip";
                    upload(ctx, REL, zipName, "application/zip", zipFile);
                    uploaded++;
                    keepNames.add(new File(zipName));   // 只按名字参与保留判断，不会再次上传
                    ExportUi.log("打包 zip · " + zipName);
                }
                cleanupOldExcept(ctx, keepNames, mediaZip);
                cleanupTrashFiles(new File("/storage/emulated/0/Download/TIMChatExport"));
            }

            ExportUi.progress(100);
            ExportUi.log("完成 · " + selMsgs + " 条 · " + uploaded + " 个文件");
            ExportUi.detail("完成 · " + selMsgs + " 条 · " + uploaded + " 文件");
            writeViewExports(ctx, outDir);
            writeExportInfo(ctx, fullF.format(new Date()), sel.size(), selMsgs, mediaCopied, mediaMissed,
                    mediaIndexed, uploaded, cfg);
            db.close();
            plainMsg.delete();
            Log.i(TAG, "done chats=" + sel.size() + " msgs=" + selMsgs + " cached=" + cached
                    + " files=" + uploaded + " cacheErr=" + firstCacheErr
                    + " in " + (System.currentTimeMillis() - t0) + "ms");
            String mediaInfo = cfg.media ? "，媒体 " + mediaCopied + " 个"
                    + (ntOnline > 0 ? "（内核补 " + ntOnline + "）" : "")
                    + (mediaMissed > 0 ? "（" + mediaMissed + " 个缺失）" : "") : "";
            String incrInfo = cfg.incremental ? "，增量" : "";
            return "已导出 " + sel.size() + " 个会话、" + selMsgs + " 条消息" + incrInfo + mediaInfo
                    + "（" + uploaded + " 个文件）→ Download/TIMChatExport";
        } finally {
            try { if (wMd != null) wMd.close(); } catch (Throwable ignored) {}
            try { if (wJson != null) wJson.close(); } catch (Throwable ignored) {}
            try { if (wJsonl != null) wJsonl.close(); } catch (Throwable ignored) {}
            try { if (wCsv != null) wCsv.close(); } catch (Throwable ignored) {}
            try { if (wHtml != null) wHtml.close(); } catch (Throwable ignored) {}
            try { if (wHtmlChat != null) wHtmlChat.close(); } catch (Throwable ignored) {}
            try { if (wMedia != null) wMedia.close(); } catch (Throwable ignored) {}
            try { db.close(); } catch (Throwable ignored) {}
        }
    }

    // ============================================================
    // 会话 / 名字
    // ============================================================
    private static void collectChats(SQLiteDatabase db, String table, boolean group, ArrayList<Chat> out,
                                     HashMap<String, String> nameByUid, HashMap<String, String> groupName,
                                     String selfUin, String selfUid) {
        String sql = "SELECT [40021], COUNT(*), MIN(CASE WHEN [40050]>0 THEN [40050] END), MAX([40050]) FROM "
                + table + " GROUP BY [40021]";
        Cursor c = db.rawQuery(sql, null);
        while (c.moveToNext()) {
            Chat ch = new Chat();
            ch.id = c.getString(0);
            if (ch.id == null) continue;
            ch.count = c.getLong(1);
            ch.minT = c.isNull(2) ? 0 : c.getLong(2);
            ch.maxT = c.getLong(3);
            ch.group = group;
            if (group) {
                // 只列出还在群列表里的群：已解散 / 已退出的群不在 group_list 里，跳过（避免出现“没了的群”）
                if (!groupName.isEmpty() && !groupName.containsKey(ch.id)) continue;
                if (ch.id.equals(selfUin) || ch.id.equals(selfUid)) ch.name = "（我自己）";
                else {
                    String n = groupName.get(ch.id);
                    ch.name = (n == null || n.isEmpty()) ? ("群 " + ch.id) : n;
                }
            } else {
                String n = nameByUid.get(ch.id);
                ch.name = (n == null || n.isEmpty()) ? ch.id : n;
            }
            if (ch.count > 0) out.add(ch);
        }
        c.close();
    }

    /** 给应用内查看用：chats.tsv（id、group、name、count、minT、maxT、preview）。返回是否写入成功。 */
    private static boolean writeChatsIndex(Context ctx, ArrayList<Chat> all) {
        try (OutputStream os = ctx.getContentResolver().openOutputStream(
                Uri.parse("content://" + VIEW_AUTH + "/chats.tsv"), "w")) {
            if (os == null) return false;
            Writer w = new BufferedWriter(new OutputStreamWriter(os, StandardCharsets.UTF_8), 1 << 16);
            for (Chat ch : all) {
                w.write(ch.id + "\t" + (ch.group ? "1" : "0") + "\t" + tsv(ch.name) + "\t" + ch.count
                        + "\t" + ch.minT + "\t" + ch.maxT + "\t" + tsv(ch.preview == null ? "" : ch.preview) + "\n");
            }
            w.close();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "write chats index failed", t);
            return false;
        }
    }

    // ============================================================
    // 文件写出 / 上传 / 工具
    // ============================================================
    private static Writer newWriter(File f) throws IOException {
        return new BufferedWriter(new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8), 1 << 16);
    }

    private static String mimeOf(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".html")) return "text/html";
        if (n.endsWith(".json") || n.endsWith(".jsonl")) return "application/json";
        if (n.endsWith(".csv")) return "text/csv";
        if (n.endsWith(".md")) return "text/markdown";
        if (n.endsWith(".zip")) return "application/zip";
        if (n.endsWith(".txt")) return "text/plain";
        // 媒体附件：MIME 必须与扩展名一致，否则 MediaStore 会自动给文件名追加 .txt
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".bmp")) return "image/bmp";
        if (n.endsWith(".heic") || n.endsWith(".heif")) return "image/heic";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".mkv")) return "video/x-matroska";
        if (n.endsWith(".3gp")) return "video/3gpp";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".m4a") || n.endsWith(".aac")) return "audio/mp4";
        if (n.endsWith(".amr")) return "audio/amr";
        if (n.endsWith(".wav")) return "audio/wav";
        if (n.endsWith(".ogg") || n.endsWith(".opus")) return "audio/ogg";
        if (n.endsWith(".silk") || n.endsWith(".slk")) return "application/octet-stream";
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".apk")) return "application/vnd.android.package-archive";
        return "application/octet-stream";
    }

    private static void upload(Context ctx, String rel, String name, String mime, File src) throws IOException {
        // 先找已有同名记录：有就覆盖内容（避免 MediaStore 自动改名成 "xxx (1).html"）
        Uri existing = findMedia(ctx, rel, name);
        Log.i(TAG, "upload " + name + " existing=" + (existing != null));
        Uri u;
        if (existing != null) {
            u = existing;
            try {
                ContentValues up = new ContentValues();
                up.put(MediaStore.Downloads.IS_PENDING, 1);
                up.put(MediaStore.Downloads.MIME_TYPE, mime);   // 老记录也改成新 mime（媒体 → octet-stream 退出相册）
                ctx.getContentResolver().update(u, up, null, null);
            } catch (Throwable ignored) {}
        } else {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Downloads.DISPLAY_NAME, name);
            v.put(MediaStore.Downloads.RELATIVE_PATH, rel);
            v.put(MediaStore.Downloads.MIME_TYPE, mime);
            v.put(MediaStore.Downloads.IS_PENDING, 1);
            u = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (u == null) throw new IOException("MediaStore insert failed: " + name);
        }
        try (OutputStream os = ctx.getContentResolver().openOutputStream(u);
             BufferedInputStream in = new BufferedInputStream(new FileInputStream(src))) {
            if (os == null) throw new IOException("openOutputStream failed: " + name);
            OutputStream bo = new BufferedOutputStream(os, 1 << 16);
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            bo.flush();
            bo.close();
        } finally {
            try {
                ContentValues f = new ContentValues();
                f.put(MediaStore.Downloads.IS_PENDING, 0);
                ctx.getContentResolver().update(u, f, null, null);
            } catch (Throwable ignored) {}
        }
        saveOldCopy(ctx, rel, name, src);
    }

    /** 把本次导出内容存一份到 TIM files/timchat_last（供下次增量合并读取） */
    private static void saveOldCopy(Context ctx, String rel, String name, File src) {
        try {
            if (src == null || !src.exists()) return;
            File cf = oldCacheFile(ctx, name);
            MediaResolver.copy(src, cf);
        } catch (Throwable ignored) {}
    }

    /** 在 MediaStore 里找 Download/<rel>/<name> 的已有记录（覆盖用；找不到才 insert 新文件） */
    private static Uri findMedia(Context ctx, String rel, String name) {
        String r = rel == null ? "" : rel;
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Downloads._ID},
                    "relative_path = ? AND _display_name = ?",
                    new String[]{r, name}, null);
            if (c != null && c.moveToFirst()) {
                return android.content.ContentUris.withAppendedId(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0));
            }
            Log.i(TAG, "findMedia miss rel=[" + r + "] name=" + name
                    + " rows=" + (c == null ? -1 : c.getCount()));
        } catch (Throwable t) {
            Log.w(TAG, "findMedia ex rel=[" + r + "] name=" + name, t);
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        // 兜底：相对路径带/不带尾斜杠、或被系统改成 "Download/..." 前缀的写法都试一次
        try {
            String r2 = r.endsWith("/") ? r.substring(0, r.length() - 1) : r + "/";
            c = ctx.getContentResolver().query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Downloads._ID},
                    "_display_name = ? AND (relative_path = ? OR relative_path = ?)",
                    new String[]{name, r, r2}, null);
            if (c != null && c.moveToFirst()) {
                Log.i(TAG, "findMedia fallback hit rel=[" + r + "] name=" + name);
                return android.content.ContentUris.withAppendedId(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0));
            }
        } catch (Throwable t) {
            Log.w(TAG, "findMedia fallback ex", t);
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return null;
    }

    /** 清掉上次导出的文件（只清 Download/TIMChatExport/ 和 Download/TIMChatExport/**） */
    private static void cleanupOld(Context ctx) {
        try {
            int n = ctx.getContentResolver().delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "relative_path LIKE ? OR relative_path = ? OR relative_path = ?",
                    new String[]{"Download/TIMChatExport/%", "Download/TIMChatExport/", "Download/TIMChatExport"});
            Log.i(TAG, "cleanup old files: " + n);
        } catch (Throwable t) {
            Log.w(TAG, "cleanup failed", t);
        }
    }

    /**
     * 只清理「本次没有重写」的旧文件：先上传新文件再删旧的，避免中途失败导致导出全丢。
     * keep 里的文件（本次上传的）按 DISPLAY_NAME + RELATIVE_PATH 匹配保留。
     */
    private static void cleanupOldExcept(Context ctx, ArrayList<File> keep, boolean keepMediaZip) {
        try {
            java.util.HashSet<String> keepKeys = new java.util.HashSet<>();
            for (File f : keep) keepKeys.add(f.getName());
            if (keepMediaZip) keepKeys.add("TIMChatExport-media.zip");
            keepKeys.add(".nomedia");
            ArrayList<String> ids = new ArrayList<>();
            ArrayList<String> paths = new ArrayList<>();
            ArrayList<String> names = new ArrayList<>();
            Cursor c = ctx.getContentResolver().query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME,
                            MediaStore.Downloads.RELATIVE_PATH},
                    "relative_path LIKE ? OR relative_path = ? OR relative_path = ?",
                    new String[]{"Download/TIMChatExport/%", "Download/TIMChatExport/", "Download/TIMChatExport"}, null);
            if (c != null) {
                while (c.moveToNext()) {
                    String name = c.getString(1);
                    // 只保留本次产出且确实还在的文件（名字匹配 + 在 Download 里能查到）；其他（旧 html、旧 ts 残留）全清
                    if (name != null && keepKeys.contains(name)) continue;
                    ids.add(String.valueOf(c.getLong(0)));
                    String rp = c.getString(2);
                    if (name != null && rp != null) paths.add("/storage/emulated/0/" + rp + name);
                    names.add(name == null ? "" : name);
                }
                c.close();
            }
            if (!ids.isEmpty()) {
                // 先直接删磁盘文件。ColorOS 的 MediaStore.delete() 会把文件改名成 .trashed-xxx
                // （0 字节，保留 30 天）留在目录里，反复导出就攒一堆隐藏垃圾。
                // 直接 File.delete 成功后 MediaStore 记录也能清掉，不再产生 trash。
                int fileDel = 0;
                for (String p : paths) {
                    try {
                        File f = new File(p);
                        if (f.exists() && f.delete()) fileDel++;
                    } catch (Throwable ignored) {}
                }
                StringBuilder sb = new StringBuilder();
                for (String id : ids) {
                    if (sb.length() > 0) sb.append(',');
                    sb.append(id);
                }
                int n = 0;
                try {
                    n = ctx.getContentResolver().delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                            MediaStore.Downloads._ID + " IN (" + sb + ")", null);
                } catch (Throwable t) {
                    Log.w(TAG, "cleanupOldExcept resolver delete failed", t);
                }
                Log.i(TAG, "cleanup old (except kept): " + n + " (file del " + fileDel + "/" + ids.size() + ")");
            }
        } catch (Throwable t) {
            Log.w(TAG, "cleanupOldExcept failed", t);
        }
    }

    /**
     * MediaStore.delete() 在 Android 11+ 会把文件改名成 .trashed-xxx（0 字节）留在目录里，
     * 反复导出就攒一堆垃圾。这里直接把它们清掉（都是自己进程目录里的隐藏文件）。
     */
    private static void cleanupTrashFiles(File dir) {
        try {
            File[] fs = dir.listFiles();
            if (fs == null) return;
            int n = 0, fail = 0;
            for (File f : fs) {
                if (f.isDirectory()) { cleanupTrashFiles(f); continue; }
                String nm = f.getName();
                if (nm.startsWith(".trashed-") || nm.startsWith(".pending-")) {
                    if (f.delete()) n++;
                    else { fail++; if (fail <= 3) Log.w(TAG, "cleanup trash fail: " + f.getAbsolutePath()); }
                }
            }
            if (n > 0 || fail > 0) Log.i(TAG, "cleanup trash files: ok=" + n + " fail=" + fail + " in " + dir.getName());
        } catch (Throwable ignored) {}
    }

    private static void collectFiles(File root, File dir, ArrayList<File> out) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) collectFiles(root, f, out);
            else out.add(f);
        }
    }

    private static void zipDir(File dir, File zip) throws IOException {
        int[] c = {0, 0};
        countFiles(dir, c);
        try (ZipOutputStream z = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(zip), 1 << 16))) {
            z.setLevel(java.util.zip.Deflater.BEST_SPEED);
            addZip(dir, dir, z, c);
        }
    }

    private static void countFiles(File dir, int[] c) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) countFiles(f, c);
            else c[0]++;
        }
    }

    private static void zipProgress(int[] c, String name) {
        c[1]++;
        int pct = c[0] > 0 ? (int) (99L * c[1] / c[0]) : 99;
        ExportUi.progress(Math.max(98, Math.min(99, pct)));
        if ((c[1] & 7) == 0 || c[1] == c[0]) {
            ExportUi.log("打包 ZIP " + c[1] + "/" + c[0]);
            ExportUi.detail("⑥ 打包 ZIP · " + c[1] + "/" + c[0]);
        }
    }

    /** 打包 media 目录，条目带 media/ 前缀（HTML 里引用的是 media/image/xxx.jpg） */
    private static void zipMediaDir(File outDir, File zip) throws IOException {
        File md = new File(outDir, MEDIA_DIR);
        int[] c = {0, 0};
        countFiles(md, c);
        try (ZipOutputStream z = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(zip), 1 << 16))) {
            z.setLevel(java.util.zip.Deflater.BEST_SPEED);
            addZipPrefixed(md, md, z, MEDIA_DIR + "/", c);
        }
    }

    private static void addZipPrefixed(File root, File cur, ZipOutputStream z, String prefix, int[] c) throws IOException {
        File[] fs = cur.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) addZipPrefixed(root, f, z, prefix, c);
            else {
                String rel = f.getAbsolutePath().substring(root.getAbsolutePath().length() + 1).replace('\\', '/');
                z.putNextEntry(new ZipEntry(prefix + rel));
                try (FileInputStream in = new FileInputStream(f)) {
                    byte[] b = new byte[1 << 16];
                    int n;
                    while ((n = in.read(b)) > 0) z.write(b, 0, n);
                }
                z.closeEntry();
                zipProgress(c, f.getName());
            }
        }
    }

    private static void addZip(File root, File cur, ZipOutputStream z, int[] c) throws IOException {
        File[] fs = cur.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) addZip(root, f, z, c);
            else {
                String rel = f.getAbsolutePath().substring(root.getAbsolutePath().length() + 1).replace('\\', '/');
                z.putNextEntry(new ZipEntry(rel));
                try (FileInputStream in = new FileInputStream(f)) {
                    byte[] b = new byte[1 << 16];
                    int n;
                    while ((n = in.read(b)) > 0) z.write(b, 0, n);
                }
                z.closeEntry();
                zipProgress(c, f.getName());
            }
        }
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] fs = f.listFiles();
            if (fs != null) for (File c : fs) deleteTree(c);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static String safeName(String s) {
        if (s == null) return "chat";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length() && b.length() < 40; i++) {
            char c = s.charAt(i);
            if (c == '/' || c == '\\' || c == ':' || c == '*' || c == '?' || c == '"' || c == '<'
                    || c == '>' || c == '|' || c < 0x20) b.append('_');
            else b.append(c);
        }
        String r = b.toString().trim();
        if (r.isEmpty()) r = "chat";
        return r;
    }

    private static String jesc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(String.format(Locale.US, "\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.toString();
    }

    private static String escHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String escMd(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("*", "\\*").replace("_", "\\_").replace("`", "\\`")
                .replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String csv(String s) {
        if (s == null) return "";
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    private static String tsv(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r");
    }

    /**
     * 增量导出：把上一次导出的文件读回来，和本次只含新消息的临时文件合并。
     * 规则：
     *   HTML  —— 旧文件 </nav> 之后的内容 + 新文件 <nav> 之后的内容（去掉新文件重复的 <html> 头）
     *   MD    —— 旧文件内容 + 新文件正文（去掉新文件标题头）
     *   TXT   —— chats/ 下同名文件追加
     *   JSON  —— 旧数组内容 + 新数组内容（去掉各自的首尾括号）
     *   JSONL —— 旧文件 + 新文件行
     *   CSV   —— 旧文件 + 新文件数据行（去掉新文件表头）
     */
    /** 先扫描所选会话的图片清单，再 24 线程并发从 QQ 图床补（md5 去重、一次一张）；
     *  「拿不到」的 md5 记进 miss 表，下次不再白试。 */
    private static void prefetchImages(Context ctx, SQLiteDatabase db, MediaResolver media,
                                       List<Chat> all, List<Chat> sel, ExportConfig cfg) {
        java.util.LinkedHashSet<String> todo = new java.util.LinkedHashSet<>();
        long imgMsgs = 0, localHit = 0;
        for (Chat ch : all) {
            if (!sel.contains(ch)) continue;
            String table = ch.group ? "group_msg_table" : "c2c_msg_table";
            Cursor c = null;
            try {
                c = db.rawQuery("SELECT [40050],[40800] FROM " + table + " WHERE [40021]=? ORDER BY [40050] ASC", new String[]{ch.id});
                while (c.moveToNext()) {
                    long ts = c.getLong(0);
                    if (cfg.from > 0 && ts < cfg.from) continue;
                    if (cfg.to > 0 && ts > cfg.to) continue;
                    if (c.isNull(1)) continue;
                    Pb.Msg wm = Pb.parse(c.getBlob(1));
                    List<byte[]> subs = wm.bins(40800);
                    for (byte[] sv : subs) {
                        Pb.Msg sm = Pb.parse(sv);
                        if ((int) sm.num(45002, -1) != 2) continue;
                        imgMsgs++;
                        byte[] md5 = sm.bin(45406);
                        if (md5 == null) continue;
                        String hex = MediaResolver.hex(md5);
                        if (hex.length() != 32) continue;
                        if (media.hasLocalImage(hex)) { localHit++; continue; }
                        todo.add(hex);
                    }
                }
            } catch (Throwable ignored) {
            } finally { if (c != null) try { c.close(); } catch (Throwable ignored) {} }
        }
        ExportUi.log("扫描图片 " + imgMsgs + " 条 · 本地有 " + localHit + " · 待下载 " + todo.size());
        if (todo.isEmpty()) return;
        final java.util.HashSet<String> miss = media.loadMissSet();
        final java.util.ArrayList<String> list = new java.util.ArrayList<>();
        for (String h : todo) if (!miss.contains(h)) list.add(h);
        final int total = list.size();
        if (total == 0) { ExportUi.log("待下载的都在上次失败名单里，跳过"); return; }
        ExportUi.log("在线补图 " + total + " 张（12 线程并发）…");
        ExportUi.detail("③ 在线补图 · 0/" + total);
        final java.util.concurrent.atomic.AtomicInteger done = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger okN = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicBoolean abort = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger> errs = new java.util.concurrent.ConcurrentHashMap<>();
        java.util.concurrent.ThreadPoolExecutor pool =
                (java.util.concurrent.ThreadPoolExecutor) java.util.concurrent.Executors.newFixedThreadPool(12);
        for (final String hex : list) {
            pool.submit(() -> {
                if (abort.get()) return;
                try {
                    File f = media.fetchImage(hex);
                    if (f != null) okN.incrementAndGet();
                    else { String e = media.lastErr; if (e == null) e = "?"; errs.computeIfAbsent(e, k -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet(); }
                } catch (Throwable t) { errs.computeIfAbsent("ex " + t.getClass().getSimpleName(), k -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet(); }
                int d = done.incrementAndGet();
                if (d >= 300 && okN.get() == 0) abort.set(true);   // 试了 300 张一个都没成功 → 图床不可用，收手
                if (d % 50 == 0 || d == total) {
                    ExportUi.log("在线补图 " + d + "/" + total + " · 成功 " + okN.get());
                    ExportUi.detail("③ 在线补图 · " + d + "/" + total);
                }
            });
        }
        pool.shutdown();
        try { pool.awaitTermination(60, java.util.concurrent.TimeUnit.MINUTES); } catch (Throwable ignored) {}
        pool.shutdownNow();
        StringBuilder eb = new StringBuilder();
        for (java.util.Map.Entry<String, java.util.concurrent.atomic.AtomicInteger> en : errs.entrySet()) {
            if (eb.length() > 0) eb.append("; ");
            eb.append(en.getKey()).append(" x").append(en.getValue().get());
        }
        ExportUi.log("在线补图完成 · 成功 " + okN.get() + "/" + total + (eb.length() > 0 ? " · 失败原因: " + eb : ""));
        Log.i(TAG, "prefetch images done total=" + total + " ok=" + okN.get() + " errs=" + eb);
    }

    private static void mergeOldExports(Context ctx, File outDir, ExportConfig cfg) throws Exception {
        boolean wantTxt = cfg.formats.contains("txt");
        boolean wantMd = cfg.formats.contains("md");
        boolean wantHtml = cfg.formats.contains("html");
        boolean wantJson = cfg.formats.contains("json");
        boolean wantJsonl = cfg.formats.contains("jsonl");
        boolean wantCsv = cfg.formats.contains("csv");

        // ---- HTML（拆分版：每个会话一个 chats/xx.html，增量时把旧文件里的消息行并到新文件前面）----
        if (wantHtml) {
            File cd = new File(outDir, "chats");
            File[] hs = cd.listFiles();
            if (hs != null) for (File nf : hs) {
                if (!nf.getName().endsWith(".html")) continue;
                byte[] old = readOld(ctx, "chats/" + nf.getName());
                if (old == null || old.length == 0) continue;
                String o = new String(old, StandardCharsets.UTF_8);
                String n = readText(nf);
                final String OPEN = "<div class=\"msgs\">";
                final String CLOSE = "</div><script>(function(){";
                int oo = o.indexOf(OPEN), no = n.indexOf(OPEN);
                int oc = o.lastIndexOf(CLOSE), nc = n.lastIndexOf(CLOSE);
                if (oo < 0 || no < 0 || oc <= oo || nc <= no) continue;
                String oldBody = o.substring(oo + OPEN.length(), oc);
                String newBody = n.substring(no + OPEN.length(), nc);
                String merged = n.substring(0, no + OPEN.length()) + newBody + oldBody + n.substring(nc);
                writeText(nf, merged);
                Log.i(TAG, "incremental html merge " + nf.getName() + " old=" + oldBody.length() + " new=" + newBody.length());
            }
        }
        // ---- MD ----
        if (wantMd) {
            File nf = new File(outDir, "TIMChatExport.md");
            byte[] old = readOld(ctx, "TIMChatExport.md");
            if (old != null && old.length > 0) {
                String o = new String(old, StandardCharsets.UTF_8);
                String n = readText(nf);
                int cut = n.indexOf("\n---\n");
                String nBody = cut >= 0 ? n.substring(cut + 5) : n;
                writeText(nf, o + "\n---\n" + nBody);
            }
        }
        // ---- JSON ----
        if (wantJson) {
            File nf = new File(outDir, "TIMChatExport.json");
            byte[] old = readOld(ctx, "TIMChatExport.json");
            if (old != null && old.length > 0) {
                String o = new String(old, StandardCharsets.UTF_8).trim();
                String n = readText(nf).trim();
                if (o.endsWith("]")) o = o.substring(0, o.length() - 1);
                if (n.startsWith("[")) n = n.substring(1);
                n = n.trim();
                String merged = o.trim() + (n.isEmpty() ? "" : ",\n" + n) + "\n]\n";
                writeText(nf, merged);
            }
        }
        // ---- JSONL ----
        if (wantJsonl) {
            File nf = new File(outDir, "TIMChatExport.jsonl");
            byte[] old = readOld(ctx, "TIMChatExport.jsonl");
            if (old != null && old.length > 0) {
                String o = new String(old, StandardCharsets.UTF_8);
                String n = readText(nf);
                writeText(nf, o + n);
            }
        }
        // ---- CSV ----
        if (wantCsv) {
            File nf = new File(outDir, "TIMChatExport.csv");
            byte[] old = readOld(ctx, "TIMChatExport.csv");
            if (old != null && old.length > 0) {
                String o = new String(old, StandardCharsets.UTF_8);
                String n = readText(nf);
                int nl = n.indexOf('\n');
                String nBody = nl >= 0 ? n.substring(nl + 1) : n;
                writeText(nf, o + nBody);
            }
        }
        // ---- TXT（chats/ 下同名追加）----
        if (wantTxt) {
            File chatsDir = new File(outDir, "chats");
            File[] fs = chatsDir.listFiles();
            if (fs != null) {
                for (File f : fs) {
                    if (!f.isFile() || !f.getName().endsWith(".txt")) continue;
                    byte[] old = readOld(ctx, "chats/" + f.getName());
                    if (old == null || old.length == 0) continue;
                    String o = new String(old, StandardCharsets.UTF_8);
                    String n = readText(f);
                    int cut = n.indexOf("—— 本次导出");
                    String nBody = cut >= 0 ? n.substring(cut) : n;
                    writeText(f, o + "\n" + nBody);
                }
            }
        }
    }

    /** 旧导出内容的缓存副本（TIM 自己的 files 目录，TIM 进程有读写权限） */
    private static File oldCacheFile(Context ctx, String name) {
        File d = new File(ctx.getFilesDir(), "timchat_last");
        if (!d.isDirectory()) d.mkdirs();
        return new File(d, name.replace('/', '_'));
    }

    /** 从 MediaStore 读回 Download/TIMChatExport/<name> 的旧内容（没有返回 null） */
    private static byte[] readOld(Context ctx, String name) {
        // 1) 先读 TIM 自己的缓存副本（MediaStore 查询在 TIM 进程里不可靠）
        try {
            File cf = oldCacheFile(ctx, name);
            if (cf.exists() && cf.length() > 0) {
                try (java.io.FileInputStream in = new java.io.FileInputStream(cf)) {
                    java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[1 << 16];
                    int n;
                    while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                    return bo.toByteArray();
                }
            }
        } catch (Throwable ignored) {}
        Cursor c = null;
        try {
            Uri uri = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            c = ctx.getContentResolver().query(uri,
                    new String[]{MediaStore.Downloads._ID},
                    "relative_path = ? AND _display_name = ?",
                    new String[]{"Download/TIMChatExport/", name}, null);
            if (c == null || !c.moveToFirst()) { Log.i(TAG, "readOld miss: " + name); return null; }
            long id = c.getLong(0);
            Uri u = android.content.ContentUris.withAppendedId(uri, id);
            try (java.io.InputStream in = ctx.getContentResolver().openInputStream(u)) {
                if (in == null) return null;
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                return bo.toByteArray();
            }
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
    }

    private static String readText(File f) throws IOException {
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void writeText(File f, String s) throws IOException {
        try (Writer w = new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8)) {
            w.write(s);
        }
    }

    /** 导出结果摘要（App 的「导出结果」卡片读）：key=value 每行一个 */
    /**
     * 把本次导出的文本产物（html/txt/md/json/jsonl/csv）复制一份到模块 App 的 view 目录，
     * 让 App 无需任何存储权限就能在模块内直接打开「原本导出的文件」。
     * 同时写 exp_files.tsv 索引：kind \t name \t size。
     */
    private static void writeViewExports(Context ctx, File outDir) {
        Log.i(TAG, "writeViewExports start outDir=" + outDir.getAbsolutePath());
        try {
            // 先写入全部新文件（覆盖），成功后再删掉上一版多出来的旧文件。
            // （原来的「先删光再写」：一旦写到一半失败，视图目录就空了/剩下的还是旧版）
            ArrayList<File> files = new ArrayList<>();
            collectTextFiles(outDir, outDir, files);
            StringBuilder idx = new StringBuilder();
            java.util.HashSet<String> keep = new java.util.HashSet<>();
            for (File f : files) {
                String rel = f.getAbsolutePath().substring(outDir.getAbsolutePath().length());
                if (rel.startsWith(File.separator)) rel = rel.substring(1);
                String flat = rel.replace(File.separatorChar, '_');
                if (flat.length() > 120) flat = flat.substring(flat.length() - 120);
                int dot = flat.lastIndexOf('.');
                String kind = dot < 0 ? "txt" : flat.substring(dot + 1).toLowerCase(Locale.ROOT);
                Uri u = Uri.parse("content://" + VIEW_AUTH + "/exp/" + Uri.encode(flat));
                try (OutputStream os = ctx.getContentResolver().openOutputStream(u, "w");
                     BufferedInputStream in = new BufferedInputStream(new FileInputStream(f))) {
                    if (os == null) continue;
                    byte[] buf = new byte[1 << 16];
                    int n;
                    while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                    os.flush();
                }
                idx.append(kind).append('\t').append(flat).append('\t').append(f.length()).append('\n');
                keep.add(flat);
            }
            Uri iu = Uri.parse("content://" + VIEW_AUTH + "/exp/" + Uri.encode("exp_files.tsv"));
            try (OutputStream os = ctx.getContentResolver().openOutputStream(iu, "w")) {
                if (os != null) os.write(idx.toString().getBytes(StandardCharsets.UTF_8));
            }
            keep.add("exp_files.tsv");
            // 清掉上一版残留（旧的文件被改名的：chats/ 变成 chats_xx.html 等）
            try {
                android.content.ContentResolver cr = ctx.getContentResolver();
                android.database.Cursor c = cr.query(Uri.parse("content://" + VIEW_AUTH + "/exp_list"), null, null, null, null);
                if (c != null) {
                    try {
                        while (c.moveToNext()) {
                            String nm = c.getString(0);
                            if (nm != null && !keep.contains(nm)) {
                                try { cr.delete(Uri.parse("content://" + VIEW_AUTH + "/exp/" + Uri.encode(nm)), null, null); } catch (Throwable ignored) {}
                            }
                        }
                    } finally { c.close(); }
                }
            } catch (Throwable ignored) {}
            Log.i(TAG, "writeViewExports done files=" + files.size() + " bytes=" + idx.length());
            // 媒体也写一份到 App 的 view/media（模块内查看用；同一份内容，App 无需存储权限）
            try {
                android.content.ContentResolver cr = ctx.getContentResolver();
                try { cr.delete(Uri.parse("content://" + VIEW_AUTH + "/media_clear"), null, null); } catch (Throwable ignored) {}
                File mdir = new File(outDir, MEDIA_DIR);
                ArrayList<File> mfiles = new ArrayList<>();
                if (mdir.isDirectory()) collectFiles(outDir, mdir, mfiles);
                int mn = 0;
                for (File f : mfiles) {
                    String rel = f.getAbsolutePath().substring(mdir.getAbsolutePath().length());
                    if (rel.startsWith(File.separator)) rel = rel.substring(1);
                    Uri u = Uri.parse("content://" + VIEW_AUTH + "/media/" + Uri.encode(rel));
                    try (OutputStream os = cr.openOutputStream(u, "w");
                         BufferedInputStream in = new BufferedInputStream(new FileInputStream(f))) {
                        if (os == null) continue;
                        byte[] buf = new byte[1 << 16];
                        int n;
                        while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                        mn++;
                    } catch (Throwable ignored) {}
                }
                Log.i(TAG, "writeViewMedia done files=" + mn);
            } catch (Throwable t) {
                Log.w(TAG, "writeViewMedia failed", t);
            }
        } catch (Throwable t) {
            Log.e(TAG, "write view exports failed", t);
        }
    }

    private static void collectTextFiles(File root, File dir, ArrayList<File> out) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) {
                if (MEDIA_DIR.equals(f.getName())) continue;
                collectTextFiles(root, f, out);
            } else if (isTextArtifact(f.getName())) {
                out.add(f);
            }
        }
    }

    private static boolean isTextArtifact(String n) {
        String s = n.toLowerCase(Locale.ROOT);
        return s.endsWith(".html") || s.endsWith(".txt") || s.endsWith(".md")
                || s.endsWith(".json") || s.endsWith(".jsonl") || s.endsWith(".csv");
    }

    private static void writeExportInfo(Context ctx, String time, int chats, long msgs,
                                        int media, int mediaMissing, long mediaIndexed,
                                        int files, ExportConfig cfg) {
        try {
            OutputStream os = ctx.getContentResolver().openOutputStream(
                    Uri.parse("content://" + VIEW_AUTH + "/export_info.tsv"), "w");
            if (os == null) return;
            Writer w = new BufferedWriter(new OutputStreamWriter(os, StandardCharsets.UTF_8));
            w.write("time=" + time + "\n");
            w.write("chats=" + chats + "\n");
            w.write("msgs=" + msgs + "\n");
            w.write("media=" + media + "\n");
            w.write("mediaMissing=" + mediaMissing + "\n");
            w.write("mediaIndexed=" + mediaIndexed + "\n");
            w.write("files=" + files + "\n");
            w.write("incremental=" + (cfg.incremental ? 1 : 0) + "\n");
            w.write("mediaOn=" + (cfg.media ? 1 : 0) + "\n");
            w.write("formats=" + TextUtils.join(",", cfg.formats) + "\n");
            w.close();
        } catch (Throwable t) {
            Log.w(TAG, "write export_info failed", t);
        }
    }

    /**
     * 媒体索引行（media.tsv）：
     * ts \t chat \t chatId \t sender \t kind \t rel \t missing \t size \t dur \t w \t h \t name \t mine
     */
    private static String mediaLine(String chatName, String chatId, long ts, String sender,
                                     MediaResolver.Media md, String rel, boolean missing, boolean mine) {
        return ts + "\t" + tsv(chatName) + "\t" + tsv(chatId) + "\t" + tsv(sender) + "\t"
                + md.kind + "\t" + tsv(rel) + "\t" + (missing ? "1" : "0") + "\t"
                + (missing ? 0 : md.size) + "\t" + md.durationMs + "\t" + md.width + "\t" + md.height + "\t"
                + tsv(md.name == null ? "" : md.name) + "\t" + (mine ? "1" : "0") + "\n";
    }

    /** 终端日志里显示的名字：去掉控制字符、限长 */
    private static String escTerm(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length() && b.length() < 14; i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) b.append(' ');
            else b.append(c);
        }
        if (s.length() > 14) b.append("…");
        return b.toString();
    }

    /** msgId 的短标签（后 6 位 + 随机后缀），用于媒体文件命名避免跨次重名 */
    private static String tsTag(long mid) {
        String s = String.valueOf(mid);
        return s.length() > 6 ? s.substring(s.length() - 6) : s;
    }

    /** 会话页在 chats/ 子目录里，而媒体在导出根目录的 media/ 下 → 页面内引用要写成 ../media/... */
    /** 媒体相对前缀：chats/ 子页用 "../"；单会话导出（页在根目录 TIMChatExport.html）用 "" */
    private static volatile String htmlMediaPrefix = "../";

    private static String htmlSrc(String rel) {
        return (rel != null && rel.startsWith("media/")) ? htmlMediaPrefix + rel : rel;
    }

    /**
     * 语音：把 .silk/.slk/.amr 转成同名 .wav（浏览器/系统播放器可播），返回可播放的相对路径。
     * 转换失败时返回原 rel（退回原文件）。
     */
    private static String voiceRel(Context ctx, File outDir, String rel) {
        try {
            String wavRel = rel;
            int dot = rel.lastIndexOf('.');
            int slash = rel.lastIndexOf('/');
            if (dot > slash) wavRel = rel.substring(0, dot) + ".wav";
            else wavRel = rel + ".wav";
            File wav = new File(outDir, wavRel);
            if (wav.isFile() && wav.length() >= 45) return wavRel;
            File src = new File(outDir, rel);
            if (ctx != null && src.isFile() && VoiceDec.toWav(ctx, src, wav)) return wavRel;
        } catch (Throwable t) {
            Log.w(TAG, "voice convert failed: " + rel, t);
        }
        return rel;
    }

    /** 视频块：封面（缩略图，没有就用视频第一帧）+ 播放按钮 + <video>。宽高取自封面图或视频元数据。 */
    private static String videoBlock(File outDir, String rel, int w, int h) {
        String trel = videoCover(outDir, rel);
        int[] sz = trel != null ? imgSize(new File(outDir, trel)) : new int[]{w, h};
        if (sz[0] <= 0 || sz[1] <= 0) {
            int[] rs = videoRealSize(new File(outDir, rel));
            sz = rs;
        }
        return videoHtml(rel, trel, sz[0], sz[1]);
    }

    /**
     * 视频：默认显示封面（缩略图）＋自绘播放按钮，点一下才换成 <video> 播放。
     * 不用浏览器默认的 video 皮肤 —— 尺寸由封面宽高比（aspect-ratio）决定，最大高 46vh。
     */
    private static String videoHtml(String srcRel, String posterRel, int w, int h) {
        StringBuilder s = new StringBuilder("<div class=\"vbox");
        if (posterRel == null) s.append(" nocover");
        s.append("\"");
        if (w > 0 && h > 0) s.append(" style=\"aspect-ratio:").append(w).append("/").append(h).append("\"");
        s.append(">");
        if (posterRel != null) {
            s.append("<img class=\"vposter\" loading=\"lazy\" src=\"").append(escHtml(htmlSrc(posterRel))).append("\" alt=\"视频\">");
        }
        s.append("<button class=\"vplay\" type=\"button\" aria-label=\"播放\" onclick=\"vplay(this)\">")
                .append("<svg viewBox=\"0 0 24 24\" width=\"44\" height=\"44\" aria-hidden=\"true\">")
                .append("<path d=\"M8 5v14l11-7z\" fill=\"currentColor\"/></svg>")
                .append("</button>");
        s.append("<video playsinline preload=\"metadata\" src=\"").append(escHtml(htmlSrc(srcRel))).append("\"></video>");
        s.append("</div>");
        return s.toString();
    }

    /** 把视频第一帧抽出来当封面（返回 Bitmap，失败 null） */
    private static android.graphics.Bitmap videoFrame(File f) {
        android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever();
        try {
            r.setDataSource(f.getAbsolutePath());
            android.graphics.Bitmap b = r.getFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (b == null) b = r.getFrameAtTime(-1);
            return b;
        } catch (Throwable ignored) {
            return null;
        } finally {
            try { r.release(); } catch (Throwable ignored) {}
        }
    }

    /** 写视频封面到 <outDir>/<rel>.thumb.jpg（已有则不重写）；返回相对路径或 null */
    private static String videoCover(File outDir, String rel) {
        String trel = rel + ".thumb.jpg";
        File tf = new File(outDir, trel);
        if (tf.isFile() && tf.length() > 0) return trel;
        android.graphics.Bitmap b = videoFrame(new File(outDir, rel));
        if (b == null) return null;
        try {
            File parent = tf.getParentFile();
            if (parent != null) parent.mkdirs();
            java.io.FileOutputStream fo = new java.io.FileOutputStream(tf);
            try {
                // 封面缩小到最长边 640，省空间也够用
                int w = b.getWidth(), h = b.getHeight(), m = Math.max(w, h);
                android.graphics.Bitmap o = b;
                if (m > 640) {
                    float sc = 640f / m;
                    o = android.graphics.Bitmap.createScaledBitmap(b, Math.max(1, Math.round(w * sc)),
                            Math.max(1, Math.round(h * sc)), true);
                }
                o.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, fo);
            } finally {
                fo.close();
            }
            if (b != null && !b.isRecycled()) b.recycle();
            return tf.length() > 0 ? trel : null;
        } catch (Throwable t) {
            Log.w(TAG, "video cover failed: " + rel, t);
            return null;
        }
    }

    /** 读视频真实宽高（旋转 90/270 时交换，得到显示朝向）；失败返回 {0,0} */
    private static int[] videoRealSize(File f) {
        android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever();
        try {
            r.setDataSource(f.getAbsolutePath());
            int w = parseIntOr0(r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int h = parseIntOr0(r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            int deg = parseIntOr0(r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
            if (w > 0 && h > 0) {
                if (deg == 90 || deg == 270) return new int[]{h, w};
                return new int[]{w, h};
            }
        } catch (Throwable ignored) {
        } finally {
            try { r.release(); } catch (Throwable ignored) {}
        }
        return new int[]{0, 0};
    }

    private static int parseIntOr0(String s) {
        try { return s == null ? 0 : Integer.parseInt(s.trim()); } catch (Throwable t) { return 0; }
    }

    /** 只读图片头拿宽高（不解码像素） */
    private static int[] imgSize(File f) {
        try {
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            if (o.outWidth > 0 && o.outHeight > 0) return new int[]{o.outWidth, o.outHeight};
        } catch (Throwable ignored) {}
        return new int[]{0, 0};
    }

    /** 媒体相对路径：media/<kind>/<msgId>_<序号>.<ext> */
    private static String mediaRelPath(MediaResolver.Media md, long mid, int seq) {
        String name = md.name;
        String ext = "";
        if (name != null) {
            int i = name.lastIndexOf('.');
            if (i > 0 && i < name.length() - 1) ext = name.substring(i).toLowerCase(Locale.ROOT);
        }
        if (ext.isEmpty() || ext.length() > 8) {
            if (md.file != null) {
                String fn = md.file.getName();
                int i = fn.lastIndexOf('.');
                if (i > 0) ext = fn.substring(i).toLowerCase(Locale.ROOT);
            }
        }
        if (ext.isEmpty() || ext.length() > 8) ext = md.kind.equals("image") ? ".jpg" : ".bin";
        // 语音的 .slk/.silk/.amr 保留原扩展名（浏览器多数播不了，页面给下载链接）
        // 文件名带「消息时间+msgId」：跨次增量导出也不会撞名（每次导出的 media 目录是独立的，
        // 但增量合并时新旧 media 会被一起上传到同一目录，重名会互相覆盖）
        String base = md.kind + "/" + tsTag(mid) + "_" + seq + ext;
        return MEDIA_DIR + "/" + base;
    }

    /** 卡片副标题用的短日期段：同年 → "10.02 – 12.29"；跨年 → "2025.12.30 – 2026.01.02"。 */
    private static String shortRange(long minT, long maxT) {
        if (minT <= 0) return "—";
        SimpleDateFormat f = new SimpleDateFormat("yyyy.MM.dd", Locale.CHINA);
        String a = f.format(new Date(minT * 1000L)), b = f.format(new Date(maxT * 1000L));
        if (a.length() == 10 && b.length() == 10 && a.substring(0, 4).equals(b.substring(0, 4))) {
            return a.substring(5) + " – " + b.substring(5);
        }
        return a + " – " + b;
    }

    /** 头像首字符（emoji 安全）与配色（与旧 JS 的规则一致）。 */
    private static String firstChar(String s) {
        if (s == null || s.isEmpty()) return "?";
        return s.substring(0, s.offsetByCodePoints(0, 1));
    }
    private static String[] avatarColor(String name, boolean group) {
        String[][] pal = {{"#4C82E0", "#7A5BD0"}, {"#2F9E7E", "#3E8FA8"}, {"#B85C8F", "#7A5BD0"},
                {"#9A6B2F", "#C48A3E"}, {"#3F6FB5", "#2F9E7E"}};
        String k = (name == null ? "" : name) + (group ? "g" : "p");
        int h = 0;
        for (int i = 0; i < k.length(); i++) h = (h * 31 + k.charAt(i));
        h = h & 0x7fffffff;
        return pal[h % pal.length];
    }

    private static String htmlCss() {
        return ""
                // ---- 主题变量：暗色（默认）----
                + ":root{--bg:#0A0F17;--bg2:#101A2B;--card:#18222F;--card2:#1F2C3D;--line:#2A3748;"
                + "--ink:#EAF0FA;--ink2:#93A3BC;--ink3:#5F6E86;--acc:#7FA8FF;--acc2:#4C82E0;--me:#1B3355;"
                + "--glow1:#16294A;--glow2:#0E1626;--meline:#2C4E80;--shadow:0 1px 2px rgba(0,0,0,.35);--pill:#1C2A3F}"
                // ---- 亮色（跟随系统）----
                + "@media (prefers-color-scheme: light){:root{"
                + "--bg:#EEF2F8;--bg2:#E5ECF6;--card:#FFFFFF;--card2:#F1F5FB;--line:#DCE4F0;"
                + "--ink:#131B28;--ink2:#4E5D75;--ink3:#8794A8;--acc:#2F63D9;--acc2:#4C82E0;--me:#DCE9FF;"
                + "--glow1:#FFFFFF;--glow2:#E3EBF6;--meline:#B7D1FF;--shadow:0 1px 3px rgba(20,35,70,.08);--pill:#E8EEF8}}"
                // ---- 手动主题（data-theme 覆盖）----
                + "html[data-theme=\"dark\"]{--bg:#0A0F17;--bg2:#101A2B;--card:#18222F;--card2:#1F2C3D;--line:#2A3748;"
                + "--ink:#EAF0FA;--ink2:#93A3BC;--ink3:#5F6E86;--acc:#7FA8FF;--acc2:#4C82E0;--me:#1B3355;"
                + "--glow1:#16294A;--glow2:#0E1626;--meline:#2C4E80;--shadow:0 1px 2px rgba(0,0,0,.35);--pill:#1C2A3F}"
                + "html[data-theme=\"light\"]{--bg:#EEF2F8;--bg2:#E5ECF6;--card:#FFFFFF;--card2:#F1F5FB;--line:#DCE4F0;"
                + "--ink:#131B28;--ink2:#4E5D75;--ink3:#8794A8;--acc:#2F63D9;--acc2:#4C82E0;--me:#DCE9FF;"
                + "--glow1:#FFFFFF;--glow2:#E3EBF6;--meline:#B7D1FF;--shadow:0 1px 3px rgba(20,35,70,.08);--pill:#E8EEF8}"
                + "*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}"
                + "html{scroll-behavior:smooth}"
                + "body{margin:0;color:var(--ink);font:15px/1.7 -apple-system,BlinkMacSystemFont,'PingFang SC','Noto Sans SC',sans-serif;"
                + "background:linear-gradient(180deg,var(--glow1) 0%,var(--glow2) 34%,var(--bg) 100%);"
                + "background-attachment:fixed;min-height:100vh;transition:background .25s}"
                + ".wrap{max-width:760px;margin:0 auto;padding:26px 16px 80px;position:relative}"
                + ".hd{display:flex;align-items:flex-start;gap:12px;margin:0 0 18px}"
                + ".hd-main{flex:1;min-width:0}"
                + "h1{font-size:25px;line-height:1.25;margin:0 0 6px;letter-spacing:.2px;font-weight:700}"
                + ".sub{color:var(--ink2);font-size:12.5px;margin:0;display:flex;flex-wrap:wrap;gap:6px;align-items:center}"
                + ".sub b{color:var(--acc);font-weight:600}"
                + ".chip{display:inline-flex;align-items:center;gap:4px;padding:2px 9px;border-radius:999px;"
                + "background:var(--pill);border:1px solid var(--line);font-size:11.5px;color:var(--ink2)}"
                + ".tbtn{flex:none;width:36px;height:36px;border-radius:12px;border:1px solid var(--line);"
                + "background:var(--card);color:var(--ink2);font-size:16px;display:flex;align-items:center;"
                + "justify-content:center;cursor:pointer;user-select:none;box-shadow:var(--shadow)}"
                + ".tbtn:active{background:var(--card2)}"
                // ---- 会话列表（第一层）----
                + "#home{display:block}"
                + ".sec-t{font-size:11.5px;color:var(--ink3);letter-spacing:.08em;text-transform:uppercase;"
                + "margin:0 2px 10px;font-weight:600}"
                + "a.chatcard{display:flex;align-items:center;gap:12px;padding:13px 15px;margin:0 0 9px;"
                + "background:var(--card);border:1px solid var(--line);border-radius:18px;text-decoration:none;"
                + "color:inherit;box-shadow:var(--shadow);transition:transform .12s,background .15s}"
                + "a.chatcard:active{background:var(--card2);transform:scale(.985)}"
                + ".cc-av{flex:none;width:44px;height:44px;border-radius:15px;display:flex;align-items:center;"
                + "justify-content:center;font-weight:600;font-size:16px;color:#fff;letter-spacing:-.5px}"
                + ".cc-mid{flex:1;min-width:0;display:flex;flex-direction:column;align-items:flex-start}"
                + ".cc-name{font-size:15px;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;max-width:100%}"
                + ".cc-sub{font-size:11.5px;color:var(--ink3);margin-top:3px;white-space:nowrap;overflow:hidden;"
                + "text-overflow:ellipsis;max-width:100%;display:flex;gap:6px;align-items:center}"
                + ".cc-go{flex:none;color:var(--ink3);font-size:18px;line-height:1}"
                // ---- 会话详情（第二层）----

                + ".bar{position:sticky;top:0;z-index:5;display:flex;align-items:center;gap:8px;"
                + "padding:8px 0 10px;background:linear-gradient(180deg,var(--glow1),transparent);"
                + "backdrop-filter:blur(6px)}"
                + ".back{display:inline-flex;align-items:center;gap:4px;color:var(--acc);text-decoration:none;"
                + "font-size:13px;font-weight:600;padding:7px 11px;border-radius:12px;background:var(--pill);"
                + "border:1px solid var(--line)}"
                + ".back:active{background:var(--card2)}"
                + ".wrap>h2{font-size:19px;margin:2px 0 2px;line-height:1.3}"
                + ".wrap>h2 small{display:block;color:var(--ink2);font-weight:400;font-size:12px;margin-top:4px}"
                + ".day{color:var(--ink3);font-size:11.5px;text-align:center;margin:18px 0 10px;"
                + "display:flex;align-items:center;gap:10px}"
                + ".day:before,.day:after{content:'';flex:1;height:1px;background:var(--line)}"
                + ".row{display:flex;flex-direction:column;align-items:flex-start;margin:8px 0;"
                + "max-width:84%;width:fit-content}"
                + ".row.me{margin-left:auto;align-items:flex-end}"
                + ".meta{font-size:11px;color:var(--ink3);margin:0 4px 3px}"
                + ".meta b{font-weight:500;color:var(--ink2)}.meta span{margin-left:6px;font-variant-numeric:tabular-nums}"
                + ".bubble{background:var(--card);border:1px solid var(--line);border-radius:16px;padding:9px 13px;"
                + "white-space:pre-wrap;word-break:break-word;font-size:14.5px;line-height:1.62;max-width:100%;"
                + "box-shadow:var(--shadow)}"
                + ".row.me .bubble{background:var(--me);border-color:var(--meline)}"
                + ".bubble img{max-width:100%;height:auto;border-radius:12px;display:block;margin:6px 0}"
                // 视频：封面（缩略图/首帧）+ 自绘播放按钮；点一下才播（不显示浏览器默认的 video 皮肤）
                + ".bubble .vbox{position:relative;display:block;max-width:100%;width:auto;height:auto;"
                + "max-height:min(46vh,380px);border-radius:12px;overflow:hidden;background:#0b0f16;margin:6px 0;"
                + "cursor:pointer;-webkit-tap-highlight-color:transparent}"
                + ".bubble .vbox .vposter{display:block;width:100%;height:100%;max-height:min(46vh,380px);"
                + "object-fit:cover;border-radius:0;margin:0;pointer-events:none}"
                + ".bubble .vbox .vplay{position:absolute;left:50%;top:50%;width:58px;height:58px;margin:-29px 0 0 -29px;"
                + "padding:0;border:0;border-radius:50%;background:rgba(0,0,0,.55);color:#fff;display:flex;"
                + "align-items:center;justify-content:center;cursor:pointer;backdrop-filter:blur(2px)}"
                + ".bubble .vbox .vplay svg{display:block;margin-left:3px}"
                + ".bubble .vbox.playing .vposter,.bubble .vbox.playing .vplay{display:none}"
                + ".bubble .vbox video{display:none;width:100%;height:100%;max-height:min(46vh,380px);"
                + "border-radius:0;background:#000;object-fit:contain;margin:0}"
                + ".bubble .vbox.playing video{display:block}"
                + ".bubble .vbox.nocover{width:220px;height:150px}"
                + ".bubble .vbox.nocover .vplay{width:44px;height:44px;margin:-22px 0 0 -22px}"
                // 语音：播放器占满气泡宽度，高度略压扁，更像 TIM 的语音条
                // 语音条：固定一个可用的宽度（WebView 的 audio 控件在 fit-content 气泡里会被挤成一条竖胶囊）
                + ".bubble audio{display:block;width:240px;min-width:200px;max-width:100%;height:40px;margin:2px 0}"
                + ".bubble .filelink{display:inline-block;margin-top:6px;padding:5px 12px;border-radius:10px;"
                + "background:var(--me);color:var(--acc);text-decoration:none;font-size:13px}"
                + ".media-miss{font-size:11px;color:var(--ink3);margin-top:3px}"
                // ---- 时间筛选条 ----
                + ".flt{display:flex;flex-wrap:wrap;align-items:center;gap:6px;margin:10px 0 6px;padding:8px 10px;"
                + "border:1px solid var(--line);border-radius:14px;background:var(--card);box-shadow:var(--shadow)}"
                + ".flt-l{font-size:11.5px;color:var(--ink3);font-weight:600;letter-spacing:.04em;margin-right:2px}"
                + ".flt input[type=date]{flex:1;min-width:0;width:118px;border:1px solid var(--line);border-radius:10px;"
                + "background:var(--card2);color:var(--ink);font:12px\\/1.4 inherit;padding:6px 8px;outline:none;"
                + "font-family:inherit;-webkit-appearance:none}"
                + ".flt-d{color:var(--ink3);font-size:12px}"
                + ".flt button{border:1px solid var(--line);border-radius:10px;background:var(--pill);color:var(--ink);"
                + "font:12px\\/1.4 inherit;font-family:inherit;padding:6px 12px;cursor:pointer;font-weight:600}"
                + ".flt button:active{background:var(--card2)}"
                + ".flt .flt-go{background:var(--acc);border-color:var(--acc);color:#fff}"
                + ".flt-n{width:100%;font-size:11.5px;color:var(--ink3)}"
                + ".flt-n b{color:var(--acc);font-weight:600}"
                + ".sbar{display:flex;align-items:center;gap:6px;margin:8px 0 0}"
                + ".sbar .sq{flex:1;min-width:0;border:1px solid var(--line);border-radius:12px;background:var(--card);"
                + "color:var(--ink);font:13.5px\\/1.4 inherit;font-family:inherit;padding:8px 12px;outline:none}"
                + ".sbar .sx,.sbar .sn{border:1px solid var(--line);border-radius:12px;background:var(--card);color:var(--ink2);"
                + "font:12px\\/1.4 inherit;font-family:inherit;padding:8px 10px;cursor:pointer}"
                + ".sbar .sn{min-width:64px;color:var(--acc);font-weight:600;font-variant-numeric:tabular-nums}"
                + ".msgs .row.hit .bubble{border-color:var(--acc);box-shadow:0 0 0 2px var(--acc)}"
                + "mark.hl{background:#FFD54A;color:#1A1200;border-radius:3px;padding:0 1px}"
                + ".pnav{display:flex;align-items:center;gap:10px;justify-content:center;margin:10px 0 2px;font-size:12.5px}"
                + ".pnav a{color:var(--acc);text-decoration:none;font-weight:600;padding:6px 12px;border-radius:10px;"
                + "background:var(--pill);border:1px solid var(--line)}"
                + ".pnav a:active{background:var(--card2)}"
                + ".pnav .dis{color:var(--ink3);padding:6px 12px;opacity:.5}"
                + ".pnav .pn-t{color:var(--ink2);font-variant-numeric:tabular-nums}";
    }

    /** 首页（只列会话卡片，不再把 22 万条消息塞进一个文件 → 打开即秒开）。 */
    private static String htmlHead(String time, int chats, String nav) {
        return "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>TIM 聊天记录</title><style>"
                + htmlCss()
                + "</style></head><body><div class=\"wrap\">"
                + "<div class=\"hd\"><div class=\"hd-main\"><h1>TIM 聊天记录</h1>"
                + "<p class=\"sub\"><span class=\"chip\">导出 " + escHtml(time) + "</span>"
                + "<span class=\"chip\">" + chats + " 个会话</span></p></div>"
                + "<button class=\"tbtn\" id=\"tbtn\" title=\"切换主题\" aria-label=\"切换主题\">◐</button></div>"
                + "<div id=\"home\"><p class=\"sec-t\">会话</p>"
                + "<div id=\"chatlist\">" + (nav == null ? "" : nav) + "</div></div>";
    }

    /** 单个会话页的头部（chats/NN_名字.pK.html）：自带返回首页 + 时间筛选条 + 分页导航。 */
    private static String htmlChatHead(String chatName, boolean group, int count, String range, String backHref,
                                       int part, int total, String base) {
        StringBuilder nav = new StringBuilder();
        if (total > 1) {
            nav.append("<div class=\"pnav\">");
            if (part > 1) nav.append("<a class=\"pn\" href=\"").append(escHtml(base)).append(".p").append(part - 1).append(".html\">‹ 上一页</a>");
            else nav.append("<span class=\"dis\">‹ 上一页</span>");
            nav.append("<span class=\"pn-t\">第 ").append(part).append(" / ").append(total).append(" 页</span>");
            if (part < total) nav.append("<a class=\"pn\" href=\"").append(escHtml(base)).append(".p").append(part + 1).append(".html\">下一页 ›</a>");
            else nav.append("<span class=\"dis\">下一页 ›</span>");
            nav.append("</div>");
        }
        return "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>" + escHtml(chatName) + " · TIM 聊天记录</title><style>"
                + htmlCss()
                + "</style></head><body><div class=\"wrap\">"
                + "<div class=\"bar\">" + (backHref == null ? "" : "<a class=\"back\" href=\"" + escHtml(backHref) + "\">‹ 会话列表</a>")
                + "<button class=\"tbtn\" id=\"tbtn\" style=\"margin-left:auto\" title=\"切换主题\" aria-label=\"切换主题\">◐</button></div>"
                + "<h2>" + escHtml(chatName)
                + "<small>" + (group ? "群聊" : "私聊") + " · " + count + " 条 · " + escHtml(range)
                + (total > 1 ? " · 第 " + part + "/" + total + " 页" : "") + "</small></h2>"
                + nav
                + "<div class=\"sbar\"><input type=\"search\" class=\"sq\" id=\"kw\" placeholder=\"搜消息内容（回车跳转到第一条）\" autocomplete=\"off\">"
                + "<button class=\"sn\" id=\"go\" title=\"跳转\">跳转</button></div>"
                + "<div class=\"flt\"><span class=\"flt-l\">时间</span>"
                + "<input type=\"date\" class=\"flt-a\" id=\"da\" aria-label=\"开始日期\">"
                + "<span class=\"flt-d\">~</span>"
                + "<input type=\"date\" class=\"flt-b\" id=\"db\" aria-label=\"结束日期\">"
                + "<button class=\"flt-go\" id=\"go2\">筛选</button>"
                + "<button class=\"flt-cl\" id=\"cl\">清除</button>"
                + "<span class=\"flt-n\" id=\"cnt\">共 " + count + " 条</span></div>"
                + "<div class=\"msgs\">";
    }

    private static String htmlIndexTail() {
        return "</div><script>(function(){"
                + "var tb=document.getElementById('tbtn');"
                + "function applyTheme(m){if(m==='light'||m==='dark'){document.documentElement.setAttribute('data-theme',m);"
                + "tb.textContent=(m==='light'?'☀':'☾');}else{document.documentElement.removeAttribute('data-theme');tb.textContent='◐';}}"
                + "var tm='auto';try{tm=localStorage.getItem('timchat_theme')||'auto';}catch(e){}"
                + "applyTheme(tm);"
                + "tb&&tb.addEventListener('click',function(){tm=tm==='auto'?'light':(tm==='light'?'dark':'auto');"
                + "try{localStorage.setItem('timchat_theme',tm);}catch(e){}applyTheme(tm);});"
                + "})();</script></body></html>";
    }

    private static String htmlChatTail() {
        return "</div><script>"
                // 视频封面 → 点击播放：把 .vbox 标成 playing（隐藏封面/按钮，显示 <video>）并 start
                + "function vplay(el){var b=el.parentNode;var v=b.querySelector('video');"
                + "b.className+=' playing';v.controls=true;try{v.play();}catch(e){};v.onended=function(){v.controls=false;"
                + "b.className=b.className.replace(/\\s*playing/g,'');};}"
                + "</script><script>(function(){"
                // ---- 主题 ----
                + "var tb=document.getElementById('tbtn');"
                + "function applyTheme(m){if(m==='light'||m==='dark'){document.documentElement.setAttribute('data-theme',m);"
                + "tb.textContent=(m==='light'?'☀':'☾');}else{document.documentElement.removeAttribute('data-theme');tb.textContent='◐';}}"
                + "var tm='auto';try{tm=localStorage.getItem('timchat_theme')||'auto';}catch(e){}"
                + "applyTheme(tm);"
                + "tb&&tb.addEventListener('click',function(){tm=tm==='auto'?'light':(tm==='light'?'dark':'auto');"
                + "try{localStorage.setItem('timchat_theme',tm);}catch(e){}applyTheme(tm);});"
                // ---- 筛选：时间范围 + 关键词（遍历一次，命中行显示 + 高亮，其余隐藏）----
                + "var kwIn=document.getElementById('kw'),goB=document.getElementById('go'),clB=document.getElementById('cl'),"
                + "da=document.getElementById('da'),db=document.getElementById('db'),cnt=document.getElementById('cnt');"
                + "var rows=[].slice.call(document.querySelectorAll('.msgs .row'));"
                + "var days=[].slice.call(document.querySelectorAll('.msgs .day'));"
                + "function dnum(v){return v?parseInt(String(v).replace(/[^0-9]/g,''),10):0;}"
                + "function hl(b,kw){if(!b)return;if(b.__t==null)b.__t=b.textContent;var t=b.__t;if(!kw){b.textContent=t;return;}"
                + "var low=t.toLowerCase(),kl=kw.toLowerCase(),i=0,j,out=document.createDocumentFragment();"
                + "while((j=low.indexOf(kl,i))>=0){if(j>i)out.appendChild(document.createTextNode(t.slice(i,j)));"
                + "var m=document.createElement('mark');m.className='hl';m.textContent=t.slice(j,j+kw.length);out.appendChild(m);i=j+kw.length;}"
                + "if(i<t.length)out.appendChild(document.createTextNode(t.slice(i)));b.textContent='';b.appendChild(out);}"
                + "function applyFilter(doJump){"
                + "var kw=kwIn?kwIn.value.trim():'';var A=da?dnum(da.value):0;var B=db?dnum(db.value):0;"
                + "if(A>B){var t=A;A=B;B=t;}"
                + "var on=(kw!==''||A>0||B>0);"
                + "if(!on){for(var i=0;i<rows.length;i++){rows[i].style.display='';var bb=rows[i].querySelector('.bubble');if(bb)hl(bb,'');}"
                + "for(var k=0;k<days.length;k++)days[k].style.display='';"
                + "if(cnt)cnt.textContent='共 '+rows.length+' 条';return;}"
                + "for(var k0=0;k0<days.length;k0++)days[k0].__ok=false;"
                + "var kl=kw.toLowerCase();var n=0;var first=null;"
                + "for(var i=0;i<rows.length;i++){var r=rows[i];"
                + "var d=dnum(r.getAttribute('data-d'));var ok=(A===0||d>=A)&&(B===0||d<=B);"
                + "var bb=r.querySelector('.bubble');"
                + "if(ok&&kl){var tt=(bb.__t!=null?bb.__t:bb.textContent).toLowerCase();if(tt.indexOf(kl)<0)ok=false;}"
                + "r.style.display=ok?'flex':'none';"
                + "if(ok){n++;if(!first)first=r;hl(bb,kw);}else if(bb&&bb.__t!=null){hl(bb,'');}"
                + "if(ok){var dd0=String(r.getAttribute('data-d'));for(var q=0;q<days.length;q++){if(days[q].getAttribute('data-dd')===dd0)days[q].__ok=true;}}"
                + "}"
                + "for(var k=0;k<days.length;k++){var dd=days[k].getAttribute('data-dd');"
                + "var dm=days[k].__ok;days[k].style.display=dm?'flex':'none';}"
                + "if(cnt)cnt.textContent='匹配 '+n+' 条';"
                + "if(doJump&&first)first.scrollIntoView({block:'center'});}"
                + "var go2=document.getElementById('go2');if(go2)go2.addEventListener('click',function(){applyFilter(true);});"
                + "if(clB)clB.addEventListener('click',function(){if(kwIn)kwIn.value='';if(da)da.value='';if(db)db.value='';applyFilter(false);});"
                + "if(kwIn)kwIn.addEventListener('keydown',function(e){if(e.key==='Enter'){e.preventDefault();applyFilter(true);}});"
                + "})();</script></body></html>";
    }
}
