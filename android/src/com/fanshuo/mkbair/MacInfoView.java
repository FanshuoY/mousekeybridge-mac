package com.fanshuo.mkbair;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/**
 * 闲置状态下的 Mac 硬件信息屏：纯黑背景 + 深色磨砂卡片（保留右上角强调色渐变）。
 * 第一次触摸只触发唤醒（不操作触控板），由 MainActivity 负责淡出并恢复触控板。
 */
public class MacInfoView extends View {
    public interface Listener {
        void onWakeRequested();
    }

    private static final int TEXT_PRIMARY = 0xFFF5F5F7;
    private static final int TEXT_SECONDARY = 0xC8F5F5F7;
    private static final int TEXT_TERTIARY = 0xA6F5F5F7;
    private static final int CARD_BORDER = 0x26FFFFFF;
    private static final int ACCENT_BLUE = 0xFF4DA3FF;
    private static final int ACCENT_PURPLE = 0xFFBF5AF2;
    private static final int ACCENT_GREEN = 0xFF30D158;
    private static final int ACCENT_ORANGE = 0xFFFF9F0A;
    private static final int ACCENT_RED = 0xFFFF453A;
    private static final int ACCENT_YELLOW = 0xFFFFD60A;
    private static final int ICON_CPU = 0;
    private static final int ICON_GPU = 1;
    private static final int ICON_MEM = 2;
    private static final int ICON_DISK = 3;
    private static final int HIST_LEN = 120; // 约 120 秒（Mac 约 1Hz 一包，保留最近 120 个采样点）
    private static final long STALE_MS = 3500;
    private static final String FOOTER_OFFLINE = "你的 Mac 已运行 -- · 轻触屏幕返回触控板";

    private static final class CardShader {
        final float l, t, r, b;
        final int accent;
        final Shader fill;
        final Shader glow;

        CardShader(float l, float t, float r, float b, int accent, Shader fill, Shader glow) {
            this.l = l;
            this.t = t;
            this.r = r;
            this.b = b;
            this.accent = accent;
            this.fill = fill;
            this.glow = glow;
        }
    }

    private Listener listener;
    private boolean wakeEnabled = false;
    private boolean handlingWakeGesture = false;
    private boolean connected = false;
    private boolean windowVisible = false;
    private SysInfo stats;
    private long statsAtElapsed = 0;

    private final float density;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm", Locale.CHINA);
    private final SimpleDateFormat dateFmt = new SimpleDateFormat("M月d日 EEEE", Locale.CHINA);
    private final SimpleDateFormat updateFmt = new SimpleDateFormat("HH:mm:ss", Locale.CHINA);

    private final Paint bgPaint = new Paint();
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint clockPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clipPath = new Path();
    private final Path sparkPath = new Path();
    private final RectF rect = new RectF();
    private final RectF[] cardRects = {new RectF(), new RectF(), new RectF(), new RectF()};
    private final RectF procRect = new RectF();
    private final ArrayList<CardShader> cardShaders = new ArrayList<>();
    private final float[] histCpu = new float[HIST_LEN];
    private final float[] histGpu = new float[HIST_LEN];
    private int histHead = 0;
    private int histCount = 0;
    private long lastHistAtMs = 0;

    private final Typeface fontRegular = Typeface.create("sans-serif", Typeface.NORMAL);
    private final Typeface fontMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    // 平滑过渡的显示值
    private float dispCpu, dispGpu, dispMem, dispDisk, dispLoad;
    private ValueAnimator animator;

    // 每帧绘制缓存（避免 onDraw / 动画期间重复分配对象和格式化字符串）
    private long clockSec = -1L;
    private String clockText = "";
    private String dateText = "";
    private String clockFitText;
    private float clockFitMaxW, clockFitDesired, clockFitSpacing, clockFitResult;
    private String cachedHostLabel = "Mac 已连接";
    private String cachedUpdateText = "";
    private String cachedFooter = FOOTER_OFFLINE;
    private String cachedCpuLabel = "CPU";
    private String cachedGpuLabel = "GPU";
    private String cachedMemLabel = "内存";
    private String cachedDiskLabel = "磁盘";
    private String cachedCpuCoreText = "CPU";
    private String cachedCpuSub = "等待 Mac 数据";
    private int cachedCpuSubKey = Integer.MIN_VALUE;
    private String cachedMemSubtitle = "等待 Mac 数据";
    private String cachedDiskSubtitle = "等待 Mac 数据";
    private String cachedDiskIO = null;
    private String cachedGpuSub = "等待 Mac 数据";
    private String cachedMemDetail = null;
    private int cachedMemDetailColor = TEXT_SECONDARY;
    private final String[] procCpuText = new String[SysInfo.EXT4_MAX_PROCS];
    private final String[] procMemText = new String[SysInfo.EXT4_MAX_PROCS];
    private final String[] procShownNames = new String[SysInfo.EXT4_MAX_PROCS];
    private SysInfo procNamesStats;
    private float procNamesMax = Float.NaN;
    private float detailSizeCacheW = -1f;
    private float detailSizeCache = 11.5f;
    private final String[] cardLabelSrc = new String[4];
    private final String[] cardLabelShown = new String[4];
    private final float[] cardLabelMaxW = {Float.NaN, Float.NaN, Float.NaN, Float.NaN};

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            invalidate();
            if (canTick()) {
                handler.postDelayed(this, 1000);
            }
        }
    };

    public MacInfoView(Context c) {
        super(c);
        density = getResources().getDisplayMetrics().density;
        bgPaint.setColor(Color.BLACK);
        bgPaint.setStyle(Paint.Style.FILL);
        fillPaint.setDither(true);
        glowPaint.setDither(true);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(1f);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        strokePaint.setStrokeJoin(Paint.Join.ROUND);
        clockPaint.setTypeface(fontMedium);
        clockPaint.setTextAlign(Paint.Align.LEFT);
        clockPaint.setStyle(Paint.Style.STROKE);
        clockPaint.setStrokeCap(Paint.Cap.ROUND);
        clockPaint.setStrokeJoin(Paint.Join.ROUND);
        clockPaint.setColor(0xE6F5F5F7);
        setBackgroundColor(Color.BLACK);
        setWillNotDraw(false);
    }

    public void setListener(Listener l) {
        listener = l;
    }

    public void setWakeEnabled(boolean enabled) {
        wakeEnabled = enabled;
        if (enabled) handlingWakeGesture = false;
    }

    public void setConnected(boolean c) {
        if (connected != c) {
            connected = c;
            if (!c) resetHistory();
            invalidate();
        }
    }

    public void setStats(SysInfo info) {
        stats = info;
        long now = SystemClock.elapsedRealtime();
        statsAtElapsed = info == null ? 0 : now;
        if (info == null) {
            resetHistory();
        } else {
            if (lastHistAtMs > 0 && now - lastHistAtMs > 2000) resetHistory();
            histCpu[histHead] = clamp(info.cpuPct, 0f, 100f);
            histGpu[histHead] = gpuPct(info);
            histHead = (histHead + 1) % HIST_LEN;
            if (histCount < HIST_LEN) histCount++;
            lastHistAtMs = now;
        }
        refreshCachedTexts(info);
        if (getVisibility() == VISIBLE && windowVisible) {
            animateTo(info);
        } else {
            if (animator != null) {
                animator.cancel();
                animator = null;
            }
            applyTargetsNow(info);
        }
        invalidate();
    }

    /** 每秒收到新状态包时集中生成所有展示字符串，避免 onDraw 每帧重复格式化/分配。 */
    private void refreshCachedTexts(SysInfo info) {
        if (info == null) {
            cachedHostLabel = "Mac 已连接";
            cachedUpdateText = "";
            cachedFooter = FOOTER_OFFLINE;
            cachedCpuLabel = "CPU";
            cachedGpuLabel = "GPU";
            cachedMemLabel = "内存";
            cachedDiskLabel = "磁盘";
            cachedCpuCoreText = "CPU";
            cachedCpuSub = "等待 Mac 数据";
            cachedCpuSubKey = Integer.MIN_VALUE;
            cachedMemSubtitle = "等待 Mac 数据";
            cachedDiskSubtitle = "等待 Mac 数据";
            cachedDiskIO = null;
            cachedGpuSub = "等待 Mac 数据";
            cachedMemDetail = null;
            cachedMemDetailColor = TEXT_SECONDARY;
            procNamesStats = null;
            return;
        }
        if (info.hasExt && info.hostName != null && info.hostName.length() > 0) {
            cachedHostLabel = ellipsize(info.hostName, 20);
        } else {
            cachedHostLabel = "Mac 已连接";
        }
        cachedUpdateText = "更新于 " + updateFmt.format(new Date(info.receivedAtWallMs));
        cachedFooter = "你的 Mac 已运行 " + (info.hasExt ? fmtUptime(info.uptimeSec) : "--")
                + " · 轻触屏幕返回触控板";
        cachedCpuLabel = hardwareLabel("CPU", info.cpuModel);
        cachedGpuLabel = hardwareLabel("GPU", info.gpuModel);
        cachedMemLabel = hardwareLabel("内存", info.memModel);
        cachedDiskLabel = hardwareLabel("磁盘", info.diskModel);
        cachedCpuCoreText = info.cpuCores > 0 ? info.cpuCores + " 核" : "CPU";
        cachedCpuSubKey = Integer.MIN_VALUE;

        StringBuilder memSub = new StringBuilder();
        memSub.append(fmtMB(info.memUsedMB)).append(" / ").append(fmtMB(info.memTotalMB));
        if (info.hasExt) memSub.append(" · 交换 ").append(fmtMB(info.swapUsedMB));
        cachedMemSubtitle = memSub.toString();

        String usage = fmtMB(info.diskUsedMB) + " / " + fmtMB(info.diskTotalMB);
        if (info.diskName != null && info.diskName.length() > 0) {
            cachedDiskSubtitle = info.diskName + " · " + usage;
        } else {
            cachedDiskSubtitle = usage;
        }
        cachedDiskIO = info.hasExt
                ? "读 " + fmtRate((float) info.diskReadKBps) + " · 写 " + fmtRate((float) info.diskWriteKBps)
                : null;

        if (!info.hasExt3) {
            cachedGpuSub = "需 Mac 1.13.1+";
        } else {
            String vram = "";
            if (info.gpuVramTotalMB > 0) {
                vram = "显存 " + fmtMB(info.gpuVramUsedMB) + " / " + fmtMB(info.gpuVramTotalMB);
            } else if (info.gpuVramUsedMB > 0) {
                vram = "显存 " + fmtMB(info.gpuVramUsedMB);
            }
            if (info.gpuUtilX10 < 0) cachedGpuSub = vram.length() > 0 ? vram : "驱动未提供 GPU 数据";
            else cachedGpuSub = vram.length() > 0 ? vram : "实时利用率";
        }

        if (!info.hasExt2) {
            cachedMemDetail = null;
            cachedMemDetailColor = TEXT_SECONDARY;
        } else {
            StringBuilder sb = new StringBuilder();
            String pressure = null;
            if (info.memPressureLevel == 1) pressure = "正常";
            else if (info.memPressureLevel == 2) pressure = "警告";
            else if (info.memPressureLevel == 4) pressure = "严重";
            if (pressure != null) sb.append("压力 ").append(pressure);
            if (info.compressedMB > 0) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append("压缩 ").append(fmtMB(info.compressedMB));
            }
            cachedMemDetail = sb.length() > 0 ? sb.toString() : null;
            cachedMemDetailColor = info.memPressureLevel == 4 ? ACCENT_RED
                    : (info.memPressureLevel == 2 ? ACCENT_ORANGE : TEXT_SECONDARY);
        }

        SysInfo.ProcInfo[] list = info.processes;
        int total = list == null ? 0 : Math.min(list.length, SysInfo.EXT4_MAX_PROCS);
        for (int i = 0; i < total; i++) {
            SysInfo.ProcInfo p = list[i];
            if (p == null) {
                procCpuText[i] = "";
                procMemText[i] = "";
                procShownNames[i] = "";
            } else {
                procCpuText[i] = String.format(Locale.US, "%.1f%%", p.cpuPct);
                procMemText[i] = fmtMB(p.memMB);
                procShownNames[i] = null;
            }
        }
        procNamesStats = null;
    }

    private void resetHistory() {
        histHead = 0;
        histCount = 0;
        lastHistAtMs = 0;
    }

    private void applyTargetsNow(SysInfo info) {
        if (info == null) {
            dispCpu = dispGpu = dispMem = dispDisk = dispLoad = 0f;
            return;
        }
        dispCpu = clamp(info.cpuPct, 0f, 100f);
        dispGpu = gpuPct(info);
        dispMem = info.memTotalMB > 0 ? clamp(info.memUsedMB * 100f / info.memTotalMB, 0f, 100f) : 0f;
        dispDisk = info.diskTotalMB > 0 ? clamp(info.diskUsedMB * 100f / info.diskTotalMB, 0f, 100f) : 0f;
        dispLoad = Math.max(0, info.load1);
    }

    private boolean isFresh() {
        return connected && stats != null
                && SystemClock.elapsedRealtime() - statsAtElapsed <= STALE_MS;
    }

    private void animateTo(SysInfo info) {
        float tCpu = 0, tGpu = 0, tMem = 0, tDisk = 0, tLoad = 0;
        if (info != null) {
            tCpu = clamp(info.cpuPct, 0f, 100f);
            tGpu = gpuPct(info);
            tMem = info.memTotalMB > 0 ? clamp(info.memUsedMB * 100f / info.memTotalMB, 0f, 100f) : 0f;
            tDisk = info.diskTotalMB > 0 ? clamp(info.diskUsedMB * 100f / info.diskTotalMB, 0f, 100f) : 0f;
            tLoad = Math.max(0, info.load1);
        }
        final float sCpu = dispCpu, sGpu = dispGpu, sMem = dispMem, sDisk = dispDisk, sLoad = dispLoad;
        final float eCpu = tCpu, eGpu = tGpu, eMem = tMem, eDisk = tDisk, eLoad = tLoad;
        if (animator != null) animator.cancel();
        animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(320);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                float f = (Float) a.getAnimatedValue();
                dispCpu = sCpu + (eCpu - sCpu) * f;
                dispGpu = sGpu + (eGpu - sGpu) * f;
                dispMem = sMem + (eMem - sMem) * f;
                dispDisk = sDisk + (eDisk - sDisk) * f;
                dispLoad = sLoad + (eLoad - sLoad) * f;
                invalidate();
            }
        });
        animator.start();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        windowVisible = getWindowVisibility() == VISIBLE;
        syncTicker();
    }

    @Override
    protected void onDetachedFromWindow() {
        windowVisible = false;
        handler.removeCallbacks(ticker);
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
        super.onDetachedFromWindow();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        syncTicker();
    }

    @Override
    public void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        windowVisible = visibility == VISIBLE;
        syncTicker();
        if (windowVisible && getVisibility() == VISIBLE) invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        // 尺寸变化后卡片位置/宽度变化，清空几何相关的 Shader / 文本缓存
        cardShaders.clear();
        detailSizeCacheW = -1f;
        for (int i = 0; i < 4; i++) {
            cardLabelMaxW[i] = Float.NaN;
        }
        procNamesMax = Float.NaN;
    }

    private boolean canTick() {
        return isAttachedToWindow() && windowVisible && getVisibility() == VISIBLE;
    }

    private void syncTicker() {
        handler.removeCallbacks(ticker);
        if (canTick()) {
            handler.post(ticker);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            if (!wakeEnabled) return false;
            handlingWakeGesture = true;
            if (listener != null) listener.onWakeRequested();
            return true;
        }
        if (!handlingWakeGesture) return false;
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            handlingWakeGesture = false;
            return true;
        }
        return true;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (getWidth() <= 0 || getHeight() <= 0) return;

        float w = getWidth() / density;
        float h = getHeight() / density;
        canvas.save();
        canvas.scale(density, density);

        drawBackground(canvas, w, h);
        boolean landscape = w > h * 1.18f;
        boolean fresh = isFresh();
        long nowWall = System.currentTimeMillis();
        updateClockStrings(nowWall);
        String clock = clockText;
        String date = dateText;

        float pad = clamp(Math.min(w, h) * 0.055f, 16f, 26f);
        float footerY = h - Math.max(14f, pad * 0.72f);
        float gap = 12f;

        float gridLeft, gridTop, gridRight, gridBottom;
        float leftProcTop = -1f, leftProcWidth = 0f;
        if (landscape) {
            float clockColW = Math.min(w * 0.36f, 320f);
            drawStatusRow(canvas, pad, pad + 14f, clockColW - 6f, fresh);

            float clockSize = Math.min(112f, h * 0.31f);
            float clockBaseline = pad + 42f + clockSize * 0.76f;
            drawThinClockText(canvas, clock, pad - 2f, clockBaseline, clockColW - 2f,
                    clockSize, 0.032f);
            float dateBaseline = clockBaseline + Math.max(24f, clockSize * 0.34f);
            drawTextFit(canvas, date, pad, dateBaseline, clockColW - 8f,
                    Math.min(15f, h * 0.045f), TEXT_SECONDARY, fontRegular, Paint.Align.LEFT, 0f);
            leftProcTop = dateBaseline + Math.max(14f, pad * 0.8f);
            leftProcWidth = clockColW;

            gridLeft = pad + clockColW + Math.max(14f, pad * 0.8f);
            gridTop = pad + 4f;
            gridRight = w - pad;
            gridBottom = h - pad - 26f;
        } else {
            drawStatusRow(canvas, pad, pad + 14f, w - pad * 2f, fresh);

            float clockSize = Math.min(82f, w * 0.20f);
            float clockBaseline = pad + 38f + clockSize * 0.76f;
            drawThinClockText(canvas, clock, pad - 2f, clockBaseline, w - pad * 2f + 4f,
                    clockSize, 0.022f);
            float dateBaseline = clockBaseline + Math.max(22f, clockSize * 0.34f);
            drawTextFit(canvas, date, pad, dateBaseline, w - pad * 2f,
                    Math.min(14.5f, w * 0.039f), TEXT_SECONDARY, fontRegular, Paint.Align.LEFT, 0f);

            gridLeft = pad;
            gridTop = dateBaseline + Math.max(18f, pad * 0.8f);
            gridRight = w - pad;
            gridBottom = h - pad - 32f;
        }
        drawFooter(canvas, w * 0.5f, footerY, w - pad * 2f, fresh);

        if (gridRight > gridLeft && gridBottom > gridTop) {
            float gridW = gridRight - gridLeft;
            float gridH = gridBottom - gridTop;
            int cpuAccent = fresh ? levelAccent(ACCENT_BLUE, dispCpu, 85f, 95f) : ACCENT_BLUE;
            int memAccent = fresh ? memAccent() : ACCENT_PURPLE;
            int diskAccent = fresh ? levelAccent(ACCENT_GREEN, dispDisk, 90f, 95f) : ACCENT_GREEN;
            boolean gpuOk = gpuAvailable(fresh);
            int gpuAccent = gpuOk ? levelAccent(ACCENT_YELLOW, dispGpu, 85f, 95f) : ACCENT_YELLOW;
            String gpuValue = gpuOk ? Math.round(dispGpu) + "%" : "--";
            String gpuSub = gpuSubtitle(fresh);
            float gpuFraction = gpuOk ? dispGpu / 100f : 0f;
            String memDetailText = memDetail(fresh);
            int memDetailColor = memDetailColor(fresh);
            String diskDetail = diskIOSubtitle(fresh);
            String cpuLabel = fresh && stats != null ? cachedCpuLabel : "CPU";
            String gpuLabel = fresh && stats != null ? cachedGpuLabel : "GPU";
            String memLabel = fresh && stats != null ? cachedMemLabel : "内存";
            String diskLabel = fresh && stats != null ? cachedDiskLabel : "磁盘";
            if (landscape) {
                float colW = (gridW - gap) * 0.5f;
                float rowH = (gridH - gap) * 0.5f;
                RectF r0 = cardRects[0];
                RectF r1 = cardRects[1];
                RectF r2 = cardRects[2];
                RectF r3 = cardRects[3];
                r0.set(gridLeft, gridTop, gridLeft + colW, gridTop + rowH);
                r1.set(gridLeft + colW + gap, gridTop, gridRight, gridTop + rowH);
                r2.set(gridLeft, gridTop + rowH + gap, gridLeft + colW, gridBottom);
                r3.set(gridLeft + colW + gap, gridTop + rowH + gap, gridRight, gridBottom);
                drawStatCard(canvas, r0, ICON_CPU, cpuAccent, cpuLabel, fresh,
                        fresh ? Math.round(dispCpu) + "%" : "--",
                        cpuSubtitle(fresh), null, TEXT_SECONDARY, histCpu, dispCpu / 100f);
                drawStatCard(canvas, r1, ICON_GPU, gpuAccent, gpuLabel, fresh, gpuValue, gpuSub,
                        null, TEXT_SECONDARY, gpuOk ? histGpu : null, gpuFraction);
                drawStatCard(canvas, r2, ICON_MEM, memAccent, memLabel, fresh,
                        fresh ? Math.round(dispMem) + "%" : "--",
                        memSubtitle(fresh), memDetailText, memDetailColor, null, dispMem / 100f);
                drawStatCard(canvas, r3, ICON_DISK, diskAccent, diskLabel, fresh,
                        fresh ? Math.round(dispDisk) + "%" : "--",
                        diskSubtitle(fresh), diskDetail, TEXT_SECONDARY, null, dispDisk / 100f);
                if (leftProcTop > 0f && leftProcWidth > 0f && gridBottom - leftProcTop > 54f) {
                    procRect.set(pad, leftProcTop, pad + leftProcWidth, gridBottom);
                    drawProcessList(canvas, procRect, fresh);
                }
            } else {
                float rowH = (gridH - gap * 4f) / 5f;
                RectF r0 = cardRects[0];
                RectF r1 = cardRects[1];
                RectF r2 = cardRects[2];
                RectF r3 = cardRects[3];
                r0.set(gridLeft, gridTop, gridRight, gridTop + rowH);
                r1.set(gridLeft, gridTop + (rowH + gap), gridRight, gridTop + rowH * 2 + gap);
                r2.set(gridLeft, gridTop + (rowH + gap) * 2, gridRight, gridTop + rowH * 3 + gap * 2);
                r3.set(gridLeft, gridTop + (rowH + gap) * 3, gridRight, gridTop + rowH * 4 + gap * 3);
                drawStatCard(canvas, r0, ICON_CPU, cpuAccent, cpuLabel, fresh,
                        fresh ? Math.round(dispCpu) + "%" : "--",
                        cpuSubtitle(fresh), null, TEXT_SECONDARY, histCpu, dispCpu / 100f);
                drawStatCard(canvas, r1, ICON_GPU, gpuAccent, gpuLabel, fresh, gpuValue, gpuSub,
                        null, TEXT_SECONDARY, gpuOk ? histGpu : null, gpuFraction);
                drawStatCard(canvas, r2, ICON_MEM, memAccent, memLabel, fresh,
                        fresh ? Math.round(dispMem) + "%" : "--",
                        memSubtitle(fresh), memDetailText, memDetailColor, null, dispMem / 100f);
                drawStatCard(canvas, r3, ICON_DISK, diskAccent, diskLabel, fresh,
                        fresh ? Math.round(dispDisk) + "%" : "--",
                        diskSubtitle(fresh), diskDetail, TEXT_SECONDARY, null, dispDisk / 100f);
                procRect.set(gridLeft, gridTop + (rowH + gap) * 4, gridRight, gridBottom);
                drawProcessList(canvas, procRect, fresh);
            }
        }
        canvas.restore();
    }

    private void updateClockStrings(long nowWall) {
        long sec = nowWall / 1000L;
        if (sec == clockSec) return;
        clockSec = sec;
        Date d = new Date(nowWall);
        clockText = timeFmt.format(d);
        dateText = dateFmt.format(d);
    }

    private void drawBackground(Canvas canvas, float w, float h) {
        // 页面底色：纯黑；不复用卡片画笔，避免颜色污染
        canvas.drawRect(0f, 0f, w, h, bgPaint);
    }

    private void drawStatusRow(Canvas canvas, float x, float baseline, float width, boolean fresh) {
        int dotColor;
        String left;
        String right;
        if (fresh) {
            dotColor = ACCENT_GREEN;
            left = cachedHostLabel != null ? cachedHostLabel : "Mac 已连接";
            right = cachedUpdateText != null ? cachedUpdateText : "";
        } else if (connected) {
            dotColor = ACCENT_BLUE;
            if (stats == null) {
                left = "等待 Mac 状态数据";
                right = "需 Mac 端 1.13.1+";
            } else {
                left = "正在同步 Mac…";
                right = "每秒刷新";
            }
        } else {
            dotColor = ACCENT_ORANGE;
            left = "等待连接 Mac";
            right = "未连接";
        }
        dotPaint.setColor(dotColor);
        dotPaint.setStyle(Paint.Style.FILL);
        float dotY = baseline - 4.5f;
        canvas.drawCircle(x + 4.5f, dotY, 4f, dotPaint);
        // 轻微外发光
        int glowColor = Color.argb(55, Color.red(dotColor), Color.green(dotColor), Color.blue(dotColor));
        dotPaint.setColor(glowColor);
        canvas.drawCircle(x + 4.5f, dotY, 8f, dotPaint);

        drawTextFit(canvas, left, x + 16f, baseline, width * 0.48f,
                12.5f, TEXT_SECONDARY, fontMedium, Paint.Align.LEFT, 0f);
        drawTextFit(canvas, right, x + width, baseline, width * 0.46f,
                11f, TEXT_TERTIARY, fontRegular, Paint.Align.RIGHT, 0f);
    }

    private void drawFooter(Canvas canvas, float cx, float baseline, float maxWidth, boolean fresh) {
        String hint = (fresh && stats != null && cachedFooter != null) ? cachedFooter : FOOTER_OFFLINE;
        drawTextFit(canvas, hint, cx, baseline, maxWidth, 11.5f, TEXT_TERTIARY,
                fontRegular, Paint.Align.CENTER, 0f);
    }

    private String cpuSubtitle(boolean fresh) {
        if (!fresh || stats == null) return "等待 Mac 数据";
        int centi = Math.round(dispLoad * 100f);
        int key = centi * 2 + (dispLoad > 0.001f ? 1 : 0);
        if (key != cachedCpuSubKey) {
            cachedCpuSubKey = key;
            String s = cachedCpuCoreText;
            if (dispLoad > 0.001f) {
                s += " · 负载 " + String.format(Locale.US, "%.2f", centi / 100f);
            }
            cachedCpuSub = s;
        }
        return cachedCpuSub;
    }

    private String memSubtitle(boolean fresh) {
        if (!fresh || stats == null) return "等待 Mac 数据";
        return cachedMemSubtitle;
    }

    private String diskSubtitle(boolean fresh) {
        if (!fresh || stats == null) return "等待 Mac 数据";
        return cachedDiskSubtitle;
    }

    private String diskIOSubtitle(boolean fresh) {
        if (!fresh || stats == null || !stats.hasExt) return null;
        return cachedDiskIO;
    }

    private static float gpuPct(SysInfo info) {
        if (info == null || !info.hasExt3 || info.gpuUtilX10 < 0) return 0f;
        return clamp(info.gpuUtilX10 / 10f, 0f, 100f);
    }

    private boolean gpuAvailable(boolean fresh) {
        return fresh && stats != null && stats.hasExt3 && stats.gpuUtilX10 >= 0;
    }

    private String gpuSubtitle(boolean fresh) {
        if (!fresh || stats == null) return "等待 Mac 数据";
        return cachedGpuSub != null ? cachedGpuSub : "等待 Mac 数据";
    }

    private static int levelAccent(int base, float pct, float warnPct, float criticalPct) {
        if (pct >= criticalPct) return ACCENT_RED;
        if (pct >= warnPct) return ACCENT_ORANGE;
        return base;
    }

    private int memAccent() {
        if (stats != null && stats.hasExt2 && stats.memPressureLevel == 4) return ACCENT_RED;
        if (stats != null && stats.hasExt2 && stats.memPressureLevel == 2) return ACCENT_ORANGE;
        return levelAccent(ACCENT_PURPLE, dispMem, 85f, 95f);
    }

    private String memDetail(boolean fresh) {
        if (!fresh || stats == null || !stats.hasExt2) return null;
        return cachedMemDetail;
    }

    private int memDetailColor(boolean fresh) {
        if (!fresh || stats == null || !stats.hasExt2) return TEXT_SECONDARY;
        return cachedMemDetailColor;
    }

    private void drawSparkline(Canvas canvas, float left, float right, float top, float bottom,
                               float[] data, float maxVal, int accent) {
        if (histCount < 2 || bottom - top < 6f || right <= left || data == null) return;
        sparkPath.reset();
        for (int i = 0; i < histCount; i++) {
            int idx = (histHead - histCount + i + HIST_LEN * 2) % HIST_LEN;
            float v = clamp(data[idx] / maxVal, 0f, 1f);
            float x = right - (right - left) * (histCount - 1 - i) / (float) (HIST_LEN - 1);
            float y = bottom - v * (bottom - top);
            if (i == 0) sparkPath.moveTo(x, y);
            else sparkPath.lineTo(x, y);
        }
        strokePaint.setShader(null);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(1.8f);
        strokePaint.setColor(Color.argb(230, Color.red(accent), Color.green(accent), Color.blue(accent)));
        canvas.drawPath(sparkPath, strokePaint);
    }

    private void drawStatCard(Canvas canvas, RectF r, int iconKind, int accent, String label, boolean fresh,
                              String bigValue, String subtitle, String detail, int detailColor,
                              float[] spark, float fraction) {
        drawFrostedCard(canvas, r, accent);
        float inner = 16f;
        float iconCy = r.top + 21.5f;
        drawCardIcon(canvas, iconKind, r.left + inner + 7f, iconCy, accent);
        float labelX = r.left + inner + 18f;
        float labelMaxW = Math.max(24f, r.width() - inner * 2f - 20f);
        String labelShown = ellipsizeCardLabel(iconKind, label, labelMaxW);
        drawTextFixed(canvas, labelShown, labelX, r.top + 26f, 12f, TEXT_SECONDARY, fontMedium,
                Paint.Align.LEFT, 0f);

        float valueSize = clamp(r.height() * 0.29f, 24f, 38f);
        float valueBaseline = r.top + clamp(r.height() * 0.45f, 44f, 64f);
        int valueColor = fresh
                ? ((accent == ACCENT_ORANGE || accent == ACCENT_RED) ? accent : TEXT_PRIMARY)
                : TEXT_TERTIARY;
        drawTextFit(canvas, bigValue, r.right - inner, valueBaseline, r.width() * 0.52f,
                valueSize, valueColor, fontRegular, Paint.Align.RIGHT, -0.01f);

        float barH = 5f;
        float barBottom = r.bottom - 15f;
        float barTop = barBottom - barH;
        float subBaseline = barTop - 10f;
        if (spark != null && fresh) {
            float sparkTop = valueBaseline + 10f;
            float sparkBottom = subBaseline - 16f;
            if (sparkBottom - sparkTop >= 8f) {
                drawSparkline(canvas, r.left + inner, r.right - inner, sparkTop, sparkBottom,
                        spark, 100f, accent);
            }
        }
        if (detail != null && detail.length() > 0) {
            float detailBaseline = subBaseline - 19f;
            if (detailBaseline > valueBaseline + 14f) {
                float availW = r.width() - inner * 2f;
                if (detailSizeCacheW != availW) {
                    detailSizeCacheW = availW;
                    detailSizeCache = fitFixedTextSize("读 1023 MB/s · 写 1023 MB/s", 11.5f,
                            availW, fontRegular);
                }
                drawTextFixed(canvas, detail, r.left + inner, detailBaseline, detailSizeCache,
                        detailColor, fontRegular, Paint.Align.LEFT, 0f);
            }
        }
        drawTextFit(canvas, subtitle, r.left + inner, subBaseline, r.width() - inner * 2f,
                12f, TEXT_SECONDARY, fontRegular, Paint.Align.LEFT, 0f);

        // 进度条
        rect.set(r.left + inner, barTop, r.right - inner, barBottom);
        fillPaint.setShader(null);
        fillPaint.setColor(0x33FFFFFF);
        fillPaint.setStyle(Paint.Style.FILL);
        float radius = barH * 0.5f;
        canvas.drawRoundRect(rect, radius, radius, fillPaint);
        if (fresh && fraction > 0.005f) {
            float f = clamp(fraction, 0f, 1f);
            rect.right = rect.left + Math.max(barH, (r.right - r.left - inner * 2f) * f);
            fillPaint.setColor(accent);
            canvas.drawRoundRect(rect, radius, radius, fillPaint);
        }
    }

    private static String hardwareLabel(String base, String model) {
        if (model == null) return base;
        String m = model.trim();
        if (m.length() == 0) return base;
        return base + "-" + m;
    }

    // 沉浸式进程列表：不加卡片背景/边框，直接绘制在纯黑背景上；按 CPU 降序取 Mac 推送的前 5 个。
    private void drawProcessList(Canvas canvas, RectF r, boolean fresh) {
        if (r.width() < 60f || r.height() < 24f) return;
        float x = r.left + 2f;
        float top = r.top;
        float memW = clamp(r.width() * 0.22f, 46f, 72f);
        float cpuW = clamp(r.width() * 0.18f, 40f, 60f);
        float memRight = r.right - 2f;
        float cpuRight = memRight - memW - 4f;
        float cpuLeft = cpuRight - cpuW;
        float nameMax = Math.max(24f, cpuLeft - x - 8f);

        drawTextFixed(canvas, "进程", x, top + 12f, 11.5f, TEXT_TERTIARY, fontMedium,
                Paint.Align.LEFT, 0.08f);
        drawTextFixed(canvas, "CPU", cpuRight, top + 12f, 10.5f, TEXT_TERTIARY, fontRegular,
                Paint.Align.RIGHT, 0f);
        drawTextFixed(canvas, "内存", memRight, top + 12f, 10.5f, TEXT_TERTIARY, fontRegular,
                Paint.Align.RIGHT, 0f);

        float listTop = top + 20f;
        float listH = r.bottom - listTop;
        if (listH < 12f) return;
        float msgBaseline = listTop + Math.min(14f, Math.max(11f, listH - 2f));
        if (!fresh || stats == null) {
            drawTextFit(canvas, "等待 Mac 数据", x, msgBaseline, Math.min(r.width() - 8f, 180f),
                    11.5f, TEXT_TERTIARY, fontRegular, Paint.Align.LEFT, 0f);
            return;
        }
        if (!stats.hasExt4) {
            drawTextFit(canvas, "需 Mac 1.13.1+", x, msgBaseline, Math.min(r.width() - 8f, 180f),
                    11.5f, TEXT_TERTIARY, fontRegular, Paint.Align.LEFT, 0f);
            return;
        }
        SysInfo.ProcInfo[] list = stats.processes;
        if (list == null || list.length == 0) {
            drawTextFit(canvas, "暂无进程数据", x, msgBaseline, Math.min(r.width() - 8f, 180f),
                    11.5f, TEXT_TERTIARY, fontRegular, Paint.Align.LEFT, 0f);
            return;
        }

        int total = Math.min(list.length, SysInfo.EXT4_MAX_PROCS);
        float rowH = clamp(listH / total, 15f, 23f);
        int visible = Math.max(1, Math.min(total, (int) (listH / rowH)));
        float nameSize = 11.5f;
        float numSize = fitFixedTextSize("999.9%", 11.5f, cpuW, fontMedium);
        float memSize = fitFixedTextSize("1023 MB", 10.5f, memW, fontRegular);

        if (procNamesStats != stats || procNamesMax != nameMax) {
            for (int i = 0; i < total; i++) {
                SysInfo.ProcInfo p = list[i];
                procShownNames[i] = p == null ? "" : ellipsizeToWidth(p.name, nameMax, nameSize, fontMedium);
            }
            procNamesStats = stats;
            procNamesMax = nameMax;
        }

        for (int i = 0; i < visible; i++) {
            SysInfo.ProcInfo p = list[i];
            if (p == null) continue;
            float rowTop = listTop + i * rowH;
            float baseline = rowTop + rowH * 0.72f;
            String name = procShownNames[i];
            if (name == null) name = ellipsizeToWidth(p.name, nameMax, nameSize, fontMedium);
            drawTextFixed(canvas, name, x, baseline, nameSize, TEXT_PRIMARY, fontMedium,
                    Paint.Align.LEFT, 0f);
            int cpuColor = levelAccent(ACCENT_BLUE, p.cpuPct, 85f, 95f);
            String cpuText = procCpuText[i];
            if (cpuText == null) cpuText = String.format(Locale.US, "%.1f%%", p.cpuPct);
            String memText = procMemText[i];
            if (memText == null) memText = fmtMB(p.memMB);
            drawTextFixed(canvas, cpuText, cpuRight, baseline,
                    numSize, cpuColor, fontMedium, Paint.Align.RIGHT, 0f);
            drawTextFixed(canvas, memText, memRight, baseline, memSize, TEXT_TERTIARY,
                    fontRegular, Paint.Align.RIGHT, 0f);
            if (i < visible - 1) {
                strokePaint.setShader(null);
                strokePaint.setStyle(Paint.Style.STROKE);
                strokePaint.setStrokeWidth(1f);
                strokePaint.setColor(0x18FFFFFF);
                float ly = rowTop + rowH;
                canvas.drawLine(r.left, ly, r.right, ly, strokePaint);
            }
        }
    }

    private String ellipsizeCardLabel(int iconKind, String label, float maxWidth) {
        if (iconKind >= 0 && iconKind < 4) {
            if (label != null && label.equals(cardLabelSrc[iconKind])
                    && cardLabelMaxW[iconKind] == maxWidth && cardLabelShown[iconKind] != null) {
                return cardLabelShown[iconKind];
            }
            String shown = ellipsizeToWidth(label, maxWidth, 12f, fontMedium);
            cardLabelSrc[iconKind] = label;
            cardLabelShown[iconKind] = shown;
            cardLabelMaxW[iconKind] = maxWidth;
            return shown;
        }
        return ellipsizeToWidth(label, maxWidth, 12f, fontMedium);
    }

    private String ellipsizeToWidth(String s, float maxWidth, float size, Typeface tf) {
        if (s == null) return "";
        textPaint.setTypeface(tf);
        textPaint.setLetterSpacing(0f);
        textPaint.setTextSize(size);
        if (textPaint.measureText(s) <= maxWidth) return s;
        String ell = "…";
        float ew = textPaint.measureText(ell);
        if (ew >= maxWidth) return ell;
        int lo = 0, hi = s.length();
        while (lo < hi) {
            int mid = (lo + hi + 1) / 2;
            String sub = s.substring(0, mid) + ell;
            if (textPaint.measureText(sub) <= maxWidth) lo = mid;
            else hi = mid - 1;
        }
        return lo <= 0 ? ell : s.substring(0, lo) + ell;
    }

    // 纯黑页面上的卡片：深色磨砂底 + 保留右上角强调色柔和渐变（不再依赖透明玻璃高光）
    private void drawFrostedCard(Canvas canvas, RectF r, int accent) {
        float radius = Math.min(24f, r.height() * 0.22f);
        clipPath.reset();
        clipPath.addRoundRect(r, radius, radius, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(clipPath);

        // 卡片位置与强调色在布局不变时基本固定：缓存 Shader，避免动画每帧重新构造渐变对象
        CardShader entry = null;
        for (int i = 0; i < cardShaders.size(); i++) {
            CardShader s = cardShaders.get(i);
            if (s.accent == accent && s.l == r.left && s.t == r.top
                    && s.r == r.right && s.b == r.bottom) {
                entry = s;
                break;
            }
        }
        if (entry == null) {
            if (cardShaders.size() >= 48) cardShaders.clear();
            Shader fillShader = new LinearGradient(r.left, r.top, r.left, r.bottom,
                    new int[]{0x24FFFFFF, 0x0AFFFFFF},
                    new float[]{0f, 1f}, Shader.TileMode.CLAMP);
            // 右上角强调色渐变（必须保留）
            float glowRadius = Math.max(r.width() * 0.82f, 92f);
            int glow0 = (accent & 0x00FFFFFF) | 0x40000000;
            int glow1 = (accent & 0x00FFFFFF) | 0x18000000;
            Shader glowShader = new RadialGradient(r.right - r.width() * 0.06f, r.top,
                    glowRadius, new int[]{glow0, glow1, 0x00000000},
                    new float[]{0f, 0.42f, 1f}, Shader.TileMode.CLAMP);
            entry = new CardShader(r.left, r.top, r.right, r.bottom, accent, fillShader, glowShader);
            cardShaders.add(entry);
        }
        fillPaint.setStyle(Paint.Style.FILL);
        fillPaint.setShader(entry.fill);
        canvas.drawRect(r, fillPaint);
        glowPaint.setShader(entry.glow);
        canvas.drawRect(r, glowPaint);
        canvas.restore();

        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(1f);
        strokePaint.setColor(CARD_BORDER);
        canvas.drawRoundRect(r, radius, radius, strokePaint);
    }

    private void drawCardIcon(Canvas canvas, int kind, float cx, float cy, int color) {
        strokePaint.setShader(null);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(1.25f);
        strokePaint.setColor(color);
        if (kind == ICON_CPU) {
            canvas.drawRoundRect(cx - 5.6f, cy - 5.6f, cx + 5.6f, cy + 5.6f, 1.6f, 1.6f, strokePaint);
            canvas.drawRoundRect(cx - 2.6f, cy - 2.6f, cx + 2.6f, cy + 2.6f, 0.8f, 0.8f, strokePaint);
            for (int i = -1; i <= 1; i++) {
                float off = i * 3.2f;
                canvas.drawLine(cx + off, cy - 7.4f, cx + off, cy - 5.6f, strokePaint);
                canvas.drawLine(cx + off, cy + 5.6f, cx + off, cy + 7.4f, strokePaint);
                canvas.drawLine(cx - 7.4f, cy + off, cx - 5.6f, cy + off, strokePaint);
                canvas.drawLine(cx + 5.6f, cy + off, cx + 7.4f, cy + off, strokePaint);
            }
        } else if (kind == ICON_GPU) {
            canvas.drawRoundRect(cx - 7f, cy - 4.3f, cx + 7f, cy + 4.3f, 1.8f, 1.8f, strokePaint);
            canvas.drawCircle(cx - 2.2f, cy, 2.5f, strokePaint);
            canvas.drawLine(cx + 1.6f, cy - 2.1f, cx + 5.2f, cy - 2.1f, strokePaint);
            canvas.drawLine(cx + 1.6f, cy + 2.1f, cx + 5.2f, cy + 2.1f, strokePaint);
            canvas.drawLine(cx - 4.6f, cy + 4.3f, cx - 4.6f, cy + 5.8f, strokePaint);
        } else if (kind == ICON_MEM) {
            canvas.drawRoundRect(cx - 7f, cy - 4.2f, cx + 7f, cy + 3.2f, 1.2f, 1.2f, strokePaint);
            canvas.drawLine(cx - 4.2f, cy - 1.8f, cx + 4.2f, cy - 1.8f, strokePaint);
            canvas.drawLine(cx - 4.2f, cy + 0.8f, cx + 4.2f, cy + 0.8f, strokePaint);
            for (int i = -2; i <= 2; i++) {
                float px = i * 2.6f;
                canvas.drawLine(cx + px, cy + 3.2f, cx + px, cy + 5.2f, strokePaint);
            }
        } else {
            canvas.drawCircle(cx, cy, 6.2f, strokePaint);
            canvas.drawCircle(cx, cy, 1.7f, strokePaint);
            canvas.drawLine(cx + 1.2f, cy - 1.2f, cx + 5.0f, cy - 4.2f, strokePaint);
        }
    }

    private float fitFixedTextSize(String sample, float desiredSize, float maxWidth, Typeface tf) {
        textPaint.setTypeface(tf);
        textPaint.setLetterSpacing(0f);
        textPaint.setTextSize(desiredSize);
        float w = textPaint.measureText(sample);
        if (w <= maxWidth || w <= 0.01f) return desiredSize;
        return Math.max(8f, desiredSize * maxWidth / w);
    }

    // 时钟：只用干净的细线描边数字，无渐变、无模糊、无底板、无位图缓存。
    private void drawThinClockText(Canvas canvas, String text, float x, float baseline,
                                   float maxWidth, float desiredSize, float letterSpacing) {
        if (text == null || text.length() == 0) return;
        float ts;
        if (text.equals(clockFitText) && clockFitMaxW == maxWidth
                && clockFitDesired == desiredSize && clockFitSpacing == letterSpacing) {
            ts = clockFitResult;
        } else {
            ts = fitTextSizeWithSpacing(text, desiredSize, maxWidth, letterSpacing);
            clockFitText = text;
            clockFitMaxW = maxWidth;
            clockFitDesired = desiredSize;
            clockFitSpacing = letterSpacing;
            clockFitResult = ts;
        }
        Paint p = clockPaint;
        p.setStrokeWidth(clamp(ts * 0.022f, 1.6f, 2.4f));
        p.setLetterSpacing(letterSpacing);
        p.setTextSize(ts);
        canvas.drawText(text, x, baseline, p);
        p.setLetterSpacing(0f);
    }

    private float fitTextSizeWithSpacing(String s, float desiredSize, float maxWidth,
                                         float letterSpacing) {
        float ts = desiredSize;
        textPaint.setTypeface(fontMedium);
        textPaint.setTextAlign(Paint.Align.LEFT);
        textPaint.setLetterSpacing(letterSpacing);
        textPaint.setTextSize(ts);
        float minSize = Math.max(8f, desiredSize * 0.65f);
        while (ts > minSize && textPaint.measureText(s) > maxWidth) {
            ts -= 0.8f;
            textPaint.setTextSize(ts);
        }
        textPaint.setLetterSpacing(0f);
        return ts;
    }

    private void drawTextFixed(Canvas canvas, String s, float x, float baseline, float size,
                               int color, Typeface tf, Paint.Align align, float letterSpacing) {
        if (s == null || s.length() == 0) return;
        textPaint.setTypeface(tf);
        textPaint.setColor(color);
        textPaint.setTextAlign(align);
        textPaint.setLetterSpacing(letterSpacing);
        textPaint.setTextSize(size);
        canvas.drawText(s, x, baseline, textPaint);
        textPaint.setLetterSpacing(0f);
    }

    private void drawTextFit(Canvas canvas, String s, float x, float baseline, float maxWidth,
                             float size, int color, Typeface tf, Paint.Align align, float letterSpacing) {
        if (s == null || s.length() == 0) return;
        float ts = size;
        textPaint.setTypeface(tf);
        textPaint.setColor(color);
        textPaint.setTextAlign(align);
        textPaint.setLetterSpacing(letterSpacing);
        textPaint.setTextSize(ts);
        float minSize = Math.max(8f, size * 0.65f);
        while (ts > minSize && textPaint.measureText(s) > maxWidth) {
            ts -= 0.8f;
            textPaint.setTextSize(ts);
        }
        canvas.drawText(s, x, baseline, textPaint);
        textPaint.setLetterSpacing(0f);
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static String ellipsize(String s, int maxChars) {
        if (s == null) return "";
        if (s.length() <= maxChars) return s;
        return s.substring(0, maxChars - 1) + "…";
    }

    private static String fmtUptime(long sec) {
        if (sec < 0) sec = 0;
        long d = sec / 86400L;
        long h = (sec % 86400L) / 3600L;
        long m = (sec % 3600L) / 60L;
        if (d > 0) return h > 0 ? d + "天" + h + "小时" : d + "天";
        if (h > 0) return m > 0 ? h + "小时" + m + "分钟" : h + "小时";
        if (m > 0) return m + "分钟";
        return sec + "秒";
    }

    private static String fmtMB(long mb) {
        if (mb >= 1024L * 1024L) return String.format(Locale.US, "%.1f TB", mb / (1024.0 * 1024.0));
        if (mb >= 1024L) return String.format(Locale.US, "%.1f GB", mb / 1024.0);
        return mb + " MB";
    }

    private static String fmtRate(float kbps) {
        if (kbps >= 1024f * 1024f) {
            float v = kbps / (1024f * 1024f);
            if (v >= 100f) return String.format(Locale.US, "%.0f GB/s", v);
            if (v >= 10f) return String.format(Locale.US, "%.1f GB/s", v);
            return String.format(Locale.US, "%.2f GB/s", v);
        }
        if (kbps >= 1024f) {
            float v = kbps / 1024f;
            return v >= 10f ? String.format(Locale.US, "%.0f MB/s", v)
                    : String.format(Locale.US, "%.1f MB/s", v);
        }
        return Math.round(kbps) + " KB/s";
    }
}