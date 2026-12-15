package com.subnova.app.ai

import android.content.Context
import com.subnova.app.data.BundledModelExtractor
import com.subnova.app.model.AppSettings
import com.subnova.app.model.SubtitleLine
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.ceil

/**
 * v9.8 In-process JNI bridge to llama.cpp with SM8850 KleidiAI/i8mm acceleration:
 * - Live mode: perf-cluster pinned, n_seq_max = 1 (Sakura-1.5B nCtx = 1024 / GalTransl-4B nCtx = 2048).
 * - Offline mode: perf-mask unlocked (Prime + Perf cores, 4..6 threads), n_seq_max = 4 continuous batching, nCtx = 4096.
 * - Physical <think> logit bias (-INF), mild GalTransl-4B penalties (freq=0.05, repeat=1.05), C++ n-gram loop early stop.
 * - Lock-free monotonic generation-ID cancellation (`genSeq` / `cancel_gen`).
 */
data class TranslationOutcome(
    val text: String,
    val highQuality: Boolean,
    val cancelled: Boolean = false,
    val fromCache: Boolean = false
)

class NativeLlamaTranslator(private val context: Context) {

    fun interface TokenCallback {
        /** Return true to continue decoding, false to abort immediately. */
        fun onToken(piece: String): Boolean
    }

    private data class ActiveGen(
        val reqGen: Long,
        val isDraft: Boolean,
        val startMs: Long,
        val cancelled: AtomicBoolean = AtomicBoolean(false)
    )

    private val ptrLock = Any()
    private val nativeUseLock = ReentrantLock()
    private val genSeq = AtomicLong(0L)
    @Volatile
    private var nativePtr: Long = 0L
    private var loadedModelPath: String? = null
    private var loadedThreads: Int = -1
    @Volatile
    private var loadedIsGalTransl: Boolean = false
    @Volatile
    private var loadedCtxSize: Int = 1024
    private var loadedSysPrompt: String? = null
    @Volatile
    private var loadedIsOffline: Boolean = false

    @Volatile
    private var activeGen: ActiveGen? = null
    @Volatile
    private var activePrefillGen: Long = 0L
    private val lastForceCancelGen = AtomicLong(0L)

    companion object {
        const val OFFLINE_BATCH_MIN_LINES = 5
        const val OFFLINE_BATCH_MAX_LINES = 6
        const val OFFLINE_BATCH_MAX_LLM_CHARS = 160

        private const val SAKURA_SYSTEM_PREFIX =
            "<|im_start|>system\n" +
            "你是一个轻小说翻译模型，可以流畅通顺地以日本轻小说的风格将日文翻译成简体中文，并联系上下文正确使用人称代词，不擅自添加原文中没有的代词。<|im_end|>\n"

        private const val GALTRANSL_SYSTEM_PREFIX =
            "<|im_start|>system\n" +
            "你是一个视觉小说翻译模型，可以通顺地使用给定的术语表以指定的风格将日文翻译成简体中文，并联系上下文正确使用人称代词，注意不要混淆使役态和被动态的主语和宾语，不要擅自添加原文中没有的特殊符号，也不要擅自增加或减少换行。<|im_end|>\n"

        private val THINK_BLOCK_REGEX = Regex("""<think>[\s\S]*?</think>""")
        private val NUMBERED_LINE_REGEX = Regex("""^\s*[\[\【\［](\d+)[\]\】\］]\s*(.*)$""")
        private val INLINE_NUMBERED_ANCHOR_REGEX = Regex("""(?<=.)\s*(?=[\[\【\［](\d+)[\]\】\］])""")
        private val LOOP_2_6_REGEX = Regex("""(.{2,6})\1{3,}""")
        private val LOOP_SINGLE_CHAR_REGEX = Regex("""([^\p{Punct}\p{S}\s])\1{6,}""")
        private val SYMBOL_ONLY_REGEX = Regex("""^[\p{Punct}\p{S}\s]+$""")
        private val KANA_REGEX = Regex("""[\p{IsHiragana}\p{IsKatakana}]""")
        private val CJK_OR_KANA_REGEX = Regex("""[\p{IsHiragana}\p{IsKatakana}\p{IsHan}]""")

        val isNativeLibraryLoaded: Boolean by lazy {
            runCatching {
                System.loadLibrary("subnova_llama")
                true
            }.getOrDefault(false)
        }

        @JvmStatic
        private external fun nativePrefetchModel(path: String)

        fun prefetchModelFile(path: String) {
            if (path.isBlank() || !isNativeLibraryLoaded) return
            runCatching { nativePrefetchModel(path) }
        }
    }

    private external fun nativeInit(
        modelPathUtf8: ByteArray,
        nThreads: Int,
        nCtx: Int,
        sysPromptUtf8: ByteArray,
        isOffline: Boolean
    ): Long

    private external fun nativeCancelInit()

    private external fun nativeReconfigureContext(
        ptr: Long,
        nThreads: Int,
        ctxSize: Int,
        sysPrompt: String,
        isOffline: Boolean
    ): Boolean

    private external fun nativeTranslateStream(
        ptr: Long,
        turnPromptUtf8: ByteArray,
        maxTokens: Int,
        temp: Float,
        topP: Float,
        freqPenalty: Float,
        repeatPenalty: Float,
        reqGen: Long,
        callback: TokenCallback?
    ): String

    private external fun nativeTranslateParallelBatches(
        ptr: Long,
        batchPromptsUtf8: Array<ByteArray>,
        maxTokens: Int,
        temp: Float,
        topP: Float,
        freqPenalty: Float,
        repeatPenalty: Float,
        reqGen: Long
    ): Array<String>

    private external fun nativePrefillOnly(ptr: Long, prefixPromptUtf8: ByteArray, reqGen: Long)
    private external fun nativeStop(ptr: Long, cancelUpToGen: Long)
    private external fun nativeRelease(ptr: Long)

    fun hasHighQualityModel(): Boolean = BundledModelExtractor.hasBundledOrExtractedHqTranslator(context)

    fun findBundledGguf(preferHighQuality: Boolean = false): File? {
        if (preferHighQuality) {
            val hqDir = BundledModelExtractor.existingSubDir(context, "translator-hq")
            hqDir?.listFiles().orEmpty().firstOrNull {
                it.isFile && it.name.lowercase().endsWith(".gguf") && it.length() > 1024 * 1024
            }?.let { return it }
        }
        val dir = BundledModelExtractor.existingSubDir(context, "translator")
        return dir?.listFiles().orEmpty().firstOrNull {
            it.isFile && it.name.lowercase().endsWith(".gguf") && it.length() > 1024 * 1024
        }
    }

    /**
     * Speculatively prefills KV cache for an in-progress Japanese partial transcript (open-ended prompt)
     * without generating any tokens or blocking active translations.
     */
    fun prefillPartialPrefix(
        partialSource: String,
        settings: AppSettings,
        recentContext: List<SubtitleLine>
    ) {
        if (partialSource.length < 6 || loadedIsGalTransl || loadedIsOffline || activeGen != null) return
        if (!nativeUseLock.tryLock()) return
        val pGen = genSeq.incrementAndGet()
        activePrefillGen = pGen
        try {
            val ptr = nativePtr
            if (ptr == 0L || loadedIsGalTransl || loadedIsOffline || activeGen != null) return
            val safeSource = sanitizeChatMlControlTokens(partialSource)
            val matchedGlossary = matchGlossaryEntries(safeSource, settings.customGlossary)
            val activeNCtx = loadedCtxSize.takeIf { it > 0 } ?: 1024
            val maxPromptTokens = (activeNCtx - 96).coerceAtLeast(128)
            val fullPrompt = buildTurnPrompt(safeSource, matchedGlossary, recentContext, isGalTransl = false, maxPromptTokens = maxPromptTokens)
            val openPrefix = fullPrompt.substringBeforeLast("<|im_end|>")
            if (openPrefix.isNotEmpty()) {
                nativePrefillOnly(ptr, openPrefix.toByteArray(Charsets.UTF_8), pGen)
            }
        } catch (_: Throwable) {
        } finally {
            if (activePrefillGen == pGen) activePrefillGen = 0L
            nativeUseLock.unlock()
        }
    }

    /** Aborts ONLY an active draft/partial translation immediately (<2ms) when a final segment arrives. */
    fun preemptDraftOnly(): Boolean {
        val pGen = activePrefillGen
        if (pGen > 0L) {
            synchronized(ptrLock) {
                val ptr = nativePtr
                if (ptr != 0L) runCatching { nativeStop(ptr, pGen) }
            }
        }
        val gen = activeGen ?: return pGen > 0L
        if (!gen.isDraft) return pGen > 0L
        gen.cancelled.set(true)
        synchronized(ptrLock) {
            val ptr = nativePtr
            if (ptr != 0L) runCatching { nativeStop(ptr, gen.reqGen) }
        }
        return true
    }

    fun requestCancelIfDraftOrStuck(stuckMs: Long = 1200L): Boolean {
        val gen = activeGen ?: return false
        val elapsed = System.currentTimeMillis() - gen.startMs
        if (!gen.isDraft && elapsed < stuckMs) return false
        gen.cancelled.set(true)
        synchronized(ptrLock) {
            val ptr = nativePtr
            if (ptr != 0L) runCatching { nativeStop(ptr, gen.reqGen) }
        }
        return true
    }

    fun forceCancel() {
        activeGen?.cancelled?.set(true)
        val cancelGen = genSeq.incrementAndGet()
        lastForceCancelGen.accumulateAndGet(cancelGen) { cur, next -> maxOf(cur, next) }
        synchronized(ptrLock) {
            val ptr = nativePtr
            if (ptr != 0L) {
                runCatching { nativeStop(ptr, cancelGen) }
            }
        }
    }

    fun cancelPendingInit() {
        if (isNativeLibraryLoaded) {
            runCatching { nativeCancelInit() }
        }
    }

    @Synchronized
    fun ensureLoaded(threads: Int, preferHighQuality: Boolean = false, isOffline: Boolean = false) {
        if (!isNativeLibraryLoaded) {
            throw IllegalStateException("APK 未包含 libsubnova_llama.so，请确认已克隆 llama.cpp 并编译")
        }
        val gguf = findBundledGguf(preferHighQuality)
            ?: throw IllegalStateException("未找到内置 GGUF 翻译模型")
        val modelPath = gguf.absolutePath
        val lowerName = gguf.name.lowercase()
        val isGalTransl = lowerName.contains("galtransl")
        val clampedThreads = if (isOffline) threads.coerceIn(4, 6) else threads.coerceIn(2, 4)
        val targetCtx = when {
            isOffline -> 4096
            isGalTransl -> 2048
            else -> 1024
        }
        val sysPrompt = if (isGalTransl) GALTRANSL_SYSTEM_PREFIX else SAKURA_SYSTEM_PREFIX

        if (nativePtr != 0L &&
            loadedModelPath == modelPath &&
            loadedThreads == clampedThreads &&
            loadedCtxSize == targetCtx &&
            loadedSysPrompt == sysPrompt &&
            loadedIsOffline == isOffline
        ) {
            return
        }

        if (nativePtr != 0L && loadedModelPath == modelPath) {
            val pGen = activePrefillGen
            if (pGen > 0L) {
                synchronized(ptrLock) {
                    val p = nativePtr
                    if (p != 0L) runCatching { nativeStop(p, pGen) }
                }
            }
            nativeUseLock.lock()
            val reconfigured = try {
                val ptr = nativePtr
                if (ptr != 0L) {
                    nativeReconfigureContext(ptr, clampedThreads, targetCtx, sysPrompt, isOffline)
                } else {
                    false
                }
            } finally {
                nativeUseLock.unlock()
            }
            if (reconfigured) {
                loadedThreads = clampedThreads
                loadedIsGalTransl = isGalTransl
                loadedCtxSize = targetCtx
                loadedSysPrompt = sysPrompt
                loadedIsOffline = isOffline
                return
            }
        }

        release()

        val ptr = nativeInit(
            modelPath.toByteArray(Charsets.UTF_8),
            clampedThreads,
            targetCtx,
            sysPrompt.toByteArray(Charsets.UTF_8),
            isOffline
        )
        if (ptr == 0L) {
            throw IllegalStateException("GGUF 模型加载失败：${gguf.name}")
        }
        loadedModelPath = modelPath
        loadedThreads = clampedThreads
        loadedIsGalTransl = isGalTransl
        loadedCtxSize = targetCtx
        loadedSysPrompt = sysPrompt
        loadedIsOffline = isOffline
        synchronized(ptrLock) {
            nativePtr = ptr
        }
    }

    @Synchronized
    fun translateJapanese(
        sourceText: String,
        settings: AppSettings,
        recentContext: List<SubtitleLine>,
        onPartial: ((String) -> Unit)? = null,
        preferHighQuality: Boolean = false,
        isDraft: Boolean = false
    ): Pair<String, Boolean> {
        val out = translateJapaneseOutcome(sourceText, settings, recentContext, onPartial, preferHighQuality, isDraft)
        return out.text to out.highQuality
    }

    @Synchronized
    fun translateJapaneseOutcome(
        sourceText: String,
        settings: AppSettings,
        recentContext: List<SubtitleLine>,
        onPartial: ((String) -> Unit)? = null,
        preferHighQuality: Boolean = false,
        isDraft: Boolean = false,
        isOffline: Boolean = false
    ): TranslationOutcome {
        ensureLoaded(settings.cpuThreads, preferHighQuality, isOffline = isOffline)
        val pGen = activePrefillGen
        if (pGen > 0L) {
            synchronized(ptrLock) {
                val p = nativePtr
                if (p != 0L) runCatching { nativeStop(p, pGen) }
            }
        }
        nativeUseLock.lock()
        try {
            val safeSource = sanitizeChatMlControlTokens(sourceText)
            val approxJpTokens = safeSource.length.coerceAtLeast(4)
            val cap = when {
                isDraft -> 64
                loadedIsGalTransl -> 320
                else -> 192
            }
            val desiredMaxTokens = (ceil(1.4 * approxJpTokens).toInt() + if (isDraft) 12 else 20).coerceIn(24, cap)
            val activeNCtx = loadedCtxSize.takeIf { it > 0 } ?: if (loadedIsGalTransl) 2048 else 1024
            val maxPromptTokens = (activeNCtx - desiredMaxTokens - 16).coerceAtLeast(128)

            val matchedGlossary = matchGlossaryEntries(safeSource, settings.customGlossary)
            val promptWithCtx = buildTurnPrompt(safeSource, matchedGlossary, recentContext, loadedIsGalTransl, maxPromptTokens)
            val estPromptTokens = estimatePromptTokens(promptWithCtx, loadedIsGalTransl)
            val maxTokens = desiredMaxTokens.coerceAtMost((activeNCtx - estPromptTokens - 16).coerceIn(24, cap))

            val startMs = System.currentTimeMillis()
            val gen = ActiveGen(reqGen = genSeq.incrementAndGet(), isDraft = isDraft, startMs = startMs)
            activeGen = gen
            try {
                val baseTemp = if (loadedIsGalTransl) 0.3f else 0.15f
                val baseTopP = if (loadedIsGalTransl) 0.8f else 0.4f
                val baseFreq = if (loadedIsGalTransl) 0.05f else 0.06f
                val baseRepeat = if (loadedIsGalTransl) 1.05f else 1.0f

                val (pass1, aborted1) = runSinglePass(gen, promptWithCtx, maxTokens, baseTemp, baseTopP, baseFreq, baseRepeat, onPartial)
                if (gen.cancelled.get() || lastForceCancelGen.get() >= gen.reqGen) {
                    return TranslationOutcome(text = pass1, highQuality = false, cancelled = true)
                }
                if (isDraft) {
                    return TranslationOutcome(text = pass1.ifBlank { sourceText }, highQuality = false, cancelled = false)
                }
                if (!aborted1 && !isDegenerateOutput(pass1, sourceText)) {
                    return TranslationOutcome(text = pass1, highQuality = true, cancelled = false)
                }
                if (pass1.isEmpty() && !aborted1 && recentContext.isEmpty()) {
                    return TranslationOutcome(text = sourceText, highQuality = false, cancelled = false)
                }

                // Re-check forceCancel before transitioning from Pass 1 to Pass 2
                if (gen.cancelled.get() || lastForceCancelGen.get() >= gen.reqGen) {
                    return TranslationOutcome(text = pass1, highQuality = false, cancelled = true)
                }

                // Pass 2: Context-free greedy fast-path retry with fresh reqGen (in case Pass 1 self-aborted on loop)
                val gen2 = ActiveGen(reqGen = genSeq.incrementAndGet(), isDraft = isDraft, startMs = startMs)
                activeGen = gen2
                if (gen.cancelled.get() || gen2.cancelled.get() ||
                    lastForceCancelGen.get() >= gen.reqGen || lastForceCancelGen.get() >= gen2.reqGen
                ) {
                    return TranslationOutcome(text = pass1, highQuality = false, cancelled = true)
                }
                val promptNoCtx = buildTurnPrompt(safeSource, matchedGlossary, emptyList(), loadedIsGalTransl, maxPromptTokens)
                val (pass2, _) = runSinglePass(gen2, promptNoCtx, maxTokens, 0.0f, 1.0f, 0.22f, baseRepeat, onPartial)
                if (gen2.cancelled.get() || lastForceCancelGen.get() >= gen2.reqGen) {
                    return TranslationOutcome(text = pass2.ifBlank { pass1 }, highQuality = false, cancelled = true)
                }
                val finalClean = pass2.ifBlank { pass1.ifBlank { sourceText } }
                return TranslationOutcome(text = finalClean, highQuality = false, cancelled = false)
            } finally {
                activeGen = null
            }
        } finally {
            nativeUseLock.unlock()
        }
    }

    /**
     * Groups offline lines into batches of 5-6 lines respecting `maxLlmChars` per batch.
     */
    fun chunkOfflineLines(
        lines: List<String>,
        maxLines: Int = OFFLINE_BATCH_MAX_LINES,
        maxLlmChars: Int = OFFLINE_BATCH_MAX_LLM_CHARS
    ): List<List<String>> {
        if (lines.isEmpty()) return emptyList()
        val batches = mutableListOf<List<String>>()
        var current = mutableListOf<String>()
        var currentChars = 0
        for (line in lines) {
            val len = line.length
            if (current.isNotEmpty() && (current.size >= maxLines || currentChars + len > maxLlmChars)) {
                batches.add(current)
                current = mutableListOf()
                currentChars = 0
            }
            current.add(line)
            currentChars += len
        }
        if (current.isNotEmpty()) {
            batches.add(current)
        }
        return batches
    }

    /**
     * Multi-batch parallel continuous batching (`n_seq_max = 4`) for offline subtitle translation.
     * Shares the fixed system+instruction prefix across seq_id 0..3 via `llama_memory_seq_cp`
     * and parses `[k] 译文` per index, preserving all aligned non-blank slots.
     */
    @Synchronized
    fun translateParallelBatches(
        batches: List<List<String>>,
        settings: AppSettings,
        preferHighQuality: Boolean = true
    ): List<List<String?>?> {
        if (batches.isEmpty()) return emptyList()
        ensureLoaded(settings.cpuThreads, preferHighQuality = preferHighQuality, isOffline = true)
        if (nativePtr == 0L) return batches.map { null }

        val cleanedBatches = batches.map { lines ->
            lines.map { sanitizeChatMlControlTokens(it).replace("\r", "").replace("\n", " ").trim() }
        }
        val activeIndices = cleanedBatches.indices.filter { idx ->
            val b = cleanedBatches[idx]
            b.isNotEmpty() && b.all { it.isNotEmpty() }
        }
        if (activeIndices.isEmpty()) {
            return cleanedBatches.map { b -> List(b.size) { null } }
        }

        // Match glossary once across all batches in this call so the prompt prefix stays 100% identical across seq 0..3
        val combinedSource = activeIndices.joinToString("\n") { cleanedBatches[it].joinToString("\n") }
        val sharedGlossary = matchGlossaryEntries(
            combinedSource,
            settings.customGlossary,
            maxMatches = if (loadedIsGalTransl) 8 else 4
        )

        val prompts = activeIndices.map { idx ->
            buildOfflineBatchPrompt(cleanedBatches[idx], sharedGlossary, loadedIsGalTransl)
        }

        val maxBatchChars = activeIndices.maxOf { idx ->
            cleanedBatches[idx].sumOf { it.length }
        }.coerceAtLeast(16)
        val baseMaxTokCap = if (loadedIsGalTransl) 768 else 448
        val desiredMaxTokens = (ceil(1.65 * maxBatchChars).toInt() + 96).coerceIn(96, baseMaxTokCap)
        val activeNCtx = loadedCtxSize.takeIf { it > 0 } ?: 4096
        val maxPromptTokens = prompts.maxOf { estimatePromptTokens(it, loadedIsGalTransl) }
        val dynamicMaxTokCap = (activeNCtx - maxPromptTokens - 16).coerceIn(64, baseMaxTokCap)
        val maxTokens = desiredMaxTokens.coerceIn(64, dynamicMaxTokCap)

        val pGen = activePrefillGen
        if (pGen > 0L) {
            synchronized(ptrLock) {
                val p = nativePtr
                if (p != 0L) runCatching { nativeStop(p, pGen) }
            }
        }

        val gen = ActiveGen(reqGen = genSeq.incrementAndGet(), isDraft = false, startMs = System.currentTimeMillis())
        nativeUseLock.lock()
        val rawOutputs: Array<String> = try {
            activeGen = gen
            val ptr = nativePtr
            if (ptr == 0L) return batches.map { null }
            val temp = if (loadedIsGalTransl) 0.3f else 0.15f
            val topP = if (loadedIsGalTransl) 0.8f else 0.4f
            val freq = if (loadedIsGalTransl) 0.05f else 0.06f
            val repeat = if (loadedIsGalTransl) 1.05f else 1.0f
            val promptBytes = Array(prompts.size) { i -> prompts[i].toByteArray(Charsets.UTF_8) }
            nativeTranslateParallelBatches(ptr, promptBytes, maxTokens, temp, topP, freq, repeat, gen.reqGen)
        } finally {
            activeGen = null
            nativeUseLock.unlock()
        }

        if (gen.cancelled.get() || lastForceCancelGen.get() >= gen.reqGen) {
            return batches.map { null }
        }

        val results = MutableList<List<String?>?>(batches.size) { idx ->
            List(cleanedBatches[idx].size) { null }
        }
        activeIndices.forEachIndexed { activePos, origIdx ->
            val raw = rawOutputs.getOrNull(activePos).orEmpty()
            results[origIdx] = parseNumberedBatchOutput(raw, cleanedBatches[origIdx])
        }
        return results
    }

    /**
     * Single-batch offline numbered translation (uses C++ zero-copy n-gram loop early stop, no dynamic history).
     * Never returns null for the whole batch when individual lines are missing or split across newlines.
     */
    @Synchronized
    fun translateJapaneseBatch(
        sourceLines: List<String>,
        settings: AppSettings,
        @Suppress("UNUSED_PARAMETER") recentContext: List<SubtitleLine>,
        preferHighQuality: Boolean = true
    ): List<String?>? {
        if (sourceLines.size < 2) return null
        ensureLoaded(settings.cpuThreads, preferHighQuality = preferHighQuality, isOffline = true)
        if (nativePtr == 0L) return null

        val cleanedSources = sourceLines.map { sanitizeChatMlControlTokens(it).replace("\r", "").replace("\n", " ").trim() }
        if (cleanedSources.any { it.isEmpty() }) return null
        val joinedSource = cleanedSources.joinToString("\n")
        val totalChars = cleanedSources.sumOf { it.length }.coerceAtLeast(16)
        val baseMaxTokCap = if (loadedIsGalTransl) 768 else 448
        val desiredMaxTokens = (ceil(1.65 * totalChars).toInt() + 96).coerceIn(96, baseMaxTokCap)
        val activeNCtx = loadedCtxSize.takeIf { it > 0 } ?: 4096

        val matchedGlossary = matchGlossaryEntries(
            joinedSource,
            settings.customGlossary,
            maxMatches = if (loadedIsGalTransl) 8 else 4
        )
        val prompt = buildOfflineBatchPrompt(cleanedSources, matchedGlossary, loadedIsGalTransl)
        val estPromptTokens = estimatePromptTokens(prompt, loadedIsGalTransl)
        val dynamicMaxTokCap = (activeNCtx - estPromptTokens - 16).coerceIn(64, baseMaxTokCap)
        val maxTokens = desiredMaxTokens.coerceIn(64, dynamicMaxTokCap)

        val gen = ActiveGen(reqGen = genSeq.incrementAndGet(), isDraft = false, startMs = System.currentTimeMillis())
        val pGen = activePrefillGen
        if (pGen > 0L) {
            synchronized(ptrLock) {
                val p = nativePtr
                if (p != 0L) runCatching { nativeStop(p, pGen) }
            }
        }
        nativeUseLock.lock()
        return try {
            activeGen = gen
            val ptr = nativePtr
            if (ptr == 0L) return null
            val temp = if (loadedIsGalTransl) 0.3f else 0.15f
            val topP = if (loadedIsGalTransl) 0.8f else 0.4f
            val freq = if (loadedIsGalTransl) 0.05f else 0.06f
            val repeat = if (loadedIsGalTransl) 1.05f else 1.0f
            val raw = nativeTranslateStream(ptr, prompt.toByteArray(Charsets.UTF_8), maxTokens, temp, topP, freq, repeat, gen.reqGen, null)
            if (gen.cancelled.get() || lastForceCancelGen.get() >= gen.reqGen) return null
            parseNumberedBatchOutput(raw, cleanedSources)
        } finally {
            activeGen = null
            nativeUseLock.unlock()
        }
    }

    private fun buildOfflineBatchPrompt(
        cleanedSources: List<String>,
        matchedGlossary: List<String>,
        isGalTransl: Boolean
    ): String {
        val safeGlossary = matchedGlossary.map { sanitizeChatMlControlTokens(it) }
        val numberedBody = cleanedSources.mapIndexed { idx, line -> "[${idx + 1}] $line" }.joinToString("\n")
        val sb = StringBuilder(512)
        sb.append("<|im_start|>user\n")
        if (isGalTransl) {
            sb.append("将下面的多行日文逐行翻译成简体中文，每行必须严格以对应的 [编号] 开头，不要合并、拆分或遗漏行。")
            if (safeGlossary.isNotEmpty()) {
                sb.append("\n参考以下术语表（格式为src->dst #备注）：\n")
                safeGlossary.forEach { sb.append(it).append("\n") }
            } else {
                sb.append("\n")
            }
            sb.append(numberedBody)
            sb.append("<|im_end|>\n<|im_start|>assistant\n<think>\n</think>\n")
        } else {
            sb.append("将下面的多行日文文本逐行翻译成中文，每行必须严格以对应的 [编号] 开头，不要合并、拆分或遗漏行。")
            if (safeGlossary.isNotEmpty()) {
                sb.append("\n参考以下术语表：\n")
                safeGlossary.forEach { sb.append(it).append("\n") }
            } else {
                sb.append("\n")
            }
            sb.append(numberedBody)
            sb.append("<|im_end|>\n<|im_start|>assistant\n")
        }
        return sb.toString()
    }

    internal fun parseNumberedBatchOutput(raw: String, cleanedSources: List<String>): List<String?> {
        val expectedCount = cleanedSources.size
        if (expectedCount == 0) return emptyList()
        val lines = sanitizeMultilineOutput(raw, expectedCount)
        if (lines.isEmpty()) return List(expectedCount) { null }

        val buffers = Array(expectedCount) { StringBuilder() }
        val seen = BooleanArray(expectedCount)
        var currentIdx = -1
        for (line in lines) {
            val match = NUMBERED_LINE_REGEX.matchEntire(line)
            if (match != null) {
                val k = match.groupValues[1].toIntOrNull()
                if (k != null && k in 1..expectedCount) {
                    val idx = k - 1
                    if (seen[idx]) {
                        currentIdx = -1
                    } else {
                        seen[idx] = true
                        currentIdx = idx
                        val content = match.groupValues[2].trim()
                        if (content.isNotEmpty()) {
                            buffers[currentIdx].append(content)
                        }
                    }
                } else {
                    currentIdx = -1
                }
            } else if (currentIdx in 0 until expectedCount) {
                if (buffers[currentIdx].isNotEmpty()) {
                    buffers[currentIdx].append(' ')
                }
                buffers[currentIdx].append(line)
            }
        }

        return List(expectedCount) { idx ->
            val text = buffers[idx].toString().trim()
            if (text.isBlank() || isDegenerateOutput(text, cleanedSources[idx])) null else text
        }
    }

    private fun stripThinkTags(raw: String): String {
        val noBlock = if (raw.contains("<think>")) {
            THINK_BLOCK_REGEX.replace(raw, "").substringBefore("<think>")
        } else {
            raw
        }
        return if (noBlock.contains("</think>")) noBlock.replace("</think>", "") else noBlock
    }

    private fun sanitizeMultilineOutput(raw: String, expectedCount: Int = Int.MAX_VALUE): List<String> {
        val cleaned = stripThinkTags(raw)
            .substringBefore("<|im_end|>")
            .substringBefore("<|im_start|>")
            .substringBefore("<|endoftext|>")
            .replace("\r", "")
        return INLINE_NUMBERED_ANCHOR_REGEX.replace(cleaned) { m ->
            val k = m.groupValues[1].toIntOrNull()
            if (k != null && k in 1..expectedCount) "\n" else m.value
        }
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
    }

    private fun runSinglePass(
        gen: ActiveGen,
        turnPrompt: String,
        maxTokens: Int,
        temp: Float,
        topP: Float,
        freqPenalty: Float,
        repeatPenalty: Float,
        onPartial: ((String) -> Unit)?
    ): Pair<String, Boolean> {
        if (gen.cancelled.get()) return "" to true
        val acc = StringBuilder(128)
        var aborted = false
        var tokenCount = 0

        val cb = TokenCallback { piece ->
            if (gen.cancelled.get()) return@TokenCallback false
            acc.append(piece)
            tokenCount++
            val current = sanitizeOutput(acc.toString())
            val tailForLoop = if (current.length > 96) current.substring(current.length - 96) else current
            if (tokenCount >= 2 && hasStreamingLoop(tailForLoop)) {
                aborted = true
                synchronized(ptrLock) {
                    if (nativePtr != 0L) nativeStop(nativePtr, gen.reqGen)
                }
                return@TokenCallback false
            }
            if (current.isNotEmpty()) {
                onPartial?.invoke(current)
            }
            true
        }

        val raw = nativeTranslateStream(
            nativePtr,
            turnPrompt.toByteArray(Charsets.UTF_8),
            maxTokens,
            temp,
            topP,
            freqPenalty,
            repeatPenalty,
            gen.reqGen,
            cb
        )
        val cleaned = sanitizeOutput(raw.ifBlank { acc.toString() })
        return cleaned to (aborted || gen.cancelled.get())
    }

    fun sanitizeChatMlControlTokens(text: String): String {
        if (!text.contains("<|")) return text
        return text
            .replace("<|im_start|>", "")
            .replace("<|im_end|>", "")
            .replace("<|endoftext|>", "")
    }

    private fun estimateTokens(text: String): Int {
        var score = 0
        for (ch in text) {
            score += if (ch.code < 128) 4 else 12
        }
        return (score + 9) / 10
    }

    private fun estimatePromptTokens(turnPrompt: String, isGalTransl: Boolean): Int {
        val sysPrefix = if (isGalTransl) GALTRANSL_SYSTEM_PREFIX else SAKURA_SYSTEM_PREFIX
        return estimateTokens(sysPrefix) + estimateTokens(turnPrompt) + 16
    }

    private fun buildTurnPrompt(
        sourceText: String,
        matchedGlossary: List<String>,
        recentContext: List<SubtitleLine>,
        isGalTransl: Boolean,
        maxPromptTokens: Int = Int.MAX_VALUE
    ): String {
        val safeSource = sanitizeChatMlControlTokens(sourceText)
        val safeGlossary = matchedGlossary.map { sanitizeChatMlControlTokens(it) }

        if (isGalTransl) {
            var history = recentContext.takeLast(3).map { sanitizeChatMlControlTokens(it.translated) }
            while (true) {
                val sb = StringBuilder(512)
                sb.append("<|im_start|>user\n")
                val historyText = history.joinToString("\n").trim()
                if (historyText.isNotEmpty()) {
                    sb.append("历史翻译：").append(historyText).append("\n")
                }
                if (safeGlossary.isNotEmpty()) {
                    sb.append("参考以下术语表（可为空，格式为src->dst #备注）：\n")
                    safeGlossary.forEach { sb.append(it).append("\n") }
                }
                sb.append("根据以上术语表的对应关系和备注，结合历史剧情和上下文，将下面的文本从日文翻译成简体中文：\n")
                sb.append(safeSource)
                sb.append("<|im_end|>\n<|im_start|>assistant\n<think>\n</think>\n")
                val candidate = sb.toString()
                if (history.isEmpty() || estimatePromptTokens(candidate, isGalTransl = true) <= maxPromptTokens) {
                    return candidate
                }
                history = history.drop(1)
            }
        }

        // Sakura-1.5B multi-turn format (2-turn batch-evicted history preserves LCP KV cache hits)
        val maxTurns = if (safeGlossary.isNotEmpty()) 1 else 2
        var usableHistory = recentContext
            .takeLast(maxTurns)
            .filter { it.original.length <= 48 && it.translated.length <= 48 }
            .map { sanitizeChatMlControlTokens(it.original) to sanitizeChatMlControlTokens(it.translated) }

        while (true) {
            val sb = StringBuilder(512)
            for ((orig, trans) in usableHistory) {
                sb.append("<|im_start|>user\n将下面的日文文本翻译成中文：").append(orig).append("<|im_end|>\n")
                sb.append("<|im_start|>assistant\n").append(trans).append("<|im_end|>\n")
            }

            sb.append("<|im_start|>user\n")
            if (safeGlossary.isNotEmpty()) {
                sb.append("根据以下术语表（可以为空）：\n")
                safeGlossary.forEach { sb.append(it).append("\n") }
                sb.append("将下面的日文文本根据对应关系和备注翻译成中文：").append(safeSource)
            } else {
                sb.append("将下面的日文文本翻译成中文：").append(safeSource)
            }
            sb.append("<|im_end|>\n<|im_start|>assistant\n")
            val candidate = sb.toString()
            if (usableHistory.isEmpty() || estimatePromptTokens(candidate, isGalTransl = false) <= maxPromptTokens) {
                return candidate
            }
            usableHistory = usableHistory.drop(1)
        }
    }

    @Volatile private var cachedGlossaryRaw: String = ""
    @Volatile private var cachedGlossaryPairs: List<Pair<String, String>> = emptyList()

    private fun parsedGlossary(rawGlossary: String): List<Pair<String, String>> {
        if (rawGlossary.isBlank()) return emptyList()
        if (rawGlossary == cachedGlossaryRaw) return cachedGlossaryPairs
        val pairs = buildList {
            for (line in rawGlossary.lines()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val sep = when {
                    trimmed.contains("->") -> "->"
                    trimmed.contains("=") -> "="
                    trimmed.contains(":") -> ":"
                    else -> null
                } ?: continue
                val src = sanitizeChatMlControlTokens(trimmed.substringBefore(sep).trim())
                val dst = sanitizeChatMlControlTokens(trimmed.substringAfter(sep).trim())
                if (src.isNotEmpty() && dst.isNotEmpty()) add(src to dst)
            }
        }
        cachedGlossaryPairs = pairs
        cachedGlossaryRaw = rawGlossary
        return pairs
    }

    fun hasGlossaryMatch(sourceText: String, rawGlossary: String): Boolean {
        if (rawGlossary.isBlank()) return false
        return parsedGlossary(rawGlossary).any { sourceText.contains(it.first) }
    }

    private fun matchGlossaryEntries(sourceText: String, rawGlossary: String, maxMatches: Int = 3): List<String> {
        val pairs = parsedGlossary(rawGlossary)
        if (pairs.isEmpty()) return emptyList()
        val matched = mutableListOf<String>()
        for ((src, dst) in pairs) {
            if (sourceText.contains(src)) {
                matched.add("$src->$dst")
                if (matched.size >= maxMatches) break
            }
        }
        return matched
    }

    private fun sanitizeOutput(raw: String): String {
        return stripThinkTags(raw)
            .substringBefore("<|im_end|>")
            .substringBefore("<|im_start|>")
            .substringBefore("<|endoftext|>")
            .replace("\r", "")
            .trim()
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ")
    }

    private fun hasStreamingLoop(text: String): Boolean {
        if (text.length < 6) return false
        return LOOP_SINGLE_CHAR_REGEX.containsMatchIn(text) || LOOP_2_6_REGEX.containsMatchIn(text)
    }

    private fun isDegenerateOutput(translated: String, source: String): Boolean {
        if (translated.isBlank()) return true
        if (SYMBOL_ONLY_REGEX.matches(translated)) return true
        if (translated == source.trim() && KANA_REGEX.containsMatchIn(translated)) return true
        if (hasStreamingLoop(translated)) return true
        if (translated.length > (source.length * 2.5 + 20).toInt()) return true
        val totalCjk = CJK_OR_KANA_REGEX.findAll(translated).count()
        if (totalCjk >= 4) {
            val kanaCount = KANA_REGEX.findAll(translated).count()
            if (kanaCount.toFloat() / totalCjk.toFloat() > 0.35f) return true
        }
        return false
    }

    fun release() {
        forceCancel()
        synchronized(this) {
            nativeUseLock.lock()
            try {
                val ptrToFree: Long
                synchronized(ptrLock) {
                    ptrToFree = nativePtr
                    nativePtr = 0L
                }
                loadedModelPath = null
                loadedThreads = -1
                loadedIsGalTransl = false
                loadedCtxSize = 0
                loadedSysPrompt = null
                loadedIsOffline = false
                if (ptrToFree != 0L) {
                    runCatching { nativeRelease(ptrToFree) }
                }
            } finally {
                nativeUseLock.unlock()
            }
        }
    }
}
