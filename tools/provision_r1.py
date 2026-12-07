#!/usr/bin/env python3
"""Home Mate Phicomm R1 Zero-scrcpy Provisioning & Control CLI (Phase 2).

After connecting a stock unrooted Phicomm R1 (firmware V30.1.1.3448, Android 5.1.1)
to 2.4 GHz Wi-Fi via the WeChat MiniProgram, this tool completes setup in one command:
  1. Auto-discovers Phicomm R1 on LAN (MAC prefix 98:bb:99 / c4:07:2f) or uses --ip
  2. Verifies ADB connectivity and Android 5.1 R1 environment
  3. Safely hides conflicting stock cloud ASR packages (`pm hide`) while keeping
     launcher (touch volume ring), EchoService (BT/DLNA/AirPlay/lights), netctl, and systemtool
  4. Configures Wi-Fi never-sleep (`wifi_sleep_policy=2`) and non-market APK install
  5. Installs the Home Mate core and gateway APKs WITHOUT a large `adb push`:
     the script serves the APKs over a temporary local HTTP server, pushes ONLY a tiny
     pure-Java downloader DEX (small pushes are reliable), and the device pulls each APK
     with streaming SHA-256 verification. `pm install` then runs DETACHED on the device
     (`trap '' HUP; (...) </dev/null >/dev/null 2>&1 &`) writing result files, so a flaky
     adb session can no longer kill an in-flight install; the script polls the result
     files with short-lived adb calls instead. Marker/result files make the install
     idempotent across script restarts (an in-flight install is adopted, never repeated).
  6. Securely injects Core host/port/token/room/device_id/gateway_vad & R1 hardware defaults via
     privileged Settings.Global nonce handshake (zero scrcpy, zero clipboard issues); with no
     `--device-id`, the persisted stable id is reused, else `r1-<wlan0 MAC suffix>` is derived
     and persisted (P1-4: reinstall-safe identity without an explicit flag)
  7. Verifies installed versions via `dumpsys package` (short calls), the live R1 gateway
     process, R1 hardware adapter attach, applied gateway_vad switch (logcat read-back),
     and Core /api/v0/status

Also supports:
  - `--r1-control`: toggle ambient light, audio-reactive light, stock DSP sound effect,
    Harman EQ preset, and Bluetooth/DLNA/AirPlay external cast standby via ADB.
  - `--restore-stock`: reversibly unhides stock Phicomm packages (`pm unhide`).
  - `--self-test`: pure-Python offline checks (adb discovery, sha256, shell-line generation,
    marker/rc idempotency state machine, df parser) with zero device and zero network.
"""
import argparse
import concurrent.futures
import functools
import glob
import hashlib
import http.server
import json
import os
import re
import secrets
import shlex
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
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

# --- First-install OTA machinery (large `adb push` + session-bound `pm install` are the
# --- documented failure mode on this device; everything below avoids both).

# Staging dir on the device for downloaded APKs, detached-install result files, and markers.
OTA_DIR = "/data/local/tmp/hm-ota"
# Tiny prebuilt downloader + HTTP installer DEX pushed instead of the APKs (small pushes are reliable).
DEX_REMOTE = "/data/local/tmp/hm-dl.dex"
DEX_LOCAL_NAME = "hm-dl.dex"
DOWNLOADER_CLASS = "homes.mymate.firstinstall.Downloader"
BOOT_INSTALLER_CLASS = "homes.mymate.firstinstall.BootInstaller"

GITHUB_REPO_CORE = "yes999zc/home-mate"
GITHUB_REPO_GATEWAY = "yes999zc/home-mate-gateway-android"
CORE_APK_ASSET_RE = re.compile(r"^HomeMate-Core-.*android.*(?:armeabi-v7a|universal).*\.apk$", re.IGNORECASE)
GATEWAY_APK_ASSET_RE = re.compile(r"^HomeMate-Gateway-.*universal.*\.apk$", re.IGNORECASE)
DEFAULT_CACHE_DIR = os.path.join(os.path.expanduser("~"), ".home-mate", "r1-cache")

PKG_CORE = "homes.mymate.core"
PKG_GATEWAY = "homes.mymate.gateway"

# Per-package staging layout: marker files guard against a second concurrent
# `pm install -r` (dex2oat collision risk); `.rc` files carry the detached result.
APK_PLAN = {
    "core": {
        "package": PKG_CORE,
        "remote_apk": f"{OTA_DIR}/hm-core.apk",
        "out_base": f"{OTA_DIR}/pm-core",
        "marker": f"{OTA_DIR}/pm-core.marker",
        "dl_base": f"{OTA_DIR}/dl-core",
        "url_name": "hm-core.apk",
    },
    "gateway": {
        "package": PKG_GATEWAY,
        "remote_apk": f"{OTA_DIR}/hm-gateway.apk",
        "out_base": f"{OTA_DIR}/pm-gw",
        "marker": f"{OTA_DIR}/pm-gw.marker",
        "dl_base": f"{OTA_DIR}/dl-gw",
        "url_name": "hm-gateway.apk",
    },
}
# Install order is fixed: core first, wait for it, then gateway — never both at once.
INSTALL_ORDER = ("core", "gateway")

DF_HEADROOM_BYTES = 256 * 1024 * 1024
DF_SIZE_MULTIPLIER = 2
DEFAULT_INSTALL_TIMEOUT_S = 300

# Default adb search order (after `shutil.which`): homebrew commandline tools then ANDROID_HOME.
ADB_HOMEBREW_PATH = "/opt/homebrew/share/android-commandlinetools/platform-tools/adb"

# Resolved adb binary; every invocation must go through this (see resolve_adb_path).
ADB_BIN = "adb"


def set_adb_bin(path):
    """Point every adb invocation at the resolved binary (tools may be outside PATH)."""
    global ADB_BIN
    ADB_BIN = path or "adb"


def resolve_adb_path(override=None, environ=None):
    """Pure: locate the adb binary.

    Order: explicit override, `adb` on PATH, $ANDROID_HOME/platform-tools/adb, the default
    homebrew commandline-tools path. Returns ``(path_or_None, tried_paths)`` so callers can
    print a clear error listing everything attempted.
    """
    env = environ if environ is not None else os.environ
    tried = []
    candidates = []
    is_win = os.name == "nt"
    adb_names = ("adb.exe", "adb") if is_win else ("adb",)
    if override:
        candidates.append(os.path.expanduser(override))
    for bin_name in adb_names:
        from_path = shutil.which(bin_name, path=env.get("PATH") or "")
        if from_path:
            candidates.append(from_path)
    android_home = env.get("ANDROID_HOME") or env.get("ANDROID_SDK_ROOT") or ""
    if android_home:
        for bin_name in adb_names:
            candidates.append(os.path.join(os.path.expanduser(android_home), "platform-tools", bin_name))
    candidates.append(ADB_HOMEBREW_PATH)
    for path in candidates:
        expanded = os.path.abspath(os.path.expanduser(path))
        if expanded not in tried:
            tried.append(expanded)
        if os.path.isfile(expanded) and (is_win or os.access(expanded, os.X_OK)):
            return (expanded, tried)
    return (None, tried)


def _decode_cmd_bytes(raw):
    if raw is None:
        return ""
    if isinstance(raw, str):
        return raw
    try:
        return raw.decode("utf-8")
    except UnicodeDecodeError:
        import locale
        enc = locale.getpreferredencoding(False) or "utf-8"
        return raw.decode(enc, errors="replace")


def run_cmd(args, check=True, timeout=60):
    proc = subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout)
    stdout = _decode_cmd_bytes(proc.stdout)
    stderr = _decode_cmd_bytes(proc.stderr)
    completed = subprocess.CompletedProcess(proc.args, proc.returncode, stdout=stdout, stderr=stderr)
    if check and completed.returncode != 0:
        raise RuntimeError(f"Command failed ({completed.returncode}): {' '.join(args)}\n{completed.stdout}\n{completed.stderr}")
    return completed


def adb(serial, *args, check=True, timeout=60, retry=True):
    """Run one adb command with transient-error reconnect retries.

    ``retry=False`` issues EXACTLY ONE device call — mandatory for the detached launcher
    dispatches (downloader / pm install): if adbd drops the session AFTER the device
    already executed the launcher line, a transient-error retry would RE-SEND it and
    start a second concurrent `pm install -r`/Downloader within one run. A lost launcher
    is already handled safely: its marker -> poll -> timeout -> adopt / --force-install.
    """
    proc = None
    attempts = 3 if retry else 1
    for attempt in range(attempts):
        proc = run_cmd([ADB_BIN, "-s", serial] + list(args), check=False, timeout=timeout)
        combined = (proc.stdout or "") + "\n" + (proc.stderr or "")
        if proc.returncode == 0:
            return proc
        if retry and attempt < attempts - 1 and any(tok in combined for tok in ("error: closed", "device offline", "not found", "protocol fault")):
            # Stock Android 5.1 Wi-Fi adbd occasionally resets TCP during/after large transfers; reconnect cleanly.
            if attempt == 1:
                run_cmd([ADB_BIN, "kill-server"], check=False, timeout=10)
                run_cmd([ADB_BIN, "start-server"], check=False, timeout=15)
            else:
                run_cmd([ADB_BIN, "disconnect", serial], check=False, timeout=10)
            time.sleep(1.2)
            run_cmd([ADB_BIN, "connect", serial], check=False, timeout=15)
            time.sleep(1.2)
            continue
        break
    if check and proc.returncode != 0:
        raise RuntimeError(f"Command failed ({proc.returncode}): adb -s {serial} {' '.join(args)}\n{proc.stdout}\n{proc.stderr}")
    return proc


def adb_shell(serial, cmd_str, check=True, timeout=60, retry=True):
    return adb(serial, "shell", cmd_str, check=check, timeout=timeout, retry=retry).stdout.strip()


def adb_pm(serial, pm_args, check=True, timeout=120):
    """Run Android PackageManager CLI via app_process.

    Stock Phicomm R1 (V30.1.1.3448) adbd patches create_subproc_thread to reject shell
    commands starting with `pm ...` (`error: closed`). Invoking `com.android.commands.pm.Pm`
    directly via `app_process` is identical to `/system/bin/pm` and works cleanly on stock R1
    as well as modern Android devices. Heavy `install` runs must instead use the DETACHED
    launcher (build_detached_pm_install_cmd) + result-file polling — a session-bound
    `pm install` dies with the adb session mid-flight on this device.
    """
    cmd = (
        "CLASSPATH=/system/framework/pm.jar app_process /system/bin "
        "com.android.commands.pm.Pm " + pm_args
    )
    return adb_shell(serial, cmd, check=check, timeout=timeout)


def parse_arp_table_all(arp_output):
    """Parse ``arp -a`` output into ``{ip: mac_norm}`` across macOS/Linux/Windows formats."""
    entries = {}
    if not arp_output:
        return entries
    for line in arp_output.splitlines():
        m_ip = re.search(r"\(?(\d{1,3}(?:\.\d{1,3}){3})\)?", line)
        m_mac = re.search(r"([0-9a-fA-F]{1,2}(?:[:-][0-9a-fA-F]{1,2}){5})", line)
        if not m_ip or not m_mac:
            continue
        octets = re.split(r"[:-]", m_mac.group(1))
        if len(octets) != 6:
            continue
        mac_norm = ":".join(p.zfill(2).lower() for p in octets)
        entries[m_ip.group(1)] = mac_norm
    return entries


def parse_arp_table_phicomm(arp_output):
    """Parse ``arp -a`` output (macOS/Linux colon MACs and Windows hyphen MACs) for Phicomm OUIs."""
    matches = []
    for ip, mac_norm in parse_arp_table_all(arp_output).items():
        if any(mac_norm.startswith(pref) for pref in PHICOMM_MAC_PREFIXES):
            matches.append((ip, mac_norm))
    return matches


TAILSCALE_CGNAT_CIDR = "100.64.0.0/10"
COLD_SCAN_DEFAULT_WORKERS = 32
COLD_SCAN_HOST_TIMEOUT_S = 0.25
COLD_SCAN_BUDGET_S = 8.0
COLD_SCAN_MAX_SUBNETS = 3

VIRTUAL_IFACE_PREFIXES = (
    "lo",
    "utun",
    "tun",
    "tap",
    "wg",
    "tailscale",
    "docker",
    "br-",
    "veth",
    "virbr",
    "vmnet",
    "vboxnet",
    "bridge",
    "anpi",
    "awdl",
    "llw",
    "ap1",
    "p2p",
    "zt",
    "cni",
    "flannel",
    "kube",
    "podman",
    "orb",
    "colima",
)

WINDOWS_VIRTUAL_ADAPTER_RE = re.compile(
    r"(vethernet|wsl|hyper-v|vmware|virtualbox|docker|tailscale|clash|mihomo|"
    r"wintun|wireguard|zerotier|tap-windows|loopback|teredo|isatap|bluetooth|npcap)",
    re.IGNORECASE,
)

R1_MODEL_TOKEN_RE = re.compile(r"(?:\br1\b|phicomm)", re.IGNORECASE)


def _is_excluded_scan_iface(iface_name):
    """Pure: skip loopback, VPN/TUN, Docker/VM bridges, and Apple P2P interfaces."""
    name = str(iface_name or "").strip()
    if not name:
        return False
    lower = name.lower()
    if any(lower.startswith(pref) for pref in VIRTUAL_IFACE_PREFIXES):
        return True
    if WINDOWS_VIRTUAL_ADAPTER_RE.search(name):
        return True
    return False


def _is_excluded_scan_ip(ip_text):
    """Pure: whether an IPv4 address must NEVER be cold-ARP scanned.

    Strictly excludes invalid IPv4, loopback (127/8), link-local (169.254/16),
    Clash/Mihomo TUN fake-IP (198.18.0.0/15), Tailscale/CGNAT (100.64.0.0/10),
    and non-RFC1918 public addresses.
    """
    if _is_banned_lan_ip(ip_text):
        return True
    if _ipv4_in_cidr(ip_text, TAILSCALE_CGNAT_CIDR):
        return True
    if not _is_private_ipv4(ip_text):
        return True
    return False


def normalize_scan_subnet_prefix(subnet_text):
    """Pure: validate and normalize ``--subnet`` (e.g. ``192.168.1.0/24``) to ``a.b.c``."""
    raw = str(subnet_text or "").strip()
    if not raw:
        raise ValueError("Empty --subnet value.")
    if "/" in raw:
        ip_part, bits_part = raw.split("/", 1)
        try:
            bits = int(bits_part)
        except ValueError as e:
            raise ValueError(f"Invalid --subnet CIDR '{raw}': prefix length must be /24.") from e
        if bits != 24:
            raise ValueError(f"Unsupported --subnet '{raw}': only /24 subnets are permitted for cold-ARP scan.")
    else:
        parts = raw.split(".")
        if len(parts) == 3:
            ip_part = f"{raw}.0"
        elif len(parts) == 4:
            ip_part = raw
        else:
            raise ValueError(f"Invalid --subnet '{raw}': expected e.g. 192.168.1.0/24.")
    if _ipv4_int(ip_part) is None:
        raise ValueError(f"Invalid IPv4 in --subnet '{raw}'.")
    if _is_excluded_scan_ip(ip_part):
        raise ValueError(
            f"Refusing to scan excluded/non-LAN subnet '{raw}' "
            "(loopback, link-local, Clash 198.18.0.0/15, Tailscale 100.64.0.0/10, and public ranges are blocked)."
        )
    octets = ip_part.split(".")
    return ".".join(octets[:3])


def select_scan_subnets(iface_ips, explicit_subnet=None, default_ip=None, max_subnets=COLD_SCAN_MAX_SUBNETS):
    """Pure: choose ordered, deduplicated RFC1918 /24 prefixes safe for cold-ARP scanning."""
    if explicit_subnet:
        return [normalize_scan_subnet_prefix(explicit_subnet)]

    valid_prefixes = []
    seen = set()
    default_prefix = None
    if default_ip and not _is_excluded_scan_ip(default_ip):
        default_prefix = ".".join(default_ip.split(".")[:3])

    for iface, ip in iface_ips or ():
        if _is_excluded_scan_iface(iface):
            continue
        if _is_excluded_scan_ip(ip):
            continue
        prefix = ".".join(ip.split(".")[:3])
        if prefix not in seen:
            seen.add(prefix)
            valid_prefixes.append(prefix)

    if default_prefix and default_prefix in seen:
        valid_prefixes.remove(default_prefix)
        valid_prefixes.insert(0, default_prefix)
    elif default_prefix and not valid_prefixes:
        # Fallback when ifconfig/ip/ipconfig yielded no entries but UDP route probe
        # found a valid non-excluded RFC1918 local address.
        valid_prefixes.append(default_prefix)

    return valid_prefixes[: max(1, int(max_subnets))]


def is_phicomm_r1_fingerprint(model, manufacturer, sdk, wlan0_mac="", arp_mac="", require_sdk_22=False):
    """Pure: verify ADB/ARP identity belongs to a Phicomm R1 before accepting a scanned host."""
    model_s = str(model or "").strip()
    mfg_s = str(manufacturer or "").strip()
    sdk_s = str(sdk or "").strip()

    if require_sdk_22 and sdk_s != "22":
        return False

    for mac_raw in (wlan0_mac, arp_mac):
        mac = parse_wlan_mac(mac_raw) if mac_raw else None
        if mac and any(mac.startswith(pref) for pref in PHICOMM_MAC_PREFIXES):
            # Reject obvious non-R1 modern Android devices even if somehow spoofed
            if sdk_s and sdk_s != "22":
                return False
            return True

    # Fallback when MAC is routed/unavailable: require Android 5.1 (API 22) + R1/Phicomm markers
    if sdk_s == "22":
        if R1_MODEL_TOKEN_RE.search(model_s) or R1_MODEL_TOKEN_RE.search(mfg_s):
            return True
    return False


def scan_subnet_adb_ports(
    prefix,
    exclude_ips=None,
    max_workers=COLD_SCAN_DEFAULT_WORKERS,
    host_timeout=COLD_SCAN_HOST_TIMEOUT_S,
    deadline_monotonic=None,
    probe_fn=None,
):
    """Concurrently probe TCP :5555 across ``<prefix>.1..254`` with strict concurrency & budget."""
    excluded = set(exclude_ips or ())
    probe = probe_fn or (lambda ip, timeout: _tcp_open(ip, 5555, timeout=timeout))
    hosts = [f"{prefix}.{i}" for i in range(1, 255) if f"{prefix}.{i}" not in excluded]
    open_ips = []
    if not hosts:
        return open_ips

    stop_event = threading.Event()

    def _check_one(ip):
        if stop_event.is_set():
            return None
        if deadline_monotonic is not None:
            rem = deadline_monotonic - time.monotonic()
            if rem <= 0:
                stop_event.set()
                return None
            eff_timeout = min(host_timeout, max(0.05, rem))
        else:
            eff_timeout = host_timeout
        try:
            return ip if probe(ip, eff_timeout) else None
        except Exception:
            return None

    executor = concurrent.futures.ThreadPoolExecutor(max_workers=max(1, int(max_workers)))
    futures = []
    try:
        for ip in hosts:
            if deadline_monotonic is not None and time.monotonic() >= deadline_monotonic:
                stop_event.set()
                break
            futures.append(executor.submit(_check_one, ip))

        wait_timeout = None
        if deadline_monotonic is not None:
            wait_timeout = max(0.0, deadline_monotonic - time.monotonic())

        try:
            completed_iter = (
                concurrent.futures.as_completed(futures, timeout=wait_timeout)
                if wait_timeout is not None
                else concurrent.futures.as_completed(futures)
            )
            for fut in completed_iter:
                try:
                    hit = fut.result()
                    if hit:
                        open_ips.append(hit)
                except Exception:
                    continue
                if deadline_monotonic is not None and time.monotonic() >= deadline_monotonic:
                    stop_event.set()
                    break
        except concurrent.futures.TimeoutError:
            stop_event.set()
    except KeyboardInterrupt:
        stop_event.set()
        raise
    finally:
        stop_event.set()
        for fut in futures:
            fut.cancel()
        executor.shutdown(wait=False)

    open_ips.sort(key=lambda ip: _ipv4_int(ip) or 0)
    return open_ips


def verify_r1_adb_candidate(ip, arp_mac="", adb_timeout=4.0):
    """Verify a :5555-open LAN host is a Phicomm R1 via short read-only ADB props; always disconnects."""
    serial = f"{ip}:5555"
    try:
        run_cmd([ADB_BIN, "connect", serial], check=False, timeout=adb_timeout)
        dev_out = run_cmd([ADB_BIN, "devices"], check=False, timeout=adb_timeout).stdout or ""
        if not re.search(rf"^{re.escape(serial)}\s+device\b", dev_out, re.MULTILINE):
            return (False, arp_mac or "", "")
        # Android 5.1.1 (mksh + toolbox) on stock R1 has NO `printf` binary; use pure `echo`.
        probe_cmd = (
            'echo "M=$(getprop ro.product.model)"; '
            'echo "F=$(getprop ro.product.manufacturer)"; '
            'echo "S=$(getprop ro.build.version.sdk)"; '
            'echo "W=$(cat /sys/class/net/wlan0/address 2>/dev/null)"'
        )
        res = run_cmd([ADB_BIN, "-s", serial, "shell", probe_cmd], check=False, timeout=adb_timeout)
        if res.returncode != 0:
            return (False, arp_mac or "", "")
        out = res.stdout or ""
        vals = {}
        for line in out.splitlines():
            if "=" in line:
                k, v = line.split("=", 1)
                vals[k.strip()] = v.strip()
        model = vals.get("M", "")
        mfg = vals.get("F", "")
        sdk = vals.get("S", "")
        wlan_mac = parse_wlan_mac(vals.get("W", "")) or ""
        ok = is_phicomm_r1_fingerprint(
            model,
            mfg,
            sdk,
            wlan0_mac=wlan_mac,
            arp_mac=arp_mac,
            require_sdk_22=True,
        )
        return (ok, wlan_mac or arp_mac or "", model)
    except Exception:
        return (False, arp_mac or "", "")
    finally:
        try:
            run_cmd([ADB_BIN, "disconnect", serial], check=False, timeout=3)
        except Exception:
            pass


def _read_arp_stdout():
    try:
        return run_cmd(["arp", "-a"], check=False, timeout=10).stdout or ""
    except Exception:
        return ""


def discover_r1_ips(
    subnet=None,
    allow_scan=True,
    max_workers=COLD_SCAN_DEFAULT_WORKERS,
    host_timeout=COLD_SCAN_HOST_TIMEOUT_S,
    scan_budget_s=COLD_SCAN_BUDGET_S,
    arp_reader=None,
    iface_lister=None,
    tcp_probe=None,
    candidate_verifier=None,
):
    """Discover Phicomm R1 on LAN: warm ARP OUI fast path + bounded cold-ARP /24 fallback."""
    read_arp = arp_reader or _read_arp_stdout
    probe = tcp_probe or (lambda ip, timeout: _tcp_open(ip, 5555, timeout=timeout))
    verify = candidate_verifier or (lambda ip, mac: verify_r1_adb_candidate(ip, arp_mac=mac))

    # 1. Warm ARP fast path (skipped only when user explicitly asks to scan a specific --subnet)
    candidates = []
    if not subnet:
        try:
            out = read_arp()
            for ip, mac_norm in parse_arp_table_phicomm(out):
                if probe(ip, 1.0):
                    candidates.append((ip, mac_norm))
        except Exception:
            pass
        if candidates or not allow_scan:
            return candidates

    if not allow_scan:
        return candidates

    # 2. Cold ARP fallback: bounded concurrent TCP :5555 probe on valid local LAN /24 subnet(s)
    iface_ips, default_ip = (
        iface_lister() if iface_lister is not None else list_local_iface_ipv4s()
    )
    prefixes = select_scan_subnets(iface_ips, explicit_subnet=subnet, default_ip=default_ip)
    if not prefixes:
        return candidates

    local_ips = {ip for _, ip in (iface_ips or ())}
    if default_ip:
        local_ips.add(default_ip)

    deadline = time.monotonic() + max(0.2, float(scan_budget_s))
    open_ips = []
    seen_open = set()
    for prefix in prefixes:
        if time.monotonic() >= deadline:
            break
        hits = scan_subnet_adb_ports(
            prefix,
            exclude_ips=local_ips,
            max_workers=max_workers,
            host_timeout=host_timeout,
            deadline_monotonic=deadline,
            probe_fn=probe,
        )
        for ip in hits:
            if ip not in seen_open:
                seen_open.add(ip)
                open_ips.append(ip)

    if not open_ips:
        return candidates

    # Re-read ARP table after TCP probes populated kernel neighbor entries
    refreshed_arp = parse_arp_table_all(read_arp())
    for ip in open_ips:
        arp_mac = refreshed_arp.get(ip, "")
        ok, resolved_mac, _model = verify(ip, arp_mac)
        if ok:
            candidates.append((ip, resolved_mac or arp_mac or "unknown"))
    return candidates


def _tcp_open(ip, port, timeout=1.5):
    try:
        with socket.create_connection((ip, port), timeout=timeout):
            return True
    except OSError:
        return False


def connect_adb(ip):
    serial = f"{ip}:5555"
    run_cmd([ADB_BIN, "connect", serial], check=False, timeout=15)
    for _ in range(3):
        out = run_cmd([ADB_BIN, "devices"], check=True, timeout=10).stdout
        if re.search(rf"^{re.escape(serial)}\s+device\b", out, re.MULTILINE):
            return serial
        time.sleep(1.0)
        run_cmd([ADB_BIN, "connect", serial], check=False, timeout=10)
    raise RuntimeError(f"Unable to establish ADB connection to {serial}")


def find_default_universal_apk():
    script_dir = os.path.dirname(os.path.abspath(__file__))
    repo_root = os.path.dirname(script_dir)
    matches = sorted(
        glob.glob(os.path.join(repo_root, "build", "outputs", "apk", "*universal*.apk")),
        key=os.path.getmtime,
    )
    return matches[-1] if matches else None


def find_default_core_apk(repo_root=None):
    """Best-effort discovery of the core companion APK under ``build/outputs/apk/``.

    The core APK is NOT produced by this repo: it is built by the Core repo's companion
    script (``tools/build_android_core_apk.sh``) with the real naming
    ``HomeMate-Core-v<version>-android-universal.apk``. Copy that artifact under
    ``build/outputs/apk/`` for auto-discovery, or pass ``--core-apk`` explicitly.
    Primary tier matches the real companion naming (case-insensitive); a
    ``*core*.apk`` fallback keeps older layouts working. Newest mtime wins within
    a tier, primary tier always beats the fallback.
    """
    if repo_root is None:
        script_dir = os.path.dirname(os.path.abspath(__file__))
        repo_root = os.path.dirname(script_dir)
    apk_dir = os.path.join(repo_root, "build", "outputs", "apk")
    if not os.path.isdir(apk_dir):
        return None
    # Case-insensitive matching: glob is case-sensitive on POSIX even on case-insensitive
    # filesystems, and the companion build capitalizes HomeMate-Core.
    primary = re.compile(r"^homemate-core-.*android.*universal.*\.apk$", re.IGNORECASE)
    fallback = re.compile(r"core", re.IGNORECASE)
    primary_hits, fallback_hits = [], []
    for name in os.listdir(apk_dir):
        if not name.lower().endswith(".apk"):
            continue
        path = os.path.join(apk_dir, name)
        if not os.path.isfile(path):
            continue
        if primary.match(name):
            primary_hits.append(path)
        elif fallback.search(name):
            fallback_hits.append(path)
    for hits in (primary_hits, fallback_hits):
        if hits:
            return max(hits, key=os.path.getmtime)
    return None


# --- Pure helpers for the first-install flow (all offline-testable via --self-test) --------


def sha256_file(path, chunk_bytes=1024 * 1024):
    """Chunked SHA-256 of a local file (hex digest) — computed once, verified on device."""
    digest = hashlib.sha256()
    with open(path, "rb") as fh:
        while True:
            chunk = fh.read(chunk_bytes)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def parse_df_size_token_bytes(token):
    """Pure: one df size-column token -> bytes, or None when non-numeric (fail-closed).

    Bare integers are df's native 1K-block units (multiplied by 1024). K/M/G/T suffixes
    (case-insensitive, decimal point allowed, e.g. ``728.7M``) are binary multiples
    (2^10/2^20/2^30/2^40), matching toolbox df's 1024-based scaling on Android 5.1.
    """
    text = (token or "").strip()
    if not text:
        return None
    m = re.fullmatch(r"(\d+(?:\.\d+)?)([KkMmGgTt]?)", text)
    if not m:
        return None
    value = float(m.group(1))
    suffix = m.group(2).lower()
    if not suffix:
        return int(round(value * 1024))
    return int(round(value * (1024 ** {"k": 1, "m": 2, "g": 3, "t": 4}[suffix])))


def parse_df_free_bytes(df_output, mount="/data"):
    """Pure: parse `df <mount>` output and return FREE SPACE IN BYTES, or None (fail-closed).

    Handles the two output shapes seen on real devices:
    - coreutils/GNU 6-column: header ``Filesystem 1K-blocks Used Available Use% Mounted on``;
      the DATA row ends with the mount path and free is the 3rd token from the end
      (bare integers, 1K blocks).
    - Android 5.1 toolbox 5-column (verified verbatim on a Phicomm R1):
      header ``Filesystem Size Used Free Blksize``; the data row STARTS with the mount
      path and Free is the 4th token, usually suffixed (``988.0M  259.4M  728.7M  4096``).
      A bare Free token there is still read as KiB (toolbox's 1K base).
    Any line whose free token is non-numeric, or an unrecognized shape, returns None so
    the free-space gate refuses (never installs on unreadable input).
    """
    for line in (df_output or "").splitlines():
        fields = line.split()
        if not fields or fields[0] == "Filesystem":
            continue  # header row: shape is identified from the data row itself
        if len(fields) >= 6 and fields[-1] == mount:
            # coreutils-style row: Filesystem 1K-blocks Used Available Use% <mount>
            free_bytes = parse_df_size_token_bytes(fields[-3])
            if free_bytes is None:
                return None
            return free_bytes
        if fields[0] == mount and len(fields) in (4, 5):
            # toolbox-style row: <mount> Size Used Free [Blksize]
            free_bytes = parse_df_size_token_bytes(fields[3])
            if free_bytes is None:
                return None
            return free_bytes
    return None


def check_data_free_space(df_output, apk_sizes_bytes, headroom_bytes=DF_HEADROOM_BYTES,
                          multiplier=DF_SIZE_MULTIPLIER):
    """Pure: refuse when `df /data` free space < multiplier x largest apk + fixed headroom.

    Returns ``(ok, free_bytes_or_None, needed_bytes)``; unreadable df output always refuses.
    """
    needed = multiplier * max(apk_sizes_bytes or [0]) + headroom_bytes
    free = parse_df_free_bytes(df_output)
    if free is None:
        return (False, None, needed)
    return (free >= needed, free, needed)


def parse_pm_rc(rc_text):
    """Pure: detached `pm install` result file content -> int exit code, or None when absent."""
    text = (rc_text or "").strip()
    if not text:
        return None
    try:
        return int(text)
    except ValueError:
        return None


def decide_install_action(marker_present, rc_content, force_install=False):
    """Pure: the marker/rc idempotency state machine for one package.

    Returns ``(action, previous_rc)`` with action one of:
    - ``"fresh"``: no marker, no rc — safe to start a new detached install.
    - ``"adopt_in_flight"``: marker present but no rc — a previous run's `pm install` may
      still be running; NEVER launch a second `pm install -r` (dex2oat collision risk),
      only poll the existing result file. (--force-install overrides: the in-flight state
      is assumed dead and is redone from scratch.)
    - ``"skip_done"``: rc exists with 0 — already installed this cycle; never re-install.
    - ``"refused_failed"``: rc exists non-zero — a previous install FAILED; re-installing
      requires an explicit --force-install.
    - ``"force_redo"``: --force-install given; wipe state and install again.
    """
    rc_raw = (rc_content or "").strip()
    if rc_raw:
        rc = parse_pm_rc(rc_raw)
        if force_install:
            return ("force_redo", rc)
        if rc is None:
            # Result file exists but is unreadable garbage: never blind re-install over it.
            return ("refused_failed", None)
        return ("skip_done", rc) if rc == 0 else ("refused_failed", rc)
    if marker_present:
        return ("force_redo", None) if force_install else ("adopt_in_flight", None)
    return ("fresh", None)


def build_detach_wrapper(inner, out_file, rc_file):
    """Pure: wrap a device command so it survives the adb session and records its exit code.

    The launcher adb call returns immediately; results land in files the script polls with
    short-lived adb calls. HUP is trapped and stdio is detached, so a mid-flight session
    drop ("error: closed" / "waiting for device") cannot kill the device-side work.
    """
    return (
        f"trap '' HUP; ( {inner} > {out_file} 2>&1; echo $? > {rc_file} ) "
        f"</dev/null >/dev/null 2>&1 &"
    )


def build_detached_pm_install_cmd(apk_path, out_base):
    """Pure: the exact detached `pm install -r` launcher line for one package."""
    inner = (
        "CLASSPATH=/system/framework/pm.jar app_process /system/bin "
        f"com.android.commands.pm.Pm install -r {shlex.quote(apk_path)}"
    )
    return build_detach_wrapper(inner, f"{out_base}.out", f"{out_base}.rc")


def build_detached_downloader_cmd(url, out_apk, expected_sha256, out_base):
    """Pure: the exact detached downloader launcher line for one APK.

    The downloader writes ``<out_apk>.rc`` ("OK" / "FAIL:<reason>") itself; the shell exit
    file (``<out_base>.exit``) additionally catches launcher-level crashes where the
    downloader never ran at all.
    """
    inner = (
        f"CLASSPATH={DEX_REMOTE} app_process /system/bin {DOWNLOADER_CLASS} "
        f"{shlex.quote(url)} {shlex.quote(out_apk)} {shlex.quote(expected_sha256)}"
    )
    return build_detach_wrapper(inner, f"{out_base}.out", f"{out_base}.exit")


def build_install_snapshot_cmd():
    """Pure: one short `;`-joined adb shell command that snapshots all marker/rc state."""
    core = APK_PLAN["core"]
    gateway = APK_PLAN["gateway"]
    return (
        f'echo "@MC@$([ -f {core["marker"]} ] && echo Y || echo N)"; '
        f'echo "@RC@$(cat {core["out_base"]}.rc 2>/dev/null)"; '
        f'echo "@MG@$([ -f {gateway["marker"]} ] && echo Y || echo N)"; '
        f'echo "@RG@$(cat {gateway["out_base"]}.rc 2>/dev/null)"'
    )


def parse_tagged_shell_output(text, tags):
    """Pure: parse ``@TAG@<payload>`` sections from one joined shell call.

    Returns ``{tag: payload_or_None}`` where payload ``""`` means the tag printed empty
    (file absent for `cat` probes) and ``None`` means the tag never appeared.
    """
    result = {}
    current = None
    buf = []
    for line in (text or "").splitlines():
        stripped = line.strip()
        matched = None
        for tag in tags:
            if stripped.startswith(f"@{tag}@"):
                matched = tag
                break
        if matched:
            if current is not None:
                result[current] = "\n".join(buf)
            current = matched
            rest = stripped[len(f"@{matched}@"):]
            buf = [rest] if rest else []
        elif current is not None:
            buf.append(line)
    if current is not None:
        result[current] = "\n".join(buf)
    for tag in tags:
        result.setdefault(tag, None)
    return result


def parse_install_snapshot(text):
    """Pure: snapshot command output -> per-package ``{"marker": bool, "rc": str|None}``."""
    tagged = parse_tagged_shell_output(text, ("MC", "RC", "MG", "RG"))
    return {
        "core": {
            "marker": tagged.get("MC") == "Y",
            "rc": (tagged.get("RC") or "").strip() or None,
        },
        "gateway": {
            "marker": tagged.get("MG") == "Y",
            "rc": (tagged.get("RG") or "").strip() or None,
        },
    }


def parse_ls_size_bytes(ls_output):
    """Pure: file size in bytes from toolbox `ls -l` long-format output, or None (fail-closed).

    Tool layout (verified verbatim on a Phicomm R1, including the trailing \\r that
    adb shell on old devices appends): ``-rw-rw-rw- shell shell 5896 2026-12-05 11:37 hm-dl.dex``.
    A long-format line is perms, uid, gid, SIZE, date, time, name — the size is the 4th
    whitespace-separated field (index 3) of a line whose permission string starts with ``-``;
    CRLF is normalized before parsing. Error text (``/system/bin/sh: wc: not found`` etc.),
    bare numbers, and directory entries never parse — callers fall back or refuse.
    """
    for raw_line in (ls_output or "").replace("\r\n", "\n").replace("\r", "\n").splitlines():
        fields = raw_line.split()
        if len(fields) >= 6 and fields[0].startswith("-") and fields[3].isdigit():
            return int(fields[3])
    return None


def build_progress_probe_cmd(apk_path, apk_rc, exit_file):
    """Pure: one short shell call probing download progress (rc, launcher exit, byte size).

    Sizes come from `ls -l` — `wc` does not exist on the stock R1 userland (field-verified
    2026-12-05), while `ls` is present on every Android userland.
    """
    return (
        f'echo "@RC@$(cat {apk_rc} 2>/dev/null)"; '
        f'echo "@EX@$(cat {exit_file} 2>/dev/null)"; '
        f'echo "@SZ@$(ls -l {apk_path} 2>/dev/null)"'
    )


def parse_progress_probe(text):
    """Pure: probe output -> ``{"rc": str|None, "exit": str|None, "size": int|None}``."""
    tagged = parse_tagged_shell_output(text, ("RC", "EX", "SZ"))
    return {
        "rc": (tagged.get("RC") or "").strip() or None,
        "exit": (tagged.get("EX") or "").strip() or None,
        "size": parse_ls_size_bytes(tagged.get("SZ")),
    }


def read_remote_size_bytes(serial, path):
    """Remote file size via short-call `ls -l` (wc is absent on stock Android 5.1 userland).

    Returns None when the file is missing or the output is unparseable — callers decide
    whether that is fatal (dex verify, adopt) or cosmetic (download progress).
    """
    out = adb_shell(serial, f"ls -l {shlex.quote(path)} 2>/dev/null", check=False, timeout=20)
    return parse_ls_size_bytes(out)


def parse_ls_perms(ls_output):
    """Pure: permission string from the first long-format `ls -l` line, or None (fail-closed)."""
    for raw_line in (ls_output or "").replace("\r\n", "\n").replace("\r", "\n").splitlines():
        fields = raw_line.split()
        if len(fields) >= 6 and fields[0][:1] in ("-", "l"):
            return fields[0]
    return None


def ls_perms_allow_pm_read(perms):
    """Pure: is this `ls -l` permission string readable by PackageManagerService?

    Field failure 2026-12-05: the downloader DEX staged the apk as ``-rw-------`` (0600,
    shell-owned). `pm install` via app_process is a shell->system RPC — PMS runs as SYSTEM
    uid and its parse step died on DAC (system cannot read a shell-owned 0600 file), with
    the misleading `Failure [INSTALL_FAILED_INVALID_APK]`; after `chmod 644` the EXACT
    same detached pm command returned Success. Minimum accepted mode is therefore
    ``-rw-r--r--`` (0644) or more permissive: owner, group AND other read bits must all
    be set. 0600 is rejected; directories and non-file entries are rejected.
    """
    if not perms or len(perms) < 10 or perms[0] != "-":
        return False
    return perms[1] == "r" and perms[4] == "r" and perms[7] == "r"


def ensure_remote_pm_readable(serial, path, label):
    """chmod 644 a staged file and VERIFY the mode via `ls -l` before pm touches it.

    Raises loudly when the chmod failed or the mode is still not pm-readable — never let
    a DAC-bound dispatch burn an install attempt (dex2oat + result-file state).
    """
    adb_shell(serial, f"chmod 644 {shlex.quote(path)}", check=False, timeout=20)
    perms = parse_ls_perms(
        adb_shell(serial, f"ls -l {shlex.quote(path)} 2>/dev/null", check=False, timeout=20))
    if not ls_perms_allow_pm_read(perms):
        raise RuntimeError(
            f"{label} {path} is not pm-readable after chmod 644 (mode={perms or 'unparseable'}). "
            "PackageManagerService reads the staged file as SYSTEM uid; a 0600 file fails DAC "
            "with INSTALL_FAILED_INVALID_APK. Re-run with --keep-on-failure for diagnosis."
        )
    print(f"[MODE] {label} staged pm-readable: {perms} ({path})")


def parse_ps_line(ps_output, *needles):
    """Pure: first `ps` line (CRLF-normalized) containing ALL needles, or None.

    Used instead of `ps | grep ...` for NEW call sites: grep is not part of pure toolbox
    on Android 5.1, while plain `ps` output is parsed host-side.
    """
    for raw_line in (ps_output or "").replace("\r\n", "\n").replace("\r", "\n").splitlines():
        line = raw_line.strip()
        if line and all(needle in line for needle in needles):
            return line
    return None


def find_core_process_line(ps_output):
    """Pure: the libhmcore.so child of the core app in `ps` output, or None.

    A freshly installed (stopped-state) core only runs after an explicit `am start`; the
    core counts as RUNNING when ps shows its native child, e.g.::

        u0_a46  3121  289  1058428 48032 ffffffff 400c1a6c S \
            /data/app/homes.mymate.core-1/lib/arm/libhmcore.so
    """
    return parse_ps_line(ps_output, "libhmcore.so", "homes.mymate.core")


def start_core_activity(serial):
    """Start the core companion activity once.

    Field failure 2026-12-05: freshly installed apps sit in Android's STOPPED state and
    do not receive broadcasts, so without an explicit `am start` the freshly installed
    core never runs and the device sat with a dead core. `am start` from adb shell also
    clears the stopped state.
    """
    out = adb_shell(serial, f"am start -n {PKG_CORE}/.CoreMainActivity",
                    check=False, timeout=30)
    print(f"[CORE] am start -n {PKG_CORE}/.CoreMainActivity -> {out or 'fired'}")


def poll_device_processes(serial, core_installed, timeout_s=20, poll_interval=2.0):
    """Poll plain `ps` (short calls) for the post-install process gates.

    Returns ``(gateway_line, core_line)``; either may be None on timeout. When the core
    package is installed, the core's am start is re-fired at the halfway point if it has
    not appeared yet (mirrors the hand-fired double start that fixed the field failure).
    """
    deadline = time.time() + timeout_s
    refired = False
    gateway_line = None
    core_line = None
    while True:
        ps_out = adb_shell(serial, "ps", check=False, timeout=25)
        if gateway_line is None:
            gateway_line = parse_ps_line(ps_out, PKG_GATEWAY)
        if core_installed and core_line is None:
            core_line = find_core_process_line(ps_out)
        if gateway_line and (core_line or not core_installed):
            return (gateway_line, core_line)
        if time.time() >= deadline:
            return (gateway_line, core_line)
        if core_installed and core_line is None and not refired and time.time() >= deadline - timeout_s / 2:
            start_core_activity(serial)
            refired = True
        time.sleep(poll_interval)


def build_pm_probe_cmd(rc_file, out_file):
    """Pure: one short shell call probing a detached pm install (rc + output excerpt)."""
    return (
        f'echo "@RC@$(cat {rc_file} 2>/dev/null)"; '
        f'echo "@OUT@$(cat {out_file} 2>/dev/null)"'
    )


def parse_pm_probe(text):
    """Pure: pm probe output -> ``{"rc": str|None, "out": str}``."""
    tagged = parse_tagged_shell_output(text, ("RC", "OUT"))
    return {
        "rc": (tagged.get("RC") or "").strip() or None,
        "out": tagged.get("OUT") or "",
    }


def parse_dumpsys_version(dumpsys_output):
    """Pure: first ``versionName=...`` in `dumpsys package` output, or None."""
    m = re.search(r"\bversionName=([^\s]+)", dumpsys_output or "")
    return m.group(1) if m else None


def parse_dumpsys_enabled(dumpsys_output):
    """Pure: first ``enabled=...`` token in `dumpsys package` output, or None."""
    m = re.search(r"\benabled=(\d+)", dumpsys_output or "")
    return m.group(1) if m else None


CLASH_FAKE_IP_CIDR = "198.18.0.0/15"  # Clash/Mihomo TUN fake-ip benchmark range (RFC 2544)


def _ipv4_int(ip_text):
    """Pure: IPv4 dotted-quad -> unsigned int, or None when not a valid IPv4."""
    parts = str(ip_text or "").strip().split(".")
    if len(parts) != 4:
        return None
    try:
        octets = [int(p) for p in parts]
    except ValueError:
        return None
    if any(o < 0 or o > 255 for o in octets):
        return None
    return (octets[0] << 24) | (octets[1] << 16) | (octets[2] << 8) | octets[3]


def _ipv4_in_cidr(ip_text, cidr):
    """Pure: whether ``ip_text`` falls inside ``cidr`` (e.g. ``198.18.0.0/15``)."""
    if "/" not in cidr:
        return False
    net_text, bits_text = cidr.split("/", 1)
    ip_int = _ipv4_int(ip_text)
    net_int = _ipv4_int(net_text)
    try:
        bits = int(bits_text)
    except ValueError:
        return False
    if ip_int is None or net_int is None or not 0 <= bits <= 32:
        return False
    mask = (0xFFFFFFFF << (32 - bits)) & 0xFFFFFFFF if bits else 0
    return (ip_int & mask) == (net_int & mask)


def _is_private_ipv4(ip_text):
    """Pure: RFC1918 private unicast (10/8, 172.16/12, 192.168/16)."""
    ip_int = _ipv4_int(ip_text)
    if ip_int is None:
        return False
    return ((ip_int >> 24) == 10
            or (ip_int >> 20) == 0xAC1  # 172.16.0.0/12
            or (ip_int >> 16) == 0xC0A8)  # 192.168.0.0/16


def _is_banned_lan_ip(ip_text):
    """Pure: addresses the APK download server must NEVER bind or advertise.

    Loopback (127/8) is unreachable from the device; link-local (169.254/16) is not a
    routed interface; 198.18.0.0/15 is the Clash/Mihomo TUN fake-ip benchmark range that
    intercepts connections and returns RemoteDisconnected/502 (field failure
    2026-12-05: the heuristic picked the utun fake address 198.18.0.1 over the real en0
    192.168.9.27).
    """
    ip_int = _ipv4_int(ip_text)
    if ip_int is None:
        return True
    if (ip_int >> 24) == 127 or (ip_int >> 16) == 0xA9FE:  # 127/8, 169.254/16
        return True
    if _ipv4_in_cidr(ip_text, CLASH_FAKE_IP_CIDR):
        return True
    return False


def parse_ifconfig_iface_ipv4s(out):
    """Extract ``(iface_name, ipv4)`` pairs from POSIX ``ifconfig -a`` output."""
    pairs = []
    if not out:
        return pairs
    current_iface = ""
    for line in out.splitlines():
        iface_match = re.match(r"^([A-Za-z0-9_.-]+)(?::\s|\s+Link\b)", line)
        if iface_match:
            current_iface = iface_match.group(1)
            continue
        inet_match = re.search(r"\binet (?:addr:)?(\d+\.\d+\.\d+\.\d+)\b", line)
        if inet_match and current_iface:
            pairs.append((current_iface, inet_match.group(1)))
    return pairs


def parse_ip_addr_iface_ipv4s(out):
    """Extract ``(iface_name, ipv4)`` pairs from Linux ``ip -o -4 addr show`` output."""
    pairs = []
    if not out:
        return pairs
    for line in out.splitlines():
        m = re.match(r"^\d+:\s+([A-Za-z0-9_.@-]+)\s+inet\s+(\d+\.\d+\.\d+\.\d+)/\d+", line.strip())
        if m:
            pairs.append((m.group(1), m.group(2)))
    return pairs


def parse_ipconfig_iface_ipv4s(out):
    """Extract ``(adapter_name, ipv4)`` pairs from Windows ``ipconfig`` output (EN & ZH)."""
    pairs = []
    if not out:
        return pairs
    current_adapter = ""
    for line in out.splitlines():
        stripped = line.strip()
        if not stripped:
            continue
        if not line[0].isspace() and stripped.endswith(":"):
            current_adapter = stripped.rstrip(":")
            continue
        if re.search(r"(?:IPv4|IP Address|IPv4\s*地址)", line, re.IGNORECASE):
            m = re.search(r"(\d{1,3}(?:\.\d{1,3}){3})", line)
            if m:
                pairs.append((current_adapter or "unknown", m.group(1)))
    return pairs


def parse_ifconfig_ipv4s(out):
    """Extract IPv4 addresses of non-utun interfaces from POSIX ``ifconfig -a`` output."""
    return [ip for iface, ip in parse_ifconfig_iface_ipv4s(out) if not iface.startswith("utun")]


def parse_ipconfig_ipv4s(out):
    """Extract IPv4 addresses from Windows ``ipconfig`` output (English & Chinese locales)."""
    return [ip for _, ip in parse_ipconfig_iface_ipv4s(out)]


def list_local_iface_ipv4s():
    """Enumerate ``([(iface_name, ipv4), ...], default_route_ip)`` for cold-ARP subnet selection."""
    default_ip = None
    probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        probe.connect(("8.8.8.8", 80))
        ip = probe.getsockname()[0]
        if ip:
            default_ip = ip
    except OSError:
        pass
    finally:
        probe.close()

    pairs = []
    if os.name == "nt":
        try:
            out = run_cmd(["ipconfig"], check=False, timeout=10).stdout or ""
            pairs.extend(parse_ipconfig_iface_ipv4s(out))
        except Exception:
            pass
    else:
        try:
            out = run_cmd(["ifconfig", "-a"], check=False, timeout=10).stdout or ""
            pairs.extend(parse_ifconfig_iface_ipv4s(out))
        except Exception:
            pass
        if not pairs:
            try:
                out = run_cmd(["ip", "-o", "-4", "addr", "show"], check=False, timeout=10).stdout or ""
                pairs.extend(parse_ip_addr_iface_ipv4s(out))
            except Exception:
                pass
    return pairs, default_ip


def list_local_ipv4s(target_ip=None):
    """Best-effort enumeration of this host's dialable local IPv4 addresses, in preference
    order. Injectable via ``pick_lan_ip(candidates=...)`` for tests.

    1. UDP-connect routing probe toward the TARGET device (no packets are sent): the
       kernel picks the source address of the route that would reach it. Under Clash TUN
       this can be the fake address (198.18.0.1) — callers filter banned addresses.
    2. POSIX ``ifconfig -a`` (non-utun NICs) or Windows ``ipconfig`` IPv4 addresses.
    3. ``socket.getaddrinfo(hostname, ...)`` fallback when neither CLI tool is available.
    De-duplicated; empty when nothing can be learned (offline sandbox).
    """
    result = []
    probe_target = target_ip or "8.8.8.8"
    probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        probe.connect((probe_target, 80))
        ip = probe.getsockname()[0]
        if ip:
            result.append(ip)
    except OSError:
        pass
    finally:
        probe.close()
    if os.name == "nt":
        try:
            out = run_cmd(["ipconfig"], check=False, timeout=10).stdout or ""
            result.extend(parse_ipconfig_ipv4s(out))
        except Exception:
            pass
    else:
        try:
            out = run_cmd(["ifconfig", "-a"], check=False, timeout=10).stdout or ""
            result.extend(parse_ifconfig_ipv4s(out))
        except Exception:
            pass
    try:
        for fam, _, _, _, sockaddr in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            if fam == socket.AF_INET and sockaddr and sockaddr[0]:
                result.append(sockaddr[0])
    except Exception:
        pass
    seen = set()
    deduped = []
    for ip in result:
        if ip not in seen:
            seen.add(ip)
            deduped.append(ip)
    return deduped


def pick_lan_ip(target_ip=None, candidates=None):
    """Deterministically pick the LAN IP of this Mac that the target device can reach.

    The script always knows the device IP (--ip / ARP discovery), so the choice is made
    by ROUTE, not heuristic:

    1. Among the injected/enumerated candidates, drop banned addresses (loopback 127/8,
       link-local 169.254/16, and the Clash TUN fake range 198.18.0.0/15 — never returned,
       never silently bound).
    2. Prefer a candidate in the target device's /24 subnet — provably an interface that
       can reach the device.
    3. Else prefer RFC1918 private addresses (previous behaviour, minus the fake range).
    4. If every candidate is banned, RAISE with a clear error (no dialable interface) —
       binding the Clash fake address would fail the device download with
       RemoteDisconnected/502.
    5. No candidates at all (offline sandbox) falls back to 127.0.0.1, which the caller
       flags loudly and the HTTP preflight fails fast on.
    """
    ips = list(candidates) if candidates is not None else list_local_ipv4s(target_ip)
    usable = [ip for ip in ips if not _is_banned_lan_ip(ip)]
    if target_ip:
        target_int = _ipv4_int(target_ip)
        if target_int is not None:
            mask = 0xFFFFFF00  # /24
            same_subnet = [ip for ip in usable
                           if _ipv4_int(ip) is not None
                           and (_ipv4_int(ip) & mask) == (target_int & mask)]
            if same_subnet:
                return same_subnet[0]
    private = [ip for ip in usable if _is_private_ipv4(ip)]
    if private:
        return private[0]
    if usable:
        return usable[0]
    if ips:
        # Every discovered address is banned (e.g. only the Clash TUN fake-ip 198.18.0.1):
        # refuse loudly instead of binding an address the device can never reach.
        raise RuntimeError(
            f"No dialable LAN interface for the APK download server: found only "
            f"{', '.join(ips)} — {CLASH_FAKE_IP_CIDR} is the Clash TUN fake-ip range and "
            "loopback/link-local are unreachable from the device. Disable TUN/fake-ip "
            "mode (or connect this Mac to the device's subnet) and re-run."
        )
    return "127.0.0.1"


class _QuietHandler(http.server.SimpleHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass


def start_apk_server(host_ip, port, files):
    """Serve APK copies over a short-lived local HTTP server; device pulls instead of adb push.

    ``files`` is ``[(url_name, local_path)]``. Returns ``(server, url_base, tmp_dir)``.
    The server runs ``serve_forever`` on a daemon thread; ``stop_apk_server`` joins it.
    """
    tmp_dir = tempfile.mkdtemp(prefix="hm-provision-apks-")
    for url_name, local_path in files:
        target = os.path.join(tmp_dir, url_name)
        try:
            os.link(local_path, target)  # same-filesystem hard link: zero-copy staging
        except OSError:
            shutil.copy2(local_path, target)
    handler = functools.partial(_QuietHandler, directory=tmp_dir)
    server = http.server.ThreadingHTTPServer((host_ip, port), handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    bound_port = server.server_address[1]
    url_base = f"http://{host_ip}:{bound_port}"
    return (server, url_base, tmp_dir)


def stop_apk_server(server, tmp_dir):
    if server is not None:
        try:
            server.shutdown()
            server.server_close()
        except Exception:
            pass
    if tmp_dir:
        shutil.rmtree(tmp_dir, ignore_errors=True)


def http_get_noproxy(url, timeout_s=10):
    """GET without honoring proxy env vars (the device-facing preflight must be direct)."""
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with opener.open(url, timeout=timeout_s) as resp:
        return resp.read()


# --- Device-side steps (short-lived adb calls only) ---------------------------------------


def read_install_state(serial):
    """Snapshot marker/rc state for both packages with ONE short adb shell call."""
    out = adb_shell(serial, build_install_snapshot_cmd(), check=False, timeout=30)
    return parse_install_snapshot(out)


def force_stop_packages(serial):
    """Owner-mandated pre-install hygiene: force-stop BOTH packages.

    Both packages get replaced by this run; force-stopping them frees their RAM on the
    512 MB R1 (dex2oat + the pm framework load spike during `pm install`) and guarantees
    no stale gateway process survives the swap.
    """
    for pkg in (PKG_GATEWAY, PKG_CORE):
        out = adb_shell(serial, f"am force-stop {pkg}", check=False, timeout=20)
        print(f"[HYGIENE] am force-stop {pkg} -> {out or 'done'}")


def build_stale_artifact_paths(adopted_keys):
    """Pure: device paths wiped by pre-install hygiene, EXCEPT packages adopted in-flight
    (their apk/marker/rc/out are live evidence and must survive untouched)."""
    paths = []
    for key in INSTALL_ORDER:
        plan = APK_PLAN[key]
        if key in adopted_keys:
            continue
        paths += [
            plan["remote_apk"], plan["remote_apk"] + ".part", plan["remote_apk"] + ".rc",
            plan["marker"], plan["out_base"] + ".out", plan["out_base"] + ".rc",
            plan["dl_base"] + ".out", plan["dl_base"] + ".exit",
        ]
    paths.append(DEX_REMOTE)  # re-pushed fresh every run
    return paths


def preinstall_hygiene(serial, adopted_keys):
    """Owner-mandated pre-install hygiene: wipe stale artifacts without destroying
    evidence for packages adopted as in-flight."""
    print("[HYGIENE] Wiping stale /data/local/tmp push leftovers and old hm-ota state...")
    adb_shell(serial, "rm -f /data/local/tmp/*.apk /data/local/tmp/*.part", check=False, timeout=30)
    remove = ["rm -f"] + build_stale_artifact_paths(set(adopted_keys))
    adb_shell(serial, " ".join(remove), check=False, timeout=30)
    adb_shell(serial, f"mkdir -p {OTA_DIR}", check=False, timeout=15)


def check_device_free_space(serial, apk_paths):
    """Refuse to start when `df /data` free space < 2x largest apk + 256 MiB headroom."""
    df_out = adb_shell(serial, "df /data", check=False, timeout=30)
    sizes = [os.path.getsize(path) for path in apk_paths]
    ok, free, needed = check_data_free_space(df_out, sizes)
    free_txt = f"{free / (1024 * 1024):.1f} MiB" if free is not None else "unknown"
    print(f"[SPACE] df /data free={free_txt}, required={needed / (1024 * 1024):.1f} MiB "
          f"(2 x largest apk {max(sizes) / (1024 * 1024):.1f} MiB + "
          f"{DF_HEADROOM_BYTES / (1024 * 1024):.0f} MiB headroom)")
    if not ok:
        raise RuntimeError(
            "Not enough free space on /data for the incoming APKs "
            f"(free={free_txt}, need >= {needed / (1024 * 1024):.1f} MiB). "
            "Free space (e.g. remove old /data/local/tmp/*.apk) and re-run."
        )


def reconnect_fresh(serial):
    """Owner-mandated: drop the long-lived adb session and reconnect before heavy steps."""
    ip = serial.split(":", 1)[0]
    print("[ADB] Reconnecting a fresh adb session before the heavy steps...")
    run_cmd([ADB_BIN, "disconnect", serial], check=False, timeout=10)
    time.sleep(1.0)
    connect_adb(ip)


def push_downloader_dex(serial, dex_local):
    """Push ONLY the tiny downloader DEX (small pushes are reliable on this device)."""
    print(f"[DEX] Pushing downloader dex ({os.path.getsize(dex_local):,} bytes)...")
    adb(serial, "push", dex_local, DEX_REMOTE, timeout=120)
    remote_size = read_remote_size_bytes(serial, DEX_REMOTE)
    if remote_size != os.path.getsize(dex_local):
        raise RuntimeError(
            f"Downloader dex push verification failed: local={os.path.getsize(dex_local)} "
            f"remote={remote_size}. Re-run the provisioning script."
        )
    # chmod 644 the DEX too, for uniformity: the app_process reader IS the shell user
    # (owner), so 0600 would technically suffice here — 644 removes the mode variable
    # entirely in case pm/system or a future reader inspects the dex.
    adb_shell(serial, f"chmod 644 {shlex.quote(DEX_REMOTE)}", check=False, timeout=20)


def reconnect_for_poll(serial):
    """Best-effort reconnect while a poll loop observes an adb transport failure."""
    ip = serial.split(":", 1)[0]
    run_cmd([ADB_BIN, "disconnect", serial], check=False, timeout=10)
    time.sleep(1.0)
    run_cmd([ADB_BIN, "connect", ip + ":5555"], check=False, timeout=15)
    time.sleep(2.0)


def poll_download(serial, apk_path, apk_rc, exit_file, dl_out, timeout_s, poll_interval=3.0):
    """Poll a detached downloader until ``<apk>.rc`` says OK / FAIL (short calls only)."""
    probe_cmd = build_progress_probe_cmd(apk_path, apk_rc, exit_file)
    deadline = time.time() + timeout_s
    consecutive_failures = 0
    tick = 0
    while time.time() < deadline:
        tick += 1
        proc = adb(serial, "shell", probe_cmd, check=False, timeout=25)
        if proc.returncode != 0:
            consecutive_failures += 1
            if consecutive_failures > 25:
                raise RuntimeError(
                    f"adb session lost while polling the downloader for {apk_path} "
                    f"({consecutive_failures} consecutive failures). Re-run the script — "
                    "in-flight state is adopted automatically."
                )
            reconnect_for_poll(serial)
            continue
        consecutive_failures = 0
        probe = parse_progress_probe(proc.stdout)
        if probe["rc"] is not None:
            if probe["rc"] == "OK":
                return probe
            raise RuntimeError(
                f"Device-side download FAILED: {probe['rc']} (see {dl_out} on the device; "
                "re-run with --keep-on-failure to keep diagnostics)."
            )
        if probe["exit"] is not None:
            raise RuntimeError(
                f"Downloader exited rc={probe['exit']} without writing {apk_rc} "
                f"(dex load failure? see {dl_out} on the device; re-run with --keep-on-failure)."
            )
        if tick % 5 == 0 and probe["size"] is not None:
            print(f"[DL]   ... {probe['size'] / (1024 * 1024):.1f} MB pulled so far")
        time.sleep(poll_interval)
    raise RuntimeError(
        f"Timed out after {timeout_s}s waiting for the device to download {apk_path}. "
        "Re-run the script (state is adopted, never repeated); "
        "use --install-timeout for a longer budget."
    )


def poll_pm_install(serial, out_base, timeout_s, poll_interval=3.0):
    """Poll a detached `pm install` until its `.rc` result file appears (short calls only)."""
    rc_file = f"{out_base}.rc"
    out_file = f"{out_base}.out"
    probe_cmd = build_pm_probe_cmd(rc_file, out_file)
    deadline = time.time() + timeout_s
    consecutive_failures = 0
    while time.time() < deadline:
        proc = adb(serial, "shell", probe_cmd, check=False, timeout=25)
        if proc.returncode != 0:
            consecutive_failures += 1
            if consecutive_failures > 25:
                raise RuntimeError(
                    f"adb session lost while polling {rc_file} "
                    f"({consecutive_failures} consecutive failures). Re-run the script — "
                    "in-flight installs are adopted, never re-launched."
                )
            reconnect_for_poll(serial)
            continue
        consecutive_failures = 0
        probe = parse_pm_probe(proc.stdout)
        if probe["rc"] is not None:
            rc = parse_pm_rc(probe["rc"])
            if rc == 0:
                print(f"[PM] {rc_file}: rc=0 {probe['out'].strip()[:120]}")
                return True
            excerpt = probe["out"].strip()[:400] or "(no pm output captured)"
            hint = ""
            if "INSTALL_FAILED_UPDATE_INCOMPATIBLE" in probe["out"]:
                hint = (
                    " Signing certificate mismatch: build with the matching keystore or "
                    "uninstall first via `pm uninstall` on the device."
                )
            raise RuntimeError(
                f"pm install FAILED rc={rc}: {excerpt}.{hint} "
                "Re-run with --force-install (and --keep-on-failure for diagnostics)."
            )
        time.sleep(poll_interval)
    raise RuntimeError(
        f"Timed out after {timeout_s}s waiting for the detached pm install ({rc_file}). "
        "The install may still be running on the device: re-run the script to ADOPT it "
        "(no second pm install is issued), or investigate with --keep-on-failure."
    )


def download_apk_via_device(serial, url, plan, sha256_hex, timeout_s):
    """Detached device-side HTTP pull of one APK with streaming sha256 verification."""
    apk_path = plan["remote_apk"]
    print(f"[DL] Pulling {plan['url_name']} on the device from {url} (sha256-verified)...")
    adb_shell(
        serial,
        "rm -f "
        + " ".join(shlex.quote(p) for p in (
            apk_path, apk_path + ".part", apk_path + ".rc",
            plan["dl_base"] + ".out", plan["dl_base"] + ".exit",
        )),
        check=False,
        timeout=30,
    )
    cmd = build_detached_downloader_cmd(url, apk_path, sha256_hex, plan["dl_base"])
    print(f"[DL] $ {cmd}")
    # retry=False (N1): the device may execute the launcher before adbd drops the session;
    # a retry would re-send the line and start a SECOND downloader within one run. A lost
    # launcher is safe: no <apk>.rc appears -> poll times out -> adopt / --force-install.
    adb_shell(serial, cmd, check=False, timeout=30, retry=False)
    final = poll_download(serial, apk_path, apk_path + ".rc", plan["dl_base"] + ".exit",
                          plan["dl_base"] + ".out", timeout_s)
    size_mb = (final["size"] or 0) / (1024 * 1024)
    print(f"[DL] {plan['url_name']} downloaded + sha256 verified ({size_mb:.1f} MB).")
    # Field failure 2026-12-05: the DEX writes the apk 0600 shell-owned; PMS reads it as
    # SYSTEM uid and dies on DAC with INSTALL_FAILED_INVALID_APK. chmod 644 + verify the
    # mode BEFORE dispatching pm (ls -l field 1 must be -rw-r--r-- or more permissive).
    ensure_remote_pm_readable(serial, apk_path, f"staged {plan['url_name']}")


def install_apk_detached(serial, plan, timeout_s=DEFAULT_INSTALL_TIMEOUT_S):
    """Detached `pm install -r` for one package: marker first, launch, then poll rc.

    The marker file is written BEFORE the launcher call so a mid-run restart sees the
    in-flight state and never issues a second concurrent `pm install -r`.
    """
    print(f"[PM] Installing {plan['package']} (detached; launcher returns immediately)...")
    # Re-assert pm-readability at the dispatch boundary too: idempotent for freshly
    # downloaded apks, and REQUIRED for --force-redo flows that reuse a staged apk from
    # a pre-chmod run (a 0600 restage would burn the install on DAC).
    ensure_remote_pm_readable(serial, plan["remote_apk"], f"staged {plan['package']} apk")
    adb_shell(
        serial,
        "rm -f " + " ".join(shlex.quote(p) for p in (
            plan["marker"], plan["out_base"] + ".out", plan["out_base"] + ".rc")),
        check=False,
        timeout=20,
    )
    adb_shell(serial, f"echo 0 > {plan['marker']}", check=False, timeout=15)
    cmd = build_detached_pm_install_cmd(plan["remote_apk"], plan["out_base"])
    print(f"[PM] $ {cmd}")
    # retry=False (N1): the device may execute the launcher before adbd drops the session;
    # a retry would re-send the line and start a SECOND concurrent `pm install -r` within
    # one run (dex2oat collision). A lost launcher is safe: marker exists, no rc -> the
    # poll loop adopts the in-flight state (or --force-install redoes it).
    adb_shell(serial, cmd, check=False, timeout=30, retry=False)
    return poll_pm_install(serial, plan["out_base"], timeout_s)


def read_package_info(serial, package):
    """Short-call `dumpsys package` readback: versionName + enabled token, None if absent."""
    out = adb_shell(serial, f"dumpsys package {package}", check=False, timeout=30)
    if not out or "Unable to find package" in out:
        return None
    return {
        "version": parse_dumpsys_version(out),
        "enabled": parse_dumpsys_enabled(out),
    }


def poll_package_info(serial, package, expected_version="", timeout_s=45, poll_interval=3.0):
    """Poll `dumpsys package` (short calls) until the package reports a version.

    Returns the info dict; raises when the expectation (if not "any") never matches.
    """
    deadline = time.time() + timeout_s
    last = None
    while time.time() < deadline:
        last = read_package_info(serial, package)
        if last and last["version"]:
            if expected_version and expected_version != "any" and last["version"] != expected_version:
                time.sleep(poll_interval)
                continue
            return last
        time.sleep(poll_interval)
    if last is None:
        raise RuntimeError(
            f"Verification failed: {package} is not installed on the device (dumpsys)."
        )
    raise RuntimeError(
        f"Verification failed: {package} version={last['version']} does not match the "
        f"expected version '{expected_version}'."
    )


def cleanup_remote_artifacts(serial, keep_on_failure, in_flight, ok=False):
    """Owner-mandated best-effort cleanup on ANY exit path.

    ``keep_on_failure`` keeps artifacts for diagnosis on FAILED runs only (``ok=False``);
    a successful run always cleans (N2). ``in_flight`` lists package keys whose detached
    `pm install` never reported a result — their apk/marker/out/rc MUST survive so the
    next run adopts the in-flight install instead of launching a second concurrent
    `pm install -r` (dex2oat collision risk).
    """
    if keep_on_failure and not ok:
        print("[CLEANUP] --keep-on-failure (failed run): keeping device artifacts for diagnosis:")
        print(f"[CLEANUP]   {OTA_DIR}/ (apks, pm-*.out/rc, dl-*.out/exit, markers), {DEX_REMOTE}")
        return
    if in_flight:
        keep_names = ", ".join(APK_PLAN[k]["out_base"] + ".*" for k in in_flight)
        print(f"[CLEANUP] Install still in flight for {', '.join(in_flight)}; "
              f"preserving {keep_names} so the next run adopts it (no double pm install).")
        print("[CLEANUP] Re-run the provisioning script to adopt and poll the in-flight install.")
        return
    print("[CLEANUP] Removing staged apks, result files, markers and the downloader dex...")
    adb_shell(
        serial,
        "rm -f /data/local/tmp/*.apk /data/local/tmp/*.part " + shlex.quote(DEX_REMOTE),
        check=False,
        timeout=45,
    )
    adb_shell(serial, f"rm -rf {shlex.quote(OTA_DIR)}", check=False, timeout=45)


def compute_in_flight(serial, plan_keys, decisions):
    """Best-effort: which packages still have a marker but no rc at exit time."""
    try:
        snapshot = read_install_state(serial)
    except Exception:
        # adb is already gone; conservatively treat launched/adopted installs as in flight.
        return [k for k in plan_keys if decisions.get(k) in ("fresh", "force_redo", "adopt_in_flight")]
    return [
        k for k in plan_keys
        if decisions.get(k) in ("fresh", "force_redo", "adopt_in_flight")
        and snapshot[k]["marker"]
        and snapshot[k]["rc"] is None
    ]


def run_first_install(serial, core_apk, gateway_apk, dex_local, http_port=None,
                      install_timeout=DEFAULT_INSTALL_TIMEOUT_S, force_install=False,
                      keep_on_failure=False, expect_core_version="any",
                      expect_gateway_version="any"):
    """Full hardened first-install flow: hygiene -> HTTP pull -> detached pm -> poll -> verify.

    Installs are strictly sequential (core first, then gateway), idempotent across restarts
    (marker/rc state machine), and every adb call in the poll loops is short-lived so a
    flaky session can no longer abort device-side work.
    """
    plan_keys = [k for k in INSTALL_ORDER
                 if (k == "core" and core_apk) or (k == "gateway" and gateway_apk)]
    if not plan_keys:
        raise RuntimeError("No APKs to install: pass --gateway-apk (and optionally --core-apk).")

    apk_by_key = {"core": core_apk, "gateway": gateway_apk}
    sha_by_key = {k: sha256_file(apk_by_key[k]) for k in plan_keys}

    server = None
    tmp_dir = None
    ok = False
    decisions = {}
    try:
        # 1. Idempotency snapshot BEFORE any wipe (marker/rc state machine).
        snapshot = read_install_state(serial)
        for key in plan_keys:
            state = snapshot[key]
            action, prev_rc = decide_install_action(state["marker"], state["rc"], force_install)
            decisions[key] = action
            label = {
                "fresh": "no previous install state -> fresh install",
                "adopt_in_flight": "install already IN FLIGHT from a previous attempt -> "
                                   "polling only, never re-launching",
                "skip_done": "previous install finished rc=0 -> skipping (verify version only)",
                "refused_failed": f"previous install FAILED rc={prev_rc} -> refused "
                                  "(--force-install to retry)",
                "force_redo": "--force-install -> wiping previous state and re-installing",
            }[action]
            print(f"[STATE] {APK_PLAN[key]['package']}: {label}")
        refused = [k for k in plan_keys if decisions[k] == "refused_failed"]
        if refused:
            raise RuntimeError(
                "Previous install(s) failed on the device: "
                + ", ".join(APK_PLAN[k]["package"] for k in refused)
                + ". Fix the cause, then re-run with --force-install to retry."
            )
        adopted = [k for k in plan_keys if decisions[k] == "adopt_in_flight"]

        # 2. Owner-mandated hygiene: wipe stale artifacts (keeping adopted in-flight state),
        #    then force-stop BOTH packages (both get replaced; frees RAM for the pm load).
        preinstall_hygiene(serial, set(adopted))
        force_stop_packages(serial)

        # 3. Refuse when free space is below 2x the largest incoming apk + headroom.
        check_device_free_space(serial, [apk_by_key[k] for k in plan_keys])

        # 4. Owner-mandated: fresh adb session before the heavy steps.
        reconnect_fresh(serial)

        # 5. Re-stage the tiny downloader dex (small push; verified by byte count).
        push_downloader_dex(serial, dex_local)

        # 6. Serve the APKs from this Mac; the device pulls them over HTTP.
        # The device IP is always known (serial = ip:5555): pick the local address in the
        # device's /24 deterministically (Clash TUN fake-range safe; see pick_lan_ip).
        host_ip = pick_lan_ip(target_ip=serial.split(":", 1)[0])
        print(f"[HTTP] Download-server interface selected: {host_ip}")
        if host_ip == "127.0.0.1":
            print("[WARN] Could not determine a LAN IP for this Mac; falling back to 127.0.0.1 — "
                  "the device will most likely NOT be able to reach the download server.")
        files = [(APK_PLAN[k]["url_name"], apk_by_key[k]) for k in plan_keys]
        server, url_base, tmp_dir = start_apk_server(host_ip, http_port or 0, files)
        print(f"[HTTP] Serving {len(files)} apk(s) at {url_base} (temp dir {tmp_dir})")
        # Preflight: prove the server actually serves bytes over the advertised URL.
        sample_name = files[0][0]
        head = http_get_noproxy(f"{url_base}/{sample_name}", timeout_s=10)
        if not head:
            raise RuntimeError("HTTP preflight failed: server returned no bytes.")

        # 7. Strictly sequential per package: download -> detached pm install -> poll.
        installed = []
        for key in plan_keys:
            plan = APK_PLAN[key]
            action = decisions[key]
            if action in ("fresh", "force_redo"):
                url = f"{url_base}/{plan['url_name']}"
                download_apk_via_device(serial, url, plan, sha_by_key[key], install_timeout)
                install_apk_detached(serial, plan, timeout_s=install_timeout)
            elif action == "adopt_in_flight":
                # Never re-download, never re-launch: poll the existing detached install.
                staged_size = read_remote_size_bytes(serial, plan["remote_apk"])
                if not staged_size:
                    raise RuntimeError(
                        f"{plan['package']} has an in-flight marker but its staged APK is gone "
                        f"({plan['remote_apk']}). Re-run with --force-install to redo from scratch."
                    )
                print(f"[PM] Adopting in-flight install for {plan['package']} "
                      f"(staged apk {staged_size / (1024 * 1024):.1f} MB)...")
                poll_pm_install(serial, plan["out_base"], install_timeout)
            else:  # skip_done
                print(f"[PM] {plan['package']} already installed successfully in a previous "
                      "attempt; skipping re-install (version verified below).")
            installed.append(key)

        # 8. Success definition: every staged package reports its version via dumpsys.
        print("[VERIFY] Reading back installed versions via dumpsys (short calls)...")
        versions = {}
        for key in installed:
            plan = APK_PLAN[key]
            expected = expect_core_version if key == "core" else expect_gateway_version
            info = poll_package_info(serial, plan["package"], expected_version=expected)
            versions[plan["package"]] = info
            print(f"[VERIFY]   {plan['package']}: versionName={info['version']} "
                  f"enabled={info['enabled']}")
        print("[READBACK] Final install summary:")
        for pkg, info in versions.items():
            print(f"[READBACK]   {pkg}: versionName={info['version']} enabled={info['enabled']}")
        ps_out = adb_shell(serial, "ps | grep homes.mymate.gateway", check=False)
        proc_state = "running" if ps_out else "not yet started (starts with the provision intent)"
        print(f"[READBACK]   gateway process: {proc_state}")

        ok = True
        return {
            "installed": installed,
            "versions": versions,
            "url_base": url_base,
        }
    finally:
        stop_apk_server(server, tmp_dir)
        cleanup_remote_artifacts(serial, keep_on_failure,
                                 [] if ok else compute_in_flight(serial, plan_keys, decisions),
                                 ok=ok)


# --- 1-Second ADB Bootstrap + Pure-HTTP BootInstaller Engine ------------------------------


def disconnect_adb(serial):
    """Best-effort `adb disconnect <serial>` so the host never holds R1's single-threaded adbd."""
    if not serial:
        return
    try:
        run_cmd([ADB_BIN, "disconnect", serial], check=False, timeout=10)
    except Exception:
        pass


def resolve_default_core_host(core_host, core_apk):
    """Pure: default `--core-host` to `127.0.0.1` when standalone `--core-apk` is provided."""
    clean = (core_host or "").strip()
    if clean:
        return clean
    if (core_apk or "").strip():
        return "127.0.0.1"
    return ""


def build_boot_installer_launch_cmd(base_url, manifest_url, event_url):
    """Pure: race-free detached launcher for BootInstaller on stock Android 5.1.

    `trap '' HUP` is set in the parent shell BEFORE forking (POSIX preserves SIG_IGN across
    fork/exec), double-fork reparents `app_process` away from the adbd PTY, and `sleep 1`
    prevents premature PTY teardown before exec completes.
    """
    inner = (
        f"CLASSPATH={DEX_REMOTE} app_process /system/bin {BOOT_INSTALLER_CLASS} "
        f"{shlex.quote(base_url)} {shlex.quote(manifest_url)} {shlex.quote(event_url)}"
    )
    return (
        f"trap '' HUP; ( ( {inner} >/data/local/tmp/hm-boot.log 2>&1 ) "
        f"</dev/null >/dev/null 2>&1 & ); sleep 1"
    )


def format_kv_manifest(fields):
    """Pure: serialize ordered dict of manifest fields into single-line `key=value` text."""
    lines = []
    for k, v in fields.items():
        val = "" if v is None else str(v).replace("\r", " ").replace("\n", " ")
        lines.append(f"{k}={val}")
    return "\n".join(lines) + "\n"


def parse_kv_payload(text):
    """Pure: parse `key=value` lines posted by BootInstaller."""
    out = {}
    for line in (text or "").splitlines():
        if "=" in line:
            k, v = line.split("=", 1)
            out[k.strip()] = v.strip()
    return out


def parse_http_range_header(range_header, total_size):
    """Pure: parse `Range: bytes=<start>-` into `(start, end)` inclusive, or None."""
    if not range_header or total_size <= 0:
        return None
    m = re.fullmatch(r"bytes=(\d+)-(\d*)", range_header.strip())
    if not m:
        return None
    start = int(m.group(1))
    end = int(m.group(2)) if m.group(2) else (total_size - 1)
    if start < 0 or start >= total_size or end < start:
        return None
    return (start, min(end, total_size - 1))


class BootSessionServer:
    """Short-lived LAN HTTP server driving BootInstaller (manifest + Range APKs + event sink)."""

    def __init__(self, host_ip, port, token, manifest_text, files_map, on_event=None):
        self.host_ip = host_ip
        self.token = token
        self.manifest_bytes = manifest_text.encode("utf-8")
        self.files_map = dict(files_map)  # url_name -> local_path
        self.on_event = on_event
        self.hello_event = threading.Event()
        self.done_event = threading.Event()
        self.events = []
        self.final_event = None
        self._lock = threading.Lock()
        self._server = None
        self._thread = None
        self.base_url = ""
        self.manifest_url = ""
        self.event_url = ""
        self._start(port)

    def _start(self, port):
        owner = self

        class _BootHandler(http.server.BaseHTTPRequestHandler):
            def log_message(self, fmt, *args):
                pass

            def do_GET(self):
                prefix = f"/s/{owner.token}/"
                if not self.path.startswith(prefix):
                    self.send_error(404)
                    return
                sub = self.path[len(prefix):]
                if sub == "manifest":
                    self.send_response(200)
                    self.send_header("Content-Type", "text/plain; charset=utf-8")
                    self.send_header("Content-Length", str(len(owner.manifest_bytes)))
                    self.end_headers()
                    self.wfile.write(owner.manifest_bytes)
                    return
                if sub.startswith("files/"):
                    fname = sub[len("files/"):]
                    local_path = owner.files_map.get(fname)
                    if not local_path or not os.path.isfile(local_path):
                        self.send_error(404)
                        return
                    total = os.path.getsize(local_path)
                    rng = parse_http_range_header(self.headers.get("Range"), total)
                    if rng is not None:
                        start, end = rng
                        length = end - start + 1
                        self.send_response(206)
                        self.send_header("Content-Type", "application/vnd.android.package-archive")
                        self.send_header("Accept-Ranges", "bytes")
                        self.send_header("Content-Range", f"bytes {start}-{end}/{total}")
                        self.send_header("Content-Length", str(length))
                        self.end_headers()
                        self._stream_file(local_path, start, length)
                    else:
                        self.send_response(200)
                        self.send_header("Content-Type", "application/vnd.android.package-archive")
                        self.send_header("Accept-Ranges", "bytes")
                        self.send_header("Content-Length", str(total))
                        self.end_headers()
                        self._stream_file(local_path, 0, total)
                    return
                self.send_error(404)

            def do_POST(self):
                expected = f"/s/{owner.token}/event"
                if self.path != expected:
                    self.send_error(404)
                    return
                clen = int(self.headers.get("Content-Length") or "0")
                raw = self.rfile.read(min(clen, 65536)).decode("utf-8", errors="replace")
                ev = parse_kv_payload(raw)
                owner._record_event(ev)
                self.send_response(200)
                self.send_header("Content-Length", "2")
                self.end_headers()
                self.wfile.write(b"OK")

            def _stream_file(self, path, start, length):
                remaining = length
                with open(path, "rb") as fh:
                    if start:
                        fh.seek(start)
                    while remaining > 0:
                        chunk = fh.read(min(65536, remaining))
                        if not chunk:
                            break
                        try:
                            self.wfile.write(chunk)
                        except (BrokenPipeError, ConnectionResetError):
                            break
                        remaining -= len(chunk)

        self._server = http.server.ThreadingHTTPServer((self.host_ip, port or 0), _BootHandler)
        bound_port = self._server.server_address[1]
        self.base_url = f"http://{self.host_ip}:{bound_port}"
        self.manifest_url = f"{self.base_url}/s/{self.token}/manifest"
        self.event_url = f"{self.base_url}/s/{self.token}/event"
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)
        self._thread.start()

    def _record_event(self, ev):
        with self._lock:
            self.events.append(ev)
            phase = ev.get("phase", "")
            if phase == "hello":
                self.hello_event.set()
            if phase in ("done", "error"):
                self.final_event = ev
                self.done_event.set()
        if self.on_event:
            try:
                self.on_event(ev)
            except Exception:
                pass

    def close(self):
        if self._server is not None:
            try:
                self._server.shutdown()
                self._server.server_close()
            except Exception:
                pass
            self._server = None


def _print_boot_event(ev):
    phase = ev.get("phase", "")
    if phase == "hello":
        print(f"[AGENT] BootInstaller online on R1 (pid={ev.get('pid', '?')}).")
    elif phase == "downloading":
        pkg = ev.get("pkg", "apk")
        done = int(ev.get("done") or 0)
        total = int(ev.get("total") or 0)
        if total > 0:
            pct = min(100.0, done * 100.0 / total)
            print(f"[AGENT] Downloading {pkg}: {done / (1024 * 1024):.1f} / {total / (1024 * 1024):.1f} MB ({pct:.0f}%)")
        else:
            print(f"[AGENT] Downloading {pkg}: {done / (1024 * 1024):.1f} MB")
    elif phase == "installing":
        print(f"[AGENT] Installing {ev.get('package', ev.get('pkg', 'apk'))} (detached on-device pm)...")
    elif phase == "sig_mismatch_recover":
        print(f"[AGENT] Signature mismatch detected for {ev.get('package', '')}; uninstalling old build and reinstalling...")
    elif phase == "installed":
        extra = " (after signature-mismatch cleanup)" if ev.get("recovered_sig_mismatch") == "1" else ""
        print(f"[AGENT] Installed {ev.get('package', '')} successfully{extra}.")
    elif phase == "space_ok":
        free_mb = int(ev.get("free_bytes") or 0) / (1024 * 1024)
        need_mb = int(ev.get("needed_bytes") or 0) / (1024 * 1024)
        print(f"[AGENT] /data space check OK: free={free_mb:.1f} MiB, needed={need_mb:.1f} MiB.")
    elif phase == "done":
        print(
            f"[AGENT] Completed! device_id={ev.get('device_id') or '-'} "
            f"core={ev.get('core_version') or '-'} gateway={ev.get('gateway_version') or '-'}"
        )
    elif phase == "error":
        print(f"[AGENT] ERROR: {ev.get('error', 'unknown')}", file=sys.stderr)
    elif ev.get("detail"):
        print(f"[AGENT] [{phase}] {ev['detail']}")


def run_http_boot_install(serial, target_ip, core_apk, gateway_apk, dex_local, manifest_fields,
                          http_port=None, install_timeout=DEFAULT_INSTALL_TIMEOUT_S,
                          keep_adb_connected=False):
    """1-second ADB bootstrap -> pure-HTTP BootInstaller flow (zero ADB polling)."""
    plan_keys = [k for k in INSTALL_ORDER
                 if (k == "core" and core_apk) or (k == "gateway" and gateway_apk)]
    apk_by_key = {"core": core_apk, "gateway": gateway_apk}

    token = secrets.token_hex(12)
    host_ip = pick_lan_ip(target_ip=target_ip)
    print(f"[HTTP] BootInstaller server interface selected: {host_ip}")
    if host_ip == "127.0.0.1":
        print("[WARN] Could not determine a LAN IP for this host; R1 will not be able to reach 127.0.0.1.")

    files_map = {}
    full_manifest = dict(manifest_fields)
    full_manifest["token"] = token
    full_manifest["pkg_count"] = str(len(plan_keys))
    for idx, key in enumerate(plan_keys):
        plan = APK_PLAN[key]
        local_path = apk_by_key[key]
        files_map[plan["url_name"]] = local_path
        full_manifest[f"pkg.{idx}.key"] = key
        full_manifest[f"pkg.{idx}.package"] = plan["package"]
        full_manifest[f"pkg.{idx}.url"] = f"/s/{token}/files/{plan['url_name']}"
        full_manifest[f"pkg.{idx}.sha256"] = sha256_file(local_path)
        full_manifest[f"pkg.{idx}.size"] = str(os.path.getsize(local_path))

    manifest_text = format_kv_manifest(full_manifest)
    server = BootSessionServer(
        host_ip=host_ip,
        port=http_port or 0,
        token=token,
        manifest_text=manifest_text,
        files_map=files_map,
        on_event=_print_boot_event,
    )
    try:
        # Preflight manifest endpoint directly before touching R1.
        if not http_get_noproxy(server.manifest_url, timeout_s=10):
            raise RuntimeError("BootInstaller HTTP preflight failed: empty manifest response.")

        # Step 1 (ADB ~0.3s): push tiny DEX (~25 KB).
        push_downloader_dex(serial, dex_local)

        # Step 2 (ADB ~1s): launch BootInstaller detached and wait for HTTP /hello.
        launch_cmd = build_boot_installer_launch_cmd(server.base_url, server.manifest_url, server.event_url)
        launched = False
        for attempt in range(1, 4):
            print(f"[BOOT] Launching BootInstaller on R1 (attempt {attempt}/3)...")
            adb_shell(serial, launch_cmd, check=False, timeout=25, retry=False)
            if server.hello_event.wait(timeout=10.0):
                launched = True
                break
            print("[BOOT] No HTTP hello received within 10s; reconnecting ADB and retrying launch...")
            reconnect_for_poll(serial)

        if not launched:
            raise RuntimeError(
                "BootInstaller did not phone home over HTTP after 3 launch attempts. "
                "Verify R1 and this computer are on the same LAN and host firewall allows inbound TCP."
            )

        # Step 3: Immediately disconnect ADB — the rest runs 100% over LAN HTTP!
        if not keep_adb_connected:
            disconnect_adb(serial)
            print("[ADB] BootInstaller connected over HTTP — disconnected ADB immediately (zero further ADB traffic).")

        # Step 4: Wait for BootInstaller to finish all downloads, installs, and verification.
        total_budget = max(install_timeout * max(1, len(plan_keys)), 360)
        if not server.done_event.wait(timeout=total_budget):
            raise RuntimeError(
                f"Timed out after {total_budget}s waiting for BootInstaller to complete. "
                "Check /data/local/tmp/hm-boot.log on R1 if needed."
            )
        final = server.final_event or {}
        if final.get("phase") != "done":
            err = final.get("error", "unknown_error")
            if "INSTALL_FAILED_UPDATE_INCOMPATIBLE" in err:
                err += (
                    " (Signing certificate mismatch with already-installed package. "
                    "Re-run with --uninstall-on-sig-mismatch to cleanly replace it while keeping device_id.)"
                )
            raise RuntimeError(f"BootInstaller reported failure: {err}")
        return final
    finally:
        server.close()


# --- Auto-download latest GitHub Releases + Beginner Interactive Wizard -------------------


def parse_sha256sums_text(text):
    """Pure: parse `SHA256SUMS.txt` lines (`<64hex>  <filename>`) -> `{filename: sha256}`."""
    out = {}
    for line in (text or "").splitlines():
        m = re.match(r"^\s*([0-9a-fA-F]{64})\s+\*?(.+?)\s*$", line)
        if m:
            out[os.path.basename(m.group(2))] = m.group(1).lower()
    return out


def select_release_apk_asset(release_doc, asset_regex):
    """Pure: pick `(asset_name, download_url, sha256sums_url_or_None)` from GitHub Release JSON."""
    assets = (release_doc or {}).get("assets") or []
    matched = None
    sums_url = None
    for a in assets:
        name = a.get("name") or ""
        url = a.get("browser_download_url") or ""
        if name.lower() == "sha256sums.txt" and url:
            sums_url = url
        elif matched is None and asset_regex.match(name) and url:
            matched = (name, url)
    if not matched:
        return (None, None, sums_url)
    return (matched[0], matched[1], sums_url)


def apply_mirror_prefix(url, mirror_prefix):
    """Pure: prepend an optional GitHub download mirror prefix cleanly."""
    pref = (mirror_prefix or "").strip()
    if not pref:
        return url
    if not pref.endswith("/"):
        pref += "/"
    return pref + url


def fetch_latest_github_release_apk(repo, asset_regex, cache_dir=DEFAULT_CACHE_DIR,
                                    mirror_prefix="", timeout_s=30):
    """Download (or reuse cached) latest Release APK from GitHub, verifying SHA256SUMS if present."""
    api_url = f"https://api.github.com/repos/{repo}/releases/latest"
    headers = {"Accept": "application/vnd.github+json", "User-Agent": "HomeMate-R1-Installer"}
    gh_token = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN") or ""
    if gh_token:
        headers["Authorization"] = f"Bearer {gh_token}"

    req = urllib.request.Request(api_url, headers=headers)
    with urllib.request.urlopen(req, timeout=timeout_s) as resp:
        release_doc = json.loads(resp.read().decode("utf-8"))

    tag = (release_doc.get("tag_name") or "latest").strip()
    name, dl_url, sums_url = select_release_apk_asset(release_doc, asset_regex)
    if not name or not dl_url:
        raise RuntimeError(f"No matching APK asset found in {repo} release {tag}.")

    expected_sha = ""
    if sums_url:
        sums_url_effective = apply_mirror_prefix(sums_url, mirror_prefix)
        sums_headers = {"User-Agent": "HomeMate-R1-Installer"}
        try:
            sreq = urllib.request.Request(sums_url_effective, headers=sums_headers)
            with urllib.request.urlopen(sreq, timeout=timeout_s) as sresp:
                sums_map = parse_sha256sums_text(sresp.read().decode("utf-8", errors="replace"))
        except Exception as e:
            raise RuntimeError(
                f"Failed to fetch SHA256SUMS.txt for {repo} release {tag}: {e}"
            ) from e
        expected_sha = sums_map.get(name, "")
        if not expected_sha:
            raise RuntimeError(
                f"SHA256SUMS.txt for {repo} release {tag} does not contain an entry for {name}."
            )

    target_dir = os.path.join(cache_dir, re.sub(r"[^A-Za-z0-9._-]", "_", repo), tag)
    os.makedirs(target_dir, exist_ok=True)
    target_path = os.path.join(target_dir, name)

    if os.path.isfile(target_path) and os.path.getsize(target_path) > 0:
        if not expected_sha or sha256_file(target_path) == expected_sha:
            print(f"[CACHE] Reusing verified {name} ({tag}) from {target_path}")
            return target_path

    final_url = apply_mirror_prefix(dl_url, mirror_prefix)
    print(f"[FETCH] Downloading {name} ({tag}) from {final_url} ...")
    part_path = target_path + ".part"
    dreq = urllib.request.Request(final_url, headers={"User-Agent": "HomeMate-R1-Installer"})
    with urllib.request.urlopen(dreq, timeout=max(timeout_s, 120)) as resp, open(part_path, "wb") as out:
        total = int(resp.headers.get("Content-Length") or "0")
        got = 0
        last_print = 0.0
        while True:
            chunk = resp.read(65536)
            if not chunk:
                break
            out.write(chunk)
            got += len(chunk)
            now = time.time()
            if total > 0 and (now - last_print) >= 1.5:
                last_print = now
                print(f"[FETCH]   {got / (1024 * 1024):.1f} / {total / (1024 * 1024):.1f} MB ({got * 100.0 / total:.0f}%)")
    if expected_sha:
        actual = sha256_file(part_path)
        if actual != expected_sha:
            os.remove(part_path)
            raise RuntimeError(f"SHA-256 mismatch for {name}: expected {expected_sha}, got {actual}")
        print(f"[FETCH] SHA-256 verified for {name}.")
    os.replace(part_path, target_path)
    return target_path


def _clean_dragged_path(raw):
    text = (raw or "").strip()
    if len(text) >= 2 and text[0] == text[-1] and text[0] in ("'", '"'):
        text = text[1:-1]
    return os.path.expanduser(text.replace("\\ ", " "))


def run_interactive_wizard(subnet=None, no_scan=False):
    """Beginner-friendly interactive wizard for Phicomm R1 first-install."""
    print("============================================================")
    print("  Home Mate · 小瑞  斐讯 R1 一键安装向导 (ADB 1秒点火 + HTTP安装器)")
    print("============================================================")
    print()

    adb_path, _ = resolve_adb_path()
    if not adb_path:
        print("未检测到 adb 工具，请先安装 Android Platform-Tools：")
        print("  - macOS:   brew install --cask android-platform-tools")
        print("  - Windows: winget install Google.PlatformTools")
        print("  - Linux:   sudo apt install adb")
        return 2
    set_adb_bin(adb_path)
    print(f"[OK] 已检测到 adb: {adb_path}")

    print("[扫描] 正在局域网查找已联网的斐讯 R1（ARP 热表 + 冷 ARP 兜底探测）...")
    try:
        found = discover_r1_ips(subnet=subnet, allow_scan=not no_scan)
    except ValueError as e:
        print(f"[WARN] 网段参数无效：{e}")
        found = []

    if len(found) == 1:
        default_ip = found[0][0]
        print(f"[发现] 找到斐讯 R1: {default_ip} (MAC {found[0][1]})")
        ip_in = input(f"请输入 R1 局域网 IP [直接回车使用 {default_ip}]: ").strip()
        target_ip = ip_in or default_ip
    elif len(found) > 1:
        print(f"[发现] 局域网中发现 {len(found)} 台斐讯 R1：")
        for idx, (cand_ip, cand_mac) in enumerate(found, 1):
            print(f"  [{idx}] {cand_ip} (MAC {cand_mac})")
        pick = input(f"请输入序号 [1-{len(found)}] 或直接输入 R1 局域网 IP [默认 1]: ").strip() or "1"
        if pick.isdigit() and 1 <= int(pick) <= len(found):
            target_ip = found[int(pick) - 1][0]
        else:
            target_ip = pick
    else:
        target_ip = input("未自动扫描到 R1，请手动输入 R1 局域网 IP（可在路由器后台查看）: ").strip()
    if not target_ip:
        print("已取消：未提供 R1 IP。")
        return 2

    print()
    print("请选择部署模式：")
    print("  [1] 免 NAS 单机一体机（推荐：R1 独立运行 Core + 网关，插电即用）")
    print("  [2] 连接家里已有 NAS / 服务器上的 Home Mate Core")
    mode = input("请输入选项 [1/2，默认 1]: ").strip() or "1"
    standalone = mode != "2"

    if standalone:
        core_host = "127.0.0.1"
    else:
        core_host = input("请输入 NAS / 服务器的局域网 IP: ").strip()
        if not core_host:
            print("已取消：未提供 Core IP。")
            return 2

    room = input("请输入音箱所在房间名 [默认 客厅]: ").strip() or "客厅"

    print()
    print("请选择 APK 获取方式：")
    print("  [1] 自动下载 GitHub 最新正式版 APK（推荐）")
    print("  [2] 使用电脑上已经下载好的本地 APK（支持直接拖入窗口）")
    src_mode = input("请输入选项 [1/2，默认 1]: ").strip() or "1"

    core_apk = ""
    gateway_apk = ""
    if src_mode == "1":
        mirror = input("如需 GitHub 加速前缀请粘贴（例如 https://ghfast.top/），直连直接回车: ").strip()
        try:
            gateway_apk = fetch_latest_github_release_apk(
                GITHUB_REPO_GATEWAY, GATEWAY_APK_ASSET_RE, mirror_prefix=mirror
            )
        except Exception as e:
            print(f"[WARN] 自动下载网关 APK 失败：{e}")
            gateway_apk = _clean_dragged_path(input("请拖入本地 HomeMate-Gateway universal APK 文件路径: "))
        if standalone:
            local_core = find_default_core_apk()
            try:
                core_apk = fetch_latest_github_release_apk(
                    GITHUB_REPO_CORE, CORE_APK_ASSET_RE, mirror_prefix=mirror
                )
            except Exception as e:
                print(
                    f"[INFO] {GITHUB_REPO_CORE} 最新 Release 暂未附带预编译独立 Core APK（{e}）。\n"
                    "       如需免 NAS 单机一体机，可在 Home Mate Core 仓库运行 `./tools/build_android_core_apk.sh` 构建，"
                    "或直接拖入本地 `HomeMate-Core-*.apk`；若已有 NAS/电脑运行 Core，可留空改用 NAS IP。"
                )
                prompt = f"请拖入本地 HomeMate-Core APK 路径{f' [回车使用 {local_core}]' if local_core else ' [留空将询问 NAS IP]'}: "
                entered = _clean_dragged_path(input(prompt))
                core_apk = entered or (local_core or "")
                if not core_apk:
                    fallback_host = input("未提供独立 Core APK，请输入 NAS / 服务器局域网 IP（留空则仅装网关指向 127.0.0.1）: ").strip()
                    if fallback_host:
                        core_host = fallback_host
                        standalone = False
    else:
        local_gw = find_default_universal_apk()
        gw_prompt = f"请拖入网关 APK（HomeMate-Gateway-*-universal.apk）{f' [回车使用 {local_gw}]' if local_gw else ''}: "
        gateway_apk = _clean_dragged_path(input(gw_prompt)) or (local_gw or "")
        if standalone:
            local_core = find_default_core_apk()
            c_prompt = f"请拖入独立 Core APK（HomeMate-Core-*.apk）{f' [回车使用 {local_core}]' if local_core else ''}: "
            core_apk = _clean_dragged_path(input(c_prompt)) or (local_core or "")

    argv = [
        "--ip", target_ip,
        "--core-host", core_host,
        "--room", room,
        "--gateway-apk", gateway_apk,
        "--uninstall-on-sig-mismatch",
        "--ambient-light", "on",
        "--audio-reactive", "on",
        "--sound-effect", "on",
        "--eq-preset", "harman_vocal",
    ]
    if core_apk:
        argv += ["--core-apk", core_apk]
    print()
    print("[启动] 即将开始 1 秒 ADB 点火 + 纯 HTTP 安装（装完自动断开 ADB）...")
    rc = main(argv)
    if rc == 0:
        web_ip = target_ip if standalone else core_host
        print()
        print("============================================================")
        print("  🎉 安装与配机全部完成！ADB 已自动断开（后续可直接 Web-OTA 升级）")
        print(f"  👉 浏览器打开控制台：http://{web_ip}:8930/")
        print("  👉 在「服务 / Services」页面填好 LLM / ASR / TTS 即可开口对话！")
        print("============================================================")
    return rc


# --- Preserved provisioning helpers (unchanged behavior) ----------------------------------


def apply_r1_system_prep(serial):
    print("[PREP] Setting Wi-Fi never-sleep, NTP server, and allowing APK installs...")
    adb_shell(serial, "settings put global wifi_sleep_policy 2", check=False)
    adb_shell(serial, "settings put global ntp_server ntp.aliyun.com", check=False)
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


def main(argv=None):
    p = argparse.ArgumentParser(description="Home Mate Phicomm R1 zero-scrcpy provisioning & hardware control tool")
    p.add_argument("--wizard", action="store_true", help="Launch beginner-friendly interactive setup wizard")
    p.add_argument("--ip", help="Phicomm R1 LAN IP address (optional if --discover finds it)")
    p.add_argument("--discover", action="store_true",
                   help="Auto-discover Phicomm R1 on LAN (warm ARP OUI + bounded cold-ARP /24 fallback)")
    p.add_argument("--subnet", default="",
                   help="Restrict cold-ARP fallback scan to a specific RFC1918 /24 subnet (e.g. 192.168.1.0/24)")
    p.add_argument("--no-scan", action="store_true",
                   help="Disable active /24 TCP :5555 cold-ARP fallback scan (warm ARP table only)")
    p.add_argument("--restore-stock", action="store_true", help="Reversibly unhide stock Phicomm cloud-ASR packages")
    p.add_argument("--r1-control", action="store_true", help="Send live R1 hardware control flags without re-provisioning")

    # Tooling / hardened first-install flags
    p.add_argument("--adb-path", help="Explicit adb binary path (default resolution order: PATH, "
                                      f"then $ANDROID_HOME/platform-tools/adb, then {ADB_HOMEBREW_PATH})")
    p.add_argument("--core-apk", default="", help="Path to the Home Mate core APK (homes.mymate.core). "
                                                  "When provided and --core-host is omitted, --core-host defaults to 127.0.0.1.")
    p.add_argument("--gateway-apk", default="", help="Path to the HomeMate-Gateway universal APK")
    p.add_argument("--auto-download", action="store_true",
                   help="Auto-download latest Release APKs from GitHub into ~/.home-mate/r1-cache/")
    p.add_argument("--mirror-prefix", default="",
                   help="Optional GitHub download mirror prefix used with --auto-download (e.g. https://ghfast.top/)")
    p.add_argument("--uninstall-on-sig-mismatch", action="store_true",
                   help="If pm install fails with INSTALL_FAILED_UPDATE_INCOMPATIBLE, uninstall old package and retry (device_id is preserved)")
    p.add_argument("--legacy-adb-install", action="store_true",
                   help="Use legacy ADB-polled detached install instead of the 1-second ADB + HTTP BootInstaller agent")
    p.add_argument("--keep-adb-connected", action="store_true",
                   help="Keep ADB connected after provisioning (default: auto-disconnect so Web-OTA never collides with host ADB)")
    p.add_argument("--http-port", type=int, default=None,
                   help="TCP port for the temporary APK download / BootInstaller HTTP server (default: pick a free port)")
    p.add_argument("--install-timeout", type=int, default=DEFAULT_INSTALL_TIMEOUT_S,
                   help=f"Per-phase timeout in seconds for download and install (default: {DEFAULT_INSTALL_TIMEOUT_S})")
    p.add_argument("--force-install", action="store_true",
                   help="Re-install even when a previous attempt left a completed or in-flight marker/rc state (legacy mode)")
    p.add_argument("--keep-on-failure", action="store_true",
                   help="Keep device-side artifacts when the run fails, for diagnosis")
    p.add_argument("--expect-core-version", default="any", help="Expected versionName for homes.mymate.core (default: any)")
    p.add_argument("--expect-gateway-version", default="any", help="Expected versionName for homes.mymate.gateway (default: any)")
    p.add_argument("--self-test", action="store_true",
                   help="Pure-Python offline checks — zero device, zero network")

    # Provisioning arguments
    p.add_argument("--core-host", default="", help="Target Home Mate Core IP/hostname (defaults to 127.0.0.1 when --core-apk is supplied)")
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
    p.add_argument("--apk", default="", help="Path to HomeMate-Gateway universal APK (legacy alias for --gateway-apk)")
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

    raw_args = sys.argv[1:] if argv is None else list(argv)
    if not raw_args and sys.stdin.isatty():
        return run_interactive_wizard()

    args = p.parse_args(raw_args)

    if args.wizard:
        return run_interactive_wizard(subnet=args.subnet or None, no_scan=args.no_scan)

    if args.self_test:
        return run_self_test()

    adb_path, tried = resolve_adb_path(args.adb_path)
    if not adb_path:
        print("ERROR: adb binary not found. Tried:\n  - " + "\n  - ".join(tried) +
              "\nInstall platform-tools or pass --adb-path <path>.", file=sys.stderr)
        return 2
    set_adb_bin(adb_path)

    has_action_or_install_flag = any([
        bool(args.ip),
        bool(args.restore_stock),
        bool(args.r1_control),
        bool(args.core_host),
        bool(args.core_apk),
        bool(args.gateway_apk),
        bool(args.apk),
        bool(args.auto_download),
        bool(args.mirror_prefix),
        bool(args.skip_install),
        bool(args.skip_prep),
        bool(args.legacy_adb_install),
        bool(args.force_install),
        bool(args.uninstall_on_sig_mismatch),
        bool(args.keep_adb_connected),
        bool(args.keep_on_failure),
        args.http_port is not None,
        args.expect_core_version != "any",
        args.expect_gateway_version != "any",
        bool(args.token),
        bool(args.token_file),
        bool(args.device_id),
        args.gateway_vad is not None,
        bool(args.gateway_vad_mode),
        args.ambient_light is not None,
        args.audio_reactive is not None,
        args.sound_effect is not None,
        bool(args.eq_preset),
        args.external_media is not None,
        args.aec_probe is not None,
        bool(args.no_verify),
    ])
    standalone_discover = bool(args.discover) and not has_action_or_install_flag

    target_ip = args.ip
    arp_mac_text = ""
    if not target_ip:
        try:
            found = discover_r1_ips(subnet=args.subnet or None, allow_scan=not args.no_scan)
        except ValueError as e:
            print(f"ERROR: {e}", file=sys.stderr)
            return 2
        if not found:
            hint = " (remove --no-scan or pass --subnet <CIDR> / --ip <R1_LAN_IP>)" if args.no_scan else " Pass --ip <R1_LAN_IP> (or --subnet <CIDR>)."
            print(f"ERROR: No Phicomm R1 found on LAN.{hint}", file=sys.stderr)
            return 2
        if standalone_discover:
            for cand_ip, cand_mac in found:
                print(f"[DISCOVER] Found Phicomm R1 at {cand_ip} (MAC {cand_mac})")
            return 0
        if len(found) > 1:
            print("ERROR: Multiple Phicomm R1 speakers found on LAN; pass --ip <R1_LAN_IP> to pick one:", file=sys.stderr)
            for cand_ip, cand_mac in found:
                print(f"  - {cand_ip} (MAC {cand_mac})", file=sys.stderr)
            return 2
        target_ip = found[0][0]
        arp_mac_text = found[0][1]
        print(f"[DISCOVER] Found Phicomm R1 at {target_ip} (MAC {arp_mac_text})")

    serial = connect_adb(target_ip)
    model = adb_shell(serial, "getprop ro.product.model", check=False)
    sdk = adb_shell(serial, "getprop ro.build.version.sdk", check=False)
    print(f"[ADB] Connected to {serial} (model={model}, sdk={sdk}, adb={adb_path})")

    if args.restore_stock:
        restore_stock_packages(serial)
        if not args.keep_adb_connected:
            disconnect_adb(serial)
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
        elif not args.keep_adb_connected:
            disconnect_adb(serial)
        return 0

    gateway_apk = args.gateway_apk or args.apk
    core_apk = args.core_apk
    if not args.skip_install and args.auto_download:
        if not gateway_apk:
            gateway_apk = fetch_latest_github_release_apk(
                GITHUB_REPO_GATEWAY, GATEWAY_APK_ASSET_RE, mirror_prefix=args.mirror_prefix
            )
        if not core_apk and (not args.core_host or args.core_host.strip() in ("127.0.0.1", "localhost")):
            try:
                core_apk = fetch_latest_github_release_apk(
                    GITHUB_REPO_CORE, CORE_APK_ASSET_RE, mirror_prefix=args.mirror_prefix
                )
            except Exception as e:
                print(
                    f"[INFO] {GITHUB_REPO_CORE} latest Release does not currently bundle a prebuilt "
                    f"HomeMate-Core APK ({e}). Build it from source with `./tools/build_android_core_apk.sh` "
                    "in yes999zc/home-mate and pass `--core-apk <path>`, or pass `--core-host <NAS_IP>` "
                    "for gateway-only mode."
                )

    if not args.skip_install:
        gateway_apk = gateway_apk or find_default_universal_apk()
        core_apk = core_apk or find_default_core_apk()

    effective_core_host = resolve_default_core_host(args.core_host, core_apk)
    if not effective_core_host:
        print("ERROR: --core-host is required when not installing a standalone --core-apk "
              "(or use --wizard / --r1-control / --restore-stock).", file=sys.stderr)
        return 2
    if not args.core_host and effective_core_host == "127.0.0.1":
        print("[MODE] --core-apk supplied without --core-host -> defaulting to standalone 127.0.0.1.")

    token = args.token.strip()
    if not token and args.token_file:
        with open(os.path.expanduser(args.token_file), "r", encoding="utf-8") as tf:
            token = tf.read().strip()

    provisioned_id = args.device_id.strip()
    if provisioned_id and not is_valid_provision_device_id(provisioned_id):
        print(f"ERROR: --device-id must match [a-z0-9_-]{{1,64}} (got: {provisioned_id!r}).", file=sys.stderr)
        return 2

    resolved_device_id = provisioned_id

    # Default path: 1-second ADB bootstrap -> pure-HTTP BootInstaller (zero ADB polling).
    if not args.skip_install and not args.legacy_adb_install:
        if not gateway_apk or not os.path.isfile(gateway_apk):
            print("ERROR: gateway APK not found — pass --gateway-apk / --auto-download, or build "
                  "one into build/outputs/apk/ first.", file=sys.stderr)
            return 2
        if core_apk and not os.path.isfile(core_apk):
            print(f"ERROR: --core-apk path not found: {core_apk}", file=sys.stderr)
            return 2
        if core_apk:
            print(f"[APK] Core APK: {core_apk} ({os.path.getsize(core_apk):,} bytes)")
        else:
            print("[APK] No core APK provided (--core-apk); installing the gateway APK only.")
        print(f"[APK] Gateway APK: {gateway_apk} ({os.path.getsize(gateway_apk):,} bytes)")
        dex_local = os.path.join(os.path.dirname(os.path.abspath(__file__)), "firstinstall", DEX_LOCAL_NAME)
        if not os.path.isfile(dex_local):
            print(f"ERROR: prebuilt installer dex missing: {dex_local}. "
                  "Regenerate with tools/firstinstall/build_dex.sh.", file=sys.stderr)
            return 2

        manifest_fields = {
            "prep": "0" if args.skip_prep else "1",
            "skip_install": "0",
            "keep_on_failure": "1" if args.keep_on_failure else "0",
            "uninstall_on_sig_mismatch": "1" if args.uninstall_on_sig_mismatch else "0",
            "device_id": provisioned_id,
            "core_host": effective_core_host,
            "gateway_port": str(args.gateway_port),
            "web_port": str(args.web_port),
            "room": args.room.strip(),
            "lang": args.lang,
            "bearer_token": token,
            "gateway_vad": "" if gw_vad is None else ("true" if gw_vad else "false"),
            "gateway_vad_mode": args.gateway_vad_mode or "",
            "r1_ambient_light": "" if amb is None else ("true" if amb else "false"),
            "r1_audio_reactive": "" if react is None else ("true" if react else "false"),
            "r1_stock_sound_effect": "" if sfx is None else ("true" if sfx else "false"),
            "r1_external_standby": "" if ext is None else ("true" if ext else "false"),
            "r1_eq_preset": args.eq_preset or "",
        }
        try:
            final = run_http_boot_install(
                serial,
                target_ip=target_ip,
                core_apk=core_apk,
                gateway_apk=gateway_apk,
                dex_local=dex_local,
                manifest_fields=manifest_fields,
                http_port=args.http_port,
                install_timeout=args.install_timeout,
                keep_adb_connected=args.keep_adb_connected,
            )
        except RuntimeError as e:
            print(f"ERROR: HTTP BootInstaller failed: {e}", file=sys.stderr)
            return 1

        resolved_device_id = final.get("device_id") or provisioned_id
        if gw_vad is not None or args.gateway_vad_mode:
            vad_en = final.get("vad_enabled") or ""
            vad_mode = final.get("vad_mode") or ""
            if not vad_en and not vad_mode:
                print("[WARN] Gateway did not report an applied gateway_vad state.")
            else:
                if gw_vad is not None and vad_en != ("true" if gw_vad else "false"):
                    print(f"ERROR: gateway_vad readback mismatch: requested {'on' if gw_vad else 'off'}, got {vad_en}.", file=sys.stderr)
                    return 1
                if args.gateway_vad_mode and vad_mode != args.gateway_vad_mode:
                    print(f"ERROR: gateway_vad_mode readback mismatch: requested {args.gateway_vad_mode}, got {vad_mode}.", file=sys.stderr)
                    return 1
                print(f"[VAD] Verified on device: vad_enabled={vad_en} vad_mode={vad_mode}.")
    else:
        # Legacy ADB-polled install or --skip-install reconfiguration path.
        if not args.skip_prep:
            apply_r1_system_prep(serial)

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
                print("[WARN] No persisted device id and no usable wlan0/ARP MAC; continuing WITHOUT a device id.")

        if provisioned_id:
            adb_shell(serial, f"settings put global {GLOBAL_DEVICE_ID_KEY} {shlex.quote(provisioned_id)}")
            readback = adb_shell(serial, f"settings get global {GLOBAL_DEVICE_ID_KEY}", check=False)
            if readback != provisioned_id:
                print(f"ERROR: settings put global {GLOBAL_DEVICE_ID_KEY} readback mismatch: {readback!r}", file=sys.stderr)
                return 1
            print(f"[ID] Provisioned stable device id '{provisioned_id}' persisted in system settings (survives reinstall).")

        if not args.skip_install:
            if not gateway_apk or not os.path.isfile(gateway_apk):
                print("ERROR: gateway APK not found — pass --gateway-apk (or legacy --apk), or build "
                      "one into build/outputs/apk/ first.", file=sys.stderr)
                return 2
            if core_apk and not os.path.isfile(core_apk):
                print(f"ERROR: --core-apk path not found: {core_apk}", file=sys.stderr)
                return 2
            dex_local = os.path.join(os.path.dirname(os.path.abspath(__file__)), "firstinstall", DEX_LOCAL_NAME)
            if not os.path.isfile(dex_local):
                print(f"ERROR: prebuilt downloader dex missing: {dex_local}. "
                      "Regenerate with tools/firstinstall/build_dex.sh.", file=sys.stderr)
                return 2
            try:
                run_first_install(
                    serial,
                    core_apk=core_apk,
                    gateway_apk=gateway_apk,
                    dex_local=dex_local,
                    http_port=args.http_port,
                    install_timeout=args.install_timeout,
                    force_install=args.force_install,
                    keep_on_failure=args.keep_on_failure,
                    expect_core_version=args.expect_core_version,
                    expect_gateway_version=args.expect_gateway_version,
                )
            except RuntimeError as e:
                print(f"ERROR: first-install failed: {e}", file=sys.stderr)
                return 1

        extras = [
            "--es", "core_host", effective_core_host,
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

        core_installed = read_package_info(serial, PKG_CORE) is not None
        if core_installed:
            start_core_activity(serial)
        else:
            print(f"[CORE] {PKG_CORE} not installed on this device; skipping core start/gate.")
        gateway_line, core_line = poll_device_processes(serial, core_installed=core_installed,
                                                        timeout_s=20)
        print(f"[VERIFY] R1 gateway process: {gateway_line or 'NOT RUNNING'}")
        if not gateway_line:
            print("ERROR: gateway process is not running after the provision intent — "
                  "provisioning cannot be considered successful.", file=sys.stderr)
            return 1
        if core_installed:
            print(f"[VERIFY] R1 core process: {core_line or 'NOT RUNNING'}")
            if not core_line:
                print(f"ERROR: {PKG_CORE} is installed but its libhmcore.so child never appeared "
                      "within 20s — the core companion is not running (am start was fired; check "
                      "logcat for a crash). Re-run with --keep-on-failure for diagnosis.",
                      file=sys.stderr)
                return 1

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
        if not args.keep_adb_connected:
            disconnect_adb(serial)
            print("[ADB] Disconnected host ADB session cleanly (ready for future Web-OTA).")

    if not args.no_verify and effective_core_host not in ("127.0.0.1", "localhost"):
        verify_state, core_sid = verify_core_online(effective_core_host, args.web_port, token, resolved_device_id)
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
    if clean_room and effective_core_host not in ("127.0.0.1", "localhost"):
        if not resolved_device_id:
            print("[WARN] Could not determine R1 device_id to sync --room to Core /api/v0/device-meta (set room in Web Console).")
        else:
            room_state, room_code = sync_device_room_to_core(
                effective_core_host, args.web_port, token, resolved_device_id, clean_room
            )
            if room_state == "auth_required" and not token:
                time.sleep(2.0)
                room_state, room_code = sync_device_room_to_core(
                    effective_core_host, args.web_port, token, resolved_device_id, clean_room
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


def run_self_test():
    """Pure-Python offline checks — zero device, zero network."""
    failures = []

    def check(name, fn):
        try:
            fn()
        except Exception as e:
            failures.append(f"{name}: {e}")
            print(f"FAIL: {name}: {e}")
        else:
            print(f"PASS: {name}")

    # 1. adb discovery logic (pure, env-injected)
    def t_adb_discovery():
        with tempfile.TemporaryDirectory() as td:
            fake = os.path.join(td, "adb")
            with open(fake, "w", encoding="utf-8") as fh:
                fh.write("#!/bin/sh\n")
            os.chmod(fake, 0o755)
            # Fixture for $ANDROID_HOME/platform-tools/adb.
            sdk_home = os.path.join(td, "sdk")
            os.makedirs(os.path.join(sdk_home, "platform-tools"))
            sdk_adb = os.path.join(sdk_home, "platform-tools", "adb")
            with open(sdk_adb, "w", encoding="utf-8") as fh:
                fh.write("#!/bin/sh\n")
            os.chmod(sdk_adb, 0o755)
            found, tried = resolve_adb_path(environ={"PATH": td, "ANDROID_HOME": ""})
            assert found == os.path.abspath(fake), f"PATH candidate missed: {found} / {tried}"
            found2, _ = resolve_adb_path(environ={"PATH": "", "ANDROID_HOME": sdk_home})
            assert found2 == os.path.abspath(sdk_adb), found2
            found3, tried3 = resolve_adb_path(environ={"PATH": "", "ANDROID_HOME": sdk_home + "-missing"})
            # On machines where the homebrew platform-tools path exists the fallback FINDS adb;
            # otherwise the miss must be reported with the full tried list.
            assert found3 in (None, ADB_HOMEBREW_PATH), found3
            assert ADB_HOMEBREW_PATH in tried3, tried3
            found4, _ = resolve_adb_path(override=fake, environ={"PATH": "", "ANDROID_HOME": ""})
            assert found4 == os.path.abspath(fake), found4
    check("adb discovery logic", t_adb_discovery)

    # 2. sha256 helper
    def t_sha256_file():
        with tempfile.TemporaryDirectory() as td:
            path = os.path.join(td, "blob.bin")
            payload = b"home mate first install" * 5000
            with open(path, "wb") as fh:
                fh.write(payload)
            assert sha256_file(path, chunk_bytes=997) == hashlib.sha256(payload).hexdigest()
    check("sha256_file helper", t_sha256_file)

    # 3. df parser + free-space gate
    def t_df_parser():
        sample = (
            "Filesystem             1K-blocks     Used Available Use% Mounted on\n"
            "/dev/block/mmcblk0p10   12345678  2345678   9999000   19% /data\n"
            "/dev/block/mmcblk0p9     1048576   524288    524288   50% /system\n"
        )
        assert parse_df_free_bytes(sample) == 9999000 * 1024, parse_df_free_bytes(sample)
        assert parse_df_free_bytes("") is None
        assert parse_df_free_bytes("garbage output") is None
        # EXACT verbatim R1 toolbox df output (field failure 2026-12-05): 5-column shape
        # with size suffixes — Free is the 4th column of a mount-FIRST data row.
        r1_df = (
            "Filesystem               Size     Used     Free   Blksize\n"
            "/data                  988.0M   259.4M   728.7M   4096\n"
        )
        expected_r1_free = int(round(728.7 * 1024 * 1024))
        assert parse_df_free_bytes(r1_df) == expected_r1_free, parse_df_free_bytes(r1_df)
        ok, free, needed = check_data_free_space(r1_df, [23 * 1024 * 1024])
        assert ok and free == expected_r1_free, (ok, free, needed)
        assert needed == 2 * 23 * 1024 * 1024 + DF_HEADROOM_BYTES
        # suffixed 6-column (busybox-style) row still parses
        busybox_df = (
            "Filesystem             1K-blocks     Used Available Use% Mounted on\n"
            "/dev/block/mmcblk0p10     988.0M   259.4M    728.7M   27% /data\n"
        )
        assert parse_df_free_bytes(busybox_df) == expected_r1_free
        # non-numeric free token / other-mount rows refuse fail-closed
        bad_toolbox = "/data 988.0M 259.4M n/a 4096\n"
        assert parse_df_free_bytes(bad_toolbox) is None
        ok2, _, needed2 = check_data_free_space(sample, [5000 * 1024 * 1024])
        assert not ok2 and needed2 == 2 * 5000 * 1024 * 1024 + DF_HEADROOM_BYTES, needed2
        assert not check_data_free_space("", [1])[0], "unparseable df must refuse"
        # size-token parser: bare = KiB, suffixes binary, decimal point, junk refused
        assert parse_df_size_token_bytes("4096") == 4096 * 1024
        assert parse_df_size_token_bytes("728.7M") == expected_r1_free
        assert parse_df_size_token_bytes("512K") == 512 * 1024
        assert parse_df_size_token_bytes("2G") == 2 * 1024 ** 3
        assert parse_df_size_token_bytes("1t") == 1024 ** 4
        assert parse_df_size_token_bytes("n/a") is None
        assert parse_df_size_token_bytes("") is None
        assert parse_df_size_token_bytes(None) is None
    check("df parser + free-space gate (coreutils + R1 toolbox shapes)", t_df_parser)

    # 4. marker/rc idempotency state machine
    def t_state_machine():
        assert decide_install_action(False, None) == ("fresh", None)
        assert decide_install_action(True, None) == ("adopt_in_flight", None)
        assert decide_install_action(True, None, force_install=True) == ("force_redo", None)
        assert decide_install_action(False, "0") == ("skip_done", 0)
        assert decide_install_action(False, " 1 \n") == ("refused_failed", 1)
        assert decide_install_action(False, "0", force_install=True) == ("force_redo", 0)
        assert decide_install_action(False, "255", force_install=True) == ("force_redo", 255)
        assert decide_install_action(False, "banana")[0] == "refused_failed", "unparseable rc treated as failed"
    check("marker/rc idempotency state machine", t_state_machine)

    # 5. shell-line generation: print the EXACT lines the script would send
    def t_shell_lines():
        pm_line = build_detached_pm_install_cmd(APK_PLAN["core"]["remote_apk"], APK_PLAN["core"]["out_base"])
        print("  WOULD SEND (pm install):")
        print(f"    adb shell '{pm_line}'")
        assert "trap '' HUP" in pm_line
        assert ("CLASSPATH=/system/framework/pm.jar app_process /system/bin "
                "com.android.commands.pm.Pm install -r /data/local/tmp/hm-ota/hm-core.apk") in pm_line
        assert f"> {APK_PLAN['core']['out_base']}.out 2>&1" in pm_line
        assert f"echo $? > {APK_PLAN['core']['out_base']}.rc" in pm_line
        assert pm_line.endswith("</dev/null >/dev/null 2>&1 &")
        dl_line = build_detached_downloader_cmd(
            "http://192.168.1.10:54321/hm-gateway.apk", APK_PLAN["gateway"]["remote_apk"],
            "ab" * 32, APK_PLAN["gateway"]["dl_base"])
        print("  WOULD SEND (downloader):")
        print(f"    adb shell '{dl_line}'")
        assert f"CLASSPATH={DEX_REMOTE} app_process /system/bin {DOWNLOADER_CLASS}" in dl_line
        assert "http://192.168.1.10:54321/hm-gateway.apk" in dl_line
        assert dl_line.endswith("</dev/null >/dev/null 2>&1 &")
        snap = build_install_snapshot_cmd()
        print("  WOULD SEND (state snapshot):")
        print(f"    adb shell '{snap}'")
        assert "@MC@" in snap and "@RG@" in snap and "cat" in snap
    check("shell-line generation", t_shell_lines)

    # 6. snapshot/probe command parse round-trips
    def t_parse_roundtrip():
        snap = parse_install_snapshot("@MC@Y\n@RC@0\n@MG@N\n@RG@")
        assert snap["core"] == {"marker": True, "rc": "0"}, snap["core"]
        assert snap["gateway"] == {"marker": False, "rc": None}, snap["gateway"]
        snap2 = parse_install_snapshot("@MC@N\n@RC@\n@MG@Y\n@RG@")
        assert snap2["core"] == {"marker": False, "rc": None}
        assert snap2["gateway"] == {"marker": True, "rc": None}
        # EXACT verbatim `ls -l` line from the R1 (adb shell appends CRLF) — the progress
        # probe and remote-size checks parse THIS, because `wc` does not exist on the
        # stock R1 userland (field failure 2026-12-05).
        r1_ls_line = "-rw-rw-rw- shell shell 5896 2026-12-05 11:37 hm-dl.dex\r\n"
        assert parse_ls_size_bytes(r1_ls_line) == 5896, parse_ls_size_bytes(r1_ls_line)
        assert parse_ls_size_bytes("/system/bin/sh: wc: not found\r\n") is None
        assert parse_ls_size_bytes("") is None
        probe = parse_progress_probe(
            "@RC@\n@EX@\n@SZ@-rw-rw-rw- shell shell 12345678 2026-12-05 11:37 "
            "/data/local/tmp/hm-ota/hm-core.apk\r\n")
        assert probe == {"rc": None, "exit": None, "size": 12345678}, probe
        probe_missing = parse_progress_probe("@RC@\n@EX@\n@SZ@\n")
        assert probe_missing["size"] is None, probe_missing
        probe2 = parse_progress_probe("@RC@FAIL:sha256_mismatch:expected=a:actual=b\n@EX@1\n@SZ@\n")
        assert probe2["rc"] == "FAIL:sha256_mismatch:expected=a:actual=b" and probe2["exit"] == "1"
        assert probe2["size"] is None
        pm_probe = parse_pm_probe("@RC@\n@OUT@Success\n")
        assert pm_probe["rc"] is None and pm_probe["out"] == "Success"
    check("snapshot/probe parse round-trips", t_parse_roundtrip)

    # 6b. staged-apk pm readability (field failure: 0600 staged apk -> PMS DAC -> INSTALL_FAILED_INVALID_APK)
    def t_pm_readability():
        assert ls_perms_allow_pm_read("-rw-r--r--"), "644 must pass"
        assert ls_perms_allow_pm_read("-rw-rw-rw-"), "more permissive than 644 must pass"
        assert ls_perms_allow_pm_read("-rwxr-xr-x"), "0755 must pass"
        assert not ls_perms_allow_pm_read("-rw-------"), "0600 (field failure) must be rejected"
        assert not ls_perms_allow_pm_read("-rw-r-----"), "0640 (other cannot read) must be rejected"
        assert not ls_perms_allow_pm_read("drwxr-xr-x"), "directories are not staged apks"
        assert not ls_perms_allow_pm_read("") and not ls_perms_allow_pm_read(None)
        assert not ls_perms_allow_pm_read("-rw------- "), "short/mangled strings rejected"
        assert parse_ls_perms(
            "-rw-rw-rw- shell shell 24576 2026-12-05 11:38 "
            "/data/local/tmp/hm-ota/hm-gateway.apk\r\n") == "-rw-rw-rw-"
        assert parse_ls_perms("/system/bin/sh: ls: not found\r\n") is None
        assert parse_ls_perms("") is None
    check("staged-apk pm readability (chmod 644 gate)", t_pm_readability)

    # 6c. post-install process gates (field failure: stopped-state core never started)
    def t_process_gates():
        r1_ps = (
            "USER      PID   PPID  VSIZE  RSS   WCHAN        PC        NAME\r\n"
            "root      1     0     4900   300   ffffffff 00000000 S /init\r\n"
            "u0_a46    2870  289   1204992 62352 ffffffff 4012ab40 S homes.mymate.gateway\r\n"
            "u0_a47    3121  289   1058428 48032 ffffffff 400c1a6c S "
            "/data/app/homes.mymate.core-1/lib/arm/libhmcore.so\r\n"
        )
        core_line = find_core_process_line(r1_ps)
        assert core_line == ("u0_a47    3121  289   1058428 48032 ffffffff 400c1a6c S "
                             "/data/app/homes.mymate.core-1/lib/arm/libhmcore.so"), core_line
        gateway_line = parse_ps_line(r1_ps, PKG_GATEWAY)
        assert gateway_line.startswith("u0_a46"), gateway_line
        # a libhmcore.so child of a DIFFERENT app is not the core gate
        assert find_core_process_line(
            "u0_a48  3130  289  999 999 ffffffff 400c1a6c S "
            "/data/app/homes.mymate.gateway-1/lib/arm/libhmcore.so") is None
        # core MAIN process (activity, no native child yet) is not enough
        assert find_core_process_line("u0_a47  3119  289  999 999 ffffffff 400c1a6c S homes.mymate.core") is None
        assert find_core_process_line("") is None
        assert find_core_process_line(None) is None
    check("post-install process gates (ps parsing)", t_process_gates)

    # 7. dumpsys parsers
    def t_dumpsys_parsers():
        sample = (
            "Package [homes.mymate.gateway] (xxxx):\n"
            "  versionName=2.6.0\n"
            "  enabled=1 flags=[ ... ]\n"
        )
        assert parse_dumpsys_version(sample) == "2.6.0"
        assert parse_dumpsys_enabled(sample) == "1"
        assert parse_dumpsys_version("no data") is None
        assert parse_dumpsys_enabled("no data") is None
    check("dumpsys version/enabled parsers", t_dumpsys_parsers)

    # 8. LAN IP picker: device-subnet route match, fake-range safe (offline: injected tables)
    def t_pick_lan_ip():
        # (a) field repro: Clash TUN fake address first, real en0/en1 in the target /24
        assert pick_lan_ip("192.168.9.21",
                           candidates=["198.18.0.1", "192.168.9.27", "192.168.9.75"]) == "192.168.9.27"
        # (b) ONLY the fake address -> refuse loudly, never bind it
        try:
            pick_lan_ip("192.168.9.21", candidates=["198.18.0.1"])
            raise AssertionError("expected refusal for fake-range-only candidates")
        except RuntimeError as e:
            assert "198.18.0.0/15" in str(e), str(e)
        # (c) no target-subnet candidate -> private preference, fake filtered
        assert pick_lan_ip("192.168.9.21", candidates=["198.18.0.1", "10.0.0.5"]) == "10.0.0.5"
        # no target given -> private preference, fake/loopback/link-local filtered
        assert pick_lan_ip(None, candidates=["198.18.0.1", "127.0.0.1",
                                             "169.254.3.4", "192.168.9.75"]) == "192.168.9.75"
        # no candidates at all (offline sandbox) -> loopback fallback the caller warns on
        assert pick_lan_ip(None, candidates=[]) == "127.0.0.1"
        # target-subnet match also works for 10.x fleets
        assert pick_lan_ip("10.1.2.33", candidates=["10.1.2.9", "192.168.9.27"]) == "10.1.2.9"
        # pure helpers: cidr membership + banned classification
        assert _ipv4_in_cidr("198.18.0.1", CLASH_FAKE_IP_CIDR)
        assert _ipv4_in_cidr("198.19.255.255", CLASH_FAKE_IP_CIDR)
        assert not _ipv4_in_cidr("198.20.0.1", CLASH_FAKE_IP_CIDR)
        assert not _ipv4_in_cidr("198.17.255.255", CLASH_FAKE_IP_CIDR)
        assert _is_banned_lan_ip("127.0.0.1") and _is_banned_lan_ip("169.254.1.2")
        assert _is_banned_lan_ip("198.18.5.5") and not _is_banned_lan_ip("192.168.9.27")
        assert _is_private_ipv4("10.0.0.1") and _is_private_ipv4("172.16.1.1")
        assert _is_private_ipv4("172.31.9.9") and _is_private_ipv4("192.168.1.1")
        assert not _is_private_ipv4("172.32.1.1") and not _is_private_ipv4("11.0.0.1")
    check("LAN IP picker (device-subnet route match, fake-range safe)", t_pick_lan_ip)

    # 9. Cold-ARP subnet filtering & R1 fingerprint verification (offline)
    def t_cold_arp_discovery():
        ifaces = [
            ("lo0", "127.0.0.1"),
            ("utun3", "198.18.0.1"),
            ("utun4", "100.88.12.5"),
            ("docker0", "172.17.0.1"),
            ("bridge100", "192.168.64.1"),
            ("en0", "192.168.10.25"),
        ]
        assert select_scan_subnets(ifaces, default_ip="192.168.10.25") == ["192.168.10"]
        assert select_scan_subnets(ifaces, explicit_subnet="10.0.5.0/24") == ["10.0.5"]
        for bad in ("198.18.0.0/24", "100.64.1.0/24", "127.0.0.0/24", "8.8.8.0/24", "192.168.0.0/16"):
            try:
                normalize_scan_subnet_prefix(bad)
                assert False, f"should reject {bad}"
            except ValueError:
                pass
        assert is_phicomm_r1_fingerprint("R1", "Phicomm", "22", "98:bb:99:11:22:33")
        assert not is_phicomm_r1_fingerprint("Pixel 7", "Google", "34", "aa:bb:cc:11:22:33")
    check("cold-ARP subnet filter & R1 fingerprint", t_cold_arp_discovery)

    print()
    if failures:
        print(f"SELF-TEST FAILED ({len(failures)} failure(s))")
        return 1
    print("SELF-TEST PASSED: adb discovery, sha256, df parser, idempotency state machine, "
          "shell-line generation and parsers all OK (zero device, zero network).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
