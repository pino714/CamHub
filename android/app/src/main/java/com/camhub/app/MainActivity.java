package com.camhub.app;

import android.Manifest;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.text.method.PasswordTransformationMethod;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.google.android.material.bottomnavigation.BottomNavigationView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;

/**
 * 主界面：顶部标题栏 + 底部导航（实时预览 / 录像回放）。
 */
public class MainActivity extends AppCompatActivity {

    private static final String TAG_LIVE = "tab_live";
    private static final String TAG_PLAYBACK = "tab_playback";
    public static final String EXTRA_BIOMETRIC_VERIFIED = "biometric_verified";
    /** 从移动侦测通知点击进入时，要直接打开的摄像头。 */
    public static final String EXTRA_OPEN_CAMERA_ID = "open_camera_id";
    public static final String EXTRA_OPEN_CAMERA_NAME = "open_camera_name";
    private static final int RC_NOTIFY_PERM = 4101;

    private ApiClient api;
    private String currentTag = "";
    private boolean mainUiReady = false;
    private boolean awaitingInitialUnlock = false;
    private boolean permissionsLoaded = false;
    private View contentRoot;
    private BottomNavigationView bottomNav;
    /** 本次进入回放页是否已通过回放密码或指纹/面容验证（离开回放页即失效）。 */
    private boolean playbackUnlocked = false;
    /** 通知点击待打开的摄像头（-1 表示无）；等应用锁、权限校验完成后启动全屏预览。 */
    private int pendingCameraId = -1;
    private String pendingCameraName = "";
    private boolean livePermission = true;
    private boolean permissionsResolved = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        captureOpenCameraIntent(getIntent());
        if (savedInstanceState != null) {
            int savedCam = savedInstanceState.getInt("pending_camera_id", -1);
            if (savedCam > 0) {
                pendingCameraId = savedCam;
                pendingCameraName = savedInstanceState.getString("pending_camera_name", "");
            }
        }
        api = ApiClient.get(this);
        if (isFingerprintLoginExpired()) {
            handleFingerprintLoginExpired();
            return;
        }
        if (!api.hasSession()) {
            goLogin();
            return;
        }
        api.restoreStoredPlayToken();
        initMainUi(savedInstanceState);
        boolean justVerified = getIntent().getBooleanExtra(EXTRA_BIOMETRIC_VERIFIED, false);
        // 冷启动需要指纹/面容解锁时先隐藏界面，等 onResume 弹系统验证框，避免内容一闪而过；
        // 若刚从登录页指纹登录验证通过，则不再重复弹一次。
        if (AppLock.canUse(this) && !justVerified) {
            awaitingInitialUnlock = true;
            if (contentRoot != null) contentRoot.setVisibility(View.INVISIBLE);
        } else {
            AppLock.markUnlocked();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!mainUiReady || isFinishing() || isDestroyed()) return;
        if (isFingerprintLoginExpired()) {
            handleFingerprintLoginExpired();
            return;
        }
        if (awaitingInitialUnlock || AppLock.needsUnlock(this)) {
            AppLock.prompt(this, new Runnable() {
                @Override
                public void run() {
                    awaitingInitialUnlock = false;
                    if (contentRoot != null) contentRoot.setVisibility(View.VISIBLE);
                    if (!permissionsLoaded) {
                        permissionsLoaded = true;
                        loadAccountPermissions();
                    }
                    ensureNotifyService();
                    tryOpenPendingCamera();
                }
            }, new Runnable() {
                @Override
                public void run() {
                    finishAffinity();
                }
            });
        } else {
            if (contentRoot != null && contentRoot.getVisibility() != View.VISIBLE) {
                contentRoot.setVisibility(View.VISIBLE);
            }
            if (!permissionsLoaded) {
                permissionsLoaded = true;
                loadAccountPermissions();
            }
            ensureNotifyService();
            tryOpenPendingCamera();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        captureOpenCameraIntent(intent);
        tryOpenPendingCamera();
    }

    private void captureOpenCameraIntent(Intent intent) {
        if (intent == null) return;
        int camId = intent.getIntExtra(EXTRA_OPEN_CAMERA_ID, -1);
        if (camId > 0) {
            pendingCameraId = camId;
            pendingCameraName = intent.getStringExtra(EXTRA_OPEN_CAMERA_NAME);
            if (pendingCameraName == null) pendingCameraName = "";
            intent.removeExtra(EXTRA_OPEN_CAMERA_ID);
            intent.removeExtra(EXTRA_OPEN_CAMERA_NAME);
        }
    }

    /** 应用锁与权限检查完成后，若通知点击带来待打开摄像头，则直接进入该摄像头全屏实时预览。 */
    private void tryOpenPendingCamera() {
        if (pendingCameraId <= 0 || isFinishing() || isDestroyed()) return;
        if (!mainUiReady || contentRoot == null || contentRoot.getVisibility() != View.VISIBLE) return;
        if (awaitingInitialUnlock || AppLock.needsUnlock(this)) return;
        if (!permissionsLoaded || !permissionsResolved) return;
        int camId = pendingCameraId;
        String camName = pendingCameraName;
        pendingCameraId = -1;
        pendingCameraName = "";
        if (!livePermission) {
            Toast.makeText(getApplicationContext(), "当前账户没有实时预览权限，无法打开该摄像头画面", Toast.LENGTH_LONG).show();
            return;
        }
        Intent i = new Intent(this, LiveFullscreenActivity.class);
        i.putExtra(LiveFullscreenActivity.EXTRA_CAMERA_ID, camId);
        i.putExtra(LiveFullscreenActivity.EXTRA_CAMERA_NAME, camName);
        startActivity(i);
    }

    private static boolean hasPerm(JSONArray arr, String key) {
        if (arr == null) return false;
        for (int i = 0; i < arr.length(); i++) {
            if (key.equals(arr.optString(i, ""))) return true;
        }
        return false;
    }

    /** 启动后台通知轮询；Android 13+ 首次进入时申请通知权限。 */
    private void ensureNotifyService() {
        if (api == null || !api.hasSession() || !AppNotifyService.isEnabled(this)) return;
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            SharedPreferences sp = getSharedPreferences("camhub_prefs", MODE_PRIVATE);
            if (!sp.getBoolean("notify_perm_asked", false)) {
                sp.edit().putBoolean("notify_perm_asked", true).apply();
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, RC_NOTIFY_PERM);
            }
            return;
        }
        AppNotifyService.start(this);
    }

    private boolean hasNotifyPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        return NotificationManagerCompat.from(this).areNotificationsEnabled();
    }

    private void openNotificationSettings() {
        Intent i;
        if (Build.VERSION.SDK_INT >= 26) {
            i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        } else {
            i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
        }
        try {
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(getApplicationContext(), "无法打开系统通知设置，请手动到系统设置中开启", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == RC_NOTIFY_PERM) {
            boolean granted = grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (granted) {
                AppNotifyService.start(this);
                Toast.makeText(getApplicationContext(), "APP 通知已开启，告警会显示在通知栏", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(getApplicationContext(),
                        "未授予通知权限，暂时收不到 APP 告警；可在右上角菜单「APP 通知」中重新开启",
                        Toast.LENGTH_LONG).show();
            }
            invalidateOptionsMenu();
        }
    }

    /** 按账户权限隐藏底部导航中无权访问的页签（实时预览 / 录像回放）。 */
    private void loadAccountPermissions() {
        final ApiClient client = api;
        new Thread(new Runnable() {
            @Override
            public void run() {
                JSONObject me = null;
                boolean unauthorized = false;
                try {
                    me = client.get("/api/auth/me");
                } catch (ApiClient.ApiException e) {
                    unauthorized = e.isUnauthorized();
                } catch (Exception ignored) {
                }
                final JSONObject fme = me;
                final boolean fUnauthorized = unauthorized;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        if (fUnauthorized) {
                            handleUnauthorized();
                            return;
                        }
                        if (fme == null || bottomNav == null) {
                            permissionsResolved = true;
                            tryOpenPendingCamera();
                            return;
                        }
                        JSONArray arr = fme.optJSONArray("permissions");
                        boolean live = false, playback = false, ptz = false;
                        if (arr != null) {
                            for (int i = 0; i < arr.length(); i++) {
                                String p = arr.optString(i, "");
                                if ("live".equals(p)) live = true;
                                if ("playback".equals(p)) playback = true;
                                if ("ptz".equals(p)) ptz = true;
                            }
                        }
                        livePermission = live;
                        permissionsResolved = true;
                        getSharedPreferences("camhub_prefs", MODE_PRIVATE).edit()
                                .putBoolean("perm_live", live)
                                .putBoolean("perm_ptz", ptz)
                                .putBoolean("perm_settings", hasPerm(arr, "settings"))
                                .apply();
                        invalidateOptionsMenu();
                        Menu menu = bottomNav.getMenu();
                        MenuItem liveItem = menu.findItem(R.id.nav_live);
                        MenuItem pbItem = menu.findItem(R.id.nav_playback);
                        if (liveItem != null) liveItem.setVisible(live);
                        if (pbItem != null) pbItem.setVisible(playback);
                        if (!live && !playback) {
                            Toast.makeText(MainActivity.this,
                                    "当前账户没有实时预览或录像回放权限，请使用网页端管理",
                                    Toast.LENGTH_LONG).show();
                        } else if (!live && playback) {
                            bottomNav.setSelectedItemId(R.id.nav_playback);
                        }
                        tryOpenPendingCamera();
                    }
                });
            }
        }, "camhub-perms").start();
    }

    private void initMainUi(Bundle savedInstanceState) {
        setContentView(R.layout.activity_main);
        contentRoot = findViewById(android.R.id.content);

        Toolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);
        SpannableString title = new SpannableString("CamHub");
        title.setSpan(new ForegroundColorSpan(0xFFF5A623), 3, 6, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        title.setSpan(new StyleSpan(Typeface.BOLD), 0, 6, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (getSupportActionBar() != null) getSupportActionBar().setTitle(title);
        // 预览页不显示服务器地址（副标题留空）

        bottomNav = findViewById(R.id.bottom_nav);
        bottomNav.setOnItemSelectedListener(new BottomNavigationView.OnNavigationItemSelectedListener() {
            @Override
            public boolean onNavigationItemSelected(@NonNull MenuItem item) {
                int id = item.getItemId();
                if (id == R.id.nav_live) {
                    lockPlayback();
                    showTab(TAG_LIVE);
                } else if (id == R.id.nav_playback) {
                    if (TAG_PLAYBACK.equals(currentTag) && playbackUnlocked) return true;
                    if (playbackUnlocked) {
                        showTab(TAG_PLAYBACK);
                    } else {
                        requestPlaybackUnlock();
                    }
                }
                return true;
            }
        });

        if (savedInstanceState == null) {
            bottomNav.setSelectedItemId(R.id.nav_live);
        } else {
            currentTag = savedInstanceState.getString("currentTag", TAG_LIVE);
            // 回放页需要回放密码，重建后回到实时预览并重新验证
            if (TAG_PLAYBACK.equals(currentTag)) currentTag = TAG_LIVE;
        }
        mainUiReady = true;
    }

    /**
     * 进入回放页前的解锁：若开启应用锁、设备支持生物识别且本机保存有有效回放令牌，
     * 优先弹出指纹/面容验证；取消后回退到回放密码输入。
     */
    private void requestPlaybackUnlock() {
        if (AppLock.isEnabled(this) && BiometricGate.isAvailable(this) && api.hasPlaybackAccess()) {
            BiometricGate.authenticate(this, "解锁录像回放", "请验证指纹或面容；取消后可使用回放密码",
                    new BiometricGate.PromptCallback() {
                        @Override
                        public void onUnlocked() {
                            if (isFinishing() || isDestroyed()) return;
                            playbackUnlocked = true;
                            if (TAG_PLAYBACK.equals(currentTag)) {
                                reloadCurrent();
                            } else {
                                showTab(TAG_PLAYBACK);
                            }
                            if (bottomNav != null) bottomNav.setSelectedItemId(R.id.nav_playback);
                        }

                        @Override
                        public void onCancelled() {
                            if (isFinishing() || isDestroyed()) return;
                            playbackUnlocked = false;
                            promptPlaybackPassword(null);
                        }
                    });
        } else {
            promptPlaybackPassword(null);
        }
    }

    /** 离开回放页即锁定回放入口；令牌保留用于下次指纹/面容解锁，退出登录时会一并作废。 */
    private void lockPlayback() {
        playbackUnlocked = false;
    }

    /** 弹出回放密码输入框；验证成功后才进入回放页。 */
    private void promptPlaybackPassword(final String errMsg) {
        if (isFinishing() || isDestroyed()) return;
        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        // 注意：setSingleLine(true) 会把 transformation 改成 SingleLineTransformationMethod，
        // 因此密码掩码必须放在 setSingleLine/setInputType 之后设置，否则会变回明文。
        input.setTransformationMethod(PasswordTransformationMethod.getInstance());
        input.setHint("请输入回放密码");
        input.setSaveEnabled(false);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        FrameLayout box = new FrameLayout(this);
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(input, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(TextUtils.isEmpty(errMsg) ? "输入回放密码" : errMsg)
                .setMessage(TextUtils.isEmpty(errMsg)
                        ? "查看录像回放需要输入回放密码（在网页「设置 → 回放密码」中设置或修改）"
                        : "请重新输入回放密码")
                .setView(box)
                .setPositiveButton("解锁", null)
                .setNegativeButton("取消", (d, w) -> cancelPlaybackUnlock())
                .setOnCancelListener(d -> cancelPlaybackUnlock())
                .create();
        dialog.setOnShowListener(d -> {
            // 弹窗显示后再兜底确认一次暗文掩码
            input.setTransformationMethod(PasswordTransformationMethod.getInstance());
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String pw = input.getText().toString();
            if (pw.isEmpty()) {
                Toast.makeText(MainActivity.this, "请输入回放密码", Toast.LENGTH_SHORT).show();
                return;
            }
            verifyPlaybackPassword(pw, dialog);
            });
        });
        dialog.show();
    }

    private void verifyPlaybackPassword(final String password, final AlertDialog dialog) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    api.unlockPlayback(password);
                } catch (IOException e) {
                    err = e.getMessage() == null ? "验证失败" : e.getMessage();
                } catch (Exception e) {
                    err = "验证失败：" + e.getMessage();
                }
                final String ferr = err;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        dialog.dismiss();
                        if (ferr == null) {
                            playbackUnlocked = true;
                            if (TAG_PLAYBACK.equals(currentTag)) {
                                reloadCurrent();
                            } else {
                                showTab(TAG_PLAYBACK);
                            }
                            if (bottomNav != null) bottomNav.setSelectedItemId(R.id.nav_playback);
                        } else {
                            Toast.makeText(getApplicationContext(), ferr, Toast.LENGTH_LONG).show();
                            promptPlaybackPassword(ferr);
                        }
                    }
                });
            }
        }, "camhub-play-unlock").start();
    }

    private void cancelPlaybackUnlock() {
        lockPlayback();
        if (bottomNav != null && bottomNav.getSelectedItemId() != R.id.nav_live) {
            bottomNav.setSelectedItemId(R.id.nav_live);
        } else {
            showTab(TAG_LIVE);
        }
    }

    /** 回放途中令牌失效（服务端返回 403）时调用：清除失效令牌并重新要求输入回放密码。 */
    public void onPlaybackLocked() {
        if (isFinishing() || isDestroyed()) return;
        if (!playbackUnlocked) return;
        lockPlayback();
        if (api != null) api.clearPlaybackAccess();
        Toast.makeText(getApplicationContext(), "回放已锁定，请重新输入回放密码", Toast.LENGTH_LONG).show();
        promptPlaybackPassword(null);
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString("currentTag", currentTag);
        if (pendingCameraId > 0) {
            outState.putInt("pending_camera_id", pendingCameraId);
            outState.putString("pending_camera_name", pendingCameraName);
        }
    }

    private Fragment newFragmentFor(String tag) {
        if (TAG_PLAYBACK.equals(tag)) return new PlaybackFragment();
        return new LiveFragment();
    }

    private void showTab(String tag) {
        if (tag.equals(currentTag) && getSupportFragmentManager().findFragmentById(R.id.container) != null) return;
        currentTag = tag;
        getSupportFragmentManager()
                .beginTransaction()
                .replace(R.id.container, newFragmentFor(tag), tag)
                .commit();
    }

    private void reloadCurrent() {
        String tag = currentTag.isEmpty() ? TAG_LIVE : currentTag;
        currentTag = tag;
        getSupportFragmentManager()
                .beginTransaction()
                .replace(R.id.container, newFragmentFor(tag), tag)
                .commit();
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.menu_main, menu);
        return true;
    }

    @Override
    public boolean onPrepareOptionsMenu(Menu menu) {
        MenuItem lock = menu.findItem(R.id.action_app_lock);
        if (lock != null) lock.setChecked(AppLock.isEnabled(this));
        MenuItem notifyItem = menu.findItem(R.id.action_notify);
        if (notifyItem != null) {
            notifyItem.setChecked(AppNotifyService.isEnabled(this) && hasNotifyPermission());
        }
        MenuItem settingsItem = menu.findItem(R.id.action_settings);
        if (settingsItem != null) {
            boolean canSettings = getSharedPreferences("camhub_prefs", MODE_PRIVATE)
                    .getBoolean("perm_settings", true);
            settingsItem.setVisible(canSettings);
        }
        return super.onPrepareOptionsMenu(menu);
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.action_settings) {
            startActivity(new Intent(this, SettingsActivity.class));
            return true;
        }
        if (id == R.id.action_notify) {
            boolean currentlyOn = AppNotifyService.isEnabled(this) && hasNotifyPermission();
            if (currentlyOn) {
                AppNotifyService.setEnabled(this, false);
                AppNotifyService.stop(this);
                Toast.makeText(getApplicationContext(), "已关闭 APP 通知，不再接收告警", Toast.LENGTH_SHORT).show();
            } else {
                AppNotifyService.setEnabled(this, true);
                if (Build.VERSION.SDK_INT >= 33
                        && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
                    SharedPreferences sp = getSharedPreferences("camhub_prefs", MODE_PRIVATE);
                    boolean asked = sp.getBoolean("notify_perm_asked", false);
                    if (!asked || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                        sp.edit().putBoolean("notify_perm_asked", true).apply();
                        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, RC_NOTIFY_PERM);
                    } else {
                        Toast.makeText(getApplicationContext(), "请允许 CamHub 的通知权限，告警才能显示在通知栏", Toast.LENGTH_LONG).show();
                        openNotificationSettings();
                    }
                } else if (!hasNotifyPermission()) {
                    Toast.makeText(getApplicationContext(), "请在系统通知设置中允许 CamHub 通知", Toast.LENGTH_LONG).show();
                    openNotificationSettings();
                } else {
                    AppNotifyService.start(this);
                    Toast.makeText(getApplicationContext(), "APP 通知已开启，告警会显示在通知栏", Toast.LENGTH_SHORT).show();
                }
            }
            invalidateOptionsMenu();
            return true;
        }
        if (id == R.id.action_app_lock) {
            boolean enabled = !AppLock.isEnabled(this);
            AppLock.setEnabled(this, enabled);
            if (enabled && !BiometricGate.isAvailable(this)) {
                Toast.makeText(getApplicationContext(), "当前设备未设置锁屏指纹/面容，应用锁暂不可用，仍使用回放密码保护", Toast.LENGTH_LONG).show();
            } else if (enabled) {
                AppLock.markUnlocked();
                Toast.makeText(getApplicationContext(), "已开启应用锁：下次从后台打开或启动时验证指纹/面容", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(getApplicationContext(), "已关闭应用锁：进入回放改为输入回放密码", Toast.LENGTH_SHORT).show();
            }
            invalidateOptionsMenu();
            return true;
        }
        if (id == R.id.action_refresh) {
            reloadCurrent();
            return true;
        }
        if (id == R.id.action_logout) {
            new AlertDialog.Builder(this)
                    .setTitle(R.string.menu_logout)
                    .setMessage(R.string.logout_confirm)
                    .setPositiveButton("退出", (d, w) -> doLogout())
                    .setNegativeButton("取消", null)
                    .show();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void doLogout() {
        pendingCameraId = -1;
        pendingCameraName = "";
        lockPlayback();
        AppNotifyService.stop(this);
        new Thread(new Runnable() {
            @Override
            public void run() {
                // api.logout 会携带当前回放令牌通知服务端作废，并清除本机加密保存的回放令牌
                api.logout();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        goLogin();
                    }
                });
            }
        }, "camhub-logout").start();
    }

    /** 任意接口返回 401 时调用：提示并回到登录页。 */
    public void handleUnauthorized() {
        if (isFinishing() || isDestroyed()) return;
        Toast.makeText(getApplicationContext(), "登录已过期，请重新登录", Toast.LENGTH_LONG).show();
        pendingCameraId = -1;
        pendingCameraName = "";
        AppNotifyService.stop(this);
        api.clearSession();
        goLogin();
    }

    private boolean isFingerprintLoginExpired() {
        return SecureTokenStore.hasFingerprintLogin(this)
                && SecureTokenStore.isFingerprintExpired(this, System.currentTimeMillis());
    }

    /** 启用指纹登录后超过 72 小时未用密码登录：清会话并回登录页要求重新输入密码。 */
    private void handleFingerprintLoginExpired() {
        if (isFinishing() || isDestroyed()) return;
        SecureTokenStore.clearFingerprintLogin(this);
        AppNotifyService.stop(this);
        api.clearSession();
        Intent i = new Intent(this, LoginActivity.class);
        i.putExtra(LoginActivity.EXTRA_NOTICE, "指纹登录已超过 72 小时，请使用密码重新登录。");
        attachPendingCamera(i);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        startActivity(i);
        finish();
    }

    private void attachPendingCamera(Intent i) {
        if (pendingCameraId > 0) {
            i.putExtra(EXTRA_OPEN_CAMERA_ID, pendingCameraId);
            i.putExtra(EXTRA_OPEN_CAMERA_NAME, pendingCameraName);
        }
    }

    private void goLogin() {
        Intent i = new Intent(this, LoginActivity.class);
        attachPendingCamera(i);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        startActivity(i);
        finish();
    }
}