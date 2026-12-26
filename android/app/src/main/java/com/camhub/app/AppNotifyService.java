package com.camhub.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.text.TextUtils;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * APP 通知后台轮询服务。
 *
 * CamHub 服务端不再外发 ntfy / Webhook，而是把移动侦测、摄像头离线/恢复、存储空间不足等
 * 告警写入服务端通知队列（GET /api/notifications）。本服务在前台服务里每 10 秒拉取一次队列，
 * 把新告警转成本机通知栏通知，并尽力附带事件快照。
 *
 * 首次连接时只记录服务端最新通知 ID 作为游标，不补发历史告警；退出登录时清空游标。
 */
public class AppNotifyService extends Service {

    public static final String PREFS = "camhub_prefs";
    private static final String K_ENABLED = "notify_service_enabled";

    private static final String CH_ALERTS = "camhub_alerts";
    private static final String CH_SERVICE = "camhub_service";
    private static final int NOTIF_SERVICE_ID = 9001;
    private static final long POLL_OK_MS = 10000L;
    private static final long POLL_ERR_MS = 30000L;
    private static final int MAX_SNAPSHOTS_PER_POLL = 3;
    private static final int MAX_SNAPSHOT_BYTES = 3 * 1024 * 1024;

    private volatile boolean running = false;
    private ExecutorService executor;
    private ApiClient api;
    private SharedPreferences prefs;

    /** 本地是否启用后台通知，默认开启；可在主界面右上角菜单「后台通知」中关闭。 */
    public static boolean isEnabled(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(K_ENABLED, true);
    }

    public static void setEnabled(Context ctx, boolean enabled) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(K_ENABLED, enabled).apply();
    }

    public static void start(Context ctx) {
        if (!isEnabled(ctx)) return;
        try {
            ContextCompat.startForegroundService(ctx, new Intent(ctx, AppNotifyService.class));
        } catch (Exception ignored) {
            // Android 12+ 后台启动前台服务可能被系统限制；下次回到 App 前台会自动再启动
        }
    }

    public static void stop(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, AppNotifyService.class));
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        api = ApiClient.get(this);
        createChannels();
        startForeground(NOTIF_SERVICE_ID, buildServiceNotification());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!ApiClient.get(this).hasSession() || !isEnabled(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (running) return START_STICKY;
        running = true;
        executor = Executors.newSingleThreadExecutor();
        executor.execute(new Runnable() {
            @Override
            public void run() {
                while (running) {
                    boolean ok = pollOnce();
                    if (!running) break;
                    try {
                        Thread.sleep(ok ? POLL_OK_MS : POLL_ERR_MS);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
        });
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /** 拉取一次通知队列；返回是否成功（用于决定下次轮询间隔）。 */
    private boolean pollOnce() {
        ApiClient client = ApiClient.get(this);
        if (!client.hasSession()) {
            stopSelf();
            return false;
        }
        try {
            long cursor = client.notifyCursor();
            if (cursor < 0) {
                // 首次连接：只取 latest_id 作为起点，不补发历史通知，避免登录瞬间通知栏被刷屏
                JSONObject init = client.get("/api/notifications?after_id=0&limit=1");
                long latest = init.optLong("latest_id", 0L);
                client.setNotifyCursor(Math.max(0L, latest));
                return true;
            }

            JSONObject r = client.get("/api/notifications?after_id=" + cursor + "&limit=50");
            long latest = r.optLong("latest_id", 0L);
            if (latest < cursor) {
                // 服务端数据库重建或通知被清空：重置游标，后续从新队列开始
                client.setNotifyCursor(Math.max(0L, latest));
                return true;
            }

            boolean enabled = r.optBoolean("enabled", true);
            JSONArray items = r.optJSONArray("items");
            long next = cursor;
            int snapshots = 0;
            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject it = items.optJSONObject(i);
                    if (it == null) continue;
                    long id = it.optLong("id", 0L);
                    if (id <= 0L) continue;
                    // 测试通知即使总开关/免打扰关闭也应在手机通知栏出现，方便确认 APP 通道可用
                    boolean isTest = "test".equals(it.optString("kind", ""));
                    if (enabled || isTest) {
                        Bitmap bmp = null;
                        String snap = it.optString("snapshot_url", "");
                        if (!TextUtils.isEmpty(snap) && snapshots < MAX_SNAPSHOTS_PER_POLL) {
                            bmp = fetchSnapshot(client, snap);
                            if (bmp != null) snapshots++;
                        }
                        postAlert(id, it, bmp);
                    }
                    if (id > next) {
                        next = id;
                        client.setNotifyCursor(next);
                    }
                }
            }
            long nextAfter = r.optLong("next_after", next);
            if (nextAfter > next) {
                next = nextAfter;
                client.setNotifyCursor(next);
            }
            return true;
        } catch (ApiClient.ApiException e) {
            if (e.isUnauthorized()) {
                running = false;
                stopSelf();
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private Bitmap fetchSnapshot(ApiClient client, String urlOrPath) {
        HttpURLConnection conn = null;
        try {
            conn = client.openFile(urlOrPath);
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(6000);
            int code = conn.getResponseCode();
            if (code != 200) return null;
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[16 * 1024];
                int n, total = 0;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_SNAPSHOT_BYTES) return null;
                    bos.write(buf, 0, n);
                }
                byte[] data = bos.toByteArray();
                return BitmapFactory.decodeByteArray(data, 0, data.length);
            }
        } catch (Exception ignored) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void postAlert(long id, JSONObject it, Bitmap snapshot) {
        if (!notificationsAllowed()) return;
        String title = it.optString("title", "");
        String body = it.optString("body", "");
        String camera = it.optString("camera_name", "");
        if (TextUtils.isEmpty(title)) {
            title = (TextUtils.isEmpty(camera) ? "CamHub" : camera) + " · 告警";
        }
        String kind = it.optString("kind", "");
        int cameraId = it.optInt("camera_id", 0);
        boolean openCamera = "motion".equals(kind) && cameraId > 0;
        if (TextUtils.isEmpty(body)) {
            body = openCamera ? "检测到移动侦测，点击打开该摄像头实时画面" : "检测到新的摄像头告警，点击查看详情";
        }
        int reqCode = (int) (id & 0x3fffffff);

        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CH_ALERTS)
                .setSmallIcon(R.drawable.ic_stat_camhub)
                .setColor(0xFFF5A623)
                .setContentTitle(title)
                .setContentText(body)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_EVENT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(openCamera
                        ? openCameraIntent(reqCode, cameraId, camera)
                        : openMainIntent(reqCode));
        double ts = it.optDouble("ts", 0d);
        if (ts > 0d) b.setWhen((long) (ts * 1000d));
        if (snapshot != null) {
            NotificationCompat.BigPictureStyle ps = new NotificationCompat.BigPictureStyle()
                    .bigPicture(snapshot)
                    .setBigContentTitle(title)
                    .setSummaryText(body);
            b.setStyle(ps);
            b.setLargeIcon(snapshot);
        } else {
            b.setStyle(new NotificationCompat.BigTextStyle().bigText(body));
        }

        NotificationManagerCompat nm = NotificationManagerCompat.from(this);
        try {
            nm.notify((int) (id & 0x3fffffff), b.build());
        } catch (SecurityException ignored) {
        }
    }

    private boolean notificationsAllowed() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return NotificationManagerCompat.from(this).areNotificationsEnabled();
    }

    private PendingIntent openMainIntent(int reqCode) {
        Intent i = new Intent(this, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(this, reqCode, i, flags);
    }

    /** 移动侦测通知点击后直接打开对应摄像头的全屏实时画面。 */
    private PendingIntent openCameraIntent(int reqCode, int cameraId, String cameraName) {
        Intent i = new Intent(this, MainActivity.class);
        i.setAction("com.camhub.app.action.OPEN_CAMERA");
        i.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        i.putExtra(MainActivity.EXTRA_OPEN_CAMERA_ID, cameraId);
        i.putExtra(MainActivity.EXTRA_OPEN_CAMERA_NAME, cameraName == null ? "" : cameraName);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(this, reqCode, i, flags);
    }

    private void createChannels() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;

        NotificationChannel alerts = new NotificationChannel(
                CH_ALERTS, "摄像头告警", NotificationManager.IMPORTANCE_HIGH);
        alerts.setDescription("移动侦测、摄像头离线/恢复、存储空间不足等告警");
        alerts.enableVibration(true);
        alerts.setVibrationPattern(new long[]{0, 250, 120, 250});
        alerts.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        alerts.setShowBadge(true);
        nm.createNotificationChannel(alerts);

        NotificationChannel service = new NotificationChannel(
                CH_SERVICE, "后台通知监听", NotificationManager.IMPORTANCE_LOW);
        service.setDescription("保持 CamHub 在后台接收摄像头告警（常驻低优先级通知，不响铃）");
        service.setSound(null, null);
        service.enableVibration(false);
        service.setShowBadge(false);
        nm.createNotificationChannel(service);
    }

    private Notification buildServiceNotification() {
        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CH_SERVICE)
                .setSmallIcon(R.drawable.ic_stat_camhub)
                .setColor(0xFFF5A623)
                .setContentTitle("CamHub 后台通知")
                .setContentText("正在接收移动侦测与摄像头异常告警")
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(openMainIntent(0));
        return b.build();
    }
}
