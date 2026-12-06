#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

# Production pure-Java classes live in their own directory so the API-22 audit (step 2 and
# the CI standalone re-run) targets exactly the SHIPPED bytecode; JVM test helpers may use
# desktop-only APIs (java.nio.file etc.) and are compiled separately in step 3.
PROD_CLASSES="$ROOT_DIR/build/prod-classes"
TEST_CLASSES="$ROOT_DIR/build/test-classes"
rm -rf "$PROD_CLASSES" "$TEST_CLASSES"
mkdir -p "$PROD_CLASSES" "$TEST_CLASSES"

echo "[1/19] Compiling production pure-Java sources (API 22 audited)..."
javac --release 11 \
  -encoding UTF-8 \
  -d "$PROD_CLASSES" \
  "$ROOT_DIR"/app/src/main/java/com/k2fsa/sherpa/onnx/*.java \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/Base64Codec.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/BoundedTwoTierQueue.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/MiniJson.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/AcousticGuard.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/SoftwareAecFilter.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/MediaPlaybackBufferPolicy.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/PlaybackStreamDriver.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/LocalKwsEngine.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/CoreDiscovery.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/CoreApiClient.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/TranscriptStateStore.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/ReleaseUpdater.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/DeviceRoutingPolicy.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/LocalProvisioningPolicy.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/NorthboundFrames.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/NorthboundSession.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/KeywordClassPolicy.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/KeywordHitHandler.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/RetreatGuard.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/LocalVadEngine.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/AudioEqPolicy.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/LoopbackAdbShell.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/OtaDownloader.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/OtaStorage.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/OtaUpgradeManager.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/protocol/SntpClockSync.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/device/r1/R1LightingMath.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/pet/PetVisualState.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/pet/PetPackManifest.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/pet/PetDirective.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/pet/PetGestureEvent.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/pet/PetStateArbitrator.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/pet/PetGesturePolicy.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/pet/PetConfigStore.java" \
  "$ROOT_DIR/app/src/main/java/homes/mymate/gateway/I18n.java"

echo "[2/19] Running Android 5.1 (API 22) static bytecode compatibility audit..."
python3 "$ROOT_DIR/tools/check_api22_compat.py" "$PROD_CLASSES"

echo "[3/19] Compiling JVM unit tests..."
javac --release 11 \
  -encoding UTF-8 \
  -cp "$PROD_CLASSES" \
  -d "$TEST_CLASSES" \
  "$ROOT_DIR/app/src/test/java/homes/mymate/gateway/protocol/NorthboundSessionTest.java" \
  "$ROOT_DIR/app/src/test/java/homes/mymate/gateway/protocol/A1VoiceFrontEndTest.java" \
  "$ROOT_DIR/app/src/test/java/homes/mymate/gateway/protocol/SoftwareAecFilterTest.java" \
  "$ROOT_DIR/app/src/test/java/homes/mymate/gateway/protocol/CoreApiClientTest.java" \
  "$ROOT_DIR/app/src/test/java/homes/mymate/gateway/protocol/FinalAuditRemediationTest.java" \
  "$ROOT_DIR/app/src/test/java/homes/mymate/gateway/protocol/SecurityAndFunctionalAuditTest.java" \
  "$ROOT_DIR/app/src/test/java/homes/mymate/gateway/protocol/V2312ScanAndMediaBufferTest.java" \
  "$ROOT_DIR/app/src/test/java/homes/mymate/gateway/protocol/OtaSelfInstallTest.java" \
  "$ROOT_DIR/app/src/test/java/homes/mymate/gateway/protocol/SntpClockSyncTest.java" \
  "$ROOT_DIR/app/src/test/java/homes/mymate/gateway/pet/PetCoreUnitTest.java" \
  "$ROOT_DIR/app/src/test/java/homes/mymate/gateway/device/r1/R1Phase012UnitTest.java" \
  "$ROOT_DIR/app/src/test/java/homes/mymate/gateway/Phase3UnitTest.java" \
  "$ROOT_DIR/app/src/test/java/homes/mymate/gateway/V2OverhaulTest.java"

RUN_CP="$TEST_CLASSES:$PROD_CLASSES"

echo "[4/19] Running NorthboundSessionTest..."
java -cp "$RUN_CP" homes.mymate.gateway.protocol.NorthboundSessionTest

echo "[5/19] Running A1VoiceFrontEndTest (per-class keywords, retreat guard, gateway VAD + capability fingerprint, duplex single-writer, audio_eq receipts, provisioned id)..."
java -cp "$RUN_CP" homes.mymate.gateway.protocol.A1VoiceFrontEndTest

echo "[6/19] Running SoftwareAecFilterTest..."
java -cp "$RUN_CP" homes.mymate.gateway.protocol.SoftwareAecFilterTest

echo "[7/19] Running CoreApiClientTest..."
java -cp "$RUN_CP" homes.mymate.gateway.protocol.CoreApiClientTest

echo "[8/19] Running Phase3UnitTest..."
java -cp "$RUN_CP" homes.mymate.gateway.Phase3UnitTest

echo "[9/19] Running V2OverhaulTest..."
java -cp "$RUN_CP" homes.mymate.gateway.V2OverhaulTest

echo "[10/19] Running FinalAuditRemediationTest (P1-1, P1-2, P1-3, P1-5, P2-1, P2)..."
java -cp "$RUN_CP" homes.mymate.gateway.protocol.FinalAuditRemediationTest

echo "[11/19] Running V2312ScanAndMediaBufferTest (LAN scan parity + media prebuffer policy)..."
java -cp "$RUN_CP" homes.mymate.gateway.protocol.V2312ScanAndMediaBufferTest

echo "[12/19] Running OtaSelfInstallTest (OTA self-install: SHA-256 + resume, loopback adb codec, state machine, sweeps, wire contract)..."
java -cp "$RUN_CP" homes.mymate.gateway.protocol.OtaSelfInstallTest

echo "[13/19] Running SntpClockSyncTest (zero-root user-space SNTP offset, RTT/stratum filtering, NorthboundSession timestamp override)..."
java -cp "$RUN_CP" homes.mymate.gateway.protocol.SntpClockSyncTest

echo "[14/19] Running PetCoreUnitTest (Pet Pack Spec v1, arbitrator, gesture state machine & config persistence)..."
java -cp "$RUN_CP" homes.mymate.gateway.pet.PetCoreUnitTest

echo "[15/19] Running SecurityAndFunctionalAuditTest (H-1..H-3, M-1, M-2, M-5, M-6)..."
java -cp "$RUN_CP" homes.mymate.gateway.protocol.SecurityAndFunctionalAuditTest

echo "[16/19] Running R1Phase012UnitTest + provision_r1.py room-sync, gateway_vad read-back, P1-4 device-id fallback & 401 self-tests..."
java -cp "$RUN_CP" homes.mymate.gateway.device.r1.R1Phase012UnitTest
python3 - "$ROOT_DIR" <<'PY'
import http.server, importlib.util, json, os, sys, threading

root = sys.argv[1]
spec = importlib.util.spec_from_file_location("provision_r1", os.path.join(root, "tools", "provision_r1.py"))
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

state = {"meta": {"android-rk322x-box-7f38": {"name": "客厅R1", "room": ""}}, "require_auth": True, "get_meta_500": False}

class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass
    def do_GET(self):
        auth = self.headers.get("Authorization", "")
        if self.path == "/api/v0/status":
            if state["require_auth"] and auth != "Bearer hm1_ok":
                self.send_response(401)
                self.end_headers()
                return
            body = json.dumps({"gateway": {"devices": [{"stable_id": "android-rk322x-box-7f38", "online": True, "firmware": "2.6.0"}]}}).encode()
            self.send_response(200)
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path == "/api/v0/device-meta":
            if state["get_meta_500"]:
                self.send_response(500)
                self.end_headers()
                return
            if state["require_auth"] and auth != "Bearer hm1_ok":
                self.send_response(401)
                self.end_headers()
                return
            body = json.dumps({"meta": state["meta"]}).encode()
            self.send_response(200)
            self.end_headers()
            self.wfile.write(body)
            return
        self.send_response(404)
        self.end_headers()
    def do_PUT(self):
        auth = self.headers.get("Authorization", "")
        if state["require_auth"] and auth != "Bearer hm1_ok":
            self.send_response(401)
            self.end_headers()
            return
        n = int(self.headers.get("Content-Length", "0"))
        payload = json.loads(self.rfile.read(n).decode())
        dev_id = self.path.rsplit("/", 1)[-1]
        state["meta"][dev_id] = {"name": payload.get("name", ""), "room": payload.get("room", "")}
        self.send_response(200)
        self.end_headers()
        self.wfile.write(b'{"state":"applied"}')

srv = http.server.HTTPServer(("127.0.0.1", 0), Handler)
port = srv.server_address[1]
t = threading.Thread(target=srv.serve_forever, daemon=True)
t.start()
try:
    # 1. verify_core_online reports auth_required on 401 when token omitted
    st, sid = mod.verify_core_online("127.0.0.1", port, "", "", timeout_s=3)
    assert st == "auth_required", f"expected auth_required, got {st}"
    # 2. verify_core_online succeeds with valid token
    st, sid = mod.verify_core_online("127.0.0.1", port, "hm1_ok", "", timeout_s=3)
    assert st == "online" and sid == "android-rk322x-box-7f38", f"unexpected {(st, sid)}"
    # 3. sync_device_room_to_core reports auth_required when unauthorized
    rs, rc = mod.sync_device_room_to_core("127.0.0.1", port, "", sid, "客厅")
    assert rs == "auth_required" and rc == 401, f"unexpected {(rs, rc)}"
    # 4. sync_device_room_to_core syncs room and preserves existing name
    rs, rc = mod.sync_device_room_to_core("127.0.0.1", port, "hm1_ok", sid, "客厅")
    assert rs == "synced" and rc == 200, f"unexpected {(rs, rc)}"
    assert state["meta"][sid] == {"name": "客厅R1", "room": "客厅"}, f"meta mismatch: {state['meta']}"
    # 5. second call reports already_synced
    rs, rc = mod.sync_device_room_to_core("127.0.0.1", port, "hm1_ok", sid, "客厅")
    assert rs == "already_synced" and rc == 200, f"unexpected {(rs, rc)}"
    # 6. transient GET 500 must fail safely and NEVER wipe existing custom speaker name
    state["get_meta_500"] = True
    rs, rc = mod.sync_device_room_to_core("127.0.0.1", port, "hm1_ok", sid, "书房")
    assert rs == "error" and rc == 500, f"expected (error, 500), got {(rs, rc)}"
    assert state["meta"][sid] == {"name": "客厅R1", "room": "客厅"}, f"custom name wiped on GET 500: {state['meta']}"
    # 7. gateway_vad read-back parser: last report wins, empty when the gateway never reported
    en, mode = mod.parse_gateway_vad_report(
        "12-05 10:00:00.100 I/HomeMateProvision( 1234): Local provisioning applied successfully "
        "for host=192.168.10.50 room=客厅 dev=android-rk322x-box-7f38 vad_enabled=false vad_mode=triggered")
    assert (en, mode) == ("false", "triggered"), f"unexpected vad report: {(en, mode)}"
    en, mode = mod.parse_gateway_vad_report(
        "I/HomeMateProvision: ... vad_enabled=true vad_mode=triggered\n"
        "I/HomeMateProvision: ... vad_enabled=false vad_mode=reduced")
    assert (en, mode) == ("false", "reduced"), f"last report must win: {(en, mode)}"
    assert mod.parse_gateway_vad_report("") == ("", ""), "empty logcat must parse to empty report"
    assert mod.parse_gateway_vad_report(None) == ("", ""), "None logcat must parse to empty report"
    assert mod.parse_gateway_vad_report("no vad fields here") == ("", ""), "missing fields must not invent values"
    en, mode = mod.parse_gateway_vad_report("vad_mode=banana")
    assert (en, mode) == ("", "banana"), f"mode letters still parse for diagnostics: {(en, mode)}"
    # 8. P1-4 persistent device-id fallback pure functions (reuse persisted -> derive from MAC)
    assert mod.is_valid_provision_device_id("r1-study"), "lowercase semantic id valid"
    assert mod.is_valid_provision_device_id("r1_study-2"), "dash+underscore+digits valid"
    assert not mod.is_valid_provision_device_id(""), "empty refused"
    assert not mod.is_valid_provision_device_id(None), "None refused"
    assert not mod.is_valid_provision_device_id("R1-Study"), "uppercase refused"
    assert not mod.is_valid_provision_device_id("r1 study"), "spaces refused"
    assert not mod.is_valid_provision_device_id("a" * 65), "65 chars refused"
    assert mod.is_valid_provision_device_id("a" * 64), "64 chars valid"
    assert mod.normalize_device_id_setting("  r1-study \n") == "r1-study", "whitespace trimmed"
    assert mod.normalize_device_id_setting("null") is None, "Android literal null -> None"
    assert mod.normalize_device_id_setting("NULL") is None, "case-insensitive null -> None"
    assert mod.normalize_device_id_setting("") is None, "empty -> None"
    assert mod.normalize_device_id_setting(None) is None, "None -> None"
    assert mod.parse_wlan_mac("98:bb:99:0a:1b:2c") == "98:bb:99:0a:1b:2c", "plain MAC"
    assert mod.parse_wlan_mac("  98:bb:99:0A:1B:2C\n") == "98:bb:99:0a:1b:2c", "upper + whitespace normalized"
    assert mod.parse_wlan_mac("9c:b6:d0:aa:bb:cc extra") == "9c:b6:d0:aa:bb:cc", "first MAC in noise"
    assert mod.parse_wlan_mac("1:2:3:4:5:6") == "01:02:03:04:05:06", "single-digit octets zero-filled"
    assert mod.parse_wlan_mac("no mac here") is None, "no MAC -> None"
    assert mod.parse_wlan_mac("00:11") is None, "two octets are not a MAC"
    assert mod.parse_wlan_mac(None) is None, "None -> None"
    assert mod.derive_device_id_from_mac("98:bb:99:0a:1b:2c") == "r1-0a1b2c", "last 6 hex lowercase"
    assert mod.derive_device_id_from_mac(" 98:BB:99:0A:1B:2C\n") == "r1-0a1b2c", "derivation normalizes case"
    assert mod.derive_device_id_from_mac("garbage") is None, "no MAC -> no id"
    assert mod.derive_device_id_from_mac(None) is None, "None -> no id"
    did, src = mod.resolve_provision_device_id("r1-study", "98:bb:99:0a:1b:2c")
    assert (did, src) == ("r1-study", "persisted"), f"valid stored id wins: {(did, src)}"
    did, src = mod.resolve_provision_device_id("null", "98:bb:99:0a:1b:2c")
    assert (did, src) == ("r1-0a1b2c", "derived"), f"unset setting derives from wlan0: {(did, src)}"
    did, src = mod.resolve_provision_device_id(None, "cat: not a mac", "98:bb:99:aa:bb:cc")
    assert (did, src) == ("r1-aabbcc", "derived"), f"ARP MAC fallback: {(did, src)}"
    did, src = mod.resolve_provision_device_id("Bad Id!", "98:bb:99:0a:1b:2c")
    assert (did, src) == ("r1-0a1b2c", "derived"), f"invalid stored falls through: {(did, src)}"
    did, src = mod.resolve_provision_device_id(None, None, None)
    assert (did, src) == ("", ""), f"nothing resolvable -> legacy no-id path: {(did, src)}"
    print("PASS: provision_r1.py persistent-id fallback (P1-4) pure-function tests passed.")
    print("PASS: provision_r1.py room-sync, gateway_vad read-back & 401/500-safe handling tests passed.")
finally:
    srv.shutdown()
PY

echo "[17/19] Running aec_erle.py synthetic-echo self-test (20 dB known cancellation)..."
python3 -I "$ROOT_DIR/tools/aec_erle.py" --self-test > /dev/null

echo "[18/19] Running P0-1 build_apk.sh --release signing guard self-check..."
SIGN_TMP="$(mktemp -d)"
trap 'rm -rf "$SIGN_TMP"' EXIT
touch "$SIGN_TMP/prod.keystore"
printf '%s\n' "prod-ks-secret-2026" > "$SIGN_TMP/ks.pass"
printf '%s\n' "prod-key-secret-2026" > "$SIGN_TMP/key.pass"

expect_fail() {
  local desc="$1"
  shift
  if "$@" >/dev/null 2>&1; then
    echo "FAIL: Expected failure for: $desc" >&2
    exit 1
  fi
}

# 1. --release with no signing env vars MUST hard-fail
expect_fail "--release without env vars" \
  env -u HM_ANDROID_KEYSTORE -u HM_ANDROID_KEY_ALIAS -u HM_ANDROID_KEYSTORE_PASS -u HM_ANDROID_KEY_PASS \
      -u HM_ANDROID_KEYSTORE_PASS_FILE -u HM_ANDROID_KEY_PASS_FILE -u HM_RELEASE_BUILD \
      bash "$ROOT_DIR/tools/build_apk.sh" --release --validate-signing

# 2. HM_RELEASE_BUILD=1 without env vars MUST hard-fail
expect_fail "HM_RELEASE_BUILD=1 without env vars" \
  env -u HM_ANDROID_KEYSTORE -u HM_ANDROID_KEY_ALIAS -u HM_ANDROID_KEYSTORE_PASS -u HM_ANDROID_KEY_PASS \
      -u HM_ANDROID_KEYSTORE_PASS_FILE -u HM_ANDROID_KEY_PASS_FILE HM_RELEASE_BUILD=1 \
      bash "$ROOT_DIR/tools/build_apk.sh" --validate-signing

# 3. --release with androiddebugkey alias MUST hard-fail
expect_fail "--release with androiddebugkey alias" \
  env HM_ANDROID_KEYSTORE="$SIGN_TMP/prod.keystore" HM_ANDROID_KEY_ALIAS="androiddebugkey" \
      HM_ANDROID_KEYSTORE_PASS_FILE="$SIGN_TMP/ks.pass" HM_ANDROID_KEY_PASS_FILE="$SIGN_TMP/key.pass" \
      bash "$ROOT_DIR/tools/build_apk.sh" --release --validate-signing

# 4. --release with default 'android' keystore password MUST hard-fail
expect_fail "--release with default android keystore password" \
  env HM_ANDROID_KEYSTORE="$SIGN_TMP/prod.keystore" HM_ANDROID_KEY_ALIAS="homemate-prod" \
      HM_ANDROID_KEYSTORE_PASS="android" HM_ANDROID_KEY_PASS_FILE="$SIGN_TMP/key.pass" \
      bash "$ROOT_DIR/tools/build_apk.sh" --release --validate-signing

# 5. --release with default 'android' key password MUST hard-fail
expect_fail "--release with default android key password" \
  env HM_ANDROID_KEYSTORE="$SIGN_TMP/prod.keystore" HM_ANDROID_KEY_ALIAS="homemate-prod" \
      HM_ANDROID_KEYSTORE_PASS_FILE="$SIGN_TMP/ks.pass" HM_ANDROID_KEY_PASS="android" \
      bash "$ROOT_DIR/tools/build_apk.sh" --release --validate-signing

# 6. --release with missing keystore file MUST hard-fail
expect_fail "--release with missing keystore file" \
  env HM_ANDROID_KEYSTORE="$SIGN_TMP/missing.keystore" HM_ANDROID_KEY_ALIAS="homemate-prod" \
      HM_ANDROID_KEYSTORE_PASS_FILE="$SIGN_TMP/ks.pass" HM_ANDROID_KEY_PASS_FILE="$SIGN_TMP/key.pass" \
      bash "$ROOT_DIR/tools/build_apk.sh" --release --validate-signing

# 7. --release with explicit prod keystore, non-debug alias, and file:/env: secrets MUST succeed without leaking secrets
RELEASE_OUT="$(
  env HM_ANDROID_KEYSTORE="$SIGN_TMP/prod.keystore" \
      HM_ANDROID_KEY_ALIAS="homemate-prod" \
      HM_ANDROID_KEYSTORE_PASS_FILE="$SIGN_TMP/ks.pass" \
      MY_PROD_KEY_SECRET="super-secret-key-2026" \
      HM_ANDROID_KEY_PASS="env:MY_PROD_KEY_SECRET" \
      bash "$ROOT_DIR/tools/build_apk.sh" --release --validate-signing
)"
if [[ "$RELEASE_OUT" == *"super-secret-key-2026"* || "$RELEASE_OUT" == *"prod-ks-secret-2026"* ]]; then
  echo "FAIL: Signing validation leaked secret value in output" >&2
  exit 1
fi

# 8. Default dev/LAN mode (no --release) preserves backward-compatible local signing fallback
env -u HM_ANDROID_KEYSTORE -u HM_ANDROID_KEY_ALIAS -u HM_ANDROID_KEYSTORE_PASS -u HM_ANDROID_KEY_PASS \
    -u HM_ANDROID_KEYSTORE_PASS_FILE -u HM_ANDROID_KEY_PASS_FILE -u HM_RELEASE_BUILD \
    bash "$ROOT_DIR/tools/build_apk.sh" --validate-signing >/dev/null

echo "PASS: P0-1 build_apk.sh signing guard self-check passed."

echo "[19/19] Running the standalone provision_r1.py suite (audit follow-up wiring)..."
python3 -I "$ROOT_DIR/tools/test_provision_r1.py"
echo "PASS: provision_r1 standalone suite passed."
