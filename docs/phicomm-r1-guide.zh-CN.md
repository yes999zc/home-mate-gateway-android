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

## 第二步：一键自动化装机与配对（零 `scrcpy`）

在电脑上运行一键配机脚本（支持自动局域网发现 Phicomm MAC 或手动指定 `--ip`）：

```bash
python3 tools/provision_r1.py \
  --ip <R1_LAN_IP> \
  --core-host <CORE_LAN_IP> \
  --room "客厅" \
  --ambient-light on \
  --audio-reactive on \
  --sound-effect on \
  --eq-preset harman_vocal
```

如 Core 开启了鉴权，可追加 `--token-file /path/to/core.token` 或 `--token <TOKEN>`。脚本会自动完成：
1. `adb connect <R1_LAN_IP>:5555` 连接与 3448 / API 22 环境核验；
2. 仅无损隐藏冲突的云知声云端包（`pm hide`），**完整保留** `launcher`、`EchoService`、`netctl`、`systemtool`；
3. 设置 Wi-Fi 永不休眠（`wifi_sleep_policy=2`）；
4. 解析稳定设备 ID 并通过 `adb shell settings put global hm_provision_device_id <id>` 持久化到系统设置存储——重装不丢，网关升级或卸载重装后的每次 Hello 都复用同一稳定 ID。传入 `--device-id <语义化ID>`（仅小写字母/数字/`-`/`_`，最长 64 字符）时原样使用；不传该参数时脚本自动复用已持久化的 ID，或按 wlan0 MAC 派生并持久化 `r1-<MAC 后 6 位十六进制小写>`（ARP 发现的 MAC 兜底）并下发给网关——无需手动传参，同一音箱在重装后仍保持同一身份；
5. 传入 `--gateway-vad on|off` 和/或 `--gateway-vad-mode triggered|reduced|continuous` 时：在配机时直接翻转网关 Silero VAD 开关与模式（出厂默认保持 **on + `triggered`**；`continuous` 须先完成上述 CPU 预算实测）。网关会即时应用开关并记录应用状态；配机脚本回读该状态，任何不一致直接报错（早于 `v2.6.0` 的 APK 不会上报该状态，此时降级为提示）；
6. 推送并安装 `HomeMate-Gateway-*-universal.apk`；
7. 通过受系统 `WRITE_SECURE_SETTINGS` 权限保护的一次性随机 Nonce 注入 Core 地址、房间名、语言与 R1 硬件预设（二次重配不传 `--token` 时自动保留 R1 已保存的鉴权 Token）；
8. 自动校验 R1 在线状态（未传 `--token` 且 Core 开启鉴权时优雅跳过远程状态轮询），并通过 `PUT /api/v0/device-meta/{id}` 同步房间名（保留原有自定义设备名称）。

已配机的 R1 如仅需切换 VAD 开关，对同一 Core 主机重新运行配机并只带 VAD 参数即可：

```bash
python3 tools/provision_r1.py --ip <R1_LAN_IP> --core-host <CORE_LAN_IP> \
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

如希望 R1 单机独立运行 `HM Core + Gateway`，只需额外安装 Home Mate Core 主仓库构建的 **`HomeMate-Core-Android` 独立伴侣包**，并将 `--core-host` 设为 `127.0.0.1` 即可实现零外部服务器独立运行。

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

## 还原原厂状态

如需完全恢复原厂软件环境（可逆无损）：

```bash
python3 tools/provision_r1.py --ip <R1_LAN_IP> --restore-stock
adb -s <R1_LAN_IP>:5555 shell "CLASSPATH=/system/framework/pm.jar app_process /system/bin com.android.commands.pm.Pm uninstall homes.mymate.gateway"
```
