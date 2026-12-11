package com.github.tvbox.osc.base;

import android.content.Context;

/**
 * 最小桩：为 catvod 引擎（JarLoader/JsLoader/SpiderApi 等）提供全局 Context。
 * 由宿主（com.tvbox.app）在创建仓库时传入 applicationContext。
 */
public class App {
    private static Context appContext;

    public static void init(Context context) {
        if (appContext == null && context != null) {
            appContext = context.getApplicationContext();
        }
    }

    private static android.app.Activity currentActivity;

    public static Context getInstance() {
        return appContext;
    }

    public static android.app.Activity getCurrentActivity() {
        return currentActivity;
    }

    public static void setCurrentActivity(android.app.Activity activity) {
        currentActivity = activity;
    }
}
