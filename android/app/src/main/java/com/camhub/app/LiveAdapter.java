package com.camhub.app;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.card.MaterialCardView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 预览墙适配器：支持九宫格与列表两种视图，并按每路摄像头实际画面比例设置瓦片高度。 */
public class LiveAdapter extends RecyclerView.Adapter<LiveAdapter.VH> {

    public interface OnCameraClick {
        void onClick(Camera cam);
    }

    private final List<Camera> items = new ArrayList<>();
    private final OnCameraClick click;
    /** 摄像头 ID -> 实际画面宽高比（宽 / 高），首帧解码后更新。 */
    private final Map<Integer, Float> ratios = new HashMap<>();
    private int contentWidthPx = 0;
    private int spanCount = 2;
    private boolean listMode = false;
    private boolean lowQuality = false;
    private int pollMs = 250;

    public LiveAdapter(OnCameraClick click) {
        this.click = click;
        setHasStableIds(true);
    }

    public static class VH extends RecyclerView.ViewHolder {
        public final LiveTileView tile;

        public VH(View v) {
            super(v);
            tile = v.findViewById(R.id.tile);
        }
    }

    @Override
    public long getItemId(int position) {
        return items.get(position).id;
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    public List<Camera> getItems() {
        return new ArrayList<>(items);
    }

    public void setItems(List<Camera> cams) {
        items.clear();
        items.addAll(cams);
        notifyDataSetChanged();
    }

    /** 设置当前布局：可用宽度、列数、是否列表模式，以及该布局下的清晰度与轮询间隔。 */
    public void setLayoutSpec(int contentWidthPx, int spanCount, boolean listMode, boolean lowQuality, int pollMs) {
        int cols = Math.max(1, spanCount);
        if (contentWidthPx == this.contentWidthPx && cols == this.spanCount && listMode == this.listMode
                && lowQuality == this.lowQuality && pollMs == this.pollMs) return;
        this.contentWidthPx = Math.max(0, contentWidthPx);
        this.spanCount = cols;
        this.listMode = listMode;
        this.lowQuality = lowQuality;
        this.pollMs = pollMs;
        if (this.contentWidthPx > 0) notifyItemRangeChanged(0, getItemCount());
    }

    /** 只更新已有摄像头的状态文本，不重建列表。 */
    public void updateStatuses(List<Camera> cams) {
        Map<Integer, Camera> map = new HashMap<>();
        for (Camera c : cams) map.put(c.id, c);
        for (int i = 0; i < items.size(); i++) {
            Camera now = map.get(items.get(i).id);
            if (now != null) {
                items.set(i, now);
                notifyItemChanged(i);
            }
        }
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_camera, parent, false);
        return new VH(v);
    }

    @Override
    public void onBindViewHolder(@NonNull VH holder, final int position) {
        final Camera cam = items.get(position);
        final MaterialCardView card = (MaterialCardView) holder.itemView;
        final float density = card.getResources().getDisplayMetrics().density;
        holder.tile.setOnFrameSizeListener(new LiveTileView.OnFrameSizeListener() {
            @Override
            public void onFrameSize(int width, int height) {
                if (width <= 0 || height <= 0) return;
                float ratio = width / (float) height;
                Float old = ratios.get(cam.id);
                if (old == null || Math.abs(old - ratio) > 0.001f) {
                    ratios.put(cam.id, ratio);
                    applyTileSize(holder, cam.id, density);
                }
            }
        });
        applyTileSize(holder, cam.id, density);
        holder.tile.setIntervalMs(pollMs);
        holder.tile.setStreamQuality(lowQuality);
        holder.tile.bind(cam);
        card.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (holder.tile.isMasked()) return; // 遮罩状态下不进入全屏
                if (click != null) click.onClick(cam);
            }
        });
    }

    /** 卡片高度 = 卡片宽度 ÷ 画面宽高比，保证瓦片比例与画面一致、不出现多余黑边。 */
    private void applyTileSize(VH holder, int cameraId, float density) {
        if (contentWidthPx <= 0) return;
        int cols = listMode ? 1 : Math.max(1, spanCount);
        int colW = contentWidthPx / cols;
        int margin = Math.round(4 * density); // item_camera 左右各 4dp 外边距
        int tileW = Math.max(1, colW - margin * 2);
        Float saved = ratios.get(cameraId);
        float ratio = (saved != null && saved > 0) ? saved : (16f / 9f);
        int h = Math.max(1, Math.round(tileW / ratio));
        ViewGroup.LayoutParams lp = holder.itemView.getLayoutParams();
        if (lp != null && (lp.width != ViewGroup.LayoutParams.MATCH_PARENT || lp.height != h)) {
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
            lp.height = h;
            holder.itemView.setLayoutParams(lp);
        }
    }

    @Override
    public void onViewRecycled(@NonNull VH holder) {
        super.onViewRecycled(holder);
        holder.tile.stop();
    }
}