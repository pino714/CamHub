package com.camhub.app;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 回放列表适配器：按时间升序展示片段，当前播放项高亮。 */
public class RecordingAdapter extends RecyclerView.Adapter<RecordingAdapter.VH> {

    public interface OnItemClick {
        void onClick(int index);
    }

    public interface OnDownloadClick {
        void onDownload(int index);
    }

    private final List<Recording> items = new ArrayList<>();
    private final Map<String, String> downloadLabels = new HashMap<>();
    private final OnItemClick click;
    private final OnDownloadClick downloadClick;
    private int activeIndex = -1;

    public RecordingAdapter(OnItemClick click, OnDownloadClick downloadClick) {
        this.click = click;
        this.downloadClick = downloadClick;
    }

    public static class VH extends RecyclerView.ViewHolder {
        final TextView tvTime, tvDuration, tvSize, tvDownload;

        VH(View v) {
            super(v);
            tvTime = v.findViewById(R.id.tv_rec_time);
            tvDuration = v.findViewById(R.id.tv_rec_duration);
            tvSize = v.findViewById(R.id.tv_rec_size);
            tvDownload = v.findViewById(R.id.tv_rec_download);
        }
    }

    public void setItems(List<Recording> list) {
        items.clear();
        items.addAll(list);
        activeIndex = -1;
        downloadLabels.clear();
        notifyDataSetChanged();
    }

    /** 更新某段录像的下载按钮文字；label 为 null 时恢复为「下载」。 */
    public void setDownloadLabel(String file, String label) {
        if (file == null) return;
        if (label == null) downloadLabels.remove(file);
        else downloadLabels.put(file, label);
        for (int i = 0; i < items.size(); i++) {
            Recording r = items.get(i);
            if (file.equals(r.file)) {
                notifyItemChanged(i);
                break;
            }
        }
    }

    public void setActive(int index) {
        int old = activeIndex;
        activeIndex = index;
        if (old >= 0 && old < items.size()) notifyItemChanged(old);
        if (index >= 0 && index < items.size()) notifyItemChanged(index);
    }

    public int getActiveIndex() {
        return activeIndex;
    }

    public Recording getItem(int index) {
        return index >= 0 && index < items.size() ? items.get(index) : null;
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new VH(LayoutInflater.from(parent.getContext()).inflate(R.layout.item_recording, parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        Recording r = items.get(position);
        boolean active = position == activeIndex;
        h.tvTime.setText((active ? "▶ " : "") + r.prettyTime());
        h.tvTime.setTextColor(active ? 0xFFF5A623 : 0xFFE6EDF3);
        h.tvDuration.setText(r.encrypted ? "已加密 · 5 分钟" : "5 分钟");
        h.tvSize.setText(r.prettySize());

        final String dl = downloadLabels.get(r.file);
        if (dl == null) {
            h.tvDownload.setText("下载");
            h.tvDownload.setTextColor(0xFFF5A623);
            h.tvDownload.setEnabled(true);
            h.tvDownload.setAlpha(1f);
        } else if (dl.startsWith("✓")) {
            h.tvDownload.setText(dl);
            h.tvDownload.setTextColor(0xFF3FB950);
            h.tvDownload.setEnabled(false);
            h.tvDownload.setAlpha(1f);
        } else {
            h.tvDownload.setText(dl);
            h.tvDownload.setTextColor(0xFF8B98A8);
            h.tvDownload.setEnabled(false);
            h.tvDownload.setAlpha(0.85f);
        }
        h.tvDownload.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (downloadLabels.containsKey(r.file)) return;
                int p = h.getBindingAdapterPosition();
                if (p == RecyclerView.NO_POSITION) return;
                if (downloadClick != null) downloadClick.onDownload(p);
            }
        });

        h.itemView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int p = h.getBindingAdapterPosition();
                if (p == RecyclerView.NO_POSITION) return;
                if (click != null) click.onClick(p);
            }
        });
    }
}