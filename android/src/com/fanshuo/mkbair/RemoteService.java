package com.fanshuo.mkbair;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/** 前台服务：保持进程、初始化 UDP、触发 Root 保活；WakeLock 仅在前台 Activity 可见时持有。 */
public class RemoteService extends Service {
    private static final String CH = "mkb_air";

    private static final Object WL_LOCK = new Object();
    private static PowerManager.WakeLock sWakeLock;
    private static boolean sForegroundActive = false;

    /** 由 MainActivity 在 onResume/onPause 调用：仅前台持有 PARTIAL_WAKE_LOCK，后台/息屏释放。 */
    public static void setForegroundActive(Context ctx, boolean active) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        synchronized (WL_LOCK) {
            sForegroundActive = active;
            if (active) {
                acquireLocked(app);
            } else {
                releaseLocked();
            }
        }
    }

    private static void acquireLocked(Context app) {
        if (sWakeLock == null) {
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                sWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mkbair:keep");
                sWakeLock.setReferenceCounted(false);
            }
        }
        if (sWakeLock != null && !sWakeLock.isHeld()) {
            try {
                sWakeLock.acquire();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void releaseLocked() {
        if (sWakeLock != null && sWakeLock.isHeld()) {
            try {
                sWakeLock.release();
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel(CH, "MouseKeyBridge Air", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("触控板与状态信息屏运行状态");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) piFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, piFlags);

        Notification.Builder nb;
        if (Build.VERSION.SDK_INT >= 26) nb = new Notification.Builder(this, CH);
        else nb = new Notification.Builder(this);
        nb.setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentTitle("MouseKeyBridge Air 运行中")
                .setContentText("点按打开控制台")
                .setOngoing(true)
                .setContentIntent(pi);
        startForeground(1, nb.build());

        boolean fg;
        synchronized (WL_LOCK) {
            fg = sForegroundActive;
        }
        if (fg) setForegroundActive(this, true);

        Net.get(this);
        RootKeepAlive.applyAsync(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        synchronized (WL_LOCK) {
            releaseLocked();
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}