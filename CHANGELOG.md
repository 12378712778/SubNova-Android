# Changelog

All notable changes to **SubNova-Android** are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [10.0.0] - 2026-12-15

### Added
- **Single-Codebase Lite Edition (`-PsubnovaLite=true` / `.\build_all_in_one.ps1 -Lite`)**: Excludes `translator-hq/` at build time (`versionName = "10.0.0-lite"`, `BuildConfig.IS_LITE_EDITION`), producing a ~1.34 GiB APK suitable for 6–8 GB RAM devices and direct GitHub Releases distribution.
- **ARMv8.2+ Compatibility Builds (`-Compat` / `-PsubnovaArmArch` / `-PsubnovaKleidiAi`)**: Override target ISA and KleidiAI micro-kernels directly via Gradle properties without editing source files, avoiding `SIGILL` crashes on non-ARMv8.6 devices.
- **Media3 1.5.1 1.5GB+ Large-Video GPU Hardsub Pipeline**:
  - Stages transcoded output in local `cacheDir` first and atomically stream-copies (1 MiB buffer) to `MediaStore` (`IS_PENDING = 1 -> 0`) on `Dispatchers.IO`, eliminating FUSE muxing stalls.
  - Automatic HEVC (`video/hevc`) vs H.264 (`video/avc`) encoder selection based on input codec/resolution, plus lossless audio passthrough.
  - OpenGL HDR linear-light shader correction (`uIsLinearColor`, `texturePoolCapacity = 2`, no per-frame `glGetError()`), live frame-count progress fallback, and a 60-second stall watchdog.
- **T=0 Parallel Warmup & Native `readahead()`**:
  - Launches SenseVoice ASR and 4B LLM loading concurrently at T=0; retains SenseVoice resident on `>= 10 GB` RAM devices.
  - Adds lock-free JNI `nativePrefetchModel` (`posix_fadvise(..., POSIX_FADV_WILLNEED)`) triggered when entering the Offline Video tab or video picker, plus a RAII C++ background `readahead()` thread during `llama_model_load_from_file` (preserving `use_extra_bufts = true` and ARM64 KleidiAI / `i8mm` 8×8 repacked kernels).
- **VidSave Ecosystem Integration**: Registers `ACTION_SEND` / `ACTION_VIEW` (`video/*`) for one-tap sharing from [VidSave](https://github.com/12378712778/VidSave) directly into SubNova's offline hardsub pipeline.
- **Open-Source Governance & CI**: Added GitHub Actions `Zero-INTERNET & Privacy Guard` + Kotlin/JVM unit test CI, bilingual `README.md` / `README_EN.md`, `SECURITY.md`, `CONTRIBUTING.md`, `THIRD_PARTY_LICENSES.md`, and issue/PR templates.

### Changed
- Upgraded toolchain and core dependencies to **Kotlin `2.0.21`**, **AGP `8.7.3`**, **Media3 `1.5.1`**, and **compileSdk / targetSdk `35`**.
- Updated syskv cache suffix to `.v100_` and removed hardcoded fallback release signing passwords from `app/build.gradle.kts`.
- Hardened SAF filename sanitization (`canonicalPath` containment check) and added `O_CLOEXEC` to native `open()` calls in `llama_jni.cpp`.

### Fixed
- Resolved Media3 `1.5.1` `ExportResult` decoder lookup, HDR double-gamma subtitle washout, Main-thread `System.loadLibrary` during prefetch, and cancellation responsiveness during native 4B model initialization.
- Caught `Throwable` (re-throwing `CancellationException`) in `OfflineVideoSubtitleService` to prevent stuck foreground state or leaked WakeLocks on `OutOfMemoryError`.
