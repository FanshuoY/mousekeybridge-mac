package com.fanshuo.mkbair;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;

/** 触控板振动反馈：每个场景独立开关 + 强度（0–100%）。 */
public final class Haptics {
    public static final int SCENE_TAP_LEFT = 0;
    public static final int SCENE_TAP_RIGHT = 1;
    public static final int SCENE_DRAG_START = 2;
    public static final int SCENE_DRAG_END = 3;
    public static final int SCENE_SCROLL_START = 4;
    public static final int SCENE_INERTIA_END = 5;
    public static final int SCENE_GESTURE3 = 6;
    public static final int SCENE_GESTURE4 = 7;
    public static final int SCENE_BOTTOM_BTN = 8;
    public static final int SCENE_CONNECT_OK = 9;
    public static final int SCENE_CONNECT_LOST = 10;
    public static final int SCENE_EDGE_SWIPE = 11;
    public static final int SCENE_CUSTOM_SHORTCUT = 12;
    public static final int SCENE_FIVE_FINGER_ENTRY = 13;
    public static final int SCENE_THREE_TAP_INPUT = 14;
    public static final int COUNT = 15;

    public static volatile String lastError = "";

    private static final String[] ON_KEYS = {
            "hapticTapLeftOn", "hapticTapRightOn", "hapticDragStartOn", "hapticDragEndOn",
            "hapticScrollStartOn", "hapticInertiaEndOn", "hapticGesture3On", "hapticGesture4On",
            "hapticBottomBtnOn", "hapticConnectOkOn", "hapticConnectLostOn", "hapticEdgeSwipeOn",
            "hapticFiveFingerOn", "hapticFiveFingerEntryOn", "hapticThreeTapInputOn"
    };
    private static final String[] STR_KEYS = {
            "hapticTapLeftStr", "hapticTapRightStr", "hapticDragStartStr", "hapticDragEndStr",
            "hapticScrollStartStr", "hapticInertiaEndStr", "hapticGesture3Str", "hapticGesture4Str",
            "hapticBottomBtnStr", "hapticConnectOkStr", "hapticConnectLostStr", "hapticEdgeSwipeStr",
            "hapticFiveFingerStr", "hapticFiveFingerEntryStr", "hapticThreeTapInputStr"
    };
    // 按转子马达（ERM）特性调整默认值：起振慢，脉冲必须够长才明显
    private static final int[] DEF_STR = {95, 95, 100, 90, 90, 80, 100, 100, 90, 100, 100, 100, 100, 100, 100};
    private static final int DEFAULTS_VERSION = 3;
    private static final String KEY_DEFAULTS_VERSION = "hapticDefaultsVer";
    private static final String[] NAMES = {
            "单指轻点（左键）", "双指轻点（右键）", "进入轻点拖移", "结束拖移",
            "双指滚动开始", "滚动惯性结束", "三指手势触发", "四指手势触发",
            "底部左/右键按下", "连接成功", "连接断开/超时", "侧边单指横滑（台前调度）",
            "四指轻点（自定义快捷键）", "五指按下（进入信息屏）", "三指轻点（唤起输入面板）"
    };
    private static final String[] DESCS = {
            "短振 100ms", "双短振 80ms + 150ms + 80ms", "强短振 160ms", "轻振 90ms",
            "轻振 90ms（整个滚动只响一次）", "轻振 70ms", "强短振 140ms（调度中心/显示应用窗口/切换桌面）",
            "双短振 80ms + 150ms + 80ms（启动台/显示桌面/切换桌面）", "轻振 90ms",
            "双短振 100ms + 150ms + 100ms", "长振 250ms", "强短振 120ms（切换台前调度）",
            "双短振 100ms + 120ms + 100ms（触发 Mac 端自定义快捷键，默认 Cmd+Q）",
            "双短振 80ms + 120ms + 80ms（进入 Mac 状态信息屏）",
            "双短振 80ms + 120ms + 80ms（唤起安卓文本输入面板）"
    };
    /** 波形：偶数下标为振动时长(ms)，奇数下标为间隔(ms)。 */
    private static final long[][] PATTERNS = {
            {100}, {80, 150, 80}, {160}, {90},
            {90}, {70}, {140}, {80, 150, 80},
            {90}, {100, 150, 100}, {250}, {120}, {100, 120, 100}, {80, 120, 80}, {80, 120, 80}
    };

    private Haptics() {
    }

    public static int sceneCount() {
        return COUNT;
    }

    public static String sceneName(int scene) {
        return NAMES[scene];
    }

    public static String sceneDesc(int scene) {
        return DESCS[scene];
    }

    public static String sceneOnKey(int scene) {
        return ON_KEYS[scene];
    }

    public static String sceneStrengthKey(int scene) {
        return STR_KEYS[scene];
    }

    public static int sceneDefaultStrength(int scene) {
        return DEF_STR[scene];
    }

    /** 按场景开关与强度播放。 */
    public static boolean play(Context ctx, int scene) {
        if (ctx == null || scene < 0 || scene >= COUNT) return false;
        Context c = ctx.getApplicationContext();
        if (!Prefs.b(c, Prefs.K_HAPTIC_ENABLED, true)) return false;
        if (!Prefs.b(c, ON_KEYS[scene], true)) return false;
        int str = Prefs.i(c, STR_KEYS[scene], DEF_STR[scene]);
        return playRaw(c, PATTERNS[scene], clampStrength(str));
    }

    /** 试振：忽略总开关和场景开关，只用当前强度直接演示该场景。 */
    public static boolean preview(Context ctx, int scene, int strength) {
        if (ctx == null || scene < 0 || scene >= COUNT) return false;
        return playRaw(ctx.getApplicationContext(), PATTERNS[scene], clampStrength(strength));
    }

    private static int clampStrength(int str) {
        if (str < 0) return 0;
        if (str > 100) return 100;
        return str;
    }

    private static volatile Vibrator sVibrator;
    private static Boolean sHasVibrator;
    private static Boolean sHasAmp;

    private static Vibrator getVibrator(Context c) {
        Vibrator cached = sVibrator;
        if (cached != null) return cached;
        synchronized (Haptics.class) {
            if (sVibrator != null) return sVibrator;
            try {
                Object o = c.getSystemService(Context.VIBRATOR_SERVICE);
                if (o instanceof Vibrator) sVibrator = (Vibrator) o;
            } catch (Throwable ignored) {
            }
            return sVibrator;
        }
    }

    private static boolean cachedHasVibrator(Vibrator v) {
        Boolean b = sHasVibrator;
        if (b != null) return b;
        synchronized (Haptics.class) {
            b = sHasVibrator;
            if (b == null) {
                b = v.hasVibrator();
                sHasVibrator = b;
            }
            return b;
        }
    }

    private static boolean cachedHasAmp(Vibrator v) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false;
        Boolean b = sHasAmp;
        if (b != null) return b;
        synchronized (Haptics.class) {
            b = sHasAmp;
            if (b == null) {
                b = v.hasAmplitudeControl();
                sHasAmp = b;
            }
            return b;
        }
    }

    private static boolean playRaw(Context c, long[] pat, int str) {
        if (str <= 0) {
            lastError = "强度为 0";
            return false;
        }
        Vibrator v = getVibrator(c);
        if (v == null) {
            lastError = "无法获取振动器服务";
            return false;
        }
        boolean has;
        try {
            has = cachedHasVibrator(v);
        } catch (Throwable t) {
            lastError = err(t);
            return false;
        }
        if (!has) {
            lastError = "设备无可用振动器";
            return false;
        }
        try {
            boolean amp = cachedHasAmp(v);
            int ampVal = amp ? amplitudeFor(str) : VibrationEffect.DEFAULT_AMPLITUDE;
            // 不调用 cancel()：部分系统上 cancel 与随后的 vibrate 连续调用会互相竞争。
            // 同一个 App 再次 vibrate 会自然替换上一次振动。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (pat.length == 1) {
                    long d = amp ? pat[0] : scaledDuration(pat[0], str);
                    v.vibrate(VibrationEffect.createOneShot(Math.max(10L, d), ampVal));
                } else {
                    long[] timings = buildTimings(pat, str, !amp);
                    if (amp) {
                        int[] amps = new int[timings.length];
                        for (int i = 0; i < pat.length; i++) {
                            amps[i + 1] = (i % 2 == 0) ? ampVal : 0;
                        }
                        v.vibrate(VibrationEffect.createWaveform(timings, amps, -1));
                    } else {
                        v.vibrate(VibrationEffect.createWaveform(timings, -1));
                    }
                }
            } else {
                if (pat.length == 1) {
                    v.vibrate(Math.max(10L, scaledDuration(pat[0], str)));
                } else {
                    v.vibrate(buildTimings(pat, str, true), -1);
                }
            }
            lastError = "";
            return true;
        } catch (Throwable t) {
            String first = err(t);
            lastError = first;
            // 回退：旧版 vibrate 接口（不带振幅，最兼容）
            try {
                if (pat.length == 1) {
                    v.vibrate(Math.max(20L, scaledDuration(pat[0], str)));
                } else {
                    v.vibrate(buildTimings(pat, str, true), -1);
                }
                lastError = "VibrationEffect 失败，已回退旧接口：" + first;
                return true;
            } catch (Throwable t2) {
                lastError = first + "；回退也失败：" + err(t2);
                return false;
            }
        }
    }

    /** 0–100% 用 gamma 曲线映射到 1–255，低百分比也能有感知，避免线性映射把低档压得太弱。 */
    private static int amplitudeFor(int str) {
        double x = str / 100.0;
        int a = (int) Math.round(255.0 * Math.pow(x, 0.65));
        if (a < 1) a = 1;
        if (a > 255) a = 255;
        return a;
    }

    private static long scaledDuration(long ms, int str) {
        // 无振幅控制的设备只能靠时长强弱：给转子马达留足够起振时间
        float f = 0.35f + 0.65f * str / 100f;
        return Math.max(30L, Math.round(ms * f));
    }

    private static long[] buildTimings(long[] pat, int str, boolean scaleVib) {
        long[] t = new long[pat.length + 1];
        t[0] = 0;
        for (int i = 0; i < pat.length; i++) {
            boolean isVib = (i % 2 == 0);
            t[i + 1] = (isVib && scaleVib) ? scaledDuration(pat[i], str) : pat[i];
        }
        return t;
    }

    private static String err(Throwable t) {
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null ? "" : (": " + m));
    }

    /** 振动自检：绕过所有参数和 VibrationEffect，直接发 200ms 标准振动并返回诊断文字。 */
    public static String selfTest(Context ctx) {
        if (ctx == null) return "无法获取上下文";
        Context c = ctx.getApplicationContext();
        Vibrator v = getVibrator(c);
        StringBuilder sb = new StringBuilder();
        if (v == null) {
            lastError = "无法获取振动器服务";
            return "无法获取振动器服务";
        }
        boolean has = false;
        try {
            has = v.hasVibrator();
        } catch (Throwable t) {
            lastError = err(t);
        }
        sb.append("振动器：").append(has ? "可用" : "不可用");
        boolean amp = false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                amp = v.hasAmplitudeControl();
            } catch (Throwable ignored) {
            }
            sb.append(" · 振幅控制：").append(amp ? "支持" : "不支持");
        }
        if (!has) {
            lastError = "设备无可用振动器";
            sb.append(" · 无法测试");
            return sb.toString();
        }
        try {
            v.vibrate(200L);
            lastError = "";
            sb.append(" · 已发送 200ms 标准振动");
        } catch (Throwable t) {
            lastError = err(t);
            sb.append(" · 发送失败：").append(lastError);
        }
        return sb.toString();
    }

    /** 版本升级时清一次旧的弱振动参数，确保新的增强默认值生效（只执行一次）。 */
    public static void ensureDefaults(Context ctx) {
        if (ctx == null) return;
        Context c = ctx.getApplicationContext();
        if (Prefs.i(c, KEY_DEFAULTS_VERSION, 0) < DEFAULTS_VERSION) {
            resetDefaults(c);
            Prefs.setI(c, KEY_DEFAULTS_VERSION, DEFAULTS_VERSION);
        }
    }

    /** 清除当前与已保存默认里的全部振动参数，回到代码内置默认（全部开启、加强后的默认强度）。 */
    public static void resetDefaults(Context ctx) {
        if (ctx == null) return;
        Context c = ctx.getApplicationContext();
        String[] stores = {Prefs.CUR, Prefs.DEF};
        for (String name : stores) {
            try {
                SharedPreferences p = c.getSharedPreferences(name, Context.MODE_PRIVATE);
                SharedPreferences.Editor ed = p.edit();
                ed.remove(Prefs.K_HAPTIC_ENABLED);
                for (int i = 0; i < COUNT; i++) {
                    ed.remove(ON_KEYS[i]);
                    ed.remove(STR_KEYS[i]);
                }
                ed.apply();
            } catch (Throwable ignored) {
            }
        }
    }
}
