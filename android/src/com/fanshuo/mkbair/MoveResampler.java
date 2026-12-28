package com.fanshuo.mkbair;

/**
 * 触控板移动重采样：
 * - hz <= 0：跟随触屏，每次 onMove 直接发送（与旧版完全一致）
 * - hz > 0：把触屏位移按目标 Hz 均匀拆成小步发送，减少跳动感
 * 进入触控板模式时创建，退出时 stop()；期间复用同一个后台线程，空闲时阻塞等待，不进行周期唤醒。
 */
public class MoveResampler {
    private final Net net;
    private final int hz;

    private final Object lock = new Object();
    private double pendingX, pendingY; // 尚未发送的位移（像素，可为小数）
    private double outAccX, outAccY;   // 已分配到整数像素的累计余量
    private long lastSubmitNs;
    private long lastTickNs;
    private long avgIntervalNs = 16_000_000L; // 估计的触屏采样间隔，初始按 60Hz
    private boolean started;
    private boolean stopped;
    private Thread worker;

    public MoveResampler(Net net, int hz) {
        this.net = net;
        this.hz = hz;
    }

    private boolean hasWorkLocked() {
        return pendingX != 0.0 || pendingY != 0.0 || outAccX != 0.0 || outAccY != 0.0;
    }

    public void submit(int dx, int dy) {
        if (dx == 0 && dy == 0) return;
        if (hz <= 0) {
            net.sendMove(dx, dy);
            return;
        }
        synchronized (lock) {
            if (stopped) return;
            long now = System.nanoTime();
            // 1px/2px 的小位移拆分反而增加延迟，直接发
            if (Math.abs(dx) <= 2 && Math.abs(dy) <= 2
                    && Math.abs(pendingX) < 1.0 && Math.abs(pendingY) < 1.0) {
                net.sendMove(dx, dy);
                return;
            }
            if (lastSubmitNs > 0) {
                long dt = now - lastSubmitNs;
                if (dt >= 1_000_000L && dt <= 100_000_000L) {
                    avgIntervalNs = (avgIntervalNs * 3 + dt) / 4;
                    if (avgIntervalNs < 4_000_000L) avgIntervalNs = 4_000_000L;
                    if (avgIntervalNs > 33_000_000L) avgIntervalNs = 33_000_000L;
                }
            }
            lastSubmitNs = now;
            boolean wasIdle = !hasWorkLocked();
            pendingX += dx;
            pendingY += dy;
            if (wasIdle) lastTickNs = now;
            if (!started) {
                started = true;
                worker = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        loop();
                    }
                }, "mkb-move-pump");
                worker.setDaemon(true);
                worker.start();
            }
            lock.notifyAll();
        }
    }

    public void stop() {
        synchronized (lock) {
            stopped = true;
            pendingX = pendingY = 0;
            outAccX = outAccY = 0;
            lock.notifyAll();
        }
    }

    private void loop() {
        final long periodNs = Math.max(1_000_000L, 1_000_000_000L / hz);
        while (true) {
            synchronized (lock) {
                while (!stopped && !hasWorkLocked()) {
                    try {
                        lock.wait();
                    } catch (InterruptedException ignored) {
                        return;
                    }
                }
                if (stopped) return;
                long now = System.nanoTime();
                long target = lastTickNs + periodNs;
                long waitNs = target - now;
                if (waitNs > 200_000L) {
                    try {
                        lock.wait(waitNs / 1_000_000L, (int) (waitNs % 1_000_000L));
                    } catch (InterruptedException ignored) {
                        return;
                    }
                    continue;
                }
                long dt = Math.max(periodNs, now - lastTickNs);
                lastTickNs = now;
                double alpha = (double) dt / Math.max(periodNs, avgIntervalNs);
                if (alpha > 1.0) alpha = 1.0;
                double stepX = pendingX * alpha;
                double stepY = pendingY * alpha;
                pendingX -= stepX;
                pendingY -= stepY;
                outAccX += stepX;
                outAccY += stepY;
                int ix = (int) (outAccX >= 0 ? Math.floor(outAccX) : Math.ceil(outAccX));
                int iy = (int) (outAccY >= 0 ? Math.floor(outAccY) : Math.ceil(outAccY));
                outAccX -= ix;
                outAccY -= iy;

                long idleNs = now - lastSubmitNs;
                if (idleNs > Math.max(avgIntervalNs * 2, 25_000_000L)) {
                    // 手指停下：把剩余位移一次性发完；随后线程进入无限等待，直到下次输入或 stop
                    outAccX += pendingX;
                    outAccY += pendingY;
                    pendingX = pendingY = 0;
                    int fx = (int) (outAccX >= 0 ? Math.floor(outAccX + 0.5) : Math.ceil(outAccX - 0.5));
                    int fy = (int) (outAccY >= 0 ? Math.floor(outAccY + 0.5) : Math.ceil(outAccY - 0.5));
                    outAccX = outAccY = 0;
                    ix += fx;
                    iy += fy;
                }
                if (stopped) return;
                if (ix != 0 || iy != 0) net.sendMove(ix, iy);
            }
        }
    }
}