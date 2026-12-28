#!/bin/bash
# MouseKeyBridge 1.15.1（macOS）一键构建脚本
# 用法：  ./build_mac.sh            只构建到 ./build/MouseKeyBridge.app
#         ./build_mac.sh --install 构建并替换 /Applications/MouseKeyBridge.app（不动 MouseKeyBridge.ini）
#         MKB_UNIVERSAL=1 ./build_mac.sh   构建 x86_64 + arm64 通用二进制（GitHub Actions 用）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
OUT="$ROOT/build"
APP="$OUT/MouseKeyBridge.app"
SRC="$ROOT/mac/MouseKeyBridge.m"
PLIST="$ROOT/mac/Info.plist"

ARCH_FLAGS=""
if [ "${MKB_UNIVERSAL:-0}" = "1" ]; then
  ARCH_FLAGS="-arch x86_64 -arch arm64"
fi

echo "[1/4] 编译 MouseKeyBridge.m ${ARCH_FLAGS:-(本机架构)}"
rm -rf "$OUT"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
# shellcheck disable=SC2086
clang -fobjc-arc -O2 -Wall -mmacosx-version-min=12.0 $ARCH_FLAGS \
  -framework Cocoa -framework ApplicationServices -framework IOKit \
  -o "$APP/Contents/MacOS/MouseKeyBridge" "$SRC"

echo "[2/4] 写入 Info.plist 与应用图标"
cp "$PLIST" "$APP/Contents/Info.plist"
cp "$ROOT/mac/AppIcon.icns" "$APP/Contents/Resources/AppIcon.icns"

echo "[3/4] ad-hoc 签名"
codesign --force --sign - "$APP"
codesign --verify --verbose "$APP"
if command -v lipo >/dev/null 2>&1; then
  echo "二进制架构：$(lipo -archs "$APP/Contents/MacOS/MouseKeyBridge")"
fi

if [ "${1:-}" = "--install" ]; then
  echo "[4/4] 安装到 /Applications/MouseKeyBridge.app"
  if pgrep -x MouseKeyBridge >/dev/null 2>&1; then
    echo "请先退出正在运行的 MouseKeyBridge（菜单栏 → 退出 MouseKeyBridge）后再执行 --install"
    exit 1
  fi
  rm -rf "/Applications/MouseKeyBridge.app"
  cp -R "$APP" "/Applications/MouseKeyBridge.app"
  echo "已安装：/Applications/MouseKeyBridge.app（/Applications/MouseKeyBridge.ini 未改动）"
  echo "注意：签名已变化，请在 系统设置 → 隐私与安全性 → 辅助功能 中把 MouseKeyBridge 关闭再重新打开。"
else
  echo "[4/4] 构建完成：$APP"
fi
ls -l "$APP/Contents/MacOS/MouseKeyBridge"