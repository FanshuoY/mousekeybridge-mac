# MouseKeyBridge

MouseKeyBridge 是一套跨平台的键鼠 / 触控板工具，由 macOS 端和 Android 端组成：

- **macOS 端（MouseKeyBridge 1.15.1）**：菜单栏工具，支持把键盘按键映射为鼠标滚轮 / 中键，同时作为 MouseKeyBridge Air 安卓触控板的 Mac 接收端。
- **Android 端（MouseKeyBridge Air v1.8.4，versionCode 40）**：把安卓手机 / 平板当作 Mac 的无线触控板与输入设备，通过局域网 UDP 45678 通信，无需配对码。

> 当前配套版本：**Mac 1.15.1 + Android v1.8.4**。Android v1.8.4 的通信协议与 Mac 1.15.1 完全兼容。

## 目录结构

```text
.
├── README.md
├── build_mac.sh                  # macOS 一键构建脚本
├── 一键编译并安装.command         # macOS 双击编译并安装
├── mac/                          # macOS 源码
│   ├── MouseKeyBridge.m
│   ├── Info.plist
│   └── AppIcon.icns
├── android/                      # Android 完整工程（无 Gradle，直接脚本构建）
│   ├── AndroidManifest.xml
│   ├── build_apk.sh
│   ├── mkbair.keystore
│   ├── res/
│   └── src/com/fanshuo/mkbair/
└── MouseKeyBridge-Air-v1.8.4.apk # Android 成品 APK
```

## 主要功能

- **触控板与手势**：单指移动 / 轻点左键、双指滚动 / 右键 / 长按拖拽、三指与四指滑动（调度中心、显示应用窗口、切换桌面等）、侧边单指横滑触发台前调度、四指轻点自定义快捷键、五指按下进入 Mac 状态信息屏。
- **三指轻点输入同步（Android v1.8.0+ / Mac 1.15.0+）**：三指轻点唤起胶囊输入框，使用设备输入法或语音输入，文字变化实时同步到 Mac 当前焦点；输入框固定在屏幕顶部，兼容悬浮键盘；点击未遮住触控板的区域或“×”退出输入，不删除 Mac 已有文字。
- **删除 / 回车映射（Android v1.8.2+ / Mac 1.15.1+）**：输入框为空时按删除键发送 Mac Backspace，回车 / 确认键发送 Mac Return；回车只清空安卓输入框，不删除 Mac 已输入文字。
- **Mac 状态信息屏**：闲置一段时间，或检测到物理鼠标 / 触控板操作时自动显示；包含时钟、CPU、GPU、内存、磁盘与前几个高占用进程；纯黑背景、细线数字时钟；触摸屏幕返回触控板。
- **主界面悬浮旋转球（Android v1.8.4）**：仅主界面显示。点击旋转 90°，四个方向循环并记住；可拖动，松手后保存位置，下次打开继续保留；长按恢复“跟随系统”；进入全屏触控板 / 三指输入模式时自动隐藏。
- **振动反馈**：每个场景独立开关与强度，适配转子马达的长脉冲振动；三指轻点唤起输入面板也有独立震动。

## 连接方式

1. 确保 Android 设备与 Mac 在同一局域网（同一 Wi-Fi）。
2. 在 Mac 端设置窗口勾选「启用触控板接收（UDP）」，端口默认 `45678`。
3. 打开 Android 应用，填入 Mac 的 IP（或点「扫描局域网内的 Mac」），点击连接即可，无需配对码。
4. 连接成功后点击「进入触控板模式（全屏）」。

## macOS 端

环境要求：macOS 12 及以上、已安装 Xcode Command Line Tools（`clang`、`codesign`）。Mac 端不使用 GitHub Actions，直接在本机编译。

### 一键编译并安装（推荐）

双击根目录的 **`一键编译并安装.command`**，脚本会自动编译并替换 `/Applications/MouseKeyBridge.app`，然后启动应用。若被文本编辑器打开，先在终端执行一次：

```bash
chmod +x 一键编译并安装.command build_mac.sh
```

### 终端手动编译

```bash
./build_mac.sh             # 只编译到 ./build/MouseKeyBridge.app
./build_mac.sh --install   # 编译并替换 /Applications/MouseKeyBridge.app
MKB_UNIVERSAL=1 ./build_mac.sh  # 构建 x86_64 + arm64 通用二进制（最低 macOS 12.0）
```

### 首次运行

- 若被 Gatekeeper 拦截：在「应用程序」里右键 `MouseKeyBridge` → 打开，或到「系统设置 → 隐私与安全性」点「仍要打开」。
- 到「系统设置 → 隐私与安全性 → 辅助功能」授权 MouseKeyBridge；重新编译安装后如果签名变化，需要把开关关闭再打开一次。
- 配置文件位于 `/Applications/MouseKeyBridge.ini`。
- 开机自启动默认开启，可在状态栏菜单关闭；对应 `~/Library/LaunchAgents/com.fanshuo.mousekeybridge.plist`，重新编译安装后会自动修正路径。
- 台前调度：先在 macOS 系统设置中给“打开/关闭台前调度”绑定快捷键，然后在 MouseKeyBridge 设置窗口点「读取系统快捷键」自动填入，或手动录制。

## Android 端

### 直接安装

下载仓库根目录的 `MouseKeyBridge-Air-v1.8.4.apk`，传到设备上安装（需允许安装未知来源应用）。最低支持 Android 5.0（API 21），target API 30；开发与测试设备为 Android 11（一加 Ace 2 Pro）。Root（KernelSU）仅用于可选的保活增强，没有 root 也可以使用主要功能。

### 从源码构建

需要 JDK 17、Android SDK Build-Tools 34.0.0 与 Platform `android-30`。`build_apk.sh` 默认使用 `~/toolchain/jdk17` 和 `~/toolchain/sdk`，如本机路径不同，请修改脚本顶部对应的路径变量。

```bash
cd android
bash build_apk.sh
```

构建产物会输出到仓库根目录：`MouseKeyBridge-Air-v1.8.4.apk`。

说明：`android/mkbair.keystore` 是本应用自用的签名文件（alias `mkbair`），用于生成与现有 APK 相同签名的更新包，方便覆盖安装升级；请不要用它给其他应用签名。

## 最近更新

- **Android v1.8.4**：主界面新增可拖动悬浮旋转球，点击旋转 90° 并在四个方向循环，记住方向和位置，长按恢复跟随系统；只在主界面显示。
- **Android v1.8.3**：新增「三指轻点（唤起输入面板）」独立振动场景，默认开启。
- **Android v1.8.2 / Mac 1.15.1**：删除键与回车键映射到 Mac；文本快照与按键进入同一有序队列，回车后只重置镜像基线，不删除 Mac 已有文字。
- **Android v1.8.1**：输入胶囊固定在屏幕顶部，解决悬浮键盘下输入框落到屏幕底部的问题；同时优化文本快照同步性能。
- **Android v1.8.0 / Mac 1.15.0**：新增三指轻点输入同步（`T_TEXT 0x0B` 分片快照 + `T_TEXT_ACK 0x0C`），Mac 端按最长公共前缀退格并以 Unicode 注入。
- **Mac 1.14.0 / Android v1.7.0**：双端性能、稳定性与冗余优化，协议保持兼容。