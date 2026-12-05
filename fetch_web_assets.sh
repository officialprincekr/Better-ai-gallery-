#!/usr/bin/env bash
set -euo pipefail

ASSETS="app/src/main/assets"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

KATEX_VER="0.16.22"
MARKED_VER="12.0.2"
PURIFY_VER="3.1.7"

mkdir -p "$ASSETS/katex/fonts"

echo "Downloading KaTeX v${KATEX_VER} release archive..."
curl -fsSL "https://github.com/KaTeX/KaTeX/releases/download/v${KATEX_VER}/katex.tar.gz"   -o "$TMP_DIR/katex.tar.gz"
tar -xzf "$TMP_DIR/katex.tar.gz" -C "$TMP_DIR"

cp "$TMP_DIR/katex/katex.min.css" "$ASSETS/katex/katex.min.css"
cp "$TMP_DIR/katex/katex.min.js" "$ASSETS/katex/katex.min.js"
cp "$TMP_DIR/katex/contrib/auto-render.min.js" "$ASSETS/katex/auto-render.min.js"
cp "$TMP_DIR/katex/fonts/"*.woff2 "$ASSETS/katex/fonts/"

echo "Downloading marked v${MARKED_VER}..."
curl -fsSL "https://cdn.jsdelivr.net/npm/marked@${MARKED_VER}/marked.min.js"   -o "$ASSETS/marked.min.js"

echo "Downloading DOMPurify v${PURIFY_VER}..."
curl -fsSL "https://cdn.jsdelivr.net/npm/dompurify@${PURIFY_VER}/dist/purify.min.js"   -o "$ASSETS/purify.min.js"

for f in   "$ASSETS/katex/katex.min.css"   "$ASSETS/katex/katex.min.js"   "$ASSETS/katex/auto-render.min.js"   "$ASSETS/marked.min.js"   "$ASSETS/purify.min.js"; do
  if [ ! -s "$f" ]; then
    echo "ERROR: Missing or empty asset: $f" >&2
    exit 1
  fi
done

FONT_COUNT="$(find "$ASSETS/katex/fonts" -name '*.woff2' | wc -l)"
echo "Bundled offline chat assets successfully (${FONT_COUNT} KaTeX woff2 fonts)."
