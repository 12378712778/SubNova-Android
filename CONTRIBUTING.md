# Contributing to SubNova-Android

Thank you for your interest in contributing to **SubNova-Android**! Before opening an issue or pull request, please review the non-negotiable project rules below.

## Non-Negotiable Rules

1. **Zero-INTERNET & Strict Privacy Boundary**
   - **Never** add `android.permission.INTERNET`, `ACCESS_NETWORK_STATE`, `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`, `MANAGE_EXTERNAL_STORAGE`, `READ_MEDIA_VIDEO`, `READ_MEDIA_AUDIO`, or `android:allowBackup="true"` to `app/src/main/AndroidManifest.xml`.
   - All video selection and gallery export must continue to use Android Scoped Storage / SAF / MediaStore.
   - This rule is automatically enforced by CI (`Zero-INTERNET & Privacy Guard`).

2. **Model Weight, Binary & Secret Hygiene**
   - **Never** commit `.gguf`, `.gguf.part*`, `.onnx`, `.aar`, `.so`, `.jks`, `.keystore`, `keystore.properties`, `local.properties`, or any private credentials/tokens.
   - Respect the license boundary: SubNova source code is licensed under **MIT** (`LICENSE`), while external SakuraLLM / GalTransl model weights are governed by **CC-BY-NC-SA-4.0 (Non-Commercial, ShareAlike)** (`THIRD_PARTY_LICENSES.md`).
   - Keep source code, dictionaries, prompts, and tests strictly SFW and free of personal information (PII).

## Development & Verification Commands

### Lightweight Local Verification (No Native `llama.cpp` or Model Weights Required)

Requires **JDK 17** and **Gradle 8.9+**:

```bash
gradle :app:compileDebugKotlin :app:testDebugUnitTest --no-daemon
```

### Full APK Build (Windows PowerShell, Including Native `llama.cpp` + KleidiAI)

Requires **Android SDK 35**, **NDK `27.2.12479018`**, **CMake `3.22.1`**, and pre-staged `sense-voice/` + `translator/*.gguf` models (see [`README.md`](README.md)):

```powershell
# Lite + ARMv8.2+ Compat APK (~1.34 GiB)
.\build_all_in_one.ps1 -Lite -Compat

# Full SM8850 / ARMv8.6+ Flagship APK
.\build_all_in_one.ps1
```

## Submitting a Pull Request

1. Fork the repository and create a focused branch from `main`.
2. Run `gradle :app:compileDebugKotlin :app:testDebugUnitTest --no-daemon` and ensure all tests pass.
3. If your change touches native JNI (`llama_jni.cpp`), Media3 GPU shaders, or hardware encoding, note the real Android device & SoC you tested on in the PR description.
4. Complete every checklist item in `.github/pull_request_template.md`.
