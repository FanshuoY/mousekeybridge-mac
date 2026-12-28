package com.fanshuo.mkbair;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewParent;

/** 主界面悬浮旋转球：点击旋转 90°，长按恢复跟随系统，可拖动（位置由 MainActivity 持久化）。 */
final class RotateBallView extends View {
    interface Listener {
        void onRotateClick();

        void onResetFollowSystem();

        void onDragEnd();
    }

    private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arrowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcRect = new RectF();
    private final Path arrowPath = new Path();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final float touchSlop;

    private Listener listener;
    private float downRawX;
    private float downRawY;
    private float startX;
    private float startY;
    private boolean dragging;
    private boolean longPressFired;

    private final Runnable longPressTask = new Runnable() {
        @Override
        public void run() {
            if (dragging || longPressFired) return;
            longPressFired = true;
            setPressed(false);
            setAlpha(1f);
            if (listener != null) listener.onResetFollowSystem();
        }
    };

    RotateBallView(Context context) {
        super(context);
        setClickable(true);
        setFocusable(true);
        setContentDescription("旋转屏幕（点击旋转 90°，拖动可移动，长按恢复跟随系统）");
        touchSlop = Math.max(dp(6f), ViewConfiguration.get(context).getScaledTouchSlop());

        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xE6222226);
        bg.setStroke(Math.max(1, (int) dp(1f)), 0x55FFFFFF);
        setBackground(bg);
        setElevation(dp(7f));

        iconPaint.setColor(0xF2FFFFFF);
        iconPaint.setStyle(Paint.Style.STROKE);
        iconPaint.setStrokeWidth(dp(2.2f));
        iconPaint.setStrokeCap(Paint.Cap.ROUND);
        iconPaint.setStrokeJoin(Paint.Join.ROUND);
        arrowPaint.setColor(0xF2FFFFFF);
        arrowPaint.setStyle(Paint.Style.FILL);
    }

    void setListener(Listener l) {
        this.listener = l;
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        float r = Math.min(getWidth(), getHeight()) * 0.185f;
        arcRect.set(cx - r, cy - r, cx + r, cy + r);

        // 圆形轨迹 + 右上方向箭头（缺口朝右下）
        float startAngle = 35f;
        float sweepAngle = 265f;
        canvas.drawArc(arcRect, startAngle, sweepAngle, false, iconPaint);

        double endRad = Math.toRadians(startAngle + sweepAngle);
        float endX = (float) (cx + r * Math.cos(endRad));
        float endY = (float) (cy + r * Math.sin(endRad));
        float tangentX = (float) -Math.sin(endRad);
        float tangentY = (float) Math.cos(endRad);
        float normalX = (float) Math.cos(endRad);
        float normalY = (float) Math.sin(endRad);
        float tipX = endX + tangentX * r * 0.30f;
        float tipY = endY + tangentY * r * 0.30f;
        float baseX = endX - tangentX * r * 0.10f;
        float baseY = endY - tangentY * r * 0.10f;
        float halfW = r * 0.48f;
        arrowPath.reset();
        arrowPath.moveTo(tipX, tipY);
        arrowPath.lineTo(baseX + normalX * halfW, baseY + normalY * halfW);
        arrowPath.lineTo(baseX - normalX * halfW, baseY - normalY * halfW);
        arrowPath.close();
        canvas.drawPath(arrowPath, arrowPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                downRawX = event.getRawX();
                downRawY = event.getRawY();
                startX = getX();
                startY = getY();
                dragging = false;
                longPressFired = false;
                setPressed(true);
                setAlpha(0.82f);
                handler.removeCallbacks(longPressTask);
                handler.postDelayed(longPressTask, ViewConfiguration.getLongPressTimeout());
                return true;

            case MotionEvent.ACTION_MOVE: {
                float dx = event.getRawX() - downRawX;
                float dy = event.getRawY() - downRawY;
                if (!dragging && !longPressFired && Math.hypot(dx, dy) > touchSlop) {
                    dragging = true;
                    handler.removeCallbacks(longPressTask);
                    ViewParent p = getParent();
                    if (p != null) p.requestDisallowInterceptTouchEvent(true);
                    setPressed(false);
                    setAlpha(0.92f);
                }
                if (dragging) moveToClamped(startX + dx, startY + dy);
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                handler.removeCallbacks(longPressTask);
                boolean wasDragging = dragging;
                dragging = false;
                setPressed(false);
                setAlpha(1f);
                if (wasDragging) {
                    if (listener != null) listener.onDragEnd();
                } else if (action == MotionEvent.ACTION_UP && !longPressFired) {
                    performClick();
                }
                return true;
            }

            default:
                return super.onTouchEvent(event);
        }
    }

    @Override
    public boolean performClick() {
        super.performClick();
        if (listener != null) listener.onRotateClick();
        return true;
    }

    private void moveToClamped(float x, float y) {
        ViewParent p = getParent();
        if (!(p instanceof View)) {
            setX(x);
            setY(y);
            return;
        }
        View parent = (View) p;
        float maxX = Math.max(0f, parent.getWidth() - getWidth());
        float maxY = Math.max(0f, parent.getHeight() - getHeight());
        setX(Math.max(0f, Math.min(maxX, x)));
        setY(Math.max(0f, Math.min(maxY, y)));
    }

    @Override
    protected void onDetachedFromWindow() {
        handler.removeCallbacks(longPressTask);
        super.onDetachedFromWindow();
    }
}