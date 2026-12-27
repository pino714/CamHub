package com.camhub.app;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 实时预览墙：支持「九宫格」与「列表」两种布局，瓦片高度按每路摄像头实际画面比例自适应。
 * 九宫格列数规则：n<=4 → 2 列，5-9 → 3 列，10-16 → 4 列，之后按 sqrt(n) 向上取整。
 */
public class LiveFragment extends Fragment {

    private RecyclerView recycler;
    private TextView tvHint, tvEmpty;
    private Button btnRefresh;
    private ImageButton btnMode;
    private TextView btnQuality;
    private int qualityMode = 0; // 0=自动，1=高清，2=流畅
    private LiveAdapter adapter;
    private SharedPreferences prefs;
    private boolean listMode = false;
    private String lastLayoutSpec = "";

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    private boolean loading = false;
    private boolean destroyed = false;
    private int lastCols = -1;
    private Context appContext;

    private final Runnable statusTick = new Runnable() {
        @Override
        public void run() {
            fetchCameras(false);
            handler.postDelayed(this, 5000);
        }
    };

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_live, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        recycler = view.findViewById(R.id.recycler);
        appContext = requireContext().getApplicationContext();
        tvHint = view.findViewById(R.id.tv_hint);
        tvEmpty = view.findViewById(R.id.tv_empty);
        btnRefresh = view.findViewById(R.id.btn_refresh);
        btnMode = view.findViewById(R.id.btn_mode);
        btnQuality = view.findViewById(R.id.btn_quality);
        prefs = requireContext().getApplicationContext().getSharedPreferences("camhub_prefs", Context.MODE_PRIVATE);
        listMode = prefs.getBoolean("live_list_mode", false);
        qualityMode = prefs.getInt("live_quality_mode", 0);
        if (qualityMode < 0 || qualityMode > 2) qualityMode = 0;
        updateModeButton();
        updateQualityButton();
        if (btnQuality != null) {
            btnQuality.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    qualityMode = (qualityMode + 1) % 3;
                    if (prefs != null) prefs.edit().putInt("live_quality_mode", qualityMode).apply();
                    updateQualityButton();
                    lastLayoutSpec = "";
                    applyLayout();
                }
            });
        }
        btnMode.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setListMode(!listMode);
            }
        });

        adapter = new LiveAdapter(new LiveAdapter.OnCameraClick() {
            @Override
            public void onClick(Camera cam) {
                Intent i = new Intent(requireContext(), CameraLiveActivity.class);
                i.putExtra(CameraLiveActivity.EXTRA_CAMERA_ID, cam.id);
                i.putExtra(CameraLiveActivity.EXTRA_CAMERA_NAME, cam.name);
                i.putExtra(CameraLiveActivity.EXTRA_PRIVACY_MASKED, cam.privacyMasked);
                startActivity(i);
            }
        });
        recycler.setLayoutManager(new GridLayoutManager(requireContext(), 2));
        recycler.setItemAnimator(null);
        recycler.setAdapter(adapter);

        btnRefresh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                fetchCameras(true);
            }
        });

        recycler.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int left, int top, int right, int bottom, int oldLeft, int oldTop, int oldRight, int oldBottom) {
                if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                    applyLayout();
                }
            }
        });
        recycler.post(new Runnable() {
            @Override
            public void run() {
                applyLayout();
            }
        });
        fetchCameras(true);
    }

    @Override
    public void onResume() {
        super.onResume();
        if (adapter != null) adapter.notifyDataSetChanged();
        handler.removeCallbacks(statusTick);
        handler.postDelayed(statusTick, 5000);
        fetchCameras(false);
    }

    @Override
    public void onPause() {
        super.onPause();
        handler.removeCallbacks(statusTick);
        // 页面离开时暂停所有瓦片的轮询（例如进入全屏或切到其他 App）
        if (recycler != null) {
            for (int i = 0; i < recycler.getChildCount(); i++) {
                View child = recycler.getChildAt(i);
                if (child == null) continue;
                LiveTileView tile = child.findViewById(R.id.tile);
                if (tile != null) tile.pausePolling();
            }
        }
    }

    @Override
    public void onDestroyView() {
        destroyed = true;
        handler.removeCallbacksAndMessages(null);
        io.shutdownNow();
        super.onDestroyView();
        recycler = null;
        adapter = null;
    }

    private void setListMode(boolean list) {
        if (listMode == list) return;
        listMode = list;
        if (prefs != null) prefs.edit().putBoolean("live_list_mode", listMode).apply();
        updateModeButton();
        lastLayoutSpec = "";
        applyLayout();
    }

    /** 单个图标按钮：九宫格显示四宫格图标，列表显示三横线图标，点一下在两者间切换。 */
    private void updateModeButton() {
        if (btnMode == null) return;
        btnMode.setImageResource(listMode ? R.drawable.ic_view_list : R.drawable.ic_view_grid);
        btnMode.setContentDescription(listMode ? "当前列表模式，点击切换为九宫格" : "当前九宫格模式，点击切换为列表");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            btnMode.setTooltipText(listMode ? "切换为九宫格" : "切换为列表");
        }
    }

    private void updateQualityButton() {
        if (btnQuality == null) return;
        String label = qualityMode == 1 ? "高清" : (qualityMode == 2 ? "流畅" : "自动");
        btnQuality.setText(label);
        btnQuality.setContentDescription("预览清晰度：" + label + "，点击切换");
    }

    private boolean effectiveLowQuality(int n) {
        if (qualityMode == 2) return true;
        if (qualityMode == 1) return false;
        // 自动：多路小瓦片或列表模式用流畅帧，少于 5 路用高清帧
        return n > 4 || listMode;
    }

    private int effectivePollMs(boolean low) {
        return low ? 550 : 250;
    }

    private String qualityLabel(int n) {
        if (qualityMode == 1) return "高清";
        if (qualityMode == 2) return "流畅";
        return effectiveLowQuality(n) ? "自动·流畅" : "自动·高清";
    }

    private void fetchCameras(final boolean showLoading) {
        if (loading || destroyed) return;
        loading = true;
        if (showLoading && tvHint != null) tvHint.setText("正在加载摄像头…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                List<Camera> cams = null;
                String err = null;
                boolean unauth = false;
                try {
                    JSONObject o = ApiClient.get(appContext).get("/api/cameras");
                    JSONArray arr = o.optJSONArray("cameras");
                    cams = new ArrayList<>();
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            cams.add(Camera.from(arr.getJSONObject(i)));
                        }
                    }
                } catch (ApiClient.ApiException e) {
                    unauth = e.isUnauthorized();
                    err = e.getMessage();
                } catch (Exception e) {
                    err = "连接失败：" + e.getMessage();
                }
                final List<Camera> fc = cams;
                final String ferr = err;
                final boolean fua = unauth;
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed || !isAdded() || adapter == null) return;
                        loading = false;
                        if (fua) {
                            if (getActivity() instanceof MainActivity) {
                                ((MainActivity) getActivity()).handleUnauthorized();
                            }
                            return;
                        }
                        if (fc == null) {
                            if (adapter.getItemCount() == 0) {
                                tvEmpty.setVisibility(View.VISIBLE);
                                tvHint.setText("加载失败：" + ferr);
                            } else {
                                tvHint.setText("刷新失败：" + ferr + "，稍后自动重试");
                            }
                            return;
                        }
                        applyCameras(fc);
                    }
                });
            }
        });
    }

    private void applyCameras(List<Camera> cams) {
        if (adapter == null) return;
        List<Camera> old = adapter.getItems();
        boolean same = old.size() == cams.size();
        if (same) {
            for (int i = 0; i < old.size(); i++) {
                if (old.get(i).id != cams.get(i).id) {
                    same = false;
                    break;
                }
            }
        }
        if (same) {
            adapter.updateStatuses(cams);
        } else {
            adapter.setItems(cams);
            lastCols = -1;
            lastLayoutSpec = "";
            recycler.post(new Runnable() {
                @Override
                public void run() {
                    applyLayout();
                }
            });
        }
        tvEmpty.setVisibility(cams.isEmpty() ? View.VISIBLE : View.GONE);
        if (cams.isEmpty()) tvEmpty.setText("当前账户暂无可查看的摄像头\n可联系管理员分配摄像头权限，或点击右上角刷新");
        long enabled = 0;
        for (Camera c : cams) if (c.enabled) enabled++;
        tvHint.setText("共 " + cams.size() + " 路（启用 " + enabled + "）· " + qualityLabel(cams.size())
                + " · 点画面进入实况 · " + timeFmt.format(new Date()));
    }

    /** 计算列数并把可用宽度/列数/模式交给适配器，瓦片高度由实际画面比例决定。 */
    private void applyLayout() {
        if (recycler == null || adapter == null) return;
        int w = recycler.getWidth() - recycler.getPaddingLeft() - recycler.getPaddingRight();
        int h = recycler.getHeight();
        int n = adapter.getItemCount();
        if (w <= 0 || h <= 0 || n <= 0) return;

        float d = getResources().getDisplayMetrics().density;
        int cols;
        if (listMode) {
            cols = 1;
        } else {
            cols = (int) Math.ceil(Math.sqrt((double) n));
            if (cols < 2) cols = 2;
            int minTileW = (int) (92 * d);
            while (cols > 2 && w / cols < minTileW) cols--;
        }

        boolean low = effectiveLowQuality(n);
        int pollMs = effectivePollMs(low);
        String spec = cols + "|" + listMode + "|" + w + "|" + low + "|" + pollMs;
        if (!spec.equals(lastLayoutSpec)) {
            lastLayoutSpec = spec;
            RecyclerView.LayoutManager lm = recycler.getLayoutManager();
            if (lm instanceof GridLayoutManager) {
                ((GridLayoutManager) lm).setSpanCount(cols);
            }
            adapter.setLayoutSpec(w, cols, listMode, low, pollMs);
        }
    }
}
