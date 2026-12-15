<div align="center">

# SubNova v10.0.0

**100% 纯离线 Android 日译中实时悬浮字幕 & 本地视频双语硬字幕压制工具**

[简体中文](README.md) | [English](README_EN.md)

[![Release](https://img.shields.io/github/v/release/12378712778/SubNova-Android?label=Release&color=blue)](https://github.com/12378712778/SubNova-Android/releases/tag/v10.0.0)
[![Code License](https://img.shields.io/badge/Code%20License-MIT-green.svg)](LICENSE)
[![Android](https://img.shields.io/badge/Android-10%2B%20%28API%2029%2B%29-3DDC84?logo=android&logoColor=white)](app/src/main/AndroidManifest.xml)
[![ABI](https://img.shields.io/badge/ABI-arm64--v8a-lightgrey)](app/build.gradle.kts)
[![INTERNET Permission](https://img.shields.io/badge/INTERNET%20Permission-ZERO-brightgreen)](app/src/main/AndroidManifest.xml)
[![Engine](https://img.shields.io/badge/Engine-Media3%20%2B%20llama.cpp-orange)](app/src/main/java/com/subnova/app/video/HardsubVideoExporter.kt)

**🔗 配套生态：[VidSave](https://github.com/12378712778/VidSave) —— 下载视频后一键分享到 SubNova，离线翻译并压制双语硬字幕**

</div>

SubNova 是一款面向 Android 10+（`arm64-v8a`）的端侧 AI 字幕应用：通过系统内录实时生成日中双语悬浮字幕，并支持使用 AndroidX Media3 GPU 管线将本地视频离线压制为带双语硬字幕的成片。应用**零 `INTERNET` 权限**，从语音检测、识别、翻译到视频渲染全部在设备本地完成。

### 核心特性

- **零网络权限（OS 级纯离线）**：`AndroidManifest.xml` 未声明 `INTERNET` 及任何网络权限，所有音视频与文本数据绝不离开设备。
- **实时悬浮双语字幕**：基于 `MediaProjection` 系统内录 + `Silero VAD` 端点检测 + `SenseVoice-Small` 语音识别 + `Sakura-1.5B` 端侧翻译，通过悬浮窗叠层显示，并支持快捷设置磁贴（Quick Settings Tile）一键启停。
- **本地视频双语硬字幕导出**：基于 AndroidX Media3 `1.5.1`（Transformer / Effect / Muxer）硬件加速压制，支持按需启用高质量 4B 翻译模型（`GalTransl-v4-4B-2601`）。
- **ARM64 端侧推理优化**：集成 `llama.cpp` + ARM `KleidiAI` NEON/i8mm CPU 后端（纯 CPU，无 Vulkan 依赖），配合 `GGML_CPU_REPACK` 与 LTO 优化端侧吞吐。
- **生态联动（VidSave 一键导入）**：除在应用内手动选择本地视频外，还可配合我的另一个开源项目 [**VidSave**](https://github.com/12378712778/VidSave) 使用——在 VidSave 下载或保存本地视频后，通过 Android 系统分享（`ACTION_SEND` / `ACTION_VIEW`）一键发送到 SubNova，自动跳转到「离线视频」页并预热 4B 翻译模型，直接生成并硬件压制双语硬字幕到相册，无缝衔接「下载 → 离线翻译 → 硬字幕成片」完整工作流。

---

## 📊 SubNova vs 传统云端字幕 / 翻译工具

| 对比维度 | SubNova v10.0.0 | 传统云端字幕 / 翻译工具 |
| :--- | :--- | :--- |
| **网络与隐私** | 零 `INTERNET` 权限，音频、视频与文本 **100% 不离开设备** | 需联网上传音视频，存在隐私与合规风险 |
| **费用** | 一次构建，永久免费：无订阅、无 API Key、无调用计费 | 按量计费 / 会员订阅 / 限次免费 |
| **飞行模式离线可用** | ✅ 完全可用（识别、翻译、压制全部在端侧完成） | ❌ 断网即不可用 |
| **系统内录（MediaProjection）** | ✅ 内录任意 App 正在播放的音频，悬浮窗叠加显示 | 多数仅支持麦克风，或需额外插件 / 投屏权限 |
| **Media3 GPU 硬字幕压制** | ✅ 硬件加速直接出片到相册，音频 100% 透传 | 普遍只导出 SRT，需再用剪辑软件二次压制 |
| **Scoped Storage 零宽泛权限** | ✅ 仅用 SAF / MediaStore，无 `MANAGE_EXTERNAL_STORAGE` | 常申请宽泛存储权限或全盘访问 |

---

## 🧭 双管线架构流程图

```mermaid
flowchart LR
    subgraph LIVE["① 实时悬浮字幕管线 Live Captions"]
        A1["MediaProjection<br/>系统内录"] --> A2["Silero VAD<br/>端点检测"]
        A2 --> A3["SenseVoice-Small<br/>离线语音识别"]
        A3 --> A4["Sakura-1.5B<br/>llama.cpp 端侧翻译"]
        A4 --> A5["悬浮窗叠层<br/>日中双语字幕"]
    end
    subgraph OFF["② 离线视频硬字幕管线 Offline Video Hardsub"]
        B1["VidSave 分享 / 本地文件<br/>ACTION_SEND · ACTION_VIEW · SAF"] --> B2["OfflineVideoSubtitleService"]
        B2 --> B3["Silero VAD + SenseVoice-Small"]
        B3 --> B4["Sakura-1.5B / GalTransl-4B"]
        B4 --> B5["Media3 1.5.1<br/>GPU 硬件硬压"]
        B5 --> B6["相册 MediaStore"]
    end
```

---

## 🔗 生态联动 / 快捷导入本地视频（配合 VidSave）

除了在 SubNova 内手动选择本地视频外，还支持配合我的另一个开源项目 [**VidSave**](https://github.com/12378712778/VidSave)（Android 视频下载器，GPL-3.0）使用，把「下载 → 离线翻译 → 硬字幕成片」串成一条完整工作流：

1. **下载**：在 **VidSave** 中下载或保存视频到本地；
2. **分享**：在 VidSave（或任意播放器 / 文件管理器）点击系统分享并选择 **SubNova**——应用已注册 `ACTION_SEND`（`video/*`）与 `ACTION_VIEW`（`content://` / `file://` + `video/*`）意图过滤器；
3. **预热**：SubNova 自动跳转到「离线视频」页并载入该视频，同时预取（预热）4B 翻译模型 `GalTransl-v4-4B-2601`，无需等待手动切换；
4. **成片**：直接生成日中双语字幕，经 Media3 GPU 管线硬件压制后，双语硬字幕成片自动保存至相册。

全程 100% 离线完成，零网络权限、无需手动导入模型。

---

## 🌐 语言支持与多语种扩展

**v10.0.0 默认内置模型面向「日语翻译 / 日译中（JA → ZH）」**：实时悬浮字幕与离线视频硬字幕两条管线的默认翻译模型均为日译中（实时档 `Sakura-1.5B-Qwen2.5-v1.0`，高质量档 `GalTransl-v4-4B-2601`）。

底层能力本身是多语种的，扩展成本很低：

| 能力 | v10.0.0 默认配置 | 可扩展范围 |
| :--- | :--- | :--- |
| **离线语音识别（ASR）** | `SenseVoice-Small`（`sherpa-onnx` 引擎） | **原生支持 日语 / 英语 / 中文 / 韩语 / 粤语（JA / EN / ZH / KO / YUE）** 离线识别 |
| **端侧翻译（MT）** | 日译中 JA → ZH（`llama.cpp` GGUF 引擎） | 开发者可在构建时替换为兼容的 **英语翻译（EN → ZH）** 或 **多语种 GGUF 模型**，同步调整 Prompt 与采样控制，并保持单个 APK 严格 `< 4.00 GiB` |

> **说明**：本仓库不包含任何模型权重；上述扩展需自行准备对应 `.gguf` / `.onnx` 权重，并遵守其各自的模型协议。
> 想要哪种多语种组合（例如 EN → ZH、KO → ZH、YUE → ZH）？欢迎在 [Issues](https://github.com/12378712778/SubNova-Android/issues) 中反馈需求。

---

## ⚠️ 硬件兼容性与 `SIGILL` 崩溃说明（必读）

默认 `arm64-v8a` 原生构建针对 **Snapdragon 8 Elite (SM8850)** 及现代 **ARMv8.6+** 旗舰 SoC 开启了激进指令集编译：

```text
GGML_CPU_ARM_ARCH=armv8.6-a+dotprod+fp16+fp16fml+i8mm+bf16+rcpc
GGML_CPU_KLEIDIAI=ON
```

- 在**不支持 `i8mm` 或 `bf16` 指令集的老款 ARM64 设备**上，运行默认编译的二进制文件会在加载/推理时直接触发 **`SIGILL`（非法指令）崩溃**。
- 为规避 128-bit SVE 性能回退，默认构建已显式排除 `+sve`/`+sve2` 并关闭 Vulkan（`GGML_VULKAN=OFF`）。

### 适配其他 ARM64 设备（无需修改源码）

`app/build.gradle.kts` 与 `CMakeLists.txt` 已支持通过 Gradle 属性直接覆盖架构与 KleidiAI 开关：

- **默认旗舰配置（SM8850 / ARMv8.6+）**：无需附加参数。
- **近几年 ARMv8.2+ 设备（支持 `dotprod` + `fp16`）**：
  ```bash
  gradle assembleRelease -PsubnovaArmArch=armv8.2-a+dotprod+fp16 --no-daemon --max-workers=2
  ```
- **兼容所有 Android 10 (`minSdk 29`) 老款 ARM64 设备**：
  ```bash
  gradle assembleRelease -PsubnovaArmArch=armv8-a -PsubnovaKleidiAi=false --no-daemon --max-workers=2
  ```

---

## 模型准备与目录结构

> **⚠️ 重要合规提示（协议边界）**：
> - 本仓库**不包含任何 AI 模型权重文件**（`app/src/main/assets/models/` 与 `*.gguf` / `*.onnx` 已加入 `.gitignore`）。
> - **MIT License 仅覆盖 SubNova 源代码**。任何内置或分发 `Sakura-1.5B-Qwen2.5-v1.0-GGUF` 或 `GalTransl-v4-4B-2601` 权重的 APK 均受 **`CC-BY-NC-SA-4.0`（仅限非商业用途、相同方式共享）** 约束，详见 [`THIRD_PARTY_LICENSES.md`](THIRD_PARTY_LICENSES.md)。

### 打包内置模型目录结构

当前 v10.0.0 **仅支持构建时打包内置模型**（应用内未开放运行时 SAF 外部模型导入 UI）。构建全量离线 APK 时，请将模型按如下目录放置于 `app/src/main/assets/models/`：

```text
app/src/main/assets/models/
├── sense-voice/
│   ├── model.int8.onnx                           # SenseVoice-Small int8 量化模型
│   └── tokens.txt                                # 词表文件
├── vad/
│   └── silero_vad.onnx                           # Silero VAD 模型
├── translator/
│   └── sakura-1.5b-qwen2.5-v1.0-q4_k_m.gguf      # 实时翻译 1.5B 模型（建议 Q4_K_M）
└── translator-hq/
    ├── Galtransl-v4-4B-2601-Q5_K_S.gguf.part00   # >2GB 模型按 500MB 分片（注意文件名小写 t）
    ├── Galtransl-v4-4B-2601-Q5_K_S.gguf.part01
    └── ...                                       # 也可放置 <2GB 的单个 .gguf 文件
```

### 上游模型来源与协议

| 目录 | 推荐模型 | 上游来源 | 协议 |
| :--- | :--- | :--- | :--- |
| `sense-voice/` | SenseVoice-Small (`model.int8.onnx` + `tokens.txt`) | [k2-fsa/sherpa-onnx (`asr-models`)](https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models) / [FunAudioLLM/SenseVoice](https://github.com/FunAudioLLM/SenseVoice) | [FunASR Model License v1.1](https://github.com/modelscope/FunASR/blob/main/MODEL_LICENSE) |
| `vad/` | `silero_vad.onnx` | [k2-fsa/sherpa-onnx (`asr-models`)](https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models) / [snakers4/silero-vad](https://github.com/snakers4/silero-vad) | MIT |
| `translator/` | `Sakura-1.5B-Qwen2.5-v1.0` (`Q4_K_M` GGUF) | [SakuraLLM/Sakura-1.5B-Qwen2.5-v1.0-GGUF](https://huggingface.co/SakuraLLM/Sakura-1.5B-Qwen2.5-v1.0-GGUF) | [CC-BY-NC-SA-4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/) |
| `translator-hq/` | `Galtransl-v4-4B-2601-Q5_K_S.gguf`（小写 `t`） | [SakuraLLM/GalTransl-v4-4B-2601](https://huggingface.co/SakuraLLM/GalTransl-v4-4B-2601) | [CC-BY-NC-SA-4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/) |

### 分片拼装与 APK 体积上限

- **突破 Android AssetManager 2 GB 单文件限制**：`BundledModelExtractor` 支持自动识别 `*.gguf.part00`、`*.gguf.part01`…（每片 500 MB），并在首次按需使用时将其无损拼装至 `noBackupFilesDir/models/`（防止系统云备份同步数 GB 模型）。
- **APK 体积上限**：受 ZIP32 格式限制，单个 APK 总大小必须严格小于 `4,294,967,295` 字节（约 4.00 GiB），因此实时翻译模型建议使用 `Q4_K_M` 量化版本。

---

## 构建与发布签名

### 环境要求

- **JDK**: 17
- **Gradle**: 8.9+（仓库不含二进制 `gradle-wrapper.jar`，请预装 Gradle 8.9+ 后直接使用 `gradle` 或先执行 `gradle wrapper --gradle-version 8.9`）
- **Android SDK**: `compileSdk 35` / `minSdk 29` / `targetSdk 35`
- **Android NDK**: `27.2.12479018`
- **CMake**: `3.22.1`
- **AGP / Kotlin**: AGP `8.7.3`、Kotlin `2.0.21`
- **原生与语音依赖**：
  - `app/src/main/cpp/llama.cpp/`（需包含 `llama_batch_ext_init` 与 `LLAMA_LOAD_MODE_MMAP`）
  - `app/src/main/cpp/kleidiai-src/`（可选本地缓存；未提供时由 CMake `FetchContent` 自动拉取）
  - `app/libs/sherpa-onnx-*.aar`（可选本地 AAR；未提供时自动从 JitPack 拉取 `com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v1.13.5`）

### 1. 配置 Release 签名

将签名密钥库 `subnova-release.jks` 放置于仓库根目录，然后通过以下**任一方式**提供口令（请勿将 `.jks` 或 `keystore.properties` 提交至 Git）：

**方式 A：在仓库根目录创建 `keystore.properties`**

```properties
storePassword=your_store_password
keyAlias=your_key_alias
keyPassword=your_key_password
```

**方式 B：通过环境变量注入**

```bash
export SUBNOVA_STORE_PASSWORD="your_store_password"
export SUBNOVA_KEY_ALIAS="your_key_alias"
export SUBNOVA_KEY_PASSWORD="your_key_password"
```

*(PowerShell 可使用 `$env:SUBNOVA_STORE_PASSWORD = "..."` 等进行设置；未配置签名时将产出未签名 Release APK。)*

### 2. 一键自动化构建（Windows PowerShell）

`build_all_in_one.ps1` 会**自动下载** `llama.cpp`、`KleidiAI`、`silero_vad.onnx` 以及 `Galtransl-v4-4B-2601-Q5_K_S.gguf`（自动切分为 500 MB 分片并在校验后清理 `temp_4b/`）；而 **`sense-voice/`（`model.int8.onnx` + `tokens.txt`）与 `translator/*.gguf` 需预先放入对应目录或通过 `-CacheDir` 提供**。构建完成后产物输出至 `dist/SubNova-v10.0.apk`。

```powershell
# 默认构建（直连官方源，产物输出至 dist\SubNova-v10.0.apk）
.\build_all_in_one.ps1

# 常用参数示例：使用国内镜像、指定 GitHub 代理前缀、复用本地缓存目录、并复制到桌面
.\build_all_in_one.ps1 -UseCnMirrors -GitHubMirrorPrefix "https://your-github-mirror" -CacheDir "D:\SubNovaCache" -CopyToDesktop
```

常用参数说明：
- `-UseCnMirrors`：启用 Hugging Face 国内镜像（`hf-mirror.com`）与 Gradle 阿里云镜像（`-PuseCnMirrors=true`）。
- `-GitHubMirrorPrefix <Url>`：可选 GitHub 下载代理前缀（未传时直连官方 `https://github.com/...`）。
- `-CacheDir <Path>`：指定本地资产/模型复用缓存目录，避免重复下载。
- `-CopyToDesktop`：构建成功后额外将 `dist\SubNova-v10.0.apk` 复制到桌面。

### 3. 标准 Gradle 命令行构建（Linux / macOS / Windows）

在备齐 `app/src/main/cpp/llama.cpp` 与 `app/src/main/assets/models/` 后，预装 Gradle 8.9+ 即可直接运行（或先执行 `gradle wrapper --gradle-version 8.9` 生成 `./gradlew`）：

```bash
# 运行单元测试
gradle testDebugUnitTest --no-daemon

# 构建 Release APK（默认 SM8850 / ARMv8.6+）
gradle assembleRelease --no-daemon --max-workers=2

# 国内网络环境优先走阿里云 Maven 镜像
gradle assembleRelease -PuseCnMirrors=true --no-daemon --max-workers=2
```

产物输出路径：`app/build/outputs/apk/release/`。

---

## 权限透明说明

以下为 `app/src/main/AndroidManifest.xml` 中声明的**全部权限**，无任何隐藏权限：

| 权限 | 必要性与具体用途 |
| :--- | :--- |
| `RECORD_AUDIO` | 配合系统音频捕获管线获取待识别音频流（仅本地推理，不上传）。 |
| `SYSTEM_ALERT_WINDOW` | 绘制全局悬浮窗，在其他视频播放器画面上方实时展示日中双语字幕。 |
| `FOREGROUND_SERVICE` | 运行前台服务，确保实时字幕与离线压制过程在后台稳定运行。 |
| `FOREGROUND_SERVICE_MEDIA_PROJECTION` | Android 14+ 媒体投影前台服务类型（`SubtitleForegroundService`），用于实时内录系统播放音频。 |
| `FOREGROUND_SERVICE_MEDIA_PROCESSING` | Android 15+ 媒体处理前台服务类型（`OfflineVideoSubtitleService`），用于本地视频转写、翻译与 Media3 硬字幕压制。 |
| `POST_NOTIFICATIONS` | Android 13+ 展示前台服务状态通知及离线视频压制进度/完成提醒。 |
| `WAKE_LOCK` | 在实时字幕或长视频离线压制期间防止 CPU 休眠导致推理中断。 |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | 引导用户将应用加入电池优化白名单，避免后台长任务被系统省电策略强制终止。 |

**隐私与存储边界声明**：
- **零网络权限**：未声明 `INTERNET`、`ACCESS_NETWORK_STATE` 等任何网络权限。
- **零宽泛存储权限**：未声明 `READ_EXTERNAL_STORAGE`、`WRITE_EXTERNAL_STORAGE` 或 `MANAGE_EXTERNAL_STORAGE`；本地视频选择与成片保存均严格使用 Android **Scoped Storage / MediaStore / SAF**。
- **禁用云端备份**：已设置 `android:allowBackup="false"`，且解压后的模型存放于 `noBackupFilesDir/models`。

---

## 开源协议与第三方声明

- 本项目源代码基于 **MIT License** 开源，详见 [`LICENSE`](LICENSE)。
- 第三方开源库及外部 AI 模型权重协议归属（含 SakuraLLM / GalTransl 的 `CC-BY-NC-SA-4.0` 非商业条款）详见 [`THIRD_PARTY_LICENSES.md`](THIRD_PARTY_LICENSES.md)。
