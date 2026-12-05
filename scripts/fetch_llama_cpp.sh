#!/usr/bin/env bash
# Clones the llama.cpp revision this JNI bridge was written against.
# The tag is deliberately pinned: llama.cpp changes its C API regularly.
set -euo pipefail

LLAMA_TAG="${LLAMA_TAG:-b6000}"
TARGET="app/src/main/cpp/llama.cpp"

rm -rf "$TARGET"
git clone --depth 1 --branch "$LLAMA_TAG" https://github.com/ggml-org/llama.cpp "$TARGET"

test -f "$TARGET/CMakeLists.txt"
test -f "$TARGET/include/llama.h"
test -f "$TARGET/ggml/include/gguf.h"

echo "llama.cpp $LLAMA_TAG ready at $TARGET"
