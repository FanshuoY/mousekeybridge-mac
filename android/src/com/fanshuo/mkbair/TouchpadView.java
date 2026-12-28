package com.fanshuo.mkbair;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Build;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;

/**
 * 全黑触控板，尽量贴近 Mac 触控板逻辑：
 * - 单指滑动 = 移动指针（带可调指针加速）
 * - 轻点 = 左键（不再支持单指双击拖移）
 * - 双指滑动 = 滚轮（自然滚动方向，带可调滚动加速 + 抬起惯性滚动）
 * - 双指轻点（很快抬手）= 右键
 * - 双指长按后移动 = 按住左键拖拽
 * - 三指上/下/左/右滑 = 调度中心 / App Exposé / 切换桌面或全屏应用
 * - 三指轻点 = 唤起 Mac 文本输入面板（默认开启，可在参数页关闭）
 * - 四指上/下/左/右滑 = 启动台 / 显示桌面 / 切换桌面或全屏应用
 * - 四指轻点 = Mac 端自定义快捷键（默认 Cmd+Q；由原五指自定义快捷键迁移而来）
 * - 五指按下 = 手动进入 Mac 状态信息屏；严格区分 3/4/5 指，六指及以上忽略
 */
public class TouchpadView extends View {
    public interface Listener {
        void onMove(int dx, int dy);

        void onScroll(int delta);

        void onTap();

        void onRightTap();

        void onDragState(boolean down);

        void onGesture(int gid, int fingers);

        void onScrollStart();

        void onInertiaEnd();

        void onEdgeSwipe();

        void onFiveFingerEntry();

        void onThreeFingerTapInput();

        void onInputDismissTouch();
    }

    private Listener listener;

    // 参数
    private float sens = 1f;
    private boolean tapEnabled = true;
    private float tapMaxMovePx = 30f;
    private int tapMaxMs = 220;
    private float scrollStep = 40f;
    private boolean scrollInvert = false;
    private float tpAccel = 0.5f;
    private float scrollAccel = 0.5f;
    private float scrollInertia = 1.0f;
    private boolean twoFingerRight = true;
    private boolean twoDragEnabled = true;
    private int twoDragHoldMs = 200;
    private boolean threeFinger = true;
    private boolean threeTapInput = true;
    private boolean fourTapShortcut = true;
    private boolean fiveFingerEntry = true;
    private boolean edgeSwipeEnabled = true;
    private float edgeSwipeDistPx = 48f;
    private boolean showTouchDots = true;

    // 触点圆圈（每指不同颜色；只做显示，不参与手势判定）
    private static final int MAX_TOUCH_DOTS = 10;
    private static final int[] TOUCH_DOT_COLORS = {
            0xFFFF5252, 0xFFFFB300, 0xFFFFEB3B, 0xFF66BB6A, 0xFF26C6DA,
            0xFF42A5F5, 0xFFAB47BC, 0xFFFF80AB, 0xFF9CCC65, 0xFFB0BEC5
    };
    private final int[] dotIds = new int[MAX_TOUCH_DOTS];
    private final float[] dotX = new float[MAX_TOUCH_DOTS];
    private final float[] dotY = new float[MAX_TOUCH_DOTS];
    private final int[] dotFillColors = new int[TOUCH_DOT_COLORS.length];
    private final int[] dotRingColors = new int[TOUCH_DOT_COLORS.length];
    private int dotCount = 0;
    private final float dotRadiusPx;
    private final Paint dotFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private float slopPx = 18f;
    private float twoTapSlopPx = 15f; // 双指静止/滚动分界：默认 5dp
    private float multiThresholdPx = 170f;
    private static final float EDGE_BUFFER_PX = 10f; // 最侧边判定容差（固定 10px，不是 dp）
    private static final long TWO_TAP_MAX_MS = 80;  // 双指右键窗口：80ms 内抬手
    private float multiTapSlopPx = 33f;             // 四指轻点静止阈值：默认 10dp
    private static final long FOUR_TAP_MAX_MS = 300; // 四指轻点最长时间

    // 单指状态
    private float downX, downY, lastX, lastY;
    private long downTime, lastMoveTime;
    private boolean moved;
    private float accX, accY;

    // 双指状态
    private boolean twoMode;
    private boolean twoTapCandidate;
    private boolean twoScrollFired;
    private boolean twoDragMode;
    private long twoDownTime, twoLastTime;
    private float twoStartCx, twoStartCy, twoLastCx, twoLastCy;
    private float twoVel; // px/ms，正=向下
    private float accScroll;

    // 双指长按拖拽结束后，剩余手指忽略到全部抬起，避免误移动/误点击
    private boolean ignoreSingleUntilUp;

    // 三/四/五指手势（精确区分）
    private boolean multiMode;
    private boolean multiFired;
    private int multiFingers; // 当前多指手势的精确手指数：3/4/5；6+ = 整段忽略
    private float multiStartX, multiStartY;
    private long multiDownTime;
    private boolean multiTapCancelled;
    // 五指按下后等待极短确认窗口，用于排除“六指同时按下”在系统里按 pointer 逐个上报
    private boolean fivePending;
    private static final long FIVE_FINGER_SETTLE_MS = 40;

    // 惯性滚动
    private boolean inertiaRunning;
    private float inertiaVel;
    private float inertiaAcc;
    private long lastInertiaTime;

    // 本段触点消费标记：多指/双指结束后剩余手指不再触发左键轻点
    private boolean suppressTap;

    // 输入面板打开期间：触控板只负责“点未遮住区域退出输入”，不发送任何触控板事件；
    // inputDismissGesture 保证退出那一下及其后续 MOVE/UP 都被吞掉，不穿透成点击。
    private boolean inputCaptureMode;
    private boolean inputDismissGesture;

    // 最侧边单指横滑（台前调度）：边界进入后整段触摸只用于判断触发
    private boolean edgeTouch;
    private int edgeSide; // +1 = 左边缘向右滑，-1 = 右边缘向左滑
    private int edgePointerId = -1;
    private boolean edgeFired;

    private final Runnable inertiaTask = new Runnable() {
        @Override
        public void run() {
            if (!inertiaRunning) return;
            long now = SystemClock.uptimeMillis();
            if (lastInertiaTime == 0) {
                lastInertiaTime = now;
                postOnAnimation(this);
                return;
            }
            float dt = Math.min(32f, Math.max(1f, (float) (now - lastInertiaTime)));
            lastInertiaTime = now;
            inertiaAcc += inertiaVel * dt;
            accScroll += inertiaAcc;
            inertiaAcc = 0;
            flushScroll();
            inertiaVel *= (float) Math.exp(-0.0045 * dt);
            if (Math.abs(inertiaVel) >= 0.025f) {
                postOnAnimation(this);
            } else {
                inertiaRunning = false;
                inertiaVel = 0;
                if (listener != null) listener.onInertiaEnd();
            }
        }
    };

    /** 双指按住不动达到设定时间：进入双指拖拽（按下左键）。 */
    private final Runnable twoHoldTask = new Runnable() {
        @Override
        public void run() {
            if (!twoMode || !twoTapCandidate || twoScrollFired || twoDragMode) return;
            float net = (float) Math.hypot(twoLastCx - twoStartCx, twoLastCy - twoStartCy);
            if (net > twoTapSlopPx) return;
            startTwoDrag();
        }
    };

    /** 五指确认窗口到期：进入 Mac 状态信息屏并锁住本段触摸。 */
    private final Runnable fiveFingerTask = new Runnable() {
        @Override
        public void run() {
            commitFiveFingerPending();
        }
    };

    public TouchpadView(Context c) {
        super(c);
        setBackgroundColor(Color.BLACK);
        float density = getResources().getDisplayMetrics().density;
        dotRadiusPx = 26f * density;
        dotFillPaint.setStyle(Paint.Style.FILL);
        dotRingPaint.setStyle(Paint.Style.STROKE);
        dotRingPaint.setStrokeWidth(2.5f * density);
        // 颜色只算一次，避免高回报率触摸绘制时每帧重复拆包/合成 ARGB
        for (int i = 0; i < TOUCH_DOT_COLORS.length; i++) {
            int col = TOUCH_DOT_COLORS[i];
            int r = Color.red(col);
            int g = Color.green(col);
            int b = Color.blue(col);
            dotFillColors[i] = Color.argb(45, r, g, b);
            dotRingColors[i] = Color.argb(230, r, g, b);
        }
        reloadParams();
    }

    public void setListener(Listener l) {
        listener = l;
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        // 申请左右边缘区域的系统返回手势豁免（Android 10+ 为 best-effort；固定应用时由系统直接屏蔽）
        if (Build.VERSION.SDK_INT >= 29 && getWidth() > 0 && getHeight() > 0) {
            int strip = Math.max(1, Math.round(32f * getResources().getDisplayMetrics().density));
            int w = getWidth();
            int h = getHeight();
            int sw = Math.min(strip, w / 2);
            ArrayList<Rect> rects = new ArrayList<Rect>();
            rects.add(new Rect(0, 0, sw, h));
            rects.add(new Rect(w - sw, 0, w, h));
            setSystemGestureExclusionRects(rects);
        }
    }

    public void reloadParams() {
        Context c = getContext();
        float density = c.getResources().getDisplayMetrics().density;
        sens = Prefs.f(c, Prefs.K_TP_SENS, 1.0f);
        tapEnabled = Prefs.b(c, Prefs.K_TAP_ENABLED, true);
        tapMaxMovePx = Prefs.f(c, Prefs.K_TAP_MAX_MOVE, 10f) * density;
        tapMaxMs = Prefs.i(c, Prefs.K_TAP_MAX_MS, 220);
        scrollStep = Math.max(4f, Prefs.f(c, Prefs.K_SCROLL_STEP, 40f));
        scrollInvert = Prefs.b(c, Prefs.K_SCROLL_INVERT, false);
        tpAccel = Prefs.f(c, Prefs.K_TP_ACCEL, 0.5f);
        scrollAccel = Prefs.f(c, Prefs.K_SCROLL_ACCEL, 0.5f);
        scrollInertia = Prefs.f(c, Prefs.K_SCROLL_INERTIA, 1.0f);
        twoFingerRight = Prefs.b(c, Prefs.K_TWO_FINGER_RIGHT, true);
        twoDragEnabled = Prefs.b(c, Prefs.K_TWO_DRAG, true);
        twoDragHoldMs = Math.max(50, Math.min(2000, Prefs.i(c, Prefs.K_TWO_DRAG_HOLD, 200)));
        threeFinger = Prefs.b(c, Prefs.K_THREE_FINGER, true);
        threeTapInput = Prefs.b(c, Prefs.K_THREE_TAP_INPUT, true);
        fourTapShortcut = Prefs.b(c, Prefs.K_FOUR_TAP_SHORTCUT,
                Prefs.b(c, Prefs.K_LEGACY_THREE_TAP_SHORTCUT,
                        Prefs.b(c, Prefs.K_LEGACY_FIVE_FINGER_GESTURE, true)));
        fiveFingerEntry = Prefs.b(c, Prefs.K_FIVE_FINGER_ENTRY, true);
        edgeSwipeEnabled = Prefs.b(c, Prefs.K_EDGE_SWIPE, true);
        edgeSwipeDistPx = Math.max(1f, Prefs.i(c, Prefs.K_EDGE_DIST, 48) * density);
        showTouchDots = Prefs.b(c, Prefs.K_SHOW_TOUCH_DOTS, true);
        if (!showTouchDots) {
            dotCount = 0;
            invalidate();
        }
        slopPx = 6f * density;
        twoTapSlopPx = 5f * density;
        multiThresholdPx = 56f * density;
        multiTapSlopPx = 10f * density;
    }

    private void cancelInertia() {
        inertiaRunning = false;
        inertiaVel = 0;
        inertiaAcc = 0;
        removeCallbacks(inertiaTask);
    }

    private void cancelTwoHold() {
        removeCallbacks(twoHoldTask);
    }

    private void resetAll() {
        cancelTwoHold();
        moved = false;
        twoMode = false;
        twoTapCandidate = false;
        twoScrollFired = false;
        twoDragMode = false;
        ignoreSingleUntilUp = false;
        cancelFivePending();
        multiMode = false;
        multiFired = false;
        multiFingers = 0;
        multiDownTime = 0;
        multiTapCancelled = false;
        suppressTap = false;
        accX = 0;
        accY = 0;
        accScroll = 0;
        twoVel = 0;
        edgeTouch = false;
        edgeSide = 0;
        edgePointerId = -1;
        edgeFired = false;
    }

    private float centroidX(MotionEvent e) {
        float s = 0;
        int n = e.getPointerCount();
        for (int i = 0; i < n; i++) s += e.getX(i);
        return s / n;
    }

    private float centroidY(MotionEvent e) {
        float s = 0;
        int n = e.getPointerCount();
        for (int i = 0; i < n; i++) s += e.getY(i);
        return s / n;
    }

    /** 双指拖拽中只取前两根手指的质心，忽略意外落下的额外手指。 */
    private float firstTwoCentroidX(MotionEvent e) {
        if (e.getPointerCount() < 2) return e.getX(0);
        return (e.getX(0) + e.getX(1)) * 0.5f;
    }

    private float firstTwoCentroidY(MotionEvent e) {
        if (e.getPointerCount() < 2) return e.getY(0);
        return (e.getY(0) + e.getY(1)) * 0.5f;
    }

    private void flushScroll() {
        if (listener == null) {
            accScroll = 0;
            return;
        }
        int dir = scrollInvert ? -1 : 1;
        while (accScroll >= scrollStep) {
            accScroll -= scrollStep;
            listener.onScroll(dir);
        }
        while (accScroll <= -scrollStep) {
            accScroll += scrollStep;
            listener.onScroll(-dir);
        }
    }

    private void startInertia(float velPxPerMs) {
        if (scrollInertia <= 0f || Math.abs(velPxPerMs) < 0.03f) return;
        float k = Math.min(2f, scrollInertia);
        inertiaVel = velPxPerMs * k;
        inertiaAcc = 0;
        lastInertiaTime = 0;
        inertiaRunning = true;
        removeCallbacks(inertiaTask);
        postOnAnimation(inertiaTask);
    }

    private void startTwoMode(MotionEvent e) {
        cancelTwoHold();
        twoMode = true;
        twoTapCandidate = true;
        twoScrollFired = false;
        twoDragMode = false;
        twoDownTime = e.getEventTime();
        twoLastTime = e.getEventTime();
        twoStartCx = twoLastCx = centroidX(e);
        twoStartCy = twoLastCy = centroidY(e);
        twoVel = 0;
        accScroll = 0;
        if (twoDragEnabled && twoDragHoldMs > 0) {
            postDelayed(twoHoldTask, twoDragHoldMs);
        }
    }

    private void startTwoDrag() {
        if (twoDragMode) return;
        cancelTwoHold();
        twoDragMode = true;
        twoTapCandidate = false;
        suppressTap = true;
        lastX = twoLastCx;
        lastY = twoLastCy;
        lastMoveTime = SystemClock.uptimeMillis();
        if (listener != null) listener.onDragState(true);
    }

    private void startMultiMode(MotionEvent e, int fingers) {
        cancelTwoHold();
        multiMode = true;
        multiFingers = fingers;
        multiFired = false;
        multiStartX = centroidX(e);
        multiStartY = centroidY(e);
        multiDownTime = e.getEventTime();
        multiTapCancelled = fingers != 3 && fingers != 4;
        twoMode = false;
        twoTapCandidate = false;
        twoScrollFired = false;
        twoDragMode = false;
        if (fingers >= 5) suppressTap = true;
    }

    private void cancelFivePending() {
        removeCallbacks(fiveFingerTask);
        fivePending = false;
    }

    /** 触发五指信息屏入口（每段触摸只触发一次），并锁住本段触摸防止回退成四指手势。 */
    private void commitFiveFingerPending() {
        if (!fivePending) return;
        removeCallbacks(fiveFingerTask);
        fivePending = false;
        if (multiFingers != 5 || multiFired) return;
        multiFired = true;
        suppressTap = true;
        if (fiveFingerEntry && listener != null) listener.onFiveFingerEntry();
    }

    /** 四指轻点：恰好四指、未滑动、短时间抬起；触发自定义快捷键。 */
    private boolean tryFireFourFingerTap(MotionEvent e, long now) {
        if (multiFingers != 4 || multiFired || fivePending || multiTapCancelled || !fourTapShortcut) return false;
        if (now - multiDownTime > FOUR_TAP_MAX_MS) return false;
        float dx = centroidX(e) - multiStartX;
        float dy = centroidY(e) - multiStartY;
        if ((float) Math.hypot(dx, dy) > multiTapSlopPx) return false;
        multiFired = true;
        suppressTap = true;
        if (listener != null) listener.onGesture(Proto.G_CUSTOM_SHORTCUT, 4);
        return true;
    }

    /** 三指轻点：恰好三指、未滑动、短时间抬起；唤起 Mac 文本输入面板。 */
    private boolean tryFireThreeFingerTap(MotionEvent e, long now) {
        if (multiFingers != 3 || multiFired || fivePending || multiTapCancelled || !threeTapInput) return false;
        if (now - multiDownTime > FOUR_TAP_MAX_MS) return false;
        float dx = centroidX(e) - multiStartX;
        float dy = centroidY(e) - multiStartY;
        if ((float) Math.hypot(dx, dy) > multiTapSlopPx) return false;
        multiFired = true;
        suppressTap = true;
        if (listener != null) listener.onThreeFingerTapInput();
        return true;
    }

    /** 多指数量变化：严格按 3/4/5 指区分，六指及以上整段忽略，已触发后不再响应追加手指。 */
    private void onMultiPointerAdded(MotionEvent e, int fingers) {
        if (!multiMode) startMultiMode(e, fingers);
        if (fingers >= 6) {
            cancelFivePending();
            multiFingers = fingers;
            multiFired = true;
            suppressTap = true;
            return;
        }
        if (multiFired) {
            multiFingers = fingers;
            suppressTap = true;
            return;
        }
        if (fingers == 5) {
            multiFingers = 5;
            suppressTap = true;
            if (!fiveFingerEntry) {
                // 关闭开关时五指仍然是独立手势，不回退为四指，也不触发任何动作
                multiFired = true;
                return;
            }
            if (!fivePending) {
                fivePending = true;
                removeCallbacks(fiveFingerTask);
                postDelayed(fiveFingerTask, FIVE_FINGER_SETTLE_MS);
            }
            return;
        }
        if (fingers == 4) {
            // 3 → 4：重设起点和计时，保证只有恰好 4 指参与四指轻点/四指手势判定
            multiFingers = 4;
            multiStartX = centroidX(e);
            multiStartY = centroidY(e);
            multiDownTime = e.getEventTime();
            multiTapCancelled = false;
            return;
        }
        multiFingers = 3;
        multiStartX = centroidX(e);
        multiStartY = centroidY(e);
        multiDownTime = e.getEventTime();
        multiTapCancelled = false; // 三指轻点候选；移动超过阈值或在 MOVE 中取消
    }

    private void sendSingleMove(float x, float y, long eventTime) {
        float dx;
        float dy;
        if (!moved) {
            // 轻点时间内：以“轻点最大移动”为无光标死区，只把超过阈值的部分转成指针位移；
            // 超过轻点最长时间仍未移动：已不可能算轻点，阈值回落到 6dp（设置更小时按设置值）。
            float threshold = (eventTime - downTime <= tapMaxMs)
                    ? tapMaxMovePx
                    : Math.min(slopPx, tapMaxMovePx);
            float d = (float) Math.hypot(x - downX, y - downY);
            if (d > threshold) {
                moved = true;
                float k = (d - threshold) / d;
                dx = (x - downX) * k;
                dy = (y - downY) * k;
            } else {
                return;
            }
        } else {
            dx = x - lastX;
            dy = y - lastY;
        }
        long dtMs = Math.max(1, eventTime - lastMoveTime);
        lastMoveTime = eventTime;
        float speed = (float) (Math.hypot(dx, dy) / dtMs); // px/ms
        float gain = sens * (1f + tpAccel * Math.min(2f, speed / 1.5f));
        accX += dx * gain;
        accY += dy * gain;
        int ix = (int) accX;
        int iy = (int) accY;
        if (ix != 0 || iy != 0) {
            accX -= ix;
            accY -= iy;
            if (listener != null) listener.onMove(ix, iy);
        }
        lastX = x;
        lastY = y;
    }

    /** 拖拽状态下的位移发送（抽成独立方法以便逐点处理历史触点）。 */
    private void sendDragMove(float x, float y) {
        float dx = x - lastX;
        float dy = y - lastY;
        lastX = x;
        lastY = y;
        accX += dx * sens;
        accY += dy * sens;
        int ix = (int) accX;
        int iy = (int) accY;
        if (ix != 0 || iy != 0) {
            accX -= ix;
            accY -= iy;
            if (listener != null) listener.onMove(ix, iy);
        }
    }

    private void fireMultiGesture(float dx, float dy) {
        int n = multiFingers;
        if (n != 3 && n != 4) return;
        int gid;
        if (Math.abs(dx) > Math.abs(dy)) {
            gid = dx > 0 ? Proto.G_SPACE_LEFT : Proto.G_SPACE_RIGHT;
        } else {
            if (n == 4) {
                gid = dy < 0 ? Proto.G_LAUNCHPAD : Proto.G_SHOW_DESKTOP;
            } else {
                gid = dy < 0 ? Proto.G_MISSION_CONTROL : Proto.G_APP_EXPOSE;
            }
        }
        multiFired = true;
        suppressTap = true;
        if (threeFinger && listener != null) listener.onGesture(gid, n);
    }

    private void syncTouchDots(MotionEvent e, int skipIndex) {
        int n = e.getPointerCount();
        int count = 0;
        for (int i = 0; i < n && count < MAX_TOUCH_DOTS; i++) {
            if (i == skipIndex) continue;
            dotIds[count] = e.getPointerId(i);
            dotX[count] = e.getX(i);
            dotY[count] = e.getY(i);
            count++;
        }
        dotCount = count;
    }

    private void clearTouchDots() {
        dotCount = 0;
    }

    /** 输入面板打开期间设为 true：触控板不再发送任何事件，只把第一次触摸当作“退出输入”。 */
    public void setInputCaptureMode(boolean on) {
        if (inputCaptureMode == on) return;
        inputCaptureMode = on;
        cancelInertia();
        if (twoDragMode) {
            twoDragMode = false;
            if (listener != null) listener.onDragState(false);
        }
        resetAll();
        clearTouchDots();
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (!showTouchDots || dotCount == 0) return;
        for (int i = 0; i < dotCount; i++) {
            int idx = dotIds[i] % TOUCH_DOT_COLORS.length;
            if (idx < 0) idx += TOUCH_DOT_COLORS.length;
            dotFillPaint.setColor(dotFillColors[idx]);
            dotRingPaint.setColor(dotRingColors[idx]);
            canvas.drawCircle(dotX[i], dotY[i], dotRadiusPx, dotFillPaint);
            canvas.drawCircle(dotX[i], dotY[i], dotRadiusPx, dotRingPaint);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        long now = e.getEventTime();
        if (inputDismissGesture) {
            // 触发“退出输入”的那一次触摸整段吞掉，避免抬手后残留事件变成点击/移动
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                inputDismissGesture = false;
            }
            return true;
        }
        if (inputCaptureMode) {
            if (action == MotionEvent.ACTION_DOWN) {
                inputDismissGesture = true;
                if (listener != null) listener.onInputDismissTouch();
            }
            return true;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (showTouchDots && dotCount != 0) {
                clearTouchDots();
                invalidate();
            }
        } else if (action == MotionEvent.ACTION_POINTER_UP) {
            if (showTouchDots) {
                syncTouchDots(e, e.getActionIndex());
                invalidate();
            }
        } else if (showTouchDots) {
            syncTouchDots(e, -1);
            invalidate();
        }
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                cancelInertia();
                resetAll();
                downX = lastX = e.getX();
                downY = lastY = e.getY();
                downTime = now;
                lastMoveTime = now;
                // 最侧边判定：屏幕最左/最右边界向内固定 10px 容差
                if (edgeSwipeEnabled && getWidth() > 0) {
                    if (downX <= EDGE_BUFFER_PX) {
                        edgeTouch = true;
                        edgeSide = 1;
                        edgePointerId = e.getPointerId(0);
                        return true;
                    } else if (downX >= getWidth() - EDGE_BUFFER_PX) {
                        edgeTouch = true;
                        edgeSide = -1;
                        edgePointerId = e.getPointerId(0);
                        return true;
                    }
                }
                return true;

            case MotionEvent.ACTION_POINTER_DOWN:
                if (edgeTouch || ignoreSingleUntilUp) return true;
                if (twoDragMode) return true; // 拖拽中忽略额外手指，保持原两指质心
                if (e.getPointerCount() >= 3) {
                    onMultiPointerAdded(e, e.getPointerCount());
                } else if (e.getPointerCount() == 2) {
                    if (!multiMode && !twoMode) startTwoMode(e);
                }
                return true;

            case MotionEvent.ACTION_MOVE:
                if (edgeTouch) {
                    // 从最侧边进入的触摸整段吞掉：不移动、不点击、不滚动；
                    // 只按初始点到当前点的向内横向净位移判断是否触发一次。
                    int idx = e.findPointerIndex(edgePointerId);
                    if (!edgeFired && e.getPointerCount() == 1 && idx >= 0) {
                        float inward = edgeSide * (e.getX(idx) - downX);
                        if (inward >= edgeSwipeDistPx) {
                            edgeFired = true;
                            suppressTap = true;
                            if (listener != null) listener.onEdgeSwipe();
                        }
                    }
                    return true;
                }
                if (ignoreSingleUntilUp) return true;

                if (twoDragMode) {
                    float cx = firstTwoCentroidX(e);
                    float cy = firstTwoCentroidY(e);
                    sendDragMove(cx, cy);
                    twoLastCx = cx;
                    twoLastCy = cy;
                    twoLastTime = now;
                    return true;
                }

                if (multiMode || e.getPointerCount() >= 3) {
                    if (!multiMode) {
                        int cnt = e.getPointerCount();
                        if (cnt == 3 || cnt == 4) {
                            startMultiMode(e, cnt);
                        } else {
                            return true;
                        }
                    }
                    if (!multiFired && !fivePending && (multiFingers == 3 || multiFingers == 4)
                            && e.getPointerCount() == multiFingers) {
                        float cx = centroidX(e);
                        float cy = centroidY(e);
                        float dx = cx - multiStartX;
                        float dy = cy - multiStartY;
                        if ((multiFingers == 3 || multiFingers == 4)
                                && (float) Math.hypot(dx, dy) > multiTapSlopPx) {
                            multiTapCancelled = true;
                        }
                        if (Math.max(Math.abs(dx), Math.abs(dy)) >= multiThresholdPx) {
                            fireMultiGesture(dx, dy);
                        }
                    }
                    return true;
                }

                if (twoMode || e.getPointerCount() >= 2) {
                    if (!twoMode) startTwoMode(e);
                    float cx = centroidX(e);
                    float cy = centroidY(e);
                    float dy = cy - twoLastCy;
                    long dt = Math.max(1, now - twoLastTime);
                    float instVel = dy / dt;
                    twoVel = twoVel * 0.6f + instVel * 0.4f;
                    twoLastCx = cx;
                    twoLastCy = cy;
                    twoLastTime = now;
                    // 用相对起点的质心净位移，而不是累计路程，避免按住时轻微抖动被累加
                    float net = (float) Math.hypot(cx - twoStartCx, cy - twoStartCy);
                    if (twoTapCandidate && net > twoTapSlopPx) {
                        twoTapCandidate = false;
                        cancelTwoHold();
                    }
                    if (!twoTapCandidate) {
                        boolean justStarted = !twoScrollFired;
                        twoScrollFired = true;
                        if (justStarted && listener != null) listener.onScrollStart();
                        float speedBoost = 1f + scrollAccel * Math.min(2f, Math.abs(twoVel) / 1.5f);
                        accScroll += dy * speedBoost;
                        flushScroll();
                    }
                    return true;
                }

                // 单指移动：先处理历史触点，再处理当前点
                if (inertiaRunning) cancelInertia();
                for (int h = 0; h < e.getHistorySize(); h++) {
                    sendSingleMove(e.getHistoricalX(h), e.getHistoricalY(h), e.getHistoricalEventTime(h));
                }
                sendSingleMove(e.getX(), e.getY(), now);
                return true;

            case MotionEvent.ACTION_POINTER_UP: {
                if (edgeTouch) return true;
                if (multiMode) {
                    // 五指极快轻点（短于确认窗口）在第一次抬起时立即提交；6 指已取消则不会触发
                    if (fivePending) commitFiveFingerPending();
                    else if (!tryFireFourFingerTap(e, now)) tryFireThreeFingerTap(e, now);
                    multiFired = true;
                    suppressTap = true;
                    return true;
                }
                if (twoMode) {
                    cancelTwoHold();
                    if (twoDragMode) {
                        // 任一手指抬起：立即结束拖拽；剩余手指忽略到全部抬起
                        twoDragMode = false;
                        if (listener != null) listener.onDragState(false);
                        twoMode = false;
                        twoTapCandidate = false;
                        suppressTap = true;
                        moved = true;
                        ignoreSingleUntilUp = true;
                        return true;
                    }
                    float cxUp = centroidX(e);
                    float cyUp = centroidY(e);
                    float netUp = (float) Math.hypot(cxUp - twoStartCx, cyUp - twoStartCy);
                    if (twoTapCandidate && twoFingerRight && !twoScrollFired
                            && now - twoDownTime <= TWO_TAP_MAX_MS
                            && netUp <= twoTapSlopPx) {
                        if (listener != null) listener.onRightTap();
                    } else if (twoScrollFired) {
                        startInertia(twoVel);
                    }
                    twoMode = false;
                    twoTapCandidate = false;
                    suppressTap = true;
                    moved = true;
                    // 双指滚动/右键结束后，剩余单指也忽略到全部抬起，避免误拖动光标
                    ignoreSingleUntilUp = true;
                    int idx = e.getActionIndex();
                    int remain = idx == 0 ? 1 : 0;
                    if (remain < e.getPointerCount()) {
                        lastX = e.getX(remain);
                        lastY = e.getY(remain);
                        lastMoveTime = now;
                    }
                }
                return true;
            }

            case MotionEvent.ACTION_UP:
                if (edgeTouch) {
                    resetAll();
                    return true;
                }
                if (ignoreSingleUntilUp) {
                    resetAll();
                    return true;
                }
                if (twoDragMode) {
                    twoDragMode = false;
                    if (listener != null) listener.onDragState(false);
                    resetAll();
                    return true;
                }
                if (multiMode || suppressTap || twoMode) {
                    resetAll();
                    return true;
                }
                if (!moved && tapEnabled && now - downTime <= tapMaxMs && listener != null) {
                    float dist = (float) Math.hypot(e.getX() - downX, e.getY() - downY);
                    if (dist <= tapMaxMovePx) {
                        listener.onTap();
                    }
                }
                resetAll();
                return true;

            case MotionEvent.ACTION_CANCEL:
                cancelInertia();
                if (twoDragMode) {
                    twoDragMode = false;
                    if (listener != null) listener.onDragState(false);
                }
                resetAll();
                return true;

            default:
                return super.onTouchEvent(e);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        // 视图从窗口移除（退出触控板模式/Activity 销毁）时释放所有进行中的状态与定时任务
        cancelInertia();
        if (twoDragMode) {
            twoDragMode = false;
            if (listener != null) listener.onDragState(false);
        }
        resetAll();
        clearTouchDots();
        inputCaptureMode = false;
        inputDismissGesture = false;
        super.onDetachedFromWindow();
    }
}
