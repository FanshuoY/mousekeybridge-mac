package com.fanshuo.mkbair;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;

/** 按下/抬起型按键（可选长按连发，用于滚轮键）。 */
public class HoldButton extends View {
    public interface Listener {
        void onPress();

        void onRelease();

        void onRepeat();
    }

    private String text;
    private Listener listener;
    private int repeatMs = 0; // 0 = 不连发
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final RectF inner = new RectF();
    private float radius;
    private boolean pressed;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable repeatTask = new Runnable() {
        @Override
        public void run() {
            if (pressed && repeatMs > 0) {
                Listener l = listener;
                if (l != null) l.onRepeat();
                handler.postDelayed(this, repeatMs);
            }
        }
    };

    public HoldButton(Context c, String text) {
        super(c);
        this.text = text;
        init();
    }

    public void setRepeatMs(int ms) {
        repeatMs = ms;
    }

    public void setListener(Listener l) {
        listener = l;
    }

    public void setLabel(String s) {
        text = s;
        invalidate();
    }

    private void init() {
        float d = getResources().getDisplayMetrics().density;
        radius = 12f * d;
        bgPaint.setStyle(Paint.Style.FILL);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(1.5f * d);
        strokePaint.setColor(0xFF3A3A3A);
        textPaint.setColor(Color.WHITE);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTextSize(17f * getResources().getDisplayMetrics().scaledDensity);
        setClickable(true);
    }

    @Override
    protected void onDraw(Canvas c) {
        if (getWidth() == 0 || getHeight() == 0) return;
        float d = getResources().getDisplayMetrics().density;
        rect.set(0, 0, getWidth(), getHeight());
        bgPaint.setColor(pressed ? 0xFF4A4A4A : 0xFF1B1B1B);
        c.drawRoundRect(rect, radius, radius, bgPaint);
        float inset = d;
        inner.set(inset, inset, getWidth() - inset, getHeight() - inset);
        c.drawRoundRect(inner, radius, radius, strokePaint);
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float baseline = getHeight() / 2f - (fm.ascent + fm.descent) / 2f;
        c.drawText(text, getWidth() / 2f, baseline, textPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                pressed = true;
                invalidate();
                if (listener != null) listener.onPress();
                if (repeatMs > 0) handler.postDelayed(repeatTask, repeatMs);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (pressed) {
                    pressed = false;
                    invalidate();
                    handler.removeCallbacks(repeatTask);
                    if (listener != null) listener.onRelease();
                }
                return true;
            default:
                return super.onTouchEvent(e);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        handler.removeCallbacks(repeatTask);
        if (pressed) {
            pressed = false;
            if (listener != null) listener.onRelease();
        }
    }
}