package com.fanshuo.mkbair;

import android.content.Context;
import android.content.pm.PackageInfo;

/** 运行时读取 APK 版本号，避免界面标题与构建脚本版本不一致。 */
final class AppInfo {
    private AppInfo() {}

    static String versionName(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            if (pi != null && pi.versionName != null && pi.versionName.length() > 0) return pi.versionName;
        } catch (Throwable ignored) {
        }
        return "1.8.4";
    }
}