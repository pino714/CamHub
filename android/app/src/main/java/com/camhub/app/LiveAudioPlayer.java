package com.camhub.app;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.DefaultLoadControl;
import com.google.android.exoplayer2.ExoPlayer;
import com.google.android.exoplayer2.MediaItem;
import com.google.android.exoplayer2.PlaybackException;
import com.google.android.exoplayer2.Player;
import com.google.android.exoplayer2.audio.AudioAttributes;
import com.google.android.exoplayer2.extractor.DefaultExtractorsFactory;
import com.google.android.exoplayer2.source.MediaSource;
import com.google.android.exoplayer2.source.ProgressiveMediaSource;
import com.google.android.exoplayer2.trackselection.DefaultTrackSelector;
import com.google.android.exoplayer2.upstream.DefaultHttpDataSource;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 实时监听声音：复用服务端 /api/cameras/{id}/live/fmp4 的已有 fMP4 实时流，
 * 只选音频轨播放（不重复连接摄像头），断流后自动重连。
 */
public class LiveAudioPlayer {

    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private ExoPlayer player;
    private int cameraId = -1;
    private boolean wantPlay = false;
    private boolean released = false;

    private final Runnable reconnect = new Runnable() {
        @Override
        public void run() {
            if (wantPlay && !released) startInternal();
        }
    };

    public LiveAudioPlayer(Context ctx) {
        context = ctx.getApplicationContext();
    }

    public void play(int cid) {
        if (released || cid <= 0) return;
        cameraId = cid;
        wantPlay = true;
        handler.removeCallbacks(reconnect);
        releasePlayer();
        startInternal();
    }

    public void stop() {
        wantPlay = false;
        handler.removeCallbacks(reconnect);
        releasePlayer();
    }

    public void release() {
        released = true;
        stop();
    }

    private void releasePlayer() {
        if (player != null) {
            try {
                player.release();
            } catch (Exception ignored) {
            }
            player = null;
        }
    }

    private void startInternal() {
        if (!wantPlay || released || cameraId <= 0) return;
        releasePlayer();

        Map<String, String> headers = new LinkedHashMap<>();
        String cookie = ApiClient.get(context).cookie();
        if (cookie != null && !cookie.isEmpty()) headers.put("Cookie", cookie);
        String playToken = ApiClient.get(context).playToken();
        if (playToken != null && !playToken.isEmpty()) headers.put("X-Playback-Token", playToken);

        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setDefaultRequestProperties(headers)
                .setConnectTimeoutMs(8000)
                .setReadTimeoutMs(15000)
                .setAllowCrossProtocolRedirects(true);

        DefaultTrackSelector trackSelector = new DefaultTrackSelector(context);
        trackSelector.setParameters(trackSelector.buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true));

        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(700, 2500, 150, 300)
                .build();

        player = new ExoPlayer.Builder(context)
                .setTrackSelector(trackSelector)
                .setLoadControl(loadControl)
                .build();
        player.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(), true);
        player.setVolume(1f);
        player.setPlayWhenReady(true);

        final ExoPlayer p = player;
        final int cid = cameraId;
        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int state) {
                if (p != player || !wantPlay) return;
                if (state == Player.STATE_ENDED) scheduleReconnect();
            }

            @Override
            public void onPlayerError(@NonNull PlaybackException error) {
                if (p != player || !wantPlay) return;
                scheduleReconnect();
            }
        });

        String url = ApiClient.get(context).baseUrl()
                + "/api/cameras/" + cid + "/live/fmp4?t=" + System.currentTimeMillis();
        MediaSource source = new ProgressiveMediaSource.Factory(http, new DefaultExtractorsFactory())
                .createMediaSource(MediaItem.fromUri(Uri.parse(url)));
        player.setMediaSource(source);
        player.prepare();
    }

    private void scheduleReconnect() {
        if (!wantPlay || released) return;
        releasePlayer();
        handler.removeCallbacks(reconnect);
        handler.postDelayed(reconnect, 1500);
    }
}
