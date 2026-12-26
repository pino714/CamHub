package com.camhub.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageButton;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.ExoPlayer;
import com.google.android.exoplayer2.MediaItem;
import com.google.android.exoplayer2.PlaybackException;
import com.google.android.exoplayer2.PlaybackParameters;
import com.google.android.exoplayer2.Player;
import com.google.android.exoplayer2.source.DefaultMediaSourceFactory;
import com.google.android.exoplayer2.ui.PlayerView;
import com.google.android.exoplayer2.upstream.DefaultHttpDataSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.Map;

/**
 * 录像回放全屏页：沉浸式横屏，ExoPlayer 播放，自定义可拖动进度条 + 播放/暂停，
 * 支持双击画面 / 点「退出全屏」/ 返回键退出，退出时把当前片段与进度带回回放页。
 */
public class PlaybackFullscreenActivity extends AppCompatActivity {

    public static final String EXTRA_URLS = "urls";
    public static final String EXTRA_LABELS = "labels";
    public static final String EXTRA_INDEX = "index";
    public static final String EXTRA_AUTONEXT = "auto_next";
    public static final String EXTRA_POSITION_MS = "position_ms";
    public static final String EXTRA_CAMERA_NAME = "camera_name";
    public static final String EXTRA_CAMERA_ID = "camera_id";
    public static final String EXTRA_FILES = "files";
    public static final String EXTRA_DATES = "dates";
    public static final String EXTRA_TIMES = "times";
    public static final String EXTRA_SIZES = "sizes";
    public static final String EXTRA_TL_SEG_START = "tl_seg_start";
    public static final String EXTRA_TL_SEG_END = "tl_seg_end";
    public static final String EXTRA_TL_SEG_URL = "tl_seg_url";
    public static final String EXTRA_TL_EV_START = "tl_ev_start";
    public static final String EXTRA_TL_EV_END = "tl_ev_end";
    public static final String EXTRA_TL_EV_SCORE = "tl_ev_score";
    private static final int REQ_STORAGE = 1003;

    public static final String RESULT_INDEX = "result_index";
    public static final String RESULT_POSITION_MS = "result_pos";

    private PlayerView playerView;
    private View touchLayer;
    private TextView tvTitle, tvPos, tvDur, btnDownload, btnJump, btnSpeed, btnExport;
    private ImageButton btnPlay, btnClose, btnSound;
    private View topBar, bottomBar;
    private float playbackSpeed = PlaybackSpeed.DEFAULT;
    private boolean soundMuted = false;
    private int cameraId = -1;
    private boolean controlsHidden = false;
    private int pendingExportStart = -1;
    private int pendingExportEnd = -1;
    private static final long CONTROLS_HIDE_MS = 3500L;
    private SeekBar seekBar;
    private TimelineView timelineView;
    private final List<TimelineView.Segment> tlSegments = new ArrayList<>();
    private final List<TimelineView.Event> tlEvents = new ArrayList<>();

    private ExoPlayer player;
    private ArrayList<String> urls = new ArrayList<>();
    private ArrayList<String> labels = new ArrayList<>();
    private ArrayList<String> files = new ArrayList<>();
    private ArrayList<String> dates = new ArrayList<>();
    private ArrayList<String> times = new ArrayList<>();
    private long[] sizes = new long[0];
    private String cameraName = "";
    private int index = 0;
    private boolean autoNext = true;

    private boolean userScrubbing = false;
    private long durationMs = 0;
    private long seekTargetMs = -1;
    private long seekSetAt = 0;
    private boolean pausedBySystem = false;
    private boolean finished = false;

    /** 下载队列状态：片段下标 → 进度（-2 排队中，-1 下载中/未知总量，0-99 百分比）；saved 为已完成片段。 */
    private final Map<Integer, Integer> dlProgress = new HashMap<>();
    private final Set<Integer> dlSaved = new HashSet<>();
    private int pendingDownloadIndex = -1;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private final Runnable progressTick = new Runnable() {
        @Override
        public void run() {
            updateProgressUi();
            handler.postDelayed(this, 250);
        }
    };

    /** 播放中 3.5 秒无操作自动隐藏顶部/底部控制层，让画面更干净。 */
    private final Runnable autoHideControls = new Runnable() {
        @Override
        public void run() {
            if (finished || player == null) return;
            if (player.getPlayWhenReady() && player.getPlaybackState() == Player.STATE_READY) {
                hideControlsNow();
            }
        }
    };

    @SuppressLint("ClickableViewAccessibility")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setBackgroundDrawableResource(android.R.color.black);
        setContentView(R.layout.activity_playback_fullscreen);

        playerView = findViewById(R.id.pbfs_player);
        touchLayer = findViewById(R.id.pbfs_touch);
        tvTitle = findViewById(R.id.tv_pbfs_title);
        btnClose = findViewById(R.id.btn_pbfs_close);
        topBar = findViewById(R.id.pbfs_top);
        bottomBar = findViewById(R.id.pbfs_bottom);
        btnSpeed = findViewById(R.id.pbfs_btn_speed);
        btnExport = findViewById(R.id.pbfs_btn_export);
        seekBar = findViewById(R.id.pbfs_seek);
        tvPos = findViewById(R.id.pbfs_pos);
        tvDur = findViewById(R.id.pbfs_dur);
        btnPlay = findViewById(R.id.pbfs_btn_play);
        btnJump = findViewById(R.id.pbfs_btn_jump);
        btnSound = findViewById(R.id.pbfs_btn_sound);
        btnDownload = findViewById(R.id.btn_pbfs_download);
        updateSoundUi();
        timelineView = findViewById(R.id.pbfs_timeline);

        Intent it = getIntent();
        ArrayList<String> u = it.getStringArrayListExtra(EXTRA_URLS);
        ArrayList<String> l = it.getStringArrayListExtra(EXTRA_LABELS);
        if (u != null) urls = u;
        if (l != null) labels = l;
        ArrayList<String> f = it.getStringArrayListExtra(EXTRA_FILES);
        ArrayList<String> d = it.getStringArrayListExtra(EXTRA_DATES);
        ArrayList<String> t = it.getStringArrayListExtra(EXTRA_TIMES);
        if (f != null) files = f;
        if (d != null) dates = d;
        if (t != null) times = t;
        long[] sz = it.getLongArrayExtra(EXTRA_SIZES);
        if (sz != null) sizes = sz;
        cameraName = it.getStringExtra(EXTRA_CAMERA_NAME);
        if (cameraName == null) cameraName = "";
        cameraId = it.getIntExtra(EXTRA_CAMERA_ID, -1);
        index = it.getIntExtra(EXTRA_INDEX, 0);
        autoNext = it.getBooleanExtra(EXTRA_AUTONEXT, true);
        long startPos = Math.max(0L, it.getLongExtra(EXTRA_POSITION_MS, 0L));

        if (urls.isEmpty()) {
            finish();
            return;
        }
        if (index < 0 || index >= urls.size()) index = 0;

        // 全屏时间轴：接收回放页传来的当前日期 24h 片段/事件；若缺失则按录像时间兜底生成
        initTimeline(it);

        // ExoPlayer + 带 Cookie 的 HTTP 数据源（与服务端会话一致）
        Map<String, String> headers = new LinkedHashMap<>();
        String cookie = ApiClient.get(this).cookie();
        if (cookie != null && !cookie.isEmpty()) headers.put("Cookie", cookie);
        String playToken = ApiClient.get(this).playToken();
        if (playToken != null && !playToken.isEmpty()) headers.put("X-Playback-Token", playToken);
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setDefaultRequestProperties(headers)
                .setConnectTimeoutMs(10000)
                .setReadTimeoutMs(20000)
                .setAllowCrossProtocolRedirects(true);
        player = new ExoPlayer.Builder(this)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(http))
                .build();
        playerView.setPlayer(player);
        playerView.setUseController(false);
        playerView.setKeepContentOnPlayerReset(true);
        player.setVolume(soundMuted ? 0f : 1f);
        if (btnSound != null) {
            btnSound.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    soundMuted = !soundMuted;
                    if (player != null) player.setVolume(soundMuted ? 0f : 1f);
                    updateSoundUi();
                    showControls();
                }
            });
        }
        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_ENDED) onEnded();
                if (state == Player.STATE_READY) scheduleHideControls();
            }

            @Override
            public void onPlayerError(@NonNull PlaybackException error) {
                if (finished) return;
                Toast.makeText(getApplicationContext(), "播放失败：" + friendlyError(error), Toast.LENGTH_LONG).show();
                tvTitle.setText("播放失败：" + friendlyError(error));
            }
        });

        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finishWithResult();
            }
        });
        if (btnSpeed != null) {
            btnSpeed.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    playbackSpeed = PlaybackSpeed.next(playbackSpeed);
                    applyPlaybackSpeed();
                    showControls();
                }
            });
        }
        if (btnExport != null) {
            btnExport.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showExportDialog();
                    showControls();
                }
            });
        }

        btnDownload.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestDownloadCurrent();
                showControls();
            }
        });

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser) {
                    long dur = currentDuration();
                    if (dur > 0) tvPos.setText(fmtTime(dur * progress / 1000));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
                userScrubbing = true;
                handler.removeCallbacks(autoHideControls);
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                userScrubbing = false;
                showControls();
                if (player == null || urls.isEmpty()) return;
                long dur = currentDuration();
                if (dur <= 0) return;
                long target = dur * sb.getProgress() / 1000;
                if (!player.isCurrentMediaItemSeekable()) {
                    Toast.makeText(getApplicationContext(), "该录像片段暂不支持拖动进度", Toast.LENGTH_LONG).show();
                    updateProgressUi();
                    return;
                }
                seekTargetMs = target;
                seekSetAt = SystemClock.elapsedRealtime();
                player.seekTo(target);
                tvPos.setText(fmtTime(target));
            }
        });

        btnPlay.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                togglePlayPause();
                showControls();
            }
        });

        btnJump.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showTimeJumpDialog();
                showControls();
            }
        });
        // 在控制层任意处触摸都会重置自动隐藏计时（返回 false 不拦截子控件点击/拖动）
        View.OnTouchListener wakeControls = new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                int action = event.getActionMasked();
                // 按下或持续拖动时都重新计时，避免拖时间轴超过 3.5 秒时控制层被自动隐藏
                if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) showControls();
                return false;
            }
        };
        if (topBar != null) {
            topBar.setClickable(true);
            topBar.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showControls();
                }
            });
            topBar.setOnTouchListener(wakeControls);
        }
        if (bottomBar != null) {
            bottomBar.setClickable(true);
            bottomBar.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showControls();
                }
            });
            bottomBar.setOnTouchListener(wakeControls);
        }
        if (timelineView != null) timelineView.setOnTouchListener(wakeControls);
        if (seekBar != null) seekBar.setOnTouchListener(wakeControls);

        final GestureDetector detector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                // 单击画面立即切换控制层：隐藏状态单击重新显示，显示状态单击隐藏
                if (controlsHidden) showControls();
                else hideControlsNow();
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                finishWithResult();
                return true;
            }
        });
        if (touchLayer != null) {
            touchLayer.setOnTouchListener(new View.OnTouchListener() {
                @Override
                public boolean onTouch(View v, MotionEvent event) {
                    return detector.onTouchEvent(event);
                }
            });
        } else if (playerView != null) {
            playerView.setOnTouchListener(new View.OnTouchListener() {
                @Override
                public boolean onTouch(View v, MotionEvent event) {
                    return detector.onTouchEvent(event);
                }
            });
        }

        hideSystemBars();
        playIndex(index, startPos);
    }

    private void initTimeline(Intent it) {
        tlSegments.clear();
        tlEvents.clear();
        float[] sStart = it.getFloatArrayExtra(EXTRA_TL_SEG_START);
        float[] sEnd = it.getFloatArrayExtra(EXTRA_TL_SEG_END);
        ArrayList<String> sUrl = it.getStringArrayListExtra(EXTRA_TL_SEG_URL);
        if (sStart != null && sEnd != null && sStart.length == sEnd.length) {
            for (int i = 0; i < sStart.length; i++) {
                String url = (sUrl != null && i < sUrl.size()) ? sUrl.get(i) : "";
                tlSegments.add(new TimelineView.Segment(sStart[i], sEnd[i], 0, url));
            }
        }
        if (tlSegments.isEmpty()) {
            // 兜底：用录像起始时间生成 5 分钟片段块
            for (int i = 0; i < times.size(); i++) {
                int st = clockSecOf(times.get(i));
                if (st < 0) continue;
                int next = i + 1 < times.size() ? clockSecOf(times.get(i + 1)) : -1;
                int en = (next > st && next - st <= 3600) ? next : Math.min(86400, st + 300);
                String url = i < urls.size() ? urls.get(i) : "";
                tlSegments.add(new TimelineView.Segment(st, en, 0, url));
            }
        }
        float[] eStart = it.getFloatArrayExtra(EXTRA_TL_EV_START);
        float[] eEnd = it.getFloatArrayExtra(EXTRA_TL_EV_END);
        float[] eScore = it.getFloatArrayExtra(EXTRA_TL_EV_SCORE);
        if (eStart != null && eEnd != null) {
            int n = Math.min(eStart.length, eEnd.length);
            for (int i = 0; i < n; i++) {
                float score = (eScore != null && i < eScore.length) ? eScore[i] : 0f;
                tlEvents.add(new TimelineView.Event(eStart[i], eEnd[i], score));
            }
        }
        if (timelineView != null) {
            timelineView.setData(tlSegments, tlEvents);
            timelineView.setOnSeekListener(new TimelineView.OnSeekListener() {
                @Override
                public void onSeek(int sec) {
                    showControls();
                    jumpToClockSec(sec);
                }
            });
        }
    }

    private static int clockSecOf(String time) {
        if (time == null) return -1;
        String t = time.replace(":", "").trim();
        if (t.length() != 6) return -1;
        try {
            int h = Integer.parseInt(t.substring(0, 2));
            int m = Integer.parseInt(t.substring(2, 4));
            int s = Integer.parseInt(t.substring(4, 6));
            return h * 3600 + m * 60 + s;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private int startSecOfIndex(int i) {
        if (i >= 0 && i < times.size()) {
            int s = clockSecOf(times.get(i));
            if (s >= 0) return s;
        }
        if (i >= 0 && i < files.size()) {
            String f = files.get(i);
            for (TimelineView.Segment sg : tlSegments) {
                if (sg.url != null && !f.isEmpty() && sg.url.endsWith(f)) return Math.round(sg.startSec);
            }
        }
        return -1;
    }

    /** 当前播放位置对应的当天时刻（秒）。 */
    private int currentClockSec() {
        int startSec = startSecOfIndex(index);
        if (startSec < 0) startSec = 0;
        long posMs = player != null ? Math.max(0L, player.getCurrentPosition()) : 0L;
        return (int) ((startSec + posMs / 1000L) % 86400L);
    }

    /** 全屏回放：弹出时间跳转窗口，转盘选择时刻后跳到对应录像位置。 */
    private void showTimeJumpDialog() {
        if (tlSegments.isEmpty()) {
            Toast.makeText(getApplicationContext(), "暂无可跳转的录像", Toast.LENGTH_SHORT).show();
            return;
        }
        TimeJumpDialog.show(this, currentClockSec(), new TimeJumpDialog.OnTimeSelected() {
            @Override
            public void onTime(int secOfDay) {
                jumpToClockSec(secOfDay);
            }
        });
    }

    /** 点击全屏时间轴：找到对应录像片段并从对应偏移位置开始播放。 */
    private void jumpToClockSec(int sec) {
        if (urls.isEmpty() || tlSegments.isEmpty()) return;
        sec = ((sec % 86400) + 86400) % 86400;
        TimelineView.Segment hit = null;
        for (TimelineView.Segment s : tlSegments) {
            if (sec >= s.startSec - 1f && sec <= s.endSec + 1f) {
                hit = s;
                break;
            }
        }
        if (hit == null) {
            float best = Float.MAX_VALUE;
            for (TimelineView.Segment s : tlSegments) {
                float d = sec < s.startSec ? (s.startSec - sec) : (sec > s.endSec ? (sec - s.endSec) : 0f);
                if (d < best) {
                    best = d;
                    hit = s;
                }
            }
        }
        if (hit == null) return;
        int idx = findIndexForSegment(hit);
        if (idx < 0) return;
        long offset = Math.max(0L, Math.round((sec - hit.startSec) * 1000.0));
        if (sec > hit.endSec) offset = 0L;
        if (player != null) {
            // 直接在同一 Activity 内切换到命中片段并定位
            playIndex(idx, offset);
        }
    }

    private int findIndexForSegment(TimelineView.Segment seg) {
        if (seg.url != null && !seg.url.isEmpty()) {
            for (int i = 0; i < urls.size(); i++) {
                if (seg.url.equals(urls.get(i))) return i;
            }
            for (int i = 0; i < files.size(); i++) {
                String f = files.get(i);
                if (!f.isEmpty() && seg.url.endsWith(f)) return i;
            }
        }
        int segStart = Math.round(seg.startSec);
        int bestIdx = -1;
        int bestDiff = Integer.MAX_VALUE;
        for (int i = 0; i < urls.size(); i++) {
            int st = startSecOfIndex(i);
            if (st < 0) continue;
            int d = Math.abs(st - segStart);
            if (d < bestDiff) {
                bestDiff = d;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private void playIndex(int i, long startPosMs) {
        if (player == null || i < 0 || i >= urls.size()) return;
        index = i;
        durationMs = 0;
        seekTargetMs = -1;
        userScrubbing = false;
        seekBar.setProgress(0);
        tvPos.setText("00:00");
        tvDur.setText("00:00");
        try {
            MediaItem item = MediaItem.fromUri(urls.get(i));
            if (startPosMs > 0) player.setMediaItem(item, startPosMs);
            else player.setMediaItem(item);
            player.prepare();
            player.setPlaybackParameters(new PlaybackParameters(playbackSpeed));
            player.setPlayWhenReady(true);
        } catch (Exception e) {
            tvTitle.setText("播放失败：" + e.getMessage());
            return;
        }
        StringBuilder sb = new StringBuilder();
        if (!cameraName.isEmpty()) sb.append(cameraName).append(" · ");
        sb.append("第 ").append(i + 1).append("/").append(urls.size()).append(" 段");
        tvTitle.setText(sb.toString());
        updateDownloadButton();
        updateSpeedButton();
        updateProgressUi();
        showControls();
    }

    private void applyPlaybackSpeed() {
        if (player != null) {
            player.setPlaybackParameters(new PlaybackParameters(playbackSpeed));
        }
        updateSpeedButton();
    }

    private void updateSpeedButton() {
        if (btnSpeed != null) btnSpeed.setText(PlaybackSpeed.label(playbackSpeed));
    }

    /** 当前播放时刻所在的录像段结束时刻（秒），用于导出弹窗默认值。 */
    private int currentSegmentEndSec() {
        int cur = currentClockSec();
        for (TimelineView.Segment s : tlSegments) {
            if (cur >= s.startSec && cur <= s.endSec) return Math.round(s.endSec);
        }
        return Math.min(86399, cur + 300);
    }

    private void showExportDialog() {
        if (cameraId < 0) {
            Toast.makeText(getApplicationContext(), "缺少摄像头信息，无法导出", Toast.LENGTH_SHORT).show();
            return;
        }
        int cur = currentClockSec();
        int end = currentSegmentEndSec();
        ClipExportDialog.show(this, cur, end, new ClipExportDialog.OnRangeSelected() {
            @Override
            public void onRange(int startSec, int endSec) {
                requestExport(startSec, endSec);
            }
        });
    }

    private void requestExport(int startSec, int endSec) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            pendingExportStart = startSec;
            pendingExportEnd = endSec;
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE + 1);
            return;
        }
        startExport(startSec, endSec);
    }

    private void startExport(int startSec, int endSec) {
        String date = index < dates.size() ? dates.get(index) : "";
        if (date.isEmpty()) date = dates.isEmpty() ? "" : dates.get(0);
        if (cameraId < 0 || date.isEmpty()) {
            Toast.makeText(getApplicationContext(), "缺少录像日期，无法导出", Toast.LENGTH_SHORT).show();
            return;
        }
        String day = date.replace("-", "");
        String path = "/api/recordings/export?camera_id=" + cameraId
                + "&date=" + day + "&start=" + startSec + "&end=" + endSec;
        String range = String.format(Locale.getDefault(), "%02d%02d-%02d%02d",
                startSec / 3600, (startSec % 3600) / 60, endSec / 3600, (endSec % 3600) / 60);
        String name = VideoDownloadManager.buildFileName(cameraName + "_" + range, day, "");
        Toast.makeText(getApplicationContext(), "已加入下载队列：" + TimeJumpDialog.clockText(startSec) + " - " + TimeJumpDialog.clockText(endSec), Toast.LENGTH_SHORT).show();
        VideoDownloadManager.download(this, path, name, 0, new VideoDownloadManager.Callback() {
            @Override
            public void onProgress(int percent) {
            }

            @Override
            public void onSuccess(String savedPath) {
                if (finished) return;
                Toast.makeText(getApplicationContext(), "片段已导出到 " + savedPath, Toast.LENGTH_LONG).show();
            }

            @Override
            public void onError(Exception e) {
                if (finished) return;
                Toast.makeText(getApplicationContext(), "导出失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
    }

    /** 全屏时下载当前正在播放的这一段录像。 */
    private void requestDownloadCurrent() {
        if (index < 0 || index >= urls.size()) return;
        if (dlProgress.containsKey(index)) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            pendingDownloadIndex = index;
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
            return;
        }
        startDownload(index);
    }

    private void startDownload(final int idx) {
        if (idx < 0 || idx >= urls.size() || dlProgress.containsKey(idx)) return;
        String date = idx < dates.size() ? dates.get(idx) : "";
        String time = idx < times.size() ? times.get(idx) : "";
        String file = idx < files.size() ? files.get(idx) : "";
        String name;
        if (!date.isEmpty() && !time.isEmpty()) {
            name = VideoDownloadManager.buildFileName(cameraName, date, time);
        } else if (!file.isEmpty()) {
            name = file;
        } else {
            name = VideoDownloadManager.buildFileName(cameraName, "", "");
        }
        long est = idx < sizes.length ? sizes[idx] : 0;
        dlProgress.put(idx, -2);
        updateDownloadButton();
        int queued = dlProgress.size();
        Toast.makeText(getApplicationContext(), (queued > 1 ? "已加入下载队列（第 " + queued + " 个）：" : "开始下载：")
                + (idx < labels.size() ? labels.get(idx) : name), Toast.LENGTH_SHORT).show();
        VideoDownloadManager.download(this, urls.get(idx), name, est, new VideoDownloadManager.Callback() {
            @Override
            public void onProgress(int percent) {
                if (finished) return;
                dlProgress.put(idx, percent);
                if (index == idx) updateDownloadButton();
            }

            @Override
            public void onSuccess(String savedPath) {
                if (finished) return;
                dlProgress.remove(idx);
                dlSaved.add(idx);
                updateDownloadButton();
                Toast.makeText(getApplicationContext(), "已保存到 " + savedPath, Toast.LENGTH_LONG).show();
            }

            @Override
            public void onError(Exception e) {
                if (finished) return;
                dlProgress.remove(idx);
                updateDownloadButton();
                Toast.makeText(getApplicationContext(), "下载失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
    }

    private void updateDownloadButton() {
        if (btnDownload == null) return;
        Integer pct = dlProgress.get(index);
        if (pct != null) {
            btnDownload.setEnabled(false);
            if (pct >= 0) btnDownload.setText("下载 " + pct + "%");
            else if (pct == -2) btnDownload.setText("排队中…");
            else btnDownload.setText("下载中…");
        } else if (dlSaved.contains(index)) {
            btnDownload.setEnabled(false);
            btnDownload.setText("已保存");
        } else {
            btnDownload.setEnabled(true);
            btnDownload.setText("下载");
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_STORAGE + 1) {
            int st = pendingExportStart, en = pendingExportEnd;
            pendingExportStart = -1;
            pendingExportEnd = -1;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startExport(st, en);
            } else {
                Toast.makeText(getApplicationContext(), "未授予存储权限，无法导出片段", Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (requestCode != REQ_STORAGE) return;
        int idx = pendingDownloadIndex;
        pendingDownloadIndex = -1;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startDownload(idx);
        } else {
            Toast.makeText(getApplicationContext(), "未授予存储权限，无法保存到下载目录", Toast.LENGTH_LONG).show();
        }
    }

    private void onEnded() {
        if (finished) return;
        if (autoNext && index + 1 < urls.size()) {
            playIndex(index + 1, 0);
        } else {
            updateProgressUi();
            showControls();
        }
    }

    private long currentDuration() {
        long dur = durationMs;
        if (player != null) {
            long d = player.getDuration();
            if (d != C.TIME_UNSET && d > 0) {
                dur = d;
                durationMs = d;
            }
        }
        return dur;
    }

    private void togglePlayPause() {
        if (player == null || urls.isEmpty()) return;
        int state = player.getPlaybackState();
        if (state == Player.STATE_ENDED || state == Player.STATE_IDLE) {
            playIndex(index, 0);
            return;
        }
        player.setPlayWhenReady(!player.getPlayWhenReady());
        updateProgressUi();
        if (player.getPlayWhenReady()) scheduleHideControls();
        else showControls();
    }

    private void updateProgressUi() {
        if (finished || player == null || seekBar == null) return;
        long dur = currentDuration();
        long pos = Math.max(0L, player.getCurrentPosition());
        if (seekTargetMs >= 0) {
            if (Math.abs(pos - seekTargetMs) < 1200 || SystemClock.elapsedRealtime() - seekSetAt > 1500) {
                seekTargetMs = -1;
            } else {
                pos = seekTargetMs;
            }
        }
        if (dur > 0) {
            tvDur.setText(fmtTime(dur));
            if (!userScrubbing) {
                int prog = (int) Math.min(1000L, Math.max(0L, pos * 1000L / dur));
                seekBar.setProgress(prog);
                tvPos.setText(fmtTime(pos));
            }
        } else if (!userScrubbing) {
            tvPos.setText(fmtTime(pos));
        }
        int state = player.getPlaybackState();
        boolean playing = player.getPlayWhenReady() && state != Player.STATE_ENDED && state != Player.STATE_IDLE;
        if (btnPlay != null) {
            btnPlay.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
            btnPlay.setContentDescription(playing ? "暂停" : "播放");
        }
        if (timelineView != null) {
            int startSec = startSecOfIndex(index);
            if (startSec >= 0) {
                float head = (float) ((startSec + pos / 1000.0) % 86400.0);
                timelineView.setPlayheadSec(head);
            } else {
                timelineView.setPlayheadSec(-1f);
            }
        }
    }

    private void showControls() {
        if (topBar == null || bottomBar == null) return;
        controlsHidden = false;
        topBar.setVisibility(View.VISIBLE);
        bottomBar.setVisibility(View.VISIBLE);
        scheduleHideControls();
    }

    private void hideControlsNow() {
        if (topBar == null || bottomBar == null) return;
        controlsHidden = true;
        handler.removeCallbacks(autoHideControls);
        topBar.setVisibility(View.GONE);
        bottomBar.setVisibility(View.GONE);
    }

    private void scheduleHideControls() {
        handler.removeCallbacks(autoHideControls);
        if (player != null && player.getPlayWhenReady()
                && player.getPlaybackState() != Player.STATE_ENDED
                && player.getPlaybackState() != Player.STATE_IDLE) {
            handler.postDelayed(autoHideControls, CONTROLS_HIDE_MS);
        }
    }

    private void finishWithResult() {
        if (finished) return;
        finished = true;
        long pos = 0;
        if (player != null) pos = Math.max(0L, player.getCurrentPosition());
        Intent data = new Intent();
        data.putExtra(RESULT_INDEX, index);
        data.putExtra(RESULT_POSITION_MS, pos);
        setResult(RESULT_OK, data);
        finish();
    }

    @Override
    public void onBackPressed() {
        finishWithResult();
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

    @Override
    protected void onResume() {
        super.onResume();
        if (!finished && AppLock.needsUnlock(this)) {
            AppLock.prompt(this, new Runnable() {
                @Override
                public void run() {
                    resumePlaybackUi();
                }
            }, new Runnable() {
                @Override
                public void run() {
                    finishAffinity();
                }
            });
            return;
        }
        resumePlaybackUi();
    }

    private void resumePlaybackUi() {
        if (finished || isFinishing() || isDestroyed()) return;
        hideSystemBars();
        handler.removeCallbacks(progressTick);
        handler.post(progressTick);
        showControls();
        if (pausedBySystem && player != null) {
            pausedBySystem = false;
            if (player.getPlaybackState() != Player.STATE_ENDED && player.getPlaybackState() != Player.STATE_IDLE) {
                player.setPlayWhenReady(true);
                scheduleHideControls();
            }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(progressTick);
        handler.removeCallbacks(autoHideControls);
        if (player != null && player.getPlayWhenReady()) {
            pausedBySystem = true;
            player.setPlayWhenReady(false);
        }
    }

    @Override
    protected void onDestroy() {
        finished = true;
        handler.removeCallbacksAndMessages(null);
        if (player != null) {
            player.release();
            player = null;
        }
        if (playerView != null) playerView.setPlayer(null);
        super.onDestroy();
    }

    private void updateSoundUi() {
        if (btnSound == null) return;
        btnSound.setImageResource(soundMuted ? R.drawable.ic_sound_off : R.drawable.ic_sound_on);
        btnSound.setColorFilter(getResources().getColor(soundMuted ? R.color.white : R.color.accent));
        btnSound.setContentDescription(soundMuted ? "开启声音" : "关闭声音");
    }

    private static String fmtTime(long ms) {
        long s = Math.max(0L, ms) / 1000L;
        return String.format(Locale.getDefault(), "%02d:%02d", s / 60, s % 60);
    }

    private String friendlyError(PlaybackException error) {
        switch (error.errorCode) {
            case PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS:
                return "服务器返回错误状态（登录可能已过期，或录像文件不存在）";
            case PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND:
                return "录像文件不存在";
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED:
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT:
                return "网络连接失败，请检查与 CamHub 的连接";
            case PlaybackException.ERROR_CODE_DECODING_FAILED:
            case PlaybackException.ERROR_CODE_DECODER_INIT_FAILED:
                return "视频解码失败";
            case PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED:
                return "录像文件格式异常";
            default:
                return error.getErrorCodeName();
        }
    }
}