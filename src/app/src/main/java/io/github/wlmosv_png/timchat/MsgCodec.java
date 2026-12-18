package io.github.wlmosv_png.timchat;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把 c2c_msg_table / group_msg_table 的 [40800] 消息体（protobuf）读成可读文本。
 *
 * 外层 wrapper 里可以有多个 40800 子消息（例如：引用回复 + 正文）；
 * 每个子消息的 45002 = 元素类型：
 *   1 文本(45101)  2 图片  3 文件(45402)  4 语音(45405 毫秒)  5 视频
 *   7 引用回复(47423 是被引用的消息体)  8 文件(45402)  10 分享卡片(47901 JSON)
 *   11 超级表情(80900 文字)  16 XML 卡片(48602)  21 音视频通话(48157 文字)
 */
final class MsgCodec {
    private MsgCodec() {}

    private static final Pattern P_BRIEF = Pattern.compile("brief=\"([^\"]*)\"");

    static String decode(byte[] blob) {
        if (blob == null || blob.length == 0) return "";
        Pb.Msg w = Pb.parse(blob);
        List<byte[]> contents = w.bins(40800);
        if (contents.isEmpty()) return decodeOne(blob);
        StringBuilder sb = new StringBuilder();
        for (byte[] c : contents) {
            String s = decodeOne(c);
            if (s == null || s.isEmpty()) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(s);
        }
        return sb.toString();
    }

    static String decodeOne(byte[] content) {
        Pb.Msg m = Pb.parse(content);
        int type = (int) m.num(45002, -1);
        switch (type) {
            case 1: {
                String t = m.str(45101);
                return t == null ? "" : t;
            }
            case 2:
                return "[图片]";
            case 3: {
                String n = m.str(45402);
                return n == null ? "[文件]" : "[文件] " + n;
            }
            case 8: {
                String n = m.str(45402);
                if (n != null) return "[文件] " + n;
                // 45003=1 的另一种引用消息：47710 是被引用的那条消息体
                byte[] q = m.bin(47710);
                if (q != null) {
                    String qs = decodeOne(q);
                    if (!qs.isEmpty()) return "「回复 " + qs.replace("\n", " ") + "」";
                }
                return "[文件]";
            }
            case 4: {
                long ms = m.num(45405, 0);
                return ms > 0 ? "[语音 " + fmtSec(ms) + "″]" : "[语音]";
            }
            case 5:
                return "[视频]";
            case 7: {
                byte[] q = m.bin(47423);
                String qs = q == null ? "" : decodeOne(q);
                if (qs.isEmpty()) return "[回复]";
                return "「回复 " + qs.replace("\n", " ") + "」";
            }
            case 6: {
                // QQ 经典表情：47602 是 "/呲牙" 这种名字
                String f = m.str(47602);
                if (f == null || f.isEmpty()) return "[表情]";
                if (f.startsWith("/")) f = f.substring(1);
                return "[" + f + "]";
            }
            case 14: {
                // markdown 文本（机器人/群欢迎语）：48701 是 "[@某人](mqqapi://...)..." 形式
                String md = m.str(48701);
                if (md == null) return "[卡片消息]";
                String t = md.replaceAll("\\[\\]\\([^)]*\\)", "");
                t = t.replaceAll("\\[([^\\]]+)\\]\\([^)]*\\)", "$1");
                t = t.replaceAll("\\n{3,}", "\n\n").trim();
                if (t.isEmpty()) return "[卡片消息]";
                return t;
            }
            case 17: {
                String t = null;
                byte[] c = m.bin(48751);
                if (c != null) {
                    Pb.Msg a = Pb.parse(c);
                    byte[] inner = a.bin(48753);
                    if (inner != null) t = Pb.parse(inner).str(48755);
                    if (t == null) t = a.str(48755);
                }
                if (t == null || t.isEmpty()) return "[卡片消息]";
                return "[卡片] " + t;
            }
            case 10: {
                String j = m.str(47901);
                String p = jsonStr(j, "prompt");
                if (p == null || p.isEmpty()) p = jsonStr(j, "title");
                if (p == null || p.isEmpty()) p = jsonStr(j, "desc");
                return (p == null || p.isEmpty()) ? "[分享]" : p;
            }
            case 11: {
                String t = m.str(80900);
                return (t == null || t.isEmpty()) ? "[表情]" : t;
            }
            case 16: {
                String x = m.str(48602);
                String b = null;
                if (x != null) {
                    Matcher mm = P_BRIEF.matcher(x);
                    if (mm.find()) b = mm.group(1);
                }
                return (b == null || b.isEmpty()) ? "[卡片消息]" : b;
            }
            case 21: {
                String t = m.str(48157);
                return (t == null || t.isEmpty()) ? "[视频通话]" : t;
            }
            default:
                return "[消息 type=" + type + "]";
        }
    }

    private static String fmtSec(long ms) {
        double s = ms / 1000.0;
        if (s < 10) return String.format(java.util.Locale.US, "%.1f", s);
        return String.valueOf(Math.round(s));
    }

    /** 从 JSON 字符串里取一个字符串字段（不依赖 org.json，容错）。 */
    private static String jsonStr(String json, String key) {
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

    /** 消息的分类（用于按内容筛选）：text / media / file / sticker / card / call / other */
    static String category(byte[] blob) {
        if (blob == null) return "other";
        Pb.Msg w = Pb.parse(blob);
        List<byte[]> cs = w.bins(40800);
        if (cs.isEmpty()) return "other";
        Pb.Msg first = Pb.parse(cs.get(0));
        int type = (int) first.num(45002, -1);
        if (type == 8 && first.bin(45402) == null) return "text";   // 47710 引用回复
        if (type == 7) return "text";
        return categoryOf(type);
    }

    static String categoryOf(int type) {
        switch (type) {
            case 1: return "text";
            case 2: case 4: case 5: case 11: return "media";
            case 3: return "file";
            case 8: return "file";
            case 6: return "sticker";
            case 10: case 14: case 16: case 17: return "card";
            case 21: return "call";
            default: return "other";
        }
    }
}
