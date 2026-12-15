<div align="center">

# SubNova v10.0.0

**100% 纯离线 Android 日译中实时悬浮字幕 & 本地视频双语硬字幕压制工具**

[简体中文](README.md) | [English](README_EN.md)

[![Release](https://img.shields.io/badge/Release-v10.0.0-blue?style=flat-square)](https://github.com/12378712778/SubNova/releases/tag/v10.0.0)
[![Code License](https://img.shields.io/badge/Code%20License-MIT-green?style=flat-square)](LICENSE)
[![Android](https://img.shields.io/badge/Android-10%2B%20(API%2029%2B)-3DDC84?style=flat-square&logo=android&logoColor=white)](app/src/main/AndroidManifest.xml)
[![ABI](https://img.shields.io/badge/ABI-arm64--v8a-orange?style=flat-square)](#%EF%B8%8F-硬件兼容性与-sigill-崩溃说明必读)
[![INTERNET Permission](https://img.shields.io/badge/INTERNET%20Permission-ZERO-brightgreen?style=flat-square)](#权限透明说明)
[![Engine](https://img.shields.io/badge/Engine-Media3%20%2B%20llama.cpp-purple?style=flat-square)](#双管线架构总览)

</div>

> **🔗 生态联动 — 配合 [VidSave](https://github.com/12378712778/VidSave) 一键离线压制双语字幕**
> SubNova 已注册系统 `ACTION_SEND` / `ACTION_VIEW`（`video/*`）视频接收入口。使用 **[VidSave](https://github.com/12378712778/VidSave)** 保存网络或本地视频后，只需点击系统「分享」并选择 **SubNova**，即可一键将视频送入 SubNova 离线双语硬字幕压制管线，全程零联网、自动写入系统相册。

SubNova 是一款面向 Android 10+（`arm64-v8a`）的端侧 AI 字幕应用：通过系统内录实时生成日中双语悬浮字幕，并支持使用 AndroidX Media3 GPU 管线将本地视频离线压制为带双语硬字幕的成片。应用**零 `INTERNET` 权限**，从语音检测、识别、翻译到视频渲染全部在设备本地完成。

### 核心特性

- **零网络权限（OS 级纯离线）**：`AndroidManifest.xml` 未声明 `INTERNET` 及任何网络权限，所有音视频与文本数据绝不离开设备。
- **实时悬浮双语字幕**：基于 `MediaProjection` 系统内录 + `Silero VAD` 端点检测 + `SenseVoice-Small` 语音识别 + `Sakura-1.5B` 端侧翻译，通过悬浮窗叠层显示，并支持快捷设置磁贴（Quick Settings Tile）一键启停。
- **大体积视频 GPU 硬字幕导出**：基于 AndroidX Media3 `1.5.1`（Transformer / Effect / Muxer）硬件加速压制，支持 1.5GB+ 大视频稳定导出（本地 `cacheDir` 落盘 + `MediaStore` 流式拷贝、HEVC/H.264 自动选择、HDR 线性光修正与 60s 卡死看门狗），并可按需启用高质量 4B 翻译模型（`GalTransl-v4-4B-2601`）。
- **ARM64 端侧推理极致优化**：集成 `llama.cpp` + ARM `KleidiAI` NEON/i8mm CPU 后端（纯 CPU，无 Vulkan 依赖），配合 T=0 并行 ASR 与 4B 预热、C++ 后台 `readahead()`、高内存设备 `SenseVoice` 常驻、`GGML_CPU_REPACK` 与 LTO 优化端侧吞吐。

---

## SubNova vs 传统云端字幕 / 翻译工具

| 对比维度 | SubNova v10.0.0（纯端侧离线） | 传统云端字幕 / 翻译工具 |
| :--- | :--- | :--- |
| **隐私与离线能力** | OS 级零 `INTERNET` 权限，音视频与文本 100% 留存本地 | 需上传音频或整段视频至云端服务器处理 |
| **使用成本** | 开源免费，无 API Token 计费、无订阅与时长额度限制 | 按分钟/字符计费或需付费会员，长视频成本高 |
| **实时延迟** | 本地端点检测与端侧推理，无网络往返抖动 | 受网络带宽、代理链路与云端排队波动影响 |
| **大体积视频硬字幕** | Media3 GPU 本地硬编直出，支持 1.5GB+ 长视频稳定压制 | 受上传带宽与云端单文件体积/时长上限限制 |
| **网络依赖** | 飞行模式、高铁/航班、弱网与无代理环境均可正常使用 | 强依赖稳定外网或代理，断网即不可用 |

---

## Full 版 vs Lite 版对比

v10.0.0 提供 **Full 全量版** 与 **Lite 轻量版** 两种打包形态，方便按设备内存与分发渠道按需选择：

| 对比维度 | Full 版 (`SubNova-v10.0.apk`) | Lite 版 (`SubNova-v10.0-lite.apk` / `lite-compat`) |
| :--- | :--- | :--- |
| **预计 APK 体积** | ~3.8–3.9 GiB（接近 ZIP32 4 GiB 上限） | **~1.2–1.3 GiB** |
| **内置翻译模型** | `Sakura-1.5B`（实时） + `GalTransl-4B`（高质量离线压制） | 仅内置 `Sakura-1.5B`（同时负责实时与离线压制） |
| **推荐运行内存** | 推荐 **12GB+ RAM** 旗舰机型 | 适合 **6–8GB RAM** 及主流中端机型 |
| **分发便捷性** | 超出 GitHub Releases 单文件 2 GiB 上限，需自行构建或分卷分发 | **< 2 GiB**，可直接通过 GitHub Releases 单文件分发 |
| **构建命令** | `.\build_all_in_one.ps1` / `gradle assembleRelease` | `.\build_all_in_one.ps1 -Lite` / `-PsubnovaLite=true` |

---

## 双管线架构总览

```mermaid
flowchart LR
    subgraph RT["实时悬浮字幕管线 (Real-Time Floating Subtitle Pipeline)"]
        direction LR
        MP["MediaProjection (系统内录)"] --> VAD["Silero VAD (端点检测)"]
        VAD --> SV1["SenseVoice-Small (本地 ASR)"]
        SV1 --> SK1["Sakura-1.5B (实时翻译)"]
        SK1 --> OV["Overlay (全局双语悬浮窗)"]
    end

    subgraph OFF["离线视频硬字幕管线 (Offline Video Hardsub Pipeline)"]
        direction LR
        VS["VidSave / 本地视频"] --> AE["Audio Extract (音轨提取)"]
        AE --> PAR["T=0 并行: SenseVoice + 1.5B/4B"]
        PAR --> M3["Media3 GPU Transformer (硬字幕压制)"]
        M3 --> MS["MediaStore Gallery (写入系统相册)"]
    end
```

---

## 语言支持与多语种扩展

- **v10.0.0 默认开箱语言**：当前默认内置模型与翻译提示词面向 **日语 → 简体中文（`JA -> ZH`）** 场景深度调优（覆盖实时悬浮字幕与离线双语硬字幕）。
- **底层多语种 ASR 原生能力**：内置的 `SenseVoice-Small` 语音识别模型原生支持 **日语 / 英语 / 中文 / 韩语 / 粤语** 离线高精度转写，无需更换 ASR 引擎即可识别多语种音轨。
- **GGUF 翻译引擎多语种扩展**：推理底层基于通用 `llama.cpp` GGUF 引擎，支持在构建时替换为 **英语 → 中文（`EN -> ZH`）** 或其他语种的 Qwen/Llama 系列 GGUF 翻译模型，并按需调整翻译提示词与打包资源。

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

当前 v10.0.0 **仅支持构建时打包内置模型**（应用内未开放运行时 SAF 外部模型导入 UI）。构建全量离线 APK 时，请将模型按如下目录放置于 `app/src/main/assets/models/`（构建 Lite 版时无需 `translator-hq/`）：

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
    └── ...                                       # 也可放置 <2GB 的单个 .gguf 文件（Lite 版可省略此目录）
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

`build_all_in_one.ps1` 会**自动下载** `llama.cpp`、`KleidiAI`、`silero_vad.onnx` 以及（Full 模式下）`Galtransl-v4-4B-2601-Q5_K_S.gguf`（自动切分为 500 MB 分片并在校验后清理 `temp_4b/`）；而 **`sense-voice/`（`model.int8.onnx` + `tokens.txt`）与 `translator/*.gguf` 需预先放入对应目录或通过 `-CacheDir` 提供**。

```powershell
# Full 全量版构建（直连官方源，产物输出至 dist\SubNova-v10.0.apk）
.\build_all_in_one.ps1

# Lite 轻量版构建（仅打包 Sakura-1.5B，~1.2–1.3 GiB，产物输出至 dist\SubNova-v10.0-lite.apk）
.\build_all_in_one.ps1 -Lite

# Lite 通用兼容版构建（armv8-a + 关闭 KleidiAI，适配所有老款 ARM64 设备，产物输出至 dist\SubNova-v10.0-lite-compat.apk）
.\build_all_in_one.ps1 -Lite -Compat

# 常用参数示例：使用国内镜像、指定 GitHub 代理前缀、复用本地缓存目录、并复制到桌面
.\build_all_in_one.ps1 -UseCnMirrors -GitHubMirrorPrefix "https://your-github-mirror" -CacheDir "D:\SubNovaCache" -CopyToDesktop
```

常用参数说明：
- `-Lite`：启用轻量版构建（传入 `-PsubnovaLite=true`），跳过 `Galtransl-v4-4B-2601-Q5_K_S.gguf` 打包，产物约 1.2–1.3 GiB。
- `-Compat`：启用老款 ARM64 通用兼容编译（`armv8-a` 且关闭 KleidiAI），避免不支持 `i8mm`/`bf16` 的设备触发 `SIGILL`。
- `-UseCnMirrors`：启用 Hugging Face 国内镜像（`hf-mirror.com`）与 Gradle 阿里云镜像（`-PuseCnMirrors=true`）。
- `-GitHubMirrorPrefix <Url>`：可选 GitHub 下载代理前缀（未传时直连官方 `https://github.com/...`）。
- `-CacheDir <Path>`：指定本地资产/模型复用缓存目录，避免重复下载。
- `-CopyToDesktop`：构建成功后额外将产物 APK 复制到桌面。

### 3. 标准 Gradle 命令行构建（Linux / macOS / Windows）

在备齐 `app/src/main/cpp/llama.cpp` 与 `app/src/main/assets/models/` 后，预装 Gradle 8.9+ 即可直接运行（或先执行 `gradle wrapper --gradle-version 8.9` 生成 `./gradlew`）：

```bash
# 运行单元测试
gradle testDebugUnitTest --no-daemon

# 构建 Full Release APK（默认 SM8850 / ARMv8.6+）
gradle assembleRelease --no-daemon --max-workers=2

# 构建 Lite Release APK（排除 4B 模型，~1.2–1.3 GiB）
gradle assembleRelease -PsubnovaLite=true --no-daemon --max-workers=2

# 构建 Lite + 通用 ARMv8-a 兼容版 APK（适配所有 Android 10+ ARM64 设备）
gradle assembleRelease -PsubnovaLite=true -PsubnovaArmArch=armv8-a -PsubnovaKleidiAi=false --no-daemon --max-workers=2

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
