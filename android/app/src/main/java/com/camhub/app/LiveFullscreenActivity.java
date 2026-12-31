package com.camhub.app;

import android.annotation.SuppressLint;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 单路全屏实时画面：沉浸式横屏、160ms 轮询最新帧、双击退出。
 */
public class LiveFullscreenActivity extends AppCompatActivity {

    public static final String EXTRA_CAMERA_ID = "camera_id";
    public static final String EXTRA_CAMERA_NAME = "camera_name";

    private static final int POLL_MS = 160;
    private static final float MAX_ZOOM = 4f;

    private ImageView img;
    private TextView tvName;
    private ImageButton btnSound;
    private LiveAudioPlayer audioPlayer;
    private boolean soundOn = false;
    private boolean flipOn = false;
    private float zoomScale = 1f;
    private float zoomTx = 0f;
    private float zoomTy = 0f;
    private ScaleGestureDetector zoomDetector;
    private boolean multiTouchGesture = false;

    private int cameraId = -1;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService ptzIo = Executors.newSingleThreadExecutor();
    private boolean polling = false;
    private boolean busy = false;
    private boolean destroyed = false;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!polling || destroyed || cameraId <= 0) return;
            if (busy) {
                handler.postDelayed(this, 40);
                return;
            }
            busy = true;
            final int id = cameraId;
            io.execute(new Runnable() {
                @Override
                public void run() {
                    Bitmap bmp = null;
                    try {
                        byte[] data = ApiClient.get(getApplicationContext()).fetchFrame(id);
                        if (data != null && data.length > 0) {
                            bmp = BitmapFactory.decodeByteArray(data, 0, data.length);
                        }
                    } catch (Exception ignored) {
                    }
                    final Bitmap fbmp = bmp;
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            busy = false;
                            if (destroyed || !polling) return;
                            if (fbmp != null && img != null) {
                                img.setImageBitmap(fbmp);
                                applyZoomMatrix();
                            }
                            handler.postDelayed(tick, POLL_MS);
                        }
                    });
                }
            });
        }
    };

    @SuppressLint("ClickableViewAccessibility")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setBackgroundDrawableResource(android.R.color.black);
        setContentView(R.layout.activity_fullscreen);

        img = findViewById(R.id.img_fs);
        img.setScaleType(ImageView.ScaleType.MATRIX);
        img.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                       int oldLeft, int oldTop, int oldRight, int oldBottom) {
                applyZoomMatrix();
            }
        });
        tvName = findViewById(R.id.tv_fs_name);
        View btnClose = findViewById(R.id.btn_fs_close);
        btnSound = findViewById(R.id.btn_fs_sound);
        View root = findViewById(R.id.fs_root);

        cameraId = getIntent().getIntExtra(EXTRA_CAMERA_ID, -1);
        String name = getIntent().getStringExtra(EXTRA_CAMERA_NAME);
        if (cameraId <= 0) {
            finish();
            return;
        }
        tvName.setText(name == null ? ("摄像头 " + cameraId) : name);
        applyFlipPref();
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        audioPlayer = new LiveAudioPlayer(this);
        updateSoundUi();
        if (btnSound != null) {
            btnSound.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    setSoundOn(!soundOn);
                }
            });
        }

        boolean canPtz = getSharedPreferences("camhub_prefs", MODE_PRIVATE).getBoolean("perm_ptz", true);
        if (!canPtz) {
            View pad = findViewById(R.id.ptz_pad);
            if (pad != null) pad.setVisibility(View.GONE);
        }
        // 全屏云台控制按钮
        bindPtz(R.id.btn_ptz_up_left, "up-left");
        bindPtz(R.id.btn_ptz_up, "up");
        bindPtz(R.id.btn_ptz_up_right, "up-right");
        bindPtz(R.id.btn_ptz_left, "left");
        bindPtz(R.id.btn_ptz_stop, "stop");
        bindPtz(R.id.btn_ptz_right, "right");
        bindPtz(R.id.btn_ptz_down_left, "down-left");
        bindPtz(R.id.btn_ptz_down, "down");
        bindPtz(R.id.btn_ptz_down_right, "down-right");
        bindPtz(R.id.btn_ptz_zoom_out, "zoom_out");
        bindPtz(R.id.btn_ptz_zoom_in, "zoom_in");
        View homeBtn = bindPtz(R.id.btn_ptz_home, "home");
        if (homeBtn != null) {
            homeBtn.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    Toast.makeText(LiveFullscreenActivity.this, "正在把当前位置设为原位…", Toast.LENGTH_SHORT).show();
                    sendPtz("set_home", true);
                    return true;
                }
            });
        }

        final GestureDetector detector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                finish();
                return true;
            }
        });
        // 画面区域：双击退出 + 双指缩放/放大后单指平移 + 未放大时拖动控制云台
        final float dragThreshold = 44f * getResources().getDisplayMetrics().density;
        zoomDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScaleBegin(ScaleGestureDetector detector) {
                multiTouchGesture = true;
                return true;
            }

            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                zoomTo(zoomScale * detector.getScaleFactor(), detector.getFocusX(), detector.getFocusY());
                return true;
            }
        });
        img.setOnTouchListener(new View.OnTouchListener() {
            float downX, downY, lastX, lastY;
            String lastDir = null;
            long lastSendAt = 0L;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (event.getPointerCount() == 1 && !multiTouchGesture) {
                    detector.onTouchEvent(event);
                }
                zoomDetector.onTouchEvent(event);
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = lastX = event.getX();
                        downY = lastY = event.getY();
                        lastDir = null;
                        lastSendAt = 0L;
                        multiTouchGesture = false;
                        return true;
                    case MotionEvent.ACTION_POINTER_DOWN:
                        // 第二根手指按下：进入双指缩放，中止正在进行的云台拖动
                        multiTouchGesture = true;
                        if (lastDir != null) {
                            sendPtz("stop");
                            lastDir = null;
                        }
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        if (multiTouchGesture || event.getPointerCount() > 1) return true;
                        float x = event.getX(), y = event.getY();
                        if (zoomScale > 1.0005f) {
                            // 放大后：单指拖动画面平移（受边界限制）
                            panBy(x - lastX, y - lastY);
                            lastX = x;
                            lastY = y;
                            return true;
                        }
                        lastX = x;
                        lastY = y;
                        if (!getSharedPreferences("camhub_prefs", MODE_PRIVATE).getBoolean("perm_ptz", true)) return true;
                        float dx = x - downX;
                        float dy = y - downY;
                        float adx = Math.abs(dx), ady = Math.abs(dy);
                        if (adx < dragThreshold && ady < dragThreshold) return true;
                        String dir;
                        if (adx > ady * 2f) {
                            dir = dx > 0 ? "right" : "left";
                        } else if (ady > adx * 2f) {
                            dir = dy > 0 ? "down" : "up";
                        } else {
                            dir = (dy > 0 ? "down" : "up") + "-" + (dx > 0 ? "right" : "left");
                        }
                        long now = System.currentTimeMillis();
                        if (!dir.equals(lastDir) || now - lastSendAt > 520) {
                            lastDir = dir;
                            lastSendAt = now;
                            sendPtz(dir);
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (lastDir != null) {
                            sendPtz("stop");
                            lastDir = null;
                        }
                        multiTouchGesture = false;
                        return true;
                }
                return true;
            }
        });
        // 其余区域保留双击退出
        root.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                return detector.onTouchEvent(event);
            }
        });

        hideSystemBars();
    }

    /** 按当前缩放/平移与 180° 翻转状态重建画面显示矩阵（基础为 fitCenter）。 */
    private void applyZoomMatrix() {
        if (img == null) return;
        int vw = img.getWidth(), vh = img.getHeight();
        Drawable d = img.getDrawable();
        if (vw <= 0 || vh <= 0 || d == null) return;
        int dw = d.getIntrinsicWidth(), dh = d.getIntrinsicHeight();
        if (dw <= 0 || dh <= 0) return;
        float fit = Math.min((float) vw / dw, (float) vh / dh);
        float baseW = dw * fit, baseH = dh * fit;
        if (zoomScale <= 1.0005f) zoomScale = 1f;
        if (zoomScale > MAX_ZOOM) zoomScale = MAX_ZOOM;
        float maxTx = Math.max(0f, (baseW * zoomScale - vw) / 2f);
        float maxTy = Math.max(0f, (baseH * zoomScale - vh) / 2f);
        if (zoomTx > maxTx) zoomTx = maxTx;
        if (zoomTx < -maxTx) zoomTx = -maxTx;
        if (zoomTy > maxTy) zoomTy = maxTy;
        if (zoomTy < -maxTy) zoomTy = -maxTy;
        if (zoomScale == 1f) {
            zoomTx = 0f;
            zoomTy = 0f;
        }
        float cx = vw / 2f, cy = vh / 2f;
        Matrix m = new Matrix();
        m.postScale(fit, fit);
        m.postTranslate((vw - baseW) / 2f, (vh - baseH) / 2f);
        m.postScale(zoomScale, zoomScale, cx, cy);
        if (flipOn) m.postScale(-1f, -1f, cx, cy);
        m.postTranslate(zoomTx, zoomTy);
        img.setImageMatrix(m);
    }

    /** 以焦点 (fx, fy) 为中心缩放到目标倍数，并保持焦点下的画面内容不漂移。 */
    private void zoomTo(float targetScale, float fx, float fy) {
        if (img == null) return;
        if (targetScale < 1f) targetScale = 1f;
        if (targetScale > MAX_ZOOM) targetScale = MAX_ZOOM;
        float k = targetScale / zoomScale;
        if (Math.abs(k - 1f) < 0.0005f) return;
        float cx = img.getWidth() / 2f, cy = img.getHeight() / 2f;
        float dx = fx - cx, dy = fy - cy;
        zoomTx = dx - k * (dx - zoomTx);
        zoomTy = dy - k * (dy - zoomTy);
        zoomScale = targetScale;
        applyZoomMatrix();
    }

    /** 单指拖动画面：位移直接叠加到屏幕平移量，并由 applyZoomMatrix 限制在画面边界内。 */
    private void panBy(float dx, float dy) {
        zoomTx += dx;
        zoomTy += dy;
        applyZoomMatrix();
    }

    private void setSoundOn(boolean on) {
        soundOn = on;
        if (audioPlayer != null) {
            if (on) audioPlayer.play(cameraId);
            else audioPlayer.stop();
        }
        updateSoundUi();
    }

    private void updateSoundUi() {
        if (btnSound == null) return;
        btnSound.setImageResource(soundOn ? R.drawable.ic_sound_on : R.drawable.ic_sound_off);
        btnSound.setColorFilter(getResources().getColor(soundOn ? R.color.accent : R.color.white));
        btnSound.setContentDescription(soundOn ? "关闭声音" : "开启声音");
        btnSound.setAlpha(soundOn ? 1f : 0.9f);
    }

    /** 绑定一个云台控制按钮，点击后异步调用服务端 /api/cameras/{id}/ptz。 */
    private View bindPtz(int viewId, final String direction) {
        View btn = findViewById(viewId);
        if (btn == null) return null;
        btn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendPtz(direction);
            }
        });
        return btn;
    }

    private void sendPtz(final String direction) {
        sendPtz(direction, false);
    }

    private void sendPtz(final String direction, final boolean notifySetHome) {
        if (cameraId <= 0 || destroyed) return;
        if (!getSharedPreferences("camhub_prefs", MODE_PRIVATE).getBoolean("perm_ptz", true)) return;
        final int id = cameraId;
        ptzIo.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    ApiClient.get(getApplicationContext()).ptz(id, direction);
                    if (notifySetHome) {
                        handler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!destroyed) {
                                    Toast.makeText(LiveFullscreenActivity.this,
                                            "当前位置已设为原位", Toast.LENGTH_SHORT).show();
                                }
                            }
                        });
                    }
                } catch (final Exception e) {
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (destroyed) return;
                            String msg = e.getMessage();
                            if (msg == null || msg.isEmpty()) msg = "请求失败";
                            Toast.makeText(LiveFullscreenActivity.this, "云台控制失败：" + msg, Toast.LENGTH_SHORT).show();
                        }
                    });
                }
            }
        });
    }

    private void hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        WindowInsetsControllerCompat c = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (c != null) {
            c.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            c.hide(WindowInsetsCompat.Type.systemBars());
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    private void applyFlipPref() {
        if (img == null || cameraId <= 0) return;
        flipOn = getSharedPreferences("camhub_prefs", MODE_PRIVATE)
                .getBoolean("live_flip_" + cameraId, false);
        applyZoomMatrix();
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyFlipPref();
        polling = true;
        handler.post(tick);
        if (soundOn && audioPlayer != null && cameraId > 0) audioPlayer.play(cameraId);
    }

    @Override
    protected void onPause() {
        super.onPause();
        polling = false;
        handler.removeCallbacks(tick);
        if (audioPlayer != null) audioPlayer.stop();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        polling = false;
        handler.removeCallbacksAndMessages(null);
        if (audioPlayer != null) audioPlayer.release();
        io.shutdownNow();
        ptzIo.shutdownNow();
        super.onDestroy();
    }
}
