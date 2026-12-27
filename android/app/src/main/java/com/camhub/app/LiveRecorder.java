package com.camhub.app;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Paint;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.text.TextUtils;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 本地录像：把实时预览画面按 8fps 编码成 H.264 MP4，保存到系统相册 Movies/CamHub。
 * 纯本地编码，不额外占用摄像头 RTSP 连接，也不影响服务端 5 分钟分段录像。
 */
public class LiveRecorder {

    public interface Listener {
        void onSaved(String displayName);
        void onError(String message);
    }

    private final Context appCtx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private volatile Bitmap latest;
    private volatile boolean running = false;
    private Thread worker;
    private File tempFile;
    private String displayName = "";
    private long startElapsed = 0L;

    private static class MuxState {
        int track = -1;
        boolean started = false;
        boolean eos = false;
        int samples = 0;
    }

    public LiveRecorder(Context ctx, Listener listener) {
        this.appCtx = ctx.getApplicationContext();
        this.listener = listener;
    }

    public boolean isRecording() {
        return running;
    }

    public int elapsedSeconds() {
        if (startElapsed <= 0L) return 0;
        return (int) Math.max(0, (SystemClock.elapsedRealtime() - startElapsed) / 1000L);
    }

    public boolean start(Bitmap firstFrame, boolean flip, String cameraName) {
        if (running || firstFrame == null) return false;
        int w = firstFrame.getWidth();
        int h = firstFrame.getHeight();
        if (w < 16 || h < 16) return false;
        if (w > 1280) {
            h = Math.round(h * 1280f / w);
            w = 1280;
        }
        w &= ~1;
        h &= ~1;
        if (w < 16 || h < 16) return false;

        final int fw = w;
        final int fh = h;
        latest = firstFrame;
        startElapsed = SystemClock.elapsedRealtime();
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(new Date());
        String safeName = TextUtils.isEmpty(cameraName) ? "摄像头" : cameraName;
        safeName = safeName.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        if (safeName.length() > 18) safeName = safeName.substring(0, 18);
        displayName = "CamHub_" + safeName + "_" + stamp + ".mp4";
        tempFile = new File(appCtx.getCacheDir(), "camhub_rec_" + System.currentTimeMillis() + ".mp4");
        running = true;
        final boolean fflip = flip;
        final String fname = displayName;
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                recordLoop(fw, fh, fflip, fname);
            }
        }, "camhub-live-recorder");
        worker.start();
        return true;
    }

    public void setLatestFrame(Bitmap frame) {
        if (frame != null) latest = frame;
    }

    /** 停止录制并异步封盘，保存完成后通过 Listener 回调。 */
    public void stop() {
        if (!running) return;
        running = false;
    }

    private void postError(final String msg) {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (listener != null) listener.onError(msg == null ? "录像失败" : msg);
            }
        });
    }

    private void postSaved(final String name) {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (listener != null) listener.onSaved(name);
            }
        });
    }

    private void recordLoop(int w, int h, boolean flip, String name) {
        MediaCodec codec = null;
        MediaMuxer muxer = null;
        boolean ok = false;
        String err = null;
        MuxState state = new MuxState();
        long lastPtsUs = 0L;
        try {
            MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", w, h);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, 2_500_000);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 8);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            codec = MediaCodec.createEncoderByType("video/avc");
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            muxer = new MediaMuxer(tempFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

            Bitmap scaled = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(scaled);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
            Rect dst = new Rect(0, 0, w, h);

            long start = SystemClock.elapsedRealtime();
            long nextFrame = start;
            while (running) {
                long now = SystemClock.elapsedRealtime();
                if (now < nextFrame) {
                    drain(codec, muxer, state, info, 0L);
                    try {
                        Thread.sleep(Math.min(30L, nextFrame - now));
                    } catch (InterruptedException e) {
                        break;
                    }
                    continue;
                }
                nextFrame += 125L; // 8fps
                if (nextFrame < now - 500L) nextFrame = now + 125L;

                Bitmap src = latest;
                if (src != null) {
                    canvas.save();
                    canvas.drawColor(Color.BLACK);
                    if (flip) {
                        canvas.translate(w, h);
                        canvas.rotate(180f);
                    }
                    canvas.drawBitmap(src, null, dst, paint);
                    canvas.restore();

                    int inIdx = codec.dequeueInputBuffer(20000L);
                    if (inIdx >= 0) {
                        Image img = codec.getInputImage(inIdx);
                        if (img == null) throw new IOException("当前设备编码器不支持图像帧输入");
                        fillImage(img, scaled);
                        long ptsUs = Math.max(1000L, (SystemClock.elapsedRealtime() - start) * 1000L);
                        lastPtsUs = ptsUs;
                        codec.queueInputBuffer(inIdx, 0, w * h * 3 / 2, ptsUs, 0);
                    }
                }
                drain(codec, muxer, state, info, 0L);
            }

            // 送 EOS 并等待编码器把缓存帧输出完
            boolean eosQueued = false;
            long deadline = SystemClock.elapsedRealtime() + 2500L;
            while (SystemClock.elapsedRealtime() < deadline && !state.eos) {
                if (!eosQueued) {
                    int inIdx = codec.dequeueInputBuffer(20000L);
                    if (inIdx >= 0) {
                        codec.queueInputBuffer(inIdx, 0, 0, lastPtsUs + 80000L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        eosQueued = true;
                    }
                }
                drain(codec, muxer, state, info, 5000L);
            }
            if (!state.started || state.samples <= 0) throw new IOException("编码器没有产生可用的视频帧");
            ok = true;
        } catch (Throwable t) {
            err = t.getMessage();
            if (err == null || err.isEmpty()) err = t.getClass().getSimpleName();
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Exception ignored) {
                }
                try {
                    codec.release();
                } catch (Exception ignored) {
                }
            }
            if (muxer != null) {
                try {
                    if (state.started) muxer.stop();
                } catch (Exception ignored) {
                }
                try {
                    muxer.release();
                } catch (Exception ignored) {
                }
            }
        }

        if (!ok) {
            if (tempFile != null) tempFile.delete();
            postError(err);
            return;
        }
        try {
            publish(tempFile, name);
            tempFile.delete();
            postSaved(name);
        } catch (Throwable t) {
            tempFile.delete();
            String msg = t.getMessage();
            postError("保存录像失败：" + (TextUtils.isEmpty(msg) ? t.getClass().getSimpleName() : msg));
        }
    }

    private static void drain(MediaCodec codec, MediaMuxer muxer, MuxState state,
                              MediaCodec.BufferInfo info, long timeoutUs) throws IOException {
        while (true) {
            int outIdx = codec.dequeueOutputBuffer(info, timeoutUs);
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) return;
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!state.started) {
                    state.track = muxer.addTrack(codec.getOutputFormat());
                    muxer.start();
                    state.started = true;
                }
                continue;
            }
            if (outIdx >= 0) {
                ByteBuffer out = codec.getOutputBuffer(outIdx);
                if (out != null && info.size > 0 && state.started) {
                    out.position(info.offset);
                    out.limit(info.offset + info.size);
                    muxer.writeSampleData(state.track, out, info);
                    state.samples++;
                }
                codec.releaseOutputBuffer(outIdx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    state.eos = true;
                    return;
                }
                timeoutUs = 0L; // 处理完一帧后继续非阻塞排空
                continue;
            }
            // INFO_OUTPUT_BUFFERS_CHANGED 等，忽略后继续
            if (timeoutUs > 0L) return;
        }
    }

    /** 把 ARGB Bitmap 写入 MediaCodec 的 YUV420 Flexible Image（支持 Planar / 带 stride 的缓冲）。 */
    private static void fillImage(Image image, Bitmap bmp) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int[] pixels = new int[w * h];
        bmp.getPixels(pixels, 0, w, 0, 0, w, h);
        Image.Plane[] planes = image.getPlanes();
        if (planes.length < 3) throw new IllegalStateException("编码器输入格式异常");

        ByteBuffer yBuf = planes[0].getBuffer();
        int yRowStride = planes[0].getRowStride();
        int yPixStride = planes[0].getPixelStride();
        for (int r = 0; r < h; r++) {
            int rowBase = r * w;
            int bufBase = r * yRowStride;
            for (int c = 0; c < w; c++) {
                int p = pixels[rowBase + c];
                int r0 = (p >> 16) & 0xFF;
                int g0 = (p >> 8) & 0xFF;
                int b0 = p & 0xFF;
                int y = ((66 * r0 + 129 * g0 + 25 * b0 + 128) >> 8) + 16;
                yBuf.put(bufBase + c * yPixStride, (byte) Math.max(16, Math.min(235, y)));
            }
        }

        ByteBuffer uBuf = planes[1].getBuffer();
        ByteBuffer vBuf = planes[2].getBuffer();
        int uRowStride = planes[1].getRowStride();
        int uPixStride = planes[1].getPixelStride();
        int vRowStride = planes[2].getRowStride();
        int vPixStride = planes[2].getPixelStride();
        int cw = w / 2;
        int ch = h / 2;
        for (int r = 0; r < ch; r++) {
            int row0 = (r * 2) * w;
            int row1 = row0 + w;
            int uBase = r * uRowStride;
            int vBase = r * vRowStride;
            for (int c = 0; c < cw; c++) {
                int i0 = row0 + c * 2;
                int i1 = row1 + c * 2;
                int p00 = pixels[i0], p01 = pixels[i0 + 1];
                int p10 = pixels[i1], p11 = pixels[i1 + 1];
                int rSum = ((p00 >> 16) & 255) + ((p01 >> 16) & 255) + ((p10 >> 16) & 255) + ((p11 >> 16) & 255);
                int gSum = ((p00 >> 8) & 255) + ((p01 >> 8) & 255) + ((p10 >> 8) & 255) + ((p11 >> 8) & 255);
                int bSum = (p00 & 255) + (p01 & 255) + (p10 & 255) + (p11 & 255);
                int r0 = rSum / 4, g0 = gSum / 4, b0 = bSum / 4;
                int u = ((-38 * r0 - 74 * g0 + 112 * b0 + 128) >> 8) + 128;
                int v = ((112 * r0 - 94 * g0 - 18 * b0 + 128) >> 8) + 128;
                uBuf.put(uBase + c * uPixStride, (byte) Math.max(16, Math.min(240, u)));
                vBuf.put(vBase + c * vPixStride, (byte) Math.max(16, Math.min(240, v)));
            }
        }
    }

    /** 把临时 MP4 发布到相册 Movies/CamHub；Android 10+ 用 MediaStore，旧系统写公共目录后通知媒体库扫描。 */
    private String publish(File src, String name) throws IOException {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = appCtx.getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.Video.Media.DISPLAY_NAME, name);
            v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            v.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/CamHub");
            v.put(MediaStore.Video.Media.IS_PENDING, 1);
            Uri uri = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IOException("无法在相册中创建录像文件");
            OutputStream os = null;
            InputStream in = null;
            try {
                os = cr.openOutputStream(uri);
                if (os == null) throw new IOException("无法写入相册");
                in = new FileInputStream(src);
                copy(in, os);
                os.flush();
            } catch (IOException e) {
                try {
                    cr.delete(uri, null, null);
                } catch (Exception ignored) {
                }
                throw e;
            } finally {
                closeQuietly(in);
                closeQuietly(os);
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Video.Media.IS_PENDING, 0);
            cr.update(uri, done, null, null);
            return name;
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "CamHub");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建录像目录");
        File out = new File(dir, name);
        InputStream in = null;
        OutputStream os = null;
        try {
            in = new FileInputStream(src);
            os = new FileOutputStream(out);
            copy(in, os);
            os.flush();
        } finally {
            closeQuietly(in);
            closeQuietly(os);
        }
        MediaScannerConnection.scanFile(appCtx, new String[]{out.getAbsolutePath()},
                new String[]{"video/mp4"}, null);
        return name;
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
            }
        }
    }
}
