package com.fanshuo.mkbair;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

/** 参数调试面板：第一版所有可调参数 + 存为默认 / 恢复默认。 */
public class ParamsActivity extends Activity {

    private static class FP {
        final String key, label, unit;
        final float min, max, step, def;

        FP(String key, String label, String unit, float min, float max, float step, float def) {
            this.key = key;
            this.label = label;
            this.unit = unit;
            this.min = min;
            this.max = max;
            this.step = step;
            this.def = def;
        }
    }

    private static class IP {
        final String key, label, unit;
        final int min, max, step, def;

        IP(String key, String label, String unit, int min, int max, int step, int def) {
            this.key = key;
            this.label = label;
            this.unit = unit;
            this.min = min;
            this.max = max;
            this.step = step;
            this.def = def;
        }
    }

    private LinearLayout list;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Prefs.migrate(this);
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Color.BLACK);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(18), dp(20), dp(18), dp(30));
        sv.addView(list, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(sv);

        TextView t = text("参数调试（v" + AppInfo.versionName(this) + "）", 22, Color.WHITE);
        list.addView(t);
        list.addView(text("修改立即保存并生效（重新进入模式界面后采用）。调好手感后点最下方「把当前参数存为默认」。", 12, 0xFF888888));

        // ==================== 触控板 ====================
        header("屏幕触控板");
        addFloat(new FP(Prefs.K_TP_SENS, "触控板灵敏度", "×", 0.3f, 3.0f, 0.05f, 1.0f));
        addFloat(new FP(Prefs.K_TP_ACCEL, "指针加速（0 = 线性）", "", 0f, 2f, 0.1f, 0.5f));
        addChoice(new String[]{Prefs.K_TP_HZ}, "触控板回报率（最高 500Hz）",
                new String[]{"跟随触屏（默认）", "60 Hz", "90 Hz", "120 Hz", "180 Hz", "240 Hz", "300 Hz", "500 Hz"}, 0);
        addNote("高于触屏采样率时为补点平滑；只在操作触控板时运行，不常驻后台。");
        addBool(Prefs.K_TAP_ENABLED, "轻点 = 左键", true);
        addFloat(new FP(Prefs.K_TAP_MAX_MOVE, "轻点最大移动", "dp", 4f, 40f, 2f, 10f));
        addInt(new IP(Prefs.K_TAP_MAX_MS, "轻点最长时间", "ms", 80, 500, 10, 220));
        addNote("轻点最大移动：轻点时间内位移不超过它才按左键轻点；超过后才开始移动鼠标，且只发送超出阈值部分的位移。超过轻点最长时间仍未移动时，移动阈值回落到 6dp（设置值更小时按设置值）。");
        addBool(Prefs.K_TWO_FINGER_RIGHT, "双指轻点 = 右键（80ms 内抬手）", true);
        addBool(Prefs.K_TWO_DRAG, "双指长按拖拽", true);
        addInt(new IP(Prefs.K_TWO_DRAG_HOLD, "双指长按拖拽触发时间", "ms", 200, 300, 10, 200));
        addNote("双指静止阈值 5dp（按质心净位移）：80ms 内抬手为右键；80ms 到触发时间之间抬手无动作；按住达到触发时间立即按下左键拖拽。触发时间前任一时刻净位移超过 5dp 即进入滚动并取消本次长按；拖拽中任一手指抬起即结束拖拽。");
        addBool(Prefs.K_THREE_FINGER, "三指/四指手势（调度中心等）", true);
        addBool(Prefs.K_THREE_TAP_INPUT, "三指轻点唤起输入面板（实时同步到 Mac）", true);
        addBool(Prefs.K_FOUR_TAP_SHORTCUT, "四指轻点触发自定义快捷键（默认 Cmd+Q）", true);
        addBool(Prefs.K_FIVE_FINGER_ENTRY, "五指按下进入 Mac 状态信息屏", true);
        addNote("多指手势严格区分：三指/四指滑动只触发对应手势；三指轻点（未滑动、300ms 内抬手、质心净位移 ≤10dp）唤起胶囊输入浮层，使用设备输入法/语音输入并实时同步到 Mac（需 Mac 1.15.0+，默认开启）；四指轻点同样条件下触发 Mac 端自定义快捷键（默认 Cmd+Q，可在 Mac 设置窗口录制）；五指按下只进入安卓端状态信息屏，不触发快捷键；六指及以上忽略。");
        addBool(Prefs.K_EDGE_SWIPE, "侧边单指横滑（切换台前调度）", true);
        addInt(new IP(Prefs.K_EDGE_DIST, "横滑触发距离", "dp", 24, 120, 4, 48));
        addNote("从屏幕最左/最右边缘附近（固定 10px 容差）单指按下滑入，向内净位移达到触发距离即触发一次台前调度（同快捷键开/关）。落在边缘容差内后整段触摸不移动鼠标、不点击、不滚动，上下滑或没滑够均无响应；边缘触摸优先于其他手势。");
        addBool(Prefs.K_TP_HIDE_BTN, "隐藏底部左右键（仅触控板）", false);
        addBool(Prefs.K_SHOW_TOUCH_DOTS, "显示触点圆圈（每指不同颜色）", true);
        addNote("触点圆圈只做视觉反馈，松手立即消失；可用来判断手指是否被识别，不影响任何手势判定。");
        addFloat(new FP(Prefs.K_SCROLL_STEP, "双指滚动步长", "px/格", 10f, 120f, 5f, 40f));
        addFloat(new FP(Prefs.K_SCROLL_ACCEL, "滚动加速（0 = 线性）", "", 0f, 2f, 0.1f, 0.5f));
        addFloat(new FP(Prefs.K_SCROLL_INERTIA, "滚动惯性（0 = 关闭）", "", 0f, 2f, 0.1f, 1.0f));
        addBool(Prefs.K_SCROLL_INVERT, "双指滚动方向翻转（默认自然滚动，同 Mac）", false);

        // ==================== Mac 状态信息屏 ====================
        header("Mac 状态信息屏");
        addBool(Prefs.K_INFO_SCREEN, "闲置时显示 Mac 状态信息屏", true);
        addInt(new IP(Prefs.K_INFO_TIMEOUT_SEC, "闲置进入时间", "秒", 15, 600, 15, 60));
        addBool(Prefs.K_INFO_PHYS_MOUSE, "物理鼠标操作 Mac 时自动显示信息屏", true);
        addNote("一段时间没有触摸触控板后，自动切换为 Mac 状态信息屏（时钟、CPU、GPU、内存、磁盘、进程列表），触摸一下只唤醒、不点击不移动；五指按下可随时手动进入。「物理鼠标操作 Mac 时自动显示信息屏」为独立开关（不依赖闲置开关是否开启）：Mac 端检测到物理鼠标移动、点击或滚轮（需 Mac 1.13.3+）会立即淡入信息屏；从信息屏触摸返回触控板后有 2 秒冷却。信息屏保持当前亮度，不自动降低亮度；Mac 断线时只显示时钟与等待连接。");

        // ==================== 振动反馈 ====================
        header("振动反馈");
        Button hapticBtn = new Button(this);
        hapticBtn.setText("振动反馈设置（每个场景独立开关与强度）…");
        hapticBtn.setAllCaps(false);
        hapticBtn.setTextSize(15);
        hapticBtn.setTextColor(Color.WHITE);
        hapticBtn.setBackground(roundBg(0xFF2A2A2A, 10));
        hapticBtn.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                startActivity(new android.content.Intent(ParamsActivity.this, HapticActivity.class));
            }
        });
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        hlp.topMargin = dp(8);
        list.addView(hapticBtn, hlp);
        addNote("每个场景单独分组：独立开关 + 独立振动强度（0–100%）。");

        // ==================== 系统 ====================
        header("系统");
        addBool(Prefs.K_ROOT_KEEPALIVE, "Root 保活增强（KernelSU，无 root 自动跳过）", true);
        addBool(Prefs.K_AUTO_PIN, "进入应用时自动固定（屏幕固定）", false);
        addNote("打开后，每次进入本应用自动触发一次屏幕固定：有 Root 用 am task lock 静默固定，无 Root 调用系统固定并弹确认框。本应用只负责打开固定，不提供解除固定/退出按钮；退出请使用安卓官方解除固定方式。");

        // ==================== 底部按钮 ====================
        Button saveBtn = new Button(this);
        saveBtn.setText("把当前参数存为默认");
        saveBtn.setAllCaps(false);
        saveBtn.setTextSize(16);
        saveBtn.setTextColor(Color.WHITE);
        saveBtn.setBackground(roundBg(0xFF1F6FE5, 12));
        saveBtn.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                Prefs.saveAsDefault(ParamsActivity.this);
                Toast.makeText(ParamsActivity.this, "已把当前参数存为默认", Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        slp.topMargin = dp(26);
        list.addView(saveBtn, slp);

        Button resetBtn = new Button(this);
        resetBtn.setText("恢复默认");
        resetBtn.setAllCaps(false);
        resetBtn.setTextSize(16);
        resetBtn.setTextColor(Color.WHITE);
        resetBtn.setBackground(roundBg(0xFF2A2A2A, 10));
        resetBtn.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                Prefs.resetToDefault(ParamsActivity.this);
                Toast.makeText(ParamsActivity.this, "已恢复默认参数", Toast.LENGTH_SHORT).show();
                recreate();
            }
        });
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        rlp.topMargin = dp(10);
        list.addView(resetBtn, rlp);
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private TextView text(String s, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    private GradientDrawable roundBg(int fill, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private void header(String name) {
        TextView t = text(name, 16, 0xFF66CCFF);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(24);
        lp.bottomMargin = dp(4);
        list.addView(t, lp);
    }

    private String fmt(float v, float step) {
        if (step >= 1f) return String.format(Locale.US, "%.0f", v);
        if (step >= 0.1f) return String.format(Locale.US, "%.1f", v);
        return String.format(Locale.US, "%.2f", v);
    }

    private void addFloat(final FP p) {
        final float cur = Prefs.f(this, p.key, p.def);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(12);
        final TextView title = text(p.label + "：" + fmt(cur, p.step) + (p.unit.length() > 0 ? " " + p.unit : ""), 14, 0xFFEEEEEE);
        SeekBar sb = new SeekBar(this);
        int steps = Math.round((p.max - p.min) / p.step);
        sb.setMax(steps);
        sb.setProgress(Math.round((cur - p.min) / p.step));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                float v = p.min + progress * p.step;
                v = Math.round(v / p.step) * p.step;
                Prefs.setF(ParamsActivity.this, p.key, v);
                title.setText(p.label + "：" + fmt(v, p.step) + (p.unit.length() > 0 ? " " + p.unit : ""));
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        box.addView(title);
        box.addView(sb, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        list.addView(box, blp);
    }

    private void addInt(final IP p) {
        final int cur = Prefs.i(this, p.key, p.def);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(12);
        final TextView title = text(p.label + "：" + cur + (p.unit.length() > 0 ? " " + p.unit : ""), 14, 0xFFEEEEEE);
        SeekBar sb = new SeekBar(this);
        int steps = (p.max - p.min) / p.step;
        sb.setMax(steps);
        sb.setProgress((cur - p.min) / p.step);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int v = p.min + progress * p.step;
                Prefs.setI(ParamsActivity.this, p.key, v);
                title.setText(p.label + "：" + v + (p.unit.length() > 0 ? " " + p.unit : ""));
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        box.addView(title);
        box.addView(sb, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        list.addView(box, blp);
    }

    private void addChoice(final String[] keys, String label, final String[] options, int defIndex) {
        final String key = keys[0];
        final int cur = Prefs.i(this, key, defIndex);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(12);
        final TextView title = text(label + "：" + options[Math.max(0, Math.min(options.length - 1, cur))], 14, 0xFFEEEEEE);
        SeekBar sb = new SeekBar(this);
        sb.setMax(options.length - 1);
        sb.setProgress(Math.max(0, Math.min(options.length - 1, cur)));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                Prefs.setI(ParamsActivity.this, key, progress);
                title.setText(label + "：" + options[progress]);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        box.addView(title);
        box.addView(sb, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        list.addView(box, blp);
    }

    private void addNote(String text) {
        TextView t = text(text, 11, 0xFF888888);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(3);
        list.addView(t, lp);
    }

    private void addBool(final String key, String label, boolean def) {
        CheckBox cb = new CheckBox(this);
        cb.setText(label);
        cb.setTextColor(0xFFEEEEEE);
        cb.setTextSize(14);
        cb.setChecked(Prefs.b(this, key, def));
        cb.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Prefs.setB(ParamsActivity.this, key, isChecked);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        list.addView(cb, lp);
    }
}