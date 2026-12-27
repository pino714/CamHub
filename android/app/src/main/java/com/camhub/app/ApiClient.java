package com.camhub.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * 与 CamHub 服务端通信的轻量客户端。
 * 仅使用 HttpURLConnection + org.json，不依赖第三方网络库。
 * 会话通过 Cookie: camhub_session=... 维持，保存在 SharedPreferences 中。
 */
public class ApiClient {

    private static final String PREFS = "camhub_prefs";
    private static final String K_BASE = "base_url";
    private static final String K_COOKIE = "cookie";
    private static final String K_USER = "username";
    private static final String K_NOTIFY_CURSOR = "notify_cursor";

    private static ApiClient sInstance;

    private final SharedPreferences prefs;
    private final Context appCtx;
    private String baseUrl = "";
    private String cookie = "";
    private String username = "admin";
    /** 回放密码解锁后拿到的短期令牌；内存保留一份，并用 Keystore 加密保存到本机供生物识别解锁复用。 */
    private String playToken = "";

    public static class ApiException extends IOException {
        public final int status;

        public ApiException(int status, String message) {
            super(message);
            this.status = status;
        }

        public boolean isUnauthorized() {
            return status == 401;
        }
    }

    private ApiClient(Context ctx) {
        appCtx = ctx.getApplicationContext();
        prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        baseUrl = prefs.getString(K_BASE, "");
        cookie = prefs.getString(K_COOKIE, "");
        username = prefs.getString(K_USER, "admin");
    }

    public static synchronized ApiClient get(Context ctx) {
        if (sInstance == null) sInstance = new ApiClient(ctx);
        return sInstance;
    }

    public String baseUrl() {
        return baseUrl;
    }

    public String cookie() {
        return cookie;
    }

    public String username() {
        return username;
    }

    public boolean hasSession() {
        return !TextUtils.isEmpty(baseUrl) && !TextUtils.isEmpty(cookie);
    }

    /** APP 通知队列游标：服务端 notifications.id，-1 表示尚未初始化。 */
    public long notifyCursor() {
        return prefs.getLong(K_NOTIFY_CURSOR, -1L);
    }

    public void setNotifyCursor(long id) {
        prefs.edit().putLong(K_NOTIFY_CURSOR, id).apply();
    }

    public void resetNotifyCursor() {
        prefs.edit().remove(K_NOTIFY_CURSOR).apply();
    }

    public String playToken() {
        return playToken;
    }

    public boolean hasPlaybackAccess() {
        return !TextUtils.isEmpty(playToken);
    }

    /** 用回放密码换取回放令牌；密码错误会抛 ApiException(401)。 */
    public void unlockPlayback(String password) throws IOException {
        if (TextUtils.isEmpty(baseUrl)) throw new ApiException(0, "尚未登录");
        JSONObject body = new JSONObject();
        try {
            body.put("password", password);
        } catch (JSONException ignored) {
        }
        JSONObject o = request("POST", "/api/playback/unlock", body);
        String tok = o.optString("token", "");
        if (TextUtils.isEmpty(tok)) throw new ApiException(0, "解锁失败：服务端未返回回放令牌");
        playToken = tok;
        SecureTokenStore.savePlayToken(appCtx, tok);
    }

    /** 从本机加密存储恢复回放令牌（App 冷启动后用生物识别解锁回放时调用）。 */
    public boolean restoreStoredPlayToken() {
        String tok = SecureTokenStore.loadPlayToken(appCtx);
        if (TextUtils.isEmpty(tok)) return false;
        playToken = tok;
        return true;
    }

    /** 清除内存与本机加密存储中的回放令牌（回放被服务端拒绝或退出登录时调用）。 */
    public void clearPlaybackAccess() {
        playToken = "";
        SecureTokenStore.clear(appCtx);
    }

    /** 本地立即清除回放令牌，并异步通知服务端作废该令牌。 */
    public void lockPlayback() {
        final String tok = playToken;
        playToken = "";
        if (TextUtils.isEmpty(tok) || TextUtils.isEmpty(baseUrl)) return;
        final String base = baseUrl;
        final String ck = cookie;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(base + "/api/playback/lock").openConnection();
                    conn.setRequestMethod("POST");
                    conn.setConnectTimeout(3000);
                    conn.setReadTimeout(3000);
                    if (!TextUtils.isEmpty(ck)) conn.setRequestProperty("Cookie", ck);
                    conn.setRequestProperty("X-Playback-Token", tok);
                    conn.setDoOutput(true);
                    conn.getOutputStream().close();
                    conn.getResponseCode();
                } catch (Exception ignored) {
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
        }, "camhub-play-lock");
        t.setDaemon(true);
        t.start();
    }

    public String savedBaseUrl() {
        return prefs.getString(K_BASE, "");
    }

    public String savedUsername() {
        return prefs.getString(K_USER, "admin");
    }

    public static String normalizeBase(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return "";
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://" + s;
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    public void saveLogin(String base, String user, String cookieValue, boolean remember) {
        baseUrl = base;
        username = user;
        cookie = cookieValue;
        SharedPreferences.Editor e = prefs.edit();
        e.putString(K_BASE, base);
        e.putString(K_USER, user);
        e.remove(K_NOTIFY_CURSOR);
        if (remember) e.putString(K_COOKIE, cookieValue);
        else e.remove(K_COOKIE);
        e.apply();
    }

    public void clearSession() {
        cookie = "";
        playToken = "";
        SecureTokenStore.clearAll(appCtx);
        prefs.edit().remove(K_COOKIE).remove(K_NOTIFY_CURSOR).apply();
    }

    public JSONObject login(String rawBase, String user, String pass) throws IOException {
        String base = normalizeBase(rawBase);
        if (base.isEmpty()) throw new ApiException(0, "请填写服务地址");
        JSONObject body = new JSONObject();
        try {
            body.put("username", user);
            body.put("password", pass);
        } catch (JSONException ignored) {
        }
        HttpURLConnection conn = open(base + "/api/auth/login", "POST", false);
        try {
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setDoOutput(true);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            String text = readText(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
            if (code == 200) {
                String ck = extractSessionCookie(conn);
                if (ck == null) throw new ApiException(0, "登录成功但未返回会话 Cookie");
                baseUrl = base;
                username = user;
                cookie = ck;
                return parseObject(text);
            }
            throw new ApiException(code, errorText(code, text));
        } finally {
            conn.disconnect();
        }
    }

    public JSONObject get(String path) throws IOException {
        return request("GET", path, null);
    }

    public JSONObject post(String path, JSONObject body) throws IOException {
        return request("POST", path, body);
    }

    public JSONObject put(String path, JSONObject body) throws IOException {
        return request("PUT", path, body);
    }

    public JSONObject delete(String path) throws IOException {
        return request("DELETE", path, null);
    }

    private JSONObject request(String method, String path, JSONObject body) throws IOException {
        if (TextUtils.isEmpty(baseUrl)) throw new ApiException(0, "尚未登录");
        HttpURLConnection conn = open(baseUrl + path, method, true);
        try {
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(15000);
            if (body != null) {
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setDoOutput(true);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
            int code = conn.getResponseCode();
            // 修改密码等服务端响应会轮换会话 Cookie，这里及时保存新 Cookie，避免下一次请求 401
            String newCookie = extractSessionCookie(conn);
            if (newCookie != null) {
                cookie = newCookie;
                if (prefs.contains(K_COOKIE)) prefs.edit().putString(K_COOKIE, newCookie).apply();
            }
            String text = readText(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
            if (code >= 200 && code < 300) return parseObject(text);
            throw new ApiException(code, errorText(code, text));
        } finally {
            conn.disconnect();
        }
    }

    /**
     * 打开录像文件下载连接（自动附带登录 Cookie 与回放令牌）。传完整 URL 或 /api/... 路径均可，调用方负责 disconnect。
     */
    public HttpURLConnection openFile(String urlOrPath) throws IOException {
        if (TextUtils.isEmpty(baseUrl)) throw new ApiException(0, "尚未登录");
        String full = (urlOrPath.startsWith("http://") || urlOrPath.startsWith("https://")) ? urlOrPath : (baseUrl + urlOrPath);
        return open(full, "GET", true);
    }

    /**
     * 获取摄像头最新一帧 JPEG。无画面（404）时返回 null。
     */
    public byte[] fetchFrame(int cameraId) throws IOException {
        return fetchFrame(cameraId, false);
    }

    /** lowQuality=true 时请求服务端缩小的流畅帧（q=low），适合多路小瓦片预览，省流量、省解码。 */
    public byte[] fetchFrame(int cameraId, boolean lowQuality) throws IOException {
        if (TextUtils.isEmpty(baseUrl)) throw new ApiException(0, "尚未登录");
        String url = baseUrl + "/api/cameras/" + cameraId + "/frame.jpg?t=" + System.currentTimeMillis()
                + (lowQuality ? "&q=low" : "");
        HttpURLConnection conn = open(url, "GET", true);
        try {
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(5000);
            int code = conn.getResponseCode();
            if (code == 200) {
                try (InputStream in = conn.getInputStream()) {
                    return readBytes(in);
                }
            }
            if (code == 404) return null;
            String text = readText(conn.getErrorStream());
            throw new ApiException(code, errorText(code, text));
        } finally {
            conn.disconnect();
        }
    }

    /** 云台方向控制：direction 取 up/down/left/right/up-left/.../zoom_in/zoom_out/stop。 */
    public JSONObject ptz(int cameraId, String direction) throws IOException {
        return ptz(cameraId, direction, 0.3, 0.5);
    }

    /** 带速度（0.05-1.0）和持续时间（0.1-3.0 秒）的云台控制。 */
    public JSONObject ptz(int cameraId, String direction, double speed, double duration) throws IOException {
        JSONObject body = new JSONObject();
        try {
            body.put("direction", direction);
            body.put("speed", speed);
            body.put("duration", duration);
        } catch (JSONException ignored) {
        }
        return request("POST", "/api/cameras/" + cameraId + "/ptz", body);
    }

    /** 镜头遮蔽：服务端通过 ONVIF 云台把镜头向下转到限位，解除时恢复原视角。 */
    public JSONObject privacyMask(int cameraId, boolean enabled) throws IOException {
        JSONObject body = new JSONObject();
        try {
            body.put("enabled", enabled);
        } catch (JSONException ignored) {
        }
        return request("POST", "/api/cameras/" + cameraId + "/privacy-mask", body);
    }

    public void logout() {
        try {
            request("POST", "/api/auth/logout", new JSONObject());
        } catch (Exception ignored) {
        }
        clearSession();
    }

    private HttpURLConnection open(String url, String method, boolean withCookie) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        conn.setInstanceFollowRedirects(false);
        conn.setUseCaches(false);
        conn.setRequestProperty("Accept", "application/json, image/jpeg, */*");
        if (withCookie && !TextUtils.isEmpty(cookie)) conn.setRequestProperty("Cookie", cookie);
        if (!TextUtils.isEmpty(playToken)) conn.setRequestProperty("X-Playback-Token", playToken);
        return conn;
    }

    private static String extractSessionCookie(HttpURLConnection conn) {
        Map<String, List<String>> headers = conn.getHeaderFields();
        if (headers == null) return null;
        for (Map.Entry<String, List<String>> en : headers.entrySet()) {
            if (en.getKey() == null || !en.getKey().equalsIgnoreCase("Set-Cookie")) continue;
            if (en.getValue() == null) continue;
            for (String v : en.getValue()) {
                if (v == null) continue;
                int semi = v.indexOf(';');
                String pair = semi >= 0 ? v.substring(0, semi) : v;
                pair = pair.trim();
                if (pair.startsWith("camhub_session=") && pair.length() > "camhub_session=".length()) {
                    return pair;
                }
            }
        }
        return null;
    }

    private static String errorText(int code, String body) {
        if (!TextUtils.isEmpty(body)) {
            try {
                JSONObject o = new JSONObject(body);
                String d = o.optString("detail", "");
                if (!TextUtils.isEmpty(d)) return d;
            } catch (JSONException ignored) {
            }
        }
        if (code == 401) return "未登录或登录已过期，请重新登录";
        if (code == 404) return "接口不存在（HTTP 404）";
        return "请求失败（HTTP " + code + "）";
    }

    private static JSONObject parseObject(String text) throws IOException {
        try {
            return new JSONObject(text == null ? "{}" : text);
        } catch (JSONException e) {
            throw new ApiException(0, "服务端返回数据格式异常");
        }
    }

    private static String readText(InputStream in) throws IOException {
        if (in == null) return "";
        byte[] b = readBytes(in);
        return new String(b, StandardCharsets.UTF_8);
    }

    private static byte[] readBytes(InputStream in) throws IOException {
        try (InputStream is = in; ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }
}
