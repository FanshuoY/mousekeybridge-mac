package com.fanshuo.mkbair;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

/** 振动反馈设置：每个场景一张分组卡片，独立开关 + 独立强度，并带试振与自检。 */
public class HapticActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Haptics.ensureDefaults(this);
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Color.BLACK);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(16), dp(20), dp(16), dp(32));
        sv.addView(list, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(sv);

        TextView title = text("振动反馈设置", 22, Color.WHITE);
        list.addView(title);
        addText(list, "每个场景单独一组：独立开关 + 独立强度（0–100%），修改立即保存。已按转子马达加长脉冲。", 12, 0xFF888888, 4);

        // ==================== 振动自检 ====================
        LinearLayout testBox = card(list);
        addText(testBox, "振动自检（先点这里）", 15, Color.WHITE, 0);
        addText(testBox, "绕过所有开关、强度和振动效果，直接发送一次 200ms 标准振动。", 12, 0xFF999999, 2);
        Button stdBtn = smallBtn("发送标准振动（200ms）", 0xFF2457D6);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        blp.topMargin = dp(10);
        testBox.addView(stdBtn, blp);
        final TextView testStatus = text("尚未测试", 12, 0xFFCCCCCC);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(8);
        testBox.addView(testStatus, slp);
        addText(testBox, "如果标准振动也没感觉：请检查系统「设置 → 声音与振动」里是否关闭了振动/触感，或处于静音、勿扰、省电模式。", 12, 0xFF888888, 8);
        stdBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String res = Haptics.selfTest(HapticActivity.this);
                testStatus.setText(res);
                if (Haptics.lastError != null && !Haptics.lastError.isEmpty()) {
                    toast("标准振动未成功：" + Haptics.lastError);
                } else {
                    toast("已发送标准振动，请感受是否有振动");
                }
            }
        });

        // ==================== 总开关 ====================
        LinearLayout master = card(list);
        final CheckBox masterCb = new CheckBox(this);
        masterCb.setText("触控板振动总开关");
        masterCb.setTextColor(Color.WHITE);
        masterCb.setTextSize(15);
        masterCb.setChecked(Prefs.b(this, Prefs.K_HAPTIC_ENABLED, true));
        master.addView(masterCb);
        addText(master, "关闭后下面所有场景都不会振动；单个场景可在各自分组里单独开关。", 12, 0xFF999999, 2);

        // ==================== 各场景分组 ====================
        for (int i = 0; i < Haptics.sceneCount(); i++) {
            addSceneCard(list, i, masterCb);
        }

        // 恢复默认
        Button resetBtn = smallBtn("恢复振动默认设置", 0xFF2A2A2A);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        rlp.topMargin = dp(16);
        list.addView(resetBtn, rlp);
        resetBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.resetDefaults(HapticActivity.this);
                toast("已恢复默认：全部开启 + 增强后的默认强度");
                recreate();
            }
        });
        addText(list, "恢复默认会清掉当前和已保存默认里的振动设置。调好后可回到「参数调试」点「把当前参数存为默认」。", 12, 0xFF888888, 10);

        masterCb.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Prefs.setB(HapticActivity.this, Prefs.K_HAPTIC_ENABLED, isChecked);
            }
        });
    }

    private void addSceneCard(LinearLayout parent, final int scene, final CheckBox masterCb) {
        LinearLayout box = card(parent);

        final CheckBox cb = new CheckBox(this);
        cb.setText(Haptics.sceneName(scene));
        cb.setTextColor(Color.WHITE);
        cb.setTextSize(15);
        cb.setChecked(Prefs.b(this, Haptics.sceneOnKey(scene), true));

        final int cur = clampStr(Prefs.i(this, Haptics.sceneStrengthKey(scene), Haptics.sceneDefaultStrength(scene)));
        final TextView val = text("强度：" + cur + "%", 13, 0xFFDDDDDD);
        final SeekBar sb = new SeekBar(this);
        sb.setMax(100);
        sb.setProgress(cur);

        Button testBtn = smallBtn("试振", 0xFF333333);
        testBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                preview(scene, sb.getProgress(), true);
            }
        });

        // 标题行：开关 + 试振
        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams cblp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        topRow.addView(cb, cblp);
        LinearLayout.LayoutParams tblp = new LinearLayout.LayoutParams(dp(64), dp(34));
        topRow.addView(testBtn, tblp);
        box.addView(topRow);

        addText(box, Haptics.sceneDesc(scene), 12, 0xFF999999, 0);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, 0);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(dp(84), ViewGroup.LayoutParams.WRAP_CONTENT);
        row.addView(val, vlp);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(sb, slp);
        box.addView(row);

        final Runnable applyEnabled = new Runnable() {
            @Override
            public void run() {
                boolean on = cb.isChecked();
                sb.setEnabled(on);
                sb.setAlpha(on ? 1f : 0.35f);
                val.setAlpha(on ? 1f : 0.45f);
            }
        };
        cb.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Prefs.setB(HapticActivity.this, Haptics.sceneOnKey(scene), isChecked);
                applyEnabled.run();
                if (isChecked && masterCb.isChecked()) {
                    preview(scene, sb.getProgress(), false);
                }
            }
        });
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                Prefs.setI(HapticActivity.this, Haptics.sceneStrengthKey(scene), progress);
                val.setText("强度：" + progress + "%");
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                if (cb.isChecked() && masterCb.isChecked()) {
                    preview(scene, seekBar.getProgress(), false);
                }
            }
        });
        applyEnabled.run();
    }

    private void preview(int scene, int strength, boolean explicit) {
        boolean ok = Haptics.preview(this, scene, strength);
        if (!ok) {
            toast("试振失败：" + (Haptics.lastError == null ? "未知原因" : Haptics.lastError));
        } else if (explicit) {
            toast("已发送试振（" + strength + "%）");
        }
    }

    private int clampStr(int v) {
        if (v < 0) return 0;
        if (v > 100) return 100;
        return v;
    }

    private LinearLayout card(LinearLayout parent) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(0xFF1E1E1E);
        g.setCornerRadius(dp(12));
        g.setStroke(Math.max(1, dp(1)), 0xFF343434);
        box.setBackground(g);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        parent.addView(box, lp);
        return box;
    }

    private Button smallBtn(String label, int color) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setTextColor(Color.WHITE);
        b.setPadding(0, 0, 0, 0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(color);
        g.setCornerRadius(dp(8));
        b.setBackground(g);
        return b;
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

    private void addText(LinearLayout parent, String s, float sp, int color, int topMarginDp) {
        TextView t = text(s, sp, color);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(topMarginDp);
        parent.addView(t, lp);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
