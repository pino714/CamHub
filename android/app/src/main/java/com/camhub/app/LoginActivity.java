package com.camhub.app;

import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;

import org.json.JSONObject;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 登录页：填写 CamHub 服务地址、用户名、密码。
 * 支持指纹登录：点击指纹按钮启用（用当前填写的账号密码登录并加密保存凭据），
 * 之后 72 小时内可验证指纹直接登录；超过 72 小时必须重新输入密码登录。
 */
public class LoginActivity extends AppCompatActivity {

    public static final String EXTRA_NOTICE = "login_notice";

    private EditText etBase, etUser, etPass;
    private CheckBox cbRemember;
    private TextView tvError;
    private Button btnLogin;
    private MaterialButton btnFingerprint;
    private TextView tvFpHint;

    private ApiClient api;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private boolean fpSupported = false;
    private boolean fpEnabled = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_login);
        api = ApiClient.get(this);

        etBase = findViewById(R.id.et_base);
        etUser = findViewById(R.id.et_user);
        etPass = findViewById(R.id.et_pass);
        cbRemember = findViewById(R.id.cb_remember);
        tvError = findViewById(R.id.tv_error);
        btnLogin = findViewById(R.id.btn_login);
        btnFingerprint = findViewById(R.id.btn_fingerprint);
        tvFpHint = findViewById(R.id.tv_fp_hint);

        String savedBase = api.savedBaseUrl();
        etBase.setText(savedBase.isEmpty() ? "http://192.168.1.100:5050" : savedBase);
        etUser.setText(api.savedUsername());
        etBase.setSelection(etBase.getText().length());

        btnLogin.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doLogin();
            }
        });
        etPass.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                doLogin();
                return true;
            }
            return false;
        });

        fpSupported = BiometricGate.isAvailable(this);
        fpEnabled = SecureTokenStore.hasFingerprintLogin(this) && fpSupported;
        if (SecureTokenStore.hasFingerprintLogin(this)
                && SecureTokenStore.isFingerprintExpired(this, System.currentTimeMillis())) {
            // 距上次密码登录已超过 72 小时：清除指纹凭据与会话，强制重新输入密码
            SecureTokenStore.clearFingerprintLogin(this);
            api.clearSession();
            fpEnabled = false;
            showError("指纹登录已超过 72 小时，请使用密码重新登录。");
        }
        if (!fpSupported) {
            SecureTokenStore.clearFingerprintLogin(this);
            fpEnabled = false;
        }
        btnFingerprint.setOnClickListener(v -> onFingerprintClick());
        updateFingerprintUi();

        String notice = getIntent().getStringExtra(EXTRA_NOTICE);
        if (!TextUtils.isEmpty(notice)) showError(notice);

        // 未启用指纹登录时保持原逻辑：会话有效则自动进入主页。
        // 已启用时停留在登录页，让用户点击指纹按钮（72 小时内）或输入密码。
        if (!fpEnabled && api.hasSession()) {
            silentCheckSession();
        }
    }

    private void updateFingerprintUi() {
        if (!fpSupported) {
            btnFingerprint.setVisibility(View.GONE);
            tvFpHint.setVisibility(View.GONE);
            return;
        }
        btnFingerprint.setVisibility(View.VISIBLE);
        tvFpHint.setVisibility(View.VISIBLE);
        if (fpEnabled) {
            long last = SecureTokenStore.fingerprintLastPasswordAt(this);
            long remainMs = Math.max(0L, last + SecureTokenStore.FP_VALID_MS - System.currentTimeMillis());
            long hours = Math.max(1L, (remainMs + 3599_000L) / 3_600_000L);
            btnFingerprint.setText("指纹登录");
            tvFpHint.setText("指纹登录已启用 · 每 72 小时需重新用密码登录一次（本次剩余约 " + hours + " 小时）");
        } else {
            btnFingerprint.setText("启用指纹登录");
            tvFpHint.setText("点击启用：验证指纹后登录，并加密保存本机凭据；72 小时后需重新输入密码登录。");
        }
    }

    private void onFingerprintClick() {
        hideKeyboard();
        tvError.setVisibility(View.GONE);
        if (!fpSupported) {
            showError("当前设备未设置指纹或锁屏密码，无法使用指纹登录");
            return;
        }
        if (!fpEnabled) {
            String base = etBase.getText().toString().trim();
            String user = etUser.getText().toString().trim();
            String pass = etPass.getText().toString();
            if (TextUtils.isEmpty(base)) {
                showError("请先填写服务地址，再点击启用指纹登录");
                return;
            }
            if (TextUtils.isEmpty(user)) {
                showError("请先填写用户名，再点击启用指纹登录");
                return;
            }
            if (TextUtils.isEmpty(pass)) {
                showError("请先输入密码，再点击启用指纹登录");
                return;
            }
            BiometricGate.authenticate(this, "启用指纹登录", "请验证指纹以启用指纹登录",
                    new BiometricGate.PromptCallback() {
                        @Override
                        public void onUnlocked() {
                            if (isFinishing() || isDestroyed()) return;
                            enrollFingerprintAndLogin(base, user, pass);
                        }

                        @Override
                        public void onCancelled() {
                            if (!isFinishing() && !isDestroyed()) showError("已取消指纹验证");
                        }
                    });
            return;
        }
        // 已启用：再次校验 72 小时有效期
        if (SecureTokenStore.isFingerprintExpired(this, System.currentTimeMillis())) {
            SecureTokenStore.clearFingerprintLogin(this);
            api.clearSession();
            fpEnabled = false;
            updateFingerprintUi();
            showError("指纹登录已超过 72 小时，请使用密码重新登录。");
            return;
        }
        BiometricGate.authenticate(this, "指纹登录", "请验证指纹以登录 CamHub",
                new BiometricGate.PromptCallback() {
                    @Override
                    public void onUnlocked() {
                        if (isFinishing() || isDestroyed()) return;
                        fingerprintLogin();
                    }

                    @Override
                    public void onCancelled() {
                        if (!isFinishing() && !isDestroyed()) showError("已取消指纹验证");
                    }
                });
    }

    /** 首次启用：指纹验证通过后，用当前填写的账号密码登录一次，成功后加密保存凭据。 */
    private void enrollFingerprintAndLogin(final String base, final String user, final String pass) {
        setBusy(true, "正在启用指纹登录…");
        io.execute(() -> {
            String err = null;
            try {
                api.login(base, user, pass);
                String normalized = ApiClient.normalizeBase(base);
                if (!SecureTokenStore.saveFingerprintLogin(this, normalized, user, pass, System.currentTimeMillis())) {
                    throw new IOException("无法在本机安全保存指纹凭据");
                }
                api.saveLogin(normalized, user, api.cookie(), cbRemember.isChecked());
            } catch (ApiClient.ApiException e) {
                err = e.getMessage();
            } catch (IOException e) {
                err = "无法连接服务器，请检查地址和网络（" + e.getMessage() + "）";
            } catch (Exception e) {
                err = "启用失败：" + e.getMessage();
            }
            final String ferr = err;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (ferr == null) {
                    fpEnabled = true;
                    etPass.setText("");
                    goMain(true);
                } else {
                    setBusy(false, null);
                    showError(ferr);
                }
            });
        });
    }

    /** 已启用指纹登录：验证通过后读取本机加密凭据登录（不刷新 72 小时密码计时）。 */
    private void fingerprintLogin() {
        setBusy(true, "指纹登录中…");
        io.execute(() -> {
            String err = null;
            boolean unauthorized = false;
            try {
                String raw = SecureTokenStore.loadFingerprintLogin(this);
                if (TextUtils.isEmpty(raw)) throw new IOException("本机未保存指纹登录凭据，请使用密码登录");
                JSONObject o = new JSONObject(raw);
                String base = o.optString("base", "");
                String user = o.optString("user", "");
                String pass = o.optString("pass", "");
                if (TextUtils.isEmpty(base) || TextUtils.isEmpty(user) || TextUtils.isEmpty(pass)) {
                    throw new IOException("指纹登录凭据不完整，请使用密码登录");
                }
                api.login(base, user, pass);
                String normalized = ApiClient.normalizeBase(base);
                api.saveLogin(normalized, user, api.cookie(), cbRemember.isChecked());
            } catch (ApiClient.ApiException e) {
                err = e.getMessage();
                if (e.status == 401) unauthorized = true;
            } catch (IOException e) {
                err = "无法连接服务器，请检查地址和网络（" + e.getMessage() + "）";
            } catch (Exception e) {
                err = "指纹登录失败：" + e.getMessage();
            }
            final String ferr = err;
            final boolean fUnauthorized = unauthorized;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (ferr == null) {
                    etPass.setText("");
                    goMain(true);
                } else {
                    if (fUnauthorized) {
                        SecureTokenStore.clearFingerprintLogin(this);
                        api.clearSession();
                        fpEnabled = false;
                        updateFingerprintUi();
                    }
                    setBusy(false, null);
                    showError(fUnauthorized ? "指纹登录已失效（账户密码可能已修改），请使用密码重新登录" : ferr);
                }
            });
        });
    }

    private void silentCheckSession() {
        setBusy(true, "正在检查登录状态…");
        io.execute(() -> {
            boolean authed = false;
            try {
                JSONObject o = api.get("/api/auth/status");
                authed = o.optBoolean("authed", false);
            } catch (Exception ignored) {
            }
            final boolean ok = authed;
            runOnUiThread(() -> {
                if (isFinishing()) return;
                setBusy(false, null);
                if (ok) goMain(false);
            });
        });
    }

    private void doLogin() {
        hideKeyboard();
        String base = etBase.getText().toString().trim();
        String user = etUser.getText().toString().trim();
        String pass = etPass.getText().toString();
        if (TextUtils.isEmpty(base)) {
            showError("请填写服务地址，例如 http://192.168.1.100:5050");
            return;
        }
        if (TextUtils.isEmpty(user)) {
            showError("请填写用户名");
            return;
        }
        if (TextUtils.isEmpty(pass)) {
            showError("请填写密码");
            return;
        }
        setBusy(true, "登录中…");
        io.execute(() -> {
            String err = null;
            try {
                api.login(base, user, pass);
                String normalized = ApiClient.normalizeBase(base);
                api.saveLogin(normalized, user, api.cookie(), cbRemember.isChecked());
                long now = System.currentTimeMillis();
                // 已启用指纹登录时：同一账号密码登录会刷新 72 小时计时并更新加密凭据；
                // 换成其他账号则关闭旧账号的指纹登录，避免串号。
                if (SecureTokenStore.hasFingerprintLogin(this)) {
                    if (isStoredFingerprintAccount(normalized, user)) {
                        SecureTokenStore.saveFingerprintLogin(this, normalized, user, pass, now);
                    } else {
                        SecureTokenStore.clearFingerprintLogin(this);
                    }
                }
            } catch (ApiClient.ApiException e) {
                err = e.getMessage();
            } catch (IOException e) {
                err = "无法连接服务器，请检查地址和网络（" + e.getMessage() + "）";
            } catch (Exception e) {
                err = "登录失败：" + e.getMessage();
            }
            final String ferr = err;
            runOnUiThread(() -> {
                if (isFinishing()) return;
                if (ferr == null) {
                    fpEnabled = SecureTokenStore.hasFingerprintLogin(this);
                    etPass.setText("");
                    goMain(false);
                } else {
                    setBusy(false, null);
                    showError(ferr);
                }
            });
        });
    }

    private boolean isStoredFingerprintAccount(String base, String user) {
        try {
            String raw = SecureTokenStore.loadFingerprintLogin(this);
            if (TextUtils.isEmpty(raw)) return false;
            JSONObject o = new JSONObject(raw);
            return base.equals(o.optString("base", "")) && user.equalsIgnoreCase(o.optString("user", ""));
        } catch (Exception e) {
            return false;
        }
    }

    private void goMain(boolean biometricVerified) {
        Intent i = new Intent(this, MainActivity.class);
        if (biometricVerified) i.putExtra(MainActivity.EXTRA_BIOMETRIC_VERIFIED, true);
        int openCam = getIntent().getIntExtra(MainActivity.EXTRA_OPEN_CAMERA_ID, -1);
        if (openCam > 0) {
            i.putExtra(MainActivity.EXTRA_OPEN_CAMERA_ID, openCam);
            String camName = getIntent().getStringExtra(MainActivity.EXTRA_OPEN_CAMERA_NAME);
            if (camName != null) i.putExtra(MainActivity.EXTRA_OPEN_CAMERA_NAME, camName);
        }
        startActivity(i);
        finish();
    }

    private void setBusy(boolean busy, String label) {
        btnLogin.setEnabled(!busy);
        btnLogin.setText(label != null ? label : getString(R.string.btn_login));
        if (btnFingerprint != null) btnFingerprint.setEnabled(!busy);
    }

    private void showError(String msg) {
        tvError.setText(msg);
        tvError.setVisibility(View.VISIBLE);
    }

    private void hideKeyboard() {
        View v = getCurrentFocus();
        if (v != null) {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        io.shutdownNow();
    }
}
