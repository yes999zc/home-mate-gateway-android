#!/usr/bin/env bash
# Home Mate · 小瑞 — 斐讯 R1 macOS 双击一键安装向导
# 双击此文件即可自动打开终端并启动 1 秒 ADB 点火 + 纯 HTTP 安装向导。
set -u
cd "$(dirname "$0")" || exit 1

if ! command -v python3 >/dev/null 2>&1; then
  echo "未检测到 python3，请先安装 Python 3（例如运行 xcode-select --install 或 brew install python）。"
  read -r -p "按回车键退出..."
  exit 1
fi

python3 ./provision_r1.py --wizard
RC=$?
echo ""
if [ "$RC" -ne 0 ]; then
  echo "安装向导退出（代码 $RC），请查看上方提示信息。"
fi
read -r -p "按回车键关闭窗口..."
exit "$RC"
