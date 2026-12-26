package com.camhub.app;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.NumberPicker;
import android.widget.TextView;

import java.util.Locale;

/** 回放时间跳转弹窗：转盘选择当天 时:分:秒，直接跳转到对应时刻。 */
public class TimeJumpDialog {

    public interface OnTimeSelected {
        void onTime(int secOfDay);
    }

    public static String clockText(int secOfDay) {
        int s = ((secOfDay % 86400) + 86400) % 86400;
        return String.format(Locale.getDefault(), "%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60);
    }

    public static void show(final Context ctx, int initialSec, final OnTimeSelected cb) {
        final int init = ((initialSec % 86400) + 86400) % 86400;
        float d = ctx.getResources().getDisplayMetrics().density;
        int pad = Math.round(20 * d);

        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(pad, Math.round(10 * d), pad, 0);

        // 标题居中；不再显示中间说明文字
        TextView title = new TextView(ctx);
        title.setText("跳转到指定时刻");
        title.setGravity(Gravity.CENTER);
        title.setTextColor(ctx.getColor(R.color.text));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        title.setTypeface(null, Typeface.BOLD);
        root.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout wheels = new LinearLayout(ctx);
        wheels.setOrientation(LinearLayout.HORIZONTAL);
        wheels.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams wheelsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wheelsLp.topMargin = Math.round(10 * d);
        wheelsLp.bottomMargin = Math.round(2 * d);
        wheels.setLayoutParams(wheelsLp);

        final NumberPicker hour = makeWheel(ctx, 23, init / 3600);
        final NumberPicker minute = makeWheel(ctx, 59, (init % 3600) / 60);
        final NumberPicker second = makeWheel(ctx, 59, init % 60);
        wheels.addView(makeColumn(ctx, hour, "时"));
        wheels.addView(makeColumn(ctx, minute, "分"));
        wheels.addView(makeColumn(ctx, second, "秒"));
        root.addView(wheels);

        new AlertDialog.Builder(ctx)
                .setView(root)
                .setNegativeButton("取消", null)
                .setPositiveButton("跳转", (dialog, which) -> {
                    int sec = hour.getValue() * 3600 + minute.getValue() * 60 + second.getValue();
                    cb.onTime(sec);
                })
                .create()
                .show();
    }

    private static LinearLayout makeColumn(Context ctx, NumberPicker picker, String unit) {
        float d = ctx.getResources().getDisplayMetrics().density;
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams pickerLp = new LinearLayout.LayoutParams(
                Math.round(78 * d), Math.round(148 * d));
        col.addView(picker, pickerLp);

        TextView label = new TextView(ctx);
        label.setText(unit);
        label.setGravity(Gravity.CENTER);
        label.setTextColor(ctx.getColor(R.color.muted));
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        labelLp.topMargin = Math.round(2 * d);
        col.addView(label, labelLp);
        return col;
    }

    private static NumberPicker makeWheel(Context ctx, int max, int value) {
        NumberPicker np = new NumberPicker(ctx);
        np.setMinValue(0);
        np.setMaxValue(max);
        np.setValue(Math.max(0, Math.min(max, value)));
        np.setFormatter(v -> String.format(Locale.getDefault(), "%02d", v));
        np.setWrapSelectorWheel(true);
        // 禁止弹出键盘，只允许转盘滚动选择
        np.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        return np;
    }
}