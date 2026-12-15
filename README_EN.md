<div align="center">

# SubNova v10.0.0

**100% Offline Android Real-Time Floating Subtitle & Local Video Bilingual Hardsub Tool (JA → ZH)**

[简体中文](README.md) | [English](README_EN.md)

[![Release](https://img.shields.io/badge/Release-v10.0.0-blue?style=flat-square)](https://github.com/12378712778/SubNova/releases/tag/v10.0.0)
[![Code License](https://img.shields.io/badge/Code%20License-MIT-green?style=flat-square)](LICENSE)
[![Android](https://img.shields.io/badge/Android-10%2B%20(API%2029%2B)-3DDC84?style=flat-square&logo=android&logoColor=white)](app/src/main/AndroidManifest.xml)
[![ABI](https://img.shields.io/badge/ABI-arm64--v8a-orange?style=flat-square)](#%EF%B8%8F-hardware-compatibility--sigill-crash-notice-read-first)
[![INTERNET Permission](https://img.shields.io/badge/INTERNET%20Permission-ZERO-brightgreen?style=flat-square)](#permissions-transparency)
[![Engine](https://img.shields.io/badge/Engine-Media3%20%2B%20llama.cpp-purple?style=flat-square)](#dual-pipeline-architecture)

</div>

> **🔗 Ecosystem Integration — One-Tap Offline Hardsubbing with [VidSave](https://github.com/12378712778/VidSave)**
> SubNova registers Android `ACTION_SEND` / `ACTION_VIEW` (`video/*`) intent filters. After saving any video with **[VidSave](https://github.com/12378712778/VidSave)**, tap system **Share → SubNova** to send the video straight into SubNova's offline bilingual hardsubbing pipeline—zero network traffic, automatically exported to your device gallery.

SubNova is an on-device AI subtitle application for Android 10+ (`arm64-v8a`). It generates real-time Japanese-to-Chinese bilingual floating subtitles via system audio capture, and renders bilingual hardsubs onto local videos completely offline using the AndroidX Media3 GPU pipeline. With **zero `INTERNET` permission**, every step—from voice activity detection, ASR, and LLM translation to video rendering—runs strictly on-device.

### Core Features

- **Zero Network Permissions (OS-Level Pure Offline)**: `AndroidManifest.xml` declares neither `INTERNET` nor any other network permission. No audio, video, or text ever leaves your device.
- **Real-Time Floating Bilingual Subtitles**: Powered by `MediaProjection` internal audio capture + `Silero VAD` endpointing + `SenseVoice-Small` ASR + `Sakura-1.5B` on-device translation, rendered as a system overlay with one-tap Quick Settings Tile control.
- **Large-Video GPU Bilingual Hardsub Export**: Built on AndroidX Media3 `1.5.1` (Transformer / Effect / Muxer) for hardware-accelerated rendering, engineered for 1.5GB+ long videos (local `cacheDir` staging + `MediaStore` streaming copy, automatic HEVC/H.264 selection, HDR linear-light fix, and a 60s stall watchdog), with optional high-quality 4B translation (`GalTransl-v4-4B-2601`).
- **ARM64 On-Device Inference Optimization**: Integrates `llama.cpp` + ARM `KleidiAI` NEON/i8mm CPU backend (pure CPU, no Vulkan dependency), paired with T=0 parallel ASR + 4B warmup, C++ background `readahead()`, high-RAM `SenseVoice` residency, `GGML_CPU_REPACK`, and LTO.

---

## SubNova vs Traditional Cloud Subtitle / Translation Tools

| Dimension | SubNova v10.0.0 (100% On-Device) | Traditional Cloud Subtitle / Translation Tools |
| :--- | :--- | :--- |
| **Privacy & Offline Capability** | OS-level zero `INTERNET` permission; audio, video & text stay 100% local | Requires uploading audio streams or full video files to remote servers |
| **Cost** | Free & open-source; zero API token fees, subscriptions, or duration quotas | Per-minute / per-character billing or paid subscriptions; expensive for long videos |
| **Real-Time Latency** | Local VAD + on-device inference with zero network round-trip jitter | Sensitive to network latency, proxy hops, and cloud queue congestion |
| **Large Video Hardsubbing** | Local Media3 GPU hardware encoding, supporting 1.5GB+ long videos | Bottlenecked by upload bandwidth and cloud file-size / duration limits |
| **Network Dependency** | Works in airplane mode, on flights/trains, and in zero-connectivity environments | Requires a stable internet connection or proxy; unusable offline |

---

## Full vs Lite Edition Comparison

v10.0.0 ships in two build editions—**Full** and **Lite**—so you can match your device RAM and distribution channel:

| Dimension | Full Edition (`SubNova-v10.0.apk`) | Lite Edition (`SubNova-v10.0-lite.apk` / `lite-compat`) |
| :--- | :--- | :--- |
| **Approx. APK Size** | ~3.8–3.9 GiB (near the 4 GiB ZIP32 ceiling) | **~1.2–1.3 GiB** |
| **Bundled Translation Models** | `Sakura-1.5B` (real-time) + `GalTransl-4B` (high-quality offline hardsub) | `Sakura-1.5B` only (handles both real-time & offline hardsub) |
| **Recommended RAM** | **12GB+ RAM** flagship devices recommended | Ideal for **6–8GB RAM** and mainstream devices |
| **Distribution** | Exceeds GitHub Releases' 2 GiB single-file limit (self-build or split archive) | **< 2 GiB**, directly distributable via GitHub Releases |
| **Build Command** | `.\build_all_in_one.ps1` / `gradle assembleRelease` | `.\build_all_in_one.ps1 -Lite` / `-PsubnovaLite=true` |

---

## Dual-Pipeline Architecture

```mermaid
flowchart LR
    subgraph RT["Real-Time Floating Subtitle Pipeline"]
        direction LR
        MP["MediaProjection (System Audio)"] --> VAD["Silero VAD (Endpointing)"]
        VAD --> SV1["SenseVoice-Small (On-Device ASR)"]
        SV1 --> SK1["Sakura-1.5B (Real-Time LLM)"]
        SK1 --> OV["Overlay (Floating Bilingual Subtitles)"]
    end

    subgraph OFF["Offline Video Hardsub Pipeline"]
        direction LR
        VS["VidSave / Local Video"] --> AE["Audio Extract"]
        AE --> PAR["T=0 Parallel: SenseVoice + 1.5B/4B"]
        PAR --> M3["Media3 GPU Transformer (Hardsub Render)"]
        M3 --> MS["MediaStore Gallery (Save to Device)"]
    end
```

---

## Language Support & Multilingual Extensibility

- **Default Out-of-the-Box Pair (v10.0.0)**: The default bundled weights and translation prompts in v10.0.0 are tuned for **Japanese → Simplified Chinese (`JA -> ZH`)** across both real-time floating subtitles and offline bilingual hardsubbing.
- **Native Multilingual ASR**: The bundled `SenseVoice-Small` ASR model natively supports offline speech recognition for **Japanese, English, Chinese, Korean, and Cantonese** without swapping the ASR engine.
- **Swappable GGUF Translation Engine**: Because translation runs on standard `llama.cpp` GGUF models, you can swap in **English → Chinese (`EN -> ZH`)** or other Qwen/Llama-family GGUF translation models at build time and customize the prompt template accordingly.

---

## ⚠️ Hardware Compatibility & `SIGILL` Crash Notice (Read First)

The default `arm64-v8a` native build targets **Snapdragon 8 Elite (SM8850)** and modern **ARMv8.6+** flagship SoCs with aggressive ISA flags:

```text
GGML_CPU_ARM_ARCH=armv8.6-a+dotprod+fp16+fp16fml+i8mm+bf16+rcpc
GGML_CPU_KLEIDIAI=ON
```

- On **older ARM64 devices that do not support `i8mm` or `bf16`**, running the default binary will immediately trigger a **`SIGILL` (Illegal Instruction) crash** during model loading or inference.
- To avoid 128-bit SVE performance regressions, the default build explicitly excludes `+sve`/`+sve2` and disables Vulkan (`GGML_VULKAN=OFF`).

### Targeting Other ARM64 Devices (No Source Edits Required)

`app/build.gradle.kts` and `CMakeLists.txt` expose Gradle properties to override both target architecture and KleidiAI:

- **Default Flagship Profile (SM8850 / ARMv8.6+)**: No extra flags required.
- **Recent ARMv8.2+ Devices (with `dotprod` + `fp16`)**:
  ```bash
  gradle assembleRelease -PsubnovaArmArch=armv8.2-a+dotprod+fp16 --no-daemon --max-workers=2
  ```
- **Universal Compatibility for All Android 10 (`minSdk 29`) ARM64 Devices**:
  ```bash
  gradle assembleRelease -PsubnovaArmArch=armv8-a -PsubnovaKleidiAi=false --no-daemon --max-workers=2
  ```

---

## Model Preparation & Directory Layout

> **⚠️ Important Compliance Notice (License Boundary)**:
> - This repository **does NOT host or distribute any AI model weights** (`app/src/main/assets/models/` and `*.gguf` / `*.onnx` are gitignored).
> - **The MIT License covers SubNova source code only**. Any APK that bundles or distributes `Sakura-1.5B-Qwen2.5-v1.0-GGUF` or `GalTransl-v4-4B-2601` weights is governed by **[CC-BY-NC-SA-4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/) (Non-Commercial, ShareAlike)**. See [`THIRD_PARTY_LICENSES.md`](THIRD_PARTY_LICENSES.md) for full details.

### Bundled Model Directory Layout

v10.0.0 **only supports build-time bundled models** (runtime SAF external model import UI is not exposed). For a Full offline APK, place model files under `app/src/main/assets/models/` as follows (`translator-hq/` is omitted for Lite builds):

```text
app/src/main/assets/models/
├── sense-voice/
│   ├── model.int8.onnx                           # SenseVoice-Small int8 quantized ASR model
│   └── tokens.txt                                # Vocabulary tokens file
├── vad/
│   └── silero_vad.onnx                           # Silero VAD model
├── translator/
│   └── sakura-1.5b-qwen2.5-v1.0-q4_k_m.gguf      # Real-time 1.5B translator (Q4_K_M recommended)
└── translator-hq/
    ├── Galtransl-v4-4B-2601-Q5_K_S.gguf.part00   # >2GB model split into 500MB chunks (note lowercase 't')
    ├── Galtransl-v4-4B-2601-Q5_K_S.gguf.part01
    └── ...                                       # Or a single <2GB .gguf file (omitted in Lite builds)
```

### Upstream Model Sources & Licenses

| Directory | Recommended Model | Upstream Source | License |
| :--- | :--- | :--- | :--- |
| `sense-voice/` | SenseVoice-Small (`model.int8.onnx` + `tokens.txt`) | [k2-fsa/sherpa-onnx (`asr-models`)](https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models) / [FunAudioLLM/SenseVoice](https://github.com/FunAudioLLM/SenseVoice) | [FunASR Model License v1.1](https://github.com/modelscope/FunASR/blob/main/MODEL_LICENSE) |
| `vad/` | `silero_vad.onnx` | [k2-fsa/sherpa-onnx (`asr-models`)](https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models) / [snakers4/silero-vad](https://github.com/snakers4/silero-vad) | MIT |
| `translator/` | `Sakura-1.5B-Qwen2.5-v1.0` (`Q4_K_M` GGUF) | [SakuraLLM/Sakura-1.5B-Qwen2.5-v1.0-GGUF](https://huggingface.co/SakuraLLM/Sakura-1.5B-Qwen2.5-v1.0-GGUF) | [CC-BY-NC-SA-4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/) |
| `translator-hq/` | `Galtransl-v4-4B-2601-Q5_K_S.gguf` (lowercase `t`) | [SakuraLLM/GalTransl-v4-4B-2601](https://huggingface.co/SakuraLLM/GalTransl-v4-4B-2601) | [CC-BY-NC-SA-4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/) |

### Chunk Reassembly & APK Size Ceiling

- **Bypassing Android AssetManager's 2 GB Single-File Limit**: `BundledModelExtractor` automatically detects `*.gguf.part00`, `*.gguf.part01`… (500 MB per chunk) and losslessly reassembles them on first on-demand use into `noBackupFilesDir/models/` (preventing Android cloud backup from syncing multi-GB weights).
- **APK Size Limit**: Due to the ZIP32 format ceiling, a single APK must stay strictly below `4,294,967,295` bytes (~4.00 GiB). Using the `Q4_K_M` quantization for the 1.5B real-time model is strongly recommended.

---

## Build & Release Signing

### Prerequisites

- **JDK**: 17
- **Gradle**: 8.9+ (this repository does not commit binary `gradle-wrapper.jar`; install Gradle 8.9+ and run `gradle` directly, or run `gradle wrapper --gradle-version 8.9` first)
- **Android SDK**: `compileSdk 35` / `minSdk 29` / `targetSdk 35`
- **Android NDK**: `27.2.12479018`
- **CMake**: `3.22.1`
- **AGP / Kotlin**: AGP `8.7.3`, Kotlin `2.0.21`
- **Native & Speech Dependencies**:
  - `app/src/main/cpp/llama.cpp/` (must include `llama_batch_ext_init` and `LLAMA_LOAD_MODE_MMAP`)
  - `app/src/main/cpp/kleidiai-src/` (optional local cache; auto-fetched via CMake `FetchContent` if omitted)
  - `app/libs/sherpa-onnx-*.aar` (optional local AAR; auto-resolved from JitPack `com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v1.13.5` if omitted)

### 1. Configure Release Signing

Place your keystore `subnova-release.jks` in the repository root and provide credentials via **either** method below (never commit `.jks` or `keystore.properties` to Git):

**Method A: Create `keystore.properties` in the repository root**

```properties
storePassword=your_store_password
keyAlias=your_key_alias
keyPassword=your_key_password
```

**Method B: Inject via Environment Variables**

```bash
export SUBNOVA_STORE_PASSWORD="your_store_password"
export SUBNOVA_KEY_ALIAS="your_key_alias"
export SUBNOVA_KEY_PASSWORD="your_key_password"
```

*(In PowerShell, use `$env:SUBNOVA_STORE_PASSWORD = "..."`, etc. Without signing config, Gradle produces an unsigned Release APK.)*

### 2. One-Click Automated Build (Windows PowerShell)

`build_all_in_one.ps1` **automatically downloads** `llama.cpp`, `KleidiAI`, `silero_vad.onnx`, and (in Full mode) `Galtransl-v4-4B-2601-Q5_K_S.gguf` (splitting into 500 MB chunks and cleaning `temp_4b/` after verification). You must **pre-stage `sense-voice/` (`model.int8.onnx` + `tokens.txt`) and `translator/*.gguf`** in their respective directories or supply them via `-CacheDir`.

```powershell
# Full Edition build (official upstream sources; output: dist\SubNova-v10.0.apk)
.\build_all_in_one.ps1

# Lite Edition build (Sakura-1.5B only, ~1.2–1.3 GiB; output: dist\SubNova-v10.0-lite.apk)
.\build_all_in_one.ps1 -Lite

# Lite Universal Compat build (armv8-a + KleidiAI OFF for older ARM64 devices; output: dist\SubNova-v10.0-lite-compat.apk)
.\build_all_in_one.ps1 -Lite -Compat

# Common flags: CN mirrors, GitHub proxy prefix, reusable local cache, copy APK to Desktop
.\build_all_in_one.ps1 -UseCnMirrors -GitHubMirrorPrefix "https://your-github-mirror" -CacheDir "D:\SubNovaCache" -CopyToDesktop
```

Key flags:
- `-Lite`: Enables Lite build (`-PsubnovaLite=true`), omitting `Galtransl-v4-4B-2601-Q5_K_S.gguf` (~1.2–1.3 GiB APK).
- `-Compat`: Builds with universal `armv8-a` and KleidiAI disabled to prevent `SIGILL` on devices lacking `i8mm`/`bf16`.
- `-UseCnMirrors`: Uses Hugging Face China mirror (`hf-mirror.com`) and Aliyun Gradle mirror (`-PuseCnMirrors=true`).
- `-GitHubMirrorPrefix <Url>`: Optional GitHub download proxy prefix (defaults to direct `https://github.com/...`).
- `-CacheDir <Path>`: Local cache directory to reuse downloaded models/assets across builds.
- `-CopyToDesktop`: Copies the resulting APK to your Desktop upon success.

### 3. Standard Gradle CLI Build (Linux / macOS / Windows)

Once `app/src/main/cpp/llama.cpp` and `app/src/main/assets/models/` are in place, run directly with Gradle 8.9+ (or generate `./gradlew` via `gradle wrapper --gradle-version 8.9`):

```bash
# Run unit tests
gradle testDebugUnitTest --no-daemon

# Build Full Release APK (default SM8850 / ARMv8.6+)
gradle assembleRelease --no-daemon --max-workers=2

# Build Lite Release APK (excludes 4B model, ~1.2–1.3 GiB)
gradle assembleRelease -PsubnovaLite=true --no-daemon --max-workers=2

# Build Lite + Universal ARMv8-a Compat APK (all Android 10+ ARM64 devices)
gradle assembleRelease -PsubnovaLite=true -PsubnovaArmArch=armv8-a -PsubnovaKleidiAi=false --no-daemon --max-workers=2

# Prefer Aliyun Maven mirror for CN networks
gradle assembleRelease -PuseCnMirrors=true --no-daemon --max-workers=2
```

Build outputs are placed in `app/build/outputs/apk/release/`.

---

## Permissions Transparency

Below is the **complete list of permissions** declared in `app/src/main/AndroidManifest.xml`, with zero hidden permissions:

| Permission | Purpose & Necessity |
| :--- | :--- |
| `RECORD_AUDIO` | Works with Android audio playback capture to read audio buffers for local ASR (never uploaded). |
| `SYSTEM_ALERT_WINDOW` | Draws the global floating overlay to display real-time bilingual subtitles over video players. |
| `FOREGROUND_SERVICE` | Keeps real-time subtitle and offline hardsub services alive reliably in the background. |
| `FOREGROUND_SERVICE_MEDIA_PROJECTION` | Android 14+ foreground service type (`SubtitleForegroundService`) for live internal audio capture. |
| `FOREGROUND_SERVICE_MEDIA_PROCESSING` | Android 15+ foreground service type (`OfflineVideoSubtitleService`) for local ASR, translation, and Media3 hardsubbing. |
| `POST_NOTIFICATIONS` | Android 13+ notification channel for active service status and offline video export progress/completion. |
| `WAKE_LOCK` | Prevents CPU sleep from interrupting inference during live subtitles or long offline video exports. |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Guides users to exempt the app from aggressive battery killing during long-running local tasks. |

**Privacy & Storage Boundaries**:
- **Zero Network Permissions**: Neither `INTERNET` nor `ACCESS_NETWORK_STATE` (or any other network permission) is declared.
- **Zero Broad Storage Permissions**: No `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`, or `MANAGE_EXTERNAL_STORAGE`; all video picking and gallery exports strictly use Android **Scoped Storage / MediaStore / SAF**.
- **Cloud Backup Disabled**: `android:allowBackup="false"` is enforced, and extracted models are stored under `noBackupFilesDir/models`.

---

## Open-Source License & Third-Party Notices

- SubNova's original source code is licensed under the **MIT License** — see [`LICENSE`](LICENSE).
- Third-party open-source libraries and external AI model weight licenses (including the `CC-BY-NC-SA-4.0` non-commercial terms for SakuraLLM / GalTransl) are documented in [`THIRD_PARTY_LICENSES.md`](THIRD_PARTY_LICENSES.md).
