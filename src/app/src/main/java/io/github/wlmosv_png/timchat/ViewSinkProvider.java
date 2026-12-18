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
        } else if (p.startsWith("/chat/") && p.length() > 6) {
            target = new File(viewDir(c), chatFileName(p.substring(6)));
        } else {
            throw new FileNotFoundException(p);
        }
        int m = ParcelFileDescriptor.parseMode(mode == null ? "r" : mode);
        return ParcelFileDescriptor.open(target, m);
    }

    @Override
    public String getType(Uri uri) { return "text/tab-separated-values"; }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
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
        File d = viewDir(c);
        File[] fs = d.listFiles();
        int n = 0;
        if (fs != null) for (File f : fs) { if (f.delete()) n++; }
        return n;
    }
}
