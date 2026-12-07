# LocalMind

Run llama.cpp-compatible `.gguf` models fully on an Android phone. The model runs locally, with no account, no telemetry and no network required for normal chat.

[![Android CI](https://github.com/officialprincekr/Better-ai-gallery-/actions/workflows/android-ci.yml/badge.svg)](https://github.com/officialprincekr/Better-ai-gallery-/actions/workflows/android-ci.yml)

## Features

| Area | What it does |
|---|---|
| Inference | Pinned llama.cpp engine compiled into the app |
| Models | llama.cpp-compatible GGUF text models |
| Prompt format | Uses each model's chat template when available and falls back safely when needed |
| Accelerator | One APK with CPU always available, plus GPU and CPU+GPU only when the phone's real driver can run them safely |
| Fallback | If a mode fails, the app retries with smaller context or CPU and reports what happened |
| Mathematics | `$...$`, `$$...$$`, `\(...\)` and `\[...\]` render as equations instead of raw LaTeX |
| Code | Code blocks render cleanly with icon-only copy controls |
| Chat | Local chat history, search, new chat and incognito turns |
| Settings | Presets, sampling controls, system prompt and reset-to-Auto |
| Diagnostics | Tap the model card to copy device, RAM, backend, model and speed details |
| Compatibility | Android 10+ for the universal build, `arm64-v8a` phones |

## Accelerator modes

The installable APK contains both the CPU path and the Vulkan backend. At runtime the app probes the phone's real GPU driver before listing accelerator modes.

| Mode | When it appears | Meaning |
|---|---|---|
| CPU | Always | Every layer runs on the CPU |
| GPU | Only on compatible drivers | The model layers run on the GPU backend |
| CPU + GPU | Only on compatible drivers | Some layers run on the GPU and the rest stay on CPU |

Unsupported modes are not shown. This prevents a bad driver from crashing the app. A phone with an older Vulkan driver will still run the same APK in CPU mode.

## Install

1. Open the latest green run of [Branch APK](https://github.com/officialprincekr/Better-ai-gallery-/actions/workflows/branch-apk.yml) for test builds, or [Android CI](https://github.com/officialprincekr/Better-ai-gallery-/actions/workflows/android-ci.yml) after the branch is merged.
2. Under **Artifacts**, download `localmind-universal-apk`.
3. Unzip it and install the `.apk`.
4. If Android says the app cannot be updated, uninstall the old debug build and install again.

## Use

1. Tap **Choose model** and pick a `.gguf` file from internal storage.
2. Pick an available accelerator. If only CPU appears, that is the safe mode for that phone.
3. Type a message. The stop button interrupts generation while keeping the model loaded.
4. Use the top-right menu for settings, history, incognito and work sections.

For best CPU speed on many phones, start with smaller Q4 models before larger files. Keep the original model file outside the app folder so a reinstall does not delete it.

## Build locally

```bash
bash scripts/fetch_llama_cpp.sh
bash scripts/fetch_web_assets.sh
gradle :app:assembleDebug -PenableVulkan=true -Pabis=arm64-v8a
```

Requires JDK 17, Android SDK 35, NDK 27.2.12479018 and CMake 3.22.1.

## Layout

```
app/src/main/cpp/        JNI bridge and llama.cpp integration
app/src/main/java/       engine, history, privacy, settings, ui and workspace code
app/src/main/assets/     Offline chat renderer and math assets
app/src/androidTest/     On-device engine tests
scripts/                 Dependency fetchers and APK verification
.github/workflows/       Test and release build workflows
```

## Verification in CI

1. The native library compiles for `arm64-v8a`.
2. The APK contains the native library, `chat.html`, KaTeX, marked and DOMPurify.
3. KaTeX fonts are packaged.
4. The renderer exposes the Android bridge functions used by the app.
5. The native library has no missing C++ runtime dependency.

## Licence

MIT, see [LICENSE](LICENSE). The native engine and packaged renderer libraries carry their own licences. Models carry their own licences.
