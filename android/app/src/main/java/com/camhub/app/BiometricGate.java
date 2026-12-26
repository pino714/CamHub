package com.camhub.app;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.hardware.fingerprint.FingerprintManager;
import android.os.Build;
import android.os.CancellationSignal;
import android.util.Log;

/**
 * 系统指纹/面容验证封装（仅使用平台 API，不引入额外依赖）。
 * Android 9（API 28）以下或设备未设置锁屏/生物识别时视为不可用，由调用方回退到密码。
 */
public final class BiometricGate {

    private static final String TAG = "CamHubBiometric";
    private static volatile boolean promptActive = false;

    public interface PromptCallback {
        void onUnlocked();
        void onCancelled();
    }

    private BiometricGate() {}

    @SuppressWarnings("deprecation")
    public static boolean isAvailable(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false;
        try {
            KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
            if (km == null || !km.isDeviceSecure()) return false;
            // 优先系统 BiometricManager；不同厂商 ROM 的返回偶有差异，再用指纹硬件检测兜底
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    BiometricManager bm = ctx.getSystemService(BiometricManager.class);
                    if (bm != null && bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK)
                            == BiometricManager.BIOMETRIC_SUCCESS) return true;
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    BiometricManager bm = ctx.getSystemService(BiometricManager.class);
                    if (bm != null && bm.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS) return true;
                }
            } catch (Exception ignored) {
            }
            FingerprintManager fm = (FingerprintManager) ctx.getSystemService(Context.FINGERPRINT_SERVICE);
            return fm != null && fm.isHardwareDetected() && fm.hasEnrolledFingerprints();
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean isPromptActive() {
        return promptActive;
    }

    /** 弹出系统生物识别验证；不可用时直接视为通过（应用锁场景）或由调用方先判断 isAvailable。 */
    public static void authenticate(final Activity activity, String title, String subtitle,
                                    final PromptCallback cb) {
        if (activity == null || cb == null) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || !isAvailable(activity)) {
            cb.onUnlocked();
            return;
        }
        promptActive = true;
        try {
            final boolean[] done = {false};
            BiometricPrompt prompt = new BiometricPrompt.Builder(activity)
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .setNegativeButton("取消", activity.getMainExecutor(), new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            if (!done[0]) {
                                done[0] = true;
                                promptActive = false;
                                cb.onCancelled();
                            }
                        }
                    })
                    .build();
            final CancellationSignal cs = new CancellationSignal();
            prompt.authenticate(cs, activity.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                @Override
                public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                    if (!done[0]) {
                        done[0] = true;
                        promptActive = false;
                        cb.onUnlocked();
                    }
                }

                @Override
                public void onAuthenticationError(int errorCode, CharSequence errString) {
                    Log.d(TAG, "auth error " + errorCode + ": " + errString);
                    if (!done[0]) {
                        done[0] = true;
                        promptActive = false;
                        cb.onCancelled();
                    }
                }

                @Override
                public void onAuthenticationFailed() {
                    // 识别失败可重试，系统会自动继续显示验证界面
                }
            });
        } catch (Exception e) {
            promptActive = false;
            Log.w(TAG, "BiometricPrompt unavailable: " + e.getMessage());
            cb.onCancelled();
        }
    }
}
