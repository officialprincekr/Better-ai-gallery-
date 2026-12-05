# LocalMind

Run any llama.cpp-compatible `.gguf` model fully on your Android device. No account, no network, no telemetry.

[![CI](https://github.com/officialprincekr/Better-ai-gallery-/actions/workflows/android-ci.yml/badge.svg)](https://github.com/officialprincekr/Better-ai-gallery-/actions/workflows/android-ci.yml)

Inspired by the interaction model of [Google AI Edge Gallery](https://github.com/google-ai-edge/gallery): a model card, an accelerator selector, live token statistics and a chat surface. LocalMind differs in two ways: it runs **GGUF** models through llama.cpp rather than LiteRT `.task` bundles, and it renders mathematics as real typeset equations instead of showing raw LaTeX.

---

## Features

| Area | What it does |
|---|---|
| Inference | llama.cpp (pinned tag `b6000`) compiled into the app, fully offline |
| Models | Any llama.cpp-compatible GGUF: Gemma, Llama, Qwen, Phi, Mistral, TinyLlama |
| Prompt format | Reads each model's own chat template from GGUF metadata, falls back to ChatML |
| Accelerator | Dropdown: **CPU**, **GPU (Vulkan)**, **CPU + GPU (balanced)** |
| Degradation | Automatically retries with a smaller context, then on CPU, and reports what it did |
| Mathematics | KaTeX renders `$...$`, `$$...$$`, `\(...\)` and `\[...\]` as typeset equations. Raw LaTeX is never shown |
| Copying | Copy LaTeX per equation, copy code per block, copy the whole message |
| Model import | Android Storage Access Framework picker, with size verification and a free-space check |
| Diagnostics | Device, RAM, ABI, registered ggml backends, model size, exact native error, one-tap copy |
| Statistics | Tokens generated, tokens per second, context used |
| Compatibility | Android 8.0 (API 26) and newer, `arm64-v8a` and `x86_64` |

## How the accelerator modes work

llama.cpp places work per transformer layer using `n_gpu_layers`.

| Mode | `n_gpu_layers` | Meaning |
|---|---|---|
| CPU | `0` | Every layer runs on the CPU |
| GPU | all layers | Every layer is offloaded to the Vulkan backend |
| CPU + GPU | half the layers | Layers are split evenly between the two |

The layer count is read from the GGUF header (`<arch>.block_count`) before any weights are loaded, so the balanced split is exact. Changing the mode reloads the model, because llama.cpp fixes placement at load time.

GPU support on Android depends on the device's Vulkan driver. When a GPU load fails, LocalMind falls back to CPU and says so rather than failing.

## Install

1. Open the latest green run of [**Android CI**](https://github.com/officialprincekr/Better-ai-gallery-/actions/workflows/android-ci.yml).
2. Download the artifact `localmind-apk`.
3. Unzip and install `LocalMind-<version>-cpu.apk` (universal, always published) or `LocalMind-<version>-gpu.apk` (arm64, Vulkan enabled).
4. Uninstall any previous LocalMind build first. CI signs each run with a fresh debug key, so Android refuses an in-place update.

## Use

1. Tap **Choose model** and pick a `.gguf` file. Copy it to internal storage first; cloud providers often truncate the stream.
2. Pick an accelerator.
3. Chat. **Stop** interrupts generation; the model stays loaded.
4. Tap the model card for diagnostics if anything misbehaves.

Start with a small model: Gemma 2 2B, Qwen2.5 1.5B or Llama 3.2 1B, quantised `Q4_K_M`. A rough rule is that the file must fit in available RAM with about 1 GB to spare.

## Build locally

```bash
git clone https://github.com/officialprincekr/Better-ai-gallery-.git
cd Better-ai-gallery-
bash scripts/fetch_llama_cpp.sh      # clones the pinned llama.cpp
bash scripts/fetch_web_assets.sh     # bundles KaTeX, marked and DOMPurify
gradle :app:assembleDebug -PenableVulkan=false
```

Requires JDK 17, Android SDK 35, NDK 27.2.12479018 and CMake 3.22.1.

## Repository layout

```
app/src/main/cpp/          JNI bridge to llama.cpp
app/src/main/java/         Engine, model store, chat UI
app/src/main/assets/       Offline KaTeX chat renderer
app/src/androidTest/       On-device engine smoke test
scripts/                   Dependency fetchers and APK verification
.github/workflows/         Build, verify, emulator test, publish
```

## Verification

Every CI run must pass all of these before an artifact is published:

1. Native library compiles for `arm64-v8a` and `x86_64`.
2. APK contains `libllamajni.so`, `chat.html` and the KaTeX assets.
3. The native library has no unresolved `libc++_shared.so` dependency.
4. An x86_64 emulator installs the APK, loads a real GGUF model and generates tokens.

Step 4 is the one that matters: it proves the engine runs, not merely that it compiles.

## Licence

MIT, see [LICENSE](LICENSE). llama.cpp is MIT. KaTeX is MIT. Models carry their own licences.
