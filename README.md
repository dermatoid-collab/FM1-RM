# FM1-RM

Independent Android wrapper for the MIT-licensed [fm1-emu](https://github.com/joakimeriksson/fm1-emu) by Joakim Eriksson. Not affiliated with M-VAVE.

## Phase 1
Fullscreen landscape Android WebView running the upstream browser emulator. Internet required in this initial version. Firmware is loaded by the upstream application or selected by the user; no proprietary firmware is bundled.

## Phase 2
Evaluate an offline bundled WASM build and native Rust/audio/MIDI integration. Audio latency, firmware compatibility and hardware equivalence require device testing.

APK builds exclusively through GitHub Actions. Debug APK artifacts are intended for testing, not production distribution.
