# agent-android

Offline Android "phone-use" agent designed for constrained 4 GB RAM **ARMv8.0-A** devices (target: Samsung Galaxy A51 / Exynos 9611, no `dotprod`/`i8mm`/`fp16`).

No cloud dependencies, no VLM/screenshots/OCR loop, and **zero `INTERNET`, `ACCESS_NETWORK_STATE`, `QUERY_ALL_PACKAGES`, or `SYSTEM_ALERT_WINDOW` permissions** in the Controller APK.

## Architecture

### 2 Isolated Processes
1. **Controller APK (`app/`, Kotlin + XML Views)**
   - `AccessibilityService` perception layer with aggressive UI pruning (`<2 KB`), ephemeral integer IDs (`[1]`, `[2]`, ...) bound to `snapshot_id`, and action layer (`ACTION_CLICK` / `ACTION_SET_TEXT` / `ACTION_SCROLL_FORWARD`, `dispatchGesture` fallback).
   - `ForegroundService` (`specialUse`, promoted to `specialUse|microphone` only while recording voice) with persistent Stop notification, Quick Settings Tile, and hardware kill switch.
   - Guardrails: blocklist (Magisk, banking/payments, security settings), mandatory manual confirmation before calls (and messages when draft-only mode is disabled), negation guard, loop detection, and thermal checks.
   - Offline voice-only overlay (`TYPE_ACCESSIBILITY_OVERLAY`, draggable, zero `SYSTEM_ALERT_WINDOW`).

2. **Native Workers (C++ / NDK `arm64-v8a`, pure ARMv8.0-A + NEON)**
   - **`native_worker/` (`libagent_worker.so`)**: `llama.cpp` server over `0600` Unix Domain Socket with JSON-line protocol, GBNF-constrained JSON output, prefix caching, and automatic idle unload.
   - **`native_asr/` (`libagent_asr.so`)**: `whisper.cpp v1.9.6` one-shot child process with dynamic `audio_ctx` sizing (`256..1500`). Exits after each transcription to release 100% of RAM.
   - **Strict sequential RAM isolation**: `VoiceCommandCoordinator` unloads the L2 LLM worker before spawning `libagent_asr.so` so LLM and ASR never coexist in RAM.

### Multi-Tier Routing
- **L0 — System / Intent:** Direct intents (`settings:`, `geo:`, media keys, volume) skipping UI perception.
- **L1 — Static Playbooks:** External JSON playbooks (`here_wego_navigate`, `spotify_search_and_play`, `telegram_draft_message`, plus generated playbooks) hot-reloaded without rebuilding the APK.
- **L1.5 — Decision Router:** Lightweight on-device classifier (`app/src/main/assets/models/decision_router_v1.json`) + `SlotExtractor` handling Italian typos/paraphrases in a few milliseconds without starting L2.
- **L2 — SLM Fallback:** On-demand GGUF inference via `libagent_worker.so` for unmapped screens.

## Repository Layout
- `app/` — Controller APK source, resources, bundled `jniLibs/arm64-v8a/libagent_*.so`, `assets/models/decision_router_v1.json`, and JVM unit tests.
- `native_worker/` — C++ `llama.cpp` UDS worker (`CMakeLists.txt`, `src/`, NDK build scripts).
- `native_asr/` — C++ `whisper.cpp` CLI ASR wrapper (`CMakeLists.txt`, `src/main.cpp`, NDK build scripts).
- `specs/` — JSON schemas (`playbook_l1.schema.json`, `app_map_v1.schema.json`).
- `tools/decision_model/` — L1.5 dataset, training script (`train_router.py`), and exported artifacts.
- `tools/mappatore_dela/` — Host CLI that pulls on-device app maps over ADB, synthesizes L1 playbooks, validates them deterministically, and hot-reloads them.
- `tools/termux_mvp/` — Early Phase 0 Termux benchmark & UI pruning scripts.

## Quick Build & Test (Windows PowerShell)

```powershell
$env:JAVA_HOME = "C:\Program Files\Java\jdk-17"
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

Optional native rebuilds (require Android NDK + CMake + local `llama.cpp` / `whisper.cpp` checkouts):
- Worker (`libagent_worker.so`): `native_worker\tools\build_worker_ndk_a51.ps1`
- ASR (`libagent_asr.so`): `native_asr\tools\build_asr_ndk_a51.ps1`

### External Models on Device
Large model weights are excluded from Git and staged on-device under `/sdcard/Android/data/com.aiandroid.agent/files/models/`:
- LLM (L2): `LFM2.5-1.2B-Instruct-QAD-Q4_0.gguf` (or `Qwen3.5-0.8B-Q4_0.gguf`)
- ASR (Voice): `ggml-base-q5_1.bin` (or `ggml-tiny-q5_1.bin`)

### Verify Offline Permissions
```powershell
C:\Android\build-tools\36.0.0\aapt2.exe dump permissions app\build\outputs\apk\debug\app-debug.apk
```
