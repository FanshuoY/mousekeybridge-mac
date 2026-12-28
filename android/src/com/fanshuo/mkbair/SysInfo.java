package com.fanshuo.mkbair;

import android.os.SystemClock;

import java.nio.charset.StandardCharsets;

/**
 * Mac 端推送的硬件状态（T_SYSINFO 负载，协议版本 2，固定 552 字节）：
 * 24 字节基础字段 + 64 字节系统盘卷名 + 72 字节 ext1 + 12 字节 ext2 + 16 字节 ext3(GPU)
 * + 168 字节 ext4(进程列表) + 196 字节 ext5(硬件品牌型号)。
 * 不兼容旧版状态包；旧包直接返回 null。
 */
public class SysInfo {
    public static final int BASE_VERSION = 2;
    public static final int BASE_LEN = 24;
    public static final int DISK_NAME_MAX_BYTES = 64;
    public static final int EXT_OFFSET = BASE_LEN + DISK_NAME_MAX_BYTES; // 88
    public static final int EXT_VERSION = 1;
    public static final int EXT_LEN = 72;
    public static final int HOSTNAME_MAX_BYTES = 48;
    public static final int EXT2_OFFSET = EXT_OFFSET + EXT_LEN; // 160
    public static final int EXT2_VERSION = 1;
    public static final int EXT2_LEN = 12;
    public static final int EXT3_OFFSET = EXT2_OFFSET + EXT2_LEN; // 172
    public static final int EXT3_VERSION = 1;
    public static final int EXT3_LEN = 16;
    public static final int EXT4_OFFSET = EXT3_OFFSET + EXT3_LEN; // 188
    public static final int EXT4_VERSION = 1;
    public static final int EXT4_MAX_PROCS = 5;
    public static final int PROC_NAME_MAX_BYTES = 24;
    public static final int PROC_ENTRY_LEN = 32; // 名称 24 + CPU x10 4 + 内存 MB 4
    public static final int EXT4_LEN = 8 + EXT4_MAX_PROCS * PROC_ENTRY_LEN; // 168
    public static final int EXT5_OFFSET = EXT4_OFFSET + EXT4_LEN; // 356
    public static final int EXT5_VERSION = 1;
    public static final int HW_NAME_MAX_BYTES = 48;
    public static final int EXT5_LEN = 4 + 4 * HW_NAME_MAX_BYTES; // 196
    public static final int PAYLOAD_LEN = EXT5_OFFSET + EXT5_LEN; // 552

    public static class ProcInfo {
        public String name = "";
        public float cpuPct;
        public long memMB;
    }

    public float cpuPct;       // 0–100
    public int cpuCores;
    public long memUsedMB;
    public long memTotalMB;
    public long diskUsedMB;
    public long diskTotalMB;
    public float load1;
    public String diskName = ""; // 系统盘卷名（如 Macintosh HD）

    // ext1：交换空间、磁盘读写、运行时间、主机名
    public boolean hasExt;
    public long swapUsedMB;
    public long swapTotalMB;
    public long diskReadKBps;
    public long diskWriteKBps;
    public long uptimeSec;
    public String hostName = "";

    // ext2：压缩内存、内存压力等级
    public boolean hasExt2;
    public long compressedMB;
    public int memPressureLevel; // 1 正常 / 2 警告 / 4 严重 / 0 未知

    // ext3：GPU
    public boolean hasExt3;
    public long gpuUtilX10 = -1; // 0..1000；-1 表示驱动未提供
    public long gpuVramUsedMB;
    public long gpuVramTotalMB;

    // ext4：进程列表（按 CPU 降序，同名进程已合并）
    public boolean hasExt4;
    public ProcInfo[] processes = new ProcInfo[0];

    // ext5：硬件品牌与型号（Mac 已清洗，空字符串表示未读到）
    public boolean hasExt5;
    public String cpuModel = "";
    public String gpuModel = "";
    public String memModel = "";
    public String diskModel = "";

    public long receivedAtMs;     // elapsedRealtime，用于判断数据新鲜度
    public long receivedAtWallMs; // 墙钟时间，用于显示更新时间

    public static SysInfo parse(byte[] d, int off, int len) {
        if (d == null || off < 0 || len - off < PAYLOAD_LEN || off + PAYLOAD_LEN > d.length) return null;
        int ver = d[off] & 0xff;
        if (ver != BASE_VERSION) return null;
        SysInfo s = new SysInfo();
        s.cpuCores = d[off + 1] & 0xff;
        int cpuX10 = u16(d, off + 2);
        s.cpuPct = Math.max(0f, Math.min(100f, cpuX10 / 10f));
        s.memUsedMB = u32(d, off + 4);
        s.memTotalMB = u32(d, off + 8);
        s.diskUsedMB = u32(d, off + 12);
        s.diskTotalMB = u32(d, off + 16);
        s.load1 = u32(d, off + 20) / 100f;

        int nameOff = off + BASE_LEN;
        s.diskName = readFixedString(d, nameOff, DISK_NAME_MAX_BYTES, len);

        int extOff = off + EXT_OFFSET;
        if (len - extOff >= EXT_LEN && u32(d, extOff) == EXT_VERSION) {
            s.hasExt = true;
            s.swapUsedMB = u32(d, extOff + 4);
            s.swapTotalMB = u32(d, extOff + 8);
            s.diskReadKBps = u32(d, extOff + 12);
            s.diskWriteKBps = u32(d, extOff + 16);
            s.uptimeSec = u32(d, extOff + 20);
            s.hostName = readFixedString(d, extOff + 24, HOSTNAME_MAX_BYTES, len);
        }

        int ext2Off = off + EXT2_OFFSET;
        if (s.hasExt && len - ext2Off >= EXT2_LEN && u32(d, ext2Off) == EXT2_VERSION) {
            s.hasExt2 = true;
            s.compressedMB = u32(d, ext2Off + 4);
            s.memPressureLevel = d[ext2Off + 8] & 0xff;
        }

        int ext3Off = off + EXT3_OFFSET;
        if (s.hasExt2 && len - ext3Off >= EXT3_LEN && u32(d, ext3Off) == EXT3_VERSION) {
            s.hasExt3 = true;
            long u = u32(d, ext3Off + 4);
            s.gpuUtilX10 = (u == 0xFFFFFFFFL) ? -1 : Math.min(u, 1000L);
            s.gpuVramUsedMB = u32(d, ext3Off + 8);
            s.gpuVramTotalMB = u32(d, ext3Off + 12);
        }

        int ext4Off = off + EXT4_OFFSET;
        if (s.hasExt3 && len - ext4Off >= EXT4_LEN && u32(d, ext4Off) == EXT4_VERSION) {
            s.hasExt4 = true;
            int count = d[ext4Off + 4] & 0xff;
            if (count > EXT4_MAX_PROCS) count = EXT4_MAX_PROCS;
            ProcInfo[] arr = new ProcInfo[count];
            int n = 0;
            for (int i = 0; i < count; i++) {
                int e = ext4Off + 8 + i * PROC_ENTRY_LEN;
                String name = readFixedString(d, e, PROC_NAME_MAX_BYTES, len);
                if (name.length() == 0) continue;
                ProcInfo pi = new ProcInfo();
                pi.name = name;
                long procCpuX10 = u32(d, e + 24);
                pi.cpuPct = Math.max(0f, Math.min(999.9f, procCpuX10 / 10f));
                pi.memMB = u32(d, e + 28);
                arr[n++] = pi;
            }
            if (n != count) {
                ProcInfo[] trimmed = new ProcInfo[n];
                System.arraycopy(arr, 0, trimmed, 0, n);
                arr = trimmed;
            }
            s.processes = arr;
        }

        int ext5Off = off + EXT5_OFFSET;
        if (s.hasExt4 && len - ext5Off >= EXT5_LEN && u32(d, ext5Off) == EXT5_VERSION) {
            s.hasExt5 = true;
            int b = ext5Off + 4;
            s.cpuModel = readFixedString(d, b, HW_NAME_MAX_BYTES, len);
            s.gpuModel = readFixedString(d, b + HW_NAME_MAX_BYTES, HW_NAME_MAX_BYTES, len);
            s.memModel = readFixedString(d, b + HW_NAME_MAX_BYTES * 2, HW_NAME_MAX_BYTES, len);
            s.diskModel = readFixedString(d, b + HW_NAME_MAX_BYTES * 3, HW_NAME_MAX_BYTES, len);
        }

        s.receivedAtMs = SystemClock.elapsedRealtime();
        s.receivedAtWallMs = System.currentTimeMillis();
        return s;
    }

    private static String readFixedString(byte[] d, int off, int maxBytes, int limit) {
        int n = Math.min(maxBytes, Math.min(limit, d.length) - off);
        if (n <= 0) return "";
        String raw = new String(d, off, n, StandardCharsets.UTF_8);
        int nul = raw.indexOf('\0');
        if (nul >= 0) raw = raw.substring(0, nul);
        return raw.trim();
    }

    private static int u16(byte[] d, int o) {
        return (d[o] & 0xff) | ((d[o + 1] & 0xff) << 8);
    }

    private static long u32(byte[] d, int o) {
        return (d[o] & 0xffL)
                | ((d[o + 1] & 0xffL) << 8)
                | ((d[o + 2] & 0xffL) << 16)
                | ((d[o + 3] & 0xffL) << 24);
    }
}