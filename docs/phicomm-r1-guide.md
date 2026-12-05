# Phicomm R1 Zero-Disassembly Setup Guide

This guide covers connecting a **stock unrooted Phicomm R1 (firmware V30.1.1.3448, Android 5.1.1 / API 22)** to Home Mate using the isolated `device/r1/` adaptive hardware module inside `home-mate-gateway-android`. No disassembly, no root, and no `scrcpy` required.

## Highlights

- **Low-Latency Offline KWS & Local Retreat**: Single-thread Sherpa-ONNX tuned for RK3229 (~22% idle CPU), low-latency LAN playback buffering for snappy local stop/barge-in, and tightened pre-AGC quiet-floor gating against faint cross-room false wakes.
- **Per-Class Keyword Handling (v0.33)**: Core deploys a word-to-intent map, so direct command words (pause / continue / next / stop) no longer put the gateway into `listening` or pause external playback — only a real wake word does. Retreat words (stop playing / go away / ...) are echo-checked before they cut the device's own audio: a retreat that overlaps the gateway's own TTS is forwarded to Core with the measured `self_heard` verdict and playback overlap instead of being executed blindly.
- **Gateway Silero VAD (`gateway_vad`)**: The gateway runs the pinned Silero VAD model through the Sherpa-ONNX JNI library and tags every 80 ms uplink block with its own block-aligned `vad_speech` decision, so the slim Android Core gets neural endpointing instead of energy-only. Default mode is `triggered` (inference only while a voice turn is actually open — idle CPU unchanged); `reduced` and `continuous` exist behind the `gateway_vad_mode` switch. **CPU budget rule**: the gateway idles at ~22% CPU; whole-device idle CPU must stay above ~40%, so flip `gateway_vad_mode=continuous` only after a device measurement (the built-in `LocalVadEngine.benchmark` hook reports measured ms/block) keeps the projected total inside the budget. From `v2.6.0` the switch is externally flippable from the provisioning host via `provision_r1.py --gateway-vad on|off --gateway-vad-mode triggered|reduced|continuous` (shipped default stays on + `triggered`; the applied state is read back from the gateway's provision log and verified). Idle-cached preroll frames flushed after a wake word are scored at flush time (`P1-2` backfill), so the first ASR segment after every wake keeps neural `vad_speech` verdicts instead of falling back to energy VAD.
- **Core Audio EQ Applied on the Device**: The gateway advertises `config_block_audio_eq` and applies Core's output tone: `off` maps to true FLAT passthrough (software Equalizer/BassBoost released); other Core voicings (`echomuse`/`official`/`rui`/`custom`) are honestly reported as `device_preset` rendering with `bands_rendered:false` — the receipt says what is NOT representable instead of claiming an equivalence.
- **Stable Provisioned Device Id**: `provision_r1.py --device-id r1-study` persists a semantic id in the Android system settings store, which survives reinstall; the gateway reuses it on every connect (no more orphan rows after reinstalls). Without the flag, provisioning auto-resolves the id: it reuses an already-persisted id, or derives and persists `r1-<last 6 hex of wlan0 MAC, lowercase>` (ARP-discovered MAC fallback), so a wipe-and-reinstall cycle keeps the same speaker identity; only when neither is available is the per-install derived `android-<model>-<rand>` id kept.
- **Stock Ambient & Audio-Reactive Lighting + DSP**: Reuses stock R1 lighting effects through the system `msgcenter` bus (wake/thinking/mute/offline rings + music-reactive ambient lighting), stock DSP sound effect, and 5-band Harman EQ presets.
- **Bluetooth + DLNA + AirPlay Casting**: Reuses stock `EchoService` (Bluetooth 4.2 A2DP Sink, Platinum DLNA Media Renderer, and Shairport AirPlay) with automatic audio-focus coordination whenever Home Mate wakes or stops playback.
- **Physical Top Button & Touch Volume Ring**: Keeps the stock touch volume ring intact; top button maps single-click (stop/wake), double-click (toggle ambient light), triple-click (toggle Bluetooth/DLNA/AirPlay), and long-press (toggle mic mute).
- **Household Wake Arbitration Ready**: Supplying a non-empty `--room` propagates the room to Core via `PUT /api/v0/device-meta/{id}` (both from `provision_r1.py` and from the gateway upon connect using its saved Bearer token), enrolling the speaker in Home Mate Core household wake arbitration. On paired Cores, `PUT /api/v0/device-meta/{id}` requires a valid Bearer token (`--token` / `--token-file` or a previously saved host token on the R1).

---

## Step 1: Wi-Fi Setup via WeChat MiniProgram

1. Power on the Phicomm R1 and hold the top button for ~5 seconds to enter Wi-Fi setup mode.
2. Connect the speaker to your **2.4 GHz LAN Wi-Fi** using the Phicomm Wi-Fi MiniProgram.

## Step 2: One-Command Automated Provisioning (No `scrcpy`)

Run the provisioning script from your computer (supports `--discover` via LAN ARP OUI scan or explicit `--ip`):

```bash
python3 tools/provision_r1.py \
  --ip <R1_LAN_IP> \
  --core-host <CORE_LAN_IP> \
  --room "Living Room" \
  --ambient-light on \
  --audio-reactive on \
  --sound-effect on \
  --eq-preset harman_vocal
```

Add `--token-file /path/to/core.token` (or `--token <TOKEN>`) if Core API auth is enabled. The tool automatically:
1. Connects over ADB (`:5555`) and checks Android 5.1 / RK3229 device properties;
2. Reversibly hides only conflicting stock cloud-ASR packages (`pm hide`) while keeping `launcher`, `EchoService`, `netctl`, and `systemtool`;
3. Sets `wifi_sleep_policy=2` and allows APK installation;
4. Resolves the stable device id and persists it via `adb shell settings put global hm_provision_device_id <id>` — the system settings store survives reinstalls, so the gateway keeps the same stable id on every Hello after an upgrade or a wipe-and-reinstall. With `--device-id <semantic-id>` (lowercase letters, digits, `-`, `_`; max 64 chars) that id is used verbatim; WITHOUT the flag the tool reuses an already-persisted id, or derives and persists `r1-<last 6 hex of wlan0 MAC, lowercase>` (ARP-discovered MAC fallback), and passes it to the gateway — the same speaker keeps one identity across reinstalls with no flag needed;
5. With `--gateway-vad on|off` and/or `--gateway-vad-mode triggered|reduced|continuous`: flips the gateway Silero VAD switch and mode at provision time (the shipped default stays **on + `triggered`**; `continuous` only after the CPU-budget measurement above). The gateway applies the switch live and logs the applied state; the tool reads it back and fails on any mismatch (an APK older than `v2.6.0` reports nothing and is warned about instead);
6. Pushes and installs `HomeMate-Gateway-*-universal.apk`;
7. Injects Core host/ports/token/room/language/R1 defaults via a one-time `Settings.Global` (`WRITE_SECURE_SETTINGS`) nonce handshake (omitting `--token` on re-provisioning preserves any previously saved Bearer token on the R1);
8. Verifies the gateway process, live Core `/api/v0/status` readiness (skipped cleanly if `--token` is omitted against an auth-gated Core), and syncs `--room` to Core `PUT /api/v0/device-meta/{id}` (preserving any custom speaker name).

To flip only the VAD switch on an already-provisioned R1, re-run provisioning against the SAME Core host with just the VAD flags:

```bash
python3 tools/provision_r1.py --ip <R1_LAN_IP> --core-host <CORE_LAN_IP> \
  --gateway-vad on --gateway-vad-mode reduced
```

## Step 3: Everyday Hardware Control

Use the in-app **Settings → Phicomm R1 Hardware** panel, the physical top button, or CLI flags:

```bash
# Enable Bluetooth / DLNA / AirPlay standby
python3 tools/provision_r1.py --ip <R1_LAN_IP> --r1-control --external-media on

# Adjust ambient lighting and Harman EQ preset
python3 tools/provision_r1.py --ip <R1_LAN_IP> --r1-control \
  --ambient-light on --audio-reactive on --eq-preset deep_bass
```

## Standalone All-in-One Mode (No NAS / Docker Needed)

To run both `hm-core` and the Android gateway directly on the Phicomm R1, install the companion **`HomeMate-Core-Android`** APK built from the Home Mate Core repository and provision with `--core-host 127.0.0.1`.

## Hardware AEC Measurement (Dev Tool)

Is the R1's `VOICE_COMMUNICATION` path really cleaned by the AK7755EN hardware AEC while audio plays? One bounded, owner-run probe answers it (30 s cap, writes only to the gateway's own external files dir):

```bash
# 1. Start the tee on the R1 (plays nothing by itself; speak nothing during the capture;
#    play the stimulus you want to measure, e.g. stock music or a TTS answer).
python3 tools/provision_r1.py --ip <R1_LAN_IP> --r1-control --aec-probe on

# 2. After it stops automatically (or force it with --aec-probe off), pull the evidence:
adb -s <R1_LAN_IP>:5555 pull \
  /sdcard/Android/data/homes.mymate.gateway/files/aec-probe/ ./aec-probe/

# 3. Offline analysis (self-test: a synthetic echo with known 20 dB cancellation
#    must report 20 +/- 1 dB — run once before trusting the numbers):
python3 tools/aec_erle.py --self-test
python3 tools/aec_erle.py --dir ./aec-probe
```

The tool reports median/p10/p90 hardware ERLE over reference-active 80 ms frames, the alignment lag, time-to-converge after each onset, and a proposed decision rule: median >= 15 dB keeps the hardware path as-is; median < 6 dB treats it as plain capture (enable the software filter default, `aec_tail_ms = 64`); in between is inconclusive. If `mic_raw.wav` is empty, the HAL refused concurrent capture — fall back to the ADB bench procedure (hardware AEC on vs off) described in the design notes.

## Restoring Stock Software

All stock package changes are 100% reversible:

```bash
python3 tools/provision_r1.py --ip <R1_LAN_IP> --restore-stock
adb -s <R1_LAN_IP>:5555 shell "CLASSPATH=/system/framework/pm.jar app_process /system/bin com.android.commands.pm.Pm uninstall homes.mymate.gateway"
```
