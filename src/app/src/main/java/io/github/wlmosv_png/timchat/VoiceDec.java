package io.github.wlmosv_png.timchat;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 语音（TIM 的 .silk / .slk / .amr）→ 浏览器可播放的 WAV（16-bit PCM）。
 *
 * .silk/.slk 走 TIM 自带的 libcodecsilk.so：反射调同进程里的
 *   com.tencent.mobileqq.utils.SilkCodecWrapper（decode 模式）
 *   - 构造 (Context, false)
 *   - b(sampleRate, 0, 1) 取文件头第 0 字节的采样率索引
 *   - f(inFrame, outBuf, inLen, outBufLen) → 返回 PCM 字节数（0=失败）
 *   - release()
 * .amr 走系统 MediaCodec（audio/amr-nb, audio/amr-wb）。
 *
 * 全程在 TIM 进程内跑，不联网、不改源文件。解码失败时返回 false，
 * 调用方退回原来的「下载链接」展示。
 */
final class VoiceDec {
    static final String TAG = "TimChat";

    private VoiceDec() {}

    /** QQAudioUtils.a[]：silk 文件头第 0 字节的采样率索引表 */
    private static final int[] SR_TABLE = {8000, 12000, 16000, 24000, 36000, 44100, 48000};

    /**
     * 把 source（silk/slk/amr）转成 WAV 写到 dst（覆盖）。
     * @return 成功返回 true（dst 已是 16bit PCM WAV）
     */
    static boolean toWav(Context ctx, File source, File dst) {
        if (source == null || !source.isFile() || source.length() <= 0) return false;
        try {
            byte[] head = readHead(source, 16);
            if (isSilk(head)) {
                if (silkToWav(ctx, source, dst)) return true;
                Log.w(TAG, "voice silk decode failed: " + source.getName());
                return false;
            }
            if (isAmr(head)) {
                if (amrToWav(source, dst)) return true;
                Log.w(TAG, "voice amr decode failed: " + source.getName());
                return false;
            }
            // 有些 .slk 实际是裸 silk 帧（没有 #!SILK 头）：当成无头 silk 再试一次
            if (silkToWav(ctx, source, dst)) return true;
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "voice toWav failed: " + source, t);
            return false;
        }
    }

    private static byte[] readHead(File f, int n) throws IOException {
        byte[] b = new byte[n];
        int got = 0;
        try (FileInputStream in = new FileInputStream(f)) {
            int r;
            while (got < n && (r = in.read(b, got, n - got)) > 0) got += r;
        }
        if (got == n) return b;
        byte[] out = new byte[got];
        System.arraycopy(b, 0, out, 0, got);
        return out;
    }

    private static boolean isSilk(byte[] h) {
        if (h == null || h.length < 10) return false;
        // "#!SILK_V" 在偏移 1..8（第 0 字节是采样率索引）
        return (h[0] == 0x02 || h[0] == 0x03) && h[1] == '#' && h[2] == '!' && h[3] == 'S'
                && h[4] == 'I' && h[5] == 'L' && h[6] == 'K';
    }

    private static boolean isAmr(byte[] h) {
        if (h == null || h.length < 6) return false;
        // "#!AMR\n" 或 "#!AMR-WB\n"
        return h[0] == '#' && h[1] == '!' && h[2] == 'A' && h[3] == 'M' && h[4] == 'R';
    }

    // ============================================================
    // silk → pcm（TIM 的 SilkCodecWrapper）
    // ============================================================
    private static boolean silkToWav(Context ctx, File source, File dst) throws Exception {
        byte[] data = readAll(source);
        if (data.length < 12) return false;
        int sampleRate;
        int off;
        if (data.length > 10 && data[1] == '#' && data[2] == '!' && data[3] == 'S') {
            int idx = data[0] & 0xff;
            sampleRate = (idx >= 0 && idx < SR_TABLE.length) ? SR_TABLE[idx] : 24000;
            off = 10;
        } else {
            // 裸帧（没有 10 字节头）：默认 24k
            sampleRate = 24000;
            off = 0;
        }

        ClassLoader cl = ctx != null ? ctx.getClassLoader() : null;
        Class<?> wc;
        try { wc = Class.forName("com.tencent.mobileqq.utils.SilkCodecWrapper", false, cl); }
        catch (Throwable t) { wc = Class.forName("com.tencent.mobileqq.utils.SilkCodecWrapper"); }
        java.lang.reflect.Constructor<?> ctor = wc.getDeclaredConstructor(
                Class.forName("android.content.Context"), boolean.class);
        ctor.setAccessible(true);
        Object codec;
        try { codec = ctor.newInstance(ctx, false); }
        catch (Throwable t) {
            Log.w(TAG, "SilkCodecWrapper new failed", t);
            return false;
        }
        java.lang.reflect.Method b = wc.getMethod("b", int.class, int.class, int.class);
        java.lang.reflect.Method f = wc.getMethod("f", byte[].class, byte[].class, int.class, int.class);
        java.lang.reflect.Method rel = wc.getMethod("release");
        try {
            b.invoke(codec, sampleRate, 0, 1);
            byte[] out = new byte[4096];
            ByteArrayOutputStream pcm = new ByteArrayOutputStream();
            byte[] frame = new byte[2048];
            int pos = off;
            int frames = 0;
            while (pos + 2 <= data.length) {
                int flen = (data[pos] & 0xff) | ((data[pos + 1] & 0xff) << 8);
                pos += 2;
                if (flen <= 0) break;
                if (pos + flen > data.length) flen = data.length - pos;
                if (flen > frame.length) frame = new byte[flen];
                System.arraycopy(data, pos, frame, 0, flen);
                pos += flen;
                int n;
                try { n = (Integer) f.invoke(codec, frame, out, flen, out.length); }
                catch (Throwable t) { break; }
                if (n <= 0) continue;
                pcm.write(out, 0, Math.min(n, out.length));
                frames++;
            }
            if (frames == 0 || pcm.size() < 2) {
                Log.w(TAG, "voice silk: no pcm frames (" + frames + ")");
                return false;
            }
            writeWav(dst, pcm.toByteArray(), sampleRate, 1, 16);
            Log.i(TAG, "voice silk->wav " + source.getName() + " " + pcm.size() + "B pcm "
                    + sampleRate + "Hz " + frames + " frames");
            return true;
        } finally {
            try { rel.invoke(codec); } catch (Throwable ignored) {}
        }
    }

    // ============================================================
    // amr → pcm（系统 MediaCodec）
    // ============================================================
    private static boolean amrToWav(File source, File dst) {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec dec = null;
        try {
            ex.setDataSource(source.getAbsolutePath());
            if (ex.getTrackCount() <= 0) return false;
            MediaFormat fmt = ex.getTrackFormat(0);
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            if (mime == null) return false;
            ex.selectTrack(0);
            dec = MediaCodec.createDecoderByType(mime);
            dec.configure(fmt, null, null, 0);
            dec.start();
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            ByteArrayOutputStream pcm = new ByteArrayOutputStream();
            int sampleRate = fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 8000;
            boolean inDone = false;
            long timeout = 10000;
            while (true) {
                if (!inDone) {
                    int inIdx = dec.dequeueInputBuffer(timeout);
                    if (inIdx >= 0) {
                        ByteBuffer ib = dec.getInputBuffer(inIdx);
                        int sz = ex.readSampleData(ib, 0);
                        if (sz < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            dec.queueInputBuffer(inIdx, 0, sz, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int outIdx = dec.dequeueOutputBuffer(bi, timeout);
                if (outIdx >= 0) {
                    ByteBuffer ob = dec.getOutputBuffer(outIdx);
                    if (ob != null && bi.size > 0) {
                        byte[] chunk = new byte[bi.size];
                        ob.position(bi.offset);
                        ob.get(chunk, 0, bi.size);
                        pcm.write(chunk, 0, chunk.length);
                    }
                    dec.releaseOutputBuffer(outIdx, false);
                    if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (inDone) break;
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = dec.getOutputFormat();
                    if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                        sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                }
            }
            if (pcm.size() < 2) return false;
            writeWav(dst, pcm.toByteArray(), sampleRate, 1, 16);
            Log.i(TAG, "voice amr->wav " + source.getName() + " " + pcm.size() + "B pcm");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "voice amr decode failed", t);
            return false;
        } finally {
            try { if (dec != null) dec.stop(); } catch (Throwable ignored) {}
            try { if (dec != null) dec.release(); } catch (Throwable ignored) {}
            try { ex.release(); } catch (Throwable ignored) {}
        }
    }

    // ============================================================
    // WAV 封装（44 字节头 + PCM）
    // ============================================================
    private static void writeWav(File dst, byte[] pcm, int sampleRate, int channels, int bits) throws IOException {
        int byteRate = sampleRate * channels * bits / 8;
        int blockAlign = channels * bits / 8;
        File parent = dst.getParentFile();
        if (parent != null) parent.mkdirs();
        try (FileOutputStream out = new FileOutputStream(dst)) {
            ByteBuffer h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
            h.put("RIFF".getBytes("US-ASCII"));
            h.putInt(36 + pcm.length);
            h.put("WAVE".getBytes("US-ASCII"));
            h.put("fmt ".getBytes("US-ASCII"));
            h.putInt(16);
            h.putShort((short) 1);              // PCM
            h.putShort((short) channels);
            h.putInt(sampleRate);
            h.putInt(byteRate);
            h.putShort((short) blockAlign);
            h.putShort((short) bits);
            h.put("data".getBytes("US-ASCII"));
            h.putInt(pcm.length);
            out.write(h.array());
            out.write(pcm);
        }
    }

    private static byte[] readAll(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f);
             ByteArrayOutputStream bo = new ByteArrayOutputStream((int) Math.min(f.length(), 1 << 20))) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        }
    }
}
