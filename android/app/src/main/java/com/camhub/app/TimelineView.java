package com.camhub.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 回放 24 小时时间轴：
 * 蓝色块 = 有录像的区间；橙色条 = 移动侦测事件；白色竖线 = 当前定位位置。
 * 标尺上方有一个橙色拖动滑块，按住滑块左右滑动即可定位时间（松手后跳转）；
 * 也支持点击标尺定位、双指缩放（5 分钟 ~ 24 小时）以及放大后单指拖动平移。
 */
public class TimelineView extends View {

    private static final float TOTAL_SEC = 86400f;
    private static final float MIN_SPAN_SEC = 300f; // 最小时间窗口 5 分钟
    private static final long PENDING_SEEK_HOLD_MS = 2600L;

    public static class Segment {
        public final float startSec;
        public final float endSec;
        public final long size;
        public final String url;

        public Segment(float startSec, float endSec, long size, String url) {
            this.startSec = startSec;
            this.endSec = endSec;
            this.size = size;
            this.url = url;
        }
    }

    public static class Event {
        public final float startSec;
        public final float endSec;
        public final float peakScore;

        public Event(float startSec, float endSec, float peakScore) {
            this.startSec = startSec;
            this.endSec = endSec;
            this.peakScore = peakScore;
        }
    }

    public interface OnSeekListener {
        void onSeek(int sec);
    }

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint segPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint evPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cursorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint knobPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stemPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gripPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bubblePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bubbleBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bubbleTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Path cursorPath = new Path();

    private final List<Segment> segments = new ArrayList<>();
    private final List<Event> events = new ArrayList<>();

    /** 当前绘制游标的位置（秒）。滑块始终可见，默认在 00:00。 */
    private float handleSec = 0f;
    /** 最近一次播放器上报的播放位置（-1 表示还没有播放位置）。 */
    private float playheadSec = -1f;
    private OnSeekListener listener;

    /** 当前可见时间窗口：viewStartSec 起，跨度 spanSec（默认全天 86400 秒）。 */
    private float viewStartSec = 0f;
    private float spanSec = TOTAL_SEC;

    private ScaleGestureDetector scaleDetector;
    private int touchSlop = 8;
    private int touchMode = 0; // 0=无 1=单指（点击/平移/刻度尺拖动） 2=放大后平移 3=双指缩放 4=拖动滑块
    private float downX = 0f;
    private float lastX = 0f;
    private boolean moved = false;
    private float pinchAnchorSec = 0f;
    private long lastUserAt = 0L;

    /** 滑块拖动相关状态。 */
    private float startHandleSec = 0f;
    private float grabOffsetSec = 0f;
    private boolean scrubbing = false;
    private boolean rulerScrub = false;
    private float pendingSeekSec = -1f;
    private long pendingSeekAt = 0L;

    public TimelineView(Context c) {
        super(c);
        init();
    }

    public TimelineView(Context c, AttributeSet a) {
        super(c, a);
        init();
    }

    public TimelineView(Context c, AttributeSet a, int def) {
        super(c, a, def);
        init();
    }

    private void init() {
        setClickable(true);
        setFocusable(false);
        setContentDescription("回放时间轴，拖动滑块定位时间，点击标尺定位");
        float d = getResources().getDisplayMetrics().density;
        touchSlop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
        bgPaint.setColor(Color.parseColor("#161B22"));
        segPaint.setColor(Color.parseColor("#58A6FF"));
        evPaint.setColor(Color.parseColor("#F5A623"));
        cursorPaint.setColor(Color.WHITE);
        cursorPaint.setStrokeWidth(Math.max(1.5f, 1.6f * d));
        cursorPaint.setStyle(Paint.Style.STROKE);
        tickPaint.setColor(Color.parseColor("#8B98A8"));
        tickPaint.setStrokeWidth(Math.max(1f, d));
        textPaint.setColor(Color.parseColor("#8B98A8"));
        textPaint.setTextSize(9f * d);
        textPaint.setTextAlign(Paint.Align.CENTER);

        knobPaint.setColor(Color.parseColor("#F5A623"));
        knobPaint.setStyle(Paint.Style.FILL);
        stemPaint.setColor(Color.parseColor("#F5A623"));
        stemPaint.setStyle(Paint.Style.STROKE);
        stemPaint.setStrokeWidth(Math.max(1.2f, 1.8f * d));
        stemPaint.setStrokeCap(Paint.Cap.ROUND);
        gripPaint.setColor(Color.parseColor("#1B2028"));
        gripPaint.setStyle(Paint.Style.STROKE);
        gripPaint.setStrokeWidth(Math.max(1.2f, 1.6f * d));
        gripPaint.setStrokeCap(Paint.Cap.ROUND);
        bubblePaint.setColor(Color.parseColor("#F20D1117"));
        bubblePaint.setStyle(Paint.Style.FILL);
        bubbleBorderPaint.setColor(Color.parseColor("#F5A623"));
        bubbleBorderPaint.setStyle(Paint.Style.STROKE);
        bubbleBorderPaint.setStrokeWidth(Math.max(1f, d));
        bubbleTextPaint.setColor(Color.WHITE);
        bubbleTextPaint.setTextSize(9.5f * d);
        bubbleTextPaint.setFakeBoldText(true);
        bubbleTextPaint.setTextAlign(Paint.Align.CENTER);

        scaleDetector = new ScaleGestureDetector(getContext(), new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScaleBegin(ScaleGestureDetector detector) {
                if (scrubbing) {
                    // 正在拖动滑块/刻度尺时按下第二根手指：取消预览并还原滑块位置
                    handleSec = startHandleSec;
                    invalidate();
                }
                touchMode = 3;
                moved = true;
                scrubbing = false;
                rulerScrub = false;
                pinchAnchorSec = xToSec(detector.getFocusX());
                return true;
            }

            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                float factor = detector.getScaleFactor();
                if (factor <= 0f || Float.isNaN(factor)) return true;
                float newSpan = Math.max(MIN_SPAN_SEC, Math.min(TOTAL_SEC, spanSec / factor));
                float l = leftX(), r = rightX();
                if (r > l) {
                    float ratio = Math.max(0f, Math.min(1f, (detector.getFocusX() - l) / (r - l)));
                    // 以双指中心对应的时刻为锚点缩放，并允许双指整体拖动平移窗口
                    viewStartSec = pinchAnchorSec - ratio * newSpan;
                }
                spanSec = newSpan;
                clampView();
                invalidate();
                return true;
            }
        });
        scaleDetector.setQuickScaleEnabled(false);
    }

    public void setOnSeekListener(OnSeekListener l) {
        this.listener = l;
    }

    public void setData(List<Segment> segs, List<Event> evs) {
        segments.clear();
        if (segs != null) segments.addAll(segs);
        events.clear();
        if (evs != null) events.addAll(evs);
        viewStartSec = 0f;
        spanSec = TOTAL_SEC;
        playheadSec = -1f;
        handleSec = 0f;
        scrubbing = false;
        rulerScrub = false;
        pendingSeekSec = -1f;
        invalidate();
    }

    public void clear() {
        segments.clear();
        events.clear();
        playheadSec = -1f;
        handleSec = 0f;
        viewStartSec = 0f;
        spanSec = TOTAL_SEC;
        scrubbing = false;
        rulerScrub = false;
        pendingSeekSec = -1f;
        invalidate();
    }

    /** 恢复到全天 24 小时视图。 */
    public void resetZoom() {
        viewStartSec = 0f;
        spanSec = TOTAL_SEC;
        invalidate();
    }

    public float getSpanSec() {
        return spanSec;
    }

    public void setPlayheadSec(float sec) {
        float next = (sec < 0 || sec > TOTAL_SEC) ? -1f : sec;
        playheadSec = next;
        if (scrubbing) return;

        long now = SystemClock.uptimeMillis();
        if (pendingSeekSec >= 0f) {
            boolean reached = next >= 0f && Math.abs(next - pendingSeekSec) < 2.0f;
            boolean timeout = now - pendingSeekAt > PENDING_SEEK_HOLD_MS;
            if (!reached && !timeout) return;
            pendingSeekSec = -1f;
        }
        if (next < 0f) return;
        if (Math.abs(handleSec - next) < 0.15f) return;

        handleSec = next;
        // 放大后播放位置超出当前窗口时，自动把窗口滚动到当前位置附近
        if (spanSec < TOTAL_SEC - 0.5f
                && now - lastUserAt > 4000
                && (handleSec < viewStartSec || handleSec > viewStartSec + spanSec)) {
            viewStartSec = handleSec - spanSec * 0.5f;
            clampView();
        }
        invalidate();
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    private float leftX() {
        // 左右只留 10dp，标尺尽量铺满宽度；滑块半宽同为 10dp，00:00 / 24:00 处也能完整显示
        return dp(10);
    }

    private float rightX() {
        return getWidth() - dp(10);
    }

    private boolean tallLayout() {
        // 全屏下时间轴给足高度（>=74dp），刻度和可触控区域都明显加厚，方便双指缩放
        return getHeight() >= dp(74);
    }

    private float barTop() {
        return tallLayout() ? dp(2) : dp(34);
    }

    private float barBottom() {
        return Math.max(barTop() + dp(12), getHeight() - (tallLayout() ? dp(4) : dp(6)));
    }

    /** 刻度文字基线：高布局下放在时间轴块顶部，普通布局保持在标尺槽上方。 */
    private float labelBaselineY() {
        return tallLayout() ? dp(18) : barTop() - dp(5);
    }

    /** 录像片段/事件的绘制上边界：高布局下在刻度文字下方，留出厚实的蓝色刻度区。 */
    private float segmentTopY() {
        return tallLayout() ? dp(23) : barTop();
    }

    private float handleCenterY() {
        return dp(10.5f);
    }

    private float knobHalfWidth() {
        return dp(10);
    }

    private float knobHalfHeight() {
        return dp(8.5f);
    }

    private float secToX(float sec) {
        float l = leftX();
        float r = rightX();
        float ratio = (sec - viewStartSec) / spanSec;
        return l + (r - l) * ratio;
    }

    /** 手指横坐标对应的时刻，不做上下界裁剪（用于滑块拖动保持抓取偏移）。 */
    private float xSecBase(float x) {
        float l = leftX();
        float r = rightX();
        if (r <= l) return viewStartSec;
        return viewStartSec + ((x - l) / (r - l)) * spanSec;
    }

    private float clampSec(float sec) {
        return Math.max(0f, Math.min(TOTAL_SEC, sec));
    }

    private int xToSec(float x) {
        float l = leftX();
        float r = rightX();
        if (r <= l) return Math.round(viewStartSec);
        float ratio = Math.max(0f, Math.min(1f, (x - l) / (r - l)));
        int sec = Math.round(viewStartSec + ratio * spanSec);
        return Math.max(0, Math.min(86399, sec));
    }

    private float secPerPixel() {
        float w = rightX() - leftX();
        return w > 0f ? spanSec / w : 0f;
    }

    private void clampView() {
        if (spanSec >= TOTAL_SEC) {
            spanSec = TOTAL_SEC;
            viewStartSec = 0f;
            return;
        }
        if (viewStartSec < 0f) viewStartSec = 0f;
        float maxStart = TOTAL_SEC - spanSec;
        if (viewStartSec > maxStart) viewStartSec = Math.max(0f, maxStart);
    }

    /** 是否按在标尺上方的橙色拖动滑块（命中区域比视觉尺寸大一圈，便于手指操作）。 */
    private boolean isOnHandle(float x, float y) {
        float hx = secToX(handleSec);
        float l = leftX();
        float r = rightX();
        if (hx < l - dp(8) || hx > r + dp(8)) return false;
        boolean inX = Math.abs(x - hx) <= Math.max(dp(22), knobHalfWidth() + dp(11));
        float hitBottom = Math.max(barTop() + dp(6), handleCenterY() + knobHalfHeight() + dp(8));
        boolean inY = y <= hitBottom;
        return inX && inY;
    }

    /** 拖动滑块：保持按下时的抓取偏移，滑到左右边界时自动重置偏移避免“粘住”。 */
    private void moveHandleToFinger(float x) {
        float base = xSecBase(x);
        float lo = spanSec < TOTAL_SEC - 0.5f ? viewStartSec : 0f;
        float hi = spanSec < TOTAL_SEC - 0.5f ? viewStartSec + spanSec : TOTAL_SEC;
        float raw = base + grabOffsetSec;
        if (raw < lo) {
            raw = lo;
            grabOffsetSec = lo - base;
        } else if (raw > hi) {
            raw = hi;
            grabOffsetSec = hi - base;
        }
        handleSec = Math.max(0f, Math.min(TOTAL_SEC, raw));
    }

    /** 松手后跳转到目标时刻；短暂保持滑块位置，等待播放器 seek 生效。 */
    private void commitSeek(int sec) {
        sec = Math.max(0, Math.min(86399, sec));
        handleSec = sec;
        pendingSeekSec = sec;
        pendingSeekAt = SystemClock.uptimeMillis();
        lastUserAt = pendingSeekAt;
        invalidate();
        if (listener != null) listener.onSeek(sec);
    }

    private float tickStep() {
        if (spanSec > 43200f) return 21600f; // 6 小时
        if (spanSec > 21600f) return 10800f; // 3 小时
        if (spanSec > 10800f) return 3600f;  // 1 小时
        if (spanSec > 3600f) return 1800f;   // 30 分钟
        if (spanSec > 1800f) return 900f;    // 15 分钟
        if (spanSec > 600f) return 300f;     // 5 分钟
        return 120f;                          // 2 分钟
    }

    private static String tickLabel(float sec, boolean withSeconds) {
        int t = Math.max(0, Math.min(86400, Math.round(sec)));
        int h = t / 3600, m = (t % 3600) / 60, s = t % 60;
        if (withSeconds) return String.format(Locale.getDefault(), "%02d:%02d:%02d", h, m, s);
        return String.format(Locale.getDefault(), "%02d:%02d", h, m);
    }

    private static String fullTimeLabel(float sec) {
        int t = Math.max(0, Math.min(86399, Math.round(sec)));
        return String.format(Locale.getDefault(), "%02d:%02d:%02d", t / 3600, (t % 3600) / 60, t % 60);
    }

    /** 拖动滑块时，在滑块旁边显示当前时刻气泡。 */
    private void drawTimeBubble(Canvas canvas, float x, float cy, float l, float r) {
        String txt = fullTimeLabel(handleSec);
        float textW = bubbleTextPaint.measureText(txt);
        float bw = Math.max(dp(52), textW + dp(14));
        float bh = dp(18);
        float gap = knobHalfWidth() + dp(6);
        float bx = x + gap;
        if (bx + bw > r) bx = x - gap - bw;
        bx = Math.max(l, Math.min(r - bw, bx));
        float by = cy - bh / 2f;
        rect.set(bx, by, bx + bw, by + bh);
        canvas.drawRoundRect(rect, dp(5), dp(5), bubblePaint);
        canvas.drawRoundRect(rect, dp(5), dp(5), bubbleBorderPaint);
        Paint.FontMetrics fm = bubbleTextPaint.getFontMetrics();
        float baseline = cy - (fm.ascent + fm.descent) / 2f;
        canvas.drawText(txt, bx + bw / 2f, baseline, bubbleTextPaint);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float l = leftX();
        float r = rightX();
        float top = barTop();
        float bottom = barBottom();
        if (r <= l) return;

        // 背景槽
        rect.set(l, top, r, bottom);
        canvas.drawRoundRect(rect, dp(4), dp(4), bgPaint);

        // 时间刻度（随缩放级别自动调整间隔）
        float baseLine = labelBaselineY();
        float segTop = segmentTopY();
        float step = tickStep();
        float viewEnd = viewStartSec + spanSec;
        float first = (float) Math.ceil((viewStartSec - 0.001f) / step) * step;
        boolean withSeconds = spanSec <= 600f;
        for (float t = first; t <= viewEnd + 0.5f; t += step) {
            float x = secToX(t);
            if (x < l - 0.5f || x > r + 0.5f) continue;
            float tx = x;
            if (x - l < dp(22)) {
                textPaint.setTextAlign(Paint.Align.LEFT);
                tx = l;
            } else if (r - x < dp(22)) {
                textPaint.setTextAlign(Paint.Align.RIGHT);
                tx = r;
            } else {
                textPaint.setTextAlign(Paint.Align.CENTER);
            }
            canvas.drawText(tickLabel(t, withSeconds), tx, baseLine, textPaint);
            float tickX = Math.max(l, Math.min(r, x));
            canvas.drawLine(tickX, segTop, tickX, segTop + dp(3), tickPaint);
        }

        // 录像片段
        for (Segment s : segments) {
            if (s.endSec < viewStartSec || s.startSec > viewEnd) continue;
            float x1 = secToX(s.startSec);
            float x2 = secToX(s.endSec);
            if (x2 - x1 < dp(1.5f)) x2 = x1 + dp(1.5f);
            if (x2 > r) x2 = r;
            if (x1 >= r || x2 <= l) continue;
            x1 = Math.max(l, x1);
            rect.set(x1, segTop + dp(1), Math.min(r, Math.max(x1 + dp(1), x2)), bottom - dp(1));
            canvas.drawRoundRect(rect, dp(1.5f), dp(1.5f), segPaint);
        }

        // 移动侦测事件（橙色标记，位于片段上方）
        for (Event e : events) {
            if (e.endSec < viewStartSec || e.startSec > viewEnd) continue;
            float x1 = secToX(e.startSec);
            float x2 = Math.max(x1 + dp(2.5f), secToX(Math.max(e.endSec, e.startSec + 1f)));
            if (x2 > r) x2 = r;
            if (x1 >= r || x2 <= l) continue;
            x1 = Math.max(l, x1);
            rect.set(x1, segTop + dp(1), Math.min(r, x2), segTop + dp(5));
            canvas.drawRoundRect(rect, dp(1.5f), dp(1.5f), evPaint);
        }

        // 播放位置竖线 + 标尺上方的可拖动滑块
        float hx = secToX(handleSec);
        if (hx >= l - 0.5f && hx <= r + 0.5f) {
            float x = Math.max(l, Math.min(r, hx));
            float cy = handleCenterY();
            float hw = knobHalfWidth();
            float hh = knobHalfHeight();

            // 播放位置竖线（从录像片段顶部延伸到底部）
            canvas.drawLine(x, segTop, x, bottom + dp(2), cursorPaint);

            // 滑块底部指针与小连接杆
            cursorPath.reset();
            cursorPath.moveTo(x - dp(3.5f), cy + hh - dp(1));
            cursorPath.lineTo(x + dp(3.5f), cy + hh - dp(1));
            cursorPath.lineTo(x, cy + hh + dp(4.5f));
            cursorPath.close();
            canvas.drawLine(x, cy + hh, x, segTop, stemPaint);
            canvas.drawPath(cursorPath, knobPaint);

            // 橙色胶囊滑块 + 三条深色抓握纹理
            rect.set(x - hw, cy - hh, x + hw, cy + hh);
            canvas.drawRoundRect(rect, hh, hh, knobPaint);
            for (int i = -1; i <= 1; i++) {
                float gx = x + i * dp(2.4f);
                canvas.drawLine(gx, cy - dp(3.2f), gx, cy + dp(3.2f), gripPaint);
            }

            // 拖动时在滑块旁显示当前时刻
            if (scrubbing) drawTimeBubble(canvas, x, cy, l, r);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!isEnabled()) return false;
        scaleDetector.onTouchEvent(event);
        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                lastUserAt = SystemClock.uptimeMillis();
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                setPressed(true);
                downX = event.getX();
                lastX = downX;
                moved = false;
                startHandleSec = handleSec;
                pendingSeekSec = -1f;
                rulerScrub = false;
                scrubbing = false;
                if (isOnHandle(downX, event.getY())) {
                    touchMode = 4;
                    grabOffsetSec = handleSec - xSecBase(downX);
                } else {
                    touchMode = 1;
                    grabOffsetSec = 0f;
                }
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                lastUserAt = SystemClock.uptimeMillis();
                if (touchMode == 4) {
                    // 拖动滑块中途按下第二根手指：取消本次拖动，改为缩放
                    if (scrubbing) {
                        handleSec = startHandleSec;
                        scrubbing = false;
                        invalidate();
                    }
                    rulerScrub = false;
                }
                touchMode = 3;
                moved = true;
                return true;
            case MotionEvent.ACTION_MOVE:
                lastUserAt = SystemClock.uptimeMillis();
                if (event.getPointerCount() >= 2 || touchMode == 3) return true;
                if (touchMode == 4) {
                    float x = event.getX();
                    if (Math.abs(x - downX) > dp(0.5f)) moved = true;
                    if (moved) {
                        scrubbing = true;
                        moveHandleToFinger(x);
                        invalidate();
                    }
                    return true;
                }
                if (touchMode == 1) {
                    float x = event.getX();
                    if (Math.abs(x - downX) > touchSlop) {
                        moved = true;
                        if (spanSec < TOTAL_SEC - 0.5f) {
                            // 放大后：单指拖动平移时间窗口
                            touchMode = 2;
                            lastX = downX;
                        } else {
                            rulerScrub = true;
                        }
                    }
                    if (touchMode == 2) {
                        float dx = x - lastX;
                        lastX = x;
                        viewStartSec -= dx * secPerPixel();
                        clampView();
                        invalidate();
                    } else if (rulerScrub) {
                        // 全天视图：在标尺上左右拖动也实时移动滑块，松手后跳转
                        scrubbing = true;
                        handleSec = clampSec(xSecBase(x));
                        invalidate();
                    }
                }
                return true;
            case MotionEvent.ACTION_UP: {
                setPressed(false);
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                if (touchMode == 4) {
                    touchMode = 0;
                    boolean hadMoved = moved || Math.abs(handleSec - startHandleSec) >= 0.5f;
                    scrubbing = false;
                    if (hadMoved) {
                        // 松手才真正跳转，避免拖动过程中反复加载视频
                        commitSeek(Math.round(handleSec));
                    } else {
                        handleSec = startHandleSec;
                        invalidate();
                        performClick();
                    }
                    return true;
                }
                if (touchMode == 1) {
                    touchMode = 0;
                    boolean hadScrub = rulerScrub;
                    rulerScrub = false;
                    scrubbing = false;
                    if (hadScrub) {
                        commitSeek(Math.round(handleSec));
                    } else if (!moved) {
                        int sec = xToSec(event.getX());
                        handleSec = sec;
                        commitSeek(sec);
                        performClick();
                    }
                    return true;
                }
                boolean wasPinch = touchMode == 3;
                boolean wasPan = touchMode == 2;
                touchMode = 0;
                rulerScrub = false;
                scrubbing = false;
                if (wasPinch || wasPan) {
                    invalidate();
                    return true;
                }
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                setPressed(false);
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                if (scrubbing || touchMode == 4) {
                    handleSec = startHandleSec;
                }
                touchMode = 0;
                rulerScrub = false;
                scrubbing = false;
                invalidate();
                return true;
        }
        return super.onTouchEvent(event);
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }
}