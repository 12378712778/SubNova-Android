# Third-Party Licenses & Model Attributions

## Scope & Separation of Licenses

1. **SubNova Source Code**: Original source code in this repository is licensed under the **MIT License** (see [`LICENSE`](LICENSE)).
2. **Third-Party Libraries**: SubNova links against or integrates the third-party open-source libraries listed below. Each library remains governed by its respective license.
3. **External AI Model Weights (Not Distributed Here)**: **This repository does NOT host, bundle, or distribute any AI model weights** (`.onnx`, `.gguf`, `tokens.txt`, or split `.part*` files).

> **⚠️ Important Compliance Notice (Non-Commercial Restriction)**: The **MIT License applies solely to SubNova source code**. Any APK that bundles or distributes `Sakura-1.5B-Qwen2.5-v1.0-GGUF` or `GalTransl-v4-4B-2601` weights is governed by **[CC-BY-NC-SA-4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/) (Non-Commercial, ShareAlike)** and is restricted to **non-commercial use only**, subject to attribution and ShareAlike requirements.

---

## Third-Party Open-Source Libraries

| Component | Version / Scope | Upstream Repository | License |
| :--- | :--- | :--- | :--- |
| **llama.cpp** | Native C/C++ LLM inference engine (`app/src/main/cpp/llama.cpp`) | https://github.com/ggml-org/llama.cpp | MIT License |
| **ggml** | Tensor library bundled inside `llama.cpp` | https://github.com/ggml-org/ggml | MIT License |
| **ARM KleidiAI** | ARMv8/v9 NEON & i8mm micro-kernel acceleration (`app/src/main/cpp/kleidiai-src`) | https://github.com/ARM-software/kleidiai | Apache License 2.0 |
| **sherpa-onnx** | `v1.13.5` (ASR & VAD Android AAR / JitPack dependency) | https://github.com/k2-fsa/sherpa-onnx | Apache License 2.0 |
| **ONNX Runtime** | Native ONNX inference runtime packaged within `sherpa-onnx` | https://github.com/microsoft/onnxruntime | MIT License |
| **Kotlin Stdlib / Compose Compiler** | Kotlin `2.0.21` standard library & Compose compiler plugin | https://github.com/JetBrains/kotlin | Apache License 2.0 |
| **Google Guava** | Transitive utility library (via AndroidX Media3) | https://github.com/google/guava | Apache License 2.0 |
| **AndroidX Core / Lifecycle / Activity / DocumentFile** | `core-ktx` 1.15.0, `lifecycle-runtime-ktx` 2.8.7, `activity-compose` 1.9.3, `documentfile` 1.0.1 | https://github.com/androidx/androidx | Apache License 2.0 |
| **Jetpack Compose** | Compose BOM `2024.12.01` (`ui`, `ui-graphics`, `ui-tooling-preview`, `material3`, `material-icons-extended`) | https://github.com/androidx/androidx | Apache License 2.0 |
| **AndroidX Media3** | `1.5.1` (`media3-transformer`, `media3-effect`, `media3-muxer`, `media3-common`, `media3-container`) | https://github.com/androidx/media | Apache License 2.0 |
| **Kotlinx Coroutines** | `1.9.0` (`kotlinx-coroutines-android`) | https://github.com/Kotlin/kotlinx.coroutines | Apache License 2.0 |
| **JUnit 4** | `4.13.2` (unit tests only, `testImplementation`) | https://github.com/junit-team/junit4 | Eclipse Public License 1.0 (EPL-1.0) |

---

## External AI Models (User-Supplied / Not Bundled in Repository)

| Model | Role in SubNova | Upstream Source | License / Model Terms |
| :--- | :--- | :--- | :--- |
| **Silero VAD** | Voice Activity Detection (`silero_vad.onnx`) | https://github.com/snakers4/silero-vad (packaged via `k2-fsa/sherpa-onnx`) | MIT License |
| **SenseVoice-Small** | Real-time & offline Japanese ASR (`model.int8.onnx` + `tokens.txt`, int8 quantized via `sherpa-onnx`) | https://github.com/FunAudioLLM/SenseVoice | [FunASR Model Open Source License Agreement v1.1](https://github.com/modelscope/FunASR/blob/main/MODEL_LICENSE) |
| **SakuraLLM (`Sakura-1.5B-Qwen2.5-v1.0-GGUF`)** | Fast real-time Japanese-to-Chinese translation (`translator/*.gguf`) | https://huggingface.co/SakuraLLM/Sakura-1.5B-Qwen2.5-v1.0-GGUF | [CC-BY-NC-SA-4.0 (Non-Commercial, ShareAlike)](https://creativecommons.org/licenses/by-nc-sa/4.0/) |
| **GalTransl (`GalTransl-v4-4B-2601`)** | High-quality Japanese-to-Chinese translation (`translator-hq/Galtransl-v4-4B-2601-Q5_K_S.gguf.part*`) | https://huggingface.co/SakuraLLM/GalTransl-v4-4B-2601 | [CC-BY-NC-SA-4.0 (Non-Commercial, ShareAlike)](https://creativecommons.org/licenses/by-nc-sa/4.0/) |
| **OpenAI Whisper** *(Internal Experimental)* | Internal experimental ASR code support only (not exposed in v10.0.0 runtime UI) | https://github.com/openai/whisper | MIT License |

---

## License Reference Links

- **MIT License**: https://opensource.org/licenses/MIT
- **Apache License 2.0**: https://www.apache.org/licenses/LICENSE-2.0
- **Eclipse Public License 1.0 (EPL-1.0)**: https://www.eclipse.org/legal/epl-v10.html
- **CC-BY-NC-SA-4.0**: https://creativecommons.org/licenses/by-nc-sa/4.0/
- **FunASR Model Open Source License Agreement v1.1**: https://github.com/modelscope/FunASR/blob/main/MODEL_LICENSE
