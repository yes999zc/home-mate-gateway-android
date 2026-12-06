<div align="center">
  <h1>Home Mate Android 通用客户端与语音网关</h1>
  <p>
    <strong>一个自适应 APK，把安卓带屏音箱、4 寸 86 墙面控制面板、平板、主力机与废旧安卓手机秒变全屋 AI 语音终端</strong>
  </p>
  <p>
    <a href="README.md">English</a> ·
    <a href="README.zh-CN.md"><strong>简体中文</strong></a> ·
    <a href="https://harness.fan">官方网站 (harness.fan)</a>
  </p>
  <p>
    <img src="https://img.shields.io/badge/Release-v2.6.2_(R1小白安装包_%2B_单调时钟)-E5A952?style=flat-square" alt="Release v2.6.2" />
    <img src="https://img.shields.io/badge/Android-5.0_(API_21)_~_16-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 5-16" />
    <img src="https://img.shields.io/badge/Protocol-Northbound_v2-2563EB?style=flat-square" alt="Northbound v2" />
    <img src="https://img.shields.io/badge/离线唤醒-Sherpa--ONNX_JNI-1f6b45?style=flat-square" alt="离线唤醒" />
    <img src="https://img.shields.io/badge/License-AGPL--3.0--only_%2B_Commercial-0F766E?style=flat-square" alt="License" />
  </p>
</div>

---

## 认识「小瑞」— 48×48 像素桌面精灵（`v2.5.0` 正式发布）

<p align="center">
  <img src="docs/assets/xiaorui-showcase.png" alt="小瑞 48x48 像素桌面精灵 — 8 种表情动作态（待机、聆听、思考、说话、听歌、睡眠、拖拽、边缘探头）" width="88%" />
</p>

自 **`v2.5.0`** 起，Home Mate Android 正式推出基于 **Pet Pack Spec v1** 打造的 **「小瑞」48×48 像素桌面精灵**（内置于 `full-arm64` 与 `universal` 安装包）：
- **三场景无缝协同**：支持在 **语音主舞台** 一键切换「3D 星云球 ↔ 像素小瑞」、**OLED 床头息屏 StandBy** 伴睡呼吸、以及系统级 **桌面悬浮小精灵**（默认贴边半探头不挡操作）。
- **8 种细腻像素态 + 单焦点光效**：覆盖 `IDLE`（待机）、`LISTENING`（冰蓝聆听光环）、`THINKING`（思考闪烁）、`SPEAKING`（胸口暖琥珀核随语音实时律动）、`MUSIC`（耳机与低音节拍）、`SLEEP`（息屏打盹）、`DRAG`（拎起拖拽）与 `PEEK`（左右贴边自动镜像探头）。
- **自然手势与快捷胶囊**：单击立即唤醒（半双工或直进全双工可配置）、双击切换全双工 S2S 聊天、长按呼出快捷菜单（全双工 / 静音 / 打开主界面 / 临时隐藏）、拖拽至底部 `×` 隐藏且通知栏可一键唤回，空闲 3 秒自动缩回边缘探头。

---

## 生态定位与使用前提

本仓库是 **Home Mate** 统一四仓开源生态中的 **Android 通用自适应客户端与语音网关**：

| 仓库 | 最新版本 | 定位 | 关系 |
| :--- | :--- | :--- | :--- |
| **[`yes999zc/home-mate`](https://github.com/yes999zc/home-mate)** | [`v0.6.2`](https://github.com/yes999zc/home-mate/releases/tag/v0.6.2) | 核心边缘大脑（`hm-core` + Vue 3 控制台 + 家庭主脑编排 + 预编译 Android 独立 Core APK） | **必需前置条件**：NAS / 电脑运行 Docker Core，或直接安装预编译伴侣 Core APK 实现零 NAS 单机运行 |
| **[`yes999zc/home-mate-gateway-linux`](https://github.com/yes999zc/home-mate-gateway-linux)** | [`v0.3.1`](https://github.com/yes999zc/home-mate-gateway-linux/releases/tag/v0.3.1) | Linux 统一硬件语音网关（Echo Dot 2 + 小米 LX06 256MB / 128MB） | 家庭硬件音箱节点，可在 Android「全屋」页统一发现与控播 |
| **[`yes999zc/home-mate-gateway-esp32`](https://github.com/yes999zc/home-mate-gateway-esp32)** | [`v0.1.2`](https://github.com/yes999zc/home-mate-gateway-esp32/releases/tag/v0.1.2) | ESP-IDF 6.1 一仓三板 ESP32-S3 网关（CHD 3.5 寸 / CubeBox 1.54 寸 / 无屏） | 同屋 ESP32-S3 桌面屏与语音终端（WakeNet9、全双工 S2S、`DisplayImage`） |
| **`yes999zc/home-mate-gateway-android`** *（本仓）* | [`v2.6.2`](https://github.com/yes999zc/home-mate-gateway-android/releases/tag/v2.6.2) | Android 通用自适应零依赖 APK（内置**小瑞像素桌宠**、**斐讯 R1 零编译一键安装包**与**网关侧 Silero VAD**） | 通过局域网或 Tailscale 接入 `hm-core`，兼具远场语音终端 + 全屋中控 |

### 斐讯 R1 智能音箱原生自适应支持（零拆机 · 零编译一键安装）
- 直接集成于通用 APK 内置独立隔离模块 `device/r1/`（普通手机/平板零开销自动跳过，不新增仓库）。
- 针对 RK3229 32 位四核深度优化：单线程离线 KWS（待机 CPU 从 74% 降至 ~22%）、15 秒重载超时、低延迟局域网播放缓冲、防跨房微弱底噪误唤醒门限与全仓 76 类 Android 5.1 (API 22) 字节码零隐患校验。
- 复用原厂 `msgcenter` 氛围灯与音乐律动灯效、原厂 DSP 音效与 5 段哈曼 EQ 预设、顶键快捷操作，以及原厂 `EchoService` **蓝牙 A2DP Sink + DLNA + AirPlay** 无线投送与语音焦点协同。
- **小白零编译一键安装**：从最新 Release 下载解压 **[`HomeMate-R1-Installer-v2.6.2.zip`](https://github.com/yes999zc/home-mate-gateway-android/releases/latest)**，Windows 双击 `install_r1_windows.bat`（macOS 右键打开 `install_r1_macos.command`），自动拉取预编译签名 Core + 网关 APK，1 秒 ADB 纯 HTTP 装完 — 详见 **[斐讯 R1 小白接入指南](docs/phicomm-r1-guide.zh-CN.md)** / **[English Guide](docs/phicomm-r1-guide.md)**。

### R1 语音前端、单调时钟与网关侧 Silero VAD（`v2.6.2`）
- **按类分派的关键词处理（v0.33）**：Core 下发的直达指令词（暂停播放/继续播放/下一首/停止播放）仅作为带类别标注的关键词事实转发，**不打开唤醒窗口**——不进入 `listening`、不暂停外部播放、不冲刷预滚缓冲；真正的唤醒词保持经典路径（无意图映射的旧版 Core 保持乐观唤醒，2.5 秒无应答自动回退）。
- **退下自我听闻守卫**：双否决退下规则（近端占优 + 实测锁定 的消除器信任）先裁决本地退出；被否决的退下不再冲刷，而是携带真实 `self_heard` 判定与 `PlaybackOverlap` 描述符（`play_id` + 同采集时钟区间）上报，让 Core 的 `self_heard_retreat_overlap` 否决首次在本链路可达。
- **块对齐网关 VAD（`gateway_vad`）**：固定校验的 Silero 模型（使用前先验 sha256）为每个 80 ms 上行块在上行门控**之前**标记各自独立的 `vad_speech` 判定，冲刷的预滚块绝不继承更新的判决。默认 `triggered` 模式仅在语音回合打开时推理（待机 CPU 零增加）；`reduced` / `continuous` 位于 `gateway_vad_mode` 开关之后，并配有 >60 ms 看门狗；v2.6.0 起还可在配机时直接翻转：`tools/provision_r1.py --gateway-vad on|off --gateway-vad-mode triggered|reduced|continuous`（应用状态回读核验）。
- **全双工单写入方修复**：`mode_set` / `config_apply(duplex)` / 恢复统一走一个带校验的写入方——「重启后陈旧 `duplex_requested:"half"` + 陈旧块哈希」竞态已修复，非法取值直接拒绝而非静默接受。
- **诚实的 Core `audio_eq` 落地**：网关声明 `config_block_audio_eq`；`off` 映射为真正的 FLAT 原声直通（释放软件 Equalizer/BassBoost），Core 音色按设备所选预设渲染且回执如实说明（`rendering:"device_preset"`、`bands_rendered:false`），应用失败上报 `failed` + `error_code`——绝不谎报确认。
- **稳定的配机设备 ID 与 AEC 实测工具**：`--device-id` 持久化到系统设置存储，重装不丢（回读核验；不再产生孤儿 `android-rk322x-box-*` 设备行）；开发者专用的 30 秒硬件 AEC 采集三通 + 离线 `tools/aec_erle.py` ERLE 分析（自检从已知 20 dB 合成衰减恢复出 19.94 dB）用实测数据回答硬件 AEC 的所有问题。
- **轻量 CI**：GitHub Actions 现已在每次 push / PR 上运行 `tools/test_jvm.sh`（19 道 JVM 闸门：14 个测试套件、纯 Java API-22 字节码审计、配机工具自检、AEC 自检、签名守卫）以及全量 76 类 Android SDK 编译与 API-22 字节码审计（`tools/check_all_classes_api22.sh`）。

### 接入前置条件
1. **一台运行中的 Home Mate Core（`hm-core`）**：
   - **完整语音 + 管理模式（推荐 NAS / 服务器全量 Docker）**：确保局域网或 Tailscale 可达 `:8930`（HTTP 控制台/API）、`:8932`（Northbound v2 语音网关，需开启 `HM_GATEWAY_ALLOW_LAN=1`）与 `:8933/udp`（一键自动发现）。
   - **仅管理模式（Manage-Only）**：若连接独立运行的音箱本体 Core（默认仅开放 `:8930`、`:8932` 仅回环监听），APP 自动以管理模式上线，支持文字对话、全屋控播与内嵌控制台，不刷重连告警。
2. **身份认证（二选一）**：
   - **家庭配对令牌（推荐）**：在 `hm-core` Web 控制台生成家庭管理员 Token，填入 APP 核心档案卡片。
   - **局域网可信设备免密豁免（`lan_gateway_exempt`）**：在 `hm-core`「安全设置」开启后，同局域网 RFC 1918 或 Tailscale（`100.64.0.0/10`）设备可免 Token 进行日常语音与对话查询（清空记录与高危管理操作仍严格校验管理员 Token）。

---

## 实机自适应界面截图（手机 4:3 · 带屏音箱 4:3 · 86 墙面屏 1:1）

<table>
  <tr>
    <td width="50%">
      <img src="docs/assets/android-zh-voice-history-4x3.png" alt="语音主页与统一对话历史清空 (4:3)" />
      <p align="center"><strong>1. 语音主页与统一对话历史清空（手机端 · 4:3）</strong><br>3D 粒子星云球、底部实时字幕条与右上角完整历史面板同步，一键清空当前与归档记录</p>
    </td>
    <td width="50%">
      <img src="docs/assets/android-zh-rooms-settings-4x3.png" alt="全屋多房间控制与设置页 (4:3)" />
      <p align="center"><strong>2. 全屋多房间控播与设置页（手机端 · 4:3）</strong><br>多核心自由切换、86 墙面屏桌面常驻模式、后台防杀管理与 GitHub Releases 自动更新</p>
    </td>
  </tr>
  <tr>
    <td width="50%">
      <img src="docs/assets/android-zh-display-4x3.png" alt="带屏音箱与平板自适应布局 (原生 4:3)" />
      <p align="center"><strong>3. 带屏音箱 / 平板横屏布局（原生 4:3）</strong><br>自动切换左侧导航栏，适配安卓带屏音箱、桌面支架平板与床头时钟</p>
    </td>
    <td width="50%">
      <img src="docs/assets/android-zh-panel86-1x1.png" alt="4寸86墙面控制面板自适应布局 (原生 1:1)" />
      <p align="center"><strong>4. 4 寸 86 墙面控制面板（原生 1:1）</strong><br>方屏紧凑排布 + 可选 Kiosk Launcher 桌面常驻，让墙面屏一秒接入全屋语音</p>
    </td>
  </tr>
</table>

---

## 3 个版本 APK 怎么选？（作用与区别一目了然）

三个安装包**界面与业务代码完全一致**，且使用同一把签名证书（彼此可直接覆盖升级，不丢配置），唯一区别在于是否打包本地离线唤醒引擎（Sherpa-ONNX JNI 原生库 + 中文 KWS 模型）与 CPU 架构：

> **正式发布签名证书切换说明（`v2.3.18+`）**：自 `v2.3.18` 起，官方 Release 已切换至独立的 4096 位 RSA 正式发布签名证书（`CN=Home Mate, O=Home Mate, C=US`，SHA-256 指纹：`CC:84:23:73:F1:63:D3:69:76:9B:21:59:D7:AD:CC:EC:0C:0E:86:96:B6:9C:E8:B8:77:8F:8D:83:AC:AF:81:B7`）。若此前已安装 `<= v2.3.17`，首次升级前请先**卸载旧版一次**再安装 `v2.3.18+`（此后所有版本均可直接覆盖升级）。

| 版本 | 体积 | 内置原生组件 | 适用设备 / 推荐场景 |
| :--- | :--- | :--- | :--- |
| **[`full-arm64`（`v2.6.2`）](https://github.com/yes999zc/home-mate-gateway-android/releases/download/v2.6.2/HomeMate-Gateway-v2.6.2-full-arm64.apk)** | **~15 MB** | 64 位 `arm64-v8a/libsherpa-onnx-jni.so` + 离线 KWS 模型 + **小瑞像素桌宠** | **现代 64 位安卓手机 / 平板首选**——支持免提离线语音唤醒与小瑞桌宠，体积比通用包小 8 MB |
| **[`universal`（`hm.apk`）](https://github.com/yes999zc/home-mate-gateway-android/releases/download/v2.6.2/HomeMate-Gateway-v2.6.2-universal.apk)** | **~23 MB** | 同时含 **64 位 `arm64-v8a` + 32 位 `armeabi-v7a`** 原生库 + 离线 KWS 模型 + **小瑞像素桌宠** | **32 位 86 墙面屏、老旧安卓平板、斐讯 R1，或不确定设备架构时闭眼选它** |
| **[`slim`（`v2.6.2`）](https://github.com/yes999zc/home-mate-gateway-android/releases/download/v2.6.2/HomeMate-Gateway-v2.6.2-slim.apk)** | **~395 KB** | 纯 Java/DEX（不含本地离线唤醒引擎、模型与桌宠素材） | **极轻量纯控制端**——支持全屋切控、文字对话、点击按钮语音与设置，适合存储极紧或不需要随时喊唤醒词的设备 |
| **[`HomeMate-R1-Installer-v2.6.2.zip`](https://github.com/yes999zc/home-mate-gateway-android/releases/download/v2.6.2/HomeMate-R1-Installer-v2.6.2.zip)** | **~58 KB** | Windows `.bat` + macOS `.command` + `provision_r1.py` + `hm-dl.dex` + 小白必读 | **斐讯 R1 专用小白一键安装包**——解压双击即可自动下载签名 Core + 网关 APK，无需 `git clone` |

校验文件：[`SHA256SUMS.txt`（`v2.6.2`）](https://github.com/yes999zc/home-mate-gateway-android/releases/download/v2.6.2/SHA256SUMS.txt)。

### 手机 / 平板小白 5 步快速上手（无需电脑命令行）

1. **下载安装**：手机浏览器直接点上方 `full-arm64`（32 位老设备/86 屏选 `universal`），安装时按系统提示开启「允许安装未知应用」。
2. **授予关键权限**：打开 App 授予 **麦克风** 权限；如需开启小瑞悬浮桌宠和息屏随时唤醒，建议顺手允许 **悬浮窗** 并在 App「设置」里关闭 **电池优化**。
3. **连接家庭大脑**：
   - **有 NAS Docker Core**：点「扫描局域网 Core」（UDP `:8933` 自动发现），或在 `http://<NAS_IP>:8930` 控制台复制配对令牌粘贴（也可在控制台「安全」里开启局域网网关免密）。
   - **无 NAS（闲置手机免 NAS 全合一）**：顺手到 [Core 主仓 `v0.6.2`](https://github.com/yes999zc/home-mate/releases/tag/v0.6.2) 下载安装 `HomeMate-Core-v0.6.2-android-universal.apk`，打开 Core 后在网关 App 里填 `127.0.0.1:8932` 即可！
4. **配置语音密钥**：浏览器打开 `http://<Core_IP>:8930` 按 [主仓 3.9 节控制台配置速查](https://github.com/yes999zc/home-mate/blob/main/README.zh-CN.md#39-首次控制台配置llm--asr--tts--s2s-全双工与唤醒词速查) 填好 LLM / ASR / TTS 并测通全绿。
5. **喊一声验收**：看到状态栏变绿后，直接喊默认唤醒词 **`你好小瑞，今天几号？`**！

---

## 全品类安卓设备自适应矩阵

| 设备形态 | 系统要求 | 自适应布局与特性 |
| :--- | :--- | :--- |
| **主力手机 / 折叠屏 / 闲置废旧安卓手机** | Android 8 ~ 16 | 底部 4-Tab（对话 / 全屋 / 控制台 / 设置）、3D 星云球、免提离线唤醒与播中打断，让旧手机重获新生 |
| **安卓带屏智能音箱 / 桌面平板** | Android 7 ~ 16 | 横屏左侧导航栏、OLED 纯黑 StandBy 床头时钟、实时对话字幕与全屋控播 |
| **4 寸 86 墙面智能控制面板（`1:1`）** | Android 6 ~ 11 | 方屏单页紧凑自适应 + 可选 **86 墙面屏桌面常驻模式（Kiosk Launcher）** |
| **无屏安卓音箱（斐讯 R1 等）** | Android 5.0 (API 21)+ | 前台保活服务、电池优化豁免管理与 24/7 远场语音网关 *（用 `python3 tools/provision_r1.py` 一键装机，内置 HTTP 拉包 + `trap '' HUP` 脱机 `pm install`；原厂 R1 请勿直接用前台 `adb install -r`）* |

---

## 核心特性

- **零配置开箱与多路由故障切换**：UDP `:8933` 一键扫描局域网核心 + 手动添加 IP/域名/Tailscale；按 `core_id` 自动合并局域网与 Tailscale 双路由，网络恢复时优先回切低延迟局域网。
- **离线 KWS + 播中 PBFDAF 回声消除打断**：内置 Sherpa-ONNX Zipformer int8 JNI 唤醒引擎，采用独立手机端灵敏度默认基线（`0.22 / 3.00`，不被 Dot2/LX06 音箱全局参数覆盖），1.6 秒唤醒前滚缓冲 + 软件 PBFDAF AEC，支持播报与播放音乐中途直接语音打断。
- **统一对话记录与一键清空联动**：右上角「对话记录」完整呈现当前与「退下」归档的历史对话；点击 **「清空」** 调用 `DELETE /api/v0/devices/{id}/conversation`（`include_archived: true`，自动兼容旧版 Core），右上角记录与首页底部字幕条同步清空。
- **按需全双工 S2S 实时聊天与硬件回声门控（`v2.4.0`）**：日常默认稳定半双工；点击 **「全双工 · 实时聊天」**（或直接对设备说 **“开启聊天模式” / “开启全双工”**）即可进入端到端全双工实时语音聊天，内置硬件 AEC 逐块回声门控（`audio_chunk.echo_gated`）、AudioTrack 尾音宽容与轮间持续上行保活，实测 ~18 ms 播中随时打断，随时说「退下吧」毫秒级回到半双工。
- **后台防杀（电池优化）可开可关**：未豁免时一键申请白名单；已开启后再次点击会直接跳转系统应用详情 / 电池优化管理页并给出操作提示，方便随时关闭或调整。
- **GitHub Releases 自动更新**：默认检查 `https://api.github.com/repos/yes999zc/home-mate-gateway-android/releases/latest`，按设备 64/32 位 ABI 自动匹配 `full-arm64` / `universal` 安装包，同时兼容自定义局域网/NAS `version.json` 镜像源。
- **双语与三态主题**：100% 简体中文 / English 实时切换，支持跟随系统 / 浅色白天 / OLED 深色夜间。

---

## AI 编程助手一键接入与编译提示词

### 提示词 A：零基础接入我的手机 / 废旧手机 / 86 墙面屏
```text
请帮我把 Home Mate Android 通用端（https://github.com/yes999zc/home-mate-gateway-android）连接到我局域网 192.168.1.10 的 Home Mate Core：

1. 检查 `http://192.168.1.10:8930/api/v0/auth` 与 `/api/v0/status`，确认 Core 在线、已开启 `HM_GATEWAY_ALLOW_LAN=1` 监听 `:8932`，且 UDP `:8933` 发现广播可用。
2. 按我的设备帮我选好对应 APK（64 位手机/平板选 `full-arm64`，32 位 86 墙面屏/老平板选 `universal`，仅遥控选 `slim`）。
3. 指导我在 APP 核心卡片中填入家庭配对令牌（或按需开启局域网免密豁免 `lan_gateway_exempt`），并核对 `/api/v0/mode` 中手机设备已在线且灵敏度保持独立的 `0.22 / 3.00`。
```

### 提示词 C（斐讯 R1 专享）：零编译一键安装包 + Web-OTA 维护
```text
请帮我将 Home Mate Android 网关 v2.6.2（https://github.com/yes999zc/home-mate-gateway-android）部署到我的斐讯 R1 音箱（<R1_IP>，原厂 3448 固件未 Root，连上 2.4G Wi-Fi 后默认已开放 ADB 5555 端口）：

1. 从 Release v2.6.2 下载 HomeMate-R1-Installer-v2.6.2.zip 并完整解压；严禁对 R1 原厂单线程 `adbd` 执行前台 `adb install -r` 或大包 `adb push`。
2. 运行一键向导（Windows 双击 `install_r1_windows.bat` 并允许防火墙，macOS 右键打开 `install_r1_macos.command`，或执行 `python3 provision_r1.py --ip <R1_IP> --device-id r1-study --core-host <127.0.0.1 或 NAS_IP> --room "书房" --auto-download`），向导会自动从 Release 下载预编译签名 Core + 网关 APK 并校验 `SHA256SUMS.txt`。
3. 确认装机结束后本机 `adb devices` 无残留连接，核对 `/api/v0/status` 中 `r1-study` 在线、`gateway_vad` 与 Web-OTA 能力就绪（`GET /api/v0/devices/r1-study/ota/status` 返回 `capable=true`），后续升级直接走控制台 Web-OTA 无需再连 ADB。
```

### 提示词 B：开发者本地测试与编译签名 APK
```text
请帮我在 `home-mate-gateway-android` 仓库执行本地测试与签名 APK 构建：

1. 确认环境具备 JDK 17+ 与 `$ANDROID_HOME`（已安装 `build-tools` 与 `platforms/android-35` 或 `34`）。
2. 运行 `./tools/test_jvm.sh` 并确认全部 JVM 单元与协议回归测试通过。
3. 运行 `./tools/build_apk.sh`（若用于对外公开发布，务必通过 `HM_ANDROID_KEYSTORE`、`HM_ANDROID_KEY_ALIAS`、`HM_ANDROID_KEYSTORE_PASS`、`HM_ANDROID_KEY_PASS` 传入正式签名证书，严禁使用调试口令证书发公版）。
4. 确认产出的 `slim`、`full-arm64`、`universal` 三个 APK 全部通过 `apksigner verify` 并汇报文件路径与大小。
```

---

## 本地构建与测试

> 环境要求：JDK 17+ 与 Android SDK（`ANDROID_HOME` 含 `build-tools/35.0.0` 与 `platforms/android-35`）。

```bash
# 1. 运行全部本地 JVM 单元与北向协议回归测试
./tools/test_jvm.sh

# 2. 编译并签名全部 3 个版本 APK（输出 slim / full-arm64 / universal 与 hm.apk）
./tools/build_apk.sh

# 对外公开发布正式签名示例：
# HM_ANDROID_KEYSTORE=/path/to/release.keystore \
# HM_ANDROID_KEY_ALIAS=homemate-release \
# HM_ANDROID_KEYSTORE_PASS=... HM_ANDROID_KEY_PASS=... \
# ./tools/build_apk.sh --release
```

---

## 许可协议

与 [`yes999zc/home-mate`](https://github.com/yes999zc/home-mate) 保持统一双许可模型：
- **开源使用**：**GNU Affero General Public License v3.0 (`AGPL-3.0-only`)**（[`LICENSE`](LICENSE)）。
- **北向 v2 协议例外**：**Apache License 2.0**（[`LICENSE-PROTOCOL-APACHE-2.0`](LICENSE-PROTOCOL-APACHE-2.0)，详见 [`LICENSING.md`](LICENSING.md)）。
- **商业授权 / OEM 预装**：请联系 `zhangcong1985@gmail.com` / `yes999zc@163.com`（官网：[https://harness.fan](https://harness.fan)）。
- 第三方开源组件与模型致谢见 [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md)。
