package com.fanshuo.mkbair;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;

/**
 * 进入应用时自动触发一次“屏幕固定”（Lock Task）。
 * 只负责打开固定；不提供退出/解除固定逻辑（退出走安卓官方解除固定流程）。
 */
public final class AppPin {
    private static final Object LOCK = new Object();
    private static boolean running = false;

    public static void trigger(final Activity act) {
        if (act == null) return;
        final Context app = act.getApplicationContext();
        if (!Prefs.b(app, Prefs.K_AUTO_PIN, false)) return;
        if (isPinned(app)) return;
        synchronized (LOCK) {
            if (running) return;
            running = true;
        }
        final int taskId = act.getTaskId();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                try {
                    String su = findSu();
                    if (su != null) {
                        String out = RootShell.exec(su + " -c \"am task lock " + taskId + "\"", 6000);
                        String lower = out == null ? "" : out.toLowerCase();
                        boolean saysIn = lower.contains("in locktaskmode") && !lower.contains("not in locktaskmode");
                        for (int i = 0; i < 6; i++) {
                            if (saysIn || isPinned(app)) {
                                ok = true;
                                break;
                            }
                            try {
                                Thread.sleep(80);
                            } catch (InterruptedException ignored) {
                                break;
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                final boolean rootOk = ok;
                act.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            if (!rootOk && !act.isFinishing() && !isPinned(app)) {
                                // 无 root 或 root 命令失败：回退系统原生固定（会弹系统确认框）
                                act.startLockTask();
                            }
                        } catch (Throwable ignored) {
                        } finally {
                            synchronized (LOCK) {
                                running = false;
                            }
                        }
                    }
                });
            }
        }, "mkb-autopin");
        t.setDaemon(true);
        t.start();
    }

    public static boolean isPinned(Context ctx) {
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            if (Build.VERSION.SDK_INT >= 23) {
                return am.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE;
            }
            return Build.VERSION.SDK_INT >= 21 && am.isInLockTaskMode();
        } catch (Throwable t) {
            return false;
        }
    }

    private static String findSu() {
        String id = RootShell.exec("su -c id", 5000);
        if (id != null && id.contains("uid=0")) return "su";
        id = RootShell.exec("/data/adb/ksu/bin/su -c id", 5000);
        if (id != null && id.contains("uid=0")) return "/data/adb/ksu/bin/su";
        return null;
    }
}
