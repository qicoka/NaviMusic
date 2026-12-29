package com.navimusic;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;

/** 记录 App 是否有可见页面，用于判断蓝牙连上时是否处于后台。 */
public final class NaviMusicApp extends Application implements Application.ActivityLifecycleCallbacks {
    private int visibleCount = 0;

    @Override
    public void onCreate() {
        super.onCreate();
        registerActivityLifecycleCallbacks(this);
    }

    public static boolean isForeground(android.content.Context c) {
        return c.getApplicationContext() instanceof NaviMusicApp
                && ((NaviMusicApp) c.getApplicationContext()).visibleCount > 0;
    }

    @Override public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}
    @Override public void onActivityStarted(Activity activity) { visibleCount++; }
    @Override public void onActivityResumed(Activity activity) {}
    @Override public void onActivityPaused(Activity activity) {}
    @Override public void onActivityStopped(Activity activity) {
        visibleCount = Math.max(0, visibleCount - 1);
    }
    @Override public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}
    @Override public void onActivityDestroyed(Activity activity) {}
}
