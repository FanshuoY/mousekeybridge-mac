package com.fanshuo.mkbair;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Map;

/** 参数与状态存储：当前值在 mkb_air，用户“存为默认”后的值在 mkb_air_defaults。 */
public class Prefs {
    public static final String CUR = "mkb_air";
    public static final String DEF = "mkb_air_defaults";

    // 触控板（touchpad）
    public static final String K_TP_SENS = "tpSens";
    public static final String K_TAP_ENABLED = "tapEnabled";
    public static final String K_TAP_MAX_MOVE = "tapMaxMove";
    public static final String K_TAP_MAX_MS = "tapMaxMs";
    public static final String K_SCROLL_STEP = "scrollStep";
    public static final String K_SCROLL_INVERT = "scrollInvert";
    public static final String K_TP_ACCEL = "tpAccel";
    public static final String K_SCROLL_ACCEL = "scrollAccel";
    public static final String K_SCROLL_INERTIA = "scrollInertia";
    public static final String K_TWO_FINGER_RIGHT = "twoFingerRight";
    public static final String K_TWO_DRAG = "twoDragEnabled";      // 双指长按拖拽
    public static final String K_TWO_DRAG_HOLD = "twoDragHoldMs";  // 双指长按触发时间
    public static final String K_THREE_FINGER = "threeFinger";
    public static final String K_THREE_TAP_INPUT = "threeFingerTapInput"; // 三指轻点唤起输入面板（实时同步到 Mac，默认开启）
    public static final String K_FOUR_TAP_SHORTCUT = "fourFingerTapShortcut"; // 四指轻点触发 Mac 端自定义快捷键（默认 Cmd+Q）
    public static final String K_LEGACY_THREE_TAP_SHORTCUT = "threeFingerTapShortcut"; // v1.6.0 三指轻点开关（仅迁移用）
    public static final String K_LEGACY_FIVE_FINGER_GESTURE = "fiveFingerGesture"; // 旧版五指自定义快捷键开关（仅迁移用）
    public static final String K_FIVE_FINGER_ENTRY = "fiveFingerEntry"; // 五指按下进入 Mac 状态信息屏
    public static final String K_INFO_SCREEN = "infoScreenEnabled"; // 闲置时显示 Mac 状态信息屏
    public static final String K_INFO_TIMEOUT_SEC = "infoScreenTimeoutSec"; // 闲置进入信息屏时间（秒）
    public static final String K_INFO_PHYS_MOUSE = "infoPhysicalMouseEnabled"; // 物理鼠标操作 Mac 时自动显示信息屏
    public static final String K_TP_HIDE_BTN = "tpHideButtons";
    public static final String K_TP_HZ = "tpHZ"; // 0 = 跟随触屏；>0 = 目标回报率 Hz
    public static final String K_SHOW_TOUCH_DOTS = "showTouchDots"; // 触控板显示触点圆圈
    public static final String K_HAPTIC_ENABLED = "hapticEnabled";
    public static final String K_EDGE_SWIPE = "edgeSwipeEnabled"; // 侧边单指横滑 → 台前调度
    public static final String K_EDGE_DIST = "edgeSwipeDistDp";    // 横滑触发距离 dp
    public static final String K_AUTO_PIN = "autoPin";             // 进入应用自动固定（屏幕固定）

    // 系统 / 连接
    public static final String K_ROOT_KEEPALIVE = "rootKeepAlive";
    public static final String K_IP = "ip";
    public static final String K_PORT = "port";

    private static SharedPreferences cur(Context c) {
        return c.getApplicationContext().getSharedPreferences(CUR, Context.MODE_PRIVATE);
    }

    private static SharedPreferences def(Context c) {
        return c.getApplicationContext().getSharedPreferences(DEF, Context.MODE_PRIVATE);
    }

    /** 读取原始存储值（先查当前值，再查已保存的默认值）。按已知类型顺序直接读取，避免每次 getAll 复制整张 Map；类型不一致时继续尝试下一个类型。 */
    private static Object raw(Context c, String k) {
        SharedPreferences p = cur(c);
        if (!p.contains(k)) {
            p = def(c);
            if (!p.contains(k)) return null;
        }
        return rawFrom(p, k);
    }

    private static Object rawFrom(SharedPreferences p, String k) {
        try {
            return p.getBoolean(k, false);
        } catch (Throwable ignored) {
        }
        try {
            return p.getInt(k, 0);
        } catch (Throwable ignored) {
        }
        try {
            return p.getFloat(k, 0f);
        } catch (Throwable ignored) {
        }
        try {
            return p.getLong(k, 0L);
        } catch (Throwable ignored) {
        }
        try {
            return p.getString(k, null);
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static float f(Context c, String k, float builtin) {
        Object v = raw(c, k);
        if (v instanceof Number) return ((Number) v).floatValue();
        if (v instanceof String) {
            try {
                return Float.parseFloat(((String) v).trim());
            } catch (Throwable ignored) {
            }
        }
        return builtin;
    }

    public static int i(Context c, String k, int builtin) {
        Object v = raw(c, k);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try {
                return (int) Float.parseFloat(((String) v).trim());
            } catch (Throwable ignored) {
            }
        }
        return builtin;
    }

    public static boolean b(Context c, String k, boolean builtin) {
        Object v = raw(c, k);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) return ((Number) v).intValue() != 0;
        if (v instanceof String) {
            String s = ((String) v).trim().toLowerCase(java.util.Locale.US);
            if ("true".equals(s) || "1".equals(s)) return true;
            if ("false".equals(s) || "0".equals(s)) return false;
        }
        return builtin;
    }

    public static String s(Context c, String k, String builtin) {
        Object v = raw(c, k);
        if (v instanceof String) return (String) v;
        if (v != null) return String.valueOf(v);
        return builtin;
    }

    public static void migrate(Context c) {
        SharedPreferences cur = cur(c);
        SharedPreferences def = def(c);
        // v1.6.1：三指轻点改为四指轻点；原三指/五指自定义快捷键开关迁移到四指
        migrateFourTapShortcut(cur);
        migrateFourTapShortcut(def);
    }

    private static void migrateFourTapShortcut(SharedPreferences p) {
        if (p.contains(K_FOUR_TAP_SHORTCUT)) return;
        if (p.contains(K_LEGACY_THREE_TAP_SHORTCUT)) {
            p.edit().putBoolean(K_FOUR_TAP_SHORTCUT,
                    p.getBoolean(K_LEGACY_THREE_TAP_SHORTCUT, true)).apply();
        } else if (p.contains(K_LEGACY_FIVE_FINGER_GESTURE)) {
            p.edit().putBoolean(K_FOUR_TAP_SHORTCUT,
                    p.getBoolean(K_LEGACY_FIVE_FINGER_GESTURE, true)).apply();
        }
    }

    public static void setF(Context c, String k, float v) {
        cur(c).edit().putFloat(k, v).apply();
    }

    public static void setI(Context c, String k, int v) {
        cur(c).edit().putInt(k, v).apply();
    }

    public static void setB(Context c, String k, boolean v) {
        cur(c).edit().putBoolean(k, v).apply();
    }

    public static void setS(Context c, String k, String v) {
        cur(c).edit().putString(k, v).apply();
    }

    /** 把当前全部参数复制为“默认值”（不包含 IP / 端口这类连接状态） */
    public static void saveAsDefault(Context c) {
        SharedPreferences.Editor ed = def(c).edit();
        ed.clear();
        Map<String, ?> all = cur(c).getAll();
        for (Map.Entry<String, ?> e : all.entrySet()) {
            String k = e.getKey();
            if (K_IP.equals(k) || K_PORT.equals(k)) continue;
            Object v = e.getValue();
            if (v instanceof Float) ed.putFloat(k, (Float) v);
            else if (v instanceof Integer) ed.putInt(k, (Integer) v);
            else if (v instanceof Boolean) ed.putBoolean(k, (Boolean) v);
            else if (v instanceof String) ed.putString(k, (String) v);
        }
        ed.commit();
    }

    /** 清掉当前参数值，回落到“默认值”（若没存过默认则回落到代码内置默认）；连接状态保留 */
    public static void resetToDefault(Context c) {
        SharedPreferences p = cur(c);
        boolean hasIp = p.contains(K_IP), hasPort = p.contains(K_PORT);
        Object ip = p.getAll().get(K_IP);
        Object port = p.getAll().get(K_PORT);
        SharedPreferences.Editor ed = p.edit().clear();
        if (hasIp && ip instanceof String) ed.putString(K_IP, (String) ip);
        if (hasPort && port instanceof Number) ed.putInt(K_PORT, ((Number) port).intValue());
        ed.commit();
    }
}