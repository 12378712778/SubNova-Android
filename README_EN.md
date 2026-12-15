<div align="center">

# SubNova v10.0.0

**100% Offline Android Japanese-to-Chinese Live Floating Subtitles & Local Video Bilingual Hardsub Exporter**

[简体中文](README.md) | [English](README_EN.md)

[![Release](https://img.shields.io/github/v/release/12378712778/SubNova-Android?label=Release&color=blue)](https://github.com/12378712778/SubNova-Android/releases/tag/v10.0.0)
[![Code License](https://img.shields.io/badge/Code%20License-MIT-green.svg)](LICENSE)
[![Android](https://img.shields.io/badge/Android-10%2B%20%28API%2029%2B%29-3DDC84?logo=android&logoColor=white)](app/src/main/AndroidManifest.xml)
[![ABI](https://img.shields.io/badge/ABI-arm64--v8a-lightgrey)](app/build.gradle.kts)
[![INTERNET Permission](https://img.shields.io/badge/INTERNET%20Permission-ZERO-brightgreen)](app/src/main/AndroidManifest.xml)
[![Engine](https://img.shields.io/badge/Engine-Media3%20%2B%20llama.cpp-orange)](app/src/main/java/com/subnova/app/video/HardsubVideoExporter.kt)

**🔗 Companion project: [VidSave](https://github.com/12378712778/VidSave) — download videos, share them to SubNova in one tap, then translate and burn bilingual hardsubs offline**

</div>

SubNova is an on-device AI subtitle app for Android 10+ (`arm64-v8a`). It generates live Japanese-to-Chinese bilingual floating captions from system audio capture, and exports local videos with burned-in bilingual hardsubs through the AndroidX Media3 GPU pipeline. The app requests **zero `INTERNET` permission** — voice detection, recognition, translation and video rendering all happen locally on the device.

### Core Features

- **Zero network permission (OS-level offline)**: `AndroidManifest.xml` declares neither `INTERNET` nor any other network permission; audio, video and text never leave the device.
- **Live floating bilingual subtitles**: `MediaProjection` system audio capture + `Silero VAD` endpointing + `SenseVoice-Small` speech recognition + `Sakura-1.5B` on-device translation, rendered as a floating overlay, with a Quick Settings Tile for one-tap start/stop.
- **Local video bilingual hardsub export**: hardware-accelerated encoding via AndroidX Media3 `1.5.1` (Transformer / Effect / Muxer), with an optional high-quality 4B translation model (`GalTransl-v4-4B-2601`).
- **ARM64 on-device inference optimization**: `llama.cpp` + ARM `KleidiAI` NEON/i8mm CPU backend (CPU only, no Vulkan dependency), tuned with `GGML_CPU_REPACK` and LTO.
- **Ecosystem integration (one-tap import from VidSave)**: besides picking a local video inside SubNova, you can pair it with my other open-source project [**VidSave**](https://github.com/12378712778/VidSave) — after downloading or saving a video in VidSave, share it to SubNova via Android system share (`ACTION_SEND` / `ACTION_VIEW`). SubNova jumps straight to the "Offline Video" tab, prewarms the 4B translation model, and burns bilingual hardsubs directly into a new file in the gallery, completing the "download → offline translation → hardsub master" workflow.

---

## 📊 SubNova vs. Traditional Cloud Subtitle / Translation Tools

| Dimension | SubNova v10.0.0 | Traditional cloud subtitle / translation tools |
| :--- | :--- | :--- |
| **Network & privacy** | Zero `INTERNET` permission; audio, video and text **never leave the device** | Requires uploading audio/video; privacy and compliance risk |
| **Cost** | Build once, free forever: no subscription, no API key, no per-call billing | Pay-as-you-go / subscription / limited free tier |
| **Works offline in airplane mode** | ✅ Fully usable (recognition, translation and encoding all on-device) | ❌ Unusable without a network |
| **System audio capture (MediaProjection)** | ✅ Captures audio played by any app and overlays live captions | Mostly microphone-only, or requires extra plugins / screen-casting permissions |
| **Media3 GPU hardsub encoding** | ✅ Hardware-accelerated export straight to the gallery, audio 100% passthrough | Usually only exports SRT; a second pass in an editor is needed |
| **Scoped Storage, no broad permissions** | ✅ SAF / MediaStore only, no `MANAGE_EXTERNAL_STORAGE` | Often requests broad storage or full-disk access |

---

## 🧭 Dual-Pipeline Architecture

```mermaid
flowchart LR
    subgraph LIVE["1. Live Floating Captions Pipeline"]
        A1["MediaProjection<br/>system audio capture"] --> A2["Silero VAD<br/>endpointing"]
        A2 --> A3["SenseVoice-Small<br/>offline ASR"]
        A3 --> A4["Sakura-1.5B<br/>llama.cpp translation"]
        A4 --> A5["Floating overlay<br/>JA-ZH bilingual captions"]
    end
    subgraph OFF["2. Offline Video Hardsub Pipeline"]
        B1["VidSave share / local file<br/>ACTION_SEND · ACTION_VIEW · SAF"] --> B2["OfflineVideoSubtitleService"]
        B2 --> B3["Silero VAD + SenseVoice-Small"]
        B3 --> B4["Sakura-1.5B / GalTransl-4B"]
        B4 --> B5["Media3 1.5.1<br/>GPU hardsub encoding"]
        B5 --> B6["Gallery via MediaStore"]
    end
```

---

## 🔗 Ecosystem Integration / Quick Local Video Import (with VidSave)

Besides picking a local video inside SubNova, you can pair it with my other open-source project [**VidSave**](https://github.com/12378712778/VidSave) (Android video downloader, GPL-3.0) to chain "download → offline translation → hardsub master" into one workflow:

1. **Download**: download or save a video locally in **VidSave**;
2. **Share**: tap system share in VidSave (or any player / file manager) and choose **SubNova** — the app registers `ACTION_SEND` (`video/*`) and `ACTION_VIEW` (`content://` / `file://` + `video/*`) intent filters;
3. **Prewarm**: SubNova jumps to the "Offline Video" tab, loads the video, and prefetches (prewarms) the 4B translation model `GalTransl-v4-4B-2601` in parallel;
4. **Master**: Japanese-to-Chinese bilingual subtitles are generated and burned in through the Media3 GPU pipeline, and the hardsubbed video is saved to the gallery.

Everything runs 100% offline: no network permission, no manual model import.

---

## 🌐 Language Support & Multilingual Extensibility

**The default bundled models in v10.0.0 target Japanese-to-Chinese translation (JA → ZH)**: both the live caption pipeline and the offline video hardsub pipeline ship with JA → ZH models (`Sakura-1.5B-Qwen2.5-v1.0` for live, `GalTransl-v4-4B-2601` for high quality).

The underlying stack is multilingual by design, so extending it is inexpensive:

| Capability | v10.0.0 default | Extensible to |
| :--- | :--- | :--- |
| **Offline speech recognition (ASR)** | `SenseVoice-Small` (via `sherpa-onnx`) | **Natively supports Japanese / English / Chinese / Korean / Cantonese (JA / EN / ZH / KO / YUE)** offline recognition |
| **On-device translation (MT)** | JA → ZH (`llama.cpp` GGUF engine) | Developers can swap in any compatible **English translation (EN → ZH)** or **multilingual GGUF model** at build time, adjusting prompts and sampling controls, while keeping a single APK strictly `< 4.00 GiB` |

> **Note**: this repository ships no model weights. To use the extensions above, bring your own `.gguf` / `.onnx` weights and comply with their respective licenses.
> Which language pair would you like next (e.g. EN → ZH, KO → ZH, YUE → ZH)? Please open an [Issue](https://github.com/12378712778/SubNova-Android/issues) and let me know.

---

## ⚠️ Hardware Compatibility & `SIGILL` Crash Notice (Must Read)

The default `arm64-v8a` native build targets **Snapdragon 8 Elite (SM8850)** and modern **ARMv8.6+** flagship SoCs with aggressive instruction-set flags:

```text
GGML_CPU_ARM_ARCH=armv8.6-a+dotprod+fp16+fp16fml+i8mm+bf16+rcpc
GGML_CPU_KLEIDIAI=ON
```

- On **older ARM64 devices without `i8mm` or `bf16`**, the default binary triggers an immediate **`SIGILL` (illegal instruction) crash** during load/inference.
- To avoid 128-bit SVE performance regressions, the default build explicitly excludes `+sve`/`+sve2` and disables Vulkan (`GGML_VULKAN=OFF`).

### Adapting to other ARM64 devices (no source changes needed)

`app/build.gradle.kts` and `CMakeLists.txt` let you override the architecture and the KleidiAI switch via Gradle properties:

- **Default flagship profile (SM8850 / ARMv8.6+)**: no extra flags.
- **Recent ARMv8.2+ devices (`dotprod` + `fp16`)**:
  ```bash
  gradle assembleRelease -PsubnovaArmArch=armv8.2-a+dotprod+fp16 --no-daemon --max-workers=2
  ```
- **All Android 10 (`minSdk 29`) ARM64 devices**:
  ```bash
  gradle assembleRelease -PsubnovaArmArch=armv8-a -PsubnovaKleidiAi=false --no-daemon --max-workers=2
  ```

---

## Model Preparation & Directory Layout

> **⚠️ Important compliance notice (license boundary)**:
> - This repository **contains no AI model weights** (`app/src/main/assets/models/`, `*.gguf` and `*.onnx` are git-ignored).
> - **The MIT License covers the SubNova source code only.** Any APK that bundles or distributes `Sakura-1.5B-Qwen2.5-v1.0-GGUF` or `GalTransl-v4-4B-2601` weights is governed by **`CC-BY-NC-SA-4.0` (Non-Commercial, ShareAlike)** — see [`THIRD_PARTY_LICENSES.md`](THIRD_PARTY_LICENSES.md).

### Bundled model directory layout

v10.0.0 **only supports build-time bundled models** (there is no runtime SAF model-import UI). To build a fully offline APK, place the models under `app/src/main/assets/models/` as follows:

```text
app/src/main/assets/models/
├── sense-voice/
│   ├── model.int8.onnx                           # SenseVoice-Small int8 quantized model
│   └── tokens.txt                                # vocabulary file
├── vad/
│   └── silero_vad.onnx                           # Silero VAD model
├── translator/
│   └── sakura-1.5b-qwen2.5-v1.0-q4_k_m.gguf      # live translation 1.5B model (Q4_K_M recommended)
└── translator-hq/
    ├── Galtransl-v4-4B-2601-Q5_K_S.gguf.part00   # models >2GB split into 500MB parts (lowercase t in filename)
    ├── Galtransl-v4-4B-2601-Q5_K_S.gguf.part01
    └── ...                                       # a single .gguf file under 2GB is also accepted
```

### Upstream model sources & licenses

| Directory | Recommended model | Upstream source | License |
| :--- | :--- | :--- | :--- |
| `sense-voice/` | SenseVoice-Small (`model.int8.onnx` + `tokens.txt`) | [k2-fsa/sherpa-onnx (`asr-models`)](https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models) / [FunAudioLLM/SenseVoice](https://github.com/FunAudioLLM/SenseVoice) | [FunASR Model License v1.1](https://github.com/modelscope/FunASR/blob/main/MODEL_LICENSE) |
| `vad/` | `silero_vad.onnx` | [k2-fsa/sherpa-onnx (`asr-models`)](https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models) / [snakers4/silero-vad](https://github.com/snakers4/silero-vad) | MIT |
| `translator/` | `Sakura-1.5B-Qwen2.5-v1.0` (`Q4_K_M` GGUF) | [SakuraLLM/Sakura-1.5B-Qwen2.5-v1.0-GGUF](https://huggingface.co/SakuraLLM/Sakura-1.5B-Qwen2.5-v1.0-GGUF) | [CC-BY-NC-SA-4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/) |
| `translator-hq/` | `Galtransl-v4-4B-2601-Q5_K_S.gguf` (lowercase `t`) | [SakuraLLM/GalTransl-v4-4B-2601](https://huggingface.co/SakuraLLM/GalTransl-v4-4B-2601) | [CC-BY-NC-SA-4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/) |

### Split assembly & APK size ceiling

- **Beyond the Android AssetManager 2 GB per-file limit**: `BundledModelExtractor` recognizes `*.gguf.part00`, `*.gguf.part01`… (500 MB each) and losslessly assembles them into `noBackupFilesDir/models/` on first use, keeping multi-GB models out of cloud backup.
- **APK size ceiling**: due to the ZIP32 format, a single APK must stay strictly below `4,294,967,295` bytes (~4.00 GiB), so a `Q4_K_M` quantized live translation model is recommended.

---

## Build & Release Signing

### Requirements

- **JDK**: 17
- **Gradle**: 8.9+ (the repository ships no binary `gradle-wrapper.jar`; install Gradle 8.9+ and use `gradle` directly, or run `gradle wrapper --gradle-version 8.9` first)
- **Android SDK**: `compileSdk 35` / `minSdk 29` / `targetSdk 35`
- **Android NDK**: `27.2.12479018`
- **CMake**: `3.22.1`
- **AGP / Kotlin**: AGP `8.7.3`, Kotlin `2.0.21`
- **Native & speech dependencies**:
  - `app/src/main/cpp/llama.cpp/` (must provide `llama_batch_ext_init` and `LLAMA_LOAD_MODE_MMAP`)
  - `app/src/main/cpp/kleidiai-src/` (optional local cache; otherwise fetched by CMake `FetchContent`)
  - `app/libs/sherpa-onnx-*.aar` (optional local AAR; otherwise pulled from JitPack `com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v1.13.5`)

### 1. Configure release signing

Place the signing keystore `subnova-release.jks` in the repository root, then provide the credentials in **either** way (never commit `.jks` or `keystore.properties`):

**Option A: create `keystore.properties` in the repository root**

```properties
storePassword=your_store_password
keyAlias=your_key_alias
keyPassword=your_key_password
```

**Option B: inject environment variables**

```bash
export SUBNOVA_STORE_PASSWORD="your_store_password"
export SUBNOVA_KEY_ALIAS="your_key_alias"
export SUBNOVA_KEY_PASSWORD="your_key_password"
```

*(In PowerShell use `$env:SUBNOVA_STORE_PASSWORD = "..."` etc. Without signing configured, an unsigned release APK is produced.)*

### 2. One-click automated build (Windows PowerShell)

`build_all_in_one.ps1` **automatically downloads** `llama.cpp`, `KleidiAI`, `silero_vad.onnx` and `Galtransl-v4-4B-2601-Q5_K_S.gguf` (split into 500 MB parts and cleaned up after verification), while **`sense-voice/` (`model.int8.onnx` + `tokens.txt`) and `translator/*.gguf` must be provided beforehand or via `-CacheDir`**. The artifact is written to `dist/SubNova-v10.0.apk`.

```powershell
# Default build (official sources, artifact at dist\SubNova-v10.0.apk)
.\build_all_in_one.ps1

# Common options: China mirrors, GitHub proxy prefix, local cache dir, copy to desktop
.\build_all_in_one.ps1 -UseCnMirrors -GitHubMirrorPrefix "https://your-github-mirror" -CacheDir "D:\SubNovaCache" -CopyToDesktop
```

Option reference:
- `-UseCnMirrors`: enables the Hugging Face mirror (`hf-mirror.com`) and Aliyun Gradle mirrors (`-PuseCnMirrors=true`).
- `-GitHubMirrorPrefix <Url>`: optional GitHub download proxy prefix (official `https://github.com/...` when omitted).
- `-CacheDir <Path>`: local asset/model cache directory to avoid re-downloading.
- `-CopyToDesktop`: additionally copies `dist\SubNova-v10.0.apk` to the desktop after a successful build.

### 3. Standard Gradle CLI build (Linux / macOS / Windows)

With `app/src/main/cpp/llama.cpp` and `app/src/main/assets/models/` in place, install Gradle 8.9+ and run directly (or generate `./gradlew` via `gradle wrapper --gradle-version 8.9`):

```bash
# Run unit tests
gradle testDebugUnitTest --no-daemon

# Build the release APK (default SM8850 / ARMv8.6+)
gradle assembleRelease --no-daemon --max-workers=2

# Prefer Aliyun Maven mirrors in China
gradle assembleRelease -PuseCnMirrors=true --no-daemon --max-workers=2
```

Artifact path: `app/build/outputs/apk/release/`.

---

## Permission Transparency

The following are **all** permissions declared in `app/src/main/AndroidManifest.xml` — there are no hidden permissions:

| Permission | Why it is needed |
| :--- | :--- |
| `RECORD_AUDIO` | Obtains the audio stream to be recognized through the system capture pipeline (local inference only, never uploaded). |
| `SYSTEM_ALERT_WINDOW` | Draws the global floating window that shows live JA-ZH subtitles above other video players. |
| `FOREGROUND_SERVICE` | Runs the foreground service so live captions and offline encoding stay stable in the background. |
| `FOREGROUND_SERVICE_MEDIA_PROJECTION` | Android 14+ media projection foreground service type (`SubtitleForegroundService`) for capturing system audio. |
| `FOREGROUND_SERVICE_MEDIA_PROCESSING` | Android 15+ media processing foreground service type (`OfflineVideoSubtitleService`) for local video transcription, translation and Media3 hardsub encoding. |
| `POST_NOTIFICATIONS` | Android 13+ notifications for foreground service status and offline encoding progress/completion. |
| `WAKE_LOCK` | Prevents CPU sleep from interrupting inference during live captions or long offline encodes. |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Guides the user to whitelist the app so long background tasks are not killed by battery savers. |

**Privacy & storage boundaries**:
- **Zero network permission**: no `INTERNET`, `ACCESS_NETWORK_STATE` or any other network permission.
- **Zero broad storage permission**: no `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE` or `MANAGE_EXTERNAL_STORAGE`; local video selection and output saving strictly use Android **Scoped Storage / MediaStore / SAF**.
- **Cloud backup disabled**: `android:allowBackup="false"`, and extracted models live in `noBackupFilesDir/models`.

---

## License & Third-Party Notices

- The source code of this project is released under the **MIT License** — see [`LICENSE`](LICENSE).
- Third-party libraries and external AI model weight licenses (including the `CC-BY-NC-SA-4.0` non-commercial terms of SakuraLLM / GalTransl) are documented in [`THIRD_PARTY_LICENSES.md`](THIRD_PARTY_LICENSES.md).
