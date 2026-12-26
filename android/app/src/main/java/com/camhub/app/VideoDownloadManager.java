package com.camhub.app;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.TextUtils;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 录像片段下载：带登录 Cookie 与回放令牌从服务端下载（服务端负责解密），
 * 保存到手机「下载/CamHub/」目录。Android 10+ 使用 MediaStore，无需存储权限；
 * Android 7–9 需要 WRITE_EXTERNAL_STORAGE 权限（由调用页面申请）。
 */
public final class VideoDownloadManager {

    public interface Callback {
        /** percent 为 0–99；-1 表示总大小未知。始终在主线程回调。 */
        void onProgress(int percent);

        /** savedPath 形如「下载/CamHub/CamHub_摄像头名_2026-01-01_08-15-30.mp4」。 */
        void onSuccess(String savedPath);

        void onError(Exception e);
    }

    private static final ExecutorService POOL = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private VideoDownloadManager() {
    }

    /** 生成人类可读的文件名：CamHub_摄像头名_2026-12-25_08-15-30.mp4 */
    public static String buildFileName(String cameraName, String date, String time) {
        String cam = sanitize(cameraName);
        if (cam.isEmpty()) cam = "camera";
        if (cam.length() > 24) cam = cam.substring(0, 24);
        String d = fmtDate(date);
        String t = fmtTime(time);
        StringBuilder sb = new StringBuilder("CamHub_").append(cam);
        if (!d.isEmpty()) sb.append("_").append(d);
        if (!t.isEmpty()) sb.append("_").append(t);
        sb.append(".mp4");
        return sb.toString();
    }

    public static void download(final Context context, final String urlOrPath, final String fileName,
                                final long estimatedSize, final Callback callback) {
        final Context app = context.getApplicationContext();
        POOL.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    String saved = doDownload(app, urlOrPath, fileName, estimatedSize, callback);
                    MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            callback.onSuccess(saved);
                        }
                    });
                } catch (final Exception e) {
                    MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            callback.onError(e);
                        }
                    });
                }
            }
        });
    }

    private static String doDownload(Context app, String urlOrPath, String fileName,
                                     long estimatedSize, Callback callback) throws Exception {
        HttpURLConnection conn = ApiClient.get(app).openFile(urlOrPath);
        Uri pendingUri = null;
        File outFile = null;
        boolean success = false;
        try {
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("Accept", "video/mp4, application/octet-stream, */*");
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK && code != 206) {
                String msg;
                if (code == 400) msg = "下载请求无效（HTTP 400）";
                else if (code == 401) msg = "登录已过期，请重新登录";
                else if (code == 403) msg = "回放已锁定，请重新输入回放密码";
                else if (code == 404) msg = "录像文件不存在";
                else msg = "下载失败（HTTP " + code + "）";
                throw new ApiClient.ApiException(code, msg);
            }
            long total = conn.getContentLengthLong();
            if (total <= 0) total = estimatedSize;

            ContentResolver resolver = app.getContentResolver();
            OutputStream os;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
                cv.put(MediaStore.Downloads.MIME_TYPE, "video/mp4");
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CamHub");
                cv.put(MediaStore.Downloads.IS_PENDING, 1);
                pendingUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (pendingUri == null) throw new IOException("无法在下载目录创建文件");
                os = resolver.openOutputStream(pendingUri);
                if (os == null) throw new IOException("无法写入下载目录");
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "CamHub");
                if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建下载目录");
                outFile = uniqueFile(dir, fileName);
                os = new FileOutputStream(outFile);
            }

            postProgress(callback, total > 0 ? 0 : -1);
            long done = 0;
            int lastPct = -2;
            try (InputStream in = conn.getInputStream(); OutputStream out = os) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    done += n;
                    if (total > 0) {
                        int pct = (int) Math.min(99, done * 100 / total);
                        if (pct != lastPct && (pct % 5 == 0 || pct >= 99)) {
                            lastPct = pct;
                            postProgress(callback, pct);
                        }
                    }
                }
                out.flush();
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                String actualName = fileName;
                try (Cursor c = resolver.query(pendingUri, new String[]{MediaStore.Downloads.DISPLAY_NAME}, null, null, null)) {
                    if (c != null && c.moveToFirst()) {
                        String s = c.getString(0);
                        if (!TextUtils.isEmpty(s)) actualName = s;
                    }
                } catch (Exception ignored) {
                }
                ContentValues doneCv = new ContentValues();
                doneCv.put(MediaStore.Downloads.IS_PENDING, 0);
                resolver.update(pendingUri, doneCv, null, null);
                success = true;
                return "下载/CamHub/" + actualName;
            } else {
                MediaScannerConnection.scanFile(app, new String[]{outFile.getAbsolutePath()}, new String[]{"video/mp4"}, null);
                success = true;
                return "下载/CamHub/" + outFile.getName();
            }
        } finally {
            conn.disconnect();
            if (!success) {
                if (pendingUri != null) {
                    try {
                        app.getContentResolver().delete(pendingUri, null, null);
                    } catch (Exception ignored) {
                    }
                }
                if (outFile != null) {
                    //noinspection ResultOfMethodCallIgnored
                    try {
                        outFile.delete();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

    private static void postProgress(final Callback callback, final int percent) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                callback.onProgress(percent);
            }
        });
    }

    private static File uniqueFile(File dir, String fileName) {
        File f = new File(dir, fileName);
        if (!f.exists()) return f;
        String base = fileName;
        String ext = "";
        int dot = fileName.lastIndexOf('.');
        if (dot > 0) {
            base = fileName.substring(0, dot);
            ext = fileName.substring(dot);
        }
        for (int i = 1; i < 1000; i++) {
            File n = new File(dir, base + "(" + i + ")" + ext);
            if (!n.exists()) return n;
        }
        return new File(dir, base + "_" + System.currentTimeMillis() + ext);
    }

    private static String sanitize(String s) {
        if (s == null) return "";
        String out = s.trim().replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        out = out.replaceAll("^_+|_+$", "");
        return out;
    }

    private static String fmtDate(String date) {
        String s = date == null ? "" : date.replace("-", "").trim();
        if (s.length() == 8) return s.substring(0, 4) + "-" + s.substring(4, 6) + "-" + s.substring(6, 8);
        return s;
    }

    private static String fmtTime(String time) {
        String s = time == null ? "" : time.replace(":", "").replace("-", "").trim();
        if (s.length() == 6) return s.substring(0, 2) + "-" + s.substring(2, 4) + "-" + s.substring(4, 6);
        return s;
    }
}