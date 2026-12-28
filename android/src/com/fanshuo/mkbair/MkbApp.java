package com.fanshuo.mkbair;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;

/** 应用级生命周期：识别“进入应用前台”，触发一次自动屏幕固定。 */
public class MkbApp extends Application {
    private int started = 0;
    private boolean pinPending = false;

    @Override
    public void onCreate() {
        super.onCreate();
        Haptics.ensureDefaults(this);
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            @Override
            public void onActivityStarted(Activity activity) {
                if (started == 0) pinPending = true;
                started++;
            }

            @Override
            public void onActivityResumed(Activity activity) {
                if (pinPending) {
                    pinPending = false;
                    AppPin.trigger(activity);
                }
            }

            @Override
            public void onActivityStopped(Activity activity) {
                if (started > 0) started--;
            }

            @Override
            public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
            }

            @Override
            public void onActivityPaused(Activity activity) {
            }

            @Override
            public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
            }

            @Override
            public void onActivityDestroyed(Activity activity) {
            }
        });
    }
}
