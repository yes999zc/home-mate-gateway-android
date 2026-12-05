#!/usr/bin/env bash
# Regenerate the prebuilt first-install downloader DEX (tools/firstinstall/hm-dl.dex).
#
# The provisioning script (tools/provision_r1.py) pushes ONLY this tiny DEX to the device and
# lets it pull the real APKs over HTTP (large adb pushes die mid-flight on the R1). The dex is
# committed so field provisioning never needs an Android build environment; run this script
# ONLY after changing Downloader.java, then commit the regenerated dex + its sha256.
#
# Provenance discipline: every regeneration prints the dex sha256; record it in the PR that
# updates the dex so reviewers can diff the binary artifact against its source.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SRCS=("$SCRIPT_DIR/Downloader.java" "$SCRIPT_DIR/BootInstaller.java")
OUT_DEX="$SCRIPT_DIR/hm-dl.dex"
WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT

fail_with_instructions() {
  cat >&2 <<'EOF'
ERROR: missing toolchain to build the first-install DEX.
Required tools:
  - JDK 11+ (`javac`)              e.g. `brew install --cask temurin`
  - Android d8 (build-tools 28+)   e.g. `brew install --cask android-commandlinetools`
    and set ANDROID_HOME=/opt/homebrew/share/android-commandlinetools
    (or ANDROID_BUILD_TOOLS=<path to a build-tools dir containing d8>)
Then re-run: tools/firstinstall/build_dex.sh
EOF
  exit 1
}

# --- locate javac -----------------------------------------------------------
JAVAC_BIN="$(command -v javac || true)"
if [[ -z "$JAVAC_BIN" ]]; then
  for candidate in "$JAVA_HOME/bin/javac" /usr/bin/javac; do
    [[ -n "$candidate" && -x "$candidate" ]] && JAVAC_BIN="$candidate" && break
  done
fi
if [[ -z "$JAVAC_BIN" ]]; then
  fail_with_instructions
fi

# --- locate d8 (newest available build-tools wins) --------------------------
find_d8() {
  local -a candidates=()
  [[ -n "${ANDROID_BUILD_TOOLS:-}" ]] && candidates+=("$ANDROID_BUILD_TOOLS/d8")
  [[ -n "${ANDROID_HOME:-}" ]] && candidates+=("$ANDROID_HOME"/build-tools/*/d8)
  candidates+=(/opt/homebrew/share/android-commandlinetools/build-tools/*/d8)
  candidates+=("$(command -v d8 || true)")
  # Last match of a version-sorted glob list is the newest; plain `command -v d8` sorts last.
  local best=""
  local c
  for c in "${candidates[@]}"; do
    [[ -x "$c" ]] && best="$c"
  done
  echo "$best"
}

D8_BIN="$(find_d8)"
if [[ -z "$D8_BIN" ]]; then
  fail_with_instructions
fi

# --- locate android.jar for d8 classpath checks (optional but preferred) ----
ANDROID_JAR=""
if [[ -n "${ANDROID_HOME:-}" ]]; then
  ANDROID_JAR="$(ls -1 "$ANDROID_HOME"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -1 || true)"
fi

echo "[1/3] Compiling first-install classes (javac --release 8: Java 8 language, Android-safe APIs only)..."
mkdir -p "$WORK_DIR/classes"
"$JAVAC_BIN" --release 8 -encoding UTF-8 -d "$WORK_DIR/classes" "${SRCS[@]}"

API22_AUDIT="$SCRIPT_DIR/../check_api22_compat.py"
if [[ -f "$API22_AUDIT" ]]; then
  echo "[2/3] Running Android 5.1 (API 22) static bytecode audit on first-install classes..."
  python3 "$API22_AUDIT" "$WORK_DIR/classes"
else
  echo "[2/3] WARNING: tools/check_api22_compat.py not found; skipping API 22 audit."
fi

echo "[3/3] Dexing with $(basename "$D8_BIN") (min-api 21 for the Android 5.1 R1)..."
D8_ARGS=(--release --min-api 21 --output "$WORK_DIR")
[[ -n "$ANDROID_JAR" ]] && D8_ARGS+=(--lib "$ANDROID_JAR")
"$D8_BIN" "${D8_ARGS[@]}" "$WORK_DIR"/classes/homes/mymate/firstinstall/*.class
mv "$WORK_DIR/classes.dex" "$OUT_DEX"

echo "Regenerated: $OUT_DEX ($(wc -c < "$OUT_DEX" | tr -d ' ') bytes)"
if command -v shasum >/dev/null 2>&1; then
  echo "sha256: $(shasum -a 256 "$OUT_DEX" | awk '{print $1}')"
fi
echo "Commit the regenerated dex together with Downloader.java / BootInstaller.java and record the sha256 in the PR body."
