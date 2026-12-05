#!/usr/bin/env bash
# Fails if an APK is missing anything the app needs at runtime.
# Usage: scripts/verify_apk.sh <apk> <expected-abi> [<expected-abi>...]
set -euo pipefail

APK="$1"; shift
ABIS=("$@")

[ -f "$APK" ] || { echo "ERROR: $APK does not exist" >&2; exit 1; }

echo "Verifying $APK"
LISTING="$(unzip -l "$APK")"

require() {
  echo "$LISTING" | grep -q "$1" || { echo "ERROR: $APK is missing $1" >&2; exit 1; }
  echo "  ok  $1"
}

for abi in "${ABIS[@]}"; do
  require "lib/${abi}/libllamajni.so"
done
require "assets/chat.html"
require "assets/katex/katex.min.js"
require "assets/katex/katex.min.css"
require "assets/marked.min.js"
require "assets/purify.min.js"

# A dependency on libc++_shared.so that is not packaged is the classic cause of
# UnsatisfiedLinkError on a device that looks fine in CI.
READELF="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"
for abi in "${ABIS[@]}"; do
  unzip -p "$APK" "lib/${abi}/libllamajni.so" > "/tmp/libllamajni-${abi}.so"
  if "$READELF" -d "/tmp/libllamajni-${abi}.so" | grep -q 'libc++_shared.so'; then
    echo "$LISTING" | grep -q "lib/${abi}/libc++_shared.so" || {
      echo "ERROR: ${abi} needs libc++_shared.so but it is not packaged" >&2; exit 1; }
  fi
  echo "  ok  ${abi} linker dependencies"
done

echo "APK verified"
