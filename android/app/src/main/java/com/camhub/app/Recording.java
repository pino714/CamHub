package com.camhub.app;

import org.json.JSONObject;

/** 录像片段模型，对应 /api/recordings 返回的每一项。 */
public class Recording {
    public String file = "";
    public String date = "";
    public String time = "";
    public long size = 0;
    public boolean encrypted = false;
    public String url = "";

    public static Recording from(JSONObject o) {
        Recording r = new Recording();
        r.file = o.optString("file", "");
        r.date = o.optString("date", "");
        r.time = o.optString("time", "");
        r.size = o.optLong("size", 0);
        r.encrypted = o.optBoolean("encrypted", false);
        r.url = o.optString("url", "");
        if (r.url.isEmpty() && !r.file.isEmpty()) r.url = "/api/recordings/file/" + o.optInt("camera_id", 0) + "/" + r.file;
        return r;
    }

    /** HHmmss → HH:mm:ss */
    public String prettyTime() {
        if (time != null && time.length() == 6) {
            return time.substring(0, 2) + ":" + time.substring(2, 4) + ":" + time.substring(4, 6);
        }
        return time;
    }

    public String prettySize() {
        double mb = size / 1024.0 / 1024.0;
        if (mb >= 1024) return String.format("%.2f GB", mb / 1024.0);
        return String.format("%.1f MB", mb);
    }
}