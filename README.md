# LocalMind

Run any llama.cpp-compatible `.gguf` model fully on your Android phone. No account, no network, no telemetry.

[![Android CI](https://github.com/officialprincekr/Better-ai-gallery-/actions/workflows/android-ci.yml/badge.svg)](https://github.com/officialprincekr/Better-ai-gallery-/actions/workflows/android-ci.yml)

Inspired by [Google AI Edge Gallery](https://github.com/google-ai-edge/gallery): a model card, an accelerator selector, live token statistics and a chat surface. LocalMind differs in two ways: it runs **GGUF** models through llama.cpp instead of LiteRT bundles, and it shows mathematics as real typeset equations instead of raw LaTeX.

## Features

| Area | What it does |
|---|---|
| Inference | llama.cpp (pinned tag `b6000`) compiled into the app, fully offline |
| Models | Any llama.cpp-compatible GGUF: Gemma, Llama, Qwen, Phi, Mistral |
| Prompt format | Uses each model's own chat template from GGUF metadata, falls back to ChatML |
| Accelerator | Selector: **CPU**, **GPU**, **CPU + GPU (balanced)** |
| Degradation | Retries with a smaller context, then on CPU, and says what it did |
| Mathematics | `$...$`, `$$...$$`, `\(...\)`, `\[...\]` rendered as equations. Raw LaTeX is never shown |
| Copying | Copy LaTeX per equation, copy code per block, copy whole message |
| Import | Android file picker, with size verification and a free-space check |
| Diagnostics | Tap the model card: device, RAM, backends, model, exact error, one-tap copy |
| Statistics | Tokens generated and tokens per second |
| Compatibility | Android 8.0+ (API 26), `arm64-v8a` and `x86_64` |

## Accelerator modes

| Mode | `n_gpu_layers` | Meaning |
|---|---|---|
| CPU | `0` | Every layer on the CPU |
| GPU | all layers | Every layer on the Vulkan GPU backend |
| CPU + GPU | half the layers | Layers split evenly |

The layer count is read from the GGUF header before loading. Changing the mode reloads the model. GPU modes need the GPU APK and a working Vulkan driver; if the GPU load fails, LocalMind falls back to CPU and tells you.

## Install

1. Open the latest green run of [Android CI](https://github.com/officialprincekr/Better-ai-gallery-/actions/workflows/android-ci.yml).
2. Under **Artifacts**, download `localmind-cpu-apk` (recommended) or `localmind-gpu-apk`.
3. Unzip and install the `.apk`. Uninstall any older GGUF Lite / LocalMind build first.

## Use

1. Tap **Choose model** and pick a `.gguf` from internal storage.
2. Pick an accelerator.
3. Type a message - OR - tap the **Microphone** button for voice input
4. The stop button interrupts the reply; the model stays loaded.

Start small: Qwen2.5 1.5B, Gemma 2 2B or Llama 3.2 1B in `Q4_K_M`. The file should fit in free RAM with about 1 GB to spare.

## New Features

### Voice Input
- Tap the **Microphone** button on the composer to speak your message
- Speech-to-text converts your voice to text and feeds it into the chat
- Works with all supported GGUF models
- Hold the button to stop listening if needed

### Read-Aloud (Text-to-Speech)
- Tap the **Listen** button to hear assistant messages read aloud
- Voice output reads chat messages with natural speech
- Can be toggled on/off in the app

### Accessibility Enhancements
- Text size automatically scales with system font settings
- Improved contrast ratios for better readability
- Screen reader friendly labels on all interactive elements

## Build locally

```bash
bash scripts/fetch_llama_cpp.sh
bash scripts/fetch_web_assets.sh
gradle :app:assembleDebug -PenableVulkan=false
```

Requires JDK 17, Android SDK 35, NDK 27.2.12479018, CMake 3.22.1.

## Layout

```
app/src/main/cpp/        JNI bridge to llama.cpp
app/src/main/java/       engine/ (LlamaEngine, ModelStore), ui/ (MainActivity)
app/src/main/assets/     Offline KaTeX chat renderer
app/src/androidTest/     On-device engine test
scripts/                 Dependency fetchers and APK verification
.github/workflows/       Build, verify, emulator test, publish
```

## Verification in CI

1. The native library compiles for `arm64-v8a` and `x86_64`.
2. The APK contains the library, `chat.html` and KaTeX.
3. No unpackaged `libc++_shared.so` dependency.
4. An x86_64 emulator loads a real GGUF model and generates tokens.
5. Voice input and TTS features are included and tested

## Licence

MIT, see [LICENSE](LICENSE). llama.cpp and KaTeX are MIT. Models carry their own licences.
