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

## Step 0: Before You Start (Prerequisites & Common Questions)

Check these 4 items first to avoid 95% of setup snags:

1. **Stock Firmware & Wi-Fi ADB (No Screen Needed!)**:
   - **Stock `3448` firmware (Android 5.1.1) exposes Wi-Fi ADB `:5555` by default** once connected to Wi-Fi — no root, no disassembly, no screen required.
   - **Connecting R1 to Wi-Fi (Phicomm cloud is offline)**: Power on the R1 and hold the top button ~5 seconds until it blinks orange (pairing mode), then use a WeChat Bluetooth R1 Wi-Fi MiniProgram to join your **2.4 GHz Wi-Fi** (R1 does not support 5 GHz; keep PC and R1 on the same router with AP isolation off).
   - **Second-hand modified ROMs**: As long as the unit runs Android 5.1 with ADB `:5555` reachable on LAN, the wizard can usually install cleanly (it runs read-only checks before changing anything).
2. **Install 2 Free Tools on Your PC (Windows / macOS)**:
   - **Python 3**: Download from [python.org/downloads](https://www.python.org/downloads/) (**on Windows, check `Add Python to PATH` at the bottom of the installer!**).
   - **ADB (`platform-tools`)**:
     - Windows (PowerShell): `winget install Google.PlatformTools` (open a fresh terminal afterward)
     - macOS (Terminal): `brew install android-platform-tools`
3. **Windows Defender Firewall Note**: During installation, `provision_r1.py` starts a temporary local HTTP server on your PC so the R1 can download the APKs over LAN. When Windows prompts **"Windows Defender Firewall has blocked some features of Python"**, check **both Private and Public networks** and click **Allow access** — otherwise the R1 download will time out.
4. **3 Cloud API Keys Ready (for Web Console Setup)**: Home Mate is a self-hosted voice brain; after install you will enter **LLM + ASR + TTS** keys at `http://<R1_IP>:8930` (copy-paste examples live in [Core README Section 3.9](https://github.com/yes999zc/home-mate/blob/main/README.md#39-first-time-console-setup-llm-asr-tts-s2s-full-duplex--wake-word)).

## Step 1: Download & Extract the R1 One-Click Installer (No `git clone`, No Compiling)

1. Open **[Android Gateway Latest Release (`v2.6.2`)](https://github.com/yes999zc/home-mate-gateway-android/releases/latest)** and download **`HomeMate-R1-Installer-v2.6.2.zip`** (~58 KB).
2. **Extract the entire ZIP** into a regular folder (e.g. Desktop or Downloads) — **do NOT copy only `.bat` or `provision_r1.py`**, because the script requires `firstinstall/hm-dl.dex` right beside it.
3. Choose either architecture in Step 1 of the same wizard:
   - **`[1]` Zero-NAS Standalone All-in-One (Recommended)**: Auto-downloads signed `HomeMate-Core-v0.6.2-android-armeabi-v7a.apk` (from `yes999zc/home-mate`) and `HomeMate-Gateway-v2.6.2-universal.apk` (this repo), running everything on the R1.
   - **`[2]` Pair to Existing NAS Docker Core (Split Mode)**: Installs only the gateway APK and points it at `<NAS_IP>:8932`.

## Step 2: One-Click Setup & Provisioning (Double-Click Wizard / 1-Second ADB + Pure-HTTP Installer)

### Option 1: Beginner Double-Click Wizard (Recommended — Zero CLI, Auto-Downloads Prebuilt Signed APKs)

- **Windows**: Double-click **`install_r1_windows.bat`** inside the extracted folder (click Allow on any Firewall prompt)
- **macOS**: Right-click **`install_r1_macos.command`** → **Open** (Control-click → Open if Gatekeeper warns on first run)
- **Terminal Interactive Wizard**: Run `python3 provision_r1.py --wizard` inside the extracted folder

> **Auto-discovery (`--discover`) & Cold-ARP fallback**: `--discover` first checks your local ARP cache; if cold/empty, it automatically runs a bounded concurrent TCP `:5555` probe across valid local LAN `/24` subnets (skipping loopback, Docker/VM bridges, Tailscale `100.64.0.0/10`, and Clash TUN `198.18.0.0/15`) and verifies R1 identity via ADB before connecting. You can also pass `--subnet <CIDR>` to restrict the scan, `--no-scan` for ARP-only mode, or enter the R1 IP from your router's client list directly via `--ip`.

The wizard discovers your R1 over LAN, asks whether you want **Standalone All-in-One Mode (No NAS)** or **Existing LAN/NAS Core**, automatically downloads the latest signed GitHub Release APKs with `SHA256SUMS.txt` verification (supporting optional `--mirror-prefix`), and completes 1-second ADB bootstrap + pure-HTTP installation automatically.

### Option 2: One-Command CLI Provisioning

```bash
# A. Standalone All-in-One (Zero NAS — auto-downloads signed Core + Gateway APKs, defaults --core-host 127.0.0.1)
python3 provision_r1.py --ip <R1_LAN_IP> --auto-download --room "Study"

# B. Standalone All-in-One with local APKs (--core-host automatically defaults to 127.0.0.1 when --core-apk is given)
python3 provision_r1.py \
  --ip <R1_LAN_IP> \
  --core-apk HomeMate-Core-v0.6.2-android-armeabi-v7a.apk \
  --gateway-apk HomeMate-Gateway-v2.6.2-universal.apk \
  --room "Study"

# C. Connect to an existing LAN / NAS Docker Core (split mode — gateway APK only)
python3 provision_r1.py \
  --ip <R1_LAN_IP> \
  --core-host <CORE_LAN_IP> \
  --auto-download \
  --room "Living Room" \
  --ambient-light on \
  --audio-reactive on \
  --sound-effect on \
  --eq-preset harman_vocal
```

Add `--token-file /path/to/core.token` (or `--token <TOKEN>`) if Core API auth is enabled. If the speaker already has an older build signed with a different key (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`), pass `--uninstall-on-sig-mismatch` so the installer cleanly uninstalls the conflicting package and reinstalls (your persisted `hm_provision_device_id` survives reinstall).

### How It Works: 1-Second ADB Bootstrap + Pure-HTTP `BootInstaller`

Stock R1 wireless `adbd` is a single-threaded event loop that frequently stalls or drops during large APK pushes or foreground `adb install`. `provision_r1.py` now uses a **1-second ADB + pure-HTTP installer** architecture by default:
1. Connects briefly over ADB (`:5555`) to check Android 5.1 / RK3229 properties, reversibly hide conflicting stock cloud-ASR packages (`pm hide`, keeping `launcher`, `EchoService`, `netctl`, and `systemtool`), set `wifi_sleep_policy=2`, and persist the stable device id (`hm_provision_device_id` — reusing any existing id or deriving `r1-<last 6 hex of wlan0 MAC>`, or using `--device-id`);
2. Pushes only the tiny **~25 KB** `tools/firstinstall/hm-dl.dex` over ADB and launches `BootInstaller` via a race-free parent `trap '' HUP` + double-fork handoff;
3. The moment the R1 posts `phase=hello` over LAN HTTP, the host **immediately runs `adb disconnect`**, freeing single-threaded `adbd` completely;
4. Everything else runs **100% over LAN HTTP**: resumable HTTP Range (206) APK download → SHA-256 verification → `chmod 644` → sequential `pm install -r` (with optional `--uninstall-on-sig-mismatch` recovery) → privileged `Settings.Global` (`WRITE_SECURE_SETTINGS`) nonce provisioning for Core host/token/room/language/VAD/R1 presets → `CoreMainActivity` & gateway launch + `ps` process gate → self-cleanup;
5. Host ADB stays disconnected at exit by default (unless `--keep-adb-connected` is passed) so Web-OTA works immediately. Use `--legacy-adb-install` only if you need to fall back to the legacy ADB push path for debugging.

To flip only the VAD switch on an already-provisioned R1 (`--gateway-vad on|off`, `--gateway-vad-mode triggered|reduced|continuous`; default **on + `triggered`**, `continuous` only after the CPU-budget measurement above), re-run with `--skip-install`:

```bash
python3 tools/provision_r1.py --ip <R1_LAN_IP> --skip-install --core-host <CORE_LAN_IP> \
  --gateway-vad on --gateway-vad-mode reduced
```

## Step 3: Post-Install 3-Step Verification & Everyday Hardware Control

1. Open **`http://<R1_LAN_IP>:8930/`** in any browser on the same Wi-Fi (or `http://<NAS_IP>:8930/` in split mode) and set your household admin password.
2. Open **Services**, fill in your LLM / ASR / TTS keys, and click **Save → Test connection** until all three show green `✓` (examples in [Core README Section 3.9](https://github.com/yes999zc/home-mate/blob/main/README.md#39-first-time-console-setup-llm-asr-tts-s2s-full-duplex--wake-word)).
3. Confirm the R1 shows **Online** (green) on **Status**, then speak the default wake word (`你好小瑞`). Future upgrades happen via **Web-OTA** right in the Web Console — zero ADB required.

Everyday lighting, Bluetooth/DLNA/AirPlay standby, and Harman EQ can be toggled via the physical top button (double-click light / triple-click external media / long-press mute) or CLI (R1 has no touchscreen):

```bash
# Enable Bluetooth / DLNA / AirPlay standby
python3 provision_r1.py --ip <R1_LAN_IP> --r1-control --external-media on

# Adjust ambient lighting and Harman EQ preset
python3 provision_r1.py --ip <R1_LAN_IP> --r1-control \
  --ambient-light on --audio-reactive on --eq-preset deep_bass
```

## Standalone All-in-One Mode (No NAS / Docker Needed)

To run both `hm-core` and the Android gateway directly on the Phicomm R1, extract `HomeMate-R1-Installer-v2.6.2.zip`, run the double-click wizard and choose `[1] Standalone All-in-One`, or run `python3 provision_r1.py --ip <R1_LAN_IP> --auto-download --room "Study"`. The tool automatically downloads signed **`HomeMate-Core-v0.6.2-android-armeabi-v7a.apk`** from `yes999zc/home-mate` and the gateway APK, locks `--core-host` to loopback `127.0.0.1`, and launches Core. Open `http://<R1_LAN_IP>:8930/` and complete Step 3 above.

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

## Troubleshooting Stock R1 `adbd` & Web-OTA

- **Never use foreground `adb install -r` or `nohup` on stock R1**: Stock R1 `adbd` is a single-threaded event loop and tears down child processes when an ADB session drops; `nohup` does not survive session teardown on stock Android 5.1.1, and foreground `adb install -r` frequently hangs >5 min. Always install via `tools/provision_r1.py` (which uses the 1-second ADB + pure-HTTP `BootInstaller`).
- **Recovering from `INSTALL_FAILED_UPDATE_INCOMPATIBLE` (signature mismatch)**: If an older package signed with a different keystore is already installed, pass `--uninstall-on-sig-mismatch` to `provision_r1.py` so `BootInstaller` automatically uninstalls the conflicting package and reinstalls while preserving your persisted device id.
- **Recovering from `adbd` `error: closed` jitter**: If an interrupted ADB command leaves R1 `adbd` intermittently returning `error: closed`, run a short `adb disconnect <R1_LAN_IP>:5555 && adb connect <R1_LAN_IP>:5555` + `adb shell echo alive` probe loop; `adbd` normally self-heals within 30–60 s.
- **Keep host ADB disconnected before triggering Web-OTA**: Because R1 `adbd` is single-threaded and shared between host ADB and the gateway's loopback `127.0.0.1:5555` client, `provision_r1.py` now disconnects ADB right after the HTTP handshake and on exit. If you connected manually via ADB, run `adb disconnect <R1_LAN_IP>:5555` before starting a Web Console OTA upgrade.

## Restoring Stock Software

All stock package changes are 100% reversible (on standalone units, uninstall both `homes.mymate.gateway` and `homes.mymate.core`):

```bash
python3 provision_r1.py --ip <R1_LAN_IP> --restore-stock
adb -s <R1_LAN_IP>:5555 shell "CLASSPATH=/system/framework/pm.jar app_process /system/bin com.android.commands.pm.Pm uninstall homes.mymate.gateway"
adb -s <R1_LAN_IP>:5555 shell "CLASSPATH=/system/framework/pm.jar app_process /system/bin com.android.commands.pm.Pm uninstall homes.mymate.core"
adb disconnect <R1_LAN_IP>:5555
```
