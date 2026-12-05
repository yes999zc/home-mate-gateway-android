#!/usr/bin/env python3
"""Home Mate Phicomm R1 Zero-scrcpy Provisioning & Control CLI (Phase 2).

After connecting a stock unrooted Phicomm R1 (firmware V30.1.1.3448, Android 5.1.1)
to 2.4 GHz Wi-Fi via the WeChat MiniProgram, this tool completes setup in one command:
  1. Auto-discovers Phicomm R1 on LAN (MAC prefix 98:bb:99 / c4:07:2f) or uses --ip
  2. Verifies ADB connectivity and Android 5.1 R1 environment
  3. Safely hides conflicting stock cloud ASR packages (`pm hide`) while keeping
     launcher (touch volume ring), EchoService (BT/DLNA/AirPlay/lights), netctl, and systemtool
  4. Configures Wi-Fi never-sleep (`wifi_sleep_policy=2`) and non-market APK install
  5. Pushes & installs the universal Home Mate Gateway APK
  6. Securely injects Core host/port/token/room/device_id/gateway_vad & R1 hardware defaults via
     privileged Settings.Global nonce handshake (zero scrcpy, zero clipboard issues); with no
     `--device-id`, the persisted stable id is reused, else `r1-<wlan0 MAC suffix>` is derived
     and persisted (P1-4: reinstall-safe identity without an explicit flag)
  7. Verifies live R1 gateway process, R1 hardware adapter attach, applied gateway_vad switch
     (logcat read-back), and Core /api/v0/status

Also supports:
  - `--r1-control`: toggle ambient light, audio-reactive light, stock DSP sound effect,
    Harman EQ preset, and Bluetooth/DLNA/AirPlay external cast standby via ADB.
  - `--restore-stock`: reversibly unhides stock Phicomm packages (`pm unhide`).
"""
import argparse
import glob
import json
import os
import re
import secrets
import shlex
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

PHICOMM_MAC_PREFIXES = ("98:bb:99", "c4:07:2f", "d8:c8:e9")

# Conflicting stock cloud-ASR packages that fight for the 4-mic ALSA capture device.
# STRICTLY KEEP: launcher (touch volume ring), player (EchoService: BT/DLNA/AirPlay/lights),
# netctl (Wi-Fi/BT control), systemtool (hardware LEDs/DSP).
CONFLICTING_PACKAGES = (
    "com.phicomm.speaker.device",
    "com.unisound.vui",
)

ACTION_LOCAL_PROVISION = "homes.mymate.gateway.ACTION_LOCAL_PROVISION"
ACTION_R1_CONTROL = "homes.mymate.gateway.ACTION_R1_CONTROL"
GLOBAL_NONCE_KEY = "hm_provision_nonce"
# Stable provisioned device id (issue #40): written to the SYSTEM settings store, which
# survives `pm install -r` upgrades AND uninstall/reinstall cycles. The gateway reads this
# key for its Hello stable_id (GatewayConfig.GLOBAL_SETTING_DEVICE_ID); SharedPreferences
# die with app data, which is why 2.5.1 got a fresh random suffix on every reinstall.
GLOBAL_DEVICE_ID_KEY = "hm_provision_device_id"


def run_cmd(args, check=True, timeout=60):
    proc = subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=timeout)
    if check and proc.returncode != 0:
        raise RuntimeError(f"Command failed ({proc.returncode}): {' '.join(args)}\n{proc.stdout}\n{proc.stderr}")
    return proc


def adb(serial, *args, check=True, timeout=60):
    proc = None
    for attempt in range(3):
        proc = run_cmd(["adb", "-s", serial] + list(args), check=False, timeout=timeout)
        combined = (proc.stdout or "") + "\n" + (proc.stderr or "")
        if proc.returncode == 0:
            return proc
        if attempt < 2 and any(tok in combined for tok in ("error: closed", "device offline", "not found", "protocol fault")):
            # Stock Android 5.1 Wi-Fi adbd occasionally resets TCP during/after large transfers; reconnect cleanly.
            if attempt == 1:
                run_cmd(["adb", "kill-server"], check=False, timeout=10)
                run_cmd(["adb", "start-server"], check=False, timeout=15)
            else:
                run_cmd(["adb", "disconnect", serial], check=False, timeout=10)
            time.sleep(1.2)
            run_cmd(["adb", "connect", serial], check=False, timeout=15)
            time.sleep(1.2)
            continue
        break
    if check and proc.returncode != 0:
        raise RuntimeError(f"Command failed ({proc.returncode}): adb -s {serial} {' '.join(args)}\n{proc.stdout}\n{proc.stderr}")
    return proc


def adb_shell(serial, cmd_str, check=True, timeout=60):
    return adb(serial, "shell", cmd_str, check=check, timeout=timeout).stdout.strip()


def adb_pm(serial, pm_args, check=True, timeout=120):
    """Run Android PackageManager CLI via app_process.

    Stock Phicomm R1 (V30.1.1.3448) adbd patches create_subproc_thread to reject shell
    commands starting with `pm ...` (`error: closed`). Invoking `com.android.commands.pm.Pm`
    directly via `app_process` is identical to `/system/bin/pm` and works cleanly on stock R1
    as well as modern Android devices.
    """
    cmd = (
        "CLASSPATH=/system/framework/pm.jar app_process /system/bin "
        "com.android.commands.pm.Pm " + pm_args
    )
    return adb_shell(serial, cmd, check=check, timeout=timeout)


def discover_r1_ips():
    """Scan local ARP table for Phicomm OUI prefixes with ADB port 5555 open."""
    candidates = []
    try:
        out = run_cmd(["arp", "-a"], check=False, timeout=10).stdout
        for line in out.splitlines():
            m_ip = re.search(r"\((\d+\.\d+\.\d+\.\d+)\)", line)
            m_mac = re.search(r"([0-9a-fA-F]{1,2}(?::[0-9a-fA-F]{1,2}){5})", line)
            if not m_ip or not m_mac:
                continue
            mac_norm = ":".join(p.zfill(2).lower() for p in m_mac.group(1).split(":"))
            if any(mac_norm.startswith(pref) for pref in PHICOMM_MAC_PREFIXES):
                ip = m_ip.group(1)
                if _tcp_open(ip, 5555, timeout=1.0):
                    candidates.append((ip, mac_norm))
    except Exception:
        pass
    return candidates


def _tcp_open(ip, port, timeout=1.5):
    try:
        with socket.create_connection((ip, port), timeout=timeout):
            return True
    except OSError:
        return False


def connect_adb(ip):
    serial = f"{ip}:5555"
    run_cmd(["adb", "connect", serial], check=False, timeout=15)
    for _ in range(3):
        out = run_cmd(["adb", "devices"], check=True, timeout=10).stdout
        if re.search(rf"^{re.escape(serial)}\s+device\b", out, re.MULTILINE):
            return serial
        time.sleep(1.0)
        run_cmd(["adb", "connect", serial], check=False, timeout=10)
    raise RuntimeError(f"Unable to establish ADB connection to {serial}")


def find_default_universal_apk():
    script_dir = os.path.dirname(os.path.abspath(__file__))
    repo_root = os.path.dirname(script_dir)
    matches = sorted(
        glob.glob(os.path.join(repo_root, "build", "outputs", "apk", "*universal*.apk")),
        key=os.path.getmtime,
    )
    return matches[-1] if matches else None


def install_apk(serial, apk_path):
    if not apk_path or not os.path.isfile(apk_path):
        raise RuntimeError(f"APK file not found: {apk_path}")
    remote_tmp = "/data/local/tmp/hm-r1-provision.apk"
    print(f"[APK] Pushing {os.path.basename(apk_path)} ({os.path.getsize(apk_path):,} bytes)...")
    adb(serial, "push", apk_path, remote_tmp, timeout=240)
    # Stock R1 Android 5.1 adbd over 2.4 GHz Wi-Fi often drops the TCP session right after
    # a 23+ MB push; proactively refresh the ADB connection before invoking pm install.
    ip = serial.split(":", 1)[0]
    run_cmd(["adb", "disconnect", serial], check=False, timeout=10)
    time.sleep(1.0)
    connect_adb(ip)
    # Free ~70 MB RAM on 512 MB R1 before dex2oat runs during pm install
    adb_shell(serial, "am force-stop homes.mymate.gateway", check=False, timeout=15)
    print("[APK] Installing via PackageManager (app_process pm install -r)...")
    out = ""
    last_err = None
    for attempt in range(2):
        try:
            out = adb_pm(serial, f"install -r {shlex.quote(remote_tmp)}", timeout=180)
            last_err = None
            break
        except RuntimeError as e:
            last_err = e
            if attempt == 0 and ("closed" in str(e).lower() or "not found" in str(e).lower()):
                print("[APK] Transient ADB drop during pm install; reconnecting and retrying once...")
                run_cmd(["adb", "disconnect", serial], check=False, timeout=10)
                time.sleep(1.5)
                connect_adb(ip)
                continue
            raise
    adb_shell(serial, f"rm -f {remote_tmp}", check=False, timeout=20)
    if last_err is not None:
        raise last_err
    if "INSTALL_FAILED_UPDATE_INCOMPATIBLE" in out:
        raise RuntimeError(
            "pm install failed with INSTALL_FAILED_UPDATE_INCOMPATIBLE (signing certificate mismatch). "
            "Either build with the matching keystore or uninstall the prior build first via "
            f"`adb -s {serial} shell 'CLASSPATH=/system/framework/pm.jar app_process /system/bin com.android.commands.pm.Pm uninstall homes.mymate.gateway'`."
        )
    if "Success" not in out:
        raise RuntimeError(f"pm install failed: {out}")
    print("[APK] Install succeeded.")


def apply_r1_system_prep(serial):
    print("[PREP] Setting Wi-Fi never-sleep and allowing APK installs...")
    adb_shell(serial, "settings put global wifi_sleep_policy 2", check=False)
    adb_shell(serial, "settings put secure install_non_market_apps 1", check=False)

    print("[PREP] Hiding conflicting stock cloud-ASR packages (keeping launcher/EchoService/netctl/systemtool)...")
    for pkg in CONFLICTING_PACKAGES:
        res = adb_pm(serial, f"hide {shlex.quote(pkg)}", check=False)
        print(f"  pm hide {pkg} -> {res or 'done'}")


def restore_stock_packages(serial):
    print("[RESTORE] Unhiding stock Phicomm packages...")
    for pkg in CONFLICTING_PACKAGES:
        res = adb_pm(serial, f"unhide {shlex.quote(pkg)}", check=False)
        print(f"  pm unhide {pkg} -> {res or 'done'}")


def invoke_privileged_intent(serial, action, extra_args):
    nonce = secrets.token_hex(16)
    adb_shell(serial, f"settings put global {GLOBAL_NONCE_KEY} {nonce}")
    try:
        cmd_parts = [
            "am", "start",
            "-n", "homes.mymate.gateway/.MainActivity",
            "-a", action,
            "--activity-single-top",
            "--es", "provision_nonce", nonce,
        ] + extra_args
        cmd_str = " ".join(shlex.quote(p) for p in cmd_parts)
        out = adb_shell(serial, cmd_str, timeout=30)
        print(f"[INTENT] {action} -> {out}")
        time.sleep(2.5)
    finally:
        adb_shell(serial, f"settings put global {GLOBAL_NONCE_KEY} ''", check=False)


def parse_bool_flag(val):
    if val is None:
        return None
    low = str(val).strip().lower()
    if low in ("1", "true", "on", "yes"):
        return True
    if low in ("0", "false", "off", "no"):
        return False
    raise ValueError(f"Invalid boolean flag value: {val}")


def extract_provisioned_device_id_from_logcat(serial):
    """Parse the resolved gateway device_id emitted by MainActivity after ACTION_LOCAL_PROVISION."""
    try:
        out = adb_shell(serial, "logcat -d -s HomeMateProvision:I", check=False, timeout=15)
        matches = re.findall(r"\bdev=([A-Za-z0-9_-]+)", out or "")
        if matches:
            return matches[-1]
    except Exception:
        pass
    return ""


def parse_gateway_vad_report(logcat_output):
    """Pure parser for the provision log line's gateway_vad read-back fields.

    MainActivity logs ``vad_enabled=<true|false> vad_mode=<id>`` after applying
    ACTION_LOCAL_PROVISION. Returns the LAST ``vad_enabled`` / ``vad_mode`` pair seen, or
    ``("", "")`` when the gateway never reported them (older APK without the A2 flags).
    Kept pure so tools/test_jvm.sh step 14 can self-test it without a device.
    """
    out = logcat_output or ""
    enabled = ""
    mode = ""
    for m in re.finditer(r"\bvad_enabled=(true|false)\b", out):
        enabled = m.group(1)
    for m in re.finditer(r"\bvad_mode=([a-z]+)\b", out):
        mode = m.group(1)
    return (enabled, mode)


# --- P1-4 persistent device-id fallback (pure helpers, self-tested in tools/test_jvm.sh) ---

def normalize_device_id_setting(raw):
    """Pure: normalize a ``settings get`` reply to a usable id candidate, or None.

    Android prints the literal string ``null`` for an unset setting; surrounding whitespace /
    trailing newlines are stripped.
    """
    if raw is None:
        return None
    val = str(raw).strip()
    if not val or val.lower() == "null":
        return None
    return val


def is_valid_provision_device_id(value):
    """Pure: the exact charset MainActivity enforces (``[a-z0-9_-]{1,64}``)."""
    return bool(value) and bool(re.fullmatch(r"[a-z0-9_-]{1,64}", value))


def parse_wlan_mac(raw_text):
    """Pure: extract and normalize (lowercase, colon-separated, 2-digit octets) the first
    MAC-shaped token in ``raw_text`` — accepts ``cat /sys/class/net/wlan0/address`` output,
    an ARP-table entry, or an already-normalized MAC. Returns None when none is present.
    """
    if raw_text is None:
        return None
    m = re.search(r"([0-9a-fA-F]{1,2}(?::[0-9a-fA-F]{1,2}){5})", str(raw_text))
    if not m:
        return None
    return ":".join(p.zfill(2).lower() for p in m.group(1).split(":"))


def derive_device_id_from_mac(mac_text):
    """Pure: ``r1-<last 6 hex of the MAC, lowercase>`` (98:bb:99:0a:1b:2c -> ``r1-0a1b2c``).

    Returns None when no usable MAC is present.
    """
    norm = parse_wlan_mac(mac_text)
    if not norm:
        return None
    return "r1-" + norm.replace(":", "")[-6:]


def resolve_provision_device_id(stored_raw, wlan0_mac_text, arp_mac_text=None):
    """Pure: P1-4 persistent-id fallback resolution.

    Returns ``(device_id, source)`` where ``source`` is one of:
    - ``"persisted"``: the stored ``hm_provision_device_id`` settings value is valid — reuse it
      (it survives reinstall, so the same speaker keeps the same identity);
    - ``"derived"``: no valid stored value — derive ``r1-<wlan0 MAC suffix>`` (ARP-discovered
      MAC as fallback when wlan0 cannot be read);
    - ``(""`` , ``""``): nothing resolvable — the caller keeps the legacy no-id behaviour with
      a warning.
    """
    stored = normalize_device_id_setting(stored_raw)
    if is_valid_provision_device_id(stored):
        return (stored, "persisted")
    derived = derive_device_id_from_mac(wlan0_mac_text)
    if not derived and arp_mac_text:
        derived = derive_device_id_from_mac(arp_mac_text)
    if derived and is_valid_provision_device_id(derived):
        return (derived, "derived")
    return ("", "")


def extract_gateway_vad_from_logcat(serial):
    """Read back the applied gateway_vad switch/mode from the gateway's provision log."""
    try:
        out = adb_shell(serial, "logcat -d -s HomeMateProvision:I", check=False, timeout=15)
        return parse_gateway_vad_report(out)
    except Exception:
        return ("", "")


def verify_core_online(core_host, web_port, token, device_id, timeout_s=25):
    """Poll Core /api/v0/status until R1 appears online.

    Returns a tuple `(state, resolved_stable_id)` where `state` is one of:
    - `"online"`
    - `"auth_required"` (HTTP 401/403 from Core)
    - `"timeout"`
    """
    url = f"http://{core_host}:{web_port}/api/v0/status"
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        try:
            req = urllib.request.Request(url, headers=headers)
            with urllib.request.urlopen(req, timeout=4) as resp:
                data = json.loads(resp.read().decode("utf-8"))
            devs = (data.get("gateway") or {}).get("devices") or []
            for d in devs:
                sid = d.get("stable_id") or ""
                if (device_id and sid == device_id) or (not device_id and "rk322x" in sid):
                    blocks = {b.get("block"): b.get("state") for b in (d.get("config_blocks") or [])}
                    if d.get("online"):
                        print(f"[VERIFY] Core sees R1 online: id={sid} fw={d.get('firmware')} blocks={blocks}")
                        return ("online", sid)
        except urllib.error.HTTPError as he:
            if he.code in (401, 403):
                return ("auth_required", "")
        except Exception:
            pass
        time.sleep(2.0)
    return ("timeout", "")


def sync_device_room_to_core(core_host, web_port, token, device_id, room):
    """Propagate a non-empty room to Core PUT /api/v0/device-meta/{id} for household wake arbitration.

    Preserves any existing custom `name` in `/api/v0/device-meta`. Returns `(status, http_code)` where
    `status` is `"synced"`, `"already_synced"`, `"auth_required"`, or `"error"`.
    """
    clean_dev = (device_id or "").strip()
    clean_room = (room or "").strip()
    if not clean_dev or not clean_room:
        return ("skipped", 0)

    headers = {"Authorization": f"Bearer {token}"} if token else {}
    existing_name = ""
    try:
        get_url = f"http://{core_host}:{web_port}/api/v0/device-meta"
        req = urllib.request.Request(get_url, headers=headers)
        with urllib.request.urlopen(req, timeout=4) as resp:
            meta_doc = json.loads(resp.read().decode("utf-8"))
        entry = (meta_doc.get("meta") or {}).get(clean_dev) or {}
        existing_name = str(entry.get("name") or "").strip()
        existing_room = str(entry.get("room") or "").strip()
        if existing_room == clean_room:
            return ("already_synced", 200)
    except urllib.error.HTTPError as he:
        if he.code in (401, 403):
            return ("auth_required", he.code)
        # Never fall through with empty existing_name on a transient GET failure (would wipe custom speaker name).
        return ("error", he.code)
    except Exception:
        return ("error", 0)

    put_url = f"http://{core_host}:{web_port}/api/v0/device-meta/{urllib.parse.quote(clean_dev, safe='')}"
    payload = json.dumps({"name": existing_name, "room": clean_room}, ensure_ascii=False).encode("utf-8")
    put_headers = {"Content-Type": "application/json"}
    if token:
        put_headers["Authorization"] = f"Bearer {token}"
    try:
        req = urllib.request.Request(put_url, data=payload, headers=put_headers, method="PUT")
        with urllib.request.urlopen(req, timeout=5) as resp:
            code = getattr(resp, "status", 200)
            if 200 <= code < 300:
                return ("synced", code)
            return ("error", code)
    except urllib.error.HTTPError as he:
        if he.code in (401, 403):
            return ("auth_required", he.code)
        return ("error", he.code)
    except Exception:
        return ("error", 0)


def main():
    p = argparse.ArgumentParser(description="Home Mate Phicomm R1 zero-scrcpy provisioning & hardware control tool")
    p.add_argument("--ip", help="Phicomm R1 LAN IP address (optional if --discover finds it)")
    p.add_argument("--discover", action="store_true", help="Auto-discover Phicomm R1 on LAN via ARP OUI + ADB :5555")
    p.add_argument("--restore-stock", action="store_true", help="Reversibly unhide stock Phicomm cloud-ASR packages")
    p.add_argument("--r1-control", action="store_true", help="Send live R1 hardware control flags without re-provisioning")

    # Provisioning arguments
    p.add_argument("--core-host", help="Target Home Mate Core IP/hostname (e.g. NAS or 127.0.0.1 for standalone)")
    p.add_argument("--gateway-port", type=int, default=8932, help="Core Northbound gateway TCP port (default: 8932)")
    p.add_argument("--web-port", type=int, default=8930, help="Core Web/HTTP API port (default: 8930)")
    p.add_argument("--token", default="", help="Optional Core Bearer token")
    p.add_argument("--token-file", default="", help="Optional file containing Core Bearer token")
    p.add_argument("--room", default="客厅", help="Room name (non-empty enables PR #320 household wake arbitration)")
    p.add_argument("--device-id", default="",
                   help="Stable device_id; omit to auto-resolve: reuse the persisted "
                        "hm_provision_device_id, else derive and persist r1-<wlan0 MAC suffix>")
    p.add_argument("--gateway-vad", help="Gateway Silero VAD master switch: on|off (default: on; omit to keep current)")
    p.add_argument("--gateway-vad-mode", choices=["triggered", "reduced", "continuous"],
                   help="gateway_vad_mode: triggered (default, budget-safe) | reduced (half the blocks) | continuous")
    p.add_argument("--lang", default="zh", choices=["zh", "en"], help="UI language (default: zh)")
    p.add_argument("--apk", default="", help="Path to HomeMate-Gateway universal APK")
    p.add_argument("--skip-install", action="store_true", help="Skip APK push/install")
    p.add_argument("--skip-prep", action="store_true", help="Skip pm hide and Wi-Fi sleep policy setup")

    # R1 Hardware options (apply during provisioning OR --r1-control)
    p.add_argument("--ambient-light", help="Stock ambient light: on|off")
    p.add_argument("--audio-reactive", help="Audio-reactive music light: on|off")
    p.add_argument("--sound-effect", help="Stock R1 DSP sound effect: on|off")
    p.add_argument("--eq-preset", choices=["flat", "harman_vocal", "deep_bass", "night_soft"], help="Harman EQ preset")
    p.add_argument("--external-media", help="Bluetooth/DLNA/AirPlay cast standby: on|off")
    p.add_argument("--aec-probe", help="DEV-ONLY: start/stop the 30s hardware AEC measurement tee (on|off)")
    p.add_argument("--no-verify", action="store_true", help="Skip Core /api/v0/status online verification")

    args = p.parse_args()

    target_ip = args.ip
    arp_mac_text = ""
    if not target_ip:
        found = discover_r1_ips()
        if not found:
            print("ERROR: No Phicomm R1 found on LAN. Pass --ip <R1_LAN_IP>.", file=sys.stderr)
            return 2
        target_ip = found[0][0]
        arp_mac_text = found[0][1]
        print(f"[DISCOVER] Found Phicomm R1 at {target_ip} (MAC {arp_mac_text})")

    serial = connect_adb(target_ip)
    model = adb_shell(serial, "getprop ro.product.model", check=False)
    sdk = adb_shell(serial, "getprop ro.build.version.sdk", check=False)
    print(f"[ADB] Connected to {serial} (model={model}, sdk={sdk})")

    if args.restore_stock:
        restore_stock_packages(serial)
        return 0

    amb = parse_bool_flag(args.ambient_light)
    react = parse_bool_flag(args.audio_reactive)
    sfx = parse_bool_flag(args.sound_effect)
    ext = parse_bool_flag(args.external_media)
    gw_vad = parse_bool_flag(args.gateway_vad)

    if args.r1_control:
        extras = []
        if amb is not None:
            extras += ["--ez", "ambient_light", "true" if amb else "false"]
        if react is not None:
            extras += ["--ez", "audio_reactive", "true" if react else "false"]
        if sfx is not None:
            extras += ["--ez", "stock_sound_effect", "true" if sfx else "false"]
        if args.eq_preset:
            extras += ["--es", "eq_preset", args.eq_preset]
        if ext is not None:
            extras += ["--ez", "external_media", "true" if ext else "false"]
        if args.aec_probe is not None:
            probe = parse_bool_flag(args.aec_probe)
            extras += ["--ez", "aec_probe", "true" if probe else "false"]
        if not extras:
            print("ERROR: --r1-control requires at least one of --ambient-light/--audio-reactive/--sound-effect/--eq-preset/--external-media/--aec-probe", file=sys.stderr)
            return 2
        invoke_privileged_intent(serial, ACTION_R1_CONTROL, extras)
        if args.aec_probe is not None and parse_bool_flag(args.aec_probe):
            print("[AECPROBE] 30s capture started. When it stops (or after `--r1-control --aec-probe off`):")
            print(f"[AECPROBE]   adb -s {serial} pull /sdcard/Android/data/homes.mymate.gateway/files/aec-probe/ ./aec-probe/")
            print("[AECPROBE]   python3 tools/aec_erle.py --dir ./aec-probe --self-test")
        return 0

    if not args.core_host:
        print("ERROR: --core-host is required for provisioning (or use --r1-control / --restore-stock).", file=sys.stderr)
        return 2

    token = args.token.strip()
    if not token and args.token_file:
        with open(os.path.expanduser(args.token_file), "r", encoding="utf-8") as tf:
            token = tf.read().strip()

    if not args.skip_prep:
        apply_r1_system_prep(serial)

    # Stable provisioned device id (issue #40): write the SYSTEM global setting BEFORE the
    # install/restart so every later Hello resolves to the semantic id, even after an
    # uninstall+install cycle that wipes app data (2.5.1 lost the id on every reinstall and
    # left orphan rows on the cores it had connected to).
    # P1-4 fallback: when --device-id is omitted, REUSE the already-persisted id, or derive and
    # persist `r1-<wlan0 MAC suffix>` so a wipe-and-reinstall cycle never mints a second
    # identity for the same speaker. Same settings-put + read-back verification as the flag.
    provisioned_id = args.device_id.strip()
    id_source = "flag"
    if not provisioned_id:
        stored_raw = adb_shell(serial, f"settings get global {GLOBAL_DEVICE_ID_KEY}", check=False)
        wlan0_raw = adb_shell(serial, "cat /sys/class/net/wlan0/address", check=False)
        fallback_id, id_source = resolve_provision_device_id(stored_raw, wlan0_raw, arp_mac_text)
        if fallback_id:
            provisioned_id = fallback_id
            if id_source == "persisted":
                print(f"[ID] Reusing persisted stable device id '{provisioned_id}' (from a previous provision run).")
            else:
                print(f"[ID] Derived stable device id '{provisioned_id}' from wlan0 MAC (persistent fallback).")
        else:
            print("[WARN] No persisted device id and no usable wlan0/ARP MAC; continuing WITHOUT a device id "
                  "(the gateway keeps its per-install derived prefs id for this install).")

    if provisioned_id:
        if not is_valid_provision_device_id(provisioned_id):
            print(f"ERROR: --device-id must match [a-z0-9_-]{{1,64}} (got: {provisioned_id!r}).", file=sys.stderr)
            return 2
        adb_shell(serial, f"settings put global {GLOBAL_DEVICE_ID_KEY} {shlex.quote(provisioned_id)}")
        readback = adb_shell(serial, f"settings get global {GLOBAL_DEVICE_ID_KEY}", check=False)
        if readback != provisioned_id:
            print(f"ERROR: settings put global {GLOBAL_DEVICE_ID_KEY} readback mismatch: {readback!r}", file=sys.stderr)
            return 1
        print(f"[ID] Provisioned stable device id '{provisioned_id}' persisted in system settings (survives reinstall).")

    if not args.skip_install:
        apk_path = args.apk or find_default_universal_apk()
        install_apk(serial, apk_path)

    extras = [
        "--es", "core_host", args.core_host.strip(),
        "--ei", "gateway_port", str(args.gateway_port),
        "--ei", "web_port", str(args.web_port),
        "--es", "room", args.room.strip(),
        "--es", "lang", args.lang,
        "--es", "profile", "headless_speaker",
    ]
    if token:
        extras += ["--es", "bearer_token", token]
    if provisioned_id:
        extras += ["--es", "device_id", provisioned_id]
    if gw_vad is not None:
        extras += ["--ez", "gateway_vad", "true" if gw_vad else "false"]
    if args.gateway_vad_mode:
        extras += ["--es", "gateway_vad_mode", args.gateway_vad_mode]
    if amb is not None:
        extras += ["--ez", "r1_ambient_light", "true" if amb else "false"]
    if react is not None:
        extras += ["--ez", "r1_audio_reactive", "true" if react else "false"]
    if sfx is not None:
        extras += ["--ez", "r1_stock_sound_effect", "true" if sfx else "false"]
    if ext is not None:
        extras += ["--ez", "r1_external_standby", "true" if ext else "false"]
    if args.eq_preset:
        extras += ["--es", "r1_eq_preset", args.eq_preset]

    invoke_privileged_intent(serial, ACTION_LOCAL_PROVISION, extras)

    ps_out = adb_shell(serial, "ps | grep homes.mymate.gateway", check=False)
    print(f"[VERIFY] R1 process: {ps_out or 'NOT RUNNING'}")

    # gateway_vad read-back verification (mirrors the --device-id settings read-back): the
    # gateway logs the APPLIED switch/mode after the provision intent; an explicit mismatch is
    # a hard failure while a missing report (older APK, no A2 flags) stays a warning.
    if gw_vad is not None or args.gateway_vad_mode:
        vad_en, vad_mode = extract_gateway_vad_from_logcat(serial)
        if not vad_en and not vad_mode:
            print("[WARN] Gateway did not report an applied gateway_vad state "
                  "(APK predates the v2.6.0 provision flags?); cannot read back the switch.")
        else:
            if gw_vad is not None and vad_en != ("true" if gw_vad else "false"):
                print(
                    f"ERROR: gateway_vad readback mismatch: requested {'on' if gw_vad else 'off'}, "
                    f"device reports vad_enabled={vad_en}.",
                    file=sys.stderr,
                )
                return 1
            if args.gateway_vad_mode and vad_mode != args.gateway_vad_mode:
                print(
                    f"ERROR: gateway_vad_mode readback mismatch: requested {args.gateway_vad_mode}, "
                    f"device reports vad_mode={vad_mode}.",
                    file=sys.stderr,
                )
                return 1
            print(f"[VAD] Verified on device: vad_enabled={vad_en} vad_mode={vad_mode}.")

    resolved_device_id = provisioned_id or extract_provisioned_device_id_from_logcat(serial)

    if not args.no_verify and args.core_host not in ("127.0.0.1", "localhost"):
        verify_state, core_sid = verify_core_online(args.core_host, args.web_port, token, resolved_device_id)
        if core_sid:
            resolved_device_id = core_sid
        if verify_state == "auth_required":
            if token:
                print("[ERROR] Core /api/v0/status rejected the supplied Bearer token (HTTP 401/403).", file=sys.stderr)
                return 1
            print(
                "[VERIFY] Core /api/v0/status requires Bearer auth (HTTP 401); skipping remote online check "
                "because --token was omitted (R1 preserved its saved host token). Pass --token/--token-file to verify remotely."
            )
        elif verify_state != "online":
            print("[WARN] Timed out waiting for R1 to appear online on Core /api/v0/status (check Core token/firewall).")
            return 1

    clean_room = args.room.strip()
    if clean_room and args.core_host not in ("127.0.0.1", "localhost"):
        if not resolved_device_id:
            print("[WARN] Could not determine R1 device_id to sync --room to Core /api/v0/device-meta (set room in Web Console).")
        else:
            room_state, room_code = sync_device_room_to_core(
                args.core_host, args.web_port, token, resolved_device_id, clean_room
            )
            if room_state == "auth_required" and not token:
                # Allow R1 Gateway a moment to finish its own PUT /api/v0/device-meta/{id} using its preserved token.
                time.sleep(2.0)
                room_state, room_code = sync_device_room_to_core(
                    args.core_host, args.web_port, token, resolved_device_id, clean_room
                )
            if room_state == "synced":
                print(
                    f"[ROOM] Synced room='{clean_room}' for {resolved_device_id} to Core "
                    f"PUT /api/v0/device-meta/{resolved_device_id} (household wake arbitration enabled)."
                )
            elif room_state == "already_synced":
                print(
                    f"[ROOM] Verified Core /api/v0/device-meta has room='{clean_room}' for {resolved_device_id} "
                    "(household wake arbitration enabled)."
                )
            elif room_state == "auth_required":
                if token:
                    print(
                        f"[ERROR] Core rejected Bearer token on PUT /api/v0/device-meta/{resolved_device_id} (HTTP {room_code}).",
                        file=sys.stderr,
                    )
                    return 1
                print(
                    f"[WARN] Core PUT /api/v0/device-meta/{resolved_device_id} requires Bearer auth on paired Cores (HTTP {room_code}). "
                    "Pass --token/--token-file or set the room in Core Web Console (the R1 gateway also attempts to sync automatically with its saved token)."
                )
            else:
                print(
                    f"[WARN] Failed to sync room='{clean_room}' to Core PUT /api/v0/device-meta/{resolved_device_id} (HTTP {room_code})."
                )

    print("[DONE] Phicomm R1 provisioning complete.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
