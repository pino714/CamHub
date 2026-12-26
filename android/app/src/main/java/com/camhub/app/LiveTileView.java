package com.camhub.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 预览墙里的一块画面瓦片：内部以短连接轮询 /api/cameras/{id}/frame.jpg 刷新最新帧。
 * 同一时刻每个瓦片最多只有一个请求在途，避免请求堆积。
 */
public class LiveTileView extends FrameLayout {

    private static final int POLL_INTERVAL_MS = 250;
    private static final int POLL_INTERVAL_FULLSCREEN_MS = 160;

    private static final ExecutorService POOL = Executors.newFixedThreadPool(6, new ThreadFactory() {
        private final AtomicInteger n = new AtomicInteger(1);

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "camhub-tile-" + n.getAndIncrement());
            t.setDaemon(true);
            return t;
        }
    });

    /** 解码出首帧后通知外部实际画面宽高，用于让卡片比例与画面一致。 */
    public interface OnFrameSizeListener {
        void onFrameSize(int width, int height);
    }

    private OnFrameSizeListener frameSizeListener;
    private int lastFrameW = -1;
    private int lastFrameH = -1;

    private ImageView imgFrame;
    private TextView tvPill;
    private TextView tvName;
    private TextView tvNoPreview;
    private View maskOverlay;
    private TextView btnMask;

    /** 已遮罩的摄像头 ID（进程内保留，刷新列表/切换页面后仍保持遮罩）。 */
    private static final Set<Integer> MASKED_IDS = Collections.synchronizedSet(new HashSet<Integer>());
    private boolean masked = false;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private int cameraId = -1;
    private boolean polling = false;
    private boolean busy = false;
    private boolean lowQuality = false;
    private int intervalMs = POLL_INTERVAL_MS;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!polling || cameraId <= 0) return;
            if (!isShown() || getWindowVisibility() != View.VISIBLE) {
                handler.postDelayed(this, 800);
                return;
            }
            if (busy) {
                handler.postDelayed(this, 60);
                return;
            }
            busy = true;
            final int id = cameraId;
            POOL.execute(new Runnable() {
                @Override
                public void run() {
                    Bitmap bmp = null;
                    byte[] data = null;
                    try {
                        data = ApiClient.get(getContext()).fetchFrame(id, lowQuality);
                    } catch (Exception ignored) {
                    }
                    if (data != null && data.length > 0) {
                        try {
                            bmp = BitmapFactory.decodeByteArray(data, 0, data.length);
                        } catch (Throwable ignored) {
                        }
                    }
                    final Bitmap fbmp = bmp;
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            busy = false;
                            if (!polling || id != cameraId) return;
                            if (fbmp != null) {
                                imgFrame.setImageBitmap(fbmp);
                                reportFrameSize(fbmp);
                                if (tvNoPreview != null) tvNoPreview.setVisibility(View.GONE);
                            } else if (imgFrame.getDrawable() == null) {
                                if (tvNoPreview != null) tvNoPreview.setVisibility(View.VISIBLE);
                            }
                            handler.postDelayed(tick, intervalMs);
                        }
                    });
                }
            });
        }
    };

    public LiveTileView(Context context) {
        super(context);
    }

    public LiveTileView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public LiveTileView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    protected void onFinishInflate() {
        super.onFinishInflate();
        imgFrame = findViewById(R.id.img_frame);
        tvPill = findViewById(R.id.tv_pill);
        tvName = findViewById(R.id.tv_name);
        tvNoPreview = findViewById(R.id.tv_nopreview);
        maskOverlay = findViewById(R.id.mask_overlay);
        btnMask = findViewById(R.id.btn_mask);
        if (btnMask != null) {
            btnMask.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    toggleMask();
                }
            });
        }
        if (maskOverlay != null) {
            maskOverlay.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    setMasked(false);
                }
            });
        }
    }

    public void setOnFrameSizeListener(OnFrameSizeListener l) {
        frameSizeListener = l;
        lastFrameW = -1;
        lastFrameH = -1;
    }

    private void reportFrameSize(Bitmap b) {
        if (frameSizeListener == null || b == null) return;
        int w = b.getWidth();
        int h = b.getHeight();
        if (w <= 0 || h <= 0 || (w == lastFrameW && h == lastFrameH)) return;
        lastFrameW = w;
        lastFrameH = h;
        frameSizeListener.onFrameSize(w, h);
    }

    public boolean isMasked() {
        return masked;
    }

    private void toggleMask() {
        setMasked(!masked);
    }

    /** 切换遮罩：遮罩时完全盖住画面并暂停该瓦片的取流；恢复时重新开始轮询。 */
    public void setMasked(boolean m) {
        if (cameraId > 0) {
            if (m) MASKED_IDS.add(cameraId);
            else MASKED_IDS.remove(cameraId);
        }
        masked = m;
        applyMaskState();
        if (masked) {
            pausePolling();
        } else if (cameraId > 0 && !polling) {
            start(cameraId);
        }
    }

    private void applyMaskState() {
        if (maskOverlay != null) maskOverlay.setVisibility(masked ? View.VISIBLE : View.GONE);
        if (btnMask != null) btnMask.setText(masked ? "显示" : "遮罩");
        if (imgFrame != null) imgFrame.setVisibility(masked ? View.INVISIBLE : View.VISIBLE);
    }

    public void setIntervalMs(int ms) {
        this.intervalMs = Math.max(120, ms);
    }

    /** 切换高清/流畅预览：流畅模式向服务端请求缩小的预览帧。 */
    public void setStreamQuality(boolean low) {
        if (lowQuality == low) return;
        lowQuality = low;
        if (polling && cameraId > 0) {
            handler.removeCallbacks(tick);
            handler.postDelayed(tick, low ? 80 : 10);
        }
    }

    public void bind(Camera cam) {
        if (tvName != null) tvName.setText(cam.name);
        updateStatus(cam);
        masked = MASKED_IDS.contains(cam.id);
        applyMaskState();
        if (cam.enabled) {
            if (masked) {
                // 遮罩状态下只记录摄像头 ID，不取流；点「显示」后再开始
                stopInternal();
                cameraId = cam.id;
            } else {
                start(cam.id);
            }
        } else {
            stop();
            masked = false;
            applyMaskState();
            if (imgFrame != null) imgFrame.setImageDrawable(null);
            if (tvNoPreview != null) {
                tvNoPreview.setText("已停用");
                tvNoPreview.setVisibility(View.VISIBLE);
            }
        }
    }

    public void updateStatus(Camera cam) {
        if (tvPill == null) return;
        tvPill.setText("● " + cam.statusText);
        tvPill.setTextColor(cam.statusColor);
    }

    public void start(int id) {
        if (id <= 0 || masked) return;
        if (cameraId == id && polling) return;
        boolean changed = cameraId != id;
        stopInternal();
        cameraId = id;
        polling = true;
        busy = false;
        if (changed && imgFrame != null) imgFrame.setImageDrawable(null);
        if (tvNoPreview != null) {
            tvNoPreview.setText("暂无画面");
            boolean hasFrame = imgFrame != null && imgFrame.getDrawable() != null;
            tvNoPreview.setVisibility(hasFrame ? View.GONE : View.VISIBLE);
        }
        handler.postDelayed(tick, 10);
    }

    public void stop() {
        stopInternal();
    }

    private void stopInternal() {
        polling = false;
        cameraId = -1;
        busy = false;
        handler.removeCallbacks(tick);
    }

    /** 暂停轮询但保留当前画面（页面不可见时使用）。 */
    public void pausePolling() {
        polling = false;
        handler.removeCallbacks(tick);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        stopInternal();
        if (imgFrame != null) imgFrame.setImageDrawable(null);
    }
}