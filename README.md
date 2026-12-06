<div align="center">
  <h1>Home Mate Android Universal Client &amp; Voice Gateway</h1>
  <p>
    <strong>One Adaptive APK Turning Android Smart Displays, 86 Wall Panels, Tablets, Phones &amp; Repurposed Spare Phones into Home Mate Voice Terminals</strong>
  </p>
  <p>
    <a href="README.md"><strong>English</strong></a> ·
    <a href="README.zh-CN.md">简体中文</a> ·
    <a href="https://harness.fan">Official Website (harness.fan)</a>
  </p>
  <p>
    <img src="https://img.shields.io/badge/Release-v2.6.1_(R1_Voice_Front_End_%2B_Gateway_VAD)-E5A952?style=flat-square" alt="Release v2.6.1" />
    <img src="https://img.shields.io/badge/Android-5.0_(API_21)_~_16-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 5-16" />
    <img src="https://img.shields.io/badge/Protocol-Northbound_v2-2563EB?style=flat-square" alt="Northbound v2" />
    <img src="https://img.shields.io/badge/KWS-Offline_Sherpa--ONNX_JNI-1f6b45?style=flat-square" alt="Offline KWS" />
    <img src="https://img.shields.io/badge/License-AGPL--3.0--only_%2B_Commercial-0F766E?style=flat-square" alt="License" />
  </p>
</div>

---

## Meet Xiao Rui (小瑞) — 48×48 Pixel Desktop Pet (`v2.5.0`)

<p align="center">
  <img src="docs/assets/xiaorui-showcase.png" alt="Xiao Rui (小瑞) 48x48 Pixel Desktop Pet — 8 States (Idle, Listening, Thinking, Speaking, Music, Sleep, Drag, Peek)" width="88%" />
</p>

Starting in **`v2.5.0`**, Home Mate Android introduces **Xiao Rui (小瑞)** — a crisp 48×48 pixel-art companion built on **Pet Pack Spec v1** (`full-arm64` & `universal` APKs):
- **3 Seamless Surfaces**: Switch between the 3D nebula orb and Pixel Xiao Rui on the **Voice Stage**, enjoy cozy OLED bedside **StandBy Sleep**, or enable the system **Floating Desktop Pet Overlay** that peeks gently from the screen edge.
- **8 Expressive States + Single-Focal-Point Glow**: `IDLE`, `LISTENING`, `THINKING`, `SPEAKING` (real-time warm amber voice-reactive chest core), `MUSIC` (headphones + bass beat), `SLEEP`, `DRAG`, and `PEEK` (auto-mirrored on left/right screen edges).
- **Intuitive Gestures & Quick Capsule**: Single tap to wake (Half-Duplex or Direct Full-Duplex), double tap to toggle Full-Duplex S2S, long press for quick actions, drag to the bottom `×` target to dismiss, and auto-dock back to edge-peek after 3 s idle.

---

## Ecosystem Position & Prerequisites

This repository is the **Universal Adaptive Android Client & Voice Gateway** in the unified 4-repository **Home Mate** ecosystem:

| Repository | Latest | Role | Relationship |
| :--- | :--- | :--- | :--- |
| **[`yes999zc/home-mate`](https://github.com/yes999zc/home-mate)** | [`v0.6.1`](https://github.com/yes999zc/home-mate/releases/tag/v0.6.1) | Sovereign Core Brain (`hm-core` + Vue 3 Console + Master Brain orchestration) | **Required prerequisite**: run at least one `hm-core` (Full Docker on NAS/server, or on-speaker) |
| **[`yes999zc/home-mate-gateway-linux`](https://github.com/yes999zc/home-mate-gateway-linux)** | [`v0.3.0`](https://github.com/yes999zc/home-mate-gateway-linux/releases/tag/v0.3.0) | Unified Linux hardware gateway (Echo Dot 2 + Xiaomi LX06 256 MB / 128 MB) | Peer hardware speakers managed together in the Android Whole-House tab |
| **[`yes999zc/home-mate-gateway-esp32`](https://github.com/yes999zc/home-mate-gateway-esp32)** | [`v0.1.1`](https://github.com/yes999zc/home-mate-gateway-esp32/releases/tag/v0.1.1) | Clean ESP-IDF 6.1 multi-board ESP32-S3 gateway (CHD 3.5" / CubeBox 1.54" / Headless) | Peer ESP32-S3 desktop terminals with WakeNet9, Full-Duplex S2S & `DisplayImage` |
| **`yes999zc/home-mate-gateway-android`** *(this repo)* | [`v2.6.1`](https://github.com/yes999zc/home-mate-gateway-android/releases/tag/v2.6.1) | Universal adaptive zero-dependency Android APK with **Xiao Rui Pixel Pet**, **Phicomm R1 (`device/r1/`)** & **Gateway Silero VAD** | Connects over private LAN or Tailscale as both a far-field voice endpoint and a multi-room controller |

### Phicomm R1 Smart Speaker Support (`v2.5.1`)
- Built directly into the universal APK via the isolated `device/r1/` adaptive module (zero overhead on standard Android phones/tablets).
- Single-thread RK3229 KWS (~22% idle CPU), 15 s 32-bit reload timeout, tightened pre-AGC quiet-floor gating, and LAN low-latency playback buffer.
- Reuses stock `msgcenter` ambient & audio-reactive music lighting, stock DSP sound effect, 5-band Harman EQ presets, top physical button shortcuts, and stock `EchoService` **Bluetooth A2DP Sink + DLNA + AirPlay** with voice audio-focus coordination.
- Zero-`scrcpy` one-command setup via `tools/provision_r1.py` — see **[Phicomm R1 Guide](docs/phicomm-r1-guide.md)** / **[斐讯 R1 接入指南](docs/phicomm-r1-guide.zh-CN.md)**.

### R1 Voice Front-End & Gateway Silero VAD (`v2.6.1`)
- **Per-Class Keyword Handling (v0.33)**: Core-deployed shortcut words (pause / continue / next / stop) forward as class-tagged keyword facts **without opening a wake window** — no `listening`, no external-player pause, no preroll flush; real wake words keep the classic path (older Cores without the intents map keep optimistic wake, auto-reverted after 2.5 s when no answer arrives).
- **Retreat Self-Hear Guard**: the two-veto retreat rule (near-end dominance + measured-and-locked canceller trust) gates local exits; a vetoed retreat is forwarded with the TRUE `self_heard` verdict plus a `PlaybackOverlap` descriptor (`play_id` + same-capture-clock interval), making Core's `self_heard_retreat_overlap` veto reachable on this link for the first time.
- **Block-Aligned Gateway VAD (`gateway_vad`)**: pinned Silero model (sha256-verified before use) tags every 80 ms uplink block with its OWN `vad_speech` verdict computed before the uplink gate, so flushed preroll never inherits a newer decision. Default `triggered` mode = inference only while a voice turn is open (idle CPU unchanged); `reduced` / `continuous` sit behind `gateway_vad_mode` with a >60 ms watchdog, and from `v2.6.0` are also flippable at provision time via `tools/provision_r1.py --gateway-vad on|off --gateway-vad-mode triggered|reduced|continuous` (applied state read back and verified).
- **Duplex Single-Writer Fix**: one validated mutator for `mode_set` / `config_apply(duplex)` / restore — the stale `duplex_requested:"half"` + stale-block-hash restart race is fixed; invalid values are refused instead of silently accepted.
- **Honest Core `audio_eq` Application**: the gateway advertises `config_block_audio_eq`; `off` maps to true FLAT passthrough (software Equalizer/BassBoost released), Core voicings render as the device's selected preset with a receipt that SAYS SO (`rendering:"device_preset"`, `bands_rendered:false`), and a failed apply reports `failed` + `error_code` — never a fake confirmation.
- **Stable Provisioned Device Id & AEC Measurement Tooling**: `--device-id` persists through reinstalls via the system settings store (read-back verified; no more orphan `android-rk322x-box-*` rows); a dev-only 30 s hardware-AEC capture tee plus offline `tools/aec_erle.py` ERLE analysis (self-test recovers 19.94 dB vs 20 dB expected) answers the hardware-AEC questions with measurements instead of assumptions.
- **Lightweight CI**: GitHub Actions now runs `tools/test_jvm.sh` (15 JVM gates: 11 test suites, provision-tool self-tests, AEC self-test, signing guard) plus a standalone API-22 bytecode audit on every push and pull request.

### Prerequisites on `hm-core`
1. **A running `hm-core` instance**:
   - **Full Voice + Management Mode (NAS / Server Docker)**: Ensure `:8930` (HTTP API), `:8932` (Northbound v2 gateway with `HM_GATEWAY_ALLOW_LAN=1`), and `:8933/udp` (LAN auto-discovery) are reachable on your LAN or Tailscale.
   - **Manage-Only Mode (On-Speaker Core)**: When pointing at an embedded speaker running loopback-only `:8932`, the app automatically runs cleanly in Manage-Only mode (text commands, room playback controls, unified history & embedded Web Console without reconnect spam).
2. **Authentication (Choose One)**:
   - **Household Bearer Token (Recommended)**: Generate a token in the `hm-core` Web Console (`:8930`) and paste it into the Core profile card in the app.
   - **LAN Trusted Exemption (`lan_gateway_exempt`)**: Opt-in setting in `hm-core` Security Settings allowing unauthenticated everyday voice/reading from RFC 1918 LAN & Tailscale (`100.64.0.0/10`) while keeping high-risk admin actions Bearer-gated.

---

## Live Adaptive Screenshots (Phone 4:3 · Smart Display 4:3 · 86 Wall Panel 1:1)

<table>
  <tr>
    <td width="50%">
      <img src="docs/assets/android-en-voice-history-4x3.png" alt="Voice Companion & Unified History Clear (4:3)" />
      <p align="center"><strong>1. Voice Companion &amp; Unified History Clear (4:3)</strong><br>3D nebula orb, bottom live ticker synced with top-right history sheet &amp; one-tap Clear (current + archived)</p>
    </td>
    <td width="50%">
      <img src="docs/assets/android-en-rooms-settings-4x3.png" alt="Whole-House Control & Settings (4:3)" />
      <p align="center"><strong>2. Whole-House Control &amp; Settings (4:3)</strong><br>Multi-room Core switching, Kiosk 86-panel mode, battery exemption management &amp; GitHub Releases updater</p>
    </td>
  </tr>
  <tr>
    <td width="50%">
      <img src="docs/assets/android-en-display-4x3.png" alt="Smart Display / Tablet Layout (Native 4:3)" />
      <p align="center"><strong>3. Smart Display &amp; Tablet Layout (Native 4:3)</strong><br>Automatic left navigation rail for landscape smart displays, bedside stands &amp; tablets</p>
    </td>
    <td width="50%">
      <img src="docs/assets/android-en-panel86-1x1.png" alt="4-Inch 86 Wall Control Panel Layout (Native 1:1)" />
      <p align="center"><strong>4. 4-Inch 86 Wall Control Panel (Native 1:1)</strong><br>Square compact layout + optional Kiosk Home Launcher for wall-mounted smart panels</p>
    </td>
  </tr>
</table>

---

## Which APK Should I Download? (3 Variants Explained)

All three variants share the exact same UI, protocol logic, and signing certificate (you can upgrade across variants in place without losing configuration). They differ only in whether the offline Sherpa-ONNX JNI wake-word engine is bundled:

> **Production Signing Key (`v2.3.18+`)**: Starting with `v2.3.18`, official Releases are signed with our dedicated 4096-bit RSA release certificate (`CN=Home Mate, O=Home Mate, C=US`, SHA-256: `CC:84:23:73:F1:63:D3:69:76:9B:21:59:D7:AD:CC:EC:0C:0E:86:96:B6:9C:E8:B8:77:8F:8D:83:AC:AF:81:B7`). If you are upgrading from `<= v2.3.17`, please **uninstall the older APK once** before installing `v2.3.18+` (all subsequent updates upgrade in place seamlessly).

| Variant | Size | Bundled Native Engine | Best For |
| :--- | :--- | :--- | :--- |
| **[`full-arm64` (`v2.6.1`)](https://github.com/yes999zc/home-mate-gateway-android/releases/download/v2.6.1/HomeMate-Gateway-v2.6.1-full-arm64.apk)** | **~15 MB** | `arm64-v8a` `libsherpa-onnx-jni.so` + offline KWS model + **Xiao Rui Pixel Pet** | **Modern 64-bit Android phones & tablets (Recommended)** — full hands-free offline wake word & Xiao Rui Pet, smallest full package |
| **[`universal` (`hm.apk`)](https://github.com/yes999zc/home-mate-gateway-android/releases/download/v2.6.1/HomeMate-Gateway-v2.6.1-universal.apk)** | **~23 MB** | Both **`arm64-v8a` + `armeabi-v7a`** JNI libraries + offline KWS model + **Xiao Rui Pixel Pet** | **32-bit 86 wall panels, older Android displays/tablets, Phicomm R1, or when unsure of CPU architecture** |
| **[`slim` (`v2.6.1`)](https://github.com/yes999zc/home-mate-gateway-android/releases/download/v2.6.1/HomeMate-Gateway-v2.6.1-slim.apk)** | **~365 KB** | Pure Java/DEX only (no offline KWS library, model, or pet sprite pack) | **Ultra-lightweight remote controller** — whole-house switching, text chat, tap-to-talk & settings on storage-constrained devices |

Checksums: [`SHA256SUMS.txt` (`v2.6.1`)](https://github.com/yes999zc/home-mate-gateway-android/releases/download/v2.6.1/SHA256SUMS.txt).

---

## Adaptive Device Matrix

| Device Form Factor | Android Version | Highlights |
| :--- | :--- | :--- |
| **Phones & Foldables (including spare old phones)** | Android 8 ~ 16 | Bottom 4-tab layout (Voice / Rooms / Console / Settings), 3D nebula orb, hands-free offline KWS + mid-playback barge-in |
| **Android Smart Displays & Tablets** | Android 7 ~ 16 | Landscape left navigation rail, OLED StandBy bedside clock, live conversation ticker & whole-house media control |
| **4-Inch 86 Wall Control Panels (`1:1`)** | Android 6 ~ 11 | Square compact adaptive layout + opt-in **Kiosk Home Launcher** mode |
| **Screenless Android Speakers (e.g. Phicomm R1)** | Android 5.0 (API 21)+ | Foreground keep-alive service, battery optimization management & continuous far-field voice gateway *(install `universal` via `python3 tools/provision_r1.py` — uses HTTP pull + `trap '' HUP` detached `pm install`; do not use foreground `adb install -r` on stock R1)* |

---

## Key Capabilities

- **Zero-Friction Onboarding & Multi-Route Failover**: 1-tap UDP `:8933` LAN discovery + manual IP/Tailscale/Token setup; deduplicates LAN and Tailscale routes via `core_id` with automatic low-latency LAN preference.
- **Offline KWS & Mid-Playback PBFDAF AEC Barge-In**: Bundled Sherpa-ONNX Zipformer int8 JNI engine with mobile-calibrated `0.22 / 3.00` KWS defaults (isolated from Dot2/LX06 speaker globals), 1.6 s pre-onset ring buffer, and software PBFDAF AEC for interrupting speech/music mid-playback.
- **Unified Conversation History & One-Tap Clear**: Top-right history sheet displays both current and archived (`退下`) conversations; tapping **Clear** calls `DELETE /api/v0/devices/{id}/conversation` (`include_archived: true`, with legacy 400/422 fallback) and immediately clears the Home bottom ticker too.
- **On-Demand Full-Duplex S2S Chat & Hardware-AEC Echo Gate (`v2.4.0`)**: Everyday voice defaults to stable half-duplex; toggle **Full Duplex · S2S** (or say **"开启聊天模式" / "开启全双工"**) to enter continuous full-duplex realtime voice chat with per-block hardware-AEC echo gating (`audio_chunk.echo_gated`), AudioTrack drain-tail tolerance, ~18 ms mid-playback barge-in, continuous uplink keepalive across turns, and instant KWS retreat (`退下吧`).
- **Background Keep-Alive Management**: Requests battery optimization exemption when off, and jumps directly to Android System App Info / Battery settings when already enabled so users can revoke or adjust it anytime.
- **GitHub Releases Auto-Updater**: Defaults to `https://api.github.com/repos/yes999zc/home-mate-gateway-android/releases/latest` with semver comparison and ABI-aware APK selection (`full-arm64` / `universal`), while also supporting custom LAN/NAS `version.json` mirrors.
- **Bilingual & Dual Theme**: Full English / Simplified Chinese switching and System / Light / OLED Dark themes.

---

## Copy-Paste AI Coding Agent Prompts

### Prompt A — Help Me Connect My Phone / Old Phone / 86 Panel to Home Mate Core
```text
Help me connect my Android device (phone / spare old phone / 86 wall panel / smart display) using Home Mate Android Universal Gateway (`https://github.com/yes999zc/home-mate-gateway-android`) to my Home Mate Core at 192.168.1.10:

1. Check `http://192.168.1.10:8930/api/v0/auth` and `/api/v0/status` to verify the Core is online, `HM_GATEWAY_ALLOW_LAN=1` is enabled on `:8932`, and UDP `:8933` discovery is reachable.
2. Tell me which APK variant to install from GitHub Releases (`full-arm64` for 64-bit phones/tablets, `universal` for 32-bit 86 wall panels/older devices, or `slim` for control-only).
3. Guide me through either pasting my household Bearer token into the Core profile card or enabling `lan_gateway_exempt` for trusted private LAN devices, and confirm the Android device appears online in `/api/v0/mode` with mobile KWS defaults (`0.22 / 3.00`).
```

### Prompt C (Phicomm R1) — 1-Second ADB Pure-HTTP Provisioning & Web-OTA
```text
Help me deploy Home Mate Android Gateway v2.6.1 (`https://github.com/yes999zc/home-mate-gateway-android`) onto my Phicomm R1 speaker (192.168.1.60, stock unrooted firmware with ADB over Wi-Fi enabled):

1. Download or build the `universal` APK (includes 32-bit `armeabi-v7a` + offline KWS model) and verify `SHA256SUMS.txt`. NEVER run foreground `adb install -r` or large `adb push` against stock R1 single-threaded `adbd`.
2. Provision with the shipped 1-sec ADB + pure-HTTP BootInstaller: `python3 tools/provision_r1.py --ip 192.168.1.60 --device-id r1-study --core-host <NAS_IP_or_127.0.0.1> --room "Study" --apk <universal_apk>` (or guide me to double-click `tools/install_r1_macos.command` / `tools/install_r1_windows.bat`; pass `--core-apk` too for standalone mode).
3. Verify `adb devices` has no lingering session after completion, confirm `r1-study` is online in `/api/v0/status` with `gateway_vad` and Web-OTA ready (`GET /api/v0/devices/r1-study/ota/status` reports `capable=true`), and note that future upgrades run over Web-OTA with zero ADB.
```

### Prompt B — Build & Verify Signed APKs Locally
```text
Help me test and build the Home Mate Android Universal Gateway APKs locally in `home-mate-gateway-android`:

1. Verify JDK 17+ and `$ANDROID_HOME` (`build-tools` + `platforms/android-35` or `34`) are available.
2. Run `./tools/test_jvm.sh` and confirm all JVM unit & protocol regression tests pass.
3. Run `./tools/build_apk.sh` (for public release builds, configure a dedicated release keystore via `HM_ANDROID_KEYSTORE`, `HM_ANDROID_KEY_ALIAS`, `HM_ANDROID_KEYSTORE_PASS`, and `HM_ANDROID_KEY_PASS` — never ship public APKs signed with debug credentials).
4. Verify all generated APKs (`slim`, `full-arm64`, `universal`) pass `apksigner verify` and report exact file paths and sizes.
```

---

## Local Build & Verification

> Prerequisites: JDK 17+ and Android SDK (`ANDROID_HOME` with `build-tools/35.0.0` and `platforms/android-35`).

```bash
# 1. Run all JVM unit & protocol regression tests
./tools/test_jvm.sh

# 2. Build signed APKs (outputs slim, full-arm64, universal & hm.apk)
./tools/build_apk.sh

# For public release signing with your own release keystore:
# HM_ANDROID_KEYSTORE=/path/to/release.keystore \
# HM_ANDROID_KEY_ALIAS=homemate-release \
# HM_ANDROID_KEYSTORE_PASS=... HM_ANDROID_KEY_PASS=... \
# ./tools/build_apk.sh --release
```

---

## License

Aligned with [`yes999zc/home-mate`](https://github.com/yes999zc/home-mate):
- **Open Source**: **GNU Affero General Public License v3.0 (`AGPL-3.0-only`)** ([`LICENSE`](LICENSE)).
- **Northbound v2 Protocol Exception**: **Apache License 2.0** ([`LICENSE-PROTOCOL-APACHE-2.0`](LICENSE-PROTOCOL-APACHE-2.0); see [`LICENSING.md`](LICENSING.md)).
- **Commercial / OEM Licensing**: Contact `zhangcong1985@gmail.com` / `yes999zc@163.com` ([https://harness.fan](https://harness.fan)).
- Third-party notices: [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md).
