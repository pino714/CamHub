package com.camhub.app;

import java.util.Locale;

/** 回放倍速档位：0.5× / 1.0× / 1.25× / 1.5× / 2.0×，点击循环切换。 */
public final class PlaybackSpeed {
    public static final float[] VALUES = {0.5f, 1.0f, 1.25f, 1.5f, 2.0f};
    public static final float DEFAULT = 1.0f;

    private PlaybackSpeed() {}

    public static float next(float cur) {
        for (int i = 0; i < VALUES.length; i++) {
            if (Math.abs(VALUES[i] - cur) < 0.001f) return VALUES[(i + 1) % VALUES.length];
        }
        return DEFAULT;
    }

    public static String label(float speed) {
        String s = String.format(Locale.US, "%.2f", speed);
        if (s.endsWith("0")) s = s.substring(0, s.length() - 1);
        return s + "×";
    }
}
