package com.camhub.app;

import android.app.AlertDialog;
import android.app.TimePickerDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.method.PasswordTransformationMethod;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * App 内系统设置：
 * APP 通知、存储与录像、安全与密码、登录会话、账户管理、操作审计。
 * 与网页设置页使用同一组服务端接口，修改后即时生效。
 */
public class SettingsActivity extends AppCompatActivity {

    private static final int C_BG = 0xFF11151C;
    private static final int C_PANEL = 0xFF1A2029;
    private static final int C_PANEL2 = 0xFF222A36;
    private static final int C_BORDER = 0xFF2E3947;
    private static final int C_TEXT = 0xFFE6EDF3;
    private static final int C_MUTED = 0xFF8B98A8;
    private static final int C_ACCENT = 0xFFF5A623;
    private static final int C_ACCENT_DARK = 0xFF1A1A1A;
    private static final int C_RED = 0xFFF85149;
    private static final int C_GREEN = 0xFF3FB950;
    private static final String ERR_UNAUTHORIZED = "__unauthorized__";

    private static final String[][] CATS = {
            {"notify", "APP 通知"},
            {"storage", "存储与录像"},
            {"security", "安全与密码"},
            {"sessions", "登录会话"},
            {"users", "账户管理"},
            {"audit", "操作审计"},
    };
    private static final String[] NOTIFY_TYPE_KEYS = {"motion", "camera_offline", "camera_online", "disk_low"};
    private static final String[] NOTIFY_TYPE_LABELS = {"移动侦测", "摄像头离线", "摄像头恢复在线", "存储空间不足"};
    private static final String[] SENS_KEYS = {"low", "medium", "high"};
    private static final String[] SENS_LABELS = {
            "低（仅明显移动提醒，60 秒内合并）",
            "标准（常规移动提醒，30 秒内合并）",
            "高（轻微移动也提醒，10 秒内合并）",
    };

    private ApiClient api;
    private FrameLayout panel;
    private final Map<String, TextView> tabViews = new LinkedHashMap<>();
    private String currentCat = "notify";

    private interface ApiCb {
        void done(JSONObject obj, String err);
    }

    private interface StrCb {
        void on(String value);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        api = ApiClient.get(this);
        if (!api.hasSession()) {
            finish();
            return;
        }
        buildRoot();
        switchCat("notify");
    }

    // ---------------- 基础界面构件 ----------------

    private void buildRoot() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(C_PANEL);
        header.setPadding(dp(6), dp(6), dp(12), dp(6));
        TextView back = text("‹", 32, C_TEXT, false);
        back.setGravity(Gravity.CENTER);
        back.setPadding(dp(12), 0, dp(14), dp(4));
        back.setOnClickListener(v -> finish());
        header.addView(back, new LinearLayout.LayoutParams(WRAP, WRAP));
        TextView title = text("系统设置", 18, C_TEXT, true);
        header.addView(title);
        root.addView(header, new LinearLayout.LayoutParams(MATCH, dp(54)));

        HorizontalScrollView tabScroll = new HorizontalScrollView(this);
        tabScroll.setHorizontalScrollBarEnabled(false);
        tabScroll.setBackgroundColor(C_PANEL);
        LinearLayout tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setPadding(dp(8), 0, dp(8), dp(8));
        for (String[] c : CATS) {
            final String key = c[0];
            TextView tv = text(c[1], 13, C_TEXT, false);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(13), dp(8), dp(13), dp(8));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP, WRAP);
            lp.setMargins(0, 0, dp(6), 0);
            tv.setOnClickListener(v -> switchCat(key));
            tabBar.addView(tv, lp);
            tabViews.put(key, tv);
        }
        tabScroll.addView(tabBar);
        root.addView(tabScroll, new LinearLayout.LayoutParams(MATCH, WRAP));

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        panel = new FrameLayout(this);
        panel.setPadding(dp(12), dp(4), dp(12), dp(20));
        sv.addView(panel, new ViewGroup.LayoutParams(MATCH, WRAP));
        root.addView(sv, new LinearLayout.LayoutParams(MATCH, 0, 1f));
        setContentView(root);
    }

    private void switchCat(String key) {
        currentCat = key;
        for (Map.Entry<String, TextView> en : tabViews.entrySet()) {
            boolean on = en.getKey().equals(key);
            TextView tv = en.getValue();
            tv.setBackground(roundBg(on ? C_ACCENT : C_PANEL2, dp(18), on ? C_ACCENT : C_BORDER, 1));
            tv.setTextColor(on ? C_ACCENT_DARK : C_MUTED);
            tv.setTypeface(null, on ? Typeface.BOLD : Typeface.NORMAL);
        }
        panel.removeAllViews();
        switch (key) {
            case "storage": showStorage(); break;
            case "security": showSecurity(); break;
            case "sessions": showSessions(); break;
            case "users": loadUsersPanel(); break;
            case "audit": showAudit(); break;
            default: showNotify(); break;
        }
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable roundBg(int fill, int radius, int stroke, int strokeWidth) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radius);
        if (strokeWidth > 0) d.setStroke(strokeWidth, stroke);
        return d;
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(null, Typeface.BOLD);
        return tv;
    }

    private TextView button(String label, boolean primary) {
        TextView bt = text(label, 14, primary ? C_ACCENT_DARK : C_TEXT, true);
        bt.setGravity(Gravity.CENTER);
        bt.setPadding(dp(14), dp(10), dp(14), dp(10));
        bt.setBackground(roundBg(primary ? C_ACCENT : C_PANEL2, dp(10),
                primary ? C_ACCENT : C_BORDER, 1));
        bt.setClickable(true);
        return bt;
    }

    private EditText input(String hint, int inputType) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(C_MUTED);
        et.setTextColor(C_TEXT);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        et.setBackground(roundBg(C_PANEL2, dp(9), C_BORDER, 1));
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        et.setSingleLine(true);
        et.setInputType(inputType);
        if ((inputType & InputType.TYPE_TEXT_VARIATION_PASSWORD) != 0) {
            // 注意：必须在 setSingleLine/setInputType 之后再设置掩码
            et.setTransformationMethod(PasswordTransformationMethod.getInstance());
        }
        return et;
    }

    private EditText passwordInput(String hint) {
        return input(hint, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
    }

    private SwitchCompat switchRow(String label, boolean checked) {
        SwitchCompat sw = new SwitchCompat(this);
        sw.setText(label);
        sw.setTextColor(C_TEXT);
        sw.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        sw.setChecked(checked);
        sw.setPadding(0, dp(4), 0, dp(4));
        return sw;
    }

    private CheckBox checkBox(String label, boolean checked) {
        CheckBox cb = new CheckBox(this);
        cb.setText(label);
        cb.setTextColor(C_TEXT);
        cb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        cb.setChecked(checked);
        return cb;
    }

    private LinearLayout newPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        panel.addView(page, new FrameLayout.LayoutParams(MATCH, WRAP));
        return page;
    }

    private LinearLayout addCard(LinearLayout page, String title, String desc) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundBg(C_PANEL, dp(14), C_BORDER, 1));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.setMargins(0, dp(6), 0, dp(8));
        page.addView(card, lp);
        if (!TextUtils.isEmpty(title)) {
            card.addView(text(title, 16, C_TEXT, true));
        }
        if (!TextUtils.isEmpty(desc)) {
            TextView d = text(desc, 12, C_MUTED, false);
            d.setLineSpacing(dp(2), 1f);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(MATCH, WRAP);
            dlp.setMargins(0, dp(5), 0, dp(6));
            card.addView(d, dlp);
        }
        return card;
    }

    private void addLabel(LinearLayout parent, String label) {
        TextView t = text(label, 12, C_MUTED, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.setMargins(0, dp(12), 0, dp(5));
        parent.addView(t, lp);
    }

    private void addViewMargin(LinearLayout parent, View v, int top, int bottom) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.setMargins(0, dp(top), 0, dp(bottom));
        parent.addView(v, lp);
    }

    private void addWeightedRow(LinearLayout parent, View left, View right, int top) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        row.addView(left, llp);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        rlp.setMargins(dp(8), 0, 0, 0);
        row.addView(right, rlp);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        rowLp.setMargins(0, dp(top), 0, 0);
        parent.addView(row, rowLp);
    }

    private void toast(String msg) {
        Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_LONG).show();
    }

    private void callApi(String method, String path, JSONObject body, ApiCb cb) {
        new Thread(() -> {
            JSONObject out = null;
            String err = null;
            try {
                if ("POST".equals(method)) out = api.post(path, body == null ? new JSONObject() : body);
                else if ("PUT".equals(method)) out = api.put(path, body == null ? new JSONObject() : body);
                else if ("DELETE".equals(method)) out = api.delete(path);
                else out = api.get(path);
            } catch (ApiClient.ApiException e) {
                err = e.isUnauthorized() ? ERR_UNAUTHORIZED : (e.getMessage() == null ? "请求失败" : e.getMessage());
            } catch (Exception e) {
                err = e.getMessage() == null ? "请求失败" : e.getMessage();
            }
            final JSONObject fo = out;
            final String fe = err;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (ERR_UNAUTHORIZED.equals(fe)) {
                    toast("登录已过期，请重新登录");
                    finish();
                    return;
                }
                cb.done(fo, fe);
            });
        }, "camhub-settings").start();
    }

    private String fmtTime(long epoch) {
        if (epoch <= 0) return "-";
        Date d = epoch > 100000000000L ? new Date(epoch) : new Date(epoch * 1000L);
        return new SimpleDateFormat("MM/dd HH:mm", Locale.CHINA).format(d);
    }

    private String fmtClock(long epoch) {
        if (epoch <= 0) return "-";
        Date d = epoch > 100000000000L ? new Date(epoch) : new Date(epoch * 1000L);
        return new SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(d);
    }

    private void pickTime(String cur, StrCb cb) {
        int hh = 23, mm = 0;
        try {
            String[] p = cur.split(":");
            hh = Integer.parseInt(p[0]);
            mm = Integer.parseInt(p[1]);
        } catch (Exception ignored) {
        }
        new TimePickerDialog(this, (view, h, m) -> cb.on(String.format(Locale.US, "%02d:%02d", h, m)),
                hh, mm, true).show();
    }

    // ---------------- APP 通知 ----------------

    private void showNotify() {
        LinearLayout page = newPage();
        LinearLayout card = addCard(page, "APP 通知",
                "通过安卓通知栏接收移动侦测、摄像头离线/恢复和存储告警；配置保存在服务端，修改后即时生效。");
        TextView status = text("正在读取设置…", 12, C_MUTED, false);
        addViewMargin(card, status, 2, 6);

        SwitchCompat swEnabled = switchRow("启用 APP 通知", true);
        addViewMargin(card, swEnabled, 4, 2);

        addLabel(card, "通知类型");
        final CheckBox[] typeChecks = new CheckBox[NOTIFY_TYPE_KEYS.length];
        for (int i = 0; i < NOTIFY_TYPE_KEYS.length; i++) {
            typeChecks[i] = checkBox(NOTIFY_TYPE_LABELS[i], true);
            card.addView(typeChecks[i]);
        }

        addLabel(card, "敏感度");
        Spinner spSens = new Spinner(this);
        ArrayAdapter<String> sensAdapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, SENS_LABELS) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getView(position, convertView, parent);
                tv.setTextColor(C_TEXT);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                tv.setPadding(dp(10), dp(10), dp(10), dp(10));
                return tv;
            }

            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getDropDownView(position, convertView, parent);
                tv.setTextColor(C_TEXT);
                tv.setBackgroundColor(C_PANEL2);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                tv.setPadding(dp(12), dp(10), dp(12), dp(10));
                return tv;
            }
        };
        sensAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spSens.setAdapter(sensAdapter);
        spSens.setBackground(roundBg(C_PANEL2, dp(9), C_BORDER, 1));
        addViewMargin(card, spSens, 0, 2);

        addLabel(card, "免打扰");
        SwitchCompat swQuiet = switchRow("开启时段免打扰", false);
        card.addView(swQuiet);
        final String[] quietStart = {"23:00"};
        final String[] quietEnd = {"07:00"};
        TextView btnStart = button("开始 23:00", false);
        TextView btnEnd = button("结束 07:00", false);
        addWeightedRow(card, btnStart, btnEnd, 6);
        btnStart.setOnClickListener(v -> pickTime(quietStart[0], t -> {
            quietStart[0] = t;
            btnStart.setText("开始 " + t);
        }));
        btnEnd.setOnClickListener(v -> pickTime(quietEnd[0], t -> {
            quietEnd[0] = t;
            btnEnd.setText("结束 " + t);
        }));
        TextView note = text("免打扰按北京时间计算，仅抑制移动侦测与离线/存储告警；测试通知不受免打扰影响。",
                11, C_MUTED, false);
        addViewMargin(card, note, 8, 2);

        TextView btnSave = button("保存通知设置", true);
        TextView btnTest = button("发送测试通知", false);
        addWeightedRow(card, btnSave, btnTest, 12);

        btnSave.setOnClickListener(v -> {
            JSONObject body = new JSONObject();
            try {
                body.put("app_notify_enabled", swEnabled.isChecked());
                JSONArray arr = new JSONArray();
                for (int i = 0; i < NOTIFY_TYPE_KEYS.length; i++) {
                    if (typeChecks[i].isChecked()) arr.put(NOTIFY_TYPE_KEYS[i]);
                }
                body.put("notify_types", arr);
                int pos = spSens.getSelectedItemPosition();
                body.put("notify_sensitivity", SENS_KEYS[Math.max(0, Math.min(pos, 2))]);
                body.put("quiet_enabled", swQuiet.isChecked());
                body.put("quiet_start", quietStart[0]);
                body.put("quiet_end", quietEnd[0]);
            } catch (Exception e) {
                toast("参数错误：" + e.getMessage());
                return;
            }
            btnSave.setEnabled(false);
            callApi("PUT", "/api/settings", body, (o, err) -> {
                btnSave.setEnabled(true);
                if (err != null) {
                    toast(err);
                    return;
                }
                fillNotifyStatus(o, status);
                toast("通知设置已保存");
            });
        });

        btnTest.setOnClickListener(v -> callApi("POST", "/api/notify/test", new JSONObject(), (o, err) -> {
            if (err != null) {
                toast(err);
                return;
            }
            if (!AppNotifyService.isEnabled(SettingsActivity.this)) {
                toast("测试通知已创建，但本机 APP 通知已关闭；请先在主界面菜单开启「APP 通知」");
            } else {
                toast("测试通知已创建，请查看手机通知栏");
            }
        }));

        callApi("GET", "/api/settings", null, (o, err) -> {
            if (!"notify".equals(currentCat)) return;
            if (err != null) {
                status.setText(err);
                return;
            }
            swEnabled.setChecked(o.optBoolean("app_notify_enabled", true));
            List<String> types = new ArrayList<>();
            JSONArray arr = o.optJSONArray("notify_types");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) types.add(arr.optString(i, ""));
            } else {
                types.addAll(java.util.Arrays.asList(NOTIFY_TYPE_KEYS));
            }
            for (int i = 0; i < NOTIFY_TYPE_KEYS.length; i++) {
                typeChecks[i].setChecked(types.contains(NOTIFY_TYPE_KEYS[i]));
            }
            String sens = o.optString("notify_sensitivity", "medium");
            int idx = 1;
            for (int i = 0; i < SENS_KEYS.length; i++) {
                if (SENS_KEYS[i].equals(sens)) idx = i;
            }
            spSens.setSelection(idx);
            swQuiet.setChecked(o.optBoolean("quiet_enabled", false));
            quietStart[0] = o.optString("quiet_start", "23:00");
            quietEnd[0] = o.optString("quiet_end", "07:00");
            btnStart.setText("开始 " + quietStart[0]);
            btnEnd.setText("结束 " + quietEnd[0]);
            fillNotifyStatus(o, status);
        });
    }

    private void fillNotifyStatus(JSONObject o, TextView status) {
        boolean appOnline = o.optBoolean("app_online", false);
        long last = o.optLong("app_last_seen", 0);
        boolean local = AppNotifyService.isEnabled(this);
        StringBuilder sb = new StringBuilder();
        sb.append("本机后台轮询：").append(local ? "已开启（约每 10 秒）" : "已关闭");
        sb.append(" ｜ 服务端 APP 状态：").append(appOnline ? "在线" : "未连接");
        if (last > 0) sb.append("（最近 ").append(fmtClock(last)).append("）");
        status.setText(sb.toString());
    }

    // ---------------- 存储与录像 ----------------

    private Spinner styledSpinner(String[] items) {
        Spinner sp = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, items) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getView(position, convertView, parent);
                tv.setTextColor(C_TEXT);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                tv.setPadding(dp(10), dp(10), dp(10), dp(10));
                return tv;
            }

            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getDropDownView(position, convertView, parent);
                tv.setTextColor(C_TEXT);
                tv.setBackgroundColor(C_PANEL2);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                tv.setPadding(dp(12), dp(10), dp(12), dp(10));
                return tv;
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sp.setAdapter(adapter);
        sp.setBackground(roundBg(C_PANEL2, dp(9), C_BORDER, 1));
        return sp;
    }

    private void addDurationRow(LinearLayout parent, EditText value, Spinner unit) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        row.addView(value, vlp);
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(dp(112), WRAP);
        ulp.setMargins(dp(8), 0, 0, 0);
        row.addView(unit, ulp);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        rlp.setMargins(0, dp(0), 0, dp(4));
        parent.addView(row, rlp);
    }

    private void fillDurationInput(EditText et, Spinner unit, int seconds) {
        int sec = Math.max(0, seconds);
        if (sec >= 60 && sec % 60 == 0) {
            et.setText(String.valueOf(sec / 60));
            unit.setSelection(1);
        } else {
            et.setText(String.valueOf(sec));
            unit.setSelection(0);
        }
    }

    private int readDurationSeconds(EditText et, Spinner unit) {
        String raw = et.getText().toString().trim();
        if (raw.isEmpty()) return -1;
        try {
            double v = Double.parseDouble(raw);
            if (v < 0 || Double.isNaN(v) || Double.isInfinite(v)) return -1;
            int mult = unit.getSelectedItemPosition() == 1 ? 60 : 1;
            return (int) Math.round(v * mult);
        } catch (Exception e) {
            return -1;
        }
    }

    private void showStorage() {
        LinearLayout page = newPage();

        LinearLayout policyCard = addCard(page, "录像保存策略",
                "选择全天连续录像，或只保留移动侦测事件前后的画面。保存后服务端录像进程会自动重启并应用新策略。");
        addLabel(policyCard, "保存方式");
        final String[] modeLabels = {"保存完整录像", "仅保存产生移动侦测的视频"};
        final Spinner spMode = styledSpinner(modeLabels);
        addViewMargin(policyCard, spMode, 0, 2);

        final LinearLayout fullBox = new LinearLayout(this);
        fullBox.setOrientation(LinearLayout.VERTICAL);
        addLabel(fullBox, "单段视频长度（分钟，1–30）");
        final EditText etSegMin = input("例如 5", InputType.TYPE_CLASS_NUMBER);
        addViewMargin(fullBox, etSegMin, 0, 2);
        TextView segHint = text("按整分钟自动分段，每段 1–30 分钟。", 11, C_MUTED, false);
        addViewMargin(fullBox, segHint, 0, 4);
        addViewMargin(policyCard, fullBox, 0, 0);

        final LinearLayout motionBox = new LinearLayout(this);
        motionBox.setOrientation(LinearLayout.VERTICAL);
        final String[] unitLabels = {"秒", "分钟"};
        addLabel(motionBox, "移动侦测画面前保留");
        final EditText etPre = input("例如 10", InputType.TYPE_CLASS_NUMBER);
        final Spinner spPreUnit = styledSpinner(unitLabels);
        addDurationRow(motionBox, etPre, spPreUnit);
        addLabel(motionBox, "移动侦测画面后保留");
        final EditText etPost = input("例如 10", InputType.TYPE_CLASS_NUMBER);
        final Spinner spPostUnit = styledSpinner(unitLabels);
        addDurationRow(motionBox, etPost, spPostUnit);
        TextView motionHint = text("单位可选秒或分钟；前/后保留最长各 30 分钟（1800 秒）。", 11, C_MUTED, false);
        addViewMargin(motionBox, motionHint, 0, 4);
        addViewMargin(policyCard, motionBox, 0, 0);

        final Runnable updatePolicyUi = () -> {
            boolean full = spMode.getSelectedItemPosition() != 1;
            fullBox.setVisibility(full ? View.VISIBLE : View.GONE);
            motionBox.setVisibility(full ? View.GONE : View.VISIBLE);
        };
        spMode.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                updatePolicyUi.run();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
                updatePolicyUi.run();
            }
        });

        TextView btnSavePolicy = button("保存录像策略", true);
        addViewMargin(policyCard, btnSavePolicy, 12, 2);

        LinearLayout card = addCard(page, "录像容量上限",
                "录像目录占用超过上限后，按时间从最旧片段开始自动覆盖；正在写入的最新片段受保护。填 0 表示不限制。");
        final EditText etLimit = input("例如 501，0 表示不限制",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        addViewMargin(card, etLimit, 4, 6);
        TextView hint = text("单位：GB ｜ 录像由服务端按上方保存策略分段并自动加密保存", 11, C_MUTED, false);
        addViewMargin(card, hint, 0, 8);
        TextView btnSave = button("保存容量上限", true);
        addViewMargin(card, btnSave, 4, 2);

        callApi("GET", "/api/settings", null, (o, err) -> {
            if (!"storage".equals(currentCat)) return;
            if (err != null) {
                hint.setText(err);
                return;
            }
            double gb = o.optDouble("limit_gb", 0);
            etLimit.setText(gb == Math.floor(gb) ? String.valueOf((long) gb) : String.valueOf(gb));
            String mode = o.optString("record_mode", "full");
            spMode.setSelection("motion".equals(mode) ? 1 : 0);
            etSegMin.setText(String.valueOf(Math.max(1, Math.min(30, o.optInt("segment_minutes", 5)))));
            fillDurationInput(etPre, spPreUnit, o.optInt("motion_pre_seconds", 10));
            fillDurationInput(etPost, spPostUnit, o.optInt("motion_post_seconds", 10));
            updatePolicyUi.run();
        });

        btnSavePolicy.setOnClickListener(v -> {
            boolean full = spMode.getSelectedItemPosition() != 1;
            JSONObject body = new JSONObject();
            try {
                if (full) {
                    String raw = etSegMin.getText().toString().trim();
                    int minutes;
                    try {
                        minutes = Integer.parseInt(raw);
                    } catch (Exception e) {
                        toast("单段视频长度请输入 1–30 的整数");
                        return;
                    }
                    if (minutes < 1 || minutes > 30) {
                        toast("单段视频长度请输入 1–30 的整数");
                        return;
                    }
                    body.put("record_mode", "full");
                    body.put("segment_minutes", minutes);
                } else {
                    int preSec = readDurationSeconds(etPre, spPreUnit);
                    int postSec = readDurationSeconds(etPost, spPostUnit);
                    if (preSec < 0 || postSec < 0) {
                        toast("画面前后保留时长请输入不小于 0 的数字");
                        return;
                    }
                    if (preSec > 1800 || postSec > 1800) {
                        toast("画面前后保留最长各 30 分钟（1800 秒）");
                        return;
                    }
                    body.put("record_mode", "motion");
                    body.put("motion_pre_seconds", preSec);
                    body.put("motion_post_seconds", postSec);
                }
            } catch (Exception e) {
                toast("参数错误：" + e.getMessage());
                return;
            }
            btnSavePolicy.setEnabled(false);
            callApi("PUT", "/api/settings", body, (o, err) -> {
                btnSavePolicy.setEnabled(true);
                if (err != null) {
                    toast(err);
                    return;
                }
                if (full) {
                    int seg = o.optInt("segment_minutes", body.optInt("segment_minutes", 5));
                    etSegMin.setText(String.valueOf(seg));
                } else {
                    fillDurationInput(etPre, spPreUnit, o.optInt("motion_pre_seconds", 10));
                    fillDurationInput(etPost, spPostUnit, o.optInt("motion_post_seconds", 10));
                }
                toast("录像策略已保存，服务端正在应用");
            });
        });

        btnSave.setOnClickListener(v -> {
            String raw = etLimit.getText().toString().trim();
            double val;
            try {
                val = Double.parseDouble(raw);
            } catch (Exception e) {
                toast("请输入数字，例如 501");
                return;
            }
            if (val < 0) {
                toast("容量上限不能小于 0");
                return;
            }
            JSONObject body = new JSONObject();
            try {
                body.put("limit_gb", val);
            } catch (Exception ignored) {
            }
            btnSave.setEnabled(false);
            callApi("PUT", "/api/settings", body, (o, err) -> {
                btnSave.setEnabled(true);
                if (err != null) {
                    toast(err);
                    return;
                }
                double gb = o.optDouble("limit_gb", val);
                etLimit.setText(gb == Math.floor(gb) ? String.valueOf((long) gb) : String.valueOf(gb));
                toast("容量上限已保存");
            });
        });
    }

    // ---------------- 安全与密码 ----------------

    private void showSecurity() {
        LinearLayout page = newPage();

        LinearLayout pwCard = addCard(page, "修改当前账户密码",
                "仅内网可修改；修改后其他设备上的该账户登录会失效，本机自动保持登录。");
        final EditText oldPw = passwordInput("原密码");
        addViewMargin(pwCard, oldPw, 4, 6);
        final EditText newPw = passwordInput("新密码（至少 8 位）");
        addViewMargin(pwCard, newPw, 0, 6);
        final EditText confirmPw = passwordInput("确认新密码");
        addViewMargin(pwCard, confirmPw, 0, 8);
        TextView btnPw = button("修改密码", true);
        addViewMargin(pwCard, btnPw, 4, 2);

        btnPw.setOnClickListener(v -> {
            String o = oldPw.getText().toString();
            String n = newPw.getText().toString();
            String c = confirmPw.getText().toString();
            if (o.isEmpty() || n.isEmpty()) {
                toast("请填写原密码和新密码");
                return;
            }
            if (n.length() < 8) {
                toast("新密码至少需要 8 位");
                return;
            }
            if (!n.equals(c)) {
                toast("两次输入的新密码不一致");
                return;
            }
            JSONObject body = new JSONObject();
            try {
                body.put("old_password", o);
                body.put("new_password", n);
            } catch (Exception ignored) {
            }
            btnPw.setEnabled(false);
            callApi("POST", "/api/auth/change-password", body, (res, err) -> {
                btnPw.setEnabled(true);
                if (err != null) {
                    toast(err);
                    return;
                }
                oldPw.setText("");
                newPw.setText("");
                confirmPw.setText("");
                toast("登录密码已修改，本机保持登录");
            });
        });

        LinearLayout playCard = addCard(page, "回放密码",
                "网页与安卓 App 通用；修改后所有已解锁设备需重新输入新密码。仅内网可修改。");
        TextView playStatus = text("正在读取回放密码状态…", 12, C_MUTED, false);
        addViewMargin(playCard, playStatus, 2, 6);
        final EditText oldPlay = passwordInput("原回放密码（尚未设置可留空）");
        addViewMargin(playCard, oldPlay, 0, 6);
        final EditText newPlay = passwordInput("新回放密码（至少 8 位）");
        addViewMargin(playCard, newPlay, 0, 6);
        final EditText confirmPlay = passwordInput("确认新回放密码");
        addViewMargin(playCard, confirmPlay, 0, 8);
        TextView btnPlay = button("设置 / 修改回放密码", true);
        addViewMargin(playCard, btnPlay, 4, 2);

        final boolean[] playConfigured = {true};
        callApi("GET", "/api/playback/status", null, (o, err) -> {
            if (!"security".equals(currentCat)) return;
            if (err != null) {
                playStatus.setText(err);
                return;
            }
            playConfigured[0] = o.optBoolean("configured", false);
            playStatus.setText("回放密码状态：" + (playConfigured[0] ? "已设置（打开回放需输入密码）" : "尚未设置"));
            oldPlay.setEnabled(playConfigured[0]);
            if (!playConfigured[0]) oldPlay.setHint("尚未设置回放密码，可留空");
        });

        btnPlay.setOnClickListener(v -> {
            String o = oldPlay.getText().toString();
            String n = newPlay.getText().toString();
            String c = confirmPlay.getText().toString();
            if (n.length() < 8) {
                toast("回放密码至少需要 8 位");
                return;
            }
            if (playConfigured[0] && o.isEmpty()) {
                toast("请输入原回放密码");
                return;
            }
            if (!n.equals(c)) {
                toast("两次输入的新回放密码不一致");
                return;
            }
            JSONObject body = new JSONObject();
            try {
                body.put("old_password", o);
                body.put("new_password", n);
            } catch (Exception ignored) {
            }
            btnPlay.setEnabled(false);
            callApi("POST", "/api/playback/set-password", body, (res, err) -> {
                btnPlay.setEnabled(true);
                if (err != null) {
                    toast(err);
                    return;
                }
                playConfigured[0] = true;
                api.clearPlaybackAccess();
                playStatus.setText("回放密码状态：已设置（打开回放需输入密码）");
                oldPlay.setEnabled(true);
                oldPlay.setHint("原回放密码");
                oldPlay.setText("");
                newPlay.setText("");
                confirmPlay.setText("");
                toast("回放密码已保存，所有设备需用新密码重新解锁回放");
            });
        });
    }

    // ---------------- 登录会话 ----------------

    private void showSessions() {
        LinearLayout page = newPage();
        LinearLayout card = addCard(page, "登录会话",
                "列出当前保持登录的浏览器和安卓 App。发现陌生设备可单独下线；下线其他设备会保留当前设备。");
        TextView status = text("正在读取会话…", 12, C_MUTED, false);
        addViewMargin(card, status, 2, 6);
        TextView btnRefresh = button("刷新", false);
        TextView btnOthers = button("下线其他设备", true);
        addWeightedRow(card, btnRefresh, btnOthers, 0);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        addViewMargin(card, list, 8, 0);

        final Runnable[] load = new Runnable[1];
        load[0] = () -> callApi("GET", "/api/auth/sessions", null, (o, err) -> {
            if (!"sessions".equals(currentCat)) return;
            list.removeAllViews();
            if (err != null) {
                status.setText(err);
                return;
            }
            JSONArray arr = o.optJSONArray("sessions");
            int n = arr == null ? 0 : arr.length();
            status.setText("当前共有 " + n + " 个登录会话");
            if (arr == null) return;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject s = arr.optJSONObject(i);
                if (s == null) continue;
                boolean cur = s.optBoolean("current", false);
                LinearLayout item = new LinearLayout(this);
                item.setOrientation(LinearLayout.VERTICAL);
                item.setBackground(roundBg(C_PANEL2, dp(10), C_BORDER, 1));
                item.setPadding(dp(12), dp(10), dp(12), dp(10));
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(MATCH, WRAP);
                ilp.setMargins(0, dp(8), 0, 0);
                list.addView(item, ilp);
                String label = s.optString("label", "浏览器/客户端");
                if (cur) label = "当前设备 · " + label;
                item.addView(text(label, 14, C_TEXT, true));
                item.addView(text("账户：" + s.optString("user", "") + " ｜ IP " + s.optString("ip", "-"),
                        12, C_MUTED, false));
                item.addView(text("最近活跃 " + fmtTime(s.optLong("last_seen", 0))
                        + " ｜ 登录于 " + fmtTime(s.optLong("created_at", 0)), 12, C_MUTED, false));
                if (!cur) {
                    TextView btn = button("下线该设备", false);
                    LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(WRAP, WRAP);
                    blp.setMargins(0, dp(8), 0, 0);
                    btn.setLayoutParams(blp);
                    final String sid = s.optString("id", "");
                    btn.setOnClickListener(v -> new AlertDialog.Builder(SettingsActivity.this)
                            .setTitle("下线设备")
                            .setMessage("确定让该设备退出登录吗？")
                            .setPositiveButton("下线", (d, w) -> {
                                JSONObject body = new JSONObject();
                                try {
                                    body.put("id", sid);
                                } catch (Exception ignored) {
                                }
                                callApi("POST", "/api/auth/sessions/revoke", body, (r, e) -> {
                                    if (e != null) toast(e);
                                    else {
                                        toast("已下线该设备");
                                        load[0].run();
                                    }
                                });
                            })
                            .setNegativeButton("取消", null)
                            .show());
                    item.addView(btn);
                }
            }
        });
        btnRefresh.setOnClickListener(v -> load[0].run());
        btnOthers.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("下线其他设备")
                .setMessage("保留当前设备，让其他所有浏览器和安卓 App 退出登录？")
                .setPositiveButton("全部下线", (d, w) -> {
                    JSONObject body = new JSONObject();
                    try {
                        body.put("others", true);
                    } catch (Exception ignored) {
                    }
                    callApi("POST", "/api/auth/sessions/revoke", body, (r, e) -> {
                        if (e != null) toast(e);
                        else {
                            toast("已下线其他设备");
                            load[0].run();
                        }
                    });
                })
                .setNegativeButton("取消", null)
                .show());
        load[0].run();
    }

    // ---------------- 账户管理 ----------------

    private void loadUsersPanel() {
        panel.removeAllViews();
        LinearLayout page = newPage();
        LinearLayout topCard = addCard(page, "账户与权限",
                "为不同账户分配功能权限和可见摄像头范围。admin 固定拥有全部权限与全部摄像头，不能删除、停用或移除账户管理权限。");
        TextView btnAdd = button("＋ 添加新账户", true);
        TextView btnRefresh = button("刷新", false);
        addWeightedRow(topCard, btnAdd, btnRefresh, 4);
        TextView status = text("正在读取账户…", 12, C_MUTED, false);
        addViewMargin(topCard, status, 8, 0);

        final Runnable[] load = new Runnable[1];
        load[0] = () -> callApi("GET", "/api/users", null, (o, err) -> {
            if (!"users".equals(currentCat)) return;
            if (err != null) {
                status.setText(err);
                return;
            }
            status.setText("账户列表");
            // 移除旧列表卡片（保留顶部卡片）
            while (page.getChildCount() > 1) page.removeViewAt(page.getChildCount() - 1);
            JSONArray users = o.optJSONArray("users");
            JSONArray permDefs = o.optJSONArray("permission_defs");
            JSONArray cams = o.optJSONArray("cameras");
            if (users == null) return;
            Map<String, String> permLabelMap = new LinkedHashMap<>();
            if (permDefs != null) {
                for (int i = 0; i < permDefs.length(); i++) {
                    JSONObject pd = permDefs.optJSONObject(i);
                    if (pd != null) permLabelMap.put(pd.optString("key"), pd.optString("label"));
                }
            }
            Map<Integer, String> camNameMap = new LinkedHashMap<>();
            if (cams != null) {
                for (int i = 0; i < cams.length(); i++) {
                    JSONObject c = cams.optJSONObject(i);
                    if (c != null) camNameMap.put(c.optInt("id"), c.optString("name", "摄像头"));
                }
            }
            for (int i = 0; i < users.length(); i++) {
                JSONObject u = users.optJSONObject(i);
                if (u == null) continue;
                addUserItem(page, u, o, permLabelMap, camNameMap, load[0]);
            }
        });

        btnRefresh.setOnClickListener(v -> load[0].run());
        btnAdd.setOnClickListener(v -> showUserDialog(null, this::loadUsersPanel, null));
        load[0].run();
    }

    private void addUserItem(LinearLayout page, JSONObject u, JSONObject data,
                             Map<String, String> permLabels, Map<Integer, String> camNames,
                             Runnable reload) {
        boolean self = u.optBoolean("self", false);
        boolean protectedUser = u.optBoolean("protected", false);
        boolean enabled = u.optBoolean("enabled", true);
        String username = u.optString("username", "");

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundBg(C_PANEL, dp(14), C_BORDER, 1));
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.setMargins(0, dp(6), 0, dp(8));
        page.addView(card, lp);

        String tags = username;
        if (self) tags += "  · 当前登录";
        if (protectedUser) tags += "  · 管理员";
        if (!enabled) tags += "  · 已停用";
        card.addView(text(tags, 15, C_TEXT, true));

        List<String> permText = new ArrayList<>();
        JSONArray perms = u.optJSONArray("permissions");
        if (perms != null) {
            for (int i = 0; i < perms.length(); i++) {
                String k = perms.optString(i, "");
                permText.add(permLabels.containsKey(k) ? permLabels.get(k) : k);
            }
        }
        card.addView(text("权限：" + (permText.isEmpty() ? "无" : TextUtils.join("、", permText)),
                12, C_MUTED, false));

        String scope;
        if (u.optBoolean("all_cameras", false)) {
            scope = "全部摄像头";
        } else {
            List<String> names = new ArrayList<>();
            JSONArray ids = u.optJSONArray("camera_ids");
            if (ids != null) {
                for (int i = 0; i < ids.length(); i++) {
                    int id = ids.optInt(i, -1);
                    names.add(camNames.containsKey(id) ? camNames.get(id) : ("#" + id));
                }
            }
            scope = names.isEmpty() ? "无可见摄像头" : TextUtils.join("、", names);
        }
        card.addView(text("摄像头：" + scope, 12, C_MUTED, false));
        card.addView(text("创建 " + fmtTime(u.optLong("created_at", 0))
                + " ｜ 最近登录 " + fmtTime(u.optLong("last_login", 0)), 11, C_MUTED, false));

        if (!protectedUser) {
            TextView btnEdit = button("编辑", false);
            TextView btnDelete = button("删除", false);
            if (!self) {
                addWeightedRow(card, btnEdit, btnDelete, 10);
                btnDelete.setOnClickListener(v -> new AlertDialog.Builder(this)
                        .setTitle("删除账户")
                        .setMessage("确定删除账户「" + username + "」吗？该账户的登录会立即失效。")
                        .setPositiveButton("删除", (d, w) -> callApi("DELETE", "/api/users/" + u.optInt("id"),
                                null, (r, e) -> {
                                    if (e != null) {
                                        toast(e);
                                        return;
                                    }
                                    toast("已删除账户 " + username);
                                    reload.run();
                                }))
                        .setNegativeButton("取消", null)
                        .show());
            } else {
                LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(MATCH, WRAP);
                elp.setMargins(0, dp(10), 0, 0);
                card.addView(btnEdit, elp);
            }
            btnEdit.setOnClickListener(v -> showUserDialog(u, reload, data));
        }
    }

    private void showUserDialog(JSONObject user, Runnable reload, JSONObject data) {
        final boolean isEdit = user != null;
        final boolean self = isEdit && user.optBoolean("self", false);
        final boolean protectedUser = isEdit && user.optBoolean("protected", false);

        // 使用已有 /api/users 数据渲染权限和摄像头选项
        Runnable build = () -> {
            JSONArray permDefs = data == null ? null : data.optJSONArray("permission_defs");
            JSONArray cams = data == null ? null : data.optJSONArray("cameras");
            if (permDefs == null || cams == null) {
                toast("账户选项尚未加载完成，请稍后重试");
                return;
            }

            ScrollView sv = new ScrollView(this);
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(20), dp(8), dp(20), dp(8));
            sv.addView(box);

            final EditText etUser = input("用户名（2-32 位，无空格）", InputType.TYPE_CLASS_TEXT);
            if (isEdit) {
                etUser.setText(user.optString("username", ""));
                etUser.setEnabled(false);
            }
            addViewMargin(box, etUser, 2, 8);

            final EditText etPass = passwordInput(isEdit ? "重置密码（留空不修改）" : "初始密码（至少 8 位）");
            if (self) {
                etPass.setVisibility(View.GONE);
            }
            addViewMargin(box, etPass, 0, 8);

            final SwitchCompat swEnabled = switchRow("启用账户", isEdit ? user.optBoolean("enabled", true) : true);
            if (protectedUser || self) swEnabled.setEnabled(false);
            addViewMargin(box, swEnabled, 0, 6);

            addLabel(box, "功能权限");
            final Map<String, CheckBox> permBoxes = new LinkedHashMap<>();
            JSONArray curPerms = isEdit ? user.optJSONArray("permissions") : null;
            List<String> curPermList = new ArrayList<>();
            if (curPerms != null) {
                for (int i = 0; i < curPerms.length(); i++) curPermList.add(curPerms.optString(i, ""));
            } else {
                curPermList.add("live");
            }
            for (int i = 0; i < permDefs.length(); i++) {
                JSONObject pd = permDefs.optJSONObject(i);
                if (pd == null) continue;
                String key = pd.optString("key", "");
                CheckBox cb = checkBox(pd.optString("label", key), curPermList.contains(key));
                if (protectedUser || (self && "users".equals(key))) {
                    cb.setEnabled(false);
                }
                permBoxes.put(key, cb);
                box.addView(cb);
            }

            addLabel(box, "可见摄像头");
            final CheckBox cbAll = checkBox("全部摄像头", isEdit ? user.optBoolean("all_cameras", true) : true);
            if (protectedUser) cbAll.setEnabled(false);
            box.addView(cbAll);

            final List<CheckBox> camBoxes = new ArrayList<>();
            final List<Integer> camIds = new ArrayList<>();
            List<Integer> selectedIds = new ArrayList<>();
            if (isEdit) {
                JSONArray ids = user.optJSONArray("camera_ids");
                if (ids != null) {
                    for (int i = 0; i < ids.length(); i++) selectedIds.add(ids.optInt(i, -1));
                }
            }
            for (int i = 0; i < cams.length(); i++) {
                JSONObject c = cams.optJSONObject(i);
                if (c == null) continue;
                int cid = c.optInt("id");
                CheckBox cb = checkBox(c.optString("name", "摄像头") + " #" + cid,
                        selectedIds.contains(cid));
                if (protectedUser) cb.setEnabled(false);
                camBoxes.add(cb);
                camIds.add(cid);
                box.addView(cb);
            }
            final Runnable syncCams = () -> {
                boolean all = cbAll.isChecked();
                for (CheckBox cb : camBoxes) cb.setEnabled(!all && !protectedUser);
            };
            cbAll.setOnCheckedChangeListener((buttonView, isChecked) -> syncCams.run());
            syncCams.run();

            String title = isEdit ? "编辑账户 · " + user.optString("username", "") : "添加新账户";
            AlertDialog dlg = new AlertDialog.Builder(this)
                    .setTitle(title)
                    .setView(sv)
                    .setPositiveButton("保存", null)
                    .setNegativeButton("取消", null)
                    .create();
            dlg.setOnShowListener(d -> dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String uname = isEdit ? user.optString("username", "") : etUser.getText().toString().trim();
                if (!isEdit && (uname.length() < 2 || uname.length() > 32 || uname.contains(" "))) {
                    toast("用户名需为 2-32 位且不能包含空格");
                    return;
                }
                String pass = etPass.getText().toString();
                if (!self) {
                    if (!isEdit && pass.length() < 8) {
                        toast("初始密码至少需要 8 位");
                        return;
                    }
                    if (isEdit && !pass.isEmpty() && pass.length() < 8) {
                        toast("重置密码至少需要 8 位");
                        return;
                    }
                }
                JSONObject body = new JSONObject();
                try {
                    if (!isEdit) {
                        body.put("username", uname);
                        body.put("password", pass);
                        body.put("enabled", swEnabled.isChecked());
                    } else {
                        if (!self && !pass.isEmpty()) body.put("password", pass);
                        if (!protectedUser && !self) body.put("enabled", swEnabled.isChecked());
                    }
                    if (!protectedUser) {
                        JSONArray parr = new JSONArray();
                        for (Map.Entry<String, CheckBox> en : permBoxes.entrySet()) {
                            if (en.getValue().isChecked()) parr.put(en.getKey());
                        }
                        if (self) {
                            boolean hasUsers = false;
                            for (int i = 0; i < parr.length(); i++) {
                                if ("users".equals(parr.optString(i))) hasUsers = true;
                            }
                            if (!hasUsers) parr.put("users");
                        }
                        body.put("permissions", parr);
                        if (!isEdit || !self) {
                            body.put("all_cameras", cbAll.isChecked());
                            JSONArray cids = new JSONArray();
                            if (!cbAll.isChecked()) {
                                for (int i = 0; i < camBoxes.size(); i++) {
                                    if (camBoxes.get(i).isChecked()) cids.put(camIds.get(i));
                                }
                            }
                            body.put("camera_ids", cids);
                        }
                    } else if (!isEdit) {
                        body.put("permissions", new JSONArray());
                        body.put("all_cameras", true);
                    }
                } catch (Exception ex) {
                    toast("参数错误：" + ex.getMessage());
                    return;
                }
                dlg.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
                if (!isEdit) {
                    // 新建账户必须提交权限列表（即使为空）
                    if (!body.has("permissions")) {
                        try {
                            body.put("permissions", new JSONArray());
                        } catch (Exception ignored) {
                        }
                    }
                }
                String method = isEdit ? "PUT" : "POST";
                String path = isEdit ? "/api/users/" + user.optInt("id") : "/api/users";
                callApi(method, path, body, (r, e) -> {
                    if (e != null) {
                        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
                        toast(e);
                        return;
                    }
                    dlg.dismiss();
                    toast(isEdit ? "账户已更新" : "账户已创建");
                    reload.run();
                });
            }));
            dlg.show();
        };

        if (data != null && data.optJSONArray("permission_defs") != null && data.optJSONArray("cameras") != null) {
            build.run();
        } else {
            callApi("GET", "/api/users", null, (o, err) -> {
                if (err != null) {
                    toast(err);
                    return;
                }
                showUserDialog(user, reload, o);
            });
        }
    }

    // ---------------- 操作审计 ----------------

    private void showAudit() {
        LinearLayout page = newPage();
        LinearLayout card = addCard(page, "操作审计",
                "记录登录、回放解锁、下载导出、云台操作、摄像头和设置修改，最多显示最近 50 条。");
        final EditText etQ = input("搜索动作 / 详情 / 账户 / IP", InputType.TYPE_CLASS_TEXT);
        TextView btnSearch = button("查询", true);
        addWeightedRow(card, etQ, btnSearch, 4);
        TextView status = text("正在读取审计记录…", 12, C_MUTED, false);
        addViewMargin(card, status, 8, 4);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        addViewMargin(card, list, 4, 0);

        final Runnable[] load = new Runnable[1];
        load[0] = () -> {
            String q = etQ.getText().toString().trim();
            String path = "/api/audit?limit=50";
            if (!q.isEmpty()) {
                try {
                    path += "&q=" + URLEncoder.encode(q, "UTF-8");
                } catch (Exception ignored) {
                }
            }
            callApi("GET", path, null, (o, err) -> {
                if (!"audit".equals(currentCat)) return;
                list.removeAllViews();
                if (err != null) {
                    status.setText(err);
                    return;
                }
                JSONArray logs = o.optJSONArray("logs");
                int n = logs == null ? 0 : logs.length();
                status.setText(n == 0 ? "没有符合条件的记录" : "共显示 " + n + " 条记录");
                if (logs == null) return;
                for (int i = 0; i < logs.length(); i++) {
                    JSONObject lg = logs.optJSONObject(i);
                    if (lg == null) continue;
                    LinearLayout item = new LinearLayout(this);
                    item.setOrientation(LinearLayout.VERTICAL);
                    item.setPadding(0, dp(8), 0, dp(8));
                    String ts = lg.optString("ts", lg.optString("time", ""));
                    String timeText = ts;
                    try {
                        double d = Double.parseDouble(ts);
                        timeText = new SimpleDateFormat("MM/dd HH:mm:ss", Locale.CHINA)
                                .format(new Date((long) (d * 1000)));
                    } catch (Exception ignored) {
                    }
                    boolean ok = lg.optBoolean("ok", true);
                    String head = timeText + "  " + lg.optString("action", "") + (ok ? "" : "（失败）");
                    item.addView(text(head, 13, ok ? C_TEXT : C_RED, true));
                    String detail = lg.optString("detail", "");
                    if (!detail.isEmpty()) item.addView(text(detail, 12, C_MUTED, false));
                    String who = lg.optString("actor", "");
                    if (who.isEmpty()) who = lg.optString("username", "");
                    String ip = lg.optString("ip", "");
                    String label = lg.optString("label", "");
                    String meta = (who.isEmpty() ? "" : who + " · ") + ip;
                    if (!label.isEmpty()) meta = meta.trim() + " · " + label;
                    if (!meta.trim().isEmpty()) item.addView(text(meta, 11, C_MUTED, false));
                    list.addView(item);
                }
            });
        };
        btnSearch.setOnClickListener(v -> load[0].run());
        load[0].run();
    }

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
}
