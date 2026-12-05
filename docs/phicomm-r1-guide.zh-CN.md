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

## 第一步：微信小程序配网

1. 通电开机后，长按斐讯 R1 顶部按键约 5 秒进入配网模式。
2. 使用微信配网小程序将 R1 连入家中 **2.4 GHz Wi-Fi**（需与电脑或 Home Mate Core 处于同一局域网）。

## 第二步：一键装机与配对（双击向导 / 1 秒 ADB + 纯 HTTP 安装）

### 方式一：新手双击向导（推荐，零命令、自动下载最新 APK）

- **macOS**：双击 `tools/install_r1_macos.command`
- **Windows**：双击 `tools/install_r1_windows.bat`
- **命令行交互向导**：直接无参运行 `python3 tools/provision_r1.py`（或显式加 `--wizard`）

向导会自动完成局域网扫描发现 R1、询问「单机一体化（免 NAS）」还是「连接局域网已有 Core」、从 GitHub Releases 自动下载并校验 `SHA256SUMS.txt`（可选填 GitHub 镜像加速前缀 `--mirror-prefix`），然后一键安装并启动。

### 方式二：命令行一键装机

```bash
# A. 单机一体化（无需 NAS/Docker，自动下载 Core + Gateway 最新 Release，--core-host 自动默认 127.0.0.1）
python3 tools/provision_r1.py --discover --auto-download --room "书房"

# B. 单机一体化（使用本地已构建 APK，传入 --core-apk 时 --core-host 自动默认 127.0.0.1）
python3 tools/provision_r1.py \
  --ip <R1_LAN_IP> \
  --core-apk ../home-mate/build/android-core/apk/HomeMate-Core-*-android-armeabi-v7a.apk \
  --gateway-apk build/outputs/apk/HomeMate-Gateway-*-universal.apk \
  --room "书房"

# C. 连接局域网已有 NAS / Docker Core
python3 tools/provision_r1.py \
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

## 第三步：日常 R1 硬件控制

除可在 App「设置 → 斐讯 R1 专属硬件控制」面板调节外，也支持物理顶键或 ADB 命令随时切换：

```bash
# 打开蓝牙 / DLNA / AirPlay 无线音箱待机
python3 tools/provision_r1.py --ip <R1_LAN_IP> --r1-control --external-media on

# 切换氛围灯 / 音乐律动灯效 / 哈曼 EQ 预设
python3 tools/provision_r1.py --ip <R1_LAN_IP> --r1-control \
  --ambient-light on --audio-reactive on --eq-preset deep_bass
```

## 单机一体化模式（无需 NAS / Docker）

如希望 R1 单机独立运行 `HM Core + Gateway`，直接运行双击向导并选择「单机一体化」，或执行 `python3 tools/provision_r1.py --discover --auto-download --room "书房"`。脚本会自动拉取并安装 Home Mate Core 主仓库发布的 **`HomeMate-Core-Android` 独立伴侣包** 与网关 APK，自动将 `--core-host` 设为 `127.0.0.1` 并拉起 Core。完成后在浏览器打开 `http://<R1_LAN_IP>:8930/` 配置 ASR / LLM / TTS 即可零外部服务器独立运行。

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

如需完全恢复原厂软件环境（可逆无损）：

```bash
python3 tools/provision_r1.py --ip <R1_LAN_IP> --restore-stock
adb -s <R1_LAN_IP>:5555 shell "CLASSPATH=/system/framework/pm.jar app_process /system/bin com.android.commands.pm.Pm uninstall homes.mymate.gateway"
```
