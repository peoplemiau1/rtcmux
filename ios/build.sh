#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
IOS_DIR="$ROOT_DIR/ios"

rustup target add aarch64-apple-ios

cd "$ROOT_DIR"
cargo build --release --target aarch64-apple-ios --lib

mkdir -p "$IOS_DIR/RtcmuxCore/lib"
cp "$ROOT_DIR/target/aarch64-apple-ios/release/librtcmux.a" "$IOS_DIR/RtcmuxCore/lib/librtcmux.a"

cd "$IOS_DIR"
xcodegen generate --spec "$IOS_DIR/project.yml"

rm -rf "$IOS_DIR/build" "$IOS_DIR/rtcmux-ios.ipa"
xcodebuild \
  -project "$IOS_DIR/Rtcmux.xcodeproj" \
  -scheme Rtcmux \
  -configuration Release \
  -sdk iphoneos \
  -derivedDataPath "$IOS_DIR/build" \
  CODE_SIGNING_ALLOWED=NO \
  CODE_SIGNING_REQUIRED=NO \
  CODE_SIGN_IDENTITY="" \
  build

STAGE="$IOS_DIR/build/ipa_stage"
rm -rf "$STAGE"
mkdir -p "$STAGE/Payload"
cp -R "$IOS_DIR/build/Build/Products/Release-iphoneos/Rtcmux.app" "$STAGE/Payload/Rtcmux.app"
(cd "$STAGE" && zip -qr "$IOS_DIR/rtcmux-ios.ipa" Payload)
ls -lh "$IOS_DIR/rtcmux-ios.ipa"
