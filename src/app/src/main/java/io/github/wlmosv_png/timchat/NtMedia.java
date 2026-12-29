package io.github.wlmosv_png.timchat;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 通过 TIM 自己的 QQNT 内核下载媒体（图片 / 语音 / 视频）。
 *
 * 官方「保存聊天记录里的媒体」走的就是这条链（ChatHistoryMultiActionApiImpl.saveMedia）：
 *   1) 反射拿到 IKernelService（QQAppInterface.getRuntimeService）→ getMsgService() (接口 u)
 *   2) getMsgsByMsgId(Contact, [msgId]) 取回 MsgRecord → elements → Pic/Ptt/VideoElement
 *   3) assembleMobileQQRichMediaFilePath(RichMediaFilePathInfo) 算出这张图/语音/视频的本地存放路径
 *   4) 若不存在 → getRichMediaElement(RichMediaElementGetReq) 触发内核下载（native 会带 rkey 拼 URL）
 *   5) 轮询该路径直到文件出现
 *
 * 失败的条目记入 miss 名单（下次不再重试）。
 *
 * 注意：模块的 ClassLoader 看不到 TIM 的类，必须用宿主 App 的 ClassLoader 做 Class.forName。
 */
final class NtMedia {
    static final String TAG = "TimChat";

    private static final String C_SVC = "com.tencent.qqnt.kernel.api.IKernelService";
    private static final String C_MSG_SVC = "com.tencent.qqnt.kernel.api.u";
    private static final String C_CONTACT = "com.tencent.qqnt.kernelpublic.nativeinterface.Contact";
    private static final String C_PATH_INFO = "com.tencent.qqnt.kernel.nativeinterface.RichMediaFilePathInfo";
    private static final String C_GET_REQ = "com.tencent.qqnt.kernel.nativeinterface.RichMediaElementGetReq";
    private static final String C_MSG_ELEM = "com.tencent.qqnt.kernel.nativeinterface.MsgElement";
    private static final String C_CB = "com.tencent.qqnt.kernel.nativeinterface.IMsgOperateCallback";

    private final Context ctx;
    private final File missFile;
    private final java.util.HashSet<String> miss;
    /** msgId → 结果（Boolean：true=成功回调，false=失败回调） */
    private final java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.atomic.AtomicReference<Boolean>> waiters
            = new java.util.concurrent.ConcurrentHashMap<>();

    private boolean inited = false;
    private String initErr = null;
    private Class<?> kSvc, kMsgSvc, kContact, kPathInfo, kGetReq, kElem, kCb;
    private Constructor<?> ctContact, ctPathInfo, ctGetReq;
    private Method getMsgService, getMsgsByMsgId, assemblePath, getRichMediaElement;

    NtMedia(Context ctx) {
        this.ctx = ctx;
        this.missFile = new File(ctx.getCacheDir(), "timchat_nt_media_miss.txt");
        this.miss = loadMiss();
    }

    private java.util.HashSet<String> loadMiss() {
        java.util.HashSet<String> h = new java.util.HashSet<>();
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(
                new java.io.FileInputStream(missFile), java.nio.charset.StandardCharsets.UTF_8))) {
            String l;
            while ((l = r.readLine()) != null) { l = l.trim(); if (l.length() > 0) h.add(l); }
        } catch (Throwable ignored) {}
        return h;
    }

    private void addMiss(String key) {
        try (java.io.FileWriter w = new java.io.FileWriter(missFile, true)) { w.write(key + "\n"); }
        catch (Throwable ignored) {}
    }

    private static Throwable cause(Throwable t) {
        return (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
    }

    /** 通过 TimEntry 记录的 TIM 前台 Activity 拿 AppRuntime（AppActivity.getAppRuntime） */
    private static Object getAppRuntime() {
        try {
            android.app.Activity a = TimEntry.currentActivity();
            if (a == null) return null;
            return a.getClass().getMethod("getAppRuntime").invoke(a);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 尝试初始化反射句柄；返回 null 表示成功，否则为失败原因 */
    private String init() {
        if (inited) return initErr;
        inited = true;
        try {
            // 模块的 ClassLoader 看不到 TIM 的类；要用宿主的 ClassLoader
            ClassLoader cl = null;
            Object app = getAppRuntime();
            if (app != null) cl = app.getClass().getClassLoader();
            if (cl == null) cl = NtMedia.class.getClassLoader();
            kSvc = Class.forName(C_SVC, false, cl);
            kMsgSvc = Class.forName(C_MSG_SVC, false, cl);
            kContact = Class.forName(C_CONTACT, false, cl);
            kPathInfo = Class.forName(C_PATH_INFO, false, cl);
            kGetReq = Class.forName(C_GET_REQ, false, cl);
            kElem = Class.forName(C_MSG_ELEM, false, cl);
            kCb = Class.forName(C_CB, false, cl);
            ctContact = kContact.getConstructor(int.class, String.class, String.class);
            ctPathInfo = kPathInfo.getConstructor(int.class, int.class, String.class, String.class,
                    int.class, int.class, byte[].class, String.class, boolean.class);
            ctGetReq = kGetReq.getConstructor(long.class, String.class, int.class, long.class,
                    int.class, int.class, String.class, long.class, int.class, int.class);
            getMsgService = kSvc.getMethod("getMsgService");
            getMsgsByMsgId = kMsgSvc.getMethod("getMsgsByMsgId", kContact, ArrayList.class, kCb);
            assemblePath = kMsgSvc.getMethod("assembleMobileQQRichMediaFilePath", kPathInfo);
            getRichMediaElement = kMsgSvc.getMethod("getRichMediaElement", kGetReq);
            // 注册内核消息监听：捕获 onRichMediaDownloadComplete 的结果（成功/失败码）
            try {
                Class<?> kListener = Class.forName("com.tencent.qqnt.kernel.nativeinterface.IKernelMsgListener", false, cl);
                Object listener = Proxy.newProxyInstance(kListener.getClassLoader(), new Class<?>[]{kListener},
                        (p, m, a) -> {
                            if ("onRichMediaDownloadComplete".equals(m.getName()) && a != null && a.length == 1 && a[0] != null) {
                                Object it = a[0];
                                try {
                                    long mid = ((Number) call(it, "getMsgId")).longValue();
                                    long ec = ((Number) call(it, "getFileErrCode")).longValue();
                                    Object st = call(it, "getTrasferStatus");
                                    Log.i(TAG, "nt: complete msgId=" + mid + " elemId=" + call(it, "getMsgElementId")
                                            + " path=" + call(it, "getFilePath") + " err=" + ec
                                            + " msg=" + call(it, "getFileErrMsg") + " step=" + call(it, "getStep")
                                            + " status=" + st);
                                    java.util.concurrent.atomic.AtomicReference<Boolean> w = waiters.get(mid);
                                    if (w != null) {
                                        // status=5 表示结束（失败 or 成功）。成功时由上层核验文件存在
                                        if (ec != 0 || (st instanceof Number && ((Number) st).intValue() == 5)) {
                                            w.compareAndSet(null, ec == 0);
                                        } else if (ec == 0) {
                                            // err=0 且非 5：已拿到文件（status=4 原图落盘），立刻放行
                                            w.compareAndSet(null, Boolean.TRUE);
                                        }
                                    }
                                } catch (Throwable t) { Log.w(TAG, "nt: listener ex " + t); }
                            }
                            return defVal(m.getReturnType());
                        });
                if (app != null) {
                    Object ks2 = app.getClass().getMethod("getRuntimeService", Class.class, String.class).invoke(app, kSvc, "");
                    if (ks2 != null) {
                        Object ms = kSvc.getMethod("getMsgService").invoke(ks2);
                        kMsgSvc.getMethod("addMsgListener", kListener).invoke(ms, listener);
                        Log.i(TAG, "nt: listener added");
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "nt: addMsgListener failed " + cause(t));
            }
            initErr = null;
            return null;
        } catch (Throwable t) {
            Throwable c = cause(t);
            Log.w(TAG, "nt init failed: " + c, c);
            initErr = "nt init: " + c;
            return initErr;
        }
    }

    /** 拿到 QQNT 内核的 MsgService（com.tencent.qqnt.kernel.api.u 实现）对象 */
    private Object getKernelMsgService() {
        try {
            Object app = getAppRuntime();
            if (app == null) { Log.w(TAG, "nt: no AppRuntime"); return null; }
            Method gr = app.getClass().getMethod("getRuntimeService", Class.class, String.class);
            Object ks = gr.invoke(app, kSvc, "");
            if (ks == null) { Log.w(TAG, "nt: getRuntimeService returned null"); return null; }
            return getMsgService.invoke(ks);
        } catch (Throwable t) {
            Throwable c = cause(t);
            Log.w(TAG, "nt: getKernelMsgService failed: " + c, c);
            return null;
        }
    }

    // ============================================================
    //  公共 API
    // ============================================================

    /**
     * 让 TIM 内核把一条消息里的某个媒体（type: 2 图 / 4 语音 / 5 视频）下载到本地。
     * 成功返回本地文件（存在、非空），失败返回 null。
     */
    File download(String chatId, boolean group, long msgId, int type, String md5hex, String fileName) {
        String missKey = String.valueOf(msgId) + "|" + type;
        if (miss.contains(missKey)) return null;
        String err = init();
        if (err != null) return null;   // init 失败不写 miss（下次还能重试）

        try {
            Object msgSvc = getKernelMsgService();
            if (msgSvc == null) { Log.w(TAG, "nt: msgSvc null"); return null; }

            // ① Contact：群聊 chatType=2、peerUid=群号；私聊 chatType=1、peerUid=对方 uid
            int chatType = group ? 2 : 1;
            Object contact = ctContact.newInstance(chatType, chatId, "");

            // ② getMsgsByMsgId 取回 MsgRecord
            final Object[] holder = new Object[1];
            final CountDownLatch latch = new CountDownLatch(1);
            InvocationHandler h = (proxy, method, args) -> {
                if ("onResult".equals(method.getName()) && args != null && args.length >= 3) {
                    try { holder[0] = args[2]; } catch (Throwable ignored) {}
                    latch.countDown();
                }
                return null;
            };
            Object cb = Proxy.newProxyInstance(kCb.getClassLoader(), new Class<?>[]{kCb}, h);
            ArrayList<Long> ids = new ArrayList<>();
            ids.add(msgId);
            getMsgsByMsgId.invoke(msgSvc, contact, ids, cb);
            if (!latch.await(6, TimeUnit.SECONDS)) {
                Log.w(TAG, "nt: getMsgsByMsgId timeout msgId=" + msgId);
                return null;
            }
            ArrayList<?> recs = (ArrayList<?>) holder[0];
            if (recs == null || recs.isEmpty()) {
                Log.w(TAG, "nt: no MsgRecord for " + msgId);
                addMiss(missKey);
                return null;
            }
            Object rec = recs.get(0);
            List<?> elems = (List<?>) rec.getClass().getMethod("getElements").invoke(rec);
            if (elems == null || elems.isEmpty()) return null;

            // ③ 找到对应类型的 element
            String elemField = type == 2 ? "picElement" : type == 4 ? "pttElement" : type == 5 ? "videoElement" : null;
            if (elemField == null) return null;
            Object elem = null, sub = null;
            for (Object e : elems) {
                if (e == null) continue;
                try {
                    Object s = kElem.getField(elemField).get(e);
                    if (s != null) { elem = e; sub = s; break; }
                } catch (Throwable ignored) {}
            }
            if (elem == null) { Log.w(TAG, "nt: no " + elemField + " in msg " + msgId); return null; }

            // 先看 element 自带路径（也许已经在本地）
            File local = getElementPath(type, sub);
            if (local != null && local.exists() && local.length() > 0) return local;
            Log.i(TAG, "nt: elem url=" + str(sub, "originImageUrl") + " uuid=" + str(sub, "fileUuid")
                    + " sub=" + n(sub, "picSubType") + " size=" + n(sub, "fileSize")
                    + " md5f=" + str(sub, "md5HexStr") + " fn=" + str(sub, "fileName"));

            // ④ 算本地目标路径（官方：RichMediaFilePathInfo → assembleMobileQQRichMediaFilePath）
            String path = null;
            try {
                Object info = buildPathInfo(type, sub);
                if (info != null) {
                    Object p = assemblePath.invoke(msgSvc, info);
                    if (p instanceof String && !((String) p).isEmpty()) path = (String) p;
                }
            } catch (Throwable t) {
                Log.w(TAG, "nt: assemblePath ex " + cause(t));
            }
            if (path != null) {
                File pf = new File(path);
                if (pf.exists() && pf.length() > 0) return pf;
            }

            // ⑤ 触发内核下载（官方：getRichMediaElement(RichMediaElementGetReq)）
            //    先注册 waiter 再调用，避免回调先于注册到达
            java.util.concurrent.atomic.AtomicReference<Boolean> holderW = new java.util.concurrent.atomic.AtomicReference<>(null);
            waiters.put(msgId, holderW);
            try {
                String peerUid = str(rec, "peerUid");
                if (peerUid == null || peerUid.isEmpty()) peerUid = chatId;
                int recChatType = (int) n(rec, "chatType");
                if (recChatType == 0) recChatType = chatType;
                long elemId = n(elem, "elementId");
                Object req = ctGetReq.newInstance(msgId, peerUid, recChatType, elemId,
                        1, 0, "", 0L, 0, 0);
                Log.i(TAG, "nt: req msg=" + msgId + " peer=" + peerUid + " ct=" + recChatType + " elemId=" + elemId
                        + " path=" + path + " md5=" + md5hex + " name=" + fileName);
                getRichMediaElement.invoke(msgSvc, req);
            } catch (Throwable t) {
                Log.w(TAG, "nt: getRichMediaElement ex " + cause(t));
            }

            // ⑥ 等内核的下载回调（onRichMediaDownloadComplete）。失败会立刻返回，成功则核验文件落地。
            long deadline = System.currentTimeMillis() + 15000;
            try {
                while (System.currentTimeMillis() < deadline) {
                    Boolean ok = holderW.get();
                    if (ok != null) {
                        if (!ok) { Log.w(TAG, "nt: download failed by kernel msgId=" + msgId + " type=" + type + " path=" + path); addMiss(missKey); return null; }
                        break;
                    }
                    try { Thread.sleep(50); } catch (InterruptedException ie) { break; }
                }
            } finally {
                waiters.remove(msgId);
            }
            // 回调说成功（或超时）都在磁盘上核验一次：用 path，然后 element，最后按 md5 找
            if (path != null) {
                File pf = new File(path);
                if (pf.exists() && pf.length() > 0) return pf;
            }
            File p2 = getElementPath(type, sub);
            if (p2 != null && p2.exists() && p2.length() > 0) return p2;
            File byMd5 = findByMd5(type, md5hex);
            if (byMd5 != null) return byMd5;
            Log.w(TAG, "nt: download timeout msgId=" + msgId + " type=" + type + " path=" + path);
            addMiss(missKey);
            return null;
        } catch (Throwable t) {
            Log.w(TAG, "nt: download failed msgId=" + msgId, t);
            addMiss(missKey);
            return null;
        }
    }

    // ============================================================
    //  构造请求对象
    // ============================================================

    /** 按官方 getPicOriginFilePath / getPttFilePath / getVideoFilePath 的规则拼 RichMediaFilePathInfo */
    private Object buildPathInfo(int type, Object sub) {
        try {
            if (type == 2) {   // Pic
                int picSubType = (int) n(sub, "picSubType");
                String md5 = str(sub, "md5HexStr");
                String fileName = str(sub, "fileName");
                byte[] ctxb = (byte[]) getField(sub, "importRichMediaContext");
                String uuid = str(sub, "fileUuid");
                return ctPathInfo.newInstance(2, picSubType, md5, fileName, 1, 0, ctxb, uuid, false);
            } else if (type == 4) {   // Ptt：elementType 4, elementSubType 3
                String md5 = str(sub, "md5HexStr");
                String fileName = str(sub, "fileName");
                byte[] ctxb = (byte[]) getField(sub, "importRichMediaContext");
                String uuid = str(sub, "fileUuid");
                return ctPathInfo.newInstance(4, 3, md5, fileName, 1, 0, ctxb, uuid, false);
            } else if (type == 5) {   // Video：elementType 5, elementSubType 0
                String md5 = str(sub, "videoMd5");
                String fileName = baseName(str(sub, "fileName"));
                byte[] ctxb = (byte[]) getField(sub, "importRichMediaContext");
                String uuid = str(sub, "fileUuid");
                return ctPathInfo.newInstance(5, 0, md5, fileName, 1, 0, ctxb, uuid, false);
            }
        } catch (Throwable t) {
            Log.w(TAG, "nt: buildPathInfo ex " + cause(t));
        }
        return null;
    }

    /** 从 element 的子对象取本地路径 */
    private File getElementPath(int type, Object sub) {
        try {
            if (sub == null) return null;
            String p = type == 2 ? str(sub, "sourcePath") : str(sub, "filePath");
            if (p == null || p.isEmpty()) return null;
            return new File(p);
        } catch (Throwable ignored) {}
        return null;
    }

    private static Object defVal(Class<?> rt) {
        if (rt == void.class) return null;
        if (rt == boolean.class) return false;
        if (rt == int.class) return 0;
        if (rt == long.class) return 0L;
        if (rt == short.class) return (short) 0;
        if (rt == byte.class) return (byte) 0;
        if (rt == char.class) return (char) 0;
        if (rt == float.class) return 0f;
        if (rt == double.class) return 0d;
        return null;
    }

    private static Object call(Object o, String getter) {
        try { return o.getClass().getMethod(getter).invoke(o); }
        catch (Throwable t) { return "?"; }
    }

    private static String baseName(String p) {
        if (p == null) return null;
        int i = p.lastIndexOf('/');
        return i >= 0 ? p.substring(i + 1) : p;
    }

    private Object getField(Object o, String field) {
        try { return o.getClass().getField(field).get(o); }
        catch (Throwable t) { return null; }
    }

    private static String str(Object o, String field) {
        try { Object v = o.getClass().getField(field).get(o); return v == null ? null : String.valueOf(v); }
        catch (Throwable t) { return null; }
    }

    private long n(Object o, String fieldOrGetter) {
        try {
            // 先试字段（MsgRecord.chatType / MsgElement.elementId 都是 public 字段）
            try {
                Field f = o.getClass().getField(fieldOrGetter);
                Object v = f.get(o);
                if (v instanceof Number) return ((Number) v).longValue();
            } catch (NoSuchFieldException nsf) {}
            String g = "get" + Character.toUpperCase(fieldOrGetter.charAt(0)) + fieldOrGetter.substring(1);
            Object v = o.getClass().getMethod(g).invoke(o);
            return v instanceof Number ? ((Number) v).longValue() : 0;
        } catch (Throwable t) { return 0; }
    }

    /** 常见目录按 md5 找文件（内核可能不回填 element 字段） */
    private File findByMd5(int type, String md5hex) {
        if (md5hex == null || md5hex.length() != 32) return null;
        String h = md5hex.toLowerCase(Locale.ROOT);
        try {
            if (type == 2) {
                File f = new File(ctx.getCacheDir(), "timchat_media/" + h);
                if (f.exists() && f.length() > 0) return f;
            }
            String base = "/storage/emulated/0/Android/data/com.tencent.tim/Tencent/Tim";
            String dir = type == 2 ? base + "/photo" : type == 4 ? base + "/639004458/ptt"
                    : "/storage/emulated/0/Android/data/com.tencent.tim/cache/superplayer";
            File d = new File(dir);
            if (d.isDirectory()) {
                File[] fs = d.listFiles();
                if (fs != null) for (File f : fs) {
                    if (f.getName().toLowerCase(Locale.ROOT).contains(h)) return f;
                    if (f.isDirectory()) {
                        File[] fs2 = f.listFiles();
                        if (fs2 != null) for (File f2 : fs2)
                            if (f2.getName().toLowerCase(Locale.ROOT).contains(h)) return f2;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }
}
