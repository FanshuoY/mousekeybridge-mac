#!/bin/bash
# 双击本文件即可编译并安装 MouseKeyBridge 到 /Applications
cd "$(dirname "$0")" || exit 1

echo "======================================"
echo " MouseKeyBridge 一键编译并安装"
echo "======================================"
echo

if pgrep -x MouseKeyBridge >/dev/null 2>&1; then
  echo "检测到 MouseKeyBridge 正在运行，正在请旧版退出…"
  osascript -e 'tell application "MouseKeyBridge" to quit' >/dev/null 2>&1 || true
  sleep 1
  if pgrep -x MouseKeyBridge >/dev/null 2>&1; then
    echo "请先在菜单栏点击「退出 MouseKeyBridge」，然后按回车继续…"
    read -r _
  fi
fi

chmod +x ./build_mac.sh
./build_mac.sh --install
RC=$?

echo
if [ $RC -eq 0 ]; then
  echo "✅ 编译并安装完成！"
  echo "正在启动 MouseKeyBridge…"
  open "/Applications/MouseKeyBridge.app"
  echo "请到 系统设置 → 隐私与安全性 → 辅助功能，把 MouseKeyBridge 开关关闭再打开一次。"
else
  echo "❌ 编译失败，请把上面的报错截图发给助手。"
fi
echo
read -n 1 -s -r -p "按任意键关闭本窗口…"
echo
exit $RC
