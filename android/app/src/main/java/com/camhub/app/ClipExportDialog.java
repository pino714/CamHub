package com.camhub.app;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

/** 录像片段导出弹窗：选择当天起止时刻，服务端拼接并导出为一个 MP4。 */
public class ClipExportDialog {

    public interface OnRangeSelected {
        void onRange(int startSec, int endSec);
    }

    private static class TimeFields {
        LinearLayout row;
        EditText h, m, s;
    }

    public static void show(final Context ctx, int startSec, int endSec, final OnRangeSelected cb) {
        int st = ((startSec % 86400) + 86400) % 86400;
        int en = ((endSec % 86400) + 86400) % 86400;
        if (en <= st) en = Math.min(86399, st + 60);
        float d = ctx.getResources().getDisplayMetrics().density;
        int pad = Math.round(22 * d);

        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, Math.round(8 * d), pad, 0);

        TextView tip = new TextView(ctx);
        tip.setText("选择当天起止时刻，服务端会把区间内的录像拼接并导出为一个 MP4（最长 6 小时）");
        tip.setTextColor(ctx.getResources().getColor(R.color.muted, ctx.getTheme()));
        tip.setTextSize(12);
        tip.setLineSpacing(0, 1.15f);
        root.addView(tip);

        root.addView(makeLabel(ctx, "开始时刻"));
        final TimeFields start = makeRow(ctx, st);
        root.addView(start.row);

        root.addView(makeLabel(ctx, "结束时刻"));
        final TimeFields end = makeRow(ctx, en);
        root.addView(end.row);

        final AlertDialog dialog = new AlertDialog.Builder(ctx)
                .setTitle("导出录像片段")
                .setView(root)
                .setNegativeButton("取消", null)
                .setPositiveButton("导出", null)
                .create();
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface di) {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new android.view.View.OnClickListener() {
                    @Override
                    public void onClick(android.view.View v) {
                        int sh = parseInt(start.h), sm = parseInt(start.m), ss = parseInt(start.s);
                        int eh = parseInt(end.h), em = parseInt(end.m), es = parseInt(end.s);
                        if (sh < 0 || sh > 23 || sm < 0 || sm > 59 || ss < 0 || ss > 59
                                || eh < 0 || eh > 23 || em < 0 || em > 59 || es < 0 || es > 59) {
                            Toast.makeText(ctx, "请输入有效时刻（00:00:00 - 23:59:59）", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        int startSec = sh * 3600 + sm * 60 + ss;
                        int endSec = eh * 3600 + em * 60 + es;
                        if (endSec <= startSec) {
                            Toast.makeText(ctx, "结束时刻必须晚于开始时刻", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        if (endSec - startSec > 6 * 3600) {
                            Toast.makeText(ctx, "单次最多导出 6 小时", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        dialog.dismiss();
                        cb.onRange(startSec, endSec);
                    }
                });
            }
        });
        dialog.show();
    }

    private static TextView makeLabel(Context ctx, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(ctx.getResources().getColor(R.color.muted, ctx.getTheme()));
        tv.setTextSize(12);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Math.round(12 * ctx.getResources().getDisplayMetrics().density);
        lp.bottomMargin = Math.round(4 * ctx.getResources().getDisplayMetrics().density);
        tv.setLayoutParams(lp);
        return tv;
    }

    private static TimeFields makeRow(Context ctx, int sec) {
        TimeFields f = new TimeFields();
        f.row = new LinearLayout(ctx);
        f.row.setOrientation(LinearLayout.HORIZONTAL);
        f.row.setGravity(Gravity.CENTER_VERTICAL);
        f.h = makeNum(ctx, String.format(Locale.getDefault(), "%02d", sec / 3600));
        f.m = makeNum(ctx, String.format(Locale.getDefault(), "%02d", (sec % 3600) / 60));
        f.s = makeNum(ctx, String.format(Locale.getDefault(), "%02d", sec % 60));
        f.row.addView(f.h, weighted());
        f.row.addView(makeUnit(ctx, "时"));
        f.row.addView(f.m, weighted());
        f.row.addView(makeUnit(ctx, "分"));
        f.row.addView(f.s, weighted());
        f.row.addView(makeUnit(ctx, "秒"));
        return f;
    }

    private static LinearLayout.LayoutParams weighted() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = 4;
        lp.rightMargin = 4;
        return lp;
    }

    private static EditText makeNum(Context ctx, String value) {
        EditText et = new EditText(ctx);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setFilters(new InputFilter[]{new InputFilter.LengthFilter(2)});
        et.setGravity(Gravity.CENTER);
        et.setText(value);
        et.selectAll();
        et.setSingleLine(true);
        et.setTextColor(ctx.getResources().getColor(R.color.text, ctx.getTheme()));
        et.setTextSize(20);
        et.setBackgroundResource(R.drawable.bg_input);
        return et;
    }

    private static TextView makeUnit(Context ctx, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(ctx.getResources().getColor(R.color.muted, ctx.getTheme()));
        tv.setTextSize(13);
        return tv;
    }

    private static int parseInt(EditText et) {
        try {
            String s = et.getText() == null ? "" : et.getText().toString().trim();
            if (s.isEmpty()) return 0;
            return Integer.parseInt(s);
        } catch (Exception e) {
            return -1;
        }
    }
}
