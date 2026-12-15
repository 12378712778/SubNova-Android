package com.subnova.app.model

import android.net.Uri
import java.util.concurrent.atomic.AtomicLong

private val subtitleLineIdGen = AtomicLong(1L)

enum class TranslatorBackend(val label: String, val description: String) {
    BUILTIN_SAKURA_JNI(
        label = "内置纯本地 SakuraLLM（完全离线，推荐）",
        description = "直接调用内置 GGUF 模型与 ARM64 KleidiAI CPU 加速，KV-Cache 前缀复用 + 逐字流式输出"
    )
}

enum class LocalAsrProfile(val label: String, val folderHint: String) {
    SENSE_VOICE("SenseVoice-Small（内置极速，~239MB，实时首选）", "sense-voice"),
    WHISPER_TURBO("Whisper Large-v3-Turbo（高配导入，~1.03GB）", "whisper-turbo"),
    WHISPER_LARGE_V3("Whisper Large-v3（高配导入，离线压制）", "whisper-large-v3")
}

data class SubtitleLine(
    val id: Long = subtitleLineIdGen.getAndIncrement(),
    val startMs: Long,
    val endMs: Long,
    val original: String,
    val translated: String,
    val detectedLang: String = "",
    val latencyMs: Long = 0L
)

data class LocalVideoProgress(
    val isRunning: Boolean = false,
    val stageText: String = "",
    val progress: Float = 0f,
    val completedSegments: Int = 0,
    val totalSegments: Int = 0,
    val generatedLines: List<SubtitleLine> = emptyList(),
    val error: String? = null,
    val savedVideoUri: Uri? = null,
    val savedDisplayName: String? = null
)

data class AppSettings(
    val translatorBackend: TranslatorBackend = TranslatorBackend.BUILTIN_SAKURA_JNI,
    val localAsrProfile: LocalAsrProfile = LocalAsrProfile.SENSE_VOICE,
    val cpuThreads: Int = 6,
    val sourceLanguage: String = "ja",
    val customGlossary: String = "",
    val maxChunkSeconds: Float = 2.5f,
    val silenceHoldMs: Int = 220,
    val vadThreshold: Int = 220,
    val showBilingual: Boolean = true,
    val fontSizeSp: Float = 16f,
    val bgOpacity: Float = 0.72f,
    val preferHighQualityLive: Boolean = false,
    val vadMode: Int = 1
)

enum class ServiceStatus(val label: String) {
    IDLE("未启动"),
    EXTRACTING("首次释放内置模型…"),
    LOADING_MODEL("加载本地模型中…"),
    LISTENING("实时监听中"),
    TRANSLATING("流式翻译中…"),
    PAUSED("已暂停"),
    ERROR("异常")
}
