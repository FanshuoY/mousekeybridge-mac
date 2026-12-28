package com.fanshuo.mkbair;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;

/** UDP 发送端（安卓侧）：连接、心跳、自动扫描、发送 MOVE/BTN/SCROLL。 */
public class Net {
    public static final int STATE_DISCONNECTED = 0;
    public static final int STATE_CONNECTING = 1;
    public static final int STATE_CONNECTED = 2;

    public interface Listener {
        void onNetState(int state, String detail);

        void onScanResult(String name, String ip);

        void onScanFinished();

        void onSysInfo(SysInfo info);

        void onPhysicalPointerActivity();

        void onTextAck(int sessionId, int revision);
    }

    private static final int CTRL_QUEUE_MAX = 256;
    private static final int MOVE_QUEUE_MAX = 24;

    private static final class Target {
        final InetAddress addr;
        final int port;
        final int session;

        Target(InetAddress addr, int port, int session) {
            this.addr = addr;
            this.port = port;
            this.session = session;
        }
    }

    private static Net sInst;

    public static synchronized Net get(Context c) {
        if (sInst == null) sInst = new Net(c.getApplicationContext());
        return sInst;
    }

    private final String myName;
    private final DatagramSocket sock;
    private volatile InetAddress broadcastAddr;
    private final Object stateLock = new Object();
    private final Object sendLock = new Object();
    private final Object ctrlLock = new Object();
    private final ArrayDeque<byte[]> ctrlQ = new ArrayDeque<>();
    private final ArrayDeque<byte[]> moveQ = new ArrayDeque<>();
    private final DatagramPacket sendPacket = new DatagramPacket(new byte[1200], 1200);
    private final DatagramPacket recvReplyPacket = new DatagramPacket(new byte[512], 512);
    private final DatagramPacket ctrlPacket = new DatagramPacket(new byte[Proto.HEADER_LEN], Proto.HEADER_LEN);
    private final byte[] recvBuf = new byte[1024];
    private final DatagramPacket recvPacket = new DatagramPacket(recvBuf, recvBuf.length);
    private final byte[] discoverBuf = new byte[Proto.HEADER_LEN];
    private final Thread sendThread;
    private final Thread recvThread;
    private final Thread ctrlThread;
    private final boolean running = true;

    private volatile int state = STATE_DISCONNECTED;
    private volatile String detail = "未连接";
    private volatile Target target;
    private int sessionCounter;
    private volatile long lastRecvMs;
    private volatile long connectStartMs;
    private volatile long lastHelloMs;
    private volatile long lastHeartbeatMs;
    private volatile long scanUntil;
    private volatile long lastDiscoverMs;
    private volatile Listener listener;
    private volatile boolean ctrlDirty;
    private int seq = 1;

    private Net(Context app) {
        String model = Build.MODEL == null ? "Android" : Build.MODEL;
        myName = "MKB Air " + model;

        DatagramSocket s = null;
        try {
            s = new DatagramSocket(null);
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(Proto.PORT_DEFAULT));
        } catch (Exception e) {
            try {
                if (s != null) s.close();
                s = new DatagramSocket(0);
                s.setReuseAddress(true);
            } catch (Exception e2) {
                s = null;
            }
        }
        sock = s;
        if (sock != null) {
            try {
                sock.setBroadcast(true);
            } catch (Exception ignored) {
            }
        }
        try {
            broadcastAddr = InetAddress.getByName("255.255.255.255");
        } catch (Exception ignored) {
        }

        sendThread = new Thread(new Runnable() {
            @Override
            public void run() {
                sendLoop();
            }
        }, "mkb-send");
        sendThread.setDaemon(true);
        sendThread.start();

        recvThread = new Thread(new Runnable() {
            @Override
            public void run() {
                recvLoop();
            }
        }, "mkb-recv");
        recvThread.setDaemon(true);
        recvThread.start();

        ctrlThread = new Thread(new Runnable() {
            @Override
            public void run() {
                ctrlLoop();
            }
        }, "mkb-ctrl");
        ctrlThread.setDaemon(true);
        ctrlThread.start();
    }

    public synchronized void setListener(Listener l) {
        listener = l;
    }

    /** 仅当当前 listener 仍是该对象时才清空，避免旧 Activity 销毁时误清新建 Activity 的 listener。 */
    public synchronized void clearListener(Listener expected) {
        if (listener == expected) listener = null;
    }

    public int getState() {
        return state;
    }

    public String getDetail() {
        return detail;
    }

    private synchronized int nextSeq() {
        seq = (seq + 1) & 0xffff;
        if (seq == 0) seq = 1;
        return seq;
    }

    private void notifyStateLocked(int st, String msg) {
        detail = msg;
        Listener l = listener;
        if (l != null) {
            try {
                l.onNetState(st, msg);
            } catch (Throwable ignored) {
            }
        }
    }

    private void notifyScanResult(String name, String ip) {
        Listener l = listener;
        if (l != null) {
            try {
                l.onScanResult(name, ip);
            } catch (Throwable ignored) {
            }
        }
    }

    private void notifyScanFinished() {
        Listener l = listener;
        if (l != null) {
            try {
                l.onScanFinished();
            } catch (Throwable ignored) {
            }
        }
    }

    private void enqueueCtrl(byte[] p) {
        synchronized (sendLock) {
            if (ctrlQ.size() >= CTRL_QUEUE_MAX) ctrlQ.pollFirst();
            ctrlQ.addLast(p);
            sendLock.notifyAll();
        }
    }

    private void enqueueMove(byte[] p) {
        synchronized (sendLock) {
            // 防积压：MOVE 队列拥堵时丢弃新的 MOVE；控制包在独立队列中不受影响。
            if (moveQ.size() >= MOVE_QUEUE_MAX) return;
            moveQ.addLast(p);
            sendLock.notifyAll();
        }
    }

    private void clearSendQueues() {
        synchronized (sendLock) {
            ctrlQ.clear();
            moveQ.clear();
            sendLock.notifyAll();
        }
    }

    private void wakeCtrl() {
        synchronized (ctrlLock) {
            ctrlDirty = true;
            ctrlLock.notifyAll();
        }
    }

    public void connect(String ip, int port) {
        String err = null;
        InetAddress addr = null;
        if (sock == null) {
            err = "UDP 套接字不可用";
        } else if (port <= 0 || port > 65535) {
            err = "端口无效";
        } else {
            try {
                addr = InetAddress.getByName(ip);
            } catch (Exception e) {
                err = "IP 地址无效";
            }
        }
        long now = SystemClock.elapsedRealtime();
        synchronized (stateLock) {
            sessionCounter++;
            clearSendQueues();
            lastHelloMs = 0;
            lastRecvMs = 0;
            lastHeartbeatMs = 0;
            connectStartMs = now;
            if (err != null) {
                target = null;
                state = STATE_DISCONNECTED;
                notifyStateLocked(STATE_DISCONNECTED, err);
            } else {
                Target t = new Target(addr, port, sessionCounter);
                target = t;
                state = STATE_CONNECTING;
                notifyStateLocked(STATE_CONNECTING, "正在连接 " + ip + ":" + port + " …");
            }
        }
        wakeCtrl();
    }

    public void disconnect() {
        synchronized (stateLock) {
            boolean was = state != STATE_DISCONNECTED || target != null;
            sessionCounter++;
            target = null;
            state = STATE_DISCONNECTED;
            lastRecvMs = 0;
            connectStartMs = 0;
            lastHelloMs = 0;
            lastHeartbeatMs = 0;
            clearSendQueues();
            if (was) notifyStateLocked(STATE_DISCONNECTED, "已断开");
        }
        wakeCtrl();
    }

    public void scan() {
        long now = SystemClock.elapsedRealtime();
        synchronized (stateLock) {
            scanUntil = now + 3000;
            lastDiscoverMs = 0;
        }
        wakeCtrl();
    }

    public void sendMove(int dx, int dy) {
        if (state != STATE_CONNECTED) return;
        if (dx == 0 && dy == 0) return;
        enqueueMove(Proto.move(nextSeq(), 0, Proto.clamp16(dx), Proto.clamp16(dy)));
    }

    public void sendBtn(int button, boolean down) {
        if (state != STATE_CONNECTED) return;
        int s = nextSeq();
        byte[] p = Proto.btn(s, 0, button, down);
        enqueueCtrl(p);
        enqueueCtrl(p);
        enqueueCtrl(p);
    }

    public void sendScroll(int delta) {
        if (state != STATE_CONNECTED) return;
        if (delta == 0) return;
        enqueueCtrl(Proto.scroll(nextSeq(), 0, delta));
    }

    public void sendGesture(int gid) {
        if (state != STATE_CONNECTED) return;
        int s = nextSeq();
        byte[] p = Proto.gesture(s, 0, gid);
        enqueueCtrl(p);
        enqueueCtrl(p);
    }

    /** 发送一个远程编辑按键（Backspace / Return）；同 seq 连发两次，Mac 按序号去重。 */
    public void sendKey(int keyCode) {
        if (state != STATE_CONNECTED) return;
        int s = nextSeq();
        byte[] p = Proto.key(s, 0, keyCode);
        enqueueCtrl(p);
        enqueueCtrl(p);
    }

    /** 发送一次输入框全文快照（按 UTF-8 分片）。未收到 ACK 时由调用方用相同 sessionId/revision 重发。 */
    public boolean sendTextSnapshot(int sessionId, int revision, String text) {
        if (state != STATE_CONNECTED) return false;
        byte[] bytes = (text == null ? "" : text).getBytes(StandardCharsets.UTF_8);
        return sendTextSnapshotUtf8(sessionId, revision, bytes);
    }

    /** 已编码 UTF-8 的文本快照发送入口：批量入队，重发时无需重复编码。 */
    public boolean sendTextSnapshotUtf8(int sessionId, int revision, byte[] bytes) {
        if (state != STATE_CONNECTED) return false;
        if (bytes == null) bytes = new byte[0];
        if (bytes.length > Proto.TEXT_MAX_UTF8) return false;
        int chunkCount = Math.max(1, (bytes.length + Proto.TEXT_CHUNK_MAX - 1) / Proto.TEXT_CHUNK_MAX);
        if (chunkCount > Proto.TEXT_MAX_CHUNKS) return false;
        // 先在锁外生成全部分片（nextSeq 与其它发送入口保持相同加锁顺序），再一次性入队
        byte[][] packets = new byte[chunkCount][];
        for (int i = 0; i < chunkCount; i++) {
            int off = i * Proto.TEXT_CHUNK_MAX;
            int len = Math.min(Proto.TEXT_CHUNK_MAX, bytes.length - off);
            if (len < 0) len = 0;
            packets[i] = Proto.textChunk(nextSeq(), 0, sessionId, revision,
                    i, chunkCount, bytes.length, bytes, off, len);
        }
        synchronized (sendLock) {
            // 同一快照的全部分片一次入队，避免中间插入其它控制包导致乱序到达
            for (int i = 0; i < chunkCount; i++) {
                if (ctrlQ.size() >= CTRL_QUEUE_MAX) ctrlQ.pollFirst();
                ctrlQ.addLast(packets[i]);
            }
            sendLock.notifyAll();
        }
        return true;
    }

    private void sendLoop() {
        byte[] p = null;
        InetAddress dstAddr = null;
        int dstPort = 0;
        while (running) {
            synchronized (sendLock) {
                while (running) {
                    p = null;
                    dstAddr = null;
                    int st = state;
                    Target t = target;
                    if (st == STATE_CONNECTING && t != null) {
                        // 连接中只发送 HELLO；丢弃其它残留控制包和 MOVE
                        while (!ctrlQ.isEmpty()) {
                            byte[] q = ctrlQ.pollFirst();
                            if ((q[5] & 0xff) == Proto.T_HELLO) {
                                p = q;
                                dstAddr = t.addr;
                                dstPort = t.port;
                                break;
                            }
                        }
                        moveQ.clear();
                    } else if (st == STATE_CONNECTED && t != null) {
                        while (!ctrlQ.isEmpty()) {
                            byte[] q = ctrlQ.pollFirst();
                            if ((q[5] & 0xff) == Proto.T_HELLO) continue;
                            p = q;
                            dstAddr = t.addr;
                            dstPort = t.port;
                            break;
                        }
                        if (p == null && !moveQ.isEmpty()) {
                            p = moveQ.pollFirst();
                            dstAddr = t.addr;
                            dstPort = t.port;
                        }
                    } else {
                        ctrlQ.clear();
                        moveQ.clear();
                    }
                    if (p != null) break;
                    try {
                        sendLock.wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
            if (!running || p == null || dstAddr == null) continue;
            try {
                sendPacket.setData(p);
                sendPacket.setAddress(dstAddr);
                sendPacket.setPort(dstPort);
                sock.send(sendPacket);
            } catch (IOException e) {
                // 发送失败不致命，等下一包
                try {
                    Thread.sleep(10);
                } catch (InterruptedException ignored) {
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void sendDirect(byte[] p, InetAddress addr, int port, DatagramPacket dp) {
        if (sock == null || addr == null || dp == null) return;
        try {
            dp.setData(p);
            dp.setAddress(addr);
            dp.setPort(port);
            sock.send(dp);
        } catch (Exception ignored) {
        }
    }

    private void broadcastDiscover() {
        if (sock == null) return;
        InetAddress bc = broadcastAddr;
        if (bc == null) return;
        try {
            Proto.writeHeader(discoverBuf, Proto.T_DISCOVER, nextSeq(), 0);
            sendDirect(discoverBuf, bc, Proto.PORT_DEFAULT, ctrlPacket);
        } catch (Exception ignored) {
        }
    }

    private void recvLoop() {
        if (sock == null) return;
        while (running) {
            try {
                sock.receive(recvPacket);
            } catch (IOException e) {
                if (!running) break;
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ignored) {
                    break;
                }
                continue;
            } catch (Throwable t) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ignored) {
                    break;
                }
                continue;
            }
            try {
                byte[] d = recvPacket.getData();
                int len = recvPacket.getLength();
                if (len < Proto.HEADER_LEN) continue;
                if (d[0] != 'M' || d[1] != 'K' || d[2] != 'B' || d[3] != '1') continue;
                if ((d[4] & 0xff) != Proto.VER) continue;
                int type = d[5] & 0xff;
                int ptok = Proto.i32(d, 8);
                handlePacket(type, ptok, d, len, recvPacket);
            } catch (Throwable ignored) {
            }
        }
    }

    private boolean isFromTarget(DatagramPacket p, boolean needConnected) {
        Target t = target;
        if (t == null || p.getPort() != t.port || !p.getAddress().equals(t.addr)) return false;
        return !needConnected || state == STATE_CONNECTED;
    }

    private void handlePacket(int type, int ptok, byte[] d, int len, DatagramPacket p) {
        switch (type) {
            case Proto.T_DISCOVER:
                if (ptok == 0 && len == Proto.HEADER_LEN) {
                    sendDirect(Proto.announce(nextSeq(), myName), p.getAddress(), p.getPort(), recvReplyPacket);
                }
                break;
            case Proto.T_ANNOUNCE:
                if (ptok == 0 && scanUntil > 0) {
                    String name = Proto.payloadString(d, Proto.HEADER_LEN, len);
                    if (name.length() > 0 && !name.equals(myName)) {
                        notifyScanResult(name, p.getAddress().getHostAddress());
                    }
                }
                break;
            case Proto.T_HELLO_ACK: {
                boolean wake = false;
                synchronized (stateLock) {
                    Target t = target;
                    if (t != null && p.getPort() == t.port && p.getAddress().equals(t.addr)) {
                        if (state == STATE_CONNECTING) {
                            int res = len > Proto.HEADER_LEN ? (d[Proto.HEADER_LEN] & 0xff) : 1;
                            if (res == 0) {
                                state = STATE_CONNECTED;
                                lastRecvMs = SystemClock.elapsedRealtime();
                                lastHeartbeatMs = 0;
                                notifyStateLocked(STATE_CONNECTED,
                                        "已连接 " + t.addr.getHostAddress() + ":" + t.port);
                            } else {
                                sessionCounter++;
                                target = null;
                                state = STATE_DISCONNECTED;
                                lastRecvMs = 0;
                                connectStartMs = 0;
                                lastHelloMs = 0;
                                lastHeartbeatMs = 0;
                                clearSendQueues();
                                notifyStateLocked(STATE_DISCONNECTED,
                                        "Mac 端拒绝连接（请确认双端都是新版）");
                            }
                            wake = true;
                        } else if (state == STATE_CONNECTED && len > Proto.HEADER_LEN
                                && (d[Proto.HEADER_LEN] & 0xff) == 0) {
                            lastRecvMs = SystemClock.elapsedRealtime();
                        }
                    }
                }
                if (wake) wakeCtrl();
                break;
            }
            case Proto.T_HEARTBEAT: {
                if (isFromTarget(p, true)) {
                    lastRecvMs = SystemClock.elapsedRealtime();
                }
                break;
            }
            case Proto.T_SYSINFO: {
                if (!isFromTarget(p, true)) break;
                SysInfo info = SysInfo.parse(d, Proto.HEADER_LEN, len);
                if (info == null) break;
                boolean ok = false;
                synchronized (stateLock) {
                    if (isFromTarget(p, true)) {
                        lastRecvMs = SystemClock.elapsedRealtime();
                        ok = true;
                    }
                }
                if (ok) {
                    Listener l = listener;
                    if (l != null) {
                        try { l.onSysInfo(info); } catch (Throwable ignored) { }
                    }
                }
                break;
            }
            case Proto.T_PHYS_POINTER: {
                if (!isFromTarget(p, true)) break;
                boolean ok = false;
                synchronized (stateLock) {
                    if (isFromTarget(p, true)) {
                        lastRecvMs = SystemClock.elapsedRealtime();
                        ok = true;
                    }
                }
                if (ok) {
                    Listener l = listener;
                    if (l != null) {
                        try { l.onPhysicalPointerActivity(); } catch (Throwable ignored) { }
                    }
                }
                break;
            }
            case Proto.T_TEXT_ACK: {
                if (!isFromTarget(p, true)) break;
                if (len < Proto.HEADER_LEN + 8) break;
                int sid = Proto.i32(d, Proto.HEADER_LEN);
                int rev = Proto.i32(d, Proto.HEADER_LEN + 4);
                synchronized (stateLock) {
                    if (isFromTarget(p, true)) lastRecvMs = SystemClock.elapsedRealtime();
                }
                Listener l = listener;
                if (l != null) {
                    try { l.onTextAck(sid, rev); } catch (Throwable ignored) { }
                }
                break;
            }
            default:
                break;
        }
    }

    private void ctrlLoop() {
        while (running) {
            long waitMs = 0; // 0 表示空闲时无限等待，避免空转唤醒
            try {
                long now = SystemClock.elapsedRealtime();
                int st;
                Target t;
                long connStart;
                long lastHello;
                long lastHb;
                long lastRecv;
                synchronized (stateLock) {
                    st = state;
                    t = target;
                    connStart = connectStartMs;
                    lastHello = lastHelloMs;
                    lastHb = lastHeartbeatMs;
                    lastRecv = lastRecvMs;
                }
                if (st == STATE_CONNECTING && t != null) {
                    if (lastHello == 0 || now - lastHello >= 450) {
                        lastHelloMs = now;
                        enqueueCtrl(Proto.hello(nextSeq(), 0, myName));
                        waitMs = 450;
                    } else {
                        waitMs = Math.max(1, 450 - (now - lastHello));
                    }
                    if (connStart > 0 && now - connStart > 5000) {
                        synchronized (stateLock) {
                            if (state == STATE_CONNECTING && target == t) {
                                sessionCounter++;
                                target = null;
                                state = STATE_DISCONNECTED;
                                connectStartMs = 0;
                                lastHelloMs = 0;
                                lastRecvMs = 0;
                                lastHeartbeatMs = 0;
                                clearSendQueues();
                                notifyStateLocked(STATE_DISCONNECTED,
                                        "连接超时：请检查 IP 以及 Mac 端防火墙是否放行 UDP 45678");
                            }
                        }
                        continue;
                    }
                    if (connStart > 0) {
                        long untilTimeout = 5000 - (now - connStart);
                        if (untilTimeout < waitMs) waitMs = Math.max(1, untilTimeout);
                    }
                } else if (st == STATE_CONNECTED && t != null) {
                    if (lastHb == 0 || now - lastHb >= 1000) {
                        lastHeartbeatMs = now;
                        enqueueCtrl(Proto.heartbeat(nextSeq(), 0));
                        waitMs = 1000;
                    } else {
                        waitMs = Math.max(1, 1000 - (now - lastHb));
                    }
                    long sinceRecv = now - lastRecv;
                    if (lastRecv > 0 && sinceRecv > 3000) {
                        // 意外断线：自动重连一次（5 秒内连不上再判定断开）
                        synchronized (stateLock) {
                            if (state == STATE_CONNECTED && target == t) {
                                Target nt = new Target(t.addr, t.port, ++sessionCounter);
                                target = nt;
                                state = STATE_CONNECTING;
                                connectStartMs = SystemClock.elapsedRealtime();
                                lastHelloMs = 0;
                                lastHeartbeatMs = 0;
                                lastRecvMs = 0;
                                clearSendQueues();
                                notifyStateLocked(STATE_CONNECTING, "连接断开，正在自动重连…");
                            }
                        }
                        continue;
                    } else if (lastRecv > 0) {
                        long untilTimeout = 3000 - sinceRecv;
                        if (untilTimeout < waitMs) waitMs = Math.max(1, untilTimeout);
                    }
                } else {
                    waitMs = 0;
                }

                long su = scanUntil;
                if (su > 0) {
                    if (now >= su) {
                        boolean finished = false;
                        synchronized (stateLock) {
                            if (scanUntil == su) {
                                scanUntil = 0;
                                finished = true;
                            }
                        }
                        if (finished) notifyScanFinished();
                        continue;
                    }
                    if (lastDiscoverMs == 0 || now - lastDiscoverMs >= 700) {
                        lastDiscoverMs = now;
                        broadcastDiscover();
                    }
                    long nextDisc = 700 - (now - lastDiscoverMs);
                    long untilScan = su - now;
                    long scanWait = Math.max(1, Math.min(Math.max(1, nextDisc), untilScan));
                    if (waitMs == 0 || scanWait < waitMs) waitMs = scanWait;
                }

                synchronized (ctrlLock) {
                    if (ctrlDirty) {
                        ctrlDirty = false;
                        continue;
                    }
                    ctrlLock.wait(waitMs);
                    ctrlDirty = false;
                }
            } catch (InterruptedException ignored) {
            } catch (Throwable t) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ignored2) {
                }
            }
        }
    }
}