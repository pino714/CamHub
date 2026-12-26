package com.camhub.app;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;

/** 统计 App 所有 Activity 的前后台切换，用于应用锁在每次回到前台时重新验证。 */
public class CamHubApp extends Application implements Application.ActivityLifecycleCallbacks {

    private int startedCount = 0;

    @Override
    public void onCreate() {
        super.onCreate();
        registerActivityLifecycleCallbacks(this);
    }

    @Override
    public void onActivityStarted(Activity activity) {
        startedCount++;
    }

    @Override
    public void onActivityStopped(Activity activity) {
        if (startedCount > 0) startedCount--;
        if (startedCount == 0 && !activity.isChangingConfigurations()) {
            AppLock.onAppBackground(this);
        }
    }

    @Override public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}
    @Override public void onActivityResumed(Activity activity) {}
    @Override public void onActivityPaused(Activity activity) {}
    @Override public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}
    @Override public void onActivityDestroyed(Activity activity) {}
}
