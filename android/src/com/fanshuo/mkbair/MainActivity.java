package com.fanshuo.mkbair;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** 控制台 + 全屏触控板界面。 */
public class MainActivity extends Activity implements Net.Listener {
    private FrameLayout root;
    private View console;
    private FrameLayout modeLayer;
    private boolean inMode = false;
    private TouchpadView touchpadView;
    private View bottomButtons;
    private MacInfoView infoView;
    private boolean infoVisible = false;
    private boolean touching = false;
    private boolean infoEnabled = true;
    private boolean infoPhysMouseEnabled = true;
    private int infoTimeoutSec = 60;
    private long infoPhysCooldownUntil = 0;

    // 主界面悬浮旋转球（仅主界面；方向与球位置存独立 UI 设置，不参与参数“恢复默认”）
    private static final String UI_PREFS = "mkb_air_ui";
    private static final String UK_MAIN_ROTATION = "mainRotation"; // -1/缺省 = 跟随系统；0..3 = 竖/横/反竖/反横
    private static final String UK_BALL_X = "rotateBallX";          // 0..1 归一化可移动范围坐标
    private static final String UK_BALL_Y = "rotateBallY";
    private SharedPreferences uiPrefs;
    private RotateBallView rotateBall;

    // 三指轻点输入面板（叠在触控板上的胶囊输入框 + 实时快照同步）
    private static final long TEXT_DEBOUNCE_MS = 60L;
    private static final long TEXT_RETRY_MS = 150L;
    private static final int TEXT_MAX_RETRIES = 12;
    private static final int INPUT_BAR_HEIGHT_DP = 48;
    private boolean inputModeActive = false;
    private LinearLayout inputOverlay;
    private FrameLayout inputCapsule;
    private EditText inputEt;
    private TextView inputStatus;
    private TextWatcher inputWatcher;
    private boolean inputSyncBroken = false;
    private boolean inputOverLimit = false;
    private boolean inputNoAck = false;
    private boolean inputProgrammaticEdit = false;
    private String inputStatusText = null;
    private int inputStatusColor = 0;
    private int inputSessionId = 0;
    private int inputRevision = 0;
    private int inputAckedRevision = 0;
    private int inputLastSentRevision = -1;
    private String inputLastSentText = null;
    private byte[] inputLastSentBytes = null;
    private int inputRetryCount = 0;
    private int lastInputSessionId = 0;

    private TextView connStatus;
    private Button connectBtn;
    private Button enterBtn;
    private EditText ipEt, portEt;
    private TextView rootStatusTv;

    private Net net;
    private MoveResampler moveResampler;
    private int prevNetState = Net.STATE_DISCONNECTED;
    private boolean connLostHapticNotified;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<String[]> scanList = new ArrayList<>();
    private boolean scanningUi = false;
    private volatile boolean destroyed = false;

    private final Runnable idleTask = new Runnable() {
        @Override
        public void run() {
            if (inMode && !infoVisible && !touching && !inputModeActive) showInfoScreen(false);
        }
    };

    private final Runnable inputSendTask = new Runnable() {
        @Override
        public void run() {
            sendCurrentInputSnapshot();
        }
    };

    private final Runnable inputRetryTask = new Runnable() {
        @Override
        public void run() {
            retryInputSnapshot();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        uiPrefs = getSharedPreferences(UI_PREFS, MODE_PRIVATE);
        applySavedMainOrientation();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Prefs.migrate(this);
        net = Net.get(this);
        net.setListener(this);
        prevNetState = net.getState();

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        setContentView(root);
        // 输入胶囊始终置于屏幕顶部：只让出状态栏/挖孔安全区，与输入法类型和高度无关
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                if (inputOverlay != null) {
                    int topInset = 0;
                    if (Build.VERSION.SDK_INT >= 30) {
                        int statusTop = insets.getInsets(WindowInsets.Type.statusBars()).top;
                        int cutoutTop = insets.getInsets(WindowInsets.Type.displayCutout()).top;
                        topInset = Math.max(statusTop, cutoutTop);
                    } else {
                        topInset = insets.getSystemWindowInsetTop();
                    }
                    ViewGroup.LayoutParams raw = inputOverlay.getLayoutParams();
                    if (raw instanceof FrameLayout.LayoutParams) {
                        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) raw;
                        int target = dp(12) + Math.max(0, topInset);
                        if (lp.topMargin != target) {
                            lp.topMargin = target;
                            inputOverlay.setLayoutParams(lp);
                        }
                    }
                }
                return insets;
            }
        });

        console = buildConsole();
        root.addView(console, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 悬浮旋转球：只在主界面显示；点击旋转 90°，拖动可移动并记住位置，长按恢复跟随系统
        rotateBall = new RotateBallView(this);
        rotateBall.setListener(new RotateBallView.Listener() {
            @Override
            public void onRotateClick() {
                rotateMainScreen90();
            }

            @Override
            public void onResetFollowSystem() {
                resetMainOrientationToSystem();
            }

            @Override
            public void onDragEnd() {
                saveRotateBallPosition();
            }
        });
        root.addView(rotateBall, new FrameLayout.LayoutParams(dp(52), dp(52)));
        root.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                       int oldLeft, int oldTop, int oldRight, int oldBottom) {
                if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                    root.post(new Runnable() {
                        @Override
                        public void run() {
                            positionRotateBall();
                        }
                    });
                }
            }
        });
        root.post(new Runnable() {
            @Override
            public void run() {
                positionRotateBall();
            }
        });

        try {
            Intent svc = new Intent(this, RemoteService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
        } catch (Throwable ignored) {
        }
        updateConsole();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // WakeLock 仅在前台 Activity 可见时持有，退到后台/息屏即释放
        RemoteService.setForegroundActive(this, true);
        reloadInfoPrefs();
        updateConsole();
        if (inMode && !infoVisible) resetIdleTimer();
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(idleTask);
        RemoteService.setForegroundActive(this, false);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        ui.removeCallbacksAndMessages(null);
        if (moveResampler != null) {
            moveResampler.stop();
            moveResampler = null;
        }
        net.clearListener(this);
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (inputModeActive) {
            exitInputMode();
            return;
        }
        if (inMode) {
            exitMode();
            return;
        }
        super.onBackPressed();
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private static float clamp01(float v) {
        if (v < 0f) return 0f;
        if (v > 1f) return 1f;
        return v;
    }

    private static int orientationForRotationIndex(int index) {
        switch (index & 3) {
            case 0:
                return ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
            case 1:
                return ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
            case 2:
                return ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT;
            default:
                return ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE;
        }
    }

    private int currentDisplayRotationIndex() {
        try {
            Display display = getWindowManager().getDefaultDisplay();
            int rotation = display.getRotation();
            if (rotation == Surface.ROTATION_90) return 1;
            if (rotation == Surface.ROTATION_180) return 2;
            if (rotation == Surface.ROTATION_270) return 3;
            return 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** 启动时恢复上次在主界面锁定的方向；没点过旋转球则保持跟随系统。 */
    private void applySavedMainOrientation() {
        int saved = uiPrefs.getInt(UK_MAIN_ROTATION, -1);
        if (saved >= 0 && saved <= 3) {
            try {
                setRequestedOrientation(orientationForRotationIndex(saved));
            } catch (Throwable ignored) {
            }
        }
    }

    /** 点击悬浮球：从当前方向旋转 90°，四个方向循环并记住。 */
    private void rotateMainScreen90() {
        int saved = uiPrefs.getInt(UK_MAIN_ROTATION, -1);
        int cur = (saved >= 0 && saved <= 3) ? saved : currentDisplayRotationIndex();
        int next = (cur + 1) & 3;
        uiPrefs.edit().putInt(UK_MAIN_ROTATION, next).apply();
        try {
            setRequestedOrientation(orientationForRotationIndex(next));
        } catch (Throwable ignored) {
        }
    }

    /** 长按悬浮球：清除方向锁定，恢复跟随系统。 */
    private void resetMainOrientationToSystem() {
        uiPrefs.edit().remove(UK_MAIN_ROTATION).apply();
        try {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        } catch (Throwable ignored) {
        }
        toast("屏幕方向：跟随系统");
    }

    /** 恢复/限制悬浮球位置：默认右侧边缘、约 60% 高度（非四角）；拖动过的位置按归一化坐标保留。 */
    private void positionRotateBall() {
        if (rotateBall == null || root == null) return;
        int rw = root.getWidth();
        int rh = root.getHeight();
        int bw = rotateBall.getWidth();
        int bh = rotateBall.getHeight();
        if (rw <= 0 || rh <= 0 || bw <= 0 || bh <= 0) return;
        float maxX = Math.max(0f, rw - bw);
        float maxY = Math.max(0f, rh - bh);
        float fx;
        float fy;
        if (uiPrefs.contains(UK_BALL_X) && uiPrefs.contains(UK_BALL_Y)) {
            fx = clamp01(uiPrefs.getFloat(UK_BALL_X, 0f));
            fy = clamp01(uiPrefs.getFloat(UK_BALL_Y, 0f));
        } else {
            float x = maxX - dp(16);
            float y = rh * 0.60f - bh / 2f;
            fx = maxX > 0f ? clamp01(x / maxX) : 0f;
            fy = maxY > 0f ? clamp01(y / maxY) : 0f;
        }
        rotateBall.setX(fx * maxX);
        rotateBall.setY(fy * maxY);
    }

    private void saveRotateBallPosition() {
        if (rotateBall == null || root == null || uiPrefs == null) return;
        float maxX = Math.max(0f, root.getWidth() - rotateBall.getWidth());
        float maxY = Math.max(0f, root.getHeight() - rotateBall.getHeight());
        if (maxX <= 0f || maxY <= 0f) return;
        float fx = clamp01(rotateBall.getX() / maxX);
        float fy = clamp01(rotateBall.getY() / maxY);
        uiPrefs.edit().putFloat(UK_BALL_X, fx).putFloat(UK_BALL_Y, fy).apply();
    }

    private TextView text(String s, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    private GradientDrawable roundBg(int fill, float radiusDp, int strokeColor, float strokeDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) g.setStroke(Math.max(1, dp(strokeDp)), strokeColor);
        return g;
    }

    private void stylePrimary(Button b) {
        b.setBackground(roundBg(0xFF1F6FE5, 12, 0, 0));
        b.setTextColor(Color.WHITE);
        b.setTextSize(16);
        b.setAllCaps(false);
    }

    private void styleNormal(Button b) {
        b.setBackground(roundBg(0xFF2A2A2A, 10, 0xFF3F3F3F, 1));
        b.setTextColor(Color.WHITE);
        b.setTextSize(15);
        b.setAllCaps(false);
    }

    private void section(LinearLayout parent, String title) {
        TextView t = text(title, 15, 0xFF66CCFF);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(22);
        lp.bottomMargin = dp(8);
        parent.addView(t, lp);
    }

    private View buildConsole() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Color.BLACK);
        sv.setFillViewport(true);
        LinearLayout ll = new LinearLayout(this);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setPadding(dp(20), dp(26), dp(20), dp(30));
        sv.addView(ll, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = text("MouseKeyBridge Air", 25, Color.WHITE);
        ll.addView(title);
        ll.addView(text("安卓发送端 v" + AppInfo.versionName(this) + " · 触控板 · UDP 45678 · 无需配对码", 12, 0xFF888888));

        connStatus = text("○ 未连接", 14, 0xFF999999);
        LinearLayout.LayoutParams cslp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cslp.topMargin = dp(12);
        ll.addView(connStatus, cslp);

        // ===== 触控板 =====
        section(ll, "屏幕触控板");
        enterBtn = new Button(this);
        stylePrimary(enterBtn);
        enterBtn.setText("进入触控板模式（全屏）");
        enterBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                enterMode();
            }
        });
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54));
        elp.topMargin = dp(6);
        ll.addView(enterBtn, elp);

        // ===== 连接 =====
        section(ll, "连接 Mac 接收端");
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setGravity(Gravity.CENTER_VERTICAL);
        row1.addView(text("IP  ", 14, 0xFFBBBBBB));
        ipEt = new EditText(this);
        ipEt.setSingleLine(true);
        ipEt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        ipEt.setHint("如 192.168.1.100");
        ipEt.setHintTextColor(0xFF666666);
        ipEt.setTextColor(Color.WHITE);
        ipEt.setTextSize(15);
        ipEt.setText(Prefs.s(this, Prefs.K_IP, ""));
        row1.addView(ipEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row1.addView(text(" 端口 ", 14, 0xFFBBBBBB));
        portEt = new EditText(this);
        portEt.setSingleLine(true);
        portEt.setInputType(InputType.TYPE_CLASS_NUMBER);
        portEt.setTextColor(Color.WHITE);
        portEt.setTextSize(15);
        portEt.setText(String.valueOf(Prefs.i(this, Prefs.K_PORT, Proto.PORT_DEFAULT)));
        row1.addView(portEt, new LinearLayout.LayoutParams(dp(76), ViewGroup.LayoutParams.WRAP_CONTENT));
        ll.addView(row1);

        Button scanBtn = new Button(this);
        scanBtn.setText("扫描局域网内的 Mac");
        styleNormal(scanBtn);
        scanBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startScan();
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        slp.topMargin = dp(6);
        ll.addView(scanBtn, slp);

        connectBtn = new Button(this);
        stylePrimary(connectBtn);
        connectBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onConnectClicked();
            }
        });
        LinearLayout.LayoutParams cblp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50));
        cblp.topMargin = dp(8);
        ll.addView(connectBtn, cblp);

        // ===== 参数 =====
        section(ll, "手感与参数");
        Button pbtn = new Button(this);
        pbtn.setText("参数调试（所有可调参数）…");
        styleNormal(pbtn);
        pbtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, ParamsActivity.class));
            }
        });
        ll.addView(pbtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        // ===== 状态 =====
        section(ll, "运行状态");
        rootStatusTv = text("Root 保活：" + RootKeepAlive.status, 13, 0xFFBBBBBB);
        ll.addView(rootStatusTv);
        TextView hint = text("提示：无需配对码，填入 Mac IP（或扫描选择设备）即可直接连接。"
                + "进入触控板界面后，三指轻点可唤起底部胶囊输入框：用设备输入法/语音输入会实时同步到 Mac 当前焦点；"
                + "点未遮住的触控板区域或“×”退出输入并收起键盘，四指轻点仍是自定义快捷键，按系统返回键可回到本控制台。"
                + "输入同步需 Mac 1.15.0+ 且 Mac 端已启用「触控板接收（UDP）」。", 12, 0xFF888888);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(12);
        ll.addView(hint, hlp);
        return sv;
    }

    private void updateConsole() {
        if (connStatus == null) return;
        if (scanningUi) {
            connStatus.setText("正在扫描局域网内的 Mac…");
            connStatus.setTextColor(0xFF66CCFF);
        } else {
            int st = net.getState();
            String d = net.getDetail();
            if (st == Net.STATE_CONNECTED) {
                connStatus.setText("● " + d);
                connStatus.setTextColor(0xFF66DD88);
            } else if (st == Net.STATE_CONNECTING) {
                connStatus.setText("○ " + d);
                connStatus.setTextColor(0xFFFFCC66);
            } else {
                connStatus.setText("○ " + d);
                connStatus.setTextColor(0xFF999999);
            }
            if (connectBtn != null) {
                connectBtn.setText(st == Net.STATE_CONNECTED ? "断开连接" : (st == Net.STATE_CONNECTING ? "取消连接" : "连接"));
            }
        }
        if (rootStatusTv != null) rootStatusTv.setText("Root 保活：" + RootKeepAlive.status);
    }

    private void onConnectClicked() {
        int st = net.getState();
        if (st == Net.STATE_CONNECTED || st == Net.STATE_CONNECTING) {
            net.disconnect();
            updateConsole();
            return;
        }
        String ip = ipEt.getText().toString().trim();
        if (ip.length() == 0) {
            toast("请先填写 Mac IP（可点「扫描 Mac」自动发现）");
            return;
        }
        connectToMac(ip);
    }

    private void connectToMac(String ip) {
        int port = Proto.PORT_DEFAULT;
        try {
            port = Integer.parseInt(portEt.getText().toString().trim());
        } catch (Exception ignored) {
        }
        if (port <= 0 || port > 65535) port = Proto.PORT_DEFAULT;
        portEt.setText(String.valueOf(port));
        Prefs.setS(this, Prefs.K_IP, ip);
        Prefs.setI(this, Prefs.K_PORT, port);
        net.connect(ip, port);
        updateConsole();
    }

    private void startScan() {
        scanList.clear();
        scanningUi = true;
        net.scan();
        updateConsole();
    }

    private void showScanResultDialog() {
        final String[] items = new String[scanList.size()];
        for (int i = 0; i < scanList.size(); i++) {
            items[i] = scanList.get(i)[0] + "\n" + scanList.get(i)[1];
        }
        new AlertDialog.Builder(this)
                .setTitle("选择发现到的 Mac（点击直接连接）")
                .setItems(items, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        String ip = scanList.get(which)[1];
                        ipEt.setText(ip);
                        if (portEt.getText().toString().trim().length() == 0) {
                            portEt.setText(String.valueOf(Proto.PORT_DEFAULT));
                        }
                        toast("正在连接 " + ip);
                        connectToMac(ip);
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    // ==================== Net 回调（工作线程 → 主线程） ====================
    private void postUi(final Runnable r) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed) return;
                r.run();
            }
        });
    }

    @Override
    public void onNetState(final int state, final String detail) {
        postUi(new Runnable() {
            @Override
            public void run() {
                handleNetStateHaptic(state, detail);
                updateConsole();
                if (infoView != null) infoView.setConnected(state == Net.STATE_CONNECTED);
                if (inputModeActive && state != Net.STATE_CONNECTED) markInputBroken();
            }
        });
    }

    @Override
    public void onSysInfo(final SysInfo info) {
        postUi(new Runnable() {
            @Override
            public void run() {
                if (infoView != null) infoView.setStats(info);
            }
        });
    }

    @Override
    public void onPhysicalPointerActivity() {
        postUi(new Runnable() {
            @Override
            public void run() {
                if (!inMode || infoView == null || infoVisible || touching || inputModeActive) return;
                if (!infoPhysMouseEnabled) return;
                if (SystemClock.elapsedRealtime() < infoPhysCooldownUntil) return;
                showInfoScreen(true);
            }
        });
    }

    @Override
    public void onTextAck(final int sessionId, final int revision) {
        postUi(new Runnable() {
            @Override
            public void run() {
                handleInputTextAck(sessionId, revision);
            }
        });
    }

    private void handleNetStateHaptic(int state, String detail) {
        if (state == prevNetState) return;
        if (state == Net.STATE_CONNECTED) {
            Haptics.play(this, Haptics.SCENE_CONNECT_OK);
            connLostHapticNotified = false;
        } else if (state == Net.STATE_CONNECTING) {
            if (prevNetState == Net.STATE_CONNECTED) {
                // 已连接后掉线（随后会自动重连）
                if (!connLostHapticNotified) {
                    Haptics.play(this, Haptics.SCENE_CONNECT_LOST);
                    connLostHapticNotified = true;
                }
            } else {
                // 用户新发起的一次连接尝试
                connLostHapticNotified = false;
            }
        } else if (state == Net.STATE_DISCONNECTED) {
            boolean manual = "已断开".equals(detail);
            if (manual) {
                connLostHapticNotified = false;
            } else {
                boolean lost = prevNetState == Net.STATE_CONNECTED
                        || (prevNetState == Net.STATE_CONNECTING
                        && (detail.contains("超时") || detail.contains("拒绝") || detail.contains("无效") || detail.contains("不可用")));
                if (lost && !connLostHapticNotified) {
                    Haptics.play(this, Haptics.SCENE_CONNECT_LOST);
                    connLostHapticNotified = true;
                }
            }
        }
        prevNetState = state;
    }

    @Override
    public void onScanResult(final String name, final String ip) {
        postUi(new Runnable() {
            @Override
            public void run() {
                for (String[] s : scanList) {
                    if (s[0].equals(name) && s[1].equals(ip)) return;
                }
                scanList.add(new String[]{name, ip});
            }
        });
    }

    @Override
    public void onScanFinished() {
        postUi(new Runnable() {
            @Override
            public void run() {
                scanningUi = false;
                updateConsole();
                if (scanList.isEmpty()) {
                    toast("未发现 Mac：请确认同一 Wi-Fi、Mac 端已开启「触控板接收」");
                } else {
                    showScanResultDialog();
                }
            }
        });
    }

    // ==================== 全屏模式 ====================
    private void enterMode() {
        if (net.getState() != Net.STATE_CONNECTED) {
            toast("请先连接 Mac 接收端");
            return;
        }
        inMode = true;
        infoVisible = false;
        touching = false;
        infoPhysCooldownUntil = SystemClock.elapsedRealtime() + 2000L;
        infoView = null;
        touchpadView = null;
        console.setVisibility(View.GONE);
        if (rotateBall != null) rotateBall.setVisibility(View.GONE);
        modeLayer = new FrameLayout(this);
        modeLayer.setBackgroundColor(Color.BLACK);
        root.addView(modeLayer, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        applyTouchpadFullscreen(true);
        buildTouchpadLayer();
    }

    private void exitMode() {
        if (inputModeActive || inputOverlay != null) exitInputMode();
        inMode = false;
        ui.removeCallbacks(idleTask);
        infoVisible = false;
        touching = false;
        infoView = null;
        touchpadView = null;
        bottomButtons = null;
        applyTouchpadFullscreen(false);
        if (moveResampler != null) {
            moveResampler.stop();
            moveResampler = null;
        }
        if (modeLayer != null) {
            root.removeView(modeLayer);
            modeLayer = null;
        }
        console.setVisibility(View.VISIBLE);
        if (rotateBall != null) {
            rotateBall.setVisibility(View.VISIBLE);
            root.post(new Runnable() {
                @Override
                public void run() {
                    positionRotateBall();
                }
            });
        }
        updateConsole();
    }

    /** 触控板模式铺满整个显示区域（含左右短边/挖孔区），让最侧边坐标就是屏幕物理边界。 */
    private void applyTouchpadFullscreen(boolean on) {
        View decor = getWindow().getDecorView();
        if (on) {
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN);
        } else {
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        }
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = on
                    ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT;
            getWindow().setAttributes(lp);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && inMode) applyTouchpadFullscreen(true);
    }

    private void reloadInfoPrefs() {
        infoEnabled = Prefs.b(this, Prefs.K_INFO_SCREEN, true);
        infoPhysMouseEnabled = Prefs.b(this, Prefs.K_INFO_PHYS_MOUSE, true);
        infoTimeoutSec = Prefs.i(this, Prefs.K_INFO_TIMEOUT_SEC, 60);
        if (infoTimeoutSec < 15) infoTimeoutSec = 15;
        if (infoTimeoutSec > 600) infoTimeoutSec = 600;
    }

    private void resetIdleTimer() {
        ui.removeCallbacks(idleTask);
        if (!inMode || infoVisible || inputModeActive || !infoEnabled || infoView == null) return;
        ui.postDelayed(idleTask, infoTimeoutSec * 1000L);
    }

    private void noteTouchDown() {
        touching = true;
        ui.removeCallbacks(idleTask);
    }

    private void noteTouchUp() {
        touching = false;
        if (inMode && !infoVisible) resetIdleTimer();
    }

    private void showInfoScreen(boolean manual) {
        if (!inMode || infoView == null || infoVisible || inputModeActive) return;
        if (!manual && (!infoEnabled || touching)) return;
        ui.removeCallbacks(idleTask);
        infoVisible = true;
        infoView.animate().cancel();
        infoView.setConnected(net.getState() == Net.STATE_CONNECTED);
        infoView.setVisibility(View.VISIBLE);
        infoView.setAlpha(0f);
        infoView.setWakeEnabled(true);
        infoView.animate()
                .alpha(1f)
                .setDuration(280)
                .setInterpolator(new DecelerateInterpolator())
                .start();
    }

    private void hideInfoScreen() {
        if (!infoVisible || infoView == null) return;
        infoPhysCooldownUntil = SystemClock.elapsedRealtime() + 2000L;
        infoVisible = false;
        final MacInfoView iv = infoView;
        // 淡出期间保持可消费触摸（但 infoVisible=false 时 onWakeRequested 直接返回，不会重复触发），
        // 等完全隐藏后再关闭 wakeEnabled，避免淡出时触摸穿透到下方触控板。
        iv.setWakeEnabled(true);
        iv.animate().cancel();
        iv.animate()
                .alpha(0f)
                .setDuration(140)
                .setInterpolator(new AccelerateInterpolator())
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        if (iv == infoView && !infoVisible) {
                            iv.setVisibility(View.GONE);
                            iv.setWakeEnabled(false);
                        }
                    }
                })
                .start();
        resetIdleTimer();
    }

    private void buildTouchpadLayer() {
        if (moveResampler != null) moveResampler.stop();
        moveResampler = new MoveResampler(net, Prefs.i(this, Prefs.K_TP_HZ, 0));
        reloadInfoPrefs();
        final TouchpadView tp = new TouchpadView(this);
        touchpadView = tp;
        tp.setListener(new TouchpadView.Listener() {
            @Override
            public void onMove(int dx, int dy) {
                MoveResampler mr = moveResampler;
                if (mr != null) mr.submit(dx, dy);
                else net.sendMove(dx, dy);
            }

            @Override
            public void onScroll(int delta) {
                net.sendScroll(delta);
            }

            @Override
            public void onTap() {
                net.sendBtn(0, true);
                net.sendBtn(0, false);
                Haptics.play(MainActivity.this, Haptics.SCENE_TAP_LEFT);
            }

            @Override
            public void onRightTap() {
                net.sendBtn(1, true);
                net.sendBtn(1, false);
                Haptics.play(MainActivity.this, Haptics.SCENE_TAP_RIGHT);
            }

            @Override
            public void onDragState(boolean down) {
                net.sendBtn(0, down);
                Haptics.play(MainActivity.this, down ? Haptics.SCENE_DRAG_START : Haptics.SCENE_DRAG_END);
            }

            @Override
            public void onGesture(int gid, int fingers) {
                net.sendGesture(gid);
                int scene;
                if (gid == Proto.G_CUSTOM_SHORTCUT) scene = Haptics.SCENE_CUSTOM_SHORTCUT;
                else if (fingers == 4) scene = Haptics.SCENE_GESTURE4;
                else scene = Haptics.SCENE_GESTURE3;
                Haptics.play(MainActivity.this, scene);
            }

            @Override
            public void onScrollStart() {
                Haptics.play(MainActivity.this, Haptics.SCENE_SCROLL_START);
            }

            @Override
            public void onInertiaEnd() {
                Haptics.play(MainActivity.this, Haptics.SCENE_INERTIA_END);
            }

            @Override
            public void onEdgeSwipe() {
                net.sendGesture(Proto.G_STAGE_MANAGER);
                Haptics.play(MainActivity.this, Haptics.SCENE_EDGE_SWIPE);
            }

            @Override
            public void onFiveFingerEntry() {
                Haptics.play(MainActivity.this, Haptics.SCENE_FIVE_FINGER_ENTRY);
                showInfoScreen(true);
            }

            @Override
            public void onThreeFingerTapInput() {
                Haptics.play(MainActivity.this, Haptics.SCENE_THREE_TAP_INPUT);
                enterInputMode();
            }

            @Override
            public void onInputDismissTouch() {
                exitInputMode();
            }
        });
        // 监听触摸活动：触摸中不进入闲置信息屏；松手后重新开始计时（不拦截事件）
        tp.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                int a = event.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) noteTouchDown();
                else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) noteTouchUp();
                return false;
            }
        });
        modeLayer.addView(tp, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 参数：隐藏底部左右键（仅触控板模式）
        if (!Prefs.b(this, Prefs.K_TP_HIDE_BTN, false)) {
            LinearLayout bottom = new LinearLayout(this);
            bottom.setOrientation(LinearLayout.HORIZONTAL);
            HoldButton left = new HoldButton(this, "左键");
            left.setListener(new HoldButton.Listener() {
                @Override
                public void onPress() {
                    noteTouchDown();
                    net.sendBtn(0, true);
                    Haptics.play(MainActivity.this, Haptics.SCENE_BOTTOM_BTN);
                }

                @Override
                public void onRelease() {
                    net.sendBtn(0, false);
                    noteTouchUp();
                }

                @Override
                public void onRepeat() {
                }
            });
            HoldButton right = new HoldButton(this, "右键");
            right.setListener(new HoldButton.Listener() {
                @Override
                public void onPress() {
                    noteTouchDown();
                    net.sendBtn(1, true);
                    Haptics.play(MainActivity.this, Haptics.SCENE_BOTTOM_BTN);
                }

                @Override
                public void onRelease() {
                    net.sendBtn(1, false);
                    noteTouchUp();
                }

                @Override
                public void onRepeat() {
                }
            });
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            hlp.setMargins(dp(4), 0, dp(4), 0);
            bottom.addView(left, hlp);
            bottom.addView(right, new LinearLayout.LayoutParams(hlp));

            FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64));
            blp.gravity = Gravity.BOTTOM;
            blp.setMargins(dp(6), 0, dp(6), dp(6));
            modeLayer.addView(bottom, blp);
            bottomButtons = bottom;
        }

        // 信息屏覆盖层：最后添加，覆盖在触控板和底部左右键之上
        infoView = new MacInfoView(this);
        infoView.setListener(new MacInfoView.Listener() {
            @Override
            public void onWakeRequested() {
                hideInfoScreen();
            }
        });
        infoView.setConnected(net.getState() == Net.STATE_CONNECTED);
        infoView.setWakeEnabled(false);
        infoView.setVisibility(View.GONE);
        modeLayer.addView(infoView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        resetIdleTimer();
    }

    // ==================== 三指轻点输入面板（实时快照同步到 Mac） ====================

    private int nextInputSessionId() {
        // elapsedRealtime 单调递增；同一连接内 Mac 用有符号差值判断会话新旧。
        int id = (int) SystemClock.elapsedRealtime();
        if (id == lastInputSessionId) id++;
        lastInputSessionId = id;
        return id;
    }

    private void enterInputMode() {
        if (!inMode || infoVisible || inputModeActive || modeLayer == null || touchpadView == null) return;
        if (net.getState() != Net.STATE_CONNECTED) {
            toast("请先连接 Mac 后使用输入功能");
            return;
        }
        ui.removeCallbacks(idleTask);
        ui.removeCallbacks(inputSendTask);
        ui.removeCallbacks(inputRetryTask);
        inputModeActive = true;
        inputSyncBroken = false;
        inputOverLimit = false;
        inputNoAck = false;
        inputSessionId = nextInputSessionId();
        inputRevision = 0;
        inputAckedRevision = 0;
        inputLastSentRevision = -1;
        inputLastSentText = null;
        inputRetryCount = 0;
        touching = false;
        touchpadView.setInputCaptureMode(true);
        if (bottomButtons != null) bottomButtons.setVisibility(View.GONE);
        try {
            getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED);
        } catch (Throwable ignored) {
        }
        buildInputOverlay();
        final EditText et = inputEt;
        if (et != null) {
            et.requestFocus();
            et.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (inputModeActive && inputEt == et) showInputKeyboard(et);
                }
            }, 100L);
        }
    }

    /**
     * 输入框专用 EditText：
     * - 输入框为空时按删除键，不再做无意义的本地删除，而是把 Mac 退格键发送给 Mac；
     * - 回车/确认键统一映射为 Mac 回车键，不自动收起面板。
     * 输入框内有文字时删除仍由本地删除 + 文本快照同步完成，避免双删。
     */
    private final class InputEditText extends EditText {
        InputEditText() {
            super(MainActivity.this);
        }

        private boolean isBoxEmptyForRemoteDelete() {
            Editable t = getText();
            return t == null || t.length() == 0;
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            final InputConnection base = super.onCreateInputConnection(outAttrs);
            if (base == null) return null;
            return new InputConnectionWrapper(base, true) {
                @Override
                public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                    if (beforeLength > 0 && afterLength == 0 && inputModeActive
                            && isBoxEmptyForRemoteDelete()) {
                        onRemoteBackspacePressed();
                        return true;
                    }
                    return super.deleteSurroundingText(beforeLength, afterLength);
                }

                @Override
                public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
                    if (beforeLength > 0 && afterLength == 0 && inputModeActive
                            && isBoxEmptyForRemoteDelete()) {
                        onRemoteBackspacePressed();
                        return true;
                    }
                    return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength);
                }

                @Override
                public boolean sendKeyEvent(KeyEvent event) {
                    if (event != null && inputModeActive) {
                        int kc = event.getKeyCode();
                        if (kc == KeyEvent.KEYCODE_DEL) {
                            if (isBoxEmptyForRemoteDelete()) {
                                if (event.getAction() == KeyEvent.ACTION_DOWN) onRemoteBackspacePressed();
                                return true;
                            }
                        } else if (kc == KeyEvent.KEYCODE_ENTER || kc == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                            if (event.getAction() == KeyEvent.ACTION_DOWN) onRemoteReturnPressed();
                            return true;
                        }
                    }
                    return super.sendKeyEvent(event);
                }
            };
        }

        @Override
        public boolean onKeyDown(int keyCode, KeyEvent event) {
            if (inputModeActive) {
                if (keyCode == KeyEvent.KEYCODE_DEL) {
                    if (isBoxEmptyForRemoteDelete()) {
                        onRemoteBackspacePressed();
                        return true;
                    }
                } else if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                    onRemoteReturnPressed();
                    return true;
                }
            }
            return super.onKeyDown(keyCode, event);
        }

        @Override
        public boolean onKeyUp(int keyCode, KeyEvent event) {
            if (inputModeActive) {
                if (keyCode == KeyEvent.KEYCODE_DEL) {
                    if (isBoxEmptyForRemoteDelete()) return true;
                } else if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                    return true;
                }
            }
            return super.onKeyUp(keyCode, event);
        }
    }

    private void buildInputOverlay() {
        if (modeLayer == null) return;
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setGravity(Gravity.CENTER_HORIZONTAL);
        row.setPadding(dp(16), 0, dp(16), 0);

        final TextView status = new TextView(this);
        status.setTextSize(11);
        status.setTextColor(0xB3FFFFFF);
        status.setGravity(Gravity.CENTER);
        status.setSingleLine(true);
        status.setClickable(true); // 状态文字也属于输入浮层：点它不当作“点未遮住触控板”退出
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stlp.gravity = Gravity.CENTER_HORIZONTAL;
        stlp.bottomMargin = dp(6);
        row.addView(status, stlp);

        // 胶囊输入条：高度 48dp，圆角半径 24dp（两端各为半圆，合起来正好是一个直径 48dp 的整圆）
        final int barHeight = dp(INPUT_BAR_HEIGHT_DP);
        FrameLayout capsule = new FrameLayout(this);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(0xE61C1C1E);
        bg.setCornerRadius(barHeight / 2f);
        bg.setStroke(Math.max(1, dp(1)), 0x33FFFFFF);
        capsule.setBackground(bg);
        capsule.setClipToOutline(true);
        capsule.setElevation(dp(8));
        capsule.setClickable(true); // 胶囊内部空白区域也消费触摸，不穿透去退出输入

        final EditText et = new InputEditText();
        et.setBackground(null);
        et.setInputType(InputType.TYPE_CLASS_TEXT);
        et.setSingleLine(true);
        et.setHorizontallyScrolling(true);
        et.setTextColor(Color.WHITE);
        et.setHintTextColor(0x80FFFFFF);
        et.setHint("输入内容…");
        et.setTextSize(16);
        et.setIncludeFontPadding(false);
        et.setPadding(dp(18), 0, dp(52), 0);
        et.setGravity(Gravity.CENTER_VERTICAL);
        et.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        et.setSelectAllOnFocus(false);
        et.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, android.view.KeyEvent event) {
                // 回车/完成/发送等动作键映射为 Mac 回车；不自动收起面板
                if (event == null || event.getAction() == KeyEvent.ACTION_DOWN) {
                    onRemoteReturnPressed();
                }
                return true;
            }
        });
        capsule.addView(et, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView close = new TextView(this);
        close.setText("×");
        close.setTextColor(0xE6FFFFFF);
        close.setTextSize(20);
        close.setGravity(Gravity.CENTER);
        close.setIncludeFontPadding(false);
        GradientDrawable cbg = new GradientDrawable();
        cbg.setShape(GradientDrawable.OVAL);
        cbg.setColor(0x26FFFFFF);
        cbg.setStroke(Math.max(1, dp(1)), 0x33FFFFFF);
        close.setBackground(cbg);
        close.setClickable(true);
        close.setFocusable(false);
        close.setContentDescription("退出输入");
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                exitInputMode();
            }
        });
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(dp(34), dp(34));
        clp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        clp.rightMargin = dp(7);
        capsule.addView(close, clp);

        row.addView(capsule, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, barHeight));

        FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.gravity = Gravity.TOP;
        rlp.topMargin = dp(12);
        modeLayer.addView(row, rlp);

        inputOverlay = row;
        inputCapsule = capsule;
        inputEt = et;
        inputStatus = status;
        inputStatusText = null;
        inputStatusColor = 0;
        root.requestApplyInsets();

        inputWatcher = new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                onInputTextChanged();
            }
        };
        et.addTextChangedListener(inputWatcher);
        updateInputStatus();
    }

    private void showInputKeyboard(EditText et) {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(et, InputMethodManager.SHOW_IMPLICIT);
        } catch (Throwable ignored) {
        }
    }

    private void hideInputKeyboard(EditText et) {
        try {
            if (et == null) return;
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(et.getWindowToken(), 0);
        } catch (Throwable ignored) {
        }
    }

    /** 退出输入模式：隐藏输入法、胶囊输入框和面板；新会话下次重新三指轻点开始，不删除 Mac 已有文字。 */
    private void exitInputMode() {
        boolean wasActive = inputModeActive || inputOverlay != null;
        inputModeActive = false;
        ui.removeCallbacks(inputSendTask);
        ui.removeCallbacks(inputRetryTask);
        EditText et = inputEt;
        if (et != null) {
            if (inputWatcher != null) {
                try {
                    et.removeTextChangedListener(inputWatcher);
                } catch (Throwable ignored) {
                }
            }
            hideInputKeyboard(et);
            et.clearFocus();
        }
        inputWatcher = null;
        if (inputOverlay != null && modeLayer != null && inputOverlay.getParent() == modeLayer) {
            modeLayer.removeView(inputOverlay);
        }
        inputOverlay = null;
        inputCapsule = null;
        inputEt = null;
        inputStatus = null;
        inputSyncBroken = false;
        inputOverLimit = false;
        inputNoAck = false;
        inputLastSentText = null;
        inputLastSentBytes = null;
        inputLastSentRevision = -1;
        inputRevision = 0;
        inputAckedRevision = 0;
        inputRetryCount = 0;
        if (touchpadView != null) touchpadView.setInputCaptureMode(false);
        if (bottomButtons != null) bottomButtons.setVisibility(View.VISIBLE);
        if (wasActive && inMode) {
            applyTouchpadFullscreen(true);
            resetIdleTimer();
        }
    }

    private void onInputTextChanged() {
        if (!inputModeActive || inputEt == null || inputProgrammaticEdit) return;
        ui.removeCallbacks(inputSendTask);
        ui.removeCallbacks(inputRetryTask);
        ui.postDelayed(inputSendTask, TEXT_DEBOUNCE_MS);
    }

    /** 输入框为空时按删除：把退格键发给 Mac，用于删除 Mac 上已有文字/上一会话文字。 */
    private void onRemoteBackspacePressed() {
        if (!inputModeActive || inputEt == null || inputSyncBroken) return;
        if (net.getState() != Net.STATE_CONNECTED) {
            markInputBroken();
            return;
        }
        // 先把尚未经过 60ms 防抖发出的快照冲刷出去，保证“本地删空 → 再删 Mac 已有文字”的顺序正确
        ui.removeCallbacks(inputSendTask);
        sendCurrentInputSnapshot();
        net.sendKey(Proto.KEY_BACKSPACE);
    }

    /** 回车/确认键：先冲刷当前文本，再发送 Mac 回车，最后清空安卓输入框并开启新一段同步基线。 */
    private void onRemoteReturnPressed() {
        if (!inputModeActive || inputEt == null || inputSyncBroken) return;
        if (net.getState() != Net.STATE_CONNECTED) {
            markInputBroken();
            return;
        }
        ui.removeCallbacks(inputSendTask);
        if (inputEt.length() > 0 || inputLastSentRevision >= 0) {
            sendCurrentInputSnapshot();
        }
        ui.removeCallbacks(inputRetryTask);
        net.sendKey(Proto.KEY_RETURN);
        inputProgrammaticEdit = true;
        try {
            inputEt.getText().clear();
        } finally {
            inputProgrammaticEdit = false;
        }
        // 只清空安卓输入框与同步镜像基线，不删除 Mac 上已经输入的文字
        inputLastSentText = null;
        inputLastSentBytes = null;
        inputLastSentRevision = -1;
        inputRetryCount = 0;
        inputNoAck = false;
        inputOverLimit = false;
        updateInputStatus();
    }

    private void sendCurrentInputSnapshot() {
        if (!inputModeActive || inputEt == null) return;
        if (net.getState() != Net.STATE_CONNECTED) {
            markInputBroken();
            return;
        }
        if (inputSyncBroken) return;
        String text = inputEt.getText().toString();
        // UTF-8 字节数不会小于 UTF-16 字符数；先用字符数快速排除明显超限文本，避免无谓编码
        if (text.length() > Proto.TEXT_MAX_UTF8) {
            inputOverLimit = true;
            ui.removeCallbacks(inputRetryTask);
            updateInputStatus();
            return;
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > Proto.TEXT_MAX_UTF8) {
            inputOverLimit = true;
            ui.removeCallbacks(inputRetryTask);
            updateInputStatus();
            return;
        }
        inputOverLimit = false;
        if (inputLastSentRevision >= 0 && inputAckedRevision >= inputLastSentRevision
                && text.equals(inputLastSentText)) {
            updateInputStatus();
            return;
        }
        inputRevision++;
        inputLastSentRevision = inputRevision;
        inputLastSentText = text;
        inputLastSentBytes = bytes; // 重发复用同一份编码，避免每次重试重新转 UTF-8
        inputRetryCount = 0;
        inputNoAck = false;
        net.sendTextSnapshotUtf8(inputSessionId, inputLastSentRevision, bytes);
        updateInputStatus();
        ui.removeCallbacks(inputRetryTask);
        ui.postDelayed(inputRetryTask, TEXT_RETRY_MS);
    }

    private void retryInputSnapshot() {
        if (!inputModeActive || inputEt == null || inputSyncBroken || inputOverLimit) return;
        if (net.getState() != Net.STATE_CONNECTED) {
            markInputBroken();
            return;
        }
        if (inputLastSentRevision < 0 || inputAckedRevision >= inputLastSentRevision) return;
        if (inputRetryCount >= TEXT_MAX_RETRIES) {
            inputNoAck = true;
            updateInputStatus();
            return;
        }
        if (inputLastSentBytes == null) return;
        inputRetryCount++;
        net.sendTextSnapshotUtf8(inputSessionId, inputLastSentRevision, inputLastSentBytes);
        ui.postDelayed(inputRetryTask, TEXT_RETRY_MS);
    }

    private void handleInputTextAck(int sessionId, int revision) {
        if (!inputModeActive || sessionId != inputSessionId) return;
        if (revision > inputAckedRevision) inputAckedRevision = revision;
        if (inputLastSentRevision >= 0 && inputAckedRevision >= inputLastSentRevision) {
            inputNoAck = false;
            ui.removeCallbacks(inputRetryTask);
        }
        updateInputStatus();
    }

    private void markInputBroken() {
        if (!inputModeActive) return;
        inputSyncBroken = true;
        ui.removeCallbacks(inputSendTask);
        ui.removeCallbacks(inputRetryTask);
        updateInputStatus();
    }

    private void updateInputStatus() {
        if (inputStatus == null) return;
        String s;
        int color;
        if (inputSyncBroken) {
            s = "连接已断开，请退出后重试";
            color = 0xFFFF8A80;
        } else if (inputOverLimit) {
            s = "文本超过 8000 字节，已暂停同步";
            color = 0xFFFFD180;
        } else if (inputNoAck) {
            s = "Mac 端无响应，请确认已升级 1.15.0";
            color = 0xFFFFD180;
        } else if (inputLastSentRevision < 0) {
            s = "三指输入 · 实时同步";
            color = 0xB3FFFFFF;
        } else if (inputAckedRevision >= inputLastSentRevision) {
            s = "已同步";
            color = 0xB3FFFFFF;
        } else {
            s = "正在同步…";
            color = 0xB3FFFFFF;
        }
        if (s.equals(inputStatusText) && color == inputStatusColor) return;
        inputStatusText = s;
        inputStatusColor = color;
        inputStatus.setText(s);
        inputStatus.setTextColor(color);
    }
}