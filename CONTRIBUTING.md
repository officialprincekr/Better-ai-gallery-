# Contributing

## Ground rules
1. The pinned llama.cpp tag in `.github/workflows/android-ci.yml` matches the JNI bridge. Do not bump it without compiling and running the emulator test.
2. Every change must keep the CPU APK building. The GPU APK is best effort.
3. No network calls at runtime. LocalMind is offline by design (except voice input/TTS, which use device services).

## Local setup
```bash
bash scripts/fetch_llama_cpp.sh
bash scripts/fetch_web_assets.sh
gradle :app:assembleDebug -PenableVulkan=false
```

## Project Structure
- `app/src/main/java/` - Kotlin UI and engine code
- `app/src/main/cpp/` - JNI bridge to llama.cpp
- `app/src/main/assets/` - Offline web assets (chat renderer)
- `app/src/androidTest/` - On-device tests
- `scripts/` - Build scripts and APK verification
- `.github/workflows/` - CI/CD workflows

## Running the engine test
```bash
curl -L -o /tmp/smoke.gguf \
  https://huggingface.co/ggml-org/models/resolve/main/tinyllamas/stories15M-q4_0.gguf
adb push /tmp/smoke.gguf /data/local/tmp/smoke.gguf
adb shell chmod 644 /data/local/tmp/smoke.gguf
gradle :app:connectedDebugAndroidTest -PenableVulkan=false
```

## Reporting a device failure
Open the app, tap the model card, tap **Copy**, and paste the diagnostics into the issue. Without it a load failure cannot be diagnosed.

## Coding style
- Keep the JNI native table and the Kotlin class declarations in exact agreement
- All text crossing the JNI boundary uses UTF-16 to avoid corruption
- New UI features should follow the existing patterns (ViewBinding, lifecycleScope)
- Include tests for new features where possible
