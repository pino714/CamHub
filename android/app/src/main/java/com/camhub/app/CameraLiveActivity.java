package com.camhub.app;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 单路实况页：默认竖屏不全屏，视频下方保留播放/暂停、声音、清晰度、全屏，
 * 并提供云台控制、截图、本地录制、画面翻转、镜头遮蔽（物理云台下转）。
 * 画面支持双指缩放（1~4 倍），放大后单指拖动平移画面；未放大时拖动画面控制云台。
 */
public class CameraLiveActivity extends AppCompatActivity {

    public static final String EXTRA_CAMERA_ID = "camera_id";
    public static final String EXTRA_CAMERA_NAME = "camera_name";
    public static final String EXTRA_PRIVACY_MASKED = "privacy_masked";

    private static final int RC_STORAGE = 4201;
    private static final int POLL_HIGH_MS = 160;
    private static final int POLL_LOW_MS = 300;
    private static final float MAX_ZOOM = 4f;

    private static class Feature {
        View root;
        ImageView icon;
        TextView label;
        String key;
    }

    private ImageView img;
    private TextView tvState;
    private TextView tvRecBadge;
    private View privacyOverlay;
    private LinearLayout featureRow;
    private View ptzPanel;
    private TextView tvSpeed;
    private TextView btnQuality;

    private Feature ptzFeature;
    private Feature snapshotFeature;
    private Feature recordFeature;
    private Feature flipFeature;
    private Feature maskFeature;

    private SharedPreferences prefs;
    private LiveAudioPlayer audioPlayer;
    private LiveRecorder recorder;

    private int cameraId = -1;
    private String cameraName = "";
    private boolean permPtz = true;
    private boolean flipOn = false;
    private boolean lowQuality = false;
    private boolean paused = false;
    private boolean soundOn = false;
    private boolean recording = false;
    private boolean maskBusy = false;
    private boolean privacyMasked = false;
    private int speedLevel = 2;
    private boolean polling = false;
    private boolean busy = false;
    private boolean destroyed = false;
    private boolean pendingSnapshot = false;
    private boolean pendingRecord = false;
    private Bitmap lastBitmap;
    private float zoomScale = 1f;
    private float zoomTx = 0f;
    private float zoomTy = 0f;
    private ScaleGestureDetector zoomDetector;
    private boolean multiTouchGesture = false;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService actionIo = Executors.newSingleThreadExecutor();
    private final ExecutorService ptzIo = Executors.newSingleThreadExecutor();

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!polling || destroyed || cameraId <= 0 || paused) return;
            if (privacyMasked) return; // 遮蔽期间暂停拉流，解除后再恢复
            if (busy) {
                handler.postDelayed(this, 40);
                return;
            }
            busy = true;
            final int id = cameraId;
            final boolean low = lowQuality;
            io.execute(new Runnable() {
                @Override
                public void run() {
                    Bitmap bmp = null;
                    String err = null;
                    try {
                        byte[] data = ApiClient.get(getApplicationContext()).fetchFrame(id, low);
                        if (data != null && data.length > 0) {
                            bmp = BitmapFactory.decodeByteArray(data, 0, data.length);
                        }
                    } catch (Exception e) {
                        err = e.getMessage();
                    }
                    final Bitmap fbmp = bmp;
                    final String ferr = err;
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            busy = false;
                            if (destroyed || !polling || paused) return;
                            if (fbmp != null) {
                                lastBitmap = fbmp;
                                if (img != null) {
                                    img.setImageBitmap(fbmp);
                                    applyZoomMatrix();
                                }
                                if (recorder != null) recorder.setLatestFrame(fbmp);
                                if (tvState != null && lastBitmap != null) tvState.setVisibility(View.GONE);
                            } else if (lastBitmap == null && tvState != null) {
                                tvState.setVisibility(View.VISIBLE);
                                tvState.setText(TextUtils.isEmpty(ferr) ? "等待画面…" : ("连接失败：" + ferr));
                            }
                            if (polling && !paused && !privacyMasked) {
                                handler.postDelayed(tick, low ? POLL_LOW_MS : POLL_HIGH_MS);
                            }
                        }
                    });
                }
            });
        }
    };

    private final Runnable recTick = new Runnable() {
        @Override
        public void run() {
            if (destroyed || !recording || recorder == null || tvRecBadge == null) return;
            int sec = recorder.elapsedSeconds();
            tvRecBadge.setText(String.format(Locale.getDefault(), "● REC %02d:%02d", sec / 60, sec % 60));
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_camera_live);

        cameraId = getIntent().getIntExtra(EXTRA_CAMERA_ID, -1);
        cameraName = getIntent().getStringExtra(EXTRA_CAMERA_NAME);
        if (cameraName == null) cameraName = "";
        privacyMasked = getIntent().getBooleanExtra(EXTRA_PRIVACY_MASKED, false);
        if (cameraId <= 0) {
            finish();
            return;
        }

        prefs = getSharedPreferences("camhub_prefs", Context.MODE_PRIVATE);
        permPtz = prefs.getBoolean("perm_ptz", true);
        flipOn = prefs.getBoolean("live_flip_" + cameraId, false);

        img = findViewById(R.id.img_live);
        img.setScaleType(ImageView.ScaleType.MATRIX);
        img.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                       int oldLeft, int oldTop, int oldRight, int oldBottom) {
                applyZoomMatrix();
            }
        });
        tvState = findViewById(R.id.tv_live_state);
        tvRecBadge = findViewById(R.id.tv_rec_badge);
        privacyOverlay = findViewById(R.id.privacy_overlay);
        featureRow = findViewById(R.id.feature_row);
        ptzPanel = findViewById(R.id.ptz_panel);
        tvSpeed = findViewById(R.id.tv_speed);
        btnQuality = findViewById(R.id.btn_quality);

        TextView title = findViewById(R.id.tv_live_title);
        title.setText(TextUtils.isEmpty(cameraName) ? ("摄像头 " + cameraId) : cameraName);

        // 视频区域按 16:9 设置高度
        View videoBox = findViewById(R.id.video_box);
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int videoH = Math.max(dp(190), Math.round(screenW * 9f / 16f));
        ViewGroup.LayoutParams vblp = videoBox.getLayoutParams();
        vblp.height = videoH;
        videoBox.setLayoutParams(vblp);

        findViewById(R.id.btn_back).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });

        audioPlayer = new LiveAudioPlayer(this);

        setupFeatureRow();
        setupVideoControls();
        setupPtzControls();
        setupVideoTouch();

        applyZoomMatrix();
        updatePauseUi();
        updateSoundUi();
        updateQualityUi();
        updateFlipUi();
        updateRecordUi();
        updateMaskUi();

        refreshCameraState();

        if (!privacyMasked) {
            if (tvState != null) {
                tvState.setVisibility(View.VISIBLE);
                tvState.setText("正在加载画面…");
            }
        }
    }

    private void setupFeatureRow() {
        if (permPtz) {
            ptzFeature = addFeature("ptz", R.drawable.ic_feat_ptz, "云台", new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    // 云台面板默认展示，点击仅保持选中
                    applyFeatureState(ptzFeature, true, false);
                    updateFlipUi();
                    updateRecordUi();
                    updateMaskUi();
                }
            });
            applyFeatureState(ptzFeature, true, false);
        }
        snapshotFeature = addFeature("snapshot", R.drawable.ic_feat_snapshot, "截图", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                takeSnapshot();
            }
        });
        recordFeature = addFeature("record", R.drawable.ic_feat_record, "录制", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleRecording();
            }
        });
        flipFeature = addFeature("flip", R.drawable.ic_feat_flip, "画面翻转", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleFlip();
            }
        });
        if (permPtz) {
            maskFeature = addFeature("mask", R.drawable.ic_feat_privacy, "镜头遮蔽", new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    togglePrivacyMask();
                }
            });
        }
        if (ptzPanel != null && !permPtz) ptzPanel.setVisibility(View.GONE);
    }

    private Feature addFeature(String key, int iconRes, String label, View.OnClickListener click) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.VERTICAL);
        item.setGravity(Gravity.CENTER_HORIZONTAL);
        item.setMinimumWidth(dp(68));
        item.setPadding(dp(4), dp(4), dp(4), dp(4));
        item.setClickable(true);
        item.setFocusable(true);

        ImageView icon = new ImageView(this);
        int size = dp(40);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(size, size);
        icon.setLayoutParams(ilp);
        icon.setPadding(dp(8), dp(8), dp(8), dp(8));
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        icon.setImageResource(iconRes);
        icon.setBackgroundResource(R.drawable.bg_feature_circle);

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(11f);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setTextColor(getResources().getColor(R.color.muted));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(4);
        tv.setLayoutParams(tlp);

        item.addView(icon);
        item.addView(tv);
        item.setOnClickListener(click);
        featureRow.addView(item);

        Feature f = new Feature();
        f.root = item;
        f.icon = icon;
        f.label = tv;
        f.key = key;
        return f;
    }

    private void applyFeatureState(Feature f, boolean active, boolean danger) {
        if (f == null) return;
        f.icon.setBackgroundResource(active
                ? (danger ? R.drawable.bg_feature_circle_danger : R.drawable.bg_feature_circle_active)
                : R.drawable.bg_feature_circle);
        f.icon.setColorFilter(getResources().getColor(active ? R.color.accent_dark : R.color.text));
        f.label.setTextColor(getResources().getColor(
                active ? (danger ? R.color.red : R.color.accent) : R.color.muted));
    }

    private void setupVideoControls() {
        findViewById(R.id.btn_pause).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                togglePause();
            }
        });
        findViewById(R.id.btn_sound).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (privacyMasked) {
                    toast("镜头遮蔽中，请先解除遮蔽");
                    return;
                }
                setSoundOn(!soundOn);
            }
        });
        btnQuality.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                lowQuality = !lowQuality;
                updateQualityUi();
                if (!paused && !privacyMasked) {
                    busy = false;
                    handler.removeCallbacks(tick);
                    handler.post(tick);
                }
            }
        });
        findViewById(R.id.btn_fullscreen).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent i = new Intent(CameraLiveActivity.this, LiveFullscreenActivity.class);
                i.putExtra(LiveFullscreenActivity.EXTRA_CAMERA_ID, cameraId);
                i.putExtra(LiveFullscreenActivity.EXTRA_CAMERA_NAME, cameraName);
                startActivity(i);
            }
        });
    }

    private void setupPtzControls() {
        if (!permPtz) return;
        bindPtz(R.id.btn_ptz_up_left, "up-left");
        bindPtz(R.id.btn_ptz_up, "up");
        bindPtz(R.id.btn_ptz_up_right, "up-right");
        bindPtz(R.id.btn_ptz_left, "left");
        bindPtz(R.id.btn_ptz_stop, "stop");
        bindPtz(R.id.btn_ptz_right, "right");
        bindPtz(R.id.btn_ptz_down_left, "down-left");
        bindPtz(R.id.btn_ptz_down, "down");
        bindPtz(R.id.btn_ptz_down_right, "down-right");

        View reset = findViewById(R.id.btn_ptz_reset);
        if (reset != null) {
            reset.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    sendPtz("home", "正在恢复已存位置…", "已恢复已存位置");
                }
            });
        }
        View save = findViewById(R.id.btn_set_home);
        if (save != null) {
            save.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    sendPtz("set_home", "正在保存当前位置…", "当前位置已保存");
                }
            });
        }
        View restore = findViewById(R.id.btn_restore_home);
        if (restore != null) {
            restore.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    sendPtz("home", "正在恢复已存位置…", "已恢复已存位置");
                }
            });
        }
        View up = findViewById(R.id.btn_speed_up);
        View down = findViewById(R.id.btn_speed_down);
        if (up != null) {
            up.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (speedLevel < 5) speedLevel++;
                    updateSpeedUi();
                }
            });
        }
        if (down != null) {
            down.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (speedLevel > 1) speedLevel--;
                    updateSpeedUi();
                }
            });
        }
        updateSpeedUi();
    }

    private void updateSpeedUi() {
        if (tvSpeed != null) tvSpeed.setText(String.valueOf(speedLevel));
    }

    private double speedValue() {
        return Math.max(0.2, Math.min(1.0, 0.2 * speedLevel));
    }

    private void bindPtz(int viewId, final String direction) {
        View btn = findViewById(viewId);
        if (btn == null) return;
        btn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendPtz(direction, null, null);
            }
        });
    }

    private void sendPtz(final String direction, final String startMsg, final String doneMsg) {
        if (cameraId <= 0 || destroyed) return;
        if (!permPtz) {
            toast("当前账户没有云台控制权限");
            return;
        }
        if (privacyMasked) {
            toast("镜头遮蔽中，请先解除遮蔽");
            return;
        }
        if (startMsg != null) toast(startMsg);
        final int id = cameraId;
        final double speed = speedValue();
        ptzIo.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    ApiClient.get(getApplicationContext()).ptz(id, direction, speed, 0.5);
                    if (doneMsg != null) {
                        handler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!destroyed) toast(doneMsg);
                            }
                        });
                    }
                } catch (final Exception e) {
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!destroyed) toast("云台控制失败：" + errorMsg(e));
                        }
                    });
                }
            }
        });
    }

    private void setupVideoTouch() {
        if (img == null) return;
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
                if (privacyMasked) return false;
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
                            sendPtz("stop", null, null);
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
                        if (!permPtz) return true;
                        float dx = x - downX;
                        float dy = y - downY;
                        float adx = Math.abs(dx), ady = Math.abs(dy);
                        if (adx < dragThreshold && ady < dragThreshold) return true;
                        String dir;
                        if (adx > ady * 2f) dir = dx > 0 ? "right" : "left";
                        else if (ady > adx * 2f) dir = dy > 0 ? "down" : "up";
                        else dir = (dy > 0 ? "down" : "up") + "-" + (dx > 0 ? "right" : "left");
                        long now = System.currentTimeMillis();
                        if (!dir.equals(lastDir) || now - lastSendAt > 520) {
                            lastDir = dir;
                            lastSendAt = now;
                            sendPtz(dir, null, null);
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (lastDir != null) {
                            sendPtz("stop", null, null);
                            lastDir = null;
                        }
                        multiTouchGesture = false;
                        return true;
                }
                return true;
            }
        });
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

    private void togglePause() {
        paused = !paused;
        if (paused) {
            polling = false;
            handler.removeCallbacks(tick);
            setSoundOn(false);
            if (tvState != null) {
                tvState.setVisibility(View.VISIBLE);
                tvState.setText("已暂停");
            }
        } else {
            polling = true;
            if (tvState != null) {
                if (lastBitmap == null) {
                    tvState.setVisibility(View.VISIBLE);
                    tvState.setText("正在加载画面…");
                } else {
                    tvState.setVisibility(View.GONE);
                }
            }
            if (!privacyMasked) {
                handler.removeCallbacks(tick);
                handler.post(tick);
            }
        }
        updatePauseUi();
    }

    private void updatePauseUi() {
        ImageButton btn = findViewById(R.id.btn_pause);
        if (btn == null) return;
        btn.setImageResource(paused ? R.drawable.ic_play : R.drawable.ic_pause);
        btn.setColorFilter(getResources().getColor(R.color.white));
        btn.setContentDescription(paused ? "继续播放" : "暂停画面");
    }

    private void setSoundOn(boolean on) {
        soundOn = on;
        if (audioPlayer != null) {
            if (on && !paused && !privacyMasked) audioPlayer.play(cameraId);
            else audioPlayer.stop();
        }
        updateSoundUi();
    }

    private void updateSoundUi() {
        ImageButton btn = findViewById(R.id.btn_sound);
        if (btn == null) return;
        btn.setImageResource(soundOn ? R.drawable.ic_sound_on : R.drawable.ic_sound_off);
        btn.setColorFilter(getResources().getColor(soundOn ? R.color.accent : R.color.white));
        btn.setContentDescription(soundOn ? "关闭声音" : "开启声音");
        btn.setAlpha(soundOn ? 1f : 0.9f);
    }

    private void updateQualityUi() {
        if (btnQuality == null) return;
        btnQuality.setText(lowQuality ? "流畅" : "高清");
        btnQuality.setContentDescription("清晰度：" + (lowQuality ? "流畅" : "高清") + "，点击切换");
    }

    private void toggleFlip() {
        flipOn = !flipOn;
        prefs.edit().putBoolean("live_flip_" + cameraId, flipOn).apply();
        if (img != null) applyZoomMatrix();
        updateFlipUi();
        toast(flipOn ? "画面已翻转 180°（APP 实时画面、截图与本地录像同步生效）" : "画面已恢复原始方向");
    }

    private void updateFlipUi() {
        applyFeatureState(flipFeature, flipOn, false);
    }

    private void updateRecordUi() {
        if (recordFeature == null) return;
        applyFeatureState(recordFeature, recording, true);
        recordFeature.label.setText(recording ? "录制中" : "录制");
        if (tvRecBadge != null) tvRecBadge.setVisibility(recording ? View.VISIBLE : View.GONE);
    }

    private void updateMaskUi() {
        if (privacyOverlay != null) {
            privacyOverlay.setVisibility(privacyMasked ? View.VISIBLE : View.GONE);
        }
        if (ptzPanel != null) ptzPanel.setAlpha(privacyMasked ? 0.45f : 1f);
        if (maskFeature != null) {
            applyFeatureState(maskFeature, privacyMasked, true);
            maskFeature.label.setText(privacyMasked ? "解除遮蔽" : "镜头遮蔽");
            maskFeature.root.setAlpha(maskBusy ? 0.5f : 1f);
        }
        if (privacyMasked) {
            if (soundOn) setSoundOn(false);
            if (tvState != null) tvState.setVisibility(View.GONE);
        } else if (!paused && tvState != null && lastBitmap != null) {
            tvState.setVisibility(View.GONE);
        }
    }

    private void togglePrivacyMask() {
        if (maskBusy || destroyed) return;
        if (!permPtz) {
            toast("当前账户没有云台控制权限");
            return;
        }
        final boolean target = !privacyMasked;
        maskBusy = true;
        updateMaskUi();
        toast(target ? "正在将镜头转向底部…" : "正在恢复原视角…");
        actionIo.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    ApiClient.get(getApplicationContext()).privacyMask(cameraId, target);
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            maskBusy = false;
                            if (destroyed) return;
                            privacyMasked = target;
                            if (!target) {
                                polling = true;
                                handler.removeCallbacks(tick);
                                if (!paused) handler.post(tick);
                            } else {
                                handler.removeCallbacks(tick);
                            }
                            updateMaskUi();
                            toast(target ? "镜头已转向底部并遮蔽" : "已解除镜头遮蔽，恢复原视角");
                        }
                    });
                } catch (final Exception e) {
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            maskBusy = false;
                            if (destroyed) return;
                            updateMaskUi();
                            toast((target ? "镜头遮蔽失败：" : "解除遮蔽失败：") + errorMsg(e));
                        }
                    });
                }
            }
        });
    }

    private void takeSnapshot() {
        if (lastBitmap == null) {
            toast("暂无画面可截图");
            return;
        }
        if (Build.VERSION.SDK_INT < 29
                && ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            pendingSnapshot = true;
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, RC_STORAGE);
            return;
        }
        final Bitmap src = lastBitmap;
        final boolean flip = flipOn;
        actionIo.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap out = src;
                try {
                    if (flip) out = rotate180(src);
                    String name = buildFileName("jpg", "CamHub_", true);
                    saveImage(out, name);
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!destroyed) toast("截图已保存到相册");
                        }
                    });
                } catch (final Exception e) {
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!destroyed) toast("截图保存失败：" + errorMsg(e));
                        }
                    });
                } finally {
                    if (out != null && out != src) {
                        try {
                            out.recycle();
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        });
    }

    private void toggleRecording() {
        if (recording) {
            LiveRecorder r = recorder;
            recorder = null;
            recording = false;
            handler.removeCallbacks(recTick);
            if (r != null) r.stop();
            updateRecordUi();
            toast("正在保存录像…");
            return;
        }
        if (privacyMasked) {
            toast("镜头遮蔽中，无法开始录制");
            return;
        }
        if (lastBitmap == null) {
            toast("暂无画面可录制");
            return;
        }
        if (Build.VERSION.SDK_INT < 29
                && ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            pendingRecord = true;
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, RC_STORAGE);
            return;
        }
        final LiveRecorder[] rbox = new LiveRecorder[1];
        final LiveRecorder r = new LiveRecorder(this, new LiveRecorder.Listener() {
            @Override
            public void onSaved(String displayName) {
                if (destroyed || recorder != rbox[0]) return;
                recording = false;
                handler.removeCallbacks(recTick);
                updateRecordUi();
                toast("录像已保存到相册：" + displayName);
            }

            @Override
            public void onError(String message) {
                if (destroyed || recorder != rbox[0]) return;
                recording = false;
                handler.removeCallbacks(recTick);
                updateRecordUi();
                toast("录像失败：" + message);
            }
        });
        rbox[0] = r;
        if (r.start(lastBitmap, flipOn, cameraName)) {
            recorder = r;
            recording = true;
            updateRecordUi();
            handler.removeCallbacks(recTick);
            handler.post(recTick);
            toast("开始录制（本地保存 MP4）");
        } else {
            toast("当前设备不支持本地录像");
        }
    }

    private void refreshCameraState() {
        actionIo.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject o = ApiClient.get(getApplicationContext()).get("/api/cameras");
                    JSONArray arr = o.optJSONArray("cameras");
                    if (arr == null) return;
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject it = arr.optJSONObject(i);
                        if (it != null && it.optInt("id", -1) == cameraId) {
                            final boolean masked = it.optBoolean("privacy_masked", false);
                            handler.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (destroyed || masked == privacyMasked) return;
                                    privacyMasked = masked;
                                    if (!masked && !paused) {
                                        polling = true;
                                        handler.removeCallbacks(tick);
                                        handler.post(tick);
                                    }
                                    updateMaskUi();
                                }
                            });
                            break;
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        });
    }

    private Bitmap rotate180(Bitmap src) {
        Matrix m = new Matrix();
        m.postRotate(180f);
        return Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
    }

    private String buildFileName(String ext, String prefix, boolean upperExt) {
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(new Date());
        String safe = TextUtils.isEmpty(cameraName) ? "摄像头" : cameraName;
        safe = safe.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        if (safe.length() > 18) safe = safe.substring(0, 18);
        return prefix + safe + "_" + stamp + "." + ext;
    }

    private void saveImage(Bitmap bmp, String name) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            v.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/CamHub");
            v.put(MediaStore.Images.Media.IS_PENDING, 1);
            Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new java.io.IOException("无法在相册中创建截图文件");
            OutputStream os = null;
            try {
                os = cr.openOutputStream(uri);
                if (os == null) throw new java.io.IOException("无法写入相册");
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, 95, os)) {
                    throw new java.io.IOException("截图编码失败");
                }
                os.flush();
            } catch (Exception e) {
                try {
                    cr.delete(uri, null, null);
                } catch (Exception ignored) {
                }
                throw e;
            } finally {
                if (os != null) {
                    try {
                        os.close();
                    } catch (Exception ignored) {
                    }
                }
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            cr.update(uri, done, null, null);
            return;
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "CamHub");
        if (!dir.exists() && !dir.mkdirs()) throw new java.io.IOException("无法创建截图目录");
        File out = new File(dir, name);
        FileOutputStream os = null;
        try {
            os = new FileOutputStream(out);
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, 95, os)) {
                throw new java.io.IOException("截图编码失败");
            }
            os.flush();
        } finally {
            if (os != null) {
                try {
                    os.close();
                } catch (Exception ignored) {
                }
            }
        }
        android.media.MediaScannerConnection.scanFile(this,
                new String[]{out.getAbsolutePath()}, new String[]{"image/jpeg"}, null);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != RC_STORAGE) return;
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (!granted) {
            pendingSnapshot = false;
            pendingRecord = false;
            toast("需要存储权限才能保存截图或录像");
            return;
        }
        if (pendingSnapshot) {
            pendingSnapshot = false;
            takeSnapshot();
        }
        if (pendingRecord) {
            pendingRecord = false;
            toggleRecording();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        polling = true;
        if (!paused && !privacyMasked) {
            handler.removeCallbacks(tick);
            handler.post(tick);
        }
        if (soundOn && !paused && !privacyMasked && audioPlayer != null) {
            audioPlayer.play(cameraId);
        }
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
        if (recorder != null) {
            recorder.stop();
            recorder = null;
        }
        if (audioPlayer != null) {
            audioPlayer.release();
            audioPlayer = null;
        }
        io.shutdownNow();
        actionIo.shutdownNow();
        ptzIo.shutdownNow();
        super.onDestroy();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void toast(String msg) {
        if (destroyed || isFinishing()) return;
        Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_SHORT).show();
    }

    private static String errorMsg(Exception e) {
        String m = e == null ? null : e.getMessage();
        if (m == null || m.isEmpty()) return "请求失败";
        return m;
    }
}
