package com.camhub.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.text.TextUtils;

import java.security.KeyStore;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 用 Android Keystore 的 AES-GCM 密钥加密保存回放令牌（仅本机、仅本应用可解密）。
 * 用于支持指纹/面容解锁回放，同时避免回放令牌明文落盘。
 */
public final class SecureTokenStore {

    private static final String ALIAS = "camhub_play_token_key";
    private static final String PREFS = "camhub_secure";
    private static final String K_PLAY = "play_token_enc";
    private static final String K_FP = "fp_login_enc";
    private static final String K_FP_LAST_PW = "fp_last_password_at";
    private static final int GCM_TAG_BITS = 128;
    private static final int IV_LEN = 12;
    /** 指纹登录凭据自最近一次密码登录起 72 小时内有效。 */
    public static final long FP_VALID_MS = 72L * 60L * 60L * 1000L;

    private SecureTokenStore() {}

    public static synchronized void savePlayToken(Context ctx, String token) {
        if (ctx == null) return;
        if (TextUtils.isEmpty(token)) {
            clear(ctx);
            return;
        }
        saveSecure(ctx, K_PLAY, token);
    }

    public static synchronized String loadPlayToken(Context ctx) {
        if (ctx == null) return "";
        String v = loadSecure(ctx, K_PLAY);
        if (TextUtils.isEmpty(v)) clear(ctx);
        return v;
    }

    /** 清除回放令牌（不影响指纹登录凭据）。 */
    public static synchronized void clear(Context ctx) {
        if (ctx == null) return;
        prefs(ctx).edit().remove(K_PLAY).apply();
    }

    /** 清除回放令牌与指纹登录凭据（退出登录 / 会话失效时使用）。 */
    public static synchronized void clearAll(Context ctx) {
        clear(ctx);
        clearFingerprintLogin(ctx);
    }

    /** 使用 Keystore 加密保存的 JSON 凭据（base/user/password）启用指纹登录。 */
    public static synchronized boolean saveFingerprintLogin(Context ctx, String base, String user,
                                                           String pass, long passwordLoginAt) {
        if (ctx == null || TextUtils.isEmpty(base) || TextUtils.isEmpty(user) || TextUtils.isEmpty(pass)) {
            return false;
        }
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("base", base);
            o.put("user", user);
            o.put("pass", pass);
            boolean ok = saveSecure(ctx, K_FP, o.toString());
            if (ok) {
                prefs(ctx).edit().putLong(K_FP_LAST_PW, passwordLoginAt).apply();
            }
            return ok;
        } catch (Exception e) {
            return false;
        }
    }

    public static synchronized String loadFingerprintLogin(Context ctx) {
        if (ctx == null) return "";
        return loadSecure(ctx, K_FP);
    }

    public static synchronized boolean hasFingerprintLogin(Context ctx) {
        if (ctx == null) return false;
        String enc = prefs(ctx).getString(K_FP, "");
        long last = prefs(ctx).getLong(K_FP_LAST_PW, 0L);
        return !TextUtils.isEmpty(enc) && last > 0L;
    }

    public static synchronized long fingerprintLastPasswordAt(Context ctx) {
        if (ctx == null) return 0L;
        return prefs(ctx).getLong(K_FP_LAST_PW, 0L);
    }

    public static synchronized boolean isFingerprintExpired(Context ctx, long nowMs) {
        if (!hasFingerprintLogin(ctx)) return true;
        long last = fingerprintLastPasswordAt(ctx);
        return last <= 0L || nowMs - last >= FP_VALID_MS || nowMs < last;
    }

    /** 更新指纹登录的密码验证时间（仅真实密码登录成功后调用）。 */
    public static synchronized void touchFingerprintPasswordLogin(Context ctx, long tsMs) {
        if (ctx == null) return;
        if (!hasFingerprintLogin(ctx)) return;
        prefs(ctx).edit().putLong(K_FP_LAST_PW, tsMs).apply();
    }

    public static synchronized void clearFingerprintLogin(Context ctx) {
        if (ctx == null) return;
        prefs(ctx).edit().remove(K_FP).remove(K_FP_LAST_PW).apply();
    }

    private static boolean saveSecure(Context ctx, String key, String plain) {
        try {
            SecretKey k = getOrCreateKey();
            byte[] iv = new byte[IV_LEN];
            new SecureRandom().nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, k, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] enc = c.doFinal(plain.getBytes("UTF-8"));
            byte[] out = new byte[iv.length + enc.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(enc, 0, out, iv.length, enc.length);
            prefs(ctx).edit().putString(key, Base64.encodeToString(out, Base64.NO_WRAP)).apply();
            return true;
        } catch (Exception e) {
            prefs(ctx).edit().remove(key).apply();
            return false;
        }
    }

    private static String loadSecure(Context ctx, String key) {
        String enc = prefs(ctx).getString(key, "");
        if (TextUtils.isEmpty(enc)) return "";
        try {
            byte[] all = Base64.decode(enc, Base64.NO_WRAP);
            if (all.length <= IV_LEN) return "";
            byte[] iv = new byte[IV_LEN];
            byte[] data = new byte[all.length - IV_LEN];
            System.arraycopy(all, 0, iv, 0, IV_LEN);
            System.arraycopy(all, IV_LEN, data, 0, data.length);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(GCM_TAG_BITS, iv));
            return new String(c.doFinal(data), "UTF-8");
        } catch (Exception e) {
            prefs(ctx).edit().remove(key).apply();
            return "";
        }
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static SecretKey getOrCreateKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) {
            KeyStore.Entry en = ks.getEntry(ALIAS, null);
            if (en instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) en).getSecretKey();
            }
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return kg.generateKey();
    }
}
