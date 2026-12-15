<div align="center">

# SubNova v10.0.0

**Zero-INTERNET, Hardcore ARM64 On-Device AI Real-Time Floating Subtitles & Cinema-Grade GPU Bilingual Hardsub Engine**
*No API Keys · No Subscriptions · No Cloud Uploads · Full Speed in Airplane Mode*

[简体中文](README.md) | [English](README_EN.md) | [Official Website](https://12378712778.github.io/SubNova-Android/) | [Discussions](https://github.com/12378712778/SubNova-Android/discussions)

[![CI](https://img.shields.io/github/actions/workflow/status/12378712778/SubNova-Android/ci.yml?style=for-the-badge&label=CI)](https://github.com/12378712778/SubNova-Android/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/12378712778/SubNova-Android?style=for-the-badge&color=2563EB)](https://github.com/12378712778/SubNova-Android/releases)
[![Downloads](https://img.shields.io/github/downloads/12378712778/SubNova-Android/total?style=for-the-badge&logo=android&color=3DDC84)](https://github.com/12378712778/SubNova-Android/releases)
[![Stars](https://img.shields.io/github/stars/12378712778/SubNova-Android?style=for-the-badge&logo=github&color=F59E0B)](https://github.com/12378712778/SubNova-Android/stargazers)
[![INTERNET Permission](https://img.shields.io/badge/INTERNET_Permission-ZERO-00C853?style=for-the-badge&logo=shield&logoColor=white)](#permissions-transparency)
[![Code License](https://img.shields.io/badge/Code-MIT-10B981?style=for-the-badge)](LICENSE)
[![Models License](https://img.shields.io/badge/Models-CC--BY--NC--SA--4.0-EF4444?style=for-the-badge)](THIRD_PARTY_LICENSES.md)

<br />

<a href="https://github.com/12378712778/SubNova-Android/releases/download/v10.0.0/SubNova-v10.0-lite-compat.apk">
  <img src="https://img.shields.io/badge/Download_SubNova_v10.0_Lite_Compat_APK-2563EB?style=for-the-badge&logo=android&logoColor=white" height="44" alt="Download SubNova v10.0 Lite Compat APK" />
</a>
<a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.subnova.app%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2F12378712778%2FSubNova-Android%22%2C%22author%22%3A%2212378712778%22%2C%22name%22%3A%22SubNova%22%7D">
  <img src="https://img.shields.io/badge/Obtainium-One--Click_Auto--Updates-7C3AED?style=for-the-badge&logo=android&logoColor=white" height="44" alt="Add SubNova to Obtainium for Auto-Updates" />
</a>

<sub>Official signed direct-install APK (~1.34 GiB, bundled SenseVoice-Small + Silero VAD + Sakura-1.5B, ARMv8.2+ universal compatibility against SIGILL; see <a href="#build--release-signing">Build &amp; Release Signing</a> for SM8850/ARMv8.6+ flagship builds)</sub><br />
<sub>SHA-256 Verification: Releases include <code>SHA256SUMS.txt</code> — verify downloads with <code>sha256sum -c SHA256SUMS.txt</code>.</sub>

</div>

<br />

> **🔗 VidSave Ecosystem Integration — One-Tap Offline Bilingual Hardsubbing**
> SubNova registers Android `ACTION_SEND` / `ACTION_VIEW` (`video/*`) intent filters. After saving any video with **[VidSave](https://github.com/12378712778/VidSave)**, tap system **Share → SubNova** to send the video straight into SubNova's offline bilingual hardsubbing pipeline—zero network traffic, atomically written via 1 MiB streaming copy to your system gallery (`Movies/SubNova/`).

SubNova is an on-device offline video translator and AI subtitle engine for Android 10+ (`arm64-v8a`), **built for raw anime, J-dramas, VTuber streams, and local videos**. It delivers real-time speech translation and floating Japanese-to-Chinese live captions via system audio capture, and renders bilingual hardsubs onto 1.5GB+ local videos completely offline using the AndroidX Media3 GPU pipeline. With **zero `INTERNET` permission**—automatically enforced by our [GitHub Actions Privacy Guard CI](.github/workflows/ci.yml)—every step from voice activity detection, ASR, and LLM translation to video rendering runs strictly on-device.

### Core Features

- **OS-Level Zero Network Permissions (CI-Enforced)**: `AndroidManifest.xml` declares neither `INTERNET`, `ACCESS_NETWORK_STATE`, nor any broad storage permissions. No audio, video, or text ever leaves your device.
- **Real-Time Floating Bilingual Subtitles**: Powered by `MediaProjection` internal audio capture + `Silero VAD` endpointing + `SenseVoice-Small` on-device ASR + a `<0.05ms` 349-phrase `O(1)` fast-path / `Sakura-1.5B` LLM translator, rendered as a system overlay with one-tap Quick Settings Tile control.
- **1.5GB+ Large-Video GPU Hardsub Export**: Built on AndroidX Media3 `1.5.1` (Transformer / Effect / Muxer) with local `cacheDir` staging + 1 MiB atomic `MediaStore` streaming copy, automatic HEVC/H.264 encoder selection, lossless audio passthrough, OpenGL HDR linear-light shader correction, and a 60s stall watchdog, plus optional `GalTransl-v4-4B-2601` in Full builds.
- **ARM64 On-Device Inference Optimization**: Integrates `llama.cpp` + ARM `KleidiAI` NEON/i8mm CPU backend (pure CPU, no Vulkan dependency), paired with T=0 parallel ASR + 4B warmup, C++ background `posix_fadvise` / `readahead()`, high-RAM `SenseVoice` residency, `GGML_CPU_REPACK`, and LTO.

---

## SubNova vs Cloud AI Subtitle Apps vs Desktop PC Hardsubbing

| Dimension | SubNova (100% On-Device Offline) | Cloud AI Subtitle Apps | Desktop PC Hardsubbing |
| :--- | :--- | :--- | :--- |
| **Network & Privacy** | OS-level zero `INTERNET` permission; audio, video & text stay 100% on-phone | Requires uploading audio streams or full video files to remote servers | Offline locally, but requires transferring large videos back and forth |
| **Cost & API Keys** | Free & open-source; zero API keys, subscriptions, or duration quotas | Per-minute / token billing or paid tiers; expensive for long videos | Steep setup for free tools; commercial suites often paid |
| **Real-Time Latency** | Local VAD + `<0.05ms` `O(1)` fast-path + on-device LLM; zero network jitter | Sensitive to network latency, proxies, and cloud queue congestion | Cannot overlay real-time subtitles directly on mobile players |
| **1.5GB+ Hardsubbing** | Media3 1.5.1 GPU hardware encode + HDR linear-light shader + lossless audio passthrough | Bottlenecked by upload bandwidth and cloud file-size / duration limits | Fast hardware, but requires moving final renders back to phone gallery |
| **Airplane Mode** | Runs at full speed in airplane mode, flights/trains, and offline environments | Unusable without an active internet connection | Desktop-only; unavailable on the go |
| **Open-Source Transparency** | MIT-licensed source code with CI-enforced zero-network guard | Closed-source black box with opaque cloud retention policies | Fragmented scripts and manual cross-device workflows |

---

## Full vs Lite Edition Comparison

v10.0.0 ships in two single-codebase editions—**Full** and **Lite**—so you can match your device RAM and distribution channel:

| Dimension | Full Edition (`SubNova-v10.0.apk`) | Lite Edition (`SubNova-v10.0-lite.apk` / `lite-compat`) |
| :--- | :--- | :--- |
| **Approx. APK Size** | ~3.8–3.9 GiB (near the 4 GiB ZIP32 ceiling) | **~1.34 GiB** |
| **Bundled Translation Models** | `Sakura-1.5B` (real-time) + `GalTransl-4B` (high-quality offline hardsub) | `Sakura-1.5B` only (handles both real-time & offline hardsub) |
| **Recommended RAM** | **12GB+ RAM** flagship devices recommended | Ideal for **6–8GB RAM** and mainstream devices |
| **Distribution** | Exceeds GitHub Releases' 2 GiB single-file limit (self-build) | **< 2 GiB**, directly distributable via GitHub Releases |
| **Build Command** | `.\build_all_in_one.ps1` / `gradle assembleRelease` | `.\build_all_in_one.ps1 -Lite -Compat` / `-PsubnovaLite=true` |

---

## Dual-Pipeline Architecture

```mermaid
flowchart LR
    subgraph RT["Real-Time Floating Subtitle Pipeline"]
        direction LR
        MP["MediaProjection (System Audio)"] --> VAD["Silero VAD (Endpointing)"]
        VAD --> SV1["SenseVoice-Small (On-Device ASR)"]
        SV1 --> FP["<0.05ms O(1) Fast-Path (349 phrases)"]
        SV1 --> LL1["llama.cpp + KleidiAI + i8mm (Sakura-1.5B)"]
        FP --> OV["Overlay (Floating Bilingual Subtitles)"]
        LL1 --> OV
    end

    subgraph OFF["Offline Video Hardsub Pipeline"]
        direction LR
        VS["VidSave (ACTION_SEND) / Local Video (1.5GB+)"] --> PAR["SenseVoice + Sakura-1.5B / GalTransl-4B"]
        PAR --> M3["Media3 1.5.1 OpenGL HDR Linear-Light Shader + Lossless Audio Passthrough"]
        M3 --> MS["1MB Atomic MediaStore Gallery"]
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
- For non-ARMv8.6+ devices, download the prebuilt **`SubNova-v10.0-lite-compat.apk`** (`armv8.2-a+dotprod+fp16`) from Releases, or build with the Gradle overrides below.

### Targeting Other ARM64 Devices (No Source Edits Required)

`app/build.gradle.kts` and `CMakeLists.txt` expose Gradle properties to override both target architecture and KleidiAI:

- **Default Flagship Profile (SM8850 / ARMv8.6+)**: No extra flags required.
- **Recent ARMv8.2+ Devices (with `dotprod` + `fp16`, matches `-Compat`)**:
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
# Full Edition build (SM8850 / ARMv8.6+; output: dist\SubNova-v10.0.apk)
.\build_all_in_one.ps1

# Lite Edition build (Sakura-1.5B only, ~1.34 GiB; output: dist\SubNova-v10.0-lite.apk)
.\build_all_in_one.ps1 -Lite

# Lite ARMv8.2+ Compat build (armv8.2-a+dotprod+fp16; output: dist\SubNova-v10.0-lite-compat.apk)
.\build_all_in_one.ps1 -Lite -Compat

# Legacy Android 10 ARMv8-a build (KleidiAI disabled)
.\build_all_in_one.ps1 -Lite -ArmArch "armv8-a" -DisableKleidiAi

# Common flags: CN mirrors, GitHub proxy prefix, reusable local cache, copy APK to Desktop
.\build_all_in_one.ps1 -UseCnMirrors -GitHubMirrorPrefix "https://your-github-mirror" -CacheDir "D:\SubNovaCache" -CopyToDesktop
```

Key flags:
- `-Lite`: Enables Lite build (`-PsubnovaLite=true`), omitting `Galtransl-v4-4B-2601-Q5_K_S.gguf` (~1.34 GiB APK).
- `-Compat`: Builds with ARMv8.2+ compatibility (`-PsubnovaArmArch=armv8.2-a+dotprod+fp16`) to prevent `SIGILL` on devices lacking `i8mm`/`bf16`.
- `-ArmArch <Arch>` / `-DisableKleidiAi`: Custom target ISA or disable KleidiAI for older ARMv8-a devices.
- `-UseCnMirrors`: Uses Hugging Face China mirror (`hf-mirror.com`) and Aliyun Gradle mirror (`-PuseCnMirrors=true`).
- `-GitHubMirrorPrefix <Url>`: Optional GitHub download proxy prefix (defaults to direct `https://github.com/...`).
- `-CacheDir <Path>`: Local cache directory to reuse downloaded models/assets across builds.
- `-CopyToDesktop`: Copies the resulting APK to your Desktop upon success.

### 3. Standard Gradle CLI Build (Linux / macOS / Windows)

Once `app/src/main/cpp/llama.cpp` and `app/src/main/assets/models/` are in place, run directly with Gradle 8.9+ (or generate `./gradlew` via `gradle wrapper --gradle-version 8.9`):

```bash
# Lightweight verification: compile Kotlin & run JVM unit tests (no llama.cpp or models required)
gradle :app:compileDebugKotlin :app:testDebugUnitTest --no-daemon

# Build Full Release APK (default SM8850 / ARMv8.6+)
gradle assembleRelease --no-daemon --max-workers=2

# Build Lite Release APK (excludes 4B model, ~1.34 GiB)
gradle assembleRelease -PsubnovaLite=true --no-daemon --max-workers=2

# Build Lite + ARMv8.2+ Compat APK
gradle assembleRelease -PsubnovaLite=true -PsubnovaArmArch=armv8.2-a+dotprod+fp16 --no-daemon --max-workers=2

# Build Lite + Universal ARMv8-a Compat APK (all Android 10+ ARM64 devices)
gradle assembleRelease -PsubnovaLite=true -PsubnovaArmArch=armv8-a -PsubnovaKleidiAi=false --no-daemon --max-workers=2

# Prefer Aliyun Maven mirror for CN networks
gradle assembleRelease -PuseCnMirrors=true --no-daemon --max-workers=2
```

Build outputs are placed in `app/build/outputs/apk/release/`.

---

## Permissions Transparency

Below is the **complete list of permissions** declared in `app/src/main/AndroidManifest.xml`, with zero hidden permissions (automatically guarded by [CI](.github/workflows/ci.yml) on every commit):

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
- **Zero Broad Storage Permissions**: No `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`, `MANAGE_EXTERNAL_STORAGE`, `READ_MEDIA_VIDEO`, or `READ_MEDIA_AUDIO`; all video picking and gallery exports strictly use Android **Scoped Storage / MediaStore / SAF**.
- **Cloud Backup Disabled**: `android:allowBackup="false"` is enforced, and extracted models are stored under `noBackupFilesDir/models`.

---

## Frequently Asked Questions (FAQ)

<details>
<summary><strong>1. Why is the Lite APK approximately 1.34 GiB?</strong></summary>

Because SubNova has zero `INTERNET` permission and downloads nothing after installation, the APK bundles the complete on-device AI stack (`SenseVoice-Small` int8 ASR ~239 MB + `Silero VAD` ~2 MB + `Sakura-1.5B` `Q4_K_M` GGUF ~1.0 GiB + native inference libraries) while staying under GitHub Releases' 2 GiB single-file limit for direct installation.

</details>

<details>
<summary><strong>2. Why does SubNova strictly refuse to declare <code>INTERNET</code> permission?</strong></summary>

Live audio capture and local video transcription handle sensitive personal media. Removing `INTERNET` and `ACCESS_NETWORK_STATE` at the Android manifest level—and enforcing it via GitHub Actions CI—guarantees at the OS kernel level that no data can ever leave your device.

</details>

<details>
<summary><strong>3. How do Snapdragon / MediaTek Dimensity compatibility and <code>SIGILL</code> crashes work?</strong></summary>

- **Most recent Snapdragon / Dimensity phones (ARMv8.2+)**: Install the prebuilt **`SubNova-v10.0-lite-compat.apk`** (`armv8.2-a+dotprod+fp16`) from Releases to avoid `SIGILL`.
- **Snapdragon 8 Elite (SM8850) / ARMv8.6+ flagships**: Build the default flagship target (enabling `i8mm+bf16+KleidiAI`) or Full 4B edition from source.
- **Older Android 10 ARM64 devices**: Compile with `-PsubnovaArmArch=armv8-a -PsubnovaKleidiAi=false`.

</details>

<details>
<summary><strong>4. How do I use SubNova with VidSave for one-tap offline hardsubbing?</strong></summary>

1. Install both [VidSave](https://github.com/12378712778/VidSave) and SubNova.
2. After saving a video in VidSave, tap Android's **Share** button and choose **SubNova** (or open any `video/*` file with SubNova).
3. SubNova opens directly into the offline hardsub workflow—transcribing, translating, GPU-rendering bilingual hardsubs, and atomically saving to `Movies/SubNova/` with zero internet access.

</details>

<details>
<summary><strong>5. What is the license boundary between MIT and <code>CC-BY-NC-SA-4.0</code>?</strong></summary>

- **SubNova's original source code** in this repository is licensed under the permissive **MIT License** (see [`LICENSE`](LICENSE)); no AI model weights are hosted in Git.
- **Any APK that bundles or distributes `Sakura-1.5B-Qwen2.5-v1.0-GGUF` or `GalTransl-v4-4B-2601` weights** is governed by **[CC-BY-NC-SA-4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/)** (**non-commercial use only**, with attribution and ShareAlike requirements—see [`THIRD_PARTY_LICENSES.md`](THIRD_PARTY_LICENSES.md)).

</details>

<details>
<summary><strong>6. Why SenseVoice instead of Whisper? (Whisper alternative)</strong></summary>

SubNova uses `SenseVoice-Small` INT8 ONNX for on-device ASR because its non-autoregressive architecture runs with substantially lower latency on mobile CPUs than Whisper while delivering stronger stability and accuracy on CJK languages and spoken anime dialogue.

</details>

---

## License, Security & Community

- **Source Code License**: [`LICENSE`](LICENSE) (MIT License)
- **Third-Party & Model Licenses**: [`THIRD_PARTY_LICENSES.md`](THIRD_PARTY_LICENSES.md)
- **Security Policy & Advisories**: [`SECURITY.md`](SECURITY.md)
- **Changelog**: [`CHANGELOG.md`](CHANGELOG.md)
- **Contributing Guide**: [`CONTRIBUTING.md`](CONTRIBUTING.md)
- **Code of Conduct**: [`CODE_OF_CONDUCT.md`](CODE_OF_CONDUCT.md)

---

## Star History

<a href="https://star-history.com/#12378712778/SubNova-Android&Date">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=12378712778/SubNova-Android&type=Date&theme=dark" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/svg?repos=12378712778/SubNova-Android&type=Date" />
   <img alt="Star History Chart" src="https://api.star-history.com/svg?repos=12378712778/SubNova-Android&type=Date" />
 </picture>
</a>
