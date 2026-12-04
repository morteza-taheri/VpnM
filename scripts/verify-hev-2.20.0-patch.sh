#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
HEV="$WORK/hev-socks5-tunnel"

git clone --recursive --depth 1 --branch 2.20.0 \
  https://github.com/heiher/hev-socks5-tunnel.git "$HEV"
git -C "$HEV" apply --check "$ROOT/hev-patches/2.20.0-readiness.patch"
git -C "$HEV" apply "$ROOT/hev-patches/2.20.0-readiness.patch"

NDK_BUILD=""
if command -v ndk-build >/dev/null 2>&1; then
  NDK_BUILD="$(command -v ndk-build)"
elif [[ -n "${ANDROID_NDK_HOME:-}" && -x "$ANDROID_NDK_HOME/ndk-build" ]]; then
  NDK_BUILD="$ANDROID_NDK_HOME/ndk-build"
elif [[ -n "${ANDROID_NDK_ROOT:-}" && -x "$ANDROID_NDK_ROOT/ndk-build" ]]; then
  NDK_BUILD="$ANDROID_NDK_ROOT/ndk-build"
else
  for candidate in /opt/android-sdk-linux/ndk/*/ndk-build /opt/android-sdk/ndk/*/ndk-build; do
    if [[ -x "$candidate" ]]; then NDK_BUILD="$candidate"; break; fi
  done
fi
if [[ -z "$NDK_BUILD" ]]; then
  echo "::error::Android NDK ndk-build was not found"
  exit 1
fi

(
  cd "$HEV"
  "$NDK_BUILD" NDK_PROJECT_PATH=. APP_BUILD_SCRIPT=Android.mk \
    NDK_APPLICATION_MK=Application.mk
)

for abi in armeabi-v7a arm64-v8a x86 x86_64; do
  so="$HEV/libs/$abi/libhev-socks5-tunnel.so"
  if [[ ! -s "$so" ]]; then
    echo "::error::Missing patched Hev library for $abi"
    exit 1
  fi
  echo "Built patched Hev 2.20.0: $abi ($(stat -c%s "$so") bytes)"
done
