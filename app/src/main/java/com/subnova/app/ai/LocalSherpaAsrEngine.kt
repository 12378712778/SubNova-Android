package com.subnova.app.ai

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.subnova.app.data.BundledModelExtractor
import com.subnova.app.model.AppSettings
import com.subnova.app.model.LocalAsrProfile
import java.io.File

data class ModelAvailability(
    val ready: Boolean,
    val directoryPath: String,
    val summary: String
)

data class BenchmarkResult(
    val inferenceMs: Long,
    val rtf: Float
)

/**
 * Pure multi-core CPU Sherpa-ONNX ASR using internal private storage (zero FUSE permission bugs).
 * v8.6: Extracts SenseVoice once to noBackupFilesDir/models/sense-voice and loads directly from disk
 * (numThreads = 3, avoiding 239MB AssetManager heap copy on every cold start), with AssetManager fallback.
 */
class LocalSherpaAsrEngine(private val context: Context) {

    private var recognizer: OfflineRecognizer? = null
    private var loadedProfile: LocalAsrProfile? = null
    private var loadedLanguage: String? = null
    private var loadedThreads: Int = -1
    private var floatScratch = FloatArray(16000 * 7)

    fun profileDir(profile: LocalAsrProfile): File {
        return BundledModelExtractor.subDir(context, profile.folderHint)
    }

    fun hasHighQualityWhisper(): Boolean {
        return checkModelAvailability(LocalAsrProfile.WHISPER_TURBO).ready ||
            checkModelAvailability(LocalAsrProfile.WHISPER_LARGE_V3).ready
    }

    fun resolveProfile(settings: AppSettings, preferHighQualityAsr: Boolean): LocalAsrProfile {
        if (preferHighQualityAsr) {
            if (checkModelAvailability(LocalAsrProfile.WHISPER_TURBO).ready) {
                return LocalAsrProfile.WHISPER_TURBO
            }
            if (checkModelAvailability(LocalAsrProfile.WHISPER_LARGE_V3).ready) {
                return LocalAsrProfile.WHISPER_LARGE_V3
            }
        }
        return settings.localAsrProfile
    }

    private fun findBundledSenseVoiceAssets(): Pair<String, String>? {
        val names = runCatching { context.assets.list("models/sense-voice") }.getOrNull().orEmpty()
        val model = names.firstOrNull { it.lowercase().contains("model") && it.lowercase().endsWith(".onnx") }
            ?: names.firstOrNull { it.lowercase().endsWith(".onnx") }
        val tokens = names.firstOrNull { it.lowercase().contains("tokens") && it.lowercase().endsWith(".txt") }
        if (model != null && tokens != null) {
            return "models/sense-voice/$model" to "models/sense-voice/$tokens"
        }
        return null
    }

    fun checkModelAvailability(profile: LocalAsrProfile): ModelAvailability {
        val dir = profileDir(profile)
        val files = dir.listFiles().orEmpty()
        return when (profile) {
            LocalAsrProfile.WHISPER_TURBO, LocalAsrProfile.WHISPER_LARGE_V3 -> {
                val encoder = findFile(files, "encoder", ".onnx")
                val decoder = findFile(files, "decoder", ".onnx")
                val tokens = findFile(files, "tokens", ".txt")
                val ok = encoder != null && decoder != null && tokens != null
                ModelAvailability(
                    ready = ok,
                    directoryPath = dir.absolutePath,
                    summary = if (ok) "已就绪：${encoder!!.name}" else "未导入（可点下方按钮导入）"
                )
            }
            LocalAsrProfile.SENSE_VOICE -> {
                val model = findFile(files, "model", ".onnx")
                    ?: files.firstOrNull { it.isFile && it.name.lowercase().endsWith(".onnx") }
                val tokens = findFile(files, "tokens", ".txt")
                if (model != null && tokens != null) {
                    return ModelAvailability(
                        ready = true,
                        directoryPath = dir.absolutePath,
                        summary = "已就绪：${model.name}"
                    )
                }
                val assetPair = findBundledSenseVoiceAssets()
                if (assetPair != null) {
                    return ModelAvailability(ready = true, directoryPath = "assets://models/sense-voice", summary = "已就绪")
                }
                ModelAvailability(
                    ready = false,
                    directoryPath = dir.absolutePath,
                    summary = "内置模型未释放或缺失"
                )
            }
        }
    }

    @Synchronized
    fun ensureLoaded(settings: AppSettings, preferHighQualityAsr: Boolean = false) {
        val targetProfile = resolveProfile(settings, preferHighQualityAsr)
        val threads = if (targetProfile == LocalAsrProfile.SENSE_VOICE) 3 else settings.cpuThreads.coerceIn(2, 6)
        if (recognizer != null &&
            loadedProfile == targetProfile &&
            loadedLanguage == settings.sourceLanguage &&
            loadedThreads == threads
        ) {
            return
        }

        release()
        val dir = profileDir(targetProfile)
        val files = dir.listFiles().orEmpty()

        val modelConfig = when (targetProfile) {
            LocalAsrProfile.WHISPER_TURBO, LocalAsrProfile.WHISPER_LARGE_V3 -> {
                val encoder = findFile(files, "encoder", ".onnx")
                    ?: throw IllegalStateException("缺少 Whisper encoder.onnx，请先导入模型")
                val decoder = findFile(files, "decoder", ".onnx")
                    ?: throw IllegalStateException("缺少 Whisper decoder.onnx，请先导入模型")
                val tokens = findFile(files, "tokens", ".txt")
                    ?: throw IllegalStateException("缺少 Whisper tokens.txt，请先导入模型")
                OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(
                        encoder = encoder.absolutePath,
                        decoder = decoder.absolutePath,
                        language = if (settings.sourceLanguage == "auto") "" else settings.sourceLanguage.ifBlank { "ja" },
                        task = "transcribe",
                        tailPaddings = -1
                    ),
                    tokens = tokens.absolutePath,
                    numThreads = threads,
                    provider = "cpu",
                    debug = false
                )
            }
            LocalAsrProfile.SENSE_VOICE -> {
                runCatching { BundledModelExtractor.ensureFolderExtracted(context, "sense-voice") }
                val diskFiles = dir.listFiles().orEmpty()
                val model = findFile(diskFiles, "model", ".onnx")
                    ?: diskFiles.firstOrNull { it.isFile && it.length() > 0L && it.name.lowercase().endsWith(".onnx") }
                val tokens = findFile(diskFiles, "tokens", ".txt")
                val diskLoaded = if (model != null && tokens != null) {
                    val diskModelConfig = OfflineModelConfig(
                        senseVoice = OfflineSenseVoiceModelConfig(
                            model = model.absolutePath,
                            language = settings.sourceLanguage.ifBlank { "ja" },
                            useInverseTextNormalization = true
                        ),
                        tokens = tokens.absolutePath,
                        numThreads = threads,
                        provider = "cpu",
                        debug = false
                    )
                    val diskConfig = OfflineRecognizerConfig(
                        featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                        modelConfig = diskModelConfig,
                        decodingMethod = "greedy_search"
                    )
                    runCatching {
                        recognizer = OfflineRecognizer(assetManager = null, config = diskConfig)
                        loadedProfile = targetProfile
                        loadedLanguage = settings.sourceLanguage
                        loadedThreads = threads
                        true
                    }.getOrElse { err ->
                        if (isOutOfMemoryError(err)) {
                            throw IllegalStateException("内存不足，无法加载语音识别模型，请清理后台后重试", err)
                        }
                        if (isLikelyCorruptedSenseVoiceDiskFiles(err, model, tokens)) {
                            runCatching { model.delete() }
                            runCatching { tokens.delete() }
                            runCatching { File(model.parentFile, "${model.name}.meta").delete() }
                            runCatching { File(tokens.parentFile, "${tokens.name}.meta").delete() }
                        }
                        false
                    }
                } else {
                    false
                }
                if (diskLoaded) {
                    return
                } else {
                    val assetPair = findBundledSenseVoiceAssets()
                        ?: throw IllegalStateException("缺少 SenseVoice model.int8.onnx 或 tokens.txt")
                    val assetModelConfig = OfflineModelConfig(
                        senseVoice = OfflineSenseVoiceModelConfig(
                            model = assetPair.first,
                            language = settings.sourceLanguage.ifBlank { "ja" },
                            useInverseTextNormalization = true
                        ),
                        tokens = assetPair.second,
                        numThreads = threads,
                        provider = "cpu",
                        debug = false
                    )
                    val assetConfig = OfflineRecognizerConfig(
                        featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                        modelConfig = assetModelConfig,
                        decodingMethod = "greedy_search"
                    )
                    try {
                        recognizer = OfflineRecognizer(assetManager = context.assets, config = assetConfig)
                    } catch (t: Throwable) {
                        if (isOutOfMemoryError(t)) {
                            throw IllegalStateException("内存不足，无法加载语音识别模型，请清理后台后重试", t)
                        }
                        throw t
                    }
                    loadedProfile = targetProfile
                    loadedLanguage = settings.sourceLanguage
                    loadedThreads = threads
                    return
                }
            }
        }

        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = modelConfig,
            decodingMethod = "greedy_search"
        )

        recognizer = OfflineRecognizer(assetManager = null, config = config)
        loadedProfile = targetProfile
        loadedLanguage = settings.sourceLanguage
        loadedThreads = threads
    }

    private fun decodeFloatSlice(
        rec: OfflineRecognizer,
        samples: FloatArray,
        settings: AppSettings
    ): String {
        val stream = rec.createStream()
        return try {
            stream.acceptWaveform(samples, 16000)
            rec.decode(stream)
            val res = rec.getResult(stream)
            if (shouldUseJapanesePostProcessor(settings.sourceLanguage, res.lang, res.text)) {
                JapaneseSenseVoicePostProcessor.clean(
                    rawText = res.text,
                    eventTag = res.event,
                    durationSec = samples.size / 16000f
                ).orEmpty()
            } else {
                res.text.replace(SPECIAL_TAG_REGEX, "").trim()
            }
        } finally {
            stream.release()
        }
    }

    private fun chunkJoinSeparator(sourceLanguage: String): String {
        return if (sourceLanguage.equals("ja", ignoreCase = true) || sourceLanguage.equals("zh", ignoreCase = true)) {
            ""
        } else {
            " "
        }
    }

    @Synchronized
    fun transcribeFloat(samples: FloatArray, settings: AppSettings, preferHighQualityAsr: Boolean = false): String {
        ensureLoaded(settings, preferHighQualityAsr)
        val rec = recognizer ?: return ""
        if (samples.isEmpty()) return ""
        if (samples.size <= MAX_CHUNK_SAMPLES) {
            return decodeFloatSlice(rec, samples, settings)
        }
        val parts = mutableListOf<String>()
        var offset = 0
        while (offset < samples.size) {
            val end = minOf(offset + MAX_CHUNK_SAMPLES, samples.size)
            val slice = samples.copyOfRange(offset, end)
            val text = decodeFloatSlice(rec, slice, settings)
            if (text.isNotBlank()) parts.add(text)
            offset = end
        }
        return parts.joinToString(chunkJoinSeparator(settings.sourceLanguage))
    }

    @Synchronized
    fun transcribePcm16(pcm16: ShortArray, settings: AppSettings, preferHighQualityAsr: Boolean = false): String {
        ensureLoaded(settings, preferHighQualityAsr)
        val rec = recognizer ?: return ""
        val total = pcm16.size
        if (total == 0) return ""
        if (total <= MAX_CHUNK_SAMPLES) {
            if (floatScratch.size < total) {
                floatScratch = FloatArray(total)
            }
            for (i in 0 until total) {
                floatScratch[i] = pcm16[i] / 32768f
            }
            val samples = if (floatScratch.size == total) floatScratch else floatScratch.copyOf(total)
            return decodeFloatSlice(rec, samples, settings)
        }
        val parts = mutableListOf<String>()
        var offset = 0
        while (offset < total) {
            val end = minOf(offset + MAX_CHUNK_SAMPLES, total)
            val chunkLen = end - offset
            if (floatScratch.size < chunkLen) {
                floatScratch = FloatArray(chunkLen)
            }
            for (i in 0 until chunkLen) {
                floatScratch[i] = pcm16[offset + i] / 32768f
            }
            val samples = if (floatScratch.size == chunkLen) floatScratch else floatScratch.copyOf(chunkLen)
            val text = decodeFloatSlice(rec, samples, settings)
            if (text.isNotBlank()) parts.add(text)
            offset = end
        }
        return parts.joinToString(chunkJoinSeparator(settings.sourceLanguage))
    }

    @Synchronized
    fun runBenchmark(settings: AppSettings): BenchmarkResult {
        ensureLoaded(settings, preferHighQualityAsr = false)
        val testPcm = ShortArray(16000 * 2)
        val t0 = System.nanoTime()
        transcribePcm16(testPcm, settings, preferHighQualityAsr = false)
        val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        return BenchmarkResult(
            inferenceMs = elapsedMs,
            rtf = elapsedMs / 2000f
        )
    }

    @Synchronized
    fun release() {
        try {
            recognizer?.release()
        } catch (_: Exception) {
        }
        recognizer = null
        loadedProfile = null
        loadedLanguage = null
        loadedThreads = -1
        floatScratch = FloatArray(0)
    }

    private fun shouldUseJapanesePostProcessor(
        sourceLanguage: String,
        detectedLang: String,
        rawText: String
    ): Boolean {
        if (sourceLanguage.equals("ja", ignoreCase = true)) return true
        if (!sourceLanguage.equals("auto", ignoreCase = true)) return false
        val lang = detectedLang.trim()
        if (lang.isNotEmpty()) {
            return lang.contains("ja", ignoreCase = true) || lang.contains("jp", ignoreCase = true)
        }
        return JAPANESE_KANA_REGEX.containsMatchIn(rawText)
    }

    private fun isOutOfMemoryError(error: Throwable?): Boolean {
        var cur = error
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is OutOfMemoryError) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    private fun isLikelyCorruptedSenseVoiceDiskFiles(
        error: Throwable,
        model: File,
        tokens: File
    ): Boolean {
        // Never purge the 239MB disk cache on transient memory allocation failures
        var cur: Throwable? = error
        val messages = StringBuilder()
        while (cur != null) {
            if (cur is OutOfMemoryError) return false
            cur.message?.let { messages.append(' ').append(it.lowercase()) }
            cur = cur.cause
        }
        val combinedMsg = messages.toString()
        if (combinedMsg.contains("out of memory") || combinedMsg.contains("bad_alloc") || combinedMsg.contains("oom")) {
            return false
        }

        // Missing or zero-byte extracted files
        if (!model.exists() || model.length() <= 0L || !tokens.exists() || tokens.length() <= 0L) {
            return true
        }

        // Exact byte-size mismatch against bundled assets (truncated copy)
        val assetPair = findBundledSenseVoiceAssets()
        if (assetPair != null) {
            val expectedModelLen = runCatching { context.assets.openFd(assetPair.first).use { it.length } }.getOrNull()
            if (expectedModelLen != null && expectedModelLen > 0L && model.length() != expectedModelLen) {
                return true
            }
            val expectedTokensLen = runCatching { context.assets.openFd(assetPair.second).use { it.length } }.getOrNull()
            if (expectedTokensLen != null && expectedTokensLen > 0L && tokens.length() != expectedTokensLen) {
                return true
            }
        }

        // Explicit protobuf / ONNX parse or corruption errors
        return CORRUPTION_INDICATORS.any { combinedMsg.contains(it) }
    }

    private fun findFile(files: Array<out File>, keyword: String, suffix: String): File? {
        return files.firstOrNull {
            it.isFile &&
                it.length() > 0L &&
                it.name.lowercase().contains(keyword) &&
                it.name.lowercase().endsWith(suffix)
        }
    }

    companion object {
        private const val MAX_CHUNK_SAMPLES = 16000 * 30
        private val SPECIAL_TAG_REGEX = Regex("""<\|[^|]+\|>""")
        private val JAPANESE_KANA_REGEX = Regex("""[\p{IsHiragana}\p{IsKatakana}]""")
        private val CORRUPTION_INDICATORS = listOf(
            "invalid_protobuf",
            "protobuf",
            "invalid model",
            "corrupt",
            "truncated",
            "unexpected eof",
            "failed to parse",
            "invalid wire type",
            "no such file"
        )
    }
}
