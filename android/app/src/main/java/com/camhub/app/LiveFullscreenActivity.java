package com.camhub.app;

import android.annotation.SuppressLint;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.GestureDetector;
import android.view.MotionEvent;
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

    private ImageView img;
    private TextView tvName;
    private ImageButton btnSound;
    private LiveAudioPlayer audioPlayer;
    private boolean soundOn = false;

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
                            if (fbmp != null && img != null) img.setImageBitmap(fbmp);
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
        // 画面区域：双击退出 + 拖动控制云台（上/下/左/右/四个斜方向）
        final float dragThreshold = 44f * getResources().getDisplayMetrics().density;
        img.setOnTouchListener(new View.OnTouchListener() {
            float downX, downY;
            String lastDir = null;
            long lastSendAt = 0L;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                detector.onTouchEvent(event);
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = event.getX();
                        downY = event.getY();
                        lastDir = null;
                        lastSendAt = 0L;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        if (!getSharedPreferences("camhub_prefs", MODE_PRIVATE).getBoolean("perm_ptz", true)) return true;
                        float dx = event.getX() - downX;
                        float dy = event.getY() - downY;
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
        boolean flip = getSharedPreferences("camhub_prefs", MODE_PRIVATE)
                .getBoolean("live_flip_" + cameraId, false);
        img.setRotation(flip ? 180f : 0f);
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
