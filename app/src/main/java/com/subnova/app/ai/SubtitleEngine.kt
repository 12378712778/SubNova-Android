package com.subnova.app.ai

import android.content.Context
import com.subnova.app.model.AppSettings
import com.subnova.app.model.SubtitleLine
import com.subnova.app.model.TranslatorBackend

data class SubtitleResult(
    val original: String,
    val translated: String,
    val detectedLang: String = "",
    val latencyMs: Long = 0L,
    val highQualityForContext: Boolean = true
)

/**
 * Process-wide singleton holder so MainActivity (local export) and SubtitleForegroundService (live)
 * NEVER keep two GGUF models resident in RAM simultaneously on OriginOS 6.
 */
object SubtitleEngineHolder {
    @Volatile
    private var instance: SubtitleEngine? = null

    fun get(context: Context): SubtitleEngine {
        return instance ?: synchronized(this) {
            instance ?: SubtitleEngine(context.applicationContext).also { instance = it }
        }
    }

    fun releaseIfCreated() {
        synchronized(this) {
            instance?.release()
        }
    }
}

class SubtitleEngine(context: Context) {

    companion object {
        private val AMBIGUOUS_PRONOUN_REGEX = Regex(
            "(私|わたし|ワタシ|俺|おれ|オレ|僕|ぼく|ボク|君|きみ|キミ|あなた|貴方|あんた|お前|おまえ|彼|彼女|こいつ|そいつ|あいつ)"
        )
    }

    val localAsr = LocalSherpaAsrEngine(context)
    val nativeLlama = NativeLlamaTranslator(context)
    private val translationCache = NormalizedTranslationCache(1024)

    fun hasHighQualityTranslator(): Boolean = nativeLlama.hasHighQualityModel()
    fun hasHighQualityWhisper(): Boolean = localAsr.hasHighQualityWhisper()

    fun clearSessionCache() {
        translationCache.clear()
    }

    fun preemptDraftTranslation(): Boolean {
        return nativeLlama.preemptDraftOnly()
    }

    fun requestPreemptDraftOrStuck() {
        nativeLlama.requestCancelIfDraftOrStuck()
    }

    fun forceCancelTranslation() {
        nativeLlama.forceCancel()
    }

    fun prefillPartialPrefix(
        partialTranscript: String,
        settings: AppSettings,
        recentContext: List<SubtitleLine>
    ) {
        if (settings.translatorBackend != TranslatorBackend.BUILTIN_SAKURA_JNI) return
        if (settings.preferHighQualityLive) return
        nativeLlama.prefillPartialPrefix(partialTranscript, settings, recentContext)
    }

    fun prewarm(
        settings: AppSettings,
        preferHighQuality7B: Boolean = settings.preferHighQualityLive,
        preferHighQualityAsr: Boolean = false
    ) {
        val useHqLlm = preferHighQuality7B
        val needLlama = settings.translatorBackend == TranslatorBackend.BUILTIN_SAKURA_JNI &&
            NativeLlamaTranslator.isNativeLibraryLoaded &&
            nativeLlama.findBundledGguf(useHqLlm) != null
        if (!needLlama) {
            localAsr.ensureLoaded(settings, preferHighQualityAsr)
            return
        }
        val tAsr = Thread { localAsr.ensureLoaded(settings, preferHighQualityAsr) }
        val tLlm = Thread { nativeLlama.ensureLoaded(settings.cpuThreads, useHqLlm) }
        var asrErr: Throwable? = null
        var llmErr: Throwable? = null
        tAsr.setUncaughtExceptionHandler { _, e -> asrErr = e }
        tLlm.setUncaughtExceptionHandler { _, e -> llmErr = e }
        tAsr.start()
        tLlm.start()
        tAsr.join()
        tLlm.join()
        asrErr?.let { throw it }
        llmErr?.let { throw it }
    }

    fun transcribeFloatOnly(
        samples: FloatArray,
        settings: AppSettings,
        preferHighQualityAsr: Boolean = false
    ): String? {
        val transcript = localAsr.transcribeFloat(samples, settings, preferHighQualityAsr)
        return transcript.takeIf { it.isNotBlank() }
    }

    fun transcribeLocalOnly(
        pcm16: ShortArray,
        settings: AppSettings,
        preferHighQualityAsr: Boolean = false
    ): String? {
        val transcript = localAsr.transcribePcm16(pcm16, settings, preferHighQualityAsr)
        return transcript.takeIf { it.isNotBlank() }
    }

    fun translateTextOnly(
        transcript: String,
        settings: AppSettings,
        recentContext: List<SubtitleLine>
    ): String {
        return translateTextStreamWithQuality(
            transcript = transcript,
            settings = settings,
            recentContext = recentContext,
            onPartial = null,
            preferHighQuality7B = settings.preferHighQualityLive
        ).first
    }

    /** O(1) sub-millisecond resolution via InstantJapaneseFastPath + NormalizedTranslationCache. */
    fun lookupInstantOrCache(
        transcript: String,
        settings: AppSettings,
        recentContext: List<SubtitleLine>,
        preferHighQuality7B: Boolean = settings.preferHighQualityLive
    ): String? {
        val useHqLlm = preferHighQuality7B
        val hasGl = nativeLlama.hasGlossaryMatch(transcript, settings.customGlossary)
        if ((settings.sourceLanguage == "ja" || settings.sourceLanguage == "auto") && !hasGl) {
            InstantJapaneseFastPath.lookup(transcript)?.let { return it }
        }
        return translationCache.get(
            transcript = transcript,
            lang = settings.sourceLanguage,
            backendKey = settings.translatorBackend.name,
            isHq = useHqLlm,
            hasGlossaryMatch = hasGl,
            rawGlossary = settings.customGlossary,
            hasContext = recentContext.isNotEmpty()
        )
    }

    fun cacheIfEligible(
        transcript: String,
        translated: String,
        settings: AppSettings,
        recentContext: List<SubtitleLine>,
        preferHighQuality7B: Boolean = settings.preferHighQualityLive
    ) {
        if (translated.isBlank()) return
        val useHqLlm = preferHighQuality7B
        val hasGl = nativeLlama.hasGlossaryMatch(transcript, settings.customGlossary)
        translationCache.put(
            transcript = transcript,
            translated = translated,
            lang = settings.sourceLanguage,
            backendKey = settings.translatorBackend.name,
            isHq = useHqLlm,
            hasGlossaryMatch = hasGl,
            rawGlossary = settings.customGlossary,
            hasContext = recentContext.isNotEmpty()
        )
    }

    fun translateTextStreamWithQuality(
        transcript: String,
        settings: AppSettings,
        recentContext: List<SubtitleLine>,
        onPartial: ((String) -> Unit)? = null,
        preferHighQuality7B: Boolean = settings.preferHighQualityLive,
        isDraft: Boolean = false,
        isOffline: Boolean = false
    ): Pair<String, Boolean> {
        val out = translateTextStreamOutcome(
            transcript = transcript,
            settings = settings,
            recentContext = recentContext,
            onPartial = onPartial,
            preferHighQuality7B = preferHighQuality7B,
            isDraft = isDraft,
            isOffline = isOffline
        )
        return out.text to out.highQuality
    }

    fun translateTextStreamOutcome(
        transcript: String,
        settings: AppSettings,
        recentContext: List<SubtitleLine>,
        onPartial: ((String) -> Unit)? = null,
        preferHighQuality7B: Boolean = settings.preferHighQualityLive,
        isDraft: Boolean = false,
        isOffline: Boolean = false
    ): TranslationOutcome {
        val useHqLlm = preferHighQuality7B
        val cachedOrInstant = lookupInstantOrCache(transcript, settings, recentContext, useHqLlm)
        if (!cachedOrInstant.isNullOrBlank()) {
            onPartial?.invoke(cachedOrInstant)
            return TranslationOutcome(text = cachedOrInstant, highQuality = true, cancelled = false, fromCache = true)
        }
        val outcome = when (settings.translatorBackend) {
            TranslatorBackend.BUILTIN_SAKURA_JNI -> {
                nativeLlama.translateJapaneseOutcome(
                    sourceText = transcript,
                    settings = settings,
                    recentContext = recentContext,
                    onPartial = onPartial,
                    preferHighQuality = useHqLlm,
                    isDraft = isDraft,
                    isOffline = isOffline
                )
            }
        }
        if (!outcome.cancelled && outcome.highQuality && !isDraft && outcome.text.isNotBlank()) {
            cacheIfEligible(transcript, outcome.text, settings, recentContext, useHqLlm)
        }
        return outcome
    }

    /** Unified offline batch translator supporting BOTH GalTransl-4B (up to 10 lines) & Sakura-1.5B (up to 6 lines). */
    fun translateBatchOffline(
        transcripts: List<String>,
        settings: AppSettings,
        recentContext: List<SubtitleLine>,
        preferHighQuality: Boolean,
        offlinePipelinedThreads: Int = 4
    ): List<String?>? {
        if (settings.translatorBackend != TranslatorBackend.BUILTIN_SAKURA_JNI) return null
        return nativeLlama.translateJapaneseBatch(
            sourceLines = transcripts,
            settings = settings.copy(cpuThreads = offlinePipelinedThreads.coerceAtMost(settings.cpuThreads)),
            recentContext = recentContext,
            preferHighQuality = preferHighQuality
        )
    }

    fun translateParallelBatchesOffline(
        batches: List<List<String>>,
        settings: AppSettings,
        preferHighQuality: Boolean
    ): List<List<String?>?> {
        if (settings.translatorBackend != TranslatorBackend.BUILTIN_SAKURA_JNI || batches.isEmpty()) {
            return List(batches.size) { null }
        }
        return nativeLlama.translateParallelBatches(
            batches = batches,
            settings = settings,
            preferHighQuality = preferHighQuality
        )
    }

    fun translateBatchHighQuality(
        transcripts: List<String>,
        settings: AppSettings,
        recentContext: List<SubtitleLine>
    ): List<String?>? = translateBatchOffline(transcripts, settings, recentContext, preferHighQuality = true)

    fun processPcm16(
        pcm16: ShortArray,
        settings: AppSettings,
        recentContext: List<SubtitleLine>,
        preferHighQuality7B: Boolean = settings.preferHighQualityLive
    ): SubtitleResult? {
        val t0 = System.currentTimeMillis()
        val transcript = transcribeLocalOnly(pcm16, settings, preferHighQualityAsr = preferHighQuality7B) ?: return null
        val (translated, highQuality) = translateTextStreamWithQuality(
            transcript = transcript,
            settings = settings,
            recentContext = recentContext,
            onPartial = null,
            preferHighQuality7B = preferHighQuality7B,
            isDraft = false
        )
        return SubtitleResult(
            original = transcript,
            translated = translated,
            detectedLang = settings.sourceLanguage,
            latencyMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
            highQualityForContext = highQuality
        )
    }

    fun release() {
        localAsr.release()
        nativeLlama.release()
        translationCache.clear()
    }
}
