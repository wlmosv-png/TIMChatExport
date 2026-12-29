package io.github.wlmosv_png.timchat;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 数据落地通道：TIM 进程里的导出器通过 content://io.github.wlmosv_png.timchat.view/...
 * 把"应用内查看"用的数据写进本 App 自己的目录（跨 uid，用 exported provider 实现）。
 *
 *   /chats.tsv       会话索引
 *   /chat/<id>       某个会话的消息（TSV：ts \t sender \t text）
 *   /（DELETE）      清空
 */
public final class ViewSinkProvider extends ContentProvider {
    public static final String AUTHORITY = "io.github.wlmosv_png.timchat.view";

    public static File viewDir(Context c) {
        File d = new File(c.getFilesDir(), "view");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static String chatFileName(String id) {
        return "chat_" + sanitize(id) + ".tsv";
    }

    private static String sanitize(String id) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-' || c == '.') b.append(c);
            else b.append('_');
        }
        return b.toString();
    }

    /** 导出文件名：保留中文和空格，只把路径分隔符\/控制字符换掉（不能和 chatFileName 一样只留 ASCII）。 */
    private static String safeExpName(String name) {
        if (name == null) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '/' || c == '\\' || c == 0 || c == '\n' || c == '\r' || c == '\t'
                    || c == ':' || c == '*' || c == '?' || c == '"' || c == '<' || c == '>' || c == '|') b.append('_');
            else b.append(c);
        }
        String s = b.toString();
        while (s.startsWith(".")) s = "_" + s.substring(1);
        return s;
    }

    @Override
    public boolean onCreate() { return true; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        Context c = getContext();
        if (c == null) throw new FileNotFoundException("no context");
        String p = uri.getPath();
        if (p == null) throw new FileNotFoundException("no path");
        File target;
        if ("/chats.tsv".equals(p)) {
            target = new File(viewDir(c), "chats.tsv");
        } else if ("/media.tsv".equals(p)) {
            target = new File(viewDir(c), "media.tsv");
        } else if ("/export_info.tsv".equals(p)) {
            target = new File(viewDir(c), "export_info.tsv");
        } else if (p.startsWith("/chat/") && p.length() > 6) {
            target = new File(viewDir(c), chatFileName(p.substring(6)));
        } else if (p.startsWith("/exp/") && p.length() > 5) {
            File ed = new File(viewDir(c), "exp");
            if (!ed.exists()) ed.mkdirs();
            target = new File(ed, safeExpName(android.net.Uri.decode(p.substring(5))));
        } else if (p.startsWith("/media/") && p.length() > 7) {
            // 模块内看媒体用：view/media/<image|video|voice|file>/<文件名>
            String rel = android.net.Uri.decode(p.substring(7));
            if (rel.indexOf("..") >= 0) throw new FileNotFoundException(p);
            File md = new File(viewDir(c), "media");
            target = new File(md, rel);
            File par = target.getParentFile();
            if (par != null && !par.exists()) par.mkdirs();
        } else {
            throw new FileNotFoundException(p);
        }
        int m = ParcelFileDescriptor.parseMode(mode == null ? "r" : mode);
        if (mode != null && mode.indexOf('w') >= 0) {
            // "w" 要真正截断旧文件（否则 exp_files.tsv 等会比新内容长时残留旧行 → 列表里冒出旧文件）
            m |= ParcelFileDescriptor.MODE_TRUNCATE | ParcelFileDescriptor.MODE_CREATE;
        }
        return ParcelFileDescriptor.open(target, m);
    }

    @Override
    public String getType(Uri uri) { return "text/tab-separated-values"; }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        Context c = getContext();
        if (c == null) return null;
        String p = uri == null ? null : uri.getPath();
        if ("/exp_list".equals(p)) {
            File ed = new File(viewDir(c), "exp");
            File[] fs = ed.listFiles();
            android.database.MatrixCursor m = new android.database.MatrixCursor(new String[]{"name"});
            if (fs != null) for (File f : fs) if (!f.isDirectory()) m.addRow(new Object[]{f.getName()});
            return m;
        }
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) { return null; }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        Context c = getContext();
        if (c == null) return 0;
        String p = uri == null ? null : uri.getPath();
        if ("/exp_clear".equals(p)) {
            File ed = new File(viewDir(c), "exp");
            File[] fs = ed.listFiles();
            int n = 0;
            if (fs != null) for (File f : fs) { deleteTree(f); n++; }
            return n;
        }
        if ("/media_clear".equals(p)) {
            File md = new File(viewDir(c), "media");
            File[] fs = md.listFiles();
            int n = 0;
            if (fs != null) for (File f : fs) { deleteTree(f); n++; }
            return n;
        }
        if (p != null && p.startsWith("/exp/") && p.length() > 5) {
            File ed = new File(viewDir(c), "exp");
            File f = new File(ed, safeExpName(android.net.Uri.decode(p.substring(5))));
            return f.delete() ? 1 : 0;
        }
        File d = viewDir(c);
        File[] fs = d.listFiles();
        int n = 0;
        if (fs != null) for (File f : fs) { if (deleteTree(f)) n++; }
        return n;
    }

    private static boolean deleteTree(File f) {
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs != null) for (File c : cs) deleteTree(c);
        }
        return f.delete();
    }
}
