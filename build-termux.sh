#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

APP_NAME="AURA"
BUILD_DIR="$SCRIPT_DIR/build"
DIST_DIR="$SCRIPT_DIR/dist"
CACHE_DIR="${HOME:-$SCRIPT_DIR}/.cache/antigravity-ide"
KEYSTORE="$SCRIPT_DIR/debug.keystore"
PLATFORM_URLS=(
  "https://dl.google.com/android/repository/platform-34-ext7_r03.zip"
  "https://dl.google.com/android/repository/platform-34-ext7_r02.zip"
)

# Opt-in only: allow-external-apps lets other apps with the RUN_COMMAND permission run commands in Termux.
# Enable with: AURA_ENABLE_TERMUX_BRIDGE=1 bash build-termux.sh
if [ "${AURA_ENABLE_TERMUX_BRIDGE:-0}" = "1" ] && { [ -d "${HOME}/.termux" ] || [ -n "${PREFIX:-}" ]; }; then
  mkdir -p "${HOME}/.termux"
  if ! grep -q "^allow-external-apps=true" "${HOME}/.termux/termux.properties" 2>/dev/null; then
    echo "allow-external-apps=true" >> "${HOME}/.termux/termux.properties"
    command -v termux-reload-settings >/dev/null 2>&1 && termux-reload-settings || true
  fi
fi

echo "==> Building $APP_NAME APK" 

# [1/5] Tools check
NEEDED_PKGS=()
command -v javac >/dev/null 2>&1 || NEEDED_PKGS+=(openjdk-17)
command -v aapt2 >/dev/null 2>&1 || NEEDED_PKGS+=(aapt2)
command -v d8 >/dev/null 2>&1 || NEEDED_PKGS+=(d8)
command -v apksigner >/dev/null 2>&1 || NEEDED_PKGS+=(apksigner)
command -v zip >/dev/null 2>&1 || NEEDED_PKGS+=(zip)
command -v unzip >/dev/null 2>&1 || NEEDED_PKGS+=(unzip)
command -v curl >/dev/null 2>&1 || NEEDED_PKGS+=(curl)

if [ ${#NEEDED_PKGS[@]} -gt 0 ]; then
  if command -v pkg >/dev/null 2>&1; then
    echo "[1/5] Installing build tools: ${NEEDED_PKGS[*]}"
    pkg update -y || true
    pkg install -y "${NEEDED_PKGS[@]}"
  else
    echo "ERROR: Missing build tools: ${NEEDED_PKGS[*]}" >&2
    exit 1
  fi
fi

# [2/5] Locate cached full android.jar (with resources.arsc)
has_android_resources() {
  local jar="$1"
  [ -f "$jar" ] && unzip -l "$jar" resources.arsc >/dev/null 2>&1
}

find_full_android_jar() {
  local candidates=(
    "${ANDROID_JAR:-}"
    "$CACHE_DIR/android-34.jar"
    "$SCRIPT_DIR/.cache/android-34.jar"
    "${PREFIX:-/data/data/com.termux/files/usr}/share/aapt/android.jar"
    "${PREFIX:-/data/data/com.termux/files/usr}/share/java/android.jar"
  )
  for c in "${candidates[@]}"; do
    if [ -n "$c" ] && has_android_resources "$c"; then
      echo "$c"
      return 0
    fi
  done
  return 1
}

ANDROID_JAR_PATH="$(find_full_android_jar || true)"
if [ -z "$ANDROID_JAR_PATH" ]; then
  mkdir -p "$CACHE_DIR"
  CACHED_JAR="$CACHE_DIR/android-34.jar"
  TMP_ZIP="$CACHE_DIR/platform-34.zip"
  echo "[2/5] Downloading Android SDK Platform 34 (one-time cache)..."
  for url in "${PLATFORM_URLS[@]}"; do
    if curl -fL --retry 2 --progress-bar "$url" -o "$TMP_ZIP"; then
      rm -f "$CACHE_DIR/android.jar"
      if unzip -j -o -q "$TMP_ZIP" '*/android.jar' -d "$CACHE_DIR" && has_android_resources "$CACHE_DIR/android.jar"; then
        mv "$CACHE_DIR/android.jar" "$CACHED_JAR"
        rm -f "$TMP_ZIP"
        ANDROID_JAR_PATH="$CACHED_JAR"
        break
      fi
      rm -f "$CACHE_DIR/android.jar" "$TMP_ZIP"
    fi
  done
fi

if [ -z "$ANDROID_JAR_PATH" ]; then
  echo "ERROR: Could not obtain android.jar with resources.arsc." >&2
  exit 1
fi

rm -rf "$BUILD_DIR" "$DIST_DIR"
mkdir -p "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$DIST_DIR"

# [3/5] Compile & link resources + assets
echo "[3/5] Packaging resources & UI assets..."
aapt2 compile --dir "$SCRIPT_DIR/res" -o "$BUILD_DIR/res.zip"
aapt2 link \
  -I "$ANDROID_JAR_PATH" \
  --manifest "$SCRIPT_DIR/AndroidManifest.xml" \
  -A "$SCRIPT_DIR/assets" \
  --java "$BUILD_DIR/gen" \
  --auto-add-overlay \
  -o "$BUILD_DIR/unsigned.apk" \
  "$BUILD_DIR/res.zip"

# [4/5] Compile Java & Dex
echo "[4/5] Compiling Java & converting to DEX..."
JAVA_FILES=()
while IFS= read -r f; do JAVA_FILES+=("$f"); done < <(find "$BUILD_DIR/gen" "$SCRIPT_DIR/src" -name "*.java")
javac -source 1.8 -target 1.8 -encoding UTF-8 -classpath "$ANDROID_JAR_PATH" -d "$BUILD_DIR/classes" "${JAVA_FILES[@]}"

CLASS_FILES=()
while IFS= read -r f; do CLASS_FILES+=("$f"); done < <(find "$BUILD_DIR/classes" -name "*.class")
d8 --min-api 26 --lib "$ANDROID_JAR_PATH" --output "$BUILD_DIR/dex" "${CLASS_FILES[@]}"
zip -j -q -u "$BUILD_DIR/unsigned.apk" "$BUILD_DIR/dex/"*.dex

# [5/5] Align & Sign APK
echo "[5/5] Signing APK..."
ALIGNED_APK="$BUILD_DIR/aligned.apk"
if command -v zipalign >/dev/null 2>&1; then
  zipalign -p -f 4 "$BUILD_DIR/unsigned.apk" "$ALIGNED_APK"
else
  cp "$BUILD_DIR/unsigned.apk" "$ALIGNED_APK"
fi

if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v -keystore "$KEYSTORE" -storepass android -alias androiddebugkey -keypass android \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=AURA IDE,O=Local,C=US" >/dev/null 2>&1
fi

FINAL_APK="$DIST_DIR/${APP_NAME}.apk"
apksigner sign \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --ks "$KEYSTORE" \
  --ks-pass pass:android \
  --key-pass pass:android \
  --ks-key-alias androiddebugkey \
  --out "$FINAL_APK" \
  "$ALIGNED_APK"

echo ""
echo "========================================"
echo "  BUILD SUCCESSFUL!"
echo "  APK: $FINAL_APK"
if [ -d "/storage/emulated/0/Download" ] && [ -w "/storage/emulated/0/Download" ]; then
  cp "$FINAL_APK" "/storage/emulated/0/Download/${APP_NAME}.apk"
  echo "  Saved: /storage/emulated/0/Download/${APP_NAME}.apk"
  if command -v termux-open >/dev/null 2>&1; then
    echo "  Launching Android Installer..."
    termux-open "/storage/emulated/0/Download/${APP_NAME}.apk" || true
  fi
fi
echo "========================================"
