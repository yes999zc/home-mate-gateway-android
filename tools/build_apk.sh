#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

RELEASE_BUILD=0
VALIDATE_SIGNING_ONLY=0
if [[ "${HM_RELEASE_BUILD:-0}" == "1" || "${HM_RELEASE_BUILD:-}" == "true" ]]; then
  RELEASE_BUILD=1
fi

for arg in "$@"; do
  case "$arg" in
    --release)
      RELEASE_BUILD=1
      ;;
    --validate-signing)
      VALIDATE_SIGNING_ONLY=1
      ;;
    -h|--help)
      cat <<'USAGE'
Usage: ./tools/build_apk.sh [--release] [--validate-signing]

Signing environment variables:
  HM_ANDROID_KEYSTORE           Path to signing keystore. --release mode: required. Dev mode:
                                optional override of the PINNED default
                                <repo>/build/keystore/android-release.keystore
  HM_ANDROID_KEY_ALIAS          Key alias inside keystore (required & non-debug in --release mode)
  HM_ANDROID_KEYSTORE_PASS      Keystore password, or env:<VAR> / file:<PATH>
  HM_ANDROID_KEYSTORE_PASS_FILE Path to file containing keystore password
  HM_ANDROID_KEY_PASS           Key password, or env:<VAR> / file:<PATH>
  HM_ANDROID_KEY_PASS_FILE      Path to file containing key password
  HM_RELEASE_BUILD=1            Equivalent to --release

Flags:
  --release           Require explicit production signing credentials; refuse androiddebugkey / android.
  --validate-signing  Validate signing configuration and exit without building APKs.
USAGE
      exit 0
      ;;
    *)
      echo "ERROR: Unknown argument: $arg" >&2
      exit 2
      ;;
  esac
done

# Resolve a signing password without ever placing secrets in command-line arguments (safe from ps/history).
# Sets global RESOLVED_PASS_ARG (apksigner spec: env:<VAR> or file:<PATH>) and RESOLVED_PASS_VALUE (in-memory only).
resolve_signing_password() {
  local label="$1"
  local raw_var="$2"
  local file_var="$3"
  local internal_env_var="$4"
  local dev_fallback_arg="${5:-}"
  local dev_fallback_val="${6:-}"

  local pass_file="${!file_var:-}"
  local raw_val="${!raw_var:-}"
  local secret_val=""
  local pass_arg=""

  if [[ -n "$pass_file" ]]; then
    if [[ ! -r "$pass_file" ]]; then
      echo "ERROR: ${file_var} is not readable: $pass_file" >&2
      exit 1
    fi
    IFS= read -r secret_val < "$pass_file" || true
    secret_val="${secret_val%$'\r'}"
    if [[ -z "$secret_val" ]]; then
      echo "ERROR: ${file_var} is empty: $pass_file" >&2
      exit 1
    fi
    pass_arg="file:${pass_file}"
  elif [[ -n "$raw_val" ]]; then
    if [[ "$raw_val" == env:* ]]; then
      local ref_var="${raw_val#env:}"
      if [[ ! "$ref_var" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]]; then
        echo "ERROR: Invalid env: variable reference in ${raw_var}" >&2
        exit 1
      fi
      secret_val="${!ref_var:-}"
      if [[ -z "$secret_val" ]]; then
        echo "ERROR: Referenced signing env var ${ref_var} (via ${raw_var}) is empty or unset" >&2
        exit 1
      fi
      export "$ref_var"
      pass_arg="env:${ref_var}"
    elif [[ "$raw_val" == file:* ]]; then
      local ref_file="${raw_val#file:}"
      if [[ ! -r "$ref_file" ]]; then
        echo "ERROR: Referenced signing password file (via ${raw_var}) is not readable: $ref_file" >&2
        exit 1
      fi
      IFS= read -r secret_val < "$ref_file" || true
      secret_val="${secret_val%$'\r'}"
      if [[ -z "$secret_val" ]]; then
        echo "ERROR: Referenced signing password file (via ${raw_var}) is empty: $ref_file" >&2
        exit 1
      fi
      pass_arg="file:${ref_file}"
    elif [[ "$raw_val" == pass:* ]]; then
      secret_val="${raw_val#pass:}"
      if [[ -z "$secret_val" ]]; then
        echo "ERROR: Empty pass: value in ${raw_var}" >&2
        exit 1
      fi
      printf -v "$internal_env_var" '%s' "$secret_val"
      export "$internal_env_var"
      pass_arg="env:${internal_env_var}"
    else
      secret_val="$raw_val"
      export "$raw_var"
      pass_arg="env:${raw_var}"
    fi
  else
    if [[ "$RELEASE_BUILD" -eq 1 ]]; then
      echo "ERROR: --release build requires explicit ${label} password via ${raw_var} or ${file_var}." >&2
      exit 1
    fi
    if [[ -n "$dev_fallback_arg" ]]; then
      pass_arg="$dev_fallback_arg"
      secret_val="$dev_fallback_val"
    else
      secret_val="android"
      printf -v "$internal_env_var" '%s' "$secret_val"
      export "$internal_env_var"
      pass_arg="env:${internal_env_var}"
    fi
  fi

  if [[ "$RELEASE_BUILD" -eq 1 && "$secret_val" == "android" ]]; then
    echo "ERROR: --release build refuses default 'android' ${label} password. Provide a production secret." >&2
    exit 1
  fi

  RESOLVED_PASS_ARG="$pass_arg"
  RESOLVED_PASS_VALUE="$secret_val"
}

if [[ "$RELEASE_BUILD" -eq 1 ]]; then
  KEYSTORE="${HM_ANDROID_KEYSTORE:-}"
  KEY_ALIAS="${HM_ANDROID_KEY_ALIAS:-}"
  if [[ -z "$KEYSTORE" ]]; then
    echo "ERROR: --release build requires explicit HM_ANDROID_KEYSTORE path." >&2
    exit 1
  fi
  if [[ ! -f "$KEYSTORE" ]]; then
    echo "ERROR: --release keystore file does not exist: $KEYSTORE" >&2
    exit 1
  fi
  if [[ -z "$KEY_ALIAS" ]]; then
    echo "ERROR: --release build requires explicit HM_ANDROID_KEY_ALIAS." >&2
    exit 1
  fi
  KEY_ALIAS_LOWER="$(printf '%s' "$KEY_ALIAS" | tr '[:upper:]' '[:lower:]')"
  if [[ "$KEY_ALIAS_LOWER" == "androiddebugkey" ]]; then
    echo "ERROR: --release build refuses debug alias 'androiddebugkey'. Provide a production key alias." >&2
    exit 1
  fi
  resolve_signing_password "keystore" "HM_ANDROID_KEYSTORE_PASS" "HM_ANDROID_KEYSTORE_PASS_FILE" "_HM_KS_PASS_SECRET"
  KS_PASS_ARG="$RESOLVED_PASS_ARG"
  KS_PASS_VAL="$RESOLVED_PASS_VALUE"

  resolve_signing_password "key" "HM_ANDROID_KEY_PASS" "HM_ANDROID_KEY_PASS_FILE" "_HM_KEY_PASS_SECRET"
  KEY_PASS_ARG="$RESOLVED_PASS_ARG"
  KEY_PASS_VAL="$RESOLVED_PASS_VALUE"
else
  # Local dev/LAN build: the keystore is PINNED to a fixed path resolved from this checkout so
  # a different $HOME / sandbox can never silently mint a NEW signing identity (which breaks
  # incremental OTA self-install with INSTALL_FAILED_UPDATE_INCOMPATIBLE). Single override:
  # HM_ANDROID_KEYSTORE. The keystore is never copied, never committed (*.keystore and build/
  # are gitignored) and its contents/passwords are never printed.
  KEYSTORE="${HM_ANDROID_KEYSTORE:-$ROOT_DIR/build/keystore/android-release.keystore}"
  KEY_ALIAS="${HM_ANDROID_KEY_ALIAS:-androiddebugkey}"

  resolve_signing_password "keystore" "HM_ANDROID_KEYSTORE_PASS" "HM_ANDROID_KEYSTORE_PASS_FILE" "_HM_DEV_KS_PASS"
  KS_PASS_ARG="$RESOLVED_PASS_ARG"
  KS_PASS_VAL="$RESOLVED_PASS_VALUE"

  if [[ -n "${HM_ANDROID_KEYSTORE_PASS:-}" || -n "${HM_ANDROID_KEYSTORE_PASS_FILE:-}" ]]; then
    resolve_signing_password "key" "HM_ANDROID_KEY_PASS" "HM_ANDROID_KEY_PASS_FILE" "_HM_DEV_KEY_PASS" "$KS_PASS_ARG" "$KS_PASS_VAL"
  else
    resolve_signing_password "key" "HM_ANDROID_KEY_PASS" "HM_ANDROID_KEY_PASS_FILE" "_HM_DEV_KEY_PASS"
  fi
  KEY_PASS_ARG="$RESOLVED_PASS_ARG"
  KEY_PASS_VAL="$RESOLVED_PASS_VALUE"
fi

if [[ "$VALIDATE_SIGNING_ONLY" -eq 1 ]]; then
  echo "OK: Signing configuration valid (release=${RELEASE_BUILD}, alias=${KEY_ALIAS}, ks_pass=${KS_PASS_ARG}, key_pass=${KEY_PASS_ARG})."
  exit 0
fi

ANDROID_SDK="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
BUILD_TOOLS_VERSION="${ANDROID_BUILD_TOOLS_VERSION:-35.0.0}"
PLATFORM_VERSION="${ANDROID_PLATFORM_VERSION:-android-35}"

AAPT2="$ANDROID_SDK/build-tools/$BUILD_TOOLS_VERSION/aapt2"
D8="$ANDROID_SDK/build-tools/$BUILD_TOOLS_VERSION/d8"
ZIPALIGN="$ANDROID_SDK/build-tools/$BUILD_TOOLS_VERSION/zipalign"
APKSIGNER="$ANDROID_SDK/build-tools/$BUILD_TOOLS_VERSION/apksigner"
ANDROID_JAR="$ANDROID_SDK/platforms/$PLATFORM_VERSION/android.jar"

if [[ ! -f "$ANDROID_JAR" ]]; then
  echo "ERROR: android.jar not found at $ANDROID_JAR" >&2
  exit 1
fi

MANIFEST="$ROOT_DIR/app/src/main/AndroidManifest.xml"
VERSION_CODE=$(sed -n 's/.*android:versionCode="\([0-9]*\)".*/\1/p' "$MANIFEST" | head -n1)
VERSION_NAME=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$MANIFEST" | head -n1)
VERSION_CODE="${VERSION_CODE:-400}"
VERSION_NAME="${VERSION_NAME:-2.0.0}"

BUILD_DIR="$ROOT_DIR/build"
RES_ZIP="$BUILD_DIR/intermediates/res.zip"
GEN_DIR="$BUILD_DIR/generated/r"
CLASSES_DIR="$BUILD_DIR/intermediates/classes"
DEX_DIR="$BUILD_DIR/intermediates/dex"
APK_OUT_DIR="$BUILD_DIR/outputs/apk"
UNSIGNED_APK="$BUILD_DIR/intermediates/unsigned.apk"
ALIGNED_APK="$BUILD_DIR/intermediates/aligned.apk"
FINAL_APK="$APK_OUT_DIR/HomeMate-Gateway-debug.apk"
RELEASE_SLIM_APK="$APK_OUT_DIR/HomeMate-Gateway-v${VERSION_NAME}-slim.apk"
RELEASE_FULL_APK="$APK_OUT_DIR/HomeMate-Gateway-v${VERSION_NAME}-full-arm64.apk"
RELEASE_UNIVERSAL_APK="$APK_OUT_DIR/HomeMate-Gateway-v${VERSION_NAME}-universal.apk"

# Pinned-keystore loud failure (replaces the old dev-only auto-generation + debug-keystore
# copy, both of which silently produced a DIFFERENT signing identity in a fresh $HOME or
# sandbox). Release mode already verified the keystore exists above; dev mode must not build
# without the pinned identity either. --validate-signing exits before this point so CI can
# validate configuration without any keystore material.
if [[ ! -f "$KEYSTORE" ]]; then
  echo "ERROR: Signing keystore not found at the pinned path: $KEYSTORE" >&2
  echo "       Restore the keystore there, or point HM_ANDROID_KEYSTORE at it, then retry." >&2
  echo "       It is never auto-generated, copied or committed (a new identity would break" >&2
  echo "       incremental installs with INSTALL_FAILED_UPDATE_INCOMPATIBLE)." >&2
  exit 1
fi

# Prefer 16KB page alignment (-P 16) when supported by zipalign (Android 15+ compatibility)
ZIPALIGN_FLAGS=(-f -p 4)
if "$ZIPALIGN" -h 2>&1 | grep -q -- "-P"; then
  ZIPALIGN_FLAGS=(-f -P 16 4)
fi

rm -rf "$BUILD_DIR/intermediates" "$BUILD_DIR/generated"
mkdir -p "$BUILD_DIR/intermediates" "$GEN_DIR" "$CLASSES_DIR" "$DEX_DIR" "$APK_OUT_DIR"

echo "[1/6] Compiling Android resources with aapt2 (v${VERSION_NAME} / code ${VERSION_CODE})..."
"$AAPT2" compile --dir "$ROOT_DIR/app/src/main/res" -o "$RES_ZIP"

"$AAPT2" link \
  -I "$ANDROID_JAR" \
  --manifest "$MANIFEST" \
  --java "$GEN_DIR" \
  --min-sdk-version 21 \
  --target-sdk-version 34 \
  -o "$UNSIGNED_APK" \
  "$RES_ZIP"

echo "[2/6] Compiling Java sources with javac..."
JAVA_SOURCES=()
while IFS= read -r -d '' file; do
  JAVA_SOURCES+=("$file")
done < <(find "$ROOT_DIR/app/src/main/java" "$GEN_DIR" -name "*.java" -print0)

javac --release 11 \
  -encoding UTF-8 \
  -cp "$ANDROID_JAR" \
  -d "$CLASSES_DIR" \
  "${JAVA_SOURCES[@]}"

if [[ -f "$ROOT_DIR/tools/check_api22_compat.py" ]]; then
  python3 "$ROOT_DIR/tools/check_api22_compat.py" "$CLASSES_DIR"
fi

echo "[3/6] Converting JVM bytecode to Dalvik DEX with d8..."
CLASS_FILES=()
while IFS= read -r -d '' file; do
  CLASS_FILES+=("$file")
done < <(find "$CLASSES_DIR" -name "*.class" -print0)

"$D8" --min-api 21 \
  --lib "$ANDROID_JAR" \
  --output "$DEX_DIR" \
  "${CLASS_FILES[@]}"

echo "[4/6] Packaging classes.dex, legal notices & signing slim APK..."
(cd "$DEX_DIR" && zip -q "$UNSIGNED_APK" classes.dex)
NOTICE_STAGE="$BUILD_DIR/intermediates/notice_stage"
rm -rf "$NOTICE_STAGE" && mkdir -p "$NOTICE_STAGE/assets"
for nf in LICENSE LICENSE-PROTOCOL-APACHE-2.0 LICENSING.md THIRD_PARTY_NOTICES.md; do
  if [[ -f "$ROOT_DIR/$nf" ]]; then
    cp "$ROOT_DIR/$nf" "$NOTICE_STAGE/assets/$nf"
  fi
done
(cd "$NOTICE_STAGE" && zip -q -r "$UNSIGNED_APK" assets)
"$ZIPALIGN" "${ZIPALIGN_FLAGS[@]}" "$UNSIGNED_APK" "$ALIGNED_APK"

"$APKSIGNER" sign \
  --ks "$KEYSTORE" \
  --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "$KS_PASS_ARG" \
  --key-pass "$KEY_PASS_ARG" \
  --out "$FINAL_APK" \
  "$ALIGNED_APK"

"$APKSIGNER" verify --verbose "$FINAL_APK" >/dev/null
cp "$FINAL_APK" "$RELEASE_SLIM_APK"
SLIM_SIZE=$(stat -f%z "$RELEASE_SLIM_APK" 2>/dev/null || stat -c%s "$RELEASE_SLIM_APK")
echo "  -> Built slim APK: $RELEASE_SLIM_APK (${SLIM_SIZE} bytes)"

# [5/6] Package Official Android NDK JNI Sherpa-ONNX (libsherpa-onnx-jni.so) + WenetSpeech Zipformer int8 model + Silero VAD
KWS_BUNDLE_DIR="${HM_KWS_BUNDLE_DIR:-$HOME/.home-mate/kws-build/bundle}"
SHERPA_AAR_DIR="${HM_SHERPA_AAR_DIR:-$HOME/.home-mate/android-deps/sherpa-aar}"
# Gateway Silero VAD model (issue #40). Same audited file the Linux gateway pins
# (Core hm-release manifest.rs SILERO_VAD_SHA256); the build refuses a different file.
VAD_MODEL_FILE="${HM_VAD_MODEL:-$KWS_BUNDLE_DIR/model/silero_vad.onnx}"
VAD_MODEL_SHA256="9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"

if [[ -d "$KWS_BUNDLE_DIR/model" && -f "$SHERPA_AAR_DIR/jni/arm64-v8a/libsherpa-onnx-jni.so" ]]; then
  echo "[5/6] Packaging Android NDK JNI Sherpa-ONNX (arm64-v8a) & WenetSpeech KWS model..."
  STAGE_DIR="$BUILD_DIR/intermediates/full_stage"
  rm -rf "$STAGE_DIR"
  mkdir -p "$STAGE_DIR/assets/kws/model" "$STAGE_DIR/lib/arm64-v8a"
  cp "$UNSIGNED_APK" "$BUILD_DIR/intermediates/unsigned-full.apk"

  for mf in tokens.txt \
            encoder-epoch-13-avg-2-chunk-16-left-64.int8.onnx \
            decoder-epoch-13-avg-2-chunk-16-left-64.onnx \
            joiner-epoch-13-avg-2-chunk-16-left-64.int8.onnx; do
    cp "$KWS_BUNDLE_DIR/model/$mf" "$STAGE_DIR/assets/kws/model/$mf"
  done

  # Silero VAD model: sha256-pinned, uncompressed (AssetManager openFd length check).
  if [[ -f "$VAD_MODEL_FILE" ]]; then
    VAD_ACTUAL_SHA256="$(shasum -a 256 "$VAD_MODEL_FILE" 2>/dev/null | awk '{print $1}')"
    if [[ "$VAD_ACTUAL_SHA256" != "$VAD_MODEL_SHA256" ]]; then
      echo "ERROR: silero_vad.onnx sha256 mismatch: expected $VAD_MODEL_SHA256, got ${VAD_ACTUAL_SHA256:-none} ($VAD_MODEL_FILE)" >&2
      exit 1
    fi
    cp "$VAD_MODEL_FILE" "$STAGE_DIR/assets/kws/model/silero_vad.onnx"
    echo "  -> Silero VAD model verified (${VAD_MODEL_SHA256:0:12}...) and staged"
  else
    echo "  -> WARNING: silero_vad.onnx not found at $VAD_MODEL_FILE; gateway_vad stays OFF in this APK."
  fi

  # Build guard (pre-verification A, enforced on every build): every native method declared in
  # Vad.java must exist as a Java_com_k2fsa_sherpa_onnx_Vad_* symbol in EVERY packaged .so.
  # `nm -D --defined-only` on a stripped/missing export fails the build before it ships.
  NM_BIN="${NM_BIN:-nm}"
  VAD_NATIVES_EXPECTED=9
  for so_abi in arm64-v8a armeabi-v7a; do
    SO_PATH="$SHERPA_AAR_DIR/jni/$so_abi/libsherpa-onnx-jni.so"
    [[ -f "$SO_PATH" ]] || continue
    VAD_SYMBOLS="$("$NM_BIN" -D --defined-only "$SO_PATH" 2>/dev/null | awk '{print $NF}' | grep -c '^Java_com_k2fsa_sherpa_onnx_Vad_' || true)"
    if [[ "$VAD_SYMBOLS" -lt "$VAD_NATIVES_EXPECTED" ]]; then
      echo "ERROR: $SO_PATH exports only $VAD_SYMBOLS Vad_* JNI symbols (need >= $VAD_NATIVES_EXPECTED for Vad.java); refusing to package." >&2
      exit 1
    fi
    echo "  -> JNI guard OK: $so_abi libsherpa-onnx-jni.so exports $VAD_SYMBOLS Java_com_k2fsa_sherpa_onnx_Vad_* symbols"
  done

  if [[ -d "$ROOT_DIR/app/src/pet/assets/pet" ]]; then
    cp -R "$ROOT_DIR/app/src/pet/assets/pet" "$STAGE_DIR/assets/"
  fi

  cp "$SHERPA_AAR_DIR/jni/arm64-v8a/libsherpa-onnx-jni.so" "$STAGE_DIR/lib/arm64-v8a/libsherpa-onnx-jni.so"

  # Store KWS model assets uncompressed (-0) so AssetManager.openFd().getLength() verifies exact byte sizes (L-5)
  (cd "$STAGE_DIR" && zip -q -0 -r "$BUILD_DIR/intermediates/unsigned-full.apk" assets/kws/model)
  (cd "$STAGE_DIR" && zip -q -r "$BUILD_DIR/intermediates/unsigned-full.apk" lib $( [[ -d assets/pet ]] && echo assets/pet ))
  "$ZIPALIGN" "${ZIPALIGN_FLAGS[@]}" "$BUILD_DIR/intermediates/unsigned-full.apk" "$BUILD_DIR/intermediates/aligned-full.apk"

  echo "[6/6] Signing arm64-v8a & universal JNI offline KWS APKs..."
  "$APKSIGNER" sign \
    --ks "$KEYSTORE" \
    --ks-key-alias "$KEY_ALIAS" \
    --ks-pass "$KS_PASS_ARG" \
    --key-pass "$KEY_PASS_ARG" \
    --out "$RELEASE_FULL_APK" \
    "$BUILD_DIR/intermediates/aligned-full.apk"

  "$APKSIGNER" verify --verbose "$RELEASE_FULL_APK" >/dev/null
  FULL_SIZE=$(stat -f%z "$RELEASE_FULL_APK" 2>/dev/null || stat -c%s "$RELEASE_FULL_APK")
  echo "  -> Built arm64-v8a JNI offline KWS APK: $RELEASE_FULL_APK (${FULL_SIZE} bytes)"

  if [[ -f "$SHERPA_AAR_DIR/jni/armeabi-v7a/libsherpa-onnx-jni.so" ]]; then
    mkdir -p "$STAGE_DIR/lib/armeabi-v7a"
    cp "$SHERPA_AAR_DIR/jni/armeabi-v7a/libsherpa-onnx-jni.so" "$STAGE_DIR/lib/armeabi-v7a/libsherpa-onnx-jni.so"
    cp "$UNSIGNED_APK" "$BUILD_DIR/intermediates/unsigned-univ.apk"
    (cd "$STAGE_DIR" && zip -q -0 -r "$BUILD_DIR/intermediates/unsigned-univ.apk" assets/kws/model)
    (cd "$STAGE_DIR" && zip -q -r "$BUILD_DIR/intermediates/unsigned-univ.apk" lib $( [[ -d assets/pet ]] && echo assets/pet ))
    "$ZIPALIGN" "${ZIPALIGN_FLAGS[@]}" "$BUILD_DIR/intermediates/unsigned-univ.apk" "$BUILD_DIR/intermediates/aligned-univ.apk"
    "$APKSIGNER" sign \
      --ks "$KEYSTORE" \
      --ks-key-alias "$KEY_ALIAS" \
      --ks-pass "$KS_PASS_ARG" \
      --key-pass "$KEY_PASS_ARG" \
      --out "$RELEASE_UNIVERSAL_APK" \
      "$BUILD_DIR/intermediates/aligned-univ.apk"
    "$APKSIGNER" verify --verbose "$RELEASE_UNIVERSAL_APK" >/dev/null
    cp -f "$RELEASE_UNIVERSAL_APK" "$APK_OUT_DIR/hm.apk"
    UNIV_SIZE=$(stat -f%z "$RELEASE_UNIVERSAL_APK" 2>/dev/null || stat -c%s "$RELEASE_UNIVERSAL_APK")
    echo "  -> Built universal (arm64+armv7) JNI offline KWS APK: $RELEASE_UNIVERSAL_APK (${UNIV_SIZE} bytes)"
  else
    cp -f "$RELEASE_FULL_APK" "$APK_OUT_DIR/hm.apk"
  fi

  cat > "$APK_OUT_DIR/version.json" <<EOF
{
  "version_code": ${VERSION_CODE},
  "version_name": "${VERSION_NAME}",
  "apk_url": "hm.apk",
  "notes": "v${VERSION_NAME}: A1 R1 voice front-end (per-class keyword handling via KwsDeploy.intents, retreat self-hear guard with playback overlap, block-aligned gateway Silero VAD + gateway_vad capability, duplex single-writer fix, Core audio_eq applied via R1AudioEqController with honest receipts, dev-only hardware AEC probe, stable provisioned device id via system settings) on top of the v2.5.x R1 device module."
}
EOF
else
  echo "[5/6] Local KWS model or Sherpa-ONNX Android AAR not found; skipped JNI offline bundle."
fi

# Auto-generate SHA256SUMS.txt for all built artifacts of this version (L-4)
SHA256_CMD=""
if command -v shasum >/dev/null 2>&1; then
  SHA256_CMD="shasum -a 256"
elif command -v sha256sum >/dev/null 2>&1; then
  SHA256_CMD="sha256sum"
fi
if [[ -n "$SHA256_CMD" ]]; then
  (
    cd "$APK_OUT_DIR"
    SUM_TARGETS=()
    for f in "hm.apk" \
             "HomeMate-Gateway-v${VERSION_NAME}-full-arm64.apk" \
             "HomeMate-Gateway-v${VERSION_NAME}-slim.apk" \
             "HomeMate-Gateway-v${VERSION_NAME}-universal.apk"; do
      if [[ -f "$f" ]]; then
        SUM_TARGETS+=("$f")
      fi
    done
    if [[ "${#SUM_TARGETS[@]}" -gt 0 ]]; then
      $SHA256_CMD "${SUM_TARGETS[@]}" > SHA256SUMS.txt
      echo "  -> Generated $APK_OUT_DIR/SHA256SUMS.txt (${#SUM_TARGETS[@]} APKs)"
    fi
  )
fi

echo "SUCCESS: v${VERSION_NAME} (code ${VERSION_CODE}) APK build complete."
