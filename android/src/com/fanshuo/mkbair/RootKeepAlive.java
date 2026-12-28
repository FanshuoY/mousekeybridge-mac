package com.fanshuo.mkbair;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/** KernelSU / root 保活增强：白名单、活跃待机桶、后台 appops、守护脚本。无 root 自动跳过。 */
public class RootKeepAlive {
    public static volatile String status = "未检测";
    private static volatile boolean applied = false;

    public static void applyAsync(final Context ctx) {
        final Context app = ctx.getApplicationContext();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!Prefs.b(app, Prefs.K_ROOT_KEEPALIVE, true)) {
                        status = "已关闭（参数里可开启）";
                        return;
                    }
                    if (applied) return;
                    String su = findSu();
                    if (su == null) {
                        status = "未检测到 Root 授权（无 root 自动跳过）";
                        return;
                    }
                    String pkg = app.getPackageName();
                    File dir = app.getFilesDir();

                    File keep = new File(dir, "mkb_keep.sh");
                    writeFile(keep,
                            "#!/system/bin/sh\n"
                                    + "PKG=" + pkg + "\n"
                                    + "dumpsys deviceidle whitelist +$PKG >/dev/null 2>&1\n"
                                    + "am set-standby-bucket $PKG active >/dev/null 2>&1\n"
                                    + "cmd appops set $PKG RUN_IN_BACKGROUND allow >/dev/null 2>&1\n"
                                    + "cmd appops set $PKG RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1\n");
                    RootShell.exec(su + " -c \"sh " + keep.getAbsolutePath() + "\"", 8000);

                    File wd = new File(dir, "mkb_watchdog.sh");
                    String wdPath = wd.getAbsolutePath();
                    // 单实例锁：进程重启后再次启动时，若旧看门狗仍存活则新实例直接退出。
                    writeFile(wd,
                            "#!/system/bin/sh\n"
                                    + "DIR=\"" + dir.getAbsolutePath() + "\"\n"
                                    + "PKG=" + pkg + "\n"
                                    + "LOCK=\"$DIR/mkb_watchdog.lock\"\n"
                                    + "if ! mkdir \"$LOCK\" 2>/dev/null; then\n"
                                    + "  OLD=$(cat \"$LOCK/pid\" 2>/dev/null)\n"
                                    + "  if [ -n \"$OLD\" ] && kill -0 \"$OLD\" 2>/dev/null; then\n"
                                    + "    exit 0\n"
                                    + "  fi\n"
                                    + "  rm -rf \"$LOCK\"\n"
                                    + "  mkdir \"$LOCK\" 2>/dev/null || exit 0\n"
                                    + "fi\n"
                                    + "echo $$ > \"$LOCK/pid\"\n"
                                    + "trap 'rm -rf \"$LOCK\"; exit 0' TERM INT HUP\n"
                                    + "while true; do\n"
                                    + "  if ! pidof \"$PKG\" >/dev/null 2>&1; then\n"
                                    + "    am start-foreground-service -n \"$PKG/.RemoteService\" >/dev/null 2>&1\n"
                                    + "  fi\n"
                                    + "  sleep 5\n"
                                    + "done\n");
                    RootShell.exec(su + " -c \"chmod 755 " + wdPath + "\"", 5000);
                    RootShell.exec(su + " -c \"nohup sh " + wdPath + " >/dev/null 2>&1 &\"", 6000);
                    applied = true;
                    status = "KernelSU / Root 保活已启用";
                } catch (Throwable t) {
                    status = "Root 保活执行异常（可跳过，不影响使用）";
                }
            }
        }, "mkb-root");
        t.setDaemon(true);
        t.start();
    }

    private static String findSu() {
        String id = RootShell.exec("su -c id", 5000);
        if (id != null && id.contains("uid=0")) return "su";
        id = RootShell.exec("/data/adb/ksu/bin/su -c id", 5000);
        if (id != null && id.contains("uid=0")) return "/data/adb/ksu/bin/su";
        return null;
    }

    private static void writeFile(File f, String content) throws Exception {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        FileOutputStream os = new FileOutputStream(tmp);
        try {
            os.write(content.getBytes(StandardCharsets.UTF_8));
            os.flush();
            try {
                os.getFD().sync();
            } catch (Throwable ignored) {
            }
        } finally {
            try {
                os.close();
            } catch (Throwable ignored) {
            }
        }
        // 原子替换，避免脚本只写一半被 shell 读取
        if (f.exists()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
        if (!tmp.renameTo(f)) {
            // 极少数文件系统不允许 rename 覆盖时退回直接写入
            FileOutputStream fallback = new FileOutputStream(f);
            try {
                fallback.write(content.getBytes(StandardCharsets.UTF_8));
            } finally {
                fallback.close();
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }
}