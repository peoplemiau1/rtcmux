#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TARGET="${1:-all}"

build_server() {
  (cd "$ROOT" && cargo build --release)
  ls -lh "$ROOT/target/release/rtcmux"
}

build_android() {
  bash "$ROOT/android/build.sh"
}

build_ios() {
  bash "$ROOT/ios/build.sh"
}

run_tests() {
  (cd "$ROOT" && cargo test)
}

install_server() {
  build_server
  cp "$ROOT/target/release/rtcmux" /usr/local/bin/rtcmux.new
  chmod +x /usr/local/bin/rtcmux.new
  mv -f /usr/local/bin/rtcmux.new /usr/local/bin/rtcmux
  ls -lh /usr/local/bin/rtcmux
}

clean_artifacts() {
  rm -rf "$ROOT/target" "$ROOT/android/build" "$ROOT/ios/build" "$ROOT/clients/__pycache__"
}

case "$TARGET" in
  server)
    build_server
    ;;
  android)
    build_android
    ;;
  ios)
    build_ios
    ;;
  test)
    run_tests
    ;;
  install)
    install_server
    ;;
  clean)
    clean_artifacts
    ;;
  all)
    run_tests
    build_server
    build_android
    ;;
  *)
    echo "Usage: $0 {all|server|android|ios|test|install|clean}" >&2
    exit 1
    ;;
esac
