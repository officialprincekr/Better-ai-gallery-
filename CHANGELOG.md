# Changelog

All notable changes to LocalMind are recorded here.

## 2.0.0

Complete rebuild. The previous `GGUF Lite` builds failed to load models on device and the chat input was hidden by the keyboard.

### Added
- On-emulator CI test that loads a real GGUF model and generates tokens before any artifact is published.
- Model card UI with accelerator selector, live token statistics and a diagnostics sheet.
- Edge-to-edge inset handling so the composer sits directly above the keyboard at every API level.
- Free-space and copy-length verification during model import.
- Progressive load fallback: requested placement, then a smaller context, then CPU.

### Changed
- Renamed to LocalMind, application id `com.localmind.app`.
- JNI methods are bound with `RegisterNatives` instead of symbol mangling, removing an entire class of link failures.
- Text crosses the JNI boundary as UTF-16, so emoji and non-Latin scripts are no longer corrupted.
- Repository restructured with `scripts/`, documentation and a single CI workflow.

### Fixed
- `NewStringUTF` received four-byte UTF-8 sequences, which is invalid modified UTF-8 and corrupted supplementary characters.
- A load failure reported a generic message instead of the native reason.
- The chat input was covered by the soft keyboard.
- The toolbar overlapped the status bar.
