package com.fanshuo.mkbair;

import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/** 带超时的 shell 命令执行工具（替代无超时的 readLine + waitFor，避免子进程挂住线程）。 */
final class RootShell {
    private RootShell() {}

    /** 返回合并后的 stdout/stderr；超时或启动失败返回 null。 */
    static String exec(String cmd, long timeoutMs) {
        Process p = null;
        Thread reader = null;
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", cmd);
            pb.redirectErrorStream(true);
            p = pb.start();
            final Process fp = p;
            reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        InputStream in = fp.getInputStream();
                        byte[] buf = new byte[512];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            synchronized (out) {
                                out.write(buf, 0, n);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }, "mkb-shell-reader");
            reader.setDaemon(true);
            reader.start();

            long deadline = SystemClock.elapsedRealtime() + Math.max(100, timeoutMs);
            boolean exited = false;
            while (true) {
                try {
                    p.exitValue();
                    exited = true;
                    break;
                } catch (IllegalThreadStateException e) {
                    if (SystemClock.elapsedRealtime() >= deadline) break;
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            if (!exited) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
                try {
                    Thread.sleep(80);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                try {
                    p.getInputStream().close();
                } catch (Throwable ignored) {
                }
                return null;
            }
            try {
                reader.join(300);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            synchronized (out) {
                return out.toString("UTF-8");
            }
        } catch (Throwable t) {
            return null;
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
            if (reader != null) reader.interrupt();
        }
    }
}