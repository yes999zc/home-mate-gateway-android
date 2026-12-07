# 斐讯 R1（Phicomm R1）零拆机接入指南

本指南面向**原厂未破解 3448 固件（Android 5.1.1 / API 22）斐讯 R1 智能音箱**，通过 Home Mate Android Gateway 内置的独立 `device/r1/` 自适应硬件模块接入 Home Mate 生态。无需拆机、无需 Root、无需 `scrcpy`。

## 支持能力一览

- **低延迟离线唤醒与本地退下**（单线程 Sherpa-ONNX 适配 RK3229，待机 CPU 仅 ~22%，局域网低延迟播放缓冲与即时打断，屏蔽跨房间微弱底噪误唤醒）
- **按类分派的关键词处理（v0.33 契约）**：Core 会下发「词→意图」映射表，直达指令词（暂停播放/继续播放/下一首/停止播放）不再把网关置为 `listening`、也不再暂停外部播放——只有真正的唤醒词才会。退下类词在切断本机音频前先做回声自查：与网关自身 TTS 播放重叠的「退下」会带上真实 `self_heard` 判定与播放重叠区间上报 Core 裁决，而不再盲目本地执行。
- **网关侧 Silero VAD（`gateway_vad`）**：网关通过 Sherpa-ONNX JNI 运行固定校验的 Silero VAD 模型，为每个 80 ms 上行块标记块对齐的 `vad_speech` 判定，让瘦身为 `--no-default-features` 的 Android Core 获得神经网络端点检测而非纯能量判决。默认 `triggered` 模式（仅在语音回合真正打开时推理——待机 CPU 零增加）；`reduced` / `continuous` 位于 `gateway_vad_mode` 开关之后。**CPU 预算规则**：网关待机约 22% CPU，整机待机 CPU 必须保持在 ~40% 以上，因此只有在设备实测（内置 `LocalVadEngine.benchmark` 挂钩输出每块毫秒数）确认预算内时才可切换 `gateway_vad_mode=continuous`。自 `v2.6.0` 起，该开关可在配机端直接翻转：`provision_r1.py --gateway-vad on|off --gateway-vad-mode triggered|reduced|continuous`（出厂默认仍为 on + `triggered`；应用状态会从网关配机日志回读核验）。唤醒后冲刷的空闲期预滚帧会在冲刷时即时补算 VAD 判定（`P1-2` 回填），因此每次唤醒后的第一段 ASR 都保留神经 `vad_speech` 判定，不再退化为能量 VAD。
- **Core 音频 EQ 在设备端落地**：网关声明 `config_block_audio_eq` 并应用 Core 下发的输出音色：`off` 映射为真正的 FLAT 原声直通（释放软件 Equalizer/BassBoost）；其余 Core 音色（`echomuse`/`official`/`rui`/`custom`）如实上报为 `device_preset` 渲染且 `bands_rendered:false`——回执明说哪些不可还原，绝不谎报等价。
- **稳定的配机设备 ID**：`provision_r1.py --device-id r1-study` 将语义化 ID 持久化到 Android 系统设置存储（重装不丢），网关每次连接复用同一 ID（重装后不再产生孤儿设备行）。不传该参数时配机脚本会自动解析 ID：优先复用已持久化的 ID，否则按 wlan0 MAC 派生并持久化 `r1-<MAC 后 6 位十六进制小写>`（ARP 发现的 MAC 兜底），卸载重装后同一音箱仍保持同一身份；两者都不可用时才保留按次安装派生的原 ID（`android-<型号>-<随机>`）。
- **复用原厂氛围灯与音乐律动灯效**：通过系统 `msgcenter` 总线自动联动语音状态灯环（唤醒/思考/静音/断网）与音乐律动氛围灯效，保留原厂 DSP 音效与 5 段哈曼 EQ 预设
- **蓝牙音箱 + DLNA + AirPlay 三合一无线投送**：完整复用原厂 `EchoService`（A2DP Sink / Platinum DLNA / Shairport AirPlay），并与 Home Mate 语音唤醒自动协同音频焦点
- **顶部触控环与物理顶键协同**：保留原厂顶部触控音量环；物理顶键支持单击打断/唤醒、双击开关氛围灯、三击开关蓝牙/DLNA/AirPlay、长按静音
- **全屋多机唤醒仲裁**：配置非空房间名（`--room`）时，配机脚本与 R1 网关会自动通过 `PUT /api/v0/device-meta/{id}` 将房间同步至 Home Mate Core，自动纳入全屋就近唤醒仲裁。若 Core 已开启鉴权，`PUT /api/v0/device-meta/{id}` 需要携带有效 Bearer Token（可通过 `--token` / `--token-file` 传入，或复用 R1 已保存的 Token；未传 Token 且 Core 开启鉴权时可直接在 Core Web 控制台填写房间名）。

---

## 第零步：开始前必看（前置条件与常见疑问）

动手前先确认以下 4 件事，能避开 95% 的卡点：

1. **R1 固件与 ADB 说明（无屏音箱不用手动开 ADB！）**：
   - **原厂 3448 固件（Android 5.1.1）连上 Wi-Fi 后默认已开放局域网 ADB `:5555` 端口**，无需 Root、无需拆机、无需接屏幕。
   - **怎么给 R1 配网（斐讯官方 App 已停服）**：通电开机后长按顶部按键约 5 秒进入配网模式（橙灯慢闪），在微信搜索「斐讯R1配网」蓝牙配网小程序，将 R1 连入家里的 **2.4 GHz Wi-Fi**（R1 不支持 5 GHz，且必须与电脑在同一路由器下、关闭 AP 隔离）。
   - **闲鱼买的官改 / 魔改版 R1 能不能用？** 只要系统仍基于原厂 Android 5.1 且局域网 `:5555` 端口可连，通常可直接安装；如不确定，直接运行向导探测即可（脚本只做只读检测后再询问确认）。
2. **电脑端提前装好 2 个免费工具（Windows / macOS）**：
   - **Python 3**：前往 [python.org/downloads](https://www.python.org/downloads/) 安装（**Windows 安装向导底部务必勾选 `Add Python to PATH`**）。
   - **ADB（Android Platform Tools）**：
     - Windows（PowerShell）：`winget install Google.PlatformTools`（装完请重开命令窗口）
     - macOS（终端）：`brew install android-platform-tools`
3. **Windows 防火墙必看提醒**：安装过程中向导会在电脑开启临时局域网 HTTP 服务，让 R1 拉取安装包。Windows 弹出 **「Windows Defender 防火墙已阻止 Python 的部分功能」** 时，**务必勾选「专用网络」和「公用网络」并点击「允许访问」**，否则 R1 下载安装包必超时。
4. **提前备好 3 组云端 API Key（装完后在网页填）**：Home Mate 是本地自托管语音大脑，装完后需在 `http://<R1_IP>:8930` 填写 **LLM（大模型）+ ASR（语音识别）+ TTS（语音合成）** 密钥（例如 DeepSeek + 硅基流动 + 火山豆包，详见 [主仓 3.9 节控制台配置表](https://github.com/yes999zc/home-mate/blob/main/README.zh-CN.md#39-首次控制台配置llm--asr--tts--s2s-全双工与唤醒词速查)）。

## 第一步：下载并解压 R1 小白一键安装包（无需 `git clone`、无需编译）

1. 打开 **[Android 网关最新 Release（`v2.6.4`）](https://github.com/yes999zc/home-mate-gateway-android/releases/latest)**，下载 **`HomeMate-R1-Installer-v2.6.4.zip`**（约 58 KB）。
2. **完整解压整个压缩包**到一个普通目录（如桌面或下载目录）——**切勿只单独拖出 `.bat` 或 `provision_r1.py`**，脚本强依赖同目录的 `firstinstall/hm-dl.dex`。
3. 两种部署架构任选（同一向导第 1 步即可切换）：
   - **选 `[1]` 免 NAS 单机一体机（小白推荐）**：自动从 GitHub Releases 拉取预编译签名的 `HomeMate-Core-v0.7.0-android-armeabi-v7a.apk`（Core 主仓）与 `HomeMate-Gateway-v2.6.4-universal.apk`（本仓），全部跑在 R1 本机，无需 NAS/Docker。
   - **选 `[2]` 连接家中 NAS Docker Core（分离模式）**：仅在 R1 安装网关 APK 并直连局域网 NAS `:8932`，适合已有 NAS 集中管理多房间设备的家庭。

## 第二步：一键装机与配对（双击向导 / 1 秒 ADB + 纯 HTTP 安装）

### 方式一：小白双击向导（推荐，零命令、自动下载预编译签名 APK）

- **Windows**：在解压后的文件夹双击 **`install_r1_windows.bat`**（记得放行防火墙弹窗）
- **macOS**：在解压后的文件夹右键 **`install_r1_macos.command`** → 点「打开」（首次如提示未知开发者，按住 Control 点击打开）
- **命令行交互向导**：在解压目录直接运行 `python3 provision_r1.py --wizard`

> **自动发现（`--discover`）与冷 ARP 兜底探测**：`--discover` 会先查本机 ARP 缓存；若新配网设备不在缓存中，会自动并发轻探测本机有效局域网 `/24` 网段的 `:5555` 端口（自动跳过回环、Docker/虚拟机网桥、Tailscale `100.64.0.0/10` 与 Clash TUN `198.18.0.0/15`）并校验 R1 身份后再继续。也支持用 `--subnet <网段/24>` 指定扫描网段、`--no-scan` 关闭主动探测，或直接从路由器后台查 IP 传入 `--ip`。

向导会自动完成局域网发现 R1、询问「免 NAS 单机一体机」还是「连接已有 NAS Core」、从 GitHub Releases 自动下载预编译签名 APK 并校验 `SHA256SUMS.txt`（国内慢时可按提示输入 GitHub 镜像加速前缀 `--mirror-prefix`），然后 1 秒 ADB 点火 + 纯 HTTP 传包安装并拉起服务。

### 方式二：命令行一键装机

```bash
# A. 免 NAS 单机一体化（自动下载预编译签名 Core + Gateway 最新 Release，--core-host 自动默认 127.0.0.1）
python3 provision_r1.py --ip <R1_LAN_IP> --auto-download --room "书房"

# B. 单机一体化（使用本地已下载或自建的 APK，传入 --core-apk 时 --core-host 自动默认 127.0.0.1）
python3 provision_r1.py \
  --ip <R1_LAN_IP> \
  --core-apk HomeMate-Core-v0.7.0-android-armeabi-v7a.apk \
  --gateway-apk HomeMate-Gateway-v2.6.4-universal.apk \
  --room "书房"

# C. 连接局域网已有 NAS / Docker Core（分离模式，仅安装网关 APK）
python3 provision_r1.py \
  --ip <R1_LAN_IP> \
  --core-host <CORE_LAN_IP> \
  --auto-download \
  --room "客厅" \
  --ambient-light on \
  --audio-reactive on \
  --sound-effect on \
  --eq-preset harman_vocal
```

如 Core 开启了鉴权，可追加 `--token-file /path/to/core.token` 或 `--token <TOKEN>`；若设备曾装过不同签名的旧包导致 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，追加 `--uninstall-on-sig-mismatch` 即可自动卸载冲突旧包并重装（系统级 `hm_provision_device_id` 会保留，重装不丢身份）。

### 底层安装机制：1 秒 ADB 引导 + 纯 HTTP `BootInstaller`

原厂 R1 的无线 `adbd` 是单线程事件循环，大包推送与前台 `adb install` 极易卡死或掉线。`provision_r1.py` 默认采用 **1 秒 ADB + 纯 HTTP 安装器**架构：
1. 短暂 `adb connect <R1_LAN_IP>:5555` 完成 3448 / API 22 核验、无损 `pm hide` 冲突云知声包（完整保留 `launcher`、`EchoService`、`netctl`、`systemtool`）、设置 `wifi_sleep_policy=2`、持久化稳定设备 ID（`hm_provision_device_id`，默认复用已有 ID 或按 wlan0 MAC 派生 `r1-<后6位小写>`，也可 `--device-id` 指定）；
2. 仅通过 ADB 推送约 **25 KB** 的 `tools/firstinstall/hm-dl.dex`，以无竞态父壳 `trap '' HUP` + 双重派生方式在 R1 拉起 `BootInstaller`；
3. 一旦 R1 通过局域网 HTTP 向宿主机回报 `phase=hello`，脚本**立即执行 `adb disconnect`** 彻底释放单线程 `adbd`；
4. 后续所有流程 **100% 走纯 HTTP**：支持断点续传（HTTP Range 206）拉取 APK → SHA-256 校验 → `chmod 644` → 顺序执行 `pm install -r`（必要时按 `--uninstall-on-sig-mismatch` 恢复）→ 通过 `WRITE_SECURE_SETTINGS` 一次性 Nonce 注入 Core 地址/房间/语言/VAD/R1 硬件预设 → 拉起 `CoreMainActivity` 与网关进程并做 `ps` 存活核验 → 自清理临时文件；
5. 脚本结束时默认保持 ADB 断开（除非显式传入 `--keep-adb-connected`），不阻塞后续 Web-OTA；如需对比排障，可通过 `--legacy-adb-install` 回退旧 ADB 推送路径。

已配机的 R1 如仅需切换 VAD 开关（`--gateway-vad on|off`、`--gateway-vad-mode triggered|reduced|continuous`，出厂默认 **on + `triggered`**，`continuous` 须先完成上述 CPU 预算实测），对同一 Core 主机重新运行配机并跳过安装即可：

```bash
python3 tools/provision_r1.py --ip <R1_LAN_IP> --skip-install --core-host <CORE_LAN_IP> \
  --gateway-vad on --gateway-vad-mode reduced
```

## 第三步：装完后 3 步点亮验收 & 日常硬件控制

1. 用手机或电脑浏览器打开 **`http://<R1_LAN_IP>:8930/`**（若连的是 NAS Core 则打开 `http://<NAS_IP>:8930/`），按首次向导设置家庭管理员密码。
2. 进入左侧 **「服务 / Services」** 页面填入 LLM / ASR / TTS 密钥并依次点「保存 → 测试连接」确认全绿（字段照抄示例见 [主仓 3.9 节速查表](https://github.com/yes999zc/home-mate/blob/main/README.zh-CN.md#39-首次控制台配置llm--asr--tts--s2s-全双工与唤醒词速查)）。
3. 切到 **「状态 / Status」** 页面确认 R1 网关显示绿色在线，对着 R1 喊一声默认唤醒词 **`你好小瑞，今天几号？`**，听到语音回复即验收成功！后续版本升级直接在 Web 控制台点 **Web-OTA** 即可，无需再连电脑。

日常硬件灯效、蓝牙音箱与哈曼 EQ 可通过物理顶键（双击氛围灯 / 三击蓝牙・DLNA・AirPlay / 长按静音）或命令行随时切换（R1 无屏幕，无需触屏操作）：

```bash
# 打开蓝牙 / DLNA / AirPlay 无线音箱待机
python3 provision_r1.py --ip <R1_LAN_IP> --r1-control --external-media on

# 切换氛围灯 / 音乐律动灯效 / 哈曼 EQ 预设
python3 provision_r1.py --ip <R1_LAN_IP> --r1-control \
  --ambient-light on --audio-reactive on --eq-preset deep_bass
```

## 单机一体化模式（无需 NAS / Docker）

如希望 R1 单机独立运行 `hm-core + Gateway`，解压 `HomeMate-R1-Installer-v2.6.4.zip` 后运行双击向导选 `[1] 免 NAS 单机一体机`，或执行 `python3 provision_r1.py --ip <R1_LAN_IP> --auto-download --room "书房"`。脚本会自动从 `yes999zc/home-mate` 拉取预编译签名的 **`HomeMate-Core-v0.7.0-android-armeabi-v7a.apk`** 与本仓网关 APK，默认将 `--core-host` 锁定为回环 `127.0.0.1` 并拉起 Core。完成后打开 `http://<R1_LAN_IP>:8930/` 按上方「第三步」完成配置即可零外部服务器独立运行。

## 硬件 AEC 实测（开发者工具）

R1 的 `VOICE_COMMUNICATION` 采集在播放音频时是否真的被 AK7755EN 硬件 AEC 清理过？由机主手动运行的一次性探测即可回答（硬上限 30 秒，只写入网关自身的外部文件目录）：

```bash
# 1. 在 R1 上启动采集三通（本身不播放任何声音；采集期间请勿说话，
#    播放你想测量的激励，例如原厂音乐或一条 TTS 应答）。
python3 tools/provision_r1.py --ip <R1_LAN_IP> --r1-control --aec-probe on

# 2. 采集自动结束后（或用 --aec-probe off 手动停止），拉取证据文件：
adb -s <R1_LAN_IP>:5555 pull \
  /sdcard/Android/data/homes.mymate.gateway/files/aec-probe/ ./aec-probe/

# 3. 离线分析（自检：已知 20 dB 衰减的合成回声必须报出 20 +/- 1 dB——
#    信任实测数字前先跑一次）：
python3 tools/aec_erle.py --self-test
python3 tools/aec_erle.py --dir ./aec-probe
```

工具会输出参考有效 80 ms 帧上的硬件 ERLE 中位数/p10/p90、对齐时延、每次发声起始后的收敛时间，以及一条建议判定规则：中位数 >= 15 dB 保留硬件通路；中位数 < 6 dB 视为裸采集（默认启用软件滤波并设 `aec_tail_ms = 64`）；介于两者之间为不确定。若 `mic_raw.wav` 为空，说明 HAL 拒绝并发采集——请改用设计笔记中的 ADB 台架法（硬件 AEC 开/关对比）。

## 原厂 R1 `adbd` 与 Web-OTA 排障

- **请勿在原厂 R1 上使用前台 `adb install -r` 或 `nohup`**：原厂 R1 的 `adbd` 是单线程事件循环，且会话断开时会连带杀死子进程；原厂 Android 5.1.1 上 `nohup` 无效，前台 `adb install -r` 极易卡死超过 5 分钟。安装请统一使用 `tools/provision_r1.py`（内置 1 秒 ADB + 纯 HTTP `BootInstaller`）。
- **遇到 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`（签名不一致）**：若音箱上已有旧调试签名或其他签名构建的安装包，在 `provision_r1.py` 中追加 `--uninstall-on-sig-mismatch` 即可由 `BootInstaller` 自动卸载旧包并重新安装（稳定设备 ID 保存在系统设置中不会丢失）。
- **`adbd` 出现 `error: closed` 间歇抖动的自愈方法**：若异常中断的 ADB 会话导致 R1 间歇报 `error: closed`，循环执行 `adb disconnect <R1_LAN_IP>:5555 && adb connect <R1_LAN_IP>:5555` 并用短命令 `adb shell echo alive` 探测，通常 30–60 秒内自愈。
- **触发 Web-OTA 升级前确保宿主机 ADB 已断开**：由于 `adbd` 单线程且与网关回环 `127.0.0.1:5555` 共享，`provision_r1.py` 现已在 HTTP 握手后及退出时自动执行 `adb disconnect`。如你手动连过 ADB，从网页控制台点击 OTA 升级前请先执行 `adb disconnect <R1_LAN_IP>:5555`。

## 还原原厂状态

如需完全恢复原厂软件环境（可逆无损；单机版请同时卸载 `homes.mymate.core` 与 `homes.mymate.gateway`）：

```bash
python3 provision_r1.py --ip <R1_LAN_IP> --restore-stock
adb -s <R1_LAN_IP>:5555 shell "CLASSPATH=/system/framework/pm.jar app_process /system/bin com.android.commands.pm.Pm uninstall homes.mymate.gateway"
adb -s <R1_LAN_IP>:5555 shell "CLASSPATH=/system/framework/pm.jar app_process /system/bin com.android.commands.pm.Pm uninstall homes.mymate.core"
adb disconnect <R1_LAN_IP>:5555
```
