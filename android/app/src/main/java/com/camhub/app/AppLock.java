package com.camhub.app;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;

/**
 * 应用锁状态：冷启动与从后台返回前台时均需通过指纹/面容验证。
 * 通过 Application 的 Activity 生命周期统计在 App 全部界面退到后台时置位。
 */
public final class AppLock {

    private static final String PREFS = "camhub_prefs";
    private static final String K_ENABLED = "app_lock_enabled";

    private static volatile boolean needUnlock = false;
    private static volatile boolean prompting = false;

    private AppLock() {}

    public static boolean isEnabled(Context ctx) {
        if (ctx == null) return true;
        SharedPreferences p = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return p.getBoolean(K_ENABLED, true);
    }

    public static void setEnabled(Context ctx, boolean enabled) {
        if (ctx == null) return;
        SharedPreferences p = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        p.edit().putBoolean(K_ENABLED, enabled).apply();
        if (!enabled) markUnlocked();
    }

    public static boolean canUse(Context ctx) {
        return ctx != null && AppLock.isEnabled(ctx) && BiometricGate.isAvailable(ctx);
    }

    /** App 全部界面进入后台时调用。 */
    public static void onAppBackground(Context ctx) {
        if (prompting || BiometricGate.isPromptActive()) return;
        if (canUse(ctx)) needUnlock = true;
    }

    public static boolean needsUnlock(Context ctx) {
        return needUnlock && canUse(ctx);
    }

    public static void markUnlocked() {
        needUnlock = false;
    }

    /** 弹出应用锁验证；不可用时直接通过。 */
    public static void prompt(final Activity act, final Runnable onUnlocked, final Runnable onCancelled) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        if (!canUse(act)) {
            markUnlocked();
            if (onUnlocked != null) onUnlocked.run();
            return;
        }
        if (prompting) return;
        prompting = true;
        BiometricGate.authenticate(act, "解锁 CamHub", "请验证指纹或面容后进入", new BiometricGate.PromptCallback() {
            @Override
            public void onUnlocked() {
                prompting = false;
                markUnlocked();
                if (onUnlocked != null && !act.isFinishing() && !act.isDestroyed()) onUnlocked.run();
            }

            @Override
            public void onCancelled() {
                prompting = false;
                if (onCancelled != null) onCancelled.run();
            }
        });
    }
}
