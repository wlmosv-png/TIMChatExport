package io.github.wlmosv_png.timchat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;

/** 一次导出的配置：由 App 界面组 JSON，通过广播传给 TIM 进程里的导出器。 */
public final class ExportConfig {
    /** null = 全部会话；非 null 时只导出这些 chatId */
    public HashSet<String> chatIds = null;
    /** 起始时间（秒，0=不限） */
    public long from = 0;
    /** 结束时间（秒，0=不限） */
    public long to = 0;
    /** all | text | media | file */
    public String types = "all";
    /** txt / md / html / json / jsonl / csv / zip */
    public ArrayList<String> formats = new ArrayList<>(Arrays.asList("txt", "html", "md", "json"));
    public boolean zip = false;
    /** 增量导出：只导出上次导出之后的新消息，并追加进已有文件（不删除旧文件） */
    public boolean incremental = false;
    /** 同时导出媒体附件（图片 / 语音 / 视频 / 文件）并在 HTML 里直接显示 */
    public boolean media = false;
    /** 只从本地缓存拿媒体（默认 false：本地缺失的图片会按 md5 从 QQ 图床在线补） */
    public boolean offlineMedia = false;

    public String toJson() {
        try {
            JSONObject o = new JSONObject();
            if (chatIds != null) {
                JSONArray a = new JSONArray();
                for (String s : chatIds) a.put(s);
                o.put("chats", a);
            }
            o.put("from", from);
            o.put("to", to);
            o.put("types", types);
            JSONArray f = new JSONArray();
            for (String s : formats) f.put(s);
            o.put("formats", f);
            o.put("zip", zip);
            o.put("incremental", incremental);
            o.put("media", media);
            o.put("offline", offlineMedia);
            return o.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    public static ExportConfig fromJson(String s) {
        ExportConfig c = new ExportConfig();
        c.formats.clear();
        c.formats.add("txt");
        if (s == null || s.isEmpty()) return c;
        try {
            JSONObject o = new JSONObject(s);
            if (o.has("chats")) {
                JSONArray a = o.getJSONArray("chats");
                HashSet<String> set = new HashSet<>();
                for (int i = 0; i < a.length(); i++) set.add(a.getString(i));
                c.chatIds = set;
            }
            c.from = o.optLong("from", 0);
            c.to = o.optLong("to", 0);
            c.types = o.optString("types", "all");
            JSONArray f = o.optJSONArray("formats");
            if (f != null && f.length() > 0) {
                // 指定了格式就严格用这些（原来先塞了 txt 再 add → 永远多出一个 txt）
                c.formats.clear();
                for (int i = 0; i < f.length(); i++) c.formats.add(f.getString(i));
            }
            c.zip = o.optBoolean("zip", false);
            c.incremental = o.optBoolean("incremental", false);
            c.media = o.optBoolean("media", false);
            c.offlineMedia = o.optBoolean("offline", false);
        } catch (Throwable ignored) {
        }
        return c;
    }

    /** 这个分类是否允许导出 */
    public boolean allow(String category) {
        if ("all".equals(types)) return true;
        if ("text".equals(types)) return "text".equals(category) || "sticker".equals(category)
                || "card".equals(category) || "call".equals(category) || "other".equals(category);
        if ("media".equals(types)) return "media".equals(category);
        if ("file".equals(types)) return "file".equals(category);
        return true;
    }
}
