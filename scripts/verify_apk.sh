#!/usr/bin/env bash
# Fails if an APK is missing anything the app needs at runtime.
# Usage: scripts/verify_apk.sh <apk> <expected-abi> [<expected-abi>...]
set -euo pipefail

APK="$1"; shift
ABIS=("$@")

[ -f "$APK" ] || { echo "ERROR: $APK does not exist" >&2; exit 1; }

echo "Verifying $APK"
LISTING="$(unzip -l "$APK")"

# Do not pipe the listing into grep -q while pipefail is enabled. grep exits
# as soon as it finds a match, which can SIGPIPE the writer and report a false
# failure even though the requested APK entry exists.
require() {
  grep -q "$1" <<<"$LISTING" || { echo "ERROR: $APK is missing $1" >&2; exit 1; }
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

# KaTeX draws nothing legible without its own fonts, and a missing font file
# looks like a rendering bug rather than a packaging one.
FONTS="$(grep -c 'assets/katex/fonts/.*\.woff2' <<<"$LISTING" || true)"
[ "$FONTS" -ge 10 ] || { echo "ERROR: only $FONTS KaTeX fonts packaged" >&2; exit 1; }
echo "  ok  ${FONTS} KaTeX fonts"

# The renderer previously called an auto-render plugin that was never bundled,
# so every equation silently fell through and printed as raw LaTeX. Rendering
# must be done by this file itself.
CHAT="$(unzip -p "$APK" assets/chat.html)"
grep -q 'katex.renderToString' <<<"$CHAT" || {
  echo "ERROR: chat.html never calls katex.renderToString; equations cannot render" >&2
  exit 1
}
grep -q 'renderMathInElement' <<<"$CHAT" && {
  echo "ERROR: chat.html still depends on the auto-render plugin" >&2
  exit 1
}
for fn in addMessage updateLast finishLast scrollToEnd selfTest; do
  grep -q "function $fn" <<<"$CHAT" || {
    echo "ERROR: chat.html is missing the $fn bridge function" >&2; exit 1; }
done
echo "  ok  chat.html renders maths locally and exposes every bridge function"

# A dependency on libc++_shared.so that is not packaged is the classic cause of
# UnsatisfiedLinkError on a device that looks fine in CI.
READELF="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"
for abi in "${ABIS[@]}"; do
  unzip -p "$APK" "lib/${abi}/libllamajni.so" > "/tmp/libllamajni-${abi}.so"
  if "$READELF" -d "/tmp/libllamajni-${abi}.so" | grep -q 'libc++_shared.so'; then
    grep -q "lib/${abi}/libc++_shared.so" <<<"$LISTING" || {
      echo "ERROR: ${abi} needs libc++_shared.so but it is not packaged" >&2; exit 1; }
  fi
  echo "  ok  ${abi} linker dependencies"
done

echo "APK verified"
