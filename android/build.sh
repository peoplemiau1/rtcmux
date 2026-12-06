#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-/opt/android-sdk}"
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-34/android.jar"
AAR_FILE="$ROOT/libs/hev-socks5-tunnel.aar"
BUILD="$ROOT/build"
AAR_DIR="$BUILD/aar"
OUT_APK="$ROOT/rtcmux-android.apk"
KEYSTORE="${RTCMUX_KEYSTORE:-$ROOT/rtcmux-release.jks}"
KEY_PASS="${RTCMUX_KEY_PASS:-rtcmux123}"
KEY_ALIAS="${RTCMUX_KEY_ALIAS:-rtcmux}"

rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/obj" "$BUILD/dex" "$BUILD/res_flat" "$AAR_DIR"
unzip -q -o "$AAR_FILE" -d "$AAR_DIR"

"$BT/aapt2" compile --dir "$ROOT/res" -o "$BUILD/res_flat/res.zip"

"$BT/aapt2" link \
  -I "$PLATFORM" \
  --manifest "$ROOT/AndroidManifest.xml" \
  -o "$BUILD/unaligned.apk" \
  --java "$BUILD/gen" \
  --min-sdk-version 28 \
  --target-sdk-version 34 \
  "$BUILD/res_flat/res.zip"

find "$ROOT/src" "$BUILD/gen" -name "*.java" > "$BUILD/sources.list"
javac --release 11 -encoding UTF-8 \
  -classpath "$PLATFORM:$AAR_DIR/classes.jar" \
  -d "$BUILD/obj" \
  @"$BUILD/sources.list"

CLASS_FILES=$(find "$BUILD/obj" -name "*.class")
"$BT/d8" \
  --min-api 28 \
  --lib "$PLATFORM" \
  --output "$BUILD/dex" \
  $CLASS_FILES \
  "$AAR_DIR/classes.jar"

cp "$BUILD/dex/classes.dex" "$BUILD/classes.dex"
mkdir -p "$BUILD/lib"
cp -r "$AAR_DIR/jni/"* "$BUILD/lib/"

(cd "$BUILD" && zip -q -u "$BUILD/unaligned.apk" classes.dex)
(cd "$BUILD" && zip -q -0 -r -u "$BUILD/unaligned.apk" lib/)

"$BT/zipalign" -f -p 4 "$BUILD/unaligned.apk" "$BUILD/aligned.apk"

if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v \
    -keystore "$KEYSTORE" \
    -storepass "$KEY_PASS" \
    -keypass "$KEY_PASS" \
    -alias "$KEY_ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=RTCMUX,O=RTCMUX,C=RU"
fi

"$BT/apksigner" sign \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --ks "$KEYSTORE" \
  --ks-pass "pass:$KEY_PASS" \
  --ks-key-alias "$KEY_ALIAS" \
  --key-pass "pass:$KEY_PASS" \
  --out "$OUT_APK" \
  "$BUILD/aligned.apk"

"$BT/apksigner" verify --verbose "$OUT_APK" | head -n 10
ls -lh "$OUT_APK"
