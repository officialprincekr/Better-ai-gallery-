# Contributing

## Ground rules

1. The pinned llama.cpp tag in `.github/workflows/android-ci.yml` matches the JNI bridge. Do not bump it without compiling and running the emulator test.
2. Every change must keep the CPU APK building. The GPU APK is best effort.
3. No network calls at runtime. LocalMind is offline by design.

## Local setup

```bash
bash scripts/fetch_llama_cpp.sh
bash scripts/fetch_web_assets.sh
gradle :app:assembleDebug -PenableVulkan=false
```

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
