#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
if [[ -z "$SDK" ]]; then
  echo "Set ANDROID_SDK_ROOT or ANDROID_HOME to your Android SDK directory." >&2
  exit 1
fi

BUILD_TOOLS_VERSION="${BUILD_TOOLS_VERSION:-}"
if [[ -z "$BUILD_TOOLS_VERSION" ]]; then
  BUILD_TOOLS_VERSION="$(ls -1 "$SDK/build-tools" | sort -V | tail -n 1)"
fi
PLATFORM="${ANDROID_PLATFORM:-android-35}"
BT="$SDK/build-tools/$BUILD_TOOLS_VERSION"
ANDROID_JAR="$SDK/platforms/$PLATFORM/android.jar"

for f in "$BT/aapt2" "$BT/d8" "$BT/zipalign" "$BT/apksigner" "$ANDROID_JAR"; do
  [[ -x "$f" || -f "$f" ]] || { echo "Missing SDK tool/file: $f" >&2; exit 1; }
done

OUT="$ROOT/build"
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/compiled"
rm -rf "$OUT/classes"/* "$OUT/dex"/* "$OUT/compiled"/*

# Compile Android resources.
find "$ROOT/res" -type f \( -name '*.xml' -o -name '*.png' -o -name '*.jpg' -o -name '*.webp' \) \
  -print0 | xargs -0 -I{} "$BT/aapt2" compile -o "$OUT/compiled" "{}"

# Link resources and generate R.java.
"$BT/aapt2" link -o "$OUT/resources.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$ROOT/AndroidManifest.xml" \
  --java "$OUT/generated" \
  --min-sdk-version 28 \
  --target-sdk-version 35 \
  "$OUT/compiled"/*.flat

# Compile application + generated R.java.
find "$ROOT/src" "$OUT/generated" -name '*.java' -print0 | \
  xargs -0 javac -Xlint:-options -source 8 -target 8 -classpath "$ANDROID_JAR" -d "$OUT/classes"

# Convert bytecode to DEX and package APK.
"$BT/d8" --min-api 28 --lib "$ANDROID_JAR" --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class')

cp "$OUT/resources.apk" "$OUT/LifeVault-unsigned.apk"
(
  cd "$OUT"
  zip -q -j LifeVault-unsigned.apk dex/classes.dex
)

"$BT/zipalign" -f 4 "$OUT/LifeVault-unsigned.apk" "$OUT/LifeVault-aligned.apk"

if [[ -n "${KEYSTORE_FILE:-}" ]]; then
  # Release signing with your permanent keystore (used by CI release.yml).
  : "${KEYSTORE_PASSWORD:?Set KEYSTORE_PASSWORD}" "${KEY_ALIAS:?Set KEY_ALIAS}"
  export KS_PASS="$KEYSTORE_PASSWORD" KEY_PASS="${KEY_PASSWORD:-$KEYSTORE_PASSWORD}"
  APK="$OUT/LifeVault-release.apk"
  "$BT/apksigner" sign --ks "$KEYSTORE_FILE" --ks-key-alias "$KEY_ALIAS" \
    --ks-pass env:KS_PASS --key-pass env:KEY_PASS \
    --out "$APK" "$OUT/LifeVault-aligned.apk"
else
  KEY="$OUT/lifevault-debug.keystore"
  if [[ ! -f "$KEY" ]]; then
    keytool -genkeypair -v -keystore "$KEY" -storepass android \
      -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 \
      -validity 10000 -dname "CN=LifeVault Debug,O=Bain Amigo,C=US" >/dev/null 2>&1
  fi
  APK="$OUT/LifeVault-debug.apk"
  "$BT/apksigner" sign --ks "$KEY" --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android \
    --out "$APK" "$OUT/LifeVault-aligned.apk"
fi

"$BT/apksigner" verify "$APK"
echo "Built: $APK"
