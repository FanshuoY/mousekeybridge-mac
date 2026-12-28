package com.fanshuo.mkbair;

import java.nio.charset.StandardCharsets;

/**
 * MKB1 协议（UDP，端口 45678，小端）。
 * 包头 12 字节：魔数 "MKB1"(4) + 版本 0x01(1) + 类型(1) + seq uint16(2) + 保留 uint32(4，固定 0，兼容旧协议)。
 */
public class Proto {
    public static final int PORT_DEFAULT = 45678;
    public static final byte[] MAGIC = {'M', 'K', 'B', '1'};
    public static final int VER = 1;
    public static final int HEADER_LEN = 12;

    public static final int T_HELLO = 0x01;      // payload: 设备名 UTF-8
    public static final int T_HELLO_ACK = 0x81;  // payload: result(0=通过,1=拒绝)
    public static final int T_MOVE = 0x02;       // payload: dx int16, dy int16
    public static final int T_BTN = 0x03;        // payload: button(0左/1右/2中), state(0抬/1按)
    public static final int T_SCROLL = 0x04;     // payload: delta int8, 正=上滚
    public static final int T_HEARTBEAT = 0x05;
    public static final int T_DISCOVER = 0x06;   // token=0, 广播
    public static final int T_ANNOUNCE = 0x07;   // token=0, payload: 设备名 UTF-8
    public static final int T_GESTURE = 0x08;    // payload: gid uint8（系统手势，Mac 端注入快捷键/打开启动台）
    public static final int T_SYSINFO = 0x09;    // payload: Mac 硬件状态 v2（固定 552 字节，见 SysInfo）
    public static final int T_PHYS_POINTER = 0x0A; // 无负载；Mac 检测到物理鼠标/触控板活动（Mac 1.13.3+，1.2s 节流）
    public static final int T_TEXT = 0x0B;       // 输入框全文快照分片（Mac 1.15.0+）
    public static final int T_TEXT_ACK = 0x0C;   // Mac 确认已收齐某个快照修订（payload: sessionId u32, revision u32）
    public static final int T_KEY = 0x0D;        // 远程按键（Mac 1.15.1+）：payload: keyCode u8
    public static final int KEY_BACKSPACE = 1;   // Mac 删除键（退格）
    public static final int KEY_RETURN = 2;      // Mac 回车键

    // T_TEXT：payload 固定 18 字节前缀 + UTF-8 分片
    // ver(1)=1, flags(1)=0, chunkIndex u16, chunkCount u16, sessionId u32, revision u32, totalBytes u32
    public static final int TEXT_VER = 1;
    public static final int TEXT_PREFIX_LEN = 18;
    public static final int TEXT_CHUNK_MAX = 900;
    public static final int TEXT_MAX_UTF8 = 8000;
    public static final int TEXT_MAX_CHUNKS = 64;

    // T_GESTURE 的 gid
    public static final int G_MISSION_CONTROL = 1; // 调度中心（三指上滑）
    public static final int G_APP_EXPOSE = 2;      // 显示应用窗口 / App Exposé（三指下滑）
    public static final int G_SPACE_LEFT = 3;      // 切换到左侧桌面/全屏应用（三指右滑）
    public static final int G_SPACE_RIGHT = 4;     // 切换到右侧桌面/全屏应用（三指左滑）
    public static final int G_LAUNCHPAD = 5;       // 启动台（四指上滑）
    public static final int G_SHOW_DESKTOP = 6;    // 显示桌面（四指下滑）
    public static final int G_STAGE_MANAGER = 7;   // 台前调度（侧边单指横滑）
    public static final int G_CUSTOM_SHORTCUT = 8; // 四指轻点（Mac 端自定义快捷键，默认 Cmd+Q；原五指/三指）

    /** 把 12 字节 MKB1 头直接写入目标数组（从 offset 0 开始），不创建临时对象。 */
    public static void writeHeader(byte[] out, int type, int seq, int token) {
        out[0] = (byte) 'M';
        out[1] = (byte) 'K';
        out[2] = (byte) 'B';
        out[3] = (byte) '1';
        out[4] = (byte) VER;
        out[5] = (byte) type;
        out[6] = (byte) (seq & 0xff);
        out[7] = (byte) ((seq >>> 8) & 0xff);
        out[8] = (byte) (token & 0xff);
        out[9] = (byte) ((token >>> 8) & 0xff);
        out[10] = (byte) ((token >>> 16) & 0xff);
        out[11] = (byte) ((token >>> 24) & 0xff);
    }

    /** 原地更新已打包好的报文 seq 字段。 */
    public static void writeSeq(byte[] out, int seq) {
        out[6] = (byte) (seq & 0xff);
        out[7] = (byte) ((seq >>> 8) & 0xff);
    }

    public static byte[] header(int type, int seq, int token) {
        byte[] out = new byte[HEADER_LEN];
        writeHeader(out, type, seq, token);
        return out;
    }

    private static byte[] withTextPayload(int type, int seq, int token, String text) {
        byte[] payload = (text == null ? "" : text).getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[HEADER_LEN + payload.length];
        writeHeader(out, type, seq, token);
        System.arraycopy(payload, 0, out, HEADER_LEN, payload.length);
        return out;
    }

    public static byte[] hello(int seq, int token, String name) {
        return withTextPayload(T_HELLO, seq, token, name);
    }

    public static byte[] announce(int seq, String name) {
        return withTextPayload(T_ANNOUNCE, seq, 0, name);
    }

    public static byte[] move(int seq, int token, int dx, int dy) {
        short sx = (short) clamp16(dx);
        short sy = (short) clamp16(dy);
        byte[] out = new byte[HEADER_LEN + 4];
        writeHeader(out, T_MOVE, seq, token);
        out[12] = (byte) (sx & 0xff);
        out[13] = (byte) ((sx >>> 8) & 0xff);
        out[14] = (byte) (sy & 0xff);
        out[15] = (byte) ((sy >>> 8) & 0xff);
        return out;
    }

    public static byte[] btn(int seq, int token, int button, boolean down) {
        byte[] out = new byte[HEADER_LEN + 2];
        writeHeader(out, T_BTN, seq, token);
        out[12] = (byte) button;
        out[13] = (byte) (down ? 1 : 0);
        return out;
    }

    public static byte[] scroll(int seq, int token, int delta) {
        if (delta > 127) delta = 127;
        if (delta < -127) delta = -127;
        byte[] out = new byte[HEADER_LEN + 1];
        writeHeader(out, T_SCROLL, seq, token);
        out[12] = (byte) delta;
        return out;
    }

    public static byte[] gesture(int seq, int token, int gid) {
        byte[] out = new byte[HEADER_LEN + 1];
        writeHeader(out, T_GESTURE, seq, token);
        out[12] = (byte) gid;
        return out;
    }

    public static byte[] heartbeat(int seq, int token) {
        return header(T_HEARTBEAT, seq, token);
    }

    public static byte[] key(int seq, int token, int keyCode) {
        byte[] out = new byte[HEADER_LEN + 1];
        writeHeader(out, T_KEY, seq, token);
        out[12] = (byte) keyCode;
        return out;
    }

    public static byte[] textChunk(int seq, int token, int sessionId, int revision,
                                   int chunkIndex, int chunkCount, int totalBytes,
                                   byte[] data, int off, int len) {
        byte[] out = new byte[HEADER_LEN + TEXT_PREFIX_LEN + len];
        writeHeader(out, T_TEXT, seq, token);
        int p = HEADER_LEN;
        out[p] = (byte) TEXT_VER;
        out[p + 1] = 0; // flags
        out[p + 2] = (byte) (chunkIndex & 0xff);
        out[p + 3] = (byte) ((chunkIndex >>> 8) & 0xff);
        out[p + 4] = (byte) (chunkCount & 0xff);
        out[p + 5] = (byte) ((chunkCount >>> 8) & 0xff);
        writeU32(out, p + 6, sessionId);
        writeU32(out, p + 10, revision);
        writeU32(out, p + 14, totalBytes);
        if (len > 0 && data != null) System.arraycopy(data, off, out, p + TEXT_PREFIX_LEN, len);
        return out;
    }

    public static void writeU32(byte[] out, int off, int v) {
        out[off] = (byte) (v & 0xff);
        out[off + 1] = (byte) ((v >>> 8) & 0xff);
        out[off + 2] = (byte) ((v >>> 16) & 0xff);
        out[off + 3] = (byte) ((v >>> 24) & 0xff);
    }

    public static byte[] discover(int seq) {
        return header(T_DISCOVER, seq, 0);
    }

    public static int clamp16(int v) {
        return v > 32767 ? 32767 : (v < -32768 ? -32768 : v);
    }

    public static int u16(byte[] d, int off) {
        return (d[off] & 0xff) | ((d[off + 1] & 0xff) << 8);
    }

    public static int i32(byte[] d, int off) {
        return (d[off] & 0xff) | ((d[off + 1] & 0xff) << 8)
                | ((d[off + 2] & 0xff) << 16) | ((d[off + 3] & 0xff) << 24);
    }

    public static String payloadString(byte[] d, int off, int len) {
        if (len <= off) return "";
        return new String(d, off, len - off, StandardCharsets.UTF_8);
    }
}