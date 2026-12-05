# Build & Verification Guide

## Option 1: Automated Cloud Build (GitHub Actions — No PC Required)
1. Upload the contents of `GGUF-Lite-Complete/` to the root of a GitHub repo on branch `main`.
   - Note: Even if you upload files directly in a browser without git submodules, `.github/workflows/android.yml` automatically clones `ggml-org/llama.cpp` at tag `v1.1.1`.
2. In GitHub, open **Actions → Build GGUF Lite APK**.
   - Default builds **CPU + Vulkan GPU** using LunarG Vulkan SDK (`glslc`) + Android NDK `27.2.12479018`.
   - You can also trigger **Run workflow** and set `enable_vulkan = false` for a fast CPU-only build.
3. Download the `gguf-lite-apk` artifact containing `app-release.apk` and `SHA256SUMS.txt`.

## Option 2: Local Build (Android Studio / CLI)
Requirements: JDK 17, Android SDK 35, NDK `27.2.12479018`, CMake `3.22.1`, Gradle 8.9, and LunarG Vulkan SDK (`glslc`) if building with Vulkan.
```bash
git clone --depth 1 --branch v1.1.1 https://github.com/ggml-org/llama.cpp.git app/src/main/cpp/llama.cpp
bash scripts/fetch_web_assets.sh
gradle :app:testReleaseUnitTest :app:assembleRelease --no-daemon
```
Output APK: `app/build/outputs/apk/release/app-release.apk`

## On-Device Smoke Test Checklist
1. Install `app-release.apk` on an `arm64-v8a` Android 8.0+ phone.
2. Open **Menu → Device & Thermal** and verify RAM, CPU cores, Vulkan status, and temperature.
3. Import a small Q4_K_M GGUF (e.g., `Qwen2.5-1.5B-Instruct-Q4_K_M.gguf` or `Llama-3.2-1B-Instruct-Q4_K_M.gguf`).
4. Turn on Airplane Mode to confirm 100% offline chat.
5. Ask for a math derivation (e.g., quadratic formula) and verify KaTeX rendering, **Copy**, and **⧉ LaTeX**.
6. Test **Stop** mid-generation, **Unload**, switching between **CPU / GPU / CPU+GPU**, and **Chat History**.
