package io.github.wlmosv_png.timchat;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.widget.Toast;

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
                    if (uin != null && nm != null && !nm.isEmpty()) groupName.put(uin, nm);
                }
                c.close();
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
        for (Chat ch : all) {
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
        boolean idxOk = writeChatsIndex(ctx, all);
        try { db.close(); } catch (Throwable ignored) {}
        deleteTree(work);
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
        DbCrypto.decrypt(ntMsg, plainMsg, uidHash);
        Log.i(TAG, "decrypted in " + (System.currentTimeMillis() - t0) + "ms");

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
                    if (uin != null && nm != null && !nm.isEmpty()) groupName.put(uin, nm);
                }
                c.close();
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

        // ---- 输出目录（临时）----
        File outDir = new File(work, "out");
        if (!outDir.mkdirs()) throw new IOException("无法创建输出目录");

        boolean wantTxt = cfg.formats.contains("txt");
        boolean wantMd = cfg.formats.contains("md");
        boolean wantHtml = cfg.formats.contains("html");
        boolean wantJson = cfg.formats.contains("json");
        boolean wantJsonl = cfg.formats.contains("jsonl");
        boolean wantCsv = cfg.formats.contains("csv");

        SimpleDateFormat dayF = new SimpleDateFormat("yyyy.MM.dd", Locale.CHINA);
        SimpleDateFormat timeF = new SimpleDateFormat("HH:mm:ss", Locale.CHINA);
        SimpleDateFormat fullF = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA);

        // ---- 合并格式的 writer ----
        Writer wMd = null, wJson = null, wJsonl = null, wCsv = null, wHtml = null;
        try {
            if (wantMd) wMd = newWriter(new File(outDir, "TIMChatExport.md"));
            if (wantJson) { wJson = newWriter(new File(outDir, "TIMChatExport.json")); wJson.write("[\n"); }
            if (wantJsonl) wJsonl = newWriter(new File(outDir, "TIMChatExport.jsonl"));
            if (wantCsv) { wCsv = newWriter(new File(outDir, "TIMChatExport.csv")); wCsv.write('\uFEFF' + "chat,chat_id,time,sender,type,text\n"); }
            if (wantHtml) {
                wHtml = newWriter(new File(outDir, "TIMChatExport.html"));
                StringBuilder nav = new StringBuilder();
                for (Chat ch : sel) {
                    int si = all.indexOf(ch) + 1;
                    nav.append("<a href=\"#c").append(si).append("\">").append(escHtml(ch.name)).append("</a>");
                }
                wHtml.write(htmlHead(fullF.format(new Date()), sel.size(), nav.toString()));
            }
            File chatsDir = null;
            if (wantTxt) { chatsDir = new File(outDir, "chats"); chatsDir.mkdirs(); }

            if (wMd != null) {
                wMd.write("# TIM 聊天记录\n\n导出时间：" + fullF.format(new Date()) + "\n\n"
                        + "会话 " + sel.size() + " 个\n\n---\n\n");
            }

            boolean firstJson = true;
            int chatSeq = 0, fileSeq = 0;
            // 导出 + 查看缓存一起：不管选没选，都写查看缓存
            long cached = 0;
            String firstCacheErr = null;
            for (Chat ch : all) {
                boolean picked = sel.contains(ch);
                chatSeq++;
                String cacheUri = "content://" + VIEW_AUTH + "/chat/" + Uri.encode(ch.id);

                Cursor c = null;
                Writer wTxt = null;
                OutputStream cacheOs = null;
                try {
                    boolean willExport = picked;
                    if (willExport) {
                        if (wMd != null) {
                            wMd.write("\n## " + escMd(ch.name) + "（" + (ch.group ? "群聊" : "私聊") + " · " + ch.count + " 条）\n\n");
                        }
                        if (wHtml != null) {
                            wHtml.write("<section class=\"chat\" id=\"c" + chatSeq + "\"><h2>" + escHtml(ch.name)
                                    + "<small>" + (ch.group ? "群聊" : "私聊") + " · " + ch.count + " 条</small></h2>");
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

                        String day = ts > 0 ? dayF.format(new Date(ts * 1000L)) : "时间未知";
                        String time = ts > 0 ? timeF.format(new Date(ts * 1000L)) : "--:--:--";
                        if (!day.equals(lastDay)) {
                            if (wTxt != null) wTxt.write("\n——— " + day + " ———\n");
                            if (wMd != null) wMd.write("\n### " + day + "\n\n");
                            if (wHtml != null) wHtml.write("<div class=\"day\">" + day + "</div>");
                            lastDay = day;
                        }
                        if (wTxt != null) wTxt.write(time + "  " + sender + "：" + text.replace("\n", "\n        ") + "\n");
                        if (wMd != null) wMd.write("- `" + time + "` **" + escMd(sender) + "**：" + escMd(text).replace("\n", "  \n  ") + "\n");
                        if (wHtml != null) {
                            wHtml.write("<div class=\"row" + (mine ? " me" : "") + "\"><div class=\"meta\"><b>"
                                    + escHtml(sender) + "</b><span>" + time + "</span></div><div class=\"bubble\">"
                                    + escHtml(text).replace("\n", "<br>") + "</div></div>");
                        }
                        if (wJson != null || wJsonl != null) {
                            String jo = "{\"chat\":\"" + jesc(ch.name) + "\",\"chatId\":\"" + jesc(ch.id) + "\",\"group\":" + ch.group
                                    + ",\"id\":\"" + mid + "\",\"time\":" + ts + ",\"sender\":\"" + jesc(sender)
                                    + "\",\"category\":\"" + cat + "\",\"text\":\"" + jesc(text) + "\"}";
                            if (wJson != null) { if (!firstJson) wJson.write(",\n"); wJson.write(jo); firstJson = false; }
                            if (wJsonl != null) wJsonl.write(jo + "\n");
                        }
                        if (wCsv != null) {
                            wCsv.write(csv(ch.name) + "," + csv(ch.id) + "," + csv(fullF.format(new Date(ts * 1000L)))
                                    + "," + csv(sender) + "," + csv(cat) + "," + csv(text) + "\n");
                        }
                        chatExported++;
                    }
                    if (cacheW != null) cacheW.close();
                    if (wTxt != null) {
                        if (picked) wTxt.write("\n—— 本次导出 " + chatExported + " 条 ——\n");
                        wTxt.close();
                    }
                    if (wHtml != null) wHtml.write("</section>");
                    if (picked) { selMsgs += chatExported; }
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
            if (wHtml != null) { wHtml.write(htmlTail()); wHtml.close(); }

            // ---- 写入 应用内查看 的会话索引 ----
            writeChatsIndex(ctx, all);

            // ---- 上传到 Downloads ----
            ArrayList<File> produced = new ArrayList<>();
            collectFiles(outDir, outDir, produced);
            int uploaded = 0;
            cleanupOld(ctx);

            if (cfg.zip && produced.size() > 0) {
                File zipFile = new File(work, "TIMChatExport.zip");
                zipDir(outDir, zipFile);
                String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
                upload(ctx, REL, "TIMChatExport-" + stamp + ".zip", "application/zip", zipFile);
                uploaded = 1;
            } else {
                for (File f : produced) {
                    String rel = f.getParentFile().getAbsolutePath().substring(outDir.getAbsolutePath().length());
                    rel = rel.replace('\\', '/');
                    if (rel.startsWith("/")) rel = rel.substring(1);
                    String mime = mimeOf(f.getName());
                    upload(ctx, REL + (rel.isEmpty() ? "" : rel + "/"), f.getName(), mime, f);
                    uploaded++;
                }
            }

            db.close();
            plainMsg.delete();
            Log.i(TAG, "done chats=" + sel.size() + " msgs=" + selMsgs + " cached=" + cached
                    + " files=" + uploaded + " cacheErr=" + firstCacheErr
                    + " in " + (System.currentTimeMillis() - t0) + "ms");
            return "已导出 " + sel.size() + " 个会话、" + selMsgs + " 条消息（" + uploaded + " 个文件）→ Download/TIMChatExport";
        } finally {
            try { if (wMd != null) wMd.close(); } catch (Throwable ignored) {}
            try { if (wJson != null) wJson.close(); } catch (Throwable ignored) {}
            try { if (wJsonl != null) wJsonl.close(); } catch (Throwable ignored) {}
            try { if (wCsv != null) wCsv.close(); } catch (Throwable ignored) {}
            try { if (wHtml != null) wHtml.close(); } catch (Throwable ignored) {}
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
        if (name.endsWith(".html")) return "text/html";
        if (name.endsWith(".json") || name.endsWith(".jsonl")) return "application/json";
        if (name.endsWith(".csv")) return "text/csv";
        if (name.endsWith(".md")) return "text/markdown";
        if (name.endsWith(".zip")) return "application/zip";
        return "text/plain";
    }

    private static void upload(Context ctx, String rel, String name, String mime, File src) throws IOException {
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.DISPLAY_NAME, name);
        v.put(MediaStore.Downloads.RELATIVE_PATH, rel);
        v.put(MediaStore.Downloads.MIME_TYPE, mime);
        v.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri u = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (u == null) throw new IOException("MediaStore insert failed: " + name);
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
    }

    /** 清掉上次导出的文件（只清 Download/TIMChatExport/ 和 Download/TIMChatExport/**） */
    private static void cleanupOld(Context ctx) {
        try {
            int n = ctx.getContentResolver().delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "RELATIVE_PATH LIKE ? OR RELATIVE_PATH = ? OR RELATIVE_PATH = ?",
                    new String[]{"Download/TIMChatExport/%", "Download/TIMChatExport/", "Download/TIMChatExport"});
            Log.i(TAG, "cleanup old files: " + n);
        } catch (Throwable t) {
            Log.w(TAG, "cleanup failed", t);
        }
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
        try (ZipOutputStream z = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(zip)))) {
            addZip(dir, dir, z);
        }
    }

    private static void addZip(File root, File cur, ZipOutputStream z) throws IOException {
        File[] fs = cur.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) addZip(root, f, z);
            else {
                String rel = f.getAbsolutePath().substring(root.getAbsolutePath().length() + 1).replace('\\', '/');
                z.putNextEntry(new ZipEntry(rel));
                try (FileInputStream in = new FileInputStream(f)) {
                    byte[] b = new byte[1 << 16];
                    int n;
                    while ((n = in.read(b)) > 0) z.write(b, 0, n);
                }
                z.closeEntry();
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

    private static String htmlHead(String time, int chats, String nav) {
        return "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>TIM 聊天记录</title><style>"
                + ":root{--bg:#0B0E14;--card:#141A24;--line:#1E2635;--ink:#E9EDF5;--ink2:#8B97AA;--acc:#3B82F6}"
                + "*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--ink);"
                + "font:15px/1.7 -apple-system,BlinkMacSystemFont,'PingFang SC','Noto Sans SC',sans-serif}"
                + ".wrap{max-width:760px;margin:0 auto;padding:28px 16px 60px}"
                + "h1{font-size:22px;margin:0 0 4px}.sub{color:var(--ink2);font-size:12px;margin:0 0 18px}"
                + "nav{position:sticky;top:0;background:var(--bg);padding:10px 0;border-bottom:1px solid var(--line);margin-bottom:8px}"
                + "nav a{display:inline-block;margin:2px 6px 2px 0;padding:4px 10px;border:1px solid var(--line);"
                + "border-radius:14px;color:var(--ink2);text-decoration:none;font-size:12px}"
                + ".chat{margin-top:26px}h2{font-size:17px;margin:0 0 4px}.chat small{color:var(--ink2);font-weight:400;margin-left:8px;font-size:12px}"
                + ".day{color:var(--ink2);font-size:12px;text-align:center;margin:14px 0 8px}"
                + ".row{display:flex;flex-direction:column;margin:8px 0;max-width:82%}"
                + ".row.me{margin-left:auto;align-items:flex-end}"
                + ".meta{font-size:11px;color:var(--ink2);margin:0 4px 3px}.meta b{font-weight:500;color:var(--ink2)}.meta span{margin-left:6px}"
                + ".bubble{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:8px 12px;white-space:pre-wrap;word-break:break-word}"
                + ".row.me .bubble{background:#1B3A66;border-color:#234E86}"
                + "nav{max-height:30vh;overflow:auto}"
                + "</style></head><body><div class=\"wrap\"><h1>TIM 聊天记录</h1>"
                + "<p class=\"sub\">" + escHtml(time) + " · " + chats + " 个会话</p>"
                + "<nav>" + nav + "</nav>";
    }

    private static String htmlTail() {
        return "</div></body></html>";
    }
}
