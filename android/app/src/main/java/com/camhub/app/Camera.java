package com.camhub.app;

import android.graphics.Color;

import org.json.JSONObject;

/** 摄像头数据模型，对应 /api/cameras 返回的每一项。 */
public class Camera {
    public int id;
    public String name = "";
    public boolean enabled = true;
    public boolean live = false;
    public boolean recording = false;
    public boolean motion = false;
    public boolean privacyMasked = false;
    public String statusText = "离线";
    public int statusColor = Color.parseColor("#8B98A8");

    public static Camera from(JSONObject o) {
        Camera c = new Camera();
        c.id = o.optInt("id", 0);
        c.name = o.optString("name", "摄像头 " + c.id);
        c.enabled = true;
        // 兼容 enabled 为 bool 或 0/1 两种返回
        if (o.has("enabled")) {
            Object ev = o.opt("enabled");
            if (ev instanceof Boolean) c.enabled = (Boolean) ev;
            else if (ev instanceof Number) c.enabled = ((Number) ev).intValue() != 0;
        }
        c.live = o.optBoolean("live", false);
        c.privacyMasked = o.optBoolean("privacy_masked", false);
        JSONObject st = o.optJSONObject("status");
        if (st != null) {
            c.recording = st.optBoolean("recording", false);
            c.motion = st.optBoolean("motion", false);
        }
        if (!c.enabled) {
            c.statusText = "已停用";
            c.statusColor = Color.parseColor("#8B98A8");
        } else if (c.motion) {
            c.statusText = "移动侦测中";
            c.statusColor = Color.parseColor("#F5A623");
        } else if (c.recording) {
            c.statusText = "录制中";
            c.statusColor = Color.parseColor("#3FB950");
        } else if (c.live) {
            c.statusText = "在线";
            c.statusColor = Color.parseColor("#58A6FF");
        } else {
            c.statusText = "离线";
            c.statusColor = Color.parseColor("#F85149");
        }
        return c;
    }
}
