#!/usr/bin/env bash
# Clones the tested llama.cpp release used by the JNI bridge.
# Keep this pinned for reproducible Android builds while supporting current GGUFs.
set -euo pipefail

LLAMA_TAG="${LLAMA_TAG:-v1.1.1}"
TARGET="app/src/main/cpp/llama.cpp"

rm -rf "$TARGET"
git clone --depth 1 --branch "$LLAMA_TAG" https://github.com/ggml-org/llama.cpp "$TARGET"

test -f "$TARGET/CMakeLists.txt"
test -f "$TARGET/include/llama.h"
test -f "$TARGET/ggml/include/gguf.h"

echo "llama.cpp $LLAMA_TAG ready at $TARGET"
