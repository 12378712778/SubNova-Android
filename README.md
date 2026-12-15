<div align="center">

# SubNova v10.0.0

**零联网权限、硬核 ARM64 端侧 AI 实时悬浮字幕 & 电影级 GPU 双语硬字幕压制引擎**
*无 API Key · 无订阅 · 无云端上传 · 飞行模式满血开跑*

[简体中文](README.md) | [English](README_EN.md) | [官网](https://12378712778.github.io/SubNova-Android/zh.html) | [Discussions 问答区](https://github.com/12378712778/SubNova-Android/discussions)

[![CI](https://img.shields.io/github/actions/workflow/status/12378712778/SubNova-Android/ci.yml?style=for-the-badge&label=CI)](https://github.com/12378712778/SubNova-Android/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/12378712778/SubNova-Android?style=for-the-badge&color=2563EB)](https://github.com/12378712778/SubNova-Android/releases)
[![Downloads](https://img.shields.io/github/downloads/12378712778/SubNova-Android/total?style=for-the-badge&logo=android&color=3DDC84)](https://github.com/12378712778/SubNova-Android/releases)
[![Stars](https://img.shields.io/github/stars/12378712778/SubNova-Android?style=for-the-badge&logo=github&color=F59E0B)](https://github.com/12378712778/SubNova-Android/stargazers)
[![INTERNET Permission](https://img.shields.io/badge/INTERNET_Permission-ZERO-00C853?style=for-the-badge&logo=shield&logoColor=white)](#权限透明说明)
[![Code License](https://img.shields.io/badge/Code-MIT-10B981?style=for-the-badge)](LICENSE)
[![Models License](https://img.shields.io/badge/Models-CC--BY--NC--SA--4.0-EF4444?style=for-the-badge)](THIRD_PARTY_LICENSES.md)

<br />

<a href="https://github.com/12378712778/SubNova-Android/releases/download/v10.0.0/SubNova-v10.0-lite-compat.apk">
  <img src="https://img.shields.io/badge/Download_SubNova_v10.0_Lite_Compat_APK-2563EB?style=for-the-badge&logo=android&logoColor=white" height="44" alt="Download SubNova v10.0 Lite Compat APK" />
</a>
<a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.subnova.app%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2F12378712778%2FSubNova-Android%22%2C%22author%22%3A%2212378712778%22%2C%22name%22%3A%22SubNova%22%7D">
  <img src="https://img.shields.io/badge/Obtainium-%E4%B8%80%E9%94%AE%E5%AF%BC%E5%85%A5%E8%87%AA%E5%8A%A8%E8%BF%BD%E6%9B%B4-7C3AED?style=for-the-badge&logo=android&logoColor=white" height="44" alt="Obtainium 一键导入自动追更" />
</a>

<sub>官方已签名直装（~1.34 GiB，内置 SenseVoice-Small + Silero VAD + Sakura-1.5B，ARMv8.2+ 通用兼容防 SIGILL；SM8850/ARMv8.6+ 旗舰满血版见<a href="#构建与发布签名">构建说明</a>）</sub><br />
<sub>SHA-256 完整性校验：Release 附带 <code>SHA256SUMS.txt</code>，下载后可用 <code>sha256sum -c SHA256SUMS.txt</code> 核验。</sub>

</div>

<br />

> **🔗 VidSave 生态联动 — 一键离线压制双语硬字幕**
> SubNova 已注册系统 `ACTION_SEND` / `ACTION_VIEW`（`video/*`）视频接收入口。配合 **[VidSave](https://github.com/12378712778/VidSave)** 保存视频后，点击系统「分享」→ 选择 **SubNova**，即可直接进入离线双语硬字幕压制管线，全程零联网，压制完成后通过 1MB 缓冲流原子写入系统相册（`Movies/SubNova/`）。

SubNova 是一款面向 Android 10+（`arm64-v8a`）的安卓离线翻译与端侧 AI 字幕应用，**专为生肉番剧、日剧、VTuber 直播与本地外语视频打造**：通过系统内录实时完成日语翻译与同声传译悬浮字幕，并支持使用 AndroidX Media3 GPU 管线将 1.5GB+ 本地视频离线完成视频翻译并压制为带双语硬字幕的成片。应用**零 `INTERNET` 权限**，从语音检测、识别、翻译到视频渲染全部在设备本地完成，并由 [GitHub Actions 隐私守卫 CI](.github/workflows/ci.yml) 自动强制校验。

### 核心特性

- **OS 级零联网权限（CI 强制守卫）**：`AndroidManifest.xml` 未声明 `INTERNET`、`ACCESS_NETWORK_STATE` 及任何宽泛存储权限，所有音视频与文本数据绝不离开设备。
- **实时悬浮双语字幕**：基于 `MediaProjection` 系统内录 + `Silero VAD` 端点检测 + `SenseVoice-Small` 本地 ASR + `<0.05ms` 349 词条 `O(1)` 极速快路径 / `Sakura-1.5B` 端侧推理，通过全局悬浮窗实时叠层显示，并支持快捷设置磁贴一键启停。
- **1.5GB+ 大视频 GPU 硬字幕导出**：基于 AndroidX Media3 `1.5.1`（Transformer / Effect / Muxer）硬件加速压制，采用本地 `cacheDir` 落盘 + 1MB 原子流式写入 `MediaStore`、HEVC/H.264 自动选择、音频无损直通、OpenGL HDR 线性光防泛白着色器与 60s 卡死看门狗，Full 版可按需启用 `GalTransl-v4-4B-2601` 精翻。
- **ARM64 端侧推理极致优化**：集成 `llama.cpp` + ARM `KleidiAI` NEON/i8mm CPU 后端（纯 CPU，无 Vulkan 依赖），配合 T=0 并行 ASR 与 4B 预热、C++ 后台 `posix_fadvise` / `readahead()`、高内存设备 `SenseVoice` 常驻、`GGML_CPU_REPACK` 与 LTO 优化端侧吞吐。

---

## SubNova vs 云端 AI 字幕 App vs 桌面 PC 字幕压制

| 对比维度 | SubNova（纯端侧离线） | 云端 AI 字幕 App | 桌面 PC 字幕压制 |
| :--- | :--- | :--- | :--- |
| **网络与隐私** | OS 级零 `INTERNET` 权限，音视频与文本 100% 留存手机本地 | 需上传音频流或整段视频至云端服务器 | 本地离线，但需反复在手机与电脑之间拷贝大视频 |
| **成本与 API Key** | 开源免费，零 API Key、零订阅、无时长额度限制 | 按分钟/Token 计费或会员订阅，长视频成本高 | 免费工具学习成本高，商用软件多需付费 |
| **实时延迟** | 本地 VAD + `<0.05ms` `O(1)` 极速快路径 + 端侧推理，无网络抖动 | 受网络延迟、代理链路与云端排队波动影响 | 无法直接在手机播放器画面上实时悬浮叠字 |
| **1.5GB+ 硬字幕压制** | Media3 1.5.1 GPU 硬编 + HDR 线性光着色器 + 音频无损直通 | 受上传带宽与云端单文件体积/时长上限限制 | 算力强，但导出后仍需传回手机相册 |
| **飞行模式可用性** | 飞行模式、航班/高铁、弱网与无代理环境满血开跑 | 断网即完全不可用 | 仅限桌面环境，移动端不可随时使用 |
| **开源透明度** | 源码 MIT 全开源，零网络权限由 CI 自动守卫审计 | 闭源黑盒，云端数据留存策略不可审计 | 生态分散，跨端自动化串联繁琐 |

---

## Full 版 vs Lite 版对比

v10.0.0 提供 **Full 全量版** 与 **Lite 轻量版** 两种单代码库打包形态，方便按设备内存与分发渠道按需选择：

| 对比维度 | Full 版 (`SubNova-v10.0.apk`) | Lite 版 (`SubNova-v10.0-lite.apk` / `lite-compat`) |
| :--- | :--- | :--- |
| **预计 APK 体积** | ~3.8–3.9 GiB（接近 ZIP32 4 GiB 上限） | **~1.34 GiB** |
| **内置翻译模型** | `Sakura-1.5B`（实时） + `GalTransl-4B`（高质量离线压制） | 仅内置 `Sakura-1.5B`（同时负责实时与离线压制） |
| **推荐运行内存** | 推荐 **12GB+ RAM** 旗舰机型 | 适合 **6–8GB RAM** 及主流中端机型 |
| **分发便捷性** | 超出 GitHub Releases 单文件 2 GiB 上限，需自行构建 | **< 2 GiB**，可直接通过 GitHub Releases 单文件下载直装 |
| **构建命令** | `.\build_all_in_one.ps1` / `gradle assembleRelease` | `.\build_all_in_one.ps1 -Lite -Compat` / `-PsubnovaLite=true` |

---

## 双管线架构总览

```mermaid
flowchart LR
    subgraph RT["实时悬浮字幕管线 (Real-Time Floating Subtitle)"]
        direction LR
        MP["MediaProjection (系统内录)"] --> VAD["Silero VAD (端点检测)"]
        VAD --> SV1["SenseVoice-Small (本地 ASR)"]
        SV1 --> FP["<0.05ms O(1) Fast-Path (349 phrases)"]
        SV1 --> LL1["llama.cpp + KleidiAI + i8mm (Sakura-1.5B)"]
        FP --> OV["Overlay (全局双语悬浮窗)"]
        LL1 --> OV
    end

    subgraph OFF["离线视频硬字幕管线 (Offline Hardsub Export)"]
        direction LR
        VS["VidSave (ACTION_SEND) / Local Video (1.5GB+)"] --> PAR["SenseVoice + Sakura-1.5B / GalTransl-4B"]
        PAR --> M3["Media3 1.5.1 OpenGL HDR Linear-Light Shader + Lossless Audio Passthrough"]
        M3 --> MS["1MB Atomic MediaStore Gallery"]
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
- 若你使用的是非 ARMv8.6+ 旗舰机型，请直接下载 Releases 提供的 **`SubNova-v10.0-lite-compat.apk`**（基于 `armv8.2-a+dotprod+fp16`），或使用下方 Gradle 参数自行编译。

### 适配其他 ARM64 设备（无需修改源码）

`app/build.gradle.kts` 与 `CMakeLists.txt` 已支持通过 Gradle 属性直接覆盖架构与 KleidiAI 开关：

- **默认旗舰配置（SM8850 / ARMv8.6+）**：无需附加参数。
- **近几年 ARMv8.2+ 设备（支持 `dotprod` + `fp16`，对应 `-Compat`）**：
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
# Full 全量版构建（SM8850 / ARMv8.6+，产物输出至 dist\SubNova-v10.0.apk）
.\build_all_in_one.ps1

# Lite 轻量版构建（仅打包 Sakura-1.5B，~1.34 GiB，产物输出至 dist\SubNova-v10.0-lite.apk）
.\build_all_in_one.ps1 -Lite

# Lite ARMv8.2+ 通用兼容版构建（armv8.2-a+dotprod+fp16，产物输出至 dist\SubNova-v10.0-lite-compat.apk）
.\build_all_in_one.ps1 -Lite -Compat

# 老款 Android 10 ARMv8-a 极简兼容版（关闭 KleidiAI）
.\build_all_in_one.ps1 -Lite -ArmArch "armv8-a" -DisableKleidiAi

# 常用参数示例：使用国内镜像、指定 GitHub 代理前缀、复用本地缓存目录、并复制到桌面
.\build_all_in_one.ps1 -UseCnMirrors -GitHubMirrorPrefix "https://your-github-mirror" -CacheDir "D:\SubNovaCache" -CopyToDesktop
```

常用参数说明：
- `-Lite`：启用轻量版构建（传入 `-PsubnovaLite=true`），跳过 `Galtransl-v4-4B-2601-Q5_K_S.gguf` 打包，产物约 1.34 GiB。
- `-Compat`：启用 ARMv8.2+ 通用兼容编译（`-PsubnovaArmArch=armv8.2-a+dotprod+fp16`），避免非 ARMv8.6 旗舰设备触发 `SIGILL`。
- `-ArmArch <Arch>` / `-DisableKleidiAi`：自定义目标指令集或关闭 KleidiAI（如老款 ARMv8-a 设备）。
- `-UseCnMirrors`：启用 Hugging Face 国内镜像（`hf-mirror.com`）与 Gradle 阿里云镜像（`-PuseCnMirrors=true`）。
- `-GitHubMirrorPrefix <Url>`：可选 GitHub 下载代理前缀（未传时直连官方 `https://github.com/...`）。
- `-CacheDir <Path>`：指定本地资产/模型复用缓存目录，避免重复下载。
- `-CopyToDesktop`：构建成功后额外将产物 APK 复制到桌面。

### 3. 标准 Gradle 命令行构建（Linux / macOS / Windows）

在备齐 `app/src/main/cpp/llama.cpp` 与 `app/src/main/assets/models/` 后，预装 Gradle 8.9+ 即可直接运行（或先执行 `gradle wrapper --gradle-version 8.9` 生成 `./gradlew`）：

```bash
# 轻量验证：编译 Kotlin 并运行单元测试（无需 llama.cpp 与模型文件）
gradle :app:compileDebugKotlin :app:testDebugUnitTest --no-daemon

# 构建 Full Release APK（默认 SM8850 / ARMv8.6+）
gradle assembleRelease --no-daemon --max-workers=2

# 构建 Lite Release APK（排除 4B 模型，~1.34 GiB）
gradle assembleRelease -PsubnovaLite=true --no-daemon --max-workers=2

# 构建 Lite + ARMv8.2+ 兼容版 APK
gradle assembleRelease -PsubnovaLite=true -PsubnovaArmArch=armv8.2-a+dotprod+fp16 --no-daemon --max-workers=2

# 构建 Lite + 通用 ARMv8-a 兼容版 APK（适配所有 Android 10+ ARM64 设备）
gradle assembleRelease -PsubnovaLite=true -PsubnovaArmArch=armv8-a -PsubnovaKleidiAi=false --no-daemon --max-workers=2

# 国内网络环境优先走阿里云 Maven 镜像
gradle assembleRelease -PuseCnMirrors=true --no-daemon --max-workers=2
```

产物输出路径：`app/build/outputs/apk/release/`。

---

## 权限透明说明

以下为 `app/src/main/AndroidManifest.xml` 中声明的**全部权限**，无任何隐藏权限（由 [CI 隐私守卫](.github/workflows/ci.yml) 每次提交自动校验）：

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
- **零宽泛存储权限**：未声明 `READ_EXTERNAL_STORAGE`、`WRITE_EXTERNAL_STORAGE`、`MANAGE_EXTERNAL_STORAGE`、`READ_MEDIA_VIDEO` 或 `READ_MEDIA_AUDIO`；本地视频选择与成片保存均严格使用 Android **Scoped Storage / MediaStore / SAF**。
- **禁用云端备份**：已设置 `android:allowBackup="false"`，且解压后的模型存放于 `noBackupFilesDir/models`。

---

## 常见问题（FAQ）

<details>
<summary><strong>1. 为什么 Lite 版 APK 体积约 1.34 GiB？</strong></summary>

SubNova 是 100% 零网络权限的纯端侧应用，安装后无需联网下载任何额外模型，APK 内已直接打包全套离线 AI 权重（`SenseVoice-Small` int8 语音识别模型 ~239 MB + `Silero VAD` ~2 MB + `Sakura-1.5B` `Q4_K_M` 翻译模型 ~1.0 GiB + 原生推理库）。同时体积严格控制在 2 GiB 以内，支持 GitHub Releases 单文件直装。

</details>

<details>
<summary><strong>2. 为什么坚持零 <code>INTERNET</code> 权限？</strong></summary>

实时内录与本地视频转写涉及设备屏幕播放的音频和个人视频文件。从操作系统层完全移除 `INTERNET` 与 `ACCESS_NETWORK_STATE` 权限（并由 GitHub Actions CI 自动守卫），意味着即便代码层面出现任何意外，Android 系统内核也会在底层彻底阻断任何外联流量，提供可审计的隐私保障。

</details>

<details>
<summary><strong>3. 骁龙 / 天玑机型兼容性与 <code>SIGILL</code> 崩溃如何解决？</strong></summary>

- **绝大多数近几年骁龙 / 天玑机型（ARMv8.2+）**：请直接安装 Releases 提供的 **`SubNova-v10.0-lite-compat.apk`**（基于 `armv8.2-a+dotprod+fp16`），避免触发 `SIGILL`。
- **骁龙 8 Elite (SM8850) / ARMv8.6+ 旗舰机型**：可按上方构建说明自行编译默认满血版（开启 `i8mm+bf16+KleidiAI`）或 Full 4B 版。
- **更早期 Android 10 老款 ARM64 机型**：使用 `-PsubnovaArmArch=armv8-a -PsubnovaKleidiAi=false` 编译即可兼容。

</details>

<details>
<summary><strong>4. 如何配合 VidSave 实现一键离线压制双语字幕？</strong></summary>

1. 安装 [VidSave](https://github.com/12378712778/VidSave) 与 SubNova。
2. 在 VidSave 中保存好目标视频后，点击系统「分享」并选择 **SubNova**（或直接在文件管理器选择用 SubNova 打开 `video/*`）。
3. SubNova 会自动接收视频并进入离线硬字幕页，点击开始即可纯本地转写、翻译、GPU 压制并原子写入系统相册 `Movies/SubNova/`。

</details>

<details>
<summary><strong>5. MIT 与 <code>CC-BY-NC-SA-4.0</code> 的开源协议边界是什么？</strong></summary>

- **本仓库全部原创源代码**采用宽松的 **MIT License**（详见 [`LICENSE`](LICENSE)），仓库本身**不包含任何 AI 模型权重**。
- **任何内置或分发 `Sakura-1.5B-Qwen2.5-v1.0-GGUF` / `GalTransl-v4-4B-2601` 权重的预编译 APK** 受上游模型的 **`CC-BY-NC-SA-4.0`** 协议约束，**仅限非商业用途**，二次分发须遵守署名与相同方式共享条款（详见 [`THIRD_PARTY_LICENSES.md`](THIRD_PARTY_LICENSES.md)）。

</details>

<details>
<summary><strong>6. 为什么用 SenseVoice 而不是 Whisper？（Whisper alternative）</strong></summary>

SubNova 默认采用 `SenseVoice-Small` INT8 ONNX 作为端侧语音识别引擎：其非自回归架构在手机端 CPU 上推理延迟显著低于 Whisper，同时对中日韩语及生肉番剧、日剧口语场景更稳健，在实时悬浮字幕与长视频离线压制下均能兼顾速度与准确率。

</details>

---

## 开源协议、安全与社区

- **源代码协议**：[`LICENSE`](LICENSE)（MIT License）
- **第三方与模型协议**：[`THIRD_PARTY_LICENSES.md`](THIRD_PARTY_LICENSES.md)
- **安全政策与漏洞报告**：[`SECURITY.md`](SECURITY.md)
- **更新日志**：[`CHANGELOG.md`](CHANGELOG.md)
- **参与贡献**：[`CONTRIBUTING.md`](CONTRIBUTING.md)
- **社区行为准则**：[`CODE_OF_CONDUCT.md`](CODE_OF_CONDUCT.md)

---

## Star History

<a href="https://star-history.com/#12378712778/SubNova-Android&Date">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=12378712778/SubNova-Android&type=Date&theme=dark" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/svg?repos=12378712778/SubNova-Android&type=Date" />
   <img alt="Star History Chart" src="https://api.star-history.com/svg?repos=12378712778/SubNova-Android&type=Date" />
 </picture>
</a>
