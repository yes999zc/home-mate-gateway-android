#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

# Auto-detect Android SDK root across macOS Homebrew and Linux GitHub Runners.
ANDROID_SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$ANDROID_SDK" || ! -d "$ANDROID_SDK" ]]; then
  for candidate in \
    /opt/homebrew/share/android-commandlinetools \
    /usr/local/lib/android/sdk \
    "${HOME}/Library/Android/sdk" \
    "${HOME}/Android/Sdk"; do
    if [[ -d "$candidate" ]]; then
      ANDROID_SDK="$candidate"
      break
    fi
  done
fi

if [[ -z "$ANDROID_SDK" || ! -d "$ANDROID_SDK" ]]; then
  echo "ERROR: Android SDK not found (checked ANDROID_HOME, ANDROID_SDK_ROOT, and standard paths)." >&2
  exit 1
fi

# Auto-detect Platform (prefer android-35, then android-34, then highest installed).
PLATFORM_VERSION="${ANDROID_PLATFORM_VERSION:-}"
if [[ -z "$PLATFORM_VERSION" ]]; then
  for cand in android-35 android-34; do
    if [[ -f "$ANDROID_SDK/platforms/$cand/android.jar" ]]; then
      PLATFORM_VERSION="$cand"
      break
    fi
  done
  if [[ -z "$PLATFORM_VERSION" && -d "$ANDROID_SDK/platforms" ]]; then
    PLATFORM_VERSION="$(ls -1 "$ANDROID_SDK/platforms" | grep '^android-' | sort -V | tail -n1 || true)"
  fi
fi

ANDROID_JAR="$ANDROID_SDK/platforms/$PLATFORM_VERSION/android.jar"
if [[ ! -f "$ANDROID_JAR" ]]; then
  echo "ERROR: android.jar not found at $ANDROID_JAR" >&2
  exit 1
fi

# Auto-detect Build-Tools (prefer 35.0.0, then highest installed containing aapt2).
BUILD_TOOLS_VERSION="${ANDROID_BUILD_TOOLS_VERSION:-}"
if [[ -z "$BUILD_TOOLS_VERSION" ]]; then
  if [[ -x "$ANDROID_SDK/build-tools/35.0.0/aapt2" ]]; then
    BUILD_TOOLS_VERSION="35.0.0"
  elif [[ -d "$ANDROID_SDK/build-tools" ]]; then
    for bt in $(ls -1 "$ANDROID_SDK/build-tools" | sort -Vr); do
      if [[ -x "$ANDROID_SDK/build-tools/$bt/aapt2" ]]; then
        BUILD_TOOLS_VERSION="$bt"
        break
      fi
    done
  fi
fi

AAPT2="$ANDROID_SDK/build-tools/$BUILD_TOOLS_VERSION/aapt2"
if [[ ! -x "$AAPT2" ]]; then
  echo "ERROR: aapt2 not found at $AAPT2" >&2
  exit 1
fi

OUT_DIR="$ROOT_DIR/build/all-classes-api22"
RES_ZIP="$OUT_DIR/res.zip"
GEN_DIR="$OUT_DIR/generated-r"
CLASSES_DIR="$OUT_DIR/classes"
LINKED_APK="$OUT_DIR/linked.apk"

rm -rf "$OUT_DIR"
mkdir -p "$GEN_DIR" "$CLASSES_DIR"

echo "Compiling all app/src/main/java sources with $PLATFORM_VERSION / build-tools $BUILD_TOOLS_VERSION..."
"$AAPT2" compile --dir "$ROOT_DIR/app/src/main/res" -o "$RES_ZIP"
"$AAPT2" link \
  -I "$ANDROID_JAR" \
  --manifest "$ROOT_DIR/app/src/main/AndroidManifest.xml" \
  --java "$GEN_DIR" \
  --min-sdk-version 21 \
  --target-sdk-version 34 \
  -o "$LINKED_APK" \
  "$RES_ZIP"

MAIN_SOURCES=()
while IFS= read -r -d '' file; do
  MAIN_SOURCES+=("$file")
done < <(find "$ROOT_DIR/app/src/main/java" -name "*.java" -print0 | sort -z)

GEN_SOURCES=()
while IFS= read -r -d '' file; do
  GEN_SOURCES+=("$file")
done < <(find "$GEN_DIR" -name "*.java" -print0 | sort -z)

echo "Found ${#MAIN_SOURCES[@]} main Java source(s) + ${#GEN_SOURCES[@]} generated R source(s)."
javac --release 11 \
  -encoding UTF-8 \
  -cp "$ANDROID_JAR" \
  -d "$CLASSES_DIR" \
  "${MAIN_SOURCES[@]}" \
  "${GEN_SOURCES[@]}"

python3 "$ROOT_DIR/tools/check_api22_compat.py" "$CLASSES_DIR"
