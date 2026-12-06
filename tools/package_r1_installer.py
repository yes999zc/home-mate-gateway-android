#!/usr/bin/env python3
"""Package the standalone Phicomm R1 one-click installer bundle (no git clone required).

Produces:
  build/outputs/apk/HomeMate-R1-Installer-v<version>.zip

Contents inside `HomeMate-R1-Installer-v<version>/`:
  - install_r1_windows.bat     (Windows double-click entry)
  - install_r1_macos.command   (macOS double-click entry, +x)
  - provision_r1.py            (1-sec ADB + pure-HTTP BootInstaller wizard)
  - firstinstall/hm-dl.dex     (25 KB prebuilt on-device HTTP downloader + installer)
  - README-小白必读.txt         (Plain-language quick start for Windows & macOS beginners)
"""

from __future__ import annotations

import argparse
import hashlib
import os
import re
import stat
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TOOLS = ROOT / "tools"
MANIFEST = ROOT / "app" / "src" / "main" / "AndroidManifest.xml"
OUT_DIR = ROOT / "build" / "outputs" / "apk"

README_TXT = """============================================================
Home Mate · 小瑞 — 斐讯 R1 小白一键安装向导 (v{version})
============================================================

一、开始前 3 项准备（非常重要，先看完再点！）
------------------------------------------------------------
1. 【R1 已连上家中 2.4 GHz Wi-Fi】
   - 原厂 3448 固件连上 Wi-Fi 后默认已开放 ADB 5555 端口，无需 Root、无需拆机。
   - 如还没配网（斐讯官方 App 已停服）：在微信搜「斐讯R1配网」/ 蓝牙配网小程序，长按 R1 顶部按键至橙灯慢闪（配网模式），连入家里的 2.4 GHz Wi-Fi（R1 不支持 5 GHz）。
   - 如果是在闲鱼买的「官改/小爱魔改」版，只要局域网 5555 端口开着且系统基于 Android 5.1 也可直接安装；不确定时先直接运行向导试试。

2. 【电脑和 R1 在同一个 Wi-Fi / 局域网，且电脑装好 2 个免费工具】
   - Python 3：https://www.python.org/downloads/
     * Windows 安装时务必勾选底部的「Add Python to PATH」！
   - ADB（Android Platform Tools）：
     * Windows：打开 PowerShell 运行  winget install Google.PlatformTools
       （或手动下载官方 platform-tools 解压并把目录加进环境变量 PATH）
     * macOS：终端运行  brew install android-platform-tools

3. 【先备好 3 个云端语音服务 API Key（装完后在网页填）】
   - 音箱的「耳朵 + 大脑 + 嘴巴」需要：语音识别（ASR）+ 大模型（LLM）+ 语音合成（TTS），推荐 硅基流动 / DeepSeek / 火山引擎（多数提供免费额度）。

二、安装步骤（不要只拖出单个文件，请把整个压缩包解压后再双击！）
------------------------------------------------------------
1. 把本压缩包完整解压到一个普通文件夹（例如桌面或下载目录）。
2. 双击启动安装向导：
   - Windows 用户：双击  install_r1_windows.bat
     * 【关键】如果弹出「Windows Defender 防火墙已阻止 Python 的部分功能」，
       请同时勾选「专用网络」和「公用网络」并点击「允许访问」！
       （向导会在本机开一个临时网页服务让 R1 下载安装包，拦截会导致超时。）
   - macOS 用户：右键 → 打开  install_r1_macos.command（首次提示未知开发者时按住 Control 点打开）。
3. 按窗口里的中文提示一步步回车：
   - 第 1 步：选择部署模式
     * 选 [1] 免 NAS 单机一体机（推荐，零 NAS，自动下载最新 Core + 网关两个 APK）
     * 选 [2] 连接家中 NAS Docker Core（已有 NAS 时可选）
   - 第 2 步：自动扫描或手动输入 R1 的局域网 IP
     * 向导会先查本机 ARP 缓存，若缓存为空会自动并发探测本机局域网 /24 网段的 5555 端口（自动跳过 VPN/Clash/Tailscale/虚拟机网卡）并校验 R1 身份。
     * 若仍未找到（或想跳过扫描），也可在路由器后台查看名为 phicomm / R1 / android 的设备 IP 直接输入，或命令行加 --subnet <网段/24> / --no-scan。
   - 第 3 步：向导会自动从 GitHub 下载最新签名 APK（国内慢时可按提示输入镜像加速前缀），
     仅用 1 秒 ADB 推送 25 KB 引导器，随后断开 ADB、通过局域网 HTTP 传包并自动完成安装。

三、装完后怎么用？（3 步点亮验收）
------------------------------------------------------------
1. 用手机或电脑浏览器打开向导最后给出的控制台网址：
     http://<R1的IP>:8930/
2. 首次打开按网页引导设置家庭管理员密码，然后在「服务配置」页面填入：
   - LLM（大模型）、ASR（语音识别）、TTS（语音合成），点击「测试」全部变绿。
3. 切到「状态」页面确认设备在线（绿色），对着 R1 喊一声默认唤醒词：
     「你好小瑞，今天几号？」
   听到回复即大功告成！后续升级直接在该网页点「Web-OTA」即可，无需再连电脑。

四、常见问题排错
------------------------------------------------------------
- 问：Windows 上提示找不到 python 或 adb？
  答：重新安装 Python 3 并勾选 Add Python to PATH，再打开新的命令窗口；ADB 可在 PowerShell 执行 winget install Google.PlatformTools 后重开窗口。
- 问：R1 下载安装包超时？
  答：99% 是 Windows 防火墙拦住了 Python 的局域网监听端口，或在公司/访客 Wi-Fi 开启了 AP 隔离。请放行 Python 防火墙规则并确保电脑与 R1 在同一路由器的家庭 Wi-Fi 下。
- 问：想恢复原厂固件？
  答：运行  python3 provision_r1.py --ip <R1的IP> --restore-stock

完整文档与最新版本：
- R1 详细指南：https://github.com/yes999zc/home-mate-gateway-android/blob/main/docs/phicomm-r1-guide.zh-CN.md
- Home Mate 官网：https://harness.fan
"""


def detect_version() -> str:
    txt = MANIFEST.read_text(encoding="utf-8")
    m = re.search(r'android:versionName="([^"]+)"', txt)
    if not m:
        raise RuntimeError(f"Could not find android:versionName in {MANIFEST}")
    return m.group(1).strip()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def add_file(zf: zipfile.ZipFile, src: Path, arcname: str, executable: bool = False) -> None:
    data = src.read_bytes()
    zi = zipfile.ZipInfo(arcname, date_time=(2026, 12, 6, 0, 0, 0))
    zi.compress_type = zipfile.ZIP_DEFLATED
    mode = (stat.S_IFREG | (0o755 if executable else 0o644)) << 16
    zi.external_attr = mode
    zf.writestr(zi, data)


def add_text(zf: zipfile.ZipFile, text: str, arcname: str) -> None:
    zi = zipfile.ZipInfo(arcname, date_time=(2026, 12, 6, 0, 0, 0))
    zi.compress_type = zipfile.ZIP_DEFLATED
    zi.external_attr = (stat.S_IFREG | 0o644) << 16
    zf.writestr(zi, text.encode("utf-8"))


def build_zip(version: str, out_dir: Path) -> Path:
    required = [
        (TOOLS / "install_r1_windows.bat", "install_r1_windows.bat", False),
        (TOOLS / "install_r1_macos.command", "install_r1_macos.command", True),
        (TOOLS / "provision_r1.py", "provision_r1.py", True),
        (TOOLS / "firstinstall" / "hm-dl.dex", "firstinstall/hm-dl.dex", False),
    ]
    for src, _, _ in required:
        if not src.is_file() or src.stat().st_size == 0:
            raise FileNotFoundError(f"Required installer payload missing or empty: {src}")

    out_dir.mkdir(parents=True, exist_ok=True)
    top = f"HomeMate-R1-Installer-v{version}"
    zip_path = out_dir / f"{top}.zip"
    tmp_path = out_dir / f"{top}.zip.part"

    with zipfile.ZipFile(tmp_path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for src, rel, is_exec in required:
            add_file(zf, src, f"{top}/{rel}", executable=is_exec)
        add_text(zf, README_TXT.format(version=version), f"{top}/README-小白必读.txt")

    os.replace(tmp_path, zip_path)
    return zip_path


def main() -> int:
    ap = argparse.ArgumentParser(description="Package HomeMate-R1-Installer-v<version>.zip")
    ap.add_argument("--version", default="", help="Override version (default: AndroidManifest.xml versionName)")
    ap.add_argument("--out-dir", default=str(OUT_DIR), help="Output directory")
    args = ap.parse_args()

    version = args.version.strip() or detect_version()
    zip_path = build_zip(version, Path(args.out_dir))
    digest = sha256_file(zip_path)
    print(f"PASS: Built {zip_path} ({zip_path.stat().st_size:,} bytes, sha256={digest})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
