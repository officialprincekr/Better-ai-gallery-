# GGUF Lite — Offline Android LLM App

**GGUF Lite** runs local `.gguf` language models completely offline on Android 8.0+ (`arm64-v8a`) using `llama.cpp` (`v1.1.1`) with CPU, Vulkan GPU, and CPU+GPU hybrid layer offloading.

## What's Implemented
- **Pinned `llama.cpp` `v1.1.1` Native Engine (`llama-jni.cpp`):**
  - Chunked prompt prefill (fixes >512-token overflow crashes)
  - Multi-turn KV-cache management (`llama_memory_clear`) and automatic old-turn trimming
  - Safe UTF-8 byte streaming across JNI (prevents Android ART Modified UTF-8 aborts on split multi-byte characters/emojis)
  - Thread-safe session mutex + lock-free instant stop (`std::atomic<bool>`)
  - Model-native chat templates via `llama_model_chat_template` + `llama_chat_apply_template` with architecture-aware fallbacks (Llama-3, Gemma, Phi-3, ChatML)
  - Live runtime thread updates (`llama_set_n_threads`) and sampler updates (temperature, top-p, top-k, repeat penalty)
- **Hardware, RAM & Thermal Management (`DeviceMonitor.kt`, `MemorySafety.kt`):**
  - Detects RAM, CPU cores, free storage, OS Vulkan feature flags, and native `ggml` Vulkan GPU backends
  - Automatically falls back to CPU if Vulkan GPU/Hybrid fails to load
  - Monitors Android 10+ `PowerManager` thermal status + Android 8–9 battery temperature; throttles threads when warm/hot and pauses generation at critical heat
- **Model & Chat Management (`ModelRepository.kt`, `ChatStore.kt`, `SettingsStore.kt`):**
  - Validates GGUF magic header (`GGUF`) and available storage before copying, with cancellable progress and temp-file cleanup
  - Saved model manager (load/unload/delete), multi-session local chat history, and runtime settings dialog
- **Offline Math & Security (`chat.html`):**
  - Zero `INTERNET` permission; WebView blocks all non-asset URLs
  - Sanitizes Markdown HTML with bundled **DOMPurify**
  - Renders LaTeX equations offline with bundled **KaTeX** (complete `.woff2` font set) + Copy Message, Copy LaTeX, and Copy Code buttons

## Quickest Way to Get the Installable `.apk` (2 Minutes via GitHub Actions)
1. Create a new repository on [GitHub](https://github.com/new) (public or private) on branch `main`.
2. Unzip `GGUF-Lite-Complete-Project.zip` and upload/push all files inside `GGUF-Lite-Complete/` to the **root** of your repository (so `.github/workflows/android.yml` and `settings.gradle.kts` sit at the top level).
3. Open the **Actions** tab → **Build GGUF Lite APK** (triggers automatically on push, or click **Run workflow**).
4. Once complete, download **Artifacts → `gguf-lite-apk`**, unzip it, and install `app-release.apk` on your Android phone.
