package com.camhub.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.GestureDetector;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.ExoPlayer;
import com.google.android.exoplayer2.MediaItem;
import com.google.android.exoplayer2.PlaybackException;
import com.google.android.exoplayer2.PlaybackParameters;
import com.google.android.exoplayer2.Player;
import com.google.android.exoplayer2.source.DefaultMediaSourceFactory;
import com.google.android.exoplayer2.ui.PlayerView;
import com.google.android.exoplayer2.upstream.DefaultHttpDataSource;
import com.google.android.exoplayer2.upstream.HttpDataSource;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 录像回放：选择摄像头与日期，按时间升序列表展示，默认自动连播。
 * 播放器使用 ExoPlayer，通过 Cookie 请求头访问 /api/recordings/file/...（服务端解密 + 支持 Range）。
 */
public class PlaybackFragment extends Fragment {

    private Spinner spCamera, spDate;
    private PlayerView playerView;
    private FrameLayout playerBox;
    private TextView tvTitle, tvSummary, tvRecEmpty;
    private CheckBox cbAuto;
    private RecyclerView rv;
    private RecyclerView rvEvents;
    private TimelineView timelineView;
    private View eventBar;
    private TextView tvEventLabel;
    private EventAdapter eventAdapter;
    private SeekBar seekBar;
    private TextView tvPos, tvDur, btnFullscreen, btnSpeed;
    private ImageButton btnPlay, btnTimeJump, btnExport, btnSound;

    private static final int REQ_FULLSCREEN = 1001;
    private static final int REQ_STORAGE = 1002;
    private static final int REQ_EXPORT_STORAGE = 1004;
    private int pendingDownloadIndex = -1;
    private int pendingExportStart = -1;
    private int pendingExportEnd = -1;
    private float playbackSpeed = PlaybackSpeed.DEFAULT;
    private boolean soundMuted = false;

    private boolean userScrubbing = false;
    private long durationMs = 0;
    private long seekTargetMs = -1;
    private long seekSetAt = 0;

    private RecordingAdapter adapter;
    private ExoPlayer player;

    private final List<Camera> cameras = new ArrayList<>();
    private final List<String> dateIds = new ArrayList<>();
    private final List<String> dateLabels = new ArrayList<>();
    private final List<Recording> recordings = new ArrayList<>();
    private final List<TimelineView.Segment> timelineSegs = new ArrayList<>();
    private final List<TimelineView.Event> timelineEvents = new ArrayList<>();

    private int currentCamId = -1;
    private String currentDateShown = "";
    private int currentIndex = -1;

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean destroyed = false;
    private Context appContext;

    /** 约每 250ms 刷新一次进度条、时间与播放/暂停按钮文字。 */
    private final Runnable progressTick = new Runnable() {
        @Override
        public void run() {
            updateProgressUi();
            handler.postDelayed(this, 250);
        }
    };

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_playback, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        appContext = requireContext().getApplicationContext();

        spCamera = view.findViewById(R.id.sp_camera);
        spDate = view.findViewById(R.id.sp_date);
        playerView = view.findViewById(R.id.player_view);
        playerBox = view.findViewById(R.id.player_box);
        tvTitle = view.findViewById(R.id.tv_play_title);
        tvSummary = view.findViewById(R.id.tv_summary);
        tvRecEmpty = view.findViewById(R.id.tv_rec_empty);
        cbAuto = view.findViewById(R.id.cb_auto);
        rv = view.findViewById(R.id.rv_recordings);
        rvEvents = view.findViewById(R.id.rv_events);
        timelineView = view.findViewById(R.id.timeline_view);
        eventBar = view.findViewById(R.id.event_bar);
        tvEventLabel = view.findViewById(R.id.tv_event_label);
        seekBar = view.findViewById(R.id.seek_bar);
        tvPos = view.findViewById(R.id.tv_pos);
        tvDur = view.findViewById(R.id.tv_dur);
        btnPlay = view.findViewById(R.id.btn_play_pause);
        btnTimeJump = view.findViewById(R.id.btn_time_jump);
        btnFullscreen = view.findViewById(R.id.btn_fullscreen);
        btnSpeed = view.findViewById(R.id.btn_speed);
        btnExport = view.findViewById(R.id.btn_export);
        btnSound = view.findViewById(R.id.btn_sound);

        // 按 16:9 固定播放器高度，避免加载时布局跳动
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int w = screenW - dp(16);
        int h = Math.max(dp(160), w * 9 / 16);
        ViewGroup.LayoutParams lp = playerBox.getLayoutParams();
        lp.height = h;
        playerBox.setLayoutParams(lp);

        rv.setLayoutManager(new LinearLayoutManager(requireContext()));
        rv.setItemAnimator(null);
        adapter = new RecordingAdapter(new RecordingAdapter.OnItemClick() {
            @Override
            public void onClick(int index) {
                playIndex(index);
            }
        }, new RecordingAdapter.OnDownloadClick() {
            @Override
            public void onDownload(int index) {
                requestDownload(index);
            }
        });
        rv.setAdapter(adapter);

        if (rvEvents != null) {
            rvEvents.setLayoutManager(new LinearLayoutManager(requireContext(), RecyclerView.HORIZONTAL, false));
            rvEvents.setItemAnimator(null);
            eventAdapter = new EventAdapter();
            rvEvents.setAdapter(eventAdapter);
        }
        if (timelineView != null) {
            timelineView.setOnSeekListener(new TimelineView.OnSeekListener() {
                @Override
                public void onSeek(int sec) {
                    jumpToClockSec(sec);
                }
            });
        }

        // ExoPlayer + 带 Cookie 的 HTTP 数据源
        Map<String, String> headers = new LinkedHashMap<>();
        String cookie = ApiClient.get(requireContext()).cookie();
        if (cookie != null && !cookie.isEmpty()) headers.put("Cookie", cookie);
        String playToken = ApiClient.get(requireContext()).playToken();
        if (playToken != null && !playToken.isEmpty()) headers.put("X-Playback-Token", playToken);
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setDefaultRequestProperties(headers)
                .setConnectTimeoutMs(10000)
                .setReadTimeoutMs(20000)
                .setAllowCrossProtocolRedirects(true);
        player = new ExoPlayer.Builder(requireContext())
                .setMediaSourceFactory(new DefaultMediaSourceFactory(http))
                .build();
        playerView.setPlayer(player);
        playerView.setUseController(false);
        playerView.setKeepContentOnPlayerReset(true);
        player.setVolume(soundMuted ? 0f : 1f);
        updateSoundUi();
        if (btnSound != null) {
            btnSound.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    soundMuted = !soundMuted;
                    if (player != null) player.setVolume(soundMuted ? 0f : 1f);
                    updateSoundUi();
                }
            });
        }
        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_ENDED) onEnded();
            }

            @Override
            public void onPlayerError(@NonNull PlaybackException error) {
                if (destroyed) return;
                if (httpStatusOf(error) == 403) {
                    if (getActivity() instanceof MainActivity) {
                        ((MainActivity) getActivity()).onPlaybackLocked();
                    }
                    return;
                }
                String msg = friendlyError(error);
                if (isAdded()) {
                    Toast.makeText(appContext, "播放失败：" + msg, Toast.LENGTH_LONG).show();
                }
                if (tvTitle != null) tvTitle.setText("播放失败：" + msg);
            }
        });

        spCamera.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View v, int position, long id) {
                if (position < 0 || position >= cameras.size()) return;
                Camera c = cameras.get(position);
                if (c.id == currentCamId) return;
                currentCamId = c.id;
                loadDates(c.id);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        spDate.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View v, int position, long id) {
                if (position < 0 || position >= dateIds.size()) return;
                String d = dateIds.get(position);
                if (d.equals(currentDateShown)) return;
                currentDateShown = d;
                loadRecordings(currentCamId, d);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        cbAuto.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (isChecked && recordings.size() > 0 && (currentIndex < 0 || player == null || player.getPlaybackState() == Player.STATE_IDLE || player.getPlaybackState() == Player.STATE_ENDED)) {
                playIndex(Math.max(0, currentIndex));
            }
        });

        // 自定义进度条：拖动时只更新时间文字，松手后再 seek，避免拖动过程中被播放进度回写打断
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
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                userScrubbing = false;
                if (player == null || recordings.isEmpty() || currentIndex < 0) return;
                long dur = currentDuration();
                if (dur <= 0) return;
                long target = dur * sb.getProgress() / 1000;
                if (!player.isCurrentMediaItemSeekable()) {
                    Toast.makeText(appContext, "该录像片段暂不支持拖动进度", Toast.LENGTH_LONG).show();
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
            }
        });
        if (btnTimeJump != null) {
            btnTimeJump.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showTimeJumpDialog();
                }
            });
        }
        if (btnFullscreen != null) {
            btnFullscreen.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openFullscreen();
                }
            });
        }
        if (btnSpeed != null) {
            btnSpeed.setText(PlaybackSpeed.label(playbackSpeed));
            btnSpeed.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    playbackSpeed = PlaybackSpeed.next(playbackSpeed);
                    applyPlaybackSpeed();
                }
            });
        }
        if (btnExport != null) {
            btnExport.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showExportDialog();
                }
            });
        }
        attachPlayerTouch();

        tvSummary.setText("加载中…");
        loadCameras();
    }

    @Override
    public void onResume() {
        super.onResume();
        if (getActivity() != null) {
            getActivity().getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        handler.removeCallbacks(progressTick);
        handler.post(progressTick);
    }

    @Override
    public void onPause() {
        super.onPause();
        if (getActivity() != null) {
            getActivity().getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        handler.removeCallbacks(progressTick);
        if (player != null) player.setPlayWhenReady(false);
    }

    @Override
    public void onDestroyView() {
        destroyed = true;
        handler.removeCallbacksAndMessages(null);
        io.shutdownNow();
        if (player != null) {
            player.release();
            player = null;
        }
        if (playerView != null) playerView.setPlayer(null);
        super.onDestroyView();
    }

    private void updateSoundUi() {
        if (btnSound == null) return;
        btnSound.setImageResource(soundMuted ? R.drawable.ic_sound_off : R.drawable.ic_sound_on);
        btnSound.setColorFilter(getResources().getColor(soundMuted ? R.color.muted : R.color.accent));
        btnSound.setContentDescription(soundMuted ? "开启声音" : "关闭声音");
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private ApiClient api() {
        return ApiClient.get(appContext);
    }

    private void loadCameras() {
        if (destroyed) return;
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject o = api().get("/api/cameras");
                    JSONArray arr = o.optJSONArray("cameras");
                    final List<Camera> list = new ArrayList<>();
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) list.add(Camera.from(arr.getJSONObject(i)));
                    }
                    handler.post(() -> {
                        if (destroyed || !isAdded()) return;
                        cameras.clear();
                        cameras.addAll(list);
                        List<String> labels = new ArrayList<>();
                        for (Camera c : cameras) labels.add(c.enabled ? c.name : c.name + "（已停用）");
                        ArrayAdapter<String> ad = new ArrayAdapter<>(requireContext(), android.R.layout.simple_spinner_item, labels);
                        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
                        spCamera.setAdapter(ad);
                        if (cameras.isEmpty()) {
                            tvSummary.setText("没有可回放的摄像头");
                            tvRecEmpty.setText("暂无摄像头");
                            tvRecEmpty.setVisibility(View.VISIBLE);
                            return;
                        }
                        currentCamId = -1;
                        // 触发选中第一个
                        spCamera.setSelection(0);
                        Camera first = cameras.get(0);
                        currentCamId = first.id;
                        loadDates(first.id);
                    });
                } catch (final Exception e) {
                    handler.post(() -> {
                        if (destroyed || !isAdded()) return;
                        if (e instanceof ApiClient.ApiException && ((ApiClient.ApiException) e).isUnauthorized()) {
                            if (getActivity() instanceof MainActivity) ((MainActivity) getActivity()).handleUnauthorized();
                            return;
                        }
                        tvSummary.setText("加载摄像头失败：" + e.getMessage());
                    });
                }
            }
        });
    }

    private void loadDates(final int camId) {
        if (destroyed) return;
        tvSummary.setText("加载录像日期…");
        tvRecEmpty.setVisibility(View.GONE);
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject o = api().get("/api/recordings/dates?camera_id=" + camId);
                    JSONArray arr = o.optJSONArray("dates");
                    final List<String> ids = new ArrayList<>();
                    final List<String> labels = new ArrayList<>();
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject d = arr.getJSONObject(i);
                            String date = d.optString("date", "");
                            if (date.isEmpty()) continue;
                            int count = d.optInt("count", 0);
                            long size = d.optLong("size", 0);
                            ids.add(date);
                            labels.add(prettyDate(date) + " · " + count + " 段 · " + fmtSize(size));
                        }
                    }
                    handler.post(() -> {
                        if (destroyed || !isAdded()) return;
                        if (camId != currentCamId) return;
                        dateIds.clear();
                        dateIds.addAll(ids);
                        dateLabels.clear();
                        dateLabels.addAll(labels);
                        recordings.clear();
                        adapter.setItems(recordings);
                        resetPlayer();
                        clearTimeline();
                        ArrayAdapter<String> ad = new ArrayAdapter<>(requireContext(), android.R.layout.simple_spinner_item, dateLabels);
                        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
                        spDate.setAdapter(ad);
                        if (dateIds.isEmpty()) {
                            currentDateShown = "";
                            tvSummary.setText("该摄像头暂无录像");
                            tvRecEmpty.setText("暂无录像");
                            tvRecEmpty.setVisibility(View.VISIBLE);
                            tvTitle.setText("请选择录像");
                            return;
                        }
                        currentDateShown = dateIds.get(0);
                        spDate.setSelection(0);
                        loadRecordings(camId, currentDateShown);
                    });
                } catch (final Exception e) {
                    handler.post(() -> {
                        if (destroyed || !isAdded() || camId != currentCamId) return;
                        if (e instanceof ApiClient.ApiException) {
                            ApiClient.ApiException ae = (ApiClient.ApiException) e;
                            if (ae.isUnauthorized()) {
                                if (getActivity() instanceof MainActivity) ((MainActivity) getActivity()).handleUnauthorized();
                                return;
                            }
                            if (ae.status == 403) {
                                if (getActivity() instanceof MainActivity) ((MainActivity) getActivity()).onPlaybackLocked();
                                return;
                            }
                        }
                        tvSummary.setText("加载录像日期失败：" + e.getMessage());
                    });
                }
            }
        });
    }

    private void loadRecordings(final int camId, final String date) {
        if (destroyed) return;
        tvSummary.setText("加载录像列表…");
        tvRecEmpty.setVisibility(View.GONE);
        clearTimeline();
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject o = api().get("/api/recordings?camera_id=" + camId + "&date=" + date);
                    JSONArray arr = o.optJSONArray("recordings");
                    final List<Recording> list = new ArrayList<>();
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            Recording r = Recording.from(arr.getJSONObject(i));
                            if (r.url != null && !r.url.isEmpty()) list.add(r);
                        }
                    }
                    // 按日期 + 时间升序排列，回放时从早到晚自动连播
                    Collections.sort(list, new Comparator<Recording>() {
                        @Override
                        public int compare(Recording a, Recording b) {
                            String ka = a.date + "_" + a.time + "_" + a.file;
                            String kb = b.date + "_" + b.time + "_" + b.file;
                            return ka.compareTo(kb);
                        }
                    });
                    // 同步服务端 24h 时间轴与移动侦测事件列表（失败时本地按录像时间生成兜底时间轴）
                    final List<TimelineView.Segment> segs = new ArrayList<>();
                    final List<TimelineView.Event> evs = new ArrayList<>();
                    try {
                        JSONObject tl = api().get("/api/recordings/timeline?camera_id=" + camId + "&date=" + date);
                        JSONArray sa = tl.optJSONArray("segments");
                        if (sa != null) {
                            for (int i = 0; i < sa.length(); i++) {
                                JSONObject so = sa.getJSONObject(i);
                                segs.add(new TimelineView.Segment(
                                        (float) so.optDouble("start_sec", 0),
                                        (float) so.optDouble("end_sec", 0),
                                        so.optLong("size", 0),
                                        so.optString("url", "")));
                            }
                        }
                        JSONArray ea = tl.optJSONArray("events");
                        if (ea != null) {
                            for (int i = 0; i < ea.length(); i++) {
                                JSONObject eo = ea.getJSONObject(i);
                                evs.add(new TimelineView.Event(
                                        (float) eo.optDouble("start_sec", 0),
                                        (float) eo.optDouble("end_sec", 0),
                                        (float) eo.optDouble("peak_score", 0)));
                            }
                        }
                    } catch (Exception ignored) {
                    }
                    if (segs.isEmpty()) segs.addAll(buildFallbackSegments(list));
                    handler.post(() -> {
                        if (destroyed || !isAdded()) return;
                        if (camId != currentCamId || !date.equals(currentDateShown)) return;
                        recordings.clear();
                        recordings.addAll(list);
                        currentIndex = -1;
                        adapter.setItems(recordings);
                        timelineSegs.clear();
                        timelineSegs.addAll(segs);
                        timelineEvents.clear();
                        timelineEvents.addAll(evs);
                        if (timelineView != null) timelineView.setData(timelineSegs, timelineEvents);
                        if (eventAdapter != null) eventAdapter.setItems(timelineEvents);
                        if (eventBar != null) {
                            eventBar.setVisibility(timelineEvents.isEmpty() ? View.GONE : View.VISIBLE);
                            if (tvEventLabel != null) tvEventLabel.setText("事件 " + timelineEvents.size() + "：");
                        }
                        resetPlayer();
                        long total = 0;
                        for (Recording r : recordings) total += r.size;
                        if (recordings.isEmpty()) {
                            tvSummary.setText("该日期暂无录像");
                            tvRecEmpty.setText("该日期暂无录像");
                            tvRecEmpty.setVisibility(View.VISIBLE);
                            tvTitle.setText("请选择录像");
                            return;
                        }
                        tvRecEmpty.setVisibility(View.GONE);
                        tvSummary.setText("共 " + recordings.size() + " 段 · " + fmtSize(total) + " · 滑块定位 / 双指缩放");
                        if (cbAuto.isChecked()) {
                            playIndex(0);
                        } else {
                            tvTitle.setText("共 " + recordings.size() + " 段，点击下方列表选择片段");
                        }
                    });
                } catch (final Exception e) {
                    handler.post(() -> {
                        if (destroyed || !isAdded()) return;
                        if (e instanceof ApiClient.ApiException) {
                            ApiClient.ApiException ae = (ApiClient.ApiException) e;
                            if (ae.isUnauthorized()) {
                                if (getActivity() instanceof MainActivity) ((MainActivity) getActivity()).handleUnauthorized();
                                return;
                            }
                            if (ae.status == 403) {
                                if (getActivity() instanceof MainActivity) ((MainActivity) getActivity()).onPlaybackLocked();
                                return;
                            }
                        }
                        tvSummary.setText("加载录像失败：" + e.getMessage());
                    });
                }
            }
        });
    }

    private void clearTimeline() {
        timelineSegs.clear();
        timelineEvents.clear();
        if (timelineView != null) timelineView.clear();
        if (eventAdapter != null) eventAdapter.setItems(timelineEvents);
        if (eventBar != null) eventBar.setVisibility(View.GONE);
    }

    /** 从录像文件名/时间解析当日起始秒数（HHmmss 或 HH:mm:ss）。 */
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

    private static int startSecOf(Recording r) {
        int sec = clockSecOf(r.time);
        if (sec >= 0) return sec;
        if (r.file != null) {
            // 兼容 camX_YYYYMMDD_HHMMSS.mp4 形式
            int us = r.file.lastIndexOf('_');
            if (us >= 0) {
                int dot = r.file.lastIndexOf('.');
                String hm = dot > us ? r.file.substring(us + 1, dot) : r.file.substring(us + 1);
                sec = clockSecOf(hm);
            }
        }
        return sec;
    }

    private static List<TimelineView.Segment> buildFallbackSegments(List<Recording> list) {
        List<TimelineView.Segment> out = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            Recording r = list.get(i);
            int start = startSecOf(r);
            if (start < 0) continue;
            int next = i + 1 < list.size() ? startSecOf(list.get(i + 1)) : -1;
            int end;
            if (next > start && next - start <= 3600) end = next;
            else end = Math.min(86400, start + 300);
            out.add(new TimelineView.Segment(start, end, r.size, r.url));
        }
        return out;
    }

    /** 当前播放位置对应的当天时刻（秒），用于时间跳转弹窗初始值。 */
    private int currentClockSec() {
        int startSec = -1;
        if (currentIndex >= 0 && currentIndex < recordings.size()) startSec = startSecOf(recordings.get(currentIndex));
        if (startSec < 0 && !recordings.isEmpty()) startSec = startSecOf(recordings.get(0));
        if (startSec < 0) startSec = 0;
        long posMs = player != null ? Math.max(0L, player.getCurrentPosition()) : 0L;
        return (int) ((startSec + posMs / 1000L) % 86400L);
    }

    /** 竖屏回放：弹出时间跳转窗口，转盘选择时刻后跳到对应录像位置。 */
    private void showTimeJumpDialog() {
        if (!isAdded() || getContext() == null) return;
        if (recordings.isEmpty() || timelineSegs.isEmpty()) {
            Toast.makeText(appContext, "暂无可跳转的录像", Toast.LENGTH_SHORT).show();
            return;
        }
        TimeJumpDialog.show(requireContext(), currentClockSec(), new TimeJumpDialog.OnTimeSelected() {
            @Override
            public void onTime(int secOfDay) {
                jumpToClockSec(secOfDay);
            }
        });
    }

    /** 点击时间轴或事件：找到对应录像片段并从该时刻开始播放。 */
    private void jumpToClockSec(int sec) {
        if (destroyed || recordings.isEmpty() || timelineSegs.isEmpty()) return;
        sec = ((sec % 86400) + 86400) % 86400;
        TimelineView.Segment hit = null;
        for (TimelineView.Segment s : timelineSegs) {
            if (sec >= s.startSec - 1f && sec <= s.endSec + 1f) {
                hit = s;
                break;
            }
        }
        if (hit == null) {
            float best = Float.MAX_VALUE;
            for (TimelineView.Segment s : timelineSegs) {
                float d = sec < s.startSec ? (s.startSec - sec) : (sec > s.endSec ? (sec - s.endSec) : 0f);
                if (d < best) {
                    best = d;
                    hit = s;
                }
            }
        }
        if (hit == null) return;
        int idx = findRecordingIndex(hit);
        if (idx < 0) return;
        long offset = Math.max(0L, Math.round((sec - hit.startSec) * 1000.0));
        // 若命中的是该片段之后的空白时刻，从片段开头播起
        if (sec > hit.endSec) offset = 0L;
        playIndex(idx, offset);
    }

    private int findRecordingIndex(TimelineView.Segment seg) {
        if (seg.url != null && !seg.url.isEmpty()) {
            for (int i = 0; i < recordings.size(); i++) {
                Recording r = recordings.get(i);
                if (r.url.equals(seg.url) || (!r.file.isEmpty() && seg.url.endsWith(r.file))) return i;
            }
        }
        int segStart = Math.round(seg.startSec);
        int bestIdx = -1;
        int bestDiff = Integer.MAX_VALUE;
        for (int i = 0; i < recordings.size(); i++) {
            int st = startSecOf(recordings.get(i));
            if (st < 0) continue;
            int diff = Math.abs(st - segStart);
            if (diff < bestDiff) {
                bestDiff = diff;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private static String clockText(int sec) {
        sec = ((sec % 86400) + 86400) % 86400;
        return String.format(Locale.getDefault(), "%02d:%02d:%02d", sec / 3600, (sec % 3600) / 60, sec % 60);
    }

    /** 横向事件条适配器：支持大量事件回收复用，点击跳到对应时刻。 */
    private class EventAdapter extends RecyclerView.Adapter<EventAdapter.VH> {
        private final List<TimelineView.Event> items = new ArrayList<>();
        private final int padH = dp(6);
        private final int padV = dp(2);
        private final int marginEnd = dp(4);

        void setItems(List<TimelineView.Event> src) {
            items.clear();
            if (src != null) items.addAll(src);
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            TextView tv = new TextView(parent.getContext());
            tv.setTextSize(10);
            tv.setSingleLine(true);
            tv.setTextColor(Color.parseColor("#F5A623"));
            tv.setBackgroundResource(R.drawable.bg_pill);
            tv.setPadding(padH, padV, padH, padV);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(marginEnd);
            tv.setLayoutParams(lp);
            return new VH(tv);
        }

        @Override
        public void onBindViewHolder(@NonNull VH holder, int position) {
            final TimelineView.Event ev = items.get(position);
            final int sec = Math.round(ev.startSec);
            holder.tv.setText(clockText(sec));
            holder.tv.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    jumpToClockSec(sec);
                }
            });
        }

        @Override
        public int getItemCount() {
            return items.size();
        }

        class VH extends RecyclerView.ViewHolder {
            final TextView tv;

            VH(TextView v) {
                super(v);
                tv = v;
            }
        }
    }

    private void resetPlayer() {
        currentIndex = -1;
        durationMs = 0;
        seekTargetMs = -1;
        userScrubbing = false;
        if (player != null) {
            player.stop();
            player.clearMediaItems();
        }
        if (adapter != null) adapter.setActive(-1);
        if (seekBar != null) seekBar.setProgress(0);
        if (tvPos != null) tvPos.setText("00:00");
        if (tvDur != null) tvDur.setText("00:00");
        if (btnPlay != null) {
            btnPlay.setImageResource(R.drawable.ic_play);
            btnPlay.setContentDescription("播放");
        }
    }

    private void playIndex(int index) {
        playIndex(index, 0L);
    }

    private void playIndex(int index, long startPosMs) {
        if (destroyed || player == null || index < 0 || index >= recordings.size()) return;
        final Recording r = recordings.get(index);
        currentIndex = index;
        durationMs = 0;
        seekTargetMs = -1;
        userScrubbing = false;
        if (seekBar != null) seekBar.setProgress(0);
        if (tvPos != null) tvPos.setText("00:00");
        if (tvDur != null) tvDur.setText("00:00");
        String url = api().baseUrl() + r.url;
        try {
            MediaItem item = MediaItem.fromUri(Uri.parse(url));
            if (startPosMs > 0) player.setMediaItem(item, startPosMs);
            else player.setMediaItem(item);
            player.prepare();
            player.setPlaybackParameters(new PlaybackParameters(playbackSpeed));
            player.setPlayWhenReady(true);
        } catch (Exception e) {
            tvTitle.setText("播放失败：" + e.getMessage());
            return;
        }
        tvTitle.setText("正在播放 " + r.prettyTime() + "（第 " + (index + 1) + "/" + recordings.size() + " 段）");
        adapter.setActive(index);
        rv.scrollToPosition(index);
        updateProgressUi();
    }

    private void applyPlaybackSpeed() {
        if (player != null) {
            player.setPlaybackParameters(new PlaybackParameters(playbackSpeed));
        }
        if (btnSpeed != null) btnSpeed.setText(PlaybackSpeed.label(playbackSpeed));
    }

    /** 当前播放时刻所在录像段的结束时刻（秒），用于导出弹窗默认值。 */
    private int currentSegmentEndSec() {
        int cur = currentClockSec();
        for (TimelineView.Segment s : timelineSegs) {
            if (cur >= s.startSec && cur <= s.endSec) return Math.round(s.endSec);
        }
        return Math.min(86399, cur + 300);
    }

    private void showExportDialog() {
        if (!isAdded() || getContext() == null) return;
        if (recordings.isEmpty() || currentCamId < 0 || currentDateShown.isEmpty()) {
            Toast.makeText(appContext, "暂无可导出的录像", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipExportDialog.show(requireContext(), currentClockSec(), currentSegmentEndSec(),
                new ClipExportDialog.OnRangeSelected() {
                    @Override
                    public void onRange(int startSec, int endSec) {
                        requestExport(startSec, endSec);
                    }
                });
    }

    private void requestExport(int startSec, int endSec) {
        if (destroyed) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && appContext.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            pendingExportStart = startSec;
            pendingExportEnd = endSec;
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_EXPORT_STORAGE);
            return;
        }
        startExport(startSec, endSec);
    }

    private void startExport(int startSec, int endSec) {
        if (destroyed || currentCamId < 0 || currentDateShown.isEmpty()) return;
        String day = currentDateShown.replace("-", "");
        String path = "/api/recordings/export?camera_id=" + currentCamId
                + "&date=" + day + "&start=" + startSec + "&end=" + endSec;
        String range = String.format(Locale.getDefault(), "%02d%02d-%02d%02d",
                startSec / 3600, (startSec % 3600) / 60, endSec / 3600, (endSec % 3600) / 60);
        String name = VideoDownloadManager.buildFileName(currentCameraName() + "_" + range, day, "");
        Toast.makeText(appContext, "已加入下载队列：" + TimeJumpDialog.clockText(startSec) + " - " + TimeJumpDialog.clockText(endSec), Toast.LENGTH_SHORT).show();
        VideoDownloadManager.download(appContext, path, name, 0, new VideoDownloadManager.Callback() {
            @Override
            public void onProgress(int percent) {
            }

            @Override
            public void onSuccess(String savedPath) {
                if (destroyed || !isAdded()) return;
                Toast.makeText(appContext, "片段已导出到 " + savedPath, Toast.LENGTH_LONG).show();
            }

            @Override
            public void onError(Exception e) {
                if (destroyed || !isAdded()) return;
                if (e instanceof ApiClient.ApiException && getActivity() instanceof MainActivity) {
                    ApiClient.ApiException ae = (ApiClient.ApiException) e;
                    if (ae.isUnauthorized()) {
                        ((MainActivity) getActivity()).handleUnauthorized();
                        return;
                    }
                    if (ae.status == 403) {
                        ((MainActivity) getActivity()).onPlaybackLocked();
                        return;
                    }
                }
                Toast.makeText(appContext, "导出失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
    }

    @SuppressLint("ClickableViewAccessibility")
    private void attachPlayerTouch() {
        if (playerView == null) return;
        final GestureDetector detector = new GestureDetector(requireContext(), new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                openFullscreen();
                return true;
            }
        });
        playerView.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                return detector.onTouchEvent(event);
            }
        });
    }

    private String currentCameraName() {
        for (Camera c : cameras) {
            if (c.id == currentCamId) return c.name;
        }
        return "";
    }

    /** 进入横屏全屏回放：带上当前摄像头的整日录像列表，全屏里同样支持拖动进度和自动连播。 */
    private void openFullscreen() {
        if (destroyed) return;
        if (recordings.isEmpty()) {
            if (isAdded()) Toast.makeText(appContext, "暂无可播放的录像", Toast.LENGTH_SHORT).show();
            return;
        }
        int idx = currentIndex >= 0 ? currentIndex : 0;
        ArrayList<String> urls = new ArrayList<>();
        ArrayList<String> labels = new ArrayList<>();
        ArrayList<String> files = new ArrayList<>();
        ArrayList<String> dates = new ArrayList<>();
        ArrayList<String> times = new ArrayList<>();
        long[] sizes = new long[recordings.size()];
        String base = api().baseUrl();
        for (int i = 0; i < recordings.size(); i++) {
            Recording r = recordings.get(i);
            urls.add(base + r.url);
            labels.add(r.prettyTime());
            files.add(r.file);
            dates.add(r.date);
            times.add(r.time);
            sizes[i] = r.size;
        }
        long pos = 0;
        if (currentIndex >= 0 && player != null) pos = Math.max(0L, player.getCurrentPosition());
        Intent i = new Intent(requireContext(), PlaybackFullscreenActivity.class);
        i.putStringArrayListExtra(PlaybackFullscreenActivity.EXTRA_URLS, urls);
        i.putStringArrayListExtra(PlaybackFullscreenActivity.EXTRA_LABELS, labels);
        i.putExtra(PlaybackFullscreenActivity.EXTRA_INDEX, idx);
        i.putExtra(PlaybackFullscreenActivity.EXTRA_AUTONEXT, cbAuto != null && cbAuto.isChecked());
        i.putExtra(PlaybackFullscreenActivity.EXTRA_POSITION_MS, pos);
        i.putExtra(PlaybackFullscreenActivity.EXTRA_CAMERA_NAME, currentCameraName());
        i.putExtra(PlaybackFullscreenActivity.EXTRA_CAMERA_ID, currentCamId);
        i.putStringArrayListExtra(PlaybackFullscreenActivity.EXTRA_FILES, files);
        i.putStringArrayListExtra(PlaybackFullscreenActivity.EXTRA_DATES, dates);
        i.putStringArrayListExtra(PlaybackFullscreenActivity.EXTRA_TIMES, times);
        i.putExtra(PlaybackFullscreenActivity.EXTRA_SIZES, sizes);
        // 把当前日期的 24h 时间轴片段与事件一并带入全屏，供全屏时间轴绘制和点击跳转
        int segN = timelineSegs.size();
        float[] segStart = new float[segN], segEnd = new float[segN];
        ArrayList<String> segUrl = new ArrayList<>();
        for (int k = 0; k < segN; k++) {
            TimelineView.Segment sg = timelineSegs.get(k);
            segStart[k] = sg.startSec;
            segEnd[k] = sg.endSec;
            segUrl.add(sg.url == null ? "" : sg.url);
        }
        int evN = timelineEvents.size();
        float[] evStart = new float[evN], evEnd = new float[evN], evScore = new float[evN];
        for (int k = 0; k < evN; k++) {
            TimelineView.Event ev = timelineEvents.get(k);
            evStart[k] = ev.startSec;
            evEnd[k] = ev.endSec;
            evScore[k] = ev.peakScore;
        }
        i.putExtra(PlaybackFullscreenActivity.EXTRA_TL_SEG_START, segStart);
        i.putExtra(PlaybackFullscreenActivity.EXTRA_TL_SEG_END, segEnd);
        i.putStringArrayListExtra(PlaybackFullscreenActivity.EXTRA_TL_SEG_URL, segUrl);
        i.putExtra(PlaybackFullscreenActivity.EXTRA_TL_EV_START, evStart);
        i.putExtra(PlaybackFullscreenActivity.EXTRA_TL_EV_END, evEnd);
        i.putExtra(PlaybackFullscreenActivity.EXTRA_TL_EV_SCORE, evScore);
        startActivityForResult(i, REQ_FULLSCREEN);
    }

    /** 列表行「下载」：Android 7–9 先申请存储权限，Android 10+ 直接保存到「下载/CamHub」。 */
    private void requestDownload(int index) {
        if (index < 0 || index >= recordings.size()) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && appContext.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            pendingDownloadIndex = index;
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
            return;
        }
        startDownload(index);
    }

    private void startDownload(int index) {
        if (index < 0 || index >= recordings.size() || adapter == null) return;
        final Recording r = recordings.get(index);
        final String key = r.file;
        final String fileName = VideoDownloadManager.buildFileName(currentCameraName(), r.date, r.time);
        adapter.setDownloadLabel(key, "连接中…");
        if (isAdded()) Toast.makeText(appContext, "开始下载：" + r.prettyTime(), Toast.LENGTH_SHORT).show();
        VideoDownloadManager.download(appContext, r.url, fileName, r.size, new VideoDownloadManager.Callback() {
            @Override
            public void onProgress(int percent) {
                if (destroyed || adapter == null) return;
                adapter.setDownloadLabel(key, percent < 0 ? "下载中…" : (percent + "%"));
            }

            @Override
            public void onSuccess(String savedPath) {
                if (destroyed || adapter == null) return;
                adapter.setDownloadLabel(key, "✓已保存");
                if (isAdded()) Toast.makeText(appContext, "已保存到 " + savedPath, Toast.LENGTH_LONG).show();
            }

            @Override
            public void onError(Exception e) {
                if (destroyed || adapter == null) return;
                adapter.setDownloadLabel(key, null);
                if (e instanceof ApiClient.ApiException) {
                    ApiClient.ApiException ae = (ApiClient.ApiException) e;
                    if (getActivity() instanceof MainActivity) {
                        if (ae.isUnauthorized()) {
                            ((MainActivity) getActivity()).handleUnauthorized();
                            return;
                        }
                        if (ae.status == 403) {
                            ((MainActivity) getActivity()).onPlaybackLocked();
                            return;
                        }
                    }
                }
                if (isAdded()) Toast.makeText(appContext, "下载失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_EXPORT_STORAGE) {
            int st = pendingExportStart, en = pendingExportEnd;
            pendingExportStart = -1;
            pendingExportEnd = -1;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startExport(st, en);
            } else if (isAdded()) {
                Toast.makeText(appContext, "未授予存储权限，无法导出片段", Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (requestCode != REQ_STORAGE) return;
        int idx = pendingDownloadIndex;
        pendingDownloadIndex = -1;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startDownload(idx);
        } else if (isAdded()) {
            Toast.makeText(appContext, "未授予存储权限，无法保存到下载目录", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_FULLSCREEN) return;
        if (resultCode != android.app.Activity.RESULT_OK || data == null) return;
        int idx = data.getIntExtra(PlaybackFullscreenActivity.RESULT_INDEX, -1);
        long pos = Math.max(0L, data.getLongExtra(PlaybackFullscreenActivity.RESULT_POSITION_MS, 0L));
        if (idx < 0 || idx >= recordings.size()) return;
        playIndex(idx, pos);
    }

    private void onEnded() {
        if (destroyed) return;
        if (cbAuto.isChecked() && currentIndex + 1 < recordings.size()) {
            playIndex(currentIndex + 1);
        } else if (currentIndex >= recordings.size() - 1) {
            if (cbAuto.isChecked()) {
                tvTitle.setText("已播放完 " + recordings.size() + " 段录像（本日结束）");
            }
            updateProgressUi();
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
        if (player == null || recordings.isEmpty()) return;
        if (currentIndex < 0) {
            playIndex(0);
            return;
        }
        int state = player.getPlaybackState();
        if (state == Player.STATE_ENDED || state == Player.STATE_IDLE) {
            playIndex(currentIndex);
            return;
        }
        player.setPlayWhenReady(!player.getPlayWhenReady());
        updateProgressUi();
    }

    /** 刷新自定义控制条：进度、当前时间、总时长、播放/暂停按钮文字。 */
    private void updateProgressUi() {
        if (destroyed || player == null || seekBar == null) return;
        long dur = player.getDuration();
        if (dur != C.TIME_UNSET && dur > 0) durationMs = dur;
        long d = durationMs;
        long pos = player.getCurrentPosition();
        if (pos < 0) pos = 0;
        if (seekTargetMs >= 0) {
            // seek 生效前短暂保持目标位置，避免进度条先跳回旧位置再跳过去
            if (Math.abs(pos - seekTargetMs) < 1200 || SystemClock.elapsedRealtime() - seekSetAt > 1500) {
                seekTargetMs = -1;
            } else {
                pos = seekTargetMs;
            }
        }
        if (d > 0) {
            tvDur.setText(fmtTime(d));
            if (!userScrubbing) {
                int prog = (int) Math.min(1000L, Math.max(0L, pos * 1000L / d));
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
            int idx = currentIndex;
            if (idx >= 0 && idx < recordings.size()) {
                int startSec = startSecOf(recordings.get(idx));
                if (startSec >= 0) {
                    float head = (float) ((startSec + pos / 1000.0) % 86400.0);
                    timelineView.setPlayheadSec(head);
                } else {
                    timelineView.setPlayheadSec(-1f);
                }
            } else {
                timelineView.setPlayheadSec(-1f);
            }
        }
    }

    private static String fmtTime(long ms) {
        long s = Math.max(0L, ms) / 1000L;
        return String.format(Locale.getDefault(), "%02d:%02d", s / 60, s % 60);
    }

    private static int httpStatusOf(PlaybackException error) {
        Throwable c = error == null ? null : error.getCause();
        while (c != null) {
            if (c instanceof HttpDataSource.InvalidResponseCodeException) {
                return ((HttpDataSource.InvalidResponseCodeException) c).responseCode;
            }
            c = c.getCause();
        }
        return -1;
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

    private static String prettyDate(String yyyymmdd) {
        if (yyyymmdd.length() == 8) {
            return yyyymmdd.substring(0, 4) + "-" + yyyymmdd.substring(4, 6) + "-" + yyyymmdd.substring(6, 8);
        }
        return yyyymmdd;
    }

    private static String fmtSize(long bytes) {
        double mb = bytes / 1024.0 / 1024.0;
        if (mb >= 1024) return String.format(Locale.getDefault(), "%.2f GB", mb / 1024.0);
        return String.format(Locale.getDefault(), "%.1f MB", mb);
    }
}