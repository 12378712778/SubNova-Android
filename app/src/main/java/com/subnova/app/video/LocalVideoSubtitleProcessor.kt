package com.subnova.app.video

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import com.k2fsa.sherpa.onnx.Vad
import com.subnova.app.ai.PrewarmedVadPool
import com.subnova.app.ai.SubtitleEngine
import com.subnova.app.ai.WarmupCoordinator
import com.subnova.app.audio.AudioSegment
import com.subnova.app.audio.BiquadHighPassFilter
import com.subnova.app.audio.PrimitiveShortBuffer
import com.subnova.app.audio.SoftRmsAgc
import com.subnova.app.data.SubtitleRepository
import com.subnova.app.model.AppSettings
import com.subnova.app.model.LocalVideoProgress
import com.subnova.app.model.SubtitleLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

private data class RecognizedChunk(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val transcript: String,
    val asrElapsedMs: Long
)

private sealed interface BatchSlot {
    val chunk: RecognizedChunk
    data class Resolved(override val chunk: RecognizedChunk, val translated: String) : BatchSlot
    data class NeedsLlm(override val chunk: RecognizedChunk, val uniqueIndex: Int) : BatchSlot
}

private class CollectedBatch(
    val slots: List<BatchSlot>,
    val uniqueTexts: List<String>
)

private data class PtsAnchor(
    val sample16k: Long,
    val ptsMs: Long
)

/**
 * Zero-allocation 2nd-order Butterworth low-pass biquad filter used for anti-aliasing
 * prior to downsampling high-sample-rate audio (e.g. 44.1/48 kHz -> 16 kHz).
 */
private class BiquadLowPassFilter(
    cutoffHz: Float,
    sampleRate: Int,
    q: Float = 0.70710678f
) {
    private val b0: Float
    private val b1: Float
    private val b2: Float
    private val a1: Float
    private val a2: Float
    private var z1 = 0f
    private var z2 = 0f

    init {
        val safeCutoff = cutoffHz.coerceIn(100f, sampleRate * 0.45f)
        val w0 = 2.0 * PI * safeCutoff / sampleRate
        val cosW0 = cos(w0)
        val alpha = sin(w0) / (2.0 * q)
        val a0 = 1.0 + alpha
        b0 = ((1.0 - cosW0) / (2.0 * a0)).toFloat()
        b1 = ((1.0 - cosW0) / a0).toFloat()
        b2 = b0
        a1 = ((-2.0 * cosW0) / a0).toFloat()
        a2 = ((1.0 - alpha) / a0).toFloat()
    }

    fun processInPlace(samples: FloatArray, count: Int = samples.size) {
        var s1 = z1
        var s2 = z2
        for (i in 0 until count) {
            val x = samples[i]
            val y = b0 * x + s1
            s1 = b1 * x - a1 * y + s2
            s2 = b2 * x - a2 * y
            samples[i] = y
        }
        z1 = s1
        z2 = s2
    }
}

/**
 * Zero-allocation cascaded 4th-order Butterworth low-pass filter (two 2nd-order biquad stages
 * with standard 4th-order Q factors) used for anti-aliasing prior to downsampling
 * high-sample-rate audio (e.g. 44.1/48 kHz -> 16 kHz).
 */
private class Butterworth4thOrderLowPassFilter(
    cutoffHz: Float,
    sampleRate: Int
) {
    private val stage1 = BiquadLowPassFilter(cutoffHz, sampleRate, q = 0.5411961f)
    private val stage2 = BiquadLowPassFilter(cutoffHz, sampleRate, q = 1.3065630f)

    fun processInPlace(samples: FloatArray, count: Int = samples.size) {
        stage1.processInPlace(samples, count)
        stage2.processInPlace(samples, count)
    }
}

/**
 * v8.6 Local Video Subtitle Processor:
 * - 3-Stage Overlapped Parallel Pipeline:
 *     Stage 1: Hardware MediaCodec Decode (16-bit / Float / 8-bit PCM) + Anti-Aliasing LPF +
 *              Continuous Cross-Buffer Resampler + 85Hz HPF + Silero VAD + Drift-Corrected PTS mapping
 *     Stage 2: SenseVoice ASR (runs concurrently with Stage 3!)
 *     Stage 3: GalTransl-4B (High-Spec) or Sakura-1.5B (Fast) Translation
 * - Clear SecurityException guidance when external share URI permission expires.
 */
class LocalVideoSubtitleProcessor(
    private val context: Context,
    private val subtitleEngine: SubtitleEngine
) {
    companion object {
        private const val TAG = "LocalVideoSubProc"
        private const val TARGET_RATE = 16000
        private const val SAMPLES_PER_MS = 16
        private const val FRAME_SAMPLES = 512
        private const val ANTI_ALIAS_CUTOFF_HZ = 6800f
        private const val MAX_EOS_TRY_AGAIN_ATTEMPTS = 400
        private const val PTS_DRIFT_ANCHOR_MS = 15L
        private const val MIN_SEGMENT_MS = 400L
        private const val MAX_OFFLINE_SEGMENT_MS = 5500L
        private const val PAUSE_SPLIT_MS = 320

        private const val MIN_CUE_DURATION_MS = 1000L
        private const val MAX_CUE_DURATION_MS = 5500L
        private const val MIN_CUE_GAP_MS = 50L
        private const val MAX_START_SHIFT_MS = 300L

        private const val VAD_BATCH_SAMPLES = 16_384
        private const val PROGRESS_THROTTLE_MS = 300L
        private const val LINES_SNAPSHOT_INTERVAL_COUNT = 20
        private const val LINES_SNAPSHOT_INTERVAL_MS = 1000L

        // Normalized 0.0f..0.85f progress milestones (seamlessly connecting to HardsubVideoExporter's 0.85f..1.0f)
        private const val PROCESSOR_PROGRESS_START = 0.03f
        private const val PROCESSOR_PROGRESS_ASR_PREP = 0.05f
        private const val PROCESSOR_PROGRESS_PIPELINE_START = 0.10f
        private const val PROCESSOR_PROGRESS_PIPELINE_CAP = 0.83f
        private const val PROCESSOR_PROGRESS_MAX = 0.85f
    }

    suspend fun processVideo(
        uri: Uri,
        settings: AppSettings,
        useHighQuality: Boolean = false,
        isCurrentRun: () -> Boolean = { true }
    ) = withContext(Dispatchers.IO) {
        val effectiveHq = useHighQuality && subtitleEngine.hasHighQualityTranslator()
        val progressWatermarkLock = Any()
        var maxReportedProgress = 0f

        fun advanceProgress(candidate: Float): Float = synchronized(progressWatermarkLock) {
            val clamped = candidate.coerceIn(0f, PROCESSOR_PROGRESS_MAX)
            if (clamped > maxReportedProgress) {
                maxReportedProgress = clamped
            }
            maxReportedProgress
        }

        fun updateProgressIfCurrent(updater: (LocalVideoProgress) -> LocalVideoProgress) {
            if (isCurrentRun()) {
                SubtitleRepository.updateVideoProgress(updater)
            }
        }

        val initialProgress = advanceProgress(PROCESSOR_PROGRESS_START)
        updateProgressIfCurrent {
            it.copy(
                isRunning = true,
                stageText = if (effectiveHq) "正在准备高配 4B 精翻引擎…" else "正在准备极速 1.5B 引擎…",
                progress = initialProgress,
                completedSegments = 0,
                totalSegments = 0,
                generatedLines = emptyList(),
                error = null
            )
        }

        var preflightPfd: ParcelFileDescriptor? = null
        var offlineSessionId = 0L
        try {
            preflightPfd = try {
                context.contentResolver.openFileDescriptor(uri, "r")
            } catch (se: SecurityException) {
                Log.e(TAG, "Permission denied opening video URI: $uri", se)
                throw IllegalStateException("无法读取视频权限，请重新选择或分享视频文件", se)
            }
            if (preflightPfd == null && uri.scheme == "content") {
                Log.e(TAG, "openFileDescriptor returned null for content URI: $uri")
                throw IllegalStateException("无法打开视频文件，请重新选择或分享视频文件")
            }
            // Force preferHighQualityLive = false so SubtitleEngine's (preferHighQuality7B || settings.preferHighQualityLive)
            // always equals effectiveHq across batch translation, single-line fallback, and cache key isHq.
            val offlineSettings = settings.copy(
                cpuThreads = 6,
                preferHighQualityLive = false
            )
            val modelTag = if (effectiveHq) "4B" else "1.5B"
            offlineSessionId = WarmupCoordinator.beginOfflineSession(
                context = context,
                settings = offlineSettings,
                useHighQuality = effectiveHq
            )
            subtitleEngine.clearSessionCache()

            updateProgressIfCurrent {
                it.copy(
                    stageText = "并行加载语音识别与 $modelTag 翻译引擎…",
                    progress = advanceProgress(PROCESSOR_PROGRESS_ASR_PREP)
                )
            }

            val chunkChannel = Channel<RecognizedChunk>(Channel.UNLIMITED)
            val generated = mutableListOf<SubtitleLine>()
            val mediaDurationMs = AtomicLong(0L)
            val decodedPtsMs = AtomicLong(0L)
            val translatedEndMs = AtomicLong(0L)
            val decodeFinished = AtomicBoolean(false)
            val llmReady = AtomicBoolean(false)

            fun computeMonotonicProgress(lastIndex: Int, totalSegments: Int): Float {
                val dur = mediaDurationMs.get()
                val span = PROCESSOR_PROGRESS_PIPELINE_CAP - PROCESSOR_PROGRESS_PIPELINE_START
                val rawTarget = if (dur > 0L) {
                    val decodeFrac = if (decodeFinished.get()) {
                        1f
                    } else {
                        (decodedPtsMs.get().toFloat() / dur.toFloat()).coerceIn(0f, 1f)
                    }
                    val translateFrac = (translatedEndMs.get().toFloat() / dur.toFloat()).coerceIn(0f, 1f)
                    val combined = (0.30f * decodeFrac + 0.70f * translateFrac).coerceIn(0f, 1f)
                    PROCESSOR_PROGRESS_PIPELINE_START + span * combined
                } else {
                    val total = totalSegments.coerceAtLeast(lastIndex).coerceAtLeast(1)
                    val decodeFrac = if (decodeFinished.get()) 1f else 0f
                    val translateFrac = (lastIndex.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                    val combined = (0.30f * decodeFrac + 0.70f * translateFrac).coerceIn(0f, 1f)
                    PROCESSOR_PROGRESS_PIPELINE_START + span * combined
                }
                val bounded = rawTarget.coerceIn(PROCESSOR_PROGRESS_PIPELINE_START, PROCESSOR_PROGRESS_PIPELINE_CAP)
                return advanceProgress(bounded)
            }

            val completedNormally = AtomicBoolean(false)
            coroutineScope {
                val cancelWatcher = launch(Dispatchers.Unconfined) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (!completedNormally.get()) {
                            subtitleEngine.forceCancelTranslation()
                            if (!llmReady.get()) {
                                subtitleEngine.nativeLlama.cancelPendingInit()
                            }
                        }
                    }
                }

                // True T=0 parallel loading: overlap 239MB SenseVoice ASR load with 4B/1.5B GGUF load
                val asrLoadDeferred = async(Dispatchers.IO) {
                    WarmupCoordinator.ensureOfflineAsrReady(
                        context = context,
                        settings = offlineSettings,
                        sessionId = offlineSessionId
                    ) { msg ->
                        updateProgressIfCurrent { p ->
                            if (p.completedSegments == 0 && !llmReady.get()) {
                                p.copy(stageText = msg, progress = advanceProgress(PROCESSOR_PROGRESS_ASR_PREP))
                            } else {
                                p
                            }
                        }
                    }
                }

                val llmLoadDeferred = async(Dispatchers.IO) {
                    WarmupCoordinator.ensureOfflineLlmReady(
                        context = context,
                        settings = offlineSettings,
                        useHighQuality = effectiveHq,
                        sessionId = offlineSessionId
                    ) { msg ->
                        updateProgressIfCurrent { p ->
                            if (p.completedSegments == 0) {
                                p.copy(stageText = msg, progress = advanceProgress(PROCESSOR_PROGRESS_PIPELINE_START))
                            } else {
                                p
                            }
                        }
                    }
                }

                // Stage 1 (Producer, Dispatchers.IO): Decode -> Resample -> HPF/AGC -> Silero VAD -> SenseVoice ASR
                val producer = async(Dispatchers.IO) {
                    var segIndex = 0
                    var lastDecodeUiMs = 0L
                    var asrReadyAwaited = false
                    val releaseVadOnFinish = effectiveHq && !WarmupCoordinator.isHighRamDevice(context)
                    try {
                        streamDecodeAndSegment(
                            uri = uri,
                            pfd = preflightPfd,
                            vadThreshold = settings.vadThreshold,
                            vadMode = settings.vadMode.coerceIn(0, 2),
                            releaseVadOnFinish = releaseVadOnFinish,
                            onDecodePosition = { curMs, totalDurMs ->
                                if (totalDurMs > 0L) {
                                    mediaDurationMs.compareAndSet(0L, totalDurMs)
                                }
                                var prevDecoded = decodedPtsMs.get()
                                while (curMs > prevDecoded && !decodedPtsMs.compareAndSet(prevDecoded, curMs)) {
                                    prevDecoded = decodedPtsMs.get()
                                }
                                val now = System.currentTimeMillis()
                                if (totalDurMs > 0L && now - lastDecodeUiMs >= PROGRESS_THROTTLE_MS) {
                                    lastDecodeUiMs = now
                                    updateProgressIfCurrent { p ->
                                        p.copy(
                                            progress = computeMonotonicProgress(
                                                lastIndex = p.completedSegments,
                                                totalSegments = p.totalSegments
                                            )
                                        )
                                    }
                                }
                            }
                        ) { seg ->
                            coroutineContext.ensureActive()
                            if (!asrReadyAwaited) {
                                asrLoadDeferred.await()
                                asrReadyAwaited = true
                                updateProgressIfCurrent { p ->
                                    if (p.completedSegments == 0 && !llmReady.get()) {
                                        p.copy(
                                            stageText = "解码识别 + 并行加载 $modelTag 翻译引擎…",
                                            progress = advanceProgress(PROCESSOR_PROGRESS_PIPELINE_START)
                                        )
                                    } else {
                                        p
                                    }
                                }
                            }
                            val t0 = System.currentTimeMillis()
                            val transcript = if (seg.floatSamples != null) {
                                subtitleEngine.transcribeFloatOnly(seg.floatSamples, offlineSettings, preferHighQualityAsr = false)
                            } else {
                                subtitleEngine.transcribeLocalOnly(seg.pcm16, offlineSettings, preferHighQualityAsr = false)
                            }
                            if (!transcript.isNullOrBlank()) {
                                val idx = ++segIndex
                                chunkChannel.send(
                                    RecognizedChunk(
                                        index = idx,
                                        startMs = seg.startOffsetMs,
                                        endMs = seg.endOffsetMs,
                                        transcript = transcript,
                                        asrElapsedMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                                    )
                                )
                                if (idx <= 3 || idx % 4 == 0) {
                                    updateProgressIfCurrent { p ->
                                        val nextTotal = maxOf(p.totalSegments, idx)
                                        val updatedStage = if (llmReady.get() || p.completedSegments > 0) {
                                            "$modelTag 批翻中：已完成 ${p.completedSegments} / $nextTotal 段…"
                                        } else {
                                            p.stageText
                                        }
                                        p.copy(
                                            totalSegments = nextTotal,
                                            stageText = updatedStage
                                        )
                                    }
                                }
                            }
                        }
                        if (!asrReadyAwaited) {
                            asrLoadDeferred.await()
                            asrReadyAwaited = true
                        }
                        decodeFinished.set(true)
                        if (effectiveHq) {
                            try {
                                WarmupCoordinator.releaseAsrFor4bMemory(context, subtitleEngine)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                Log.w(TAG, "Failed to release ASR after decode for 4B memory", t)
                            }
                        }
                        updateProgressIfCurrent { p ->
                            val finalTotal = maxOf(p.totalSegments, segIndex)
                            val updatedStage = when {
                                (llmReady.get() || p.completedSegments > 0) && finalTotal > 0 ->
                                    "$modelTag 批翻中：已完成 ${p.completedSegments} / $finalTotal 段…"
                                !llmReady.get() && finalTotal > 0 ->
                                    "语音识别完成（$finalTotal 段），等待 $modelTag 翻译引擎就绪…"
                                else -> p.stageText
                            }
                            p.copy(
                                totalSegments = finalTotal,
                                stageText = updatedStage,
                                progress = computeMonotonicProgress(
                                    lastIndex = p.completedSegments,
                                    totalSegments = finalTotal
                                )
                            )
                        }
                    } catch (t: Throwable) {
                        subtitleEngine.forceCancelTranslation()
                        if (!llmReady.get()) {
                            subtitleEngine.nativeLlama.cancelPendingInit()
                        }
                        throw t
                    } finally {
                        chunkChannel.close()
                    }
                }

                // Stage 2 (Consumer, Dispatchers.IO.limitedParallelism(1)): Await parallel LLM load + Dedup + Parallel Multi-Batch Translation
                val consumer = async(Dispatchers.IO.limitedParallelism(1)) {
                    llmLoadDeferred.await()
                    coroutineContext.ensureActive()
                    llmReady.set(true)

                    val maxLlmLines = 6
                    val maxLlmChars = 160
                    val maxParallelBatches = 4
                    var lastUiEmitMs = 0L
                    var lastLinesEmitMs = 0L
                    var lastLinesEmitCount = 0
                    var doneCount = 0

                    fun emitProgress(lastIndex: Int, lastChunkEndMs: Long, force: Boolean = false) {
                        var prevTranslated = translatedEndMs.get()
                        while (lastChunkEndMs > prevTranslated && !translatedEndMs.compareAndSet(prevTranslated, lastChunkEndMs)) {
                            prevTranslated = translatedEndMs.get()
                        }
                        val now = System.currentTimeMillis()
                        if (force || doneCount <= 2 || now - lastUiEmitMs >= PROGRESS_THROTTLE_MS) {
                            lastUiEmitMs = now
                            val shouldEmitLines = force || doneCount <= 2 ||
                                (doneCount - lastLinesEmitCount >= LINES_SNAPSHOT_INTERVAL_COUNT) ||
                                (now - lastLinesEmitMs >= LINES_SNAPSHOT_INTERVAL_MS)
                            val snapshot: List<SubtitleLine>? = if (shouldEmitLines) {
                                lastLinesEmitMs = now
                                lastLinesEmitCount = doneCount
                                generated.toList()
                            } else {
                                null
                            }
                            updateProgressIfCurrent { p ->
                                val total = p.totalSegments.coerceAtLeast(lastIndex)
                                p.copy(
                                    stageText = "$modelTag 批翻中：已完成 $doneCount / $total 段…",
                                    progress = computeMonotonicProgress(
                                        lastIndex = lastIndex,
                                        totalSegments = total
                                    ),
                                    completedSegments = doneCount,
                                    generatedLines = snapshot ?: p.generatedLines
                                )
                            }
                        }
                    }

                    fun normalizeForDedup(text: String): String =
                        text.replace("\r", "").replace("\n", " ").trim()

                    var channelOpen = true
                    while (channelOpen) {
                        val iterMaxBatches = if (doneCount == 0) 1 else maxParallelBatches
                        val collectedBatches = ArrayList<CollectedBatch>(iterMaxBatches)
                        var curSlots = ArrayList<BatchSlot>(maxLlmLines * 2)
                        var curUniqueTexts = ArrayList<String>(maxLlmLines)
                        var curUniqueMap = HashMap<String, Int>(maxLlmLines * 2)
                        var curUniqueChars = 0

                        fun addChunkToCurrentBatch(chunk: RecognizedChunk) {
                            val ctxSnapshot = generated.takeLast(3)
                            val instant = subtitleEngine.lookupInstantOrCache(
                                transcript = chunk.transcript,
                                settings = offlineSettings,
                                recentContext = ctxSnapshot,
                                preferHighQuality7B = effectiveHq
                            )
                            if (instant != null) {
                                curSlots.add(BatchSlot.Resolved(chunk, instant))
                            } else {
                                val normKey = normalizeForDedup(chunk.transcript)
                                val existingIdx = curUniqueMap[normKey]
                                if (existingIdx != null) {
                                    curSlots.add(BatchSlot.NeedsLlm(chunk, existingIdx))
                                } else {
                                    val uIdx = curUniqueTexts.size
                                    curUniqueTexts.add(chunk.transcript)
                                    curUniqueMap[normKey] = uIdx
                                    curSlots.add(BatchSlot.NeedsLlm(chunk, uIdx))
                                    curUniqueChars += chunk.transcript.length
                                }
                            }
                        }

                        fun currentBatchFull(): Boolean =
                            curUniqueTexts.size >= maxLlmLines ||
                                curUniqueChars >= maxLlmChars ||
                                (curUniqueTexts.isEmpty() && curSlots.size >= 8)

                        // Fill Batch 1 (blocking receive until full or closed)
                        while (!currentBatchFull()) {
                            val chunk = chunkChannel.receiveCatching().getOrNull()
                            if (chunk == null) {
                                channelOpen = false
                                break
                            }
                            addChunkToCurrentBatch(chunk)
                        }
                        if (curSlots.isNotEmpty()) {
                            collectedBatches.add(CollectedBatch(curSlots, curUniqueTexts))
                        }

                        // Opportunistically fill up to (iterMaxBatches - 1) more batches from already-buffered chunks
                        if (channelOpen && collectedBatches.size < iterMaxBatches) {
                            curSlots = ArrayList(maxLlmLines * 2)
                            curUniqueTexts = ArrayList(maxLlmLines)
                            curUniqueMap = HashMap(maxLlmLines * 2)
                            curUniqueChars = 0
                            while (collectedBatches.size < iterMaxBatches) {
                                val res = chunkChannel.tryReceive()
                                if (res.isClosed) {
                                    channelOpen = false
                                    break
                                }
                                val chunk = res.getOrNull() ?: break
                                addChunkToCurrentBatch(chunk)
                                if (currentBatchFull()) {
                                    collectedBatches.add(CollectedBatch(curSlots, curUniqueTexts))
                                    curSlots = ArrayList(maxLlmLines * 2)
                                    curUniqueTexts = ArrayList(maxLlmLines)
                                    curUniqueMap = HashMap(maxLlmLines * 2)
                                    curUniqueChars = 0
                                }
                            }
                            if (curSlots.isNotEmpty() && collectedBatches.size < iterMaxBatches) {
                                collectedBatches.add(CollectedBatch(curSlots, curUniqueTexts))
                            }
                        }

                        if (collectedBatches.isEmpty()) break
                        coroutineContext.ensureActive()

                        val multiLineIndices = ArrayList<Int>(collectedBatches.size)
                        val parallelInputs = ArrayList<List<String>>(collectedBatches.size)
                        for (bIdx in collectedBatches.indices) {
                            val batch = collectedBatches[bIdx]
                            if (batch.uniqueTexts.size >= 2) {
                                multiLineIndices.add(bIdx)
                                parallelInputs.add(batch.uniqueTexts)
                            }
                        }

                        val tBatch = System.currentTimeMillis()
                        val parallelResults: List<List<String?>?> = if (parallelInputs.isNotEmpty()) {
                            val pendingMaxIdx = collectedBatches.last().slots.last().chunk.index
                            updateProgressIfCurrent { p ->
                                val total = p.totalSegments.coerceAtLeast(pendingMaxIdx)
                                p.copy(
                                    stageText = "$modelTag 批翻中：已完成 $doneCount / $total 段…"
                                )
                            }
                            subtitleEngine.translateParallelBatchesOffline(
                                batches = parallelInputs,
                                settings = offlineSettings,
                                preferHighQuality = effectiveHq
                            )
                        } else {
                            emptyList()
                        }
                        coroutineContext.ensureActive()

                        val totalUniqueInParallel = parallelInputs.sumOf { it.size }.coerceAtLeast(1)
                        val perLlmMs = if (parallelInputs.isNotEmpty()) {
                            ((System.currentTimeMillis() - tBatch) / totalUniqueInParallel).coerceAtLeast(1L)
                        } else 1L

                        val batchIndexToParallelPos = HashMap<Int, Int>(multiLineIndices.size * 2)
                        for (pIdx in multiLineIndices.indices) {
                            batchIndexToParallelPos[multiLineIndices[pIdx]] = pIdx
                        }

                        for (bIdx in collectedBatches.indices) {
                            val batch = collectedBatches[bIdx]
                            val pPos = batchIndexToParallelPos[bIdx]
                            val batchOut = if (pPos != null) parallelResults.getOrNull(pPos) else null
                            val resolvedUnique = arrayOfNulls<String>(batch.uniqueTexts.size)
                            val uniqueTransMs = LongArray(batch.uniqueTexts.size)

                            for (uIdx in batch.uniqueTexts.indices) {
                                val srcText = batch.uniqueTexts[uIdx]
                                val hit = batchOut?.getOrNull(uIdx)
                                if (!hit.isNullOrBlank()) {
                                    resolvedUnique[uIdx] = hit
                                    uniqueTransMs[uIdx] = perLlmMs
                                    subtitleEngine.cacheIfEligible(
                                        transcript = srcText,
                                        translated = hit,
                                        settings = offlineSettings,
                                        recentContext = generated.takeLast(3),
                                        preferHighQuality7B = effectiveHq
                                    )
                                } else {
                                    if (pPos != null && batchOut != null) {
                                        Log.w(TAG, "Parallel batch missed unique slot $uIdx (hq=$effectiveHq); falling back to single-line")
                                    }
                                    coroutineContext.ensureActive()
                                    val st = System.currentTimeMillis()
                                    val single = subtitleEngine.translateTextStreamWithQuality(
                                        transcript = srcText,
                                        settings = offlineSettings,
                                        recentContext = generated.takeLast(3),
                                        onPartial = null,
                                        preferHighQuality7B = effectiveHq,
                                        isDraft = false,
                                        isOffline = true
                                    ).first
                                    coroutineContext.ensureActive()
                                    resolvedUnique[uIdx] = single
                                    uniqueTransMs[uIdx] = (System.currentTimeMillis() - st).coerceAtLeast(1L)
                                }
                            }

                            for (slot in batch.slots) {
                                val chunk = slot.chunk
                                val finalText: String
                                val transMs: Long
                                when (slot) {
                                    is BatchSlot.Resolved -> {
                                        finalText = slot.translated
                                        transMs = 0L
                                    }
                                    is BatchSlot.NeedsLlm -> {
                                        finalText = resolvedUnique[slot.uniqueIndex].orEmpty()
                                        transMs = uniqueTransMs[slot.uniqueIndex]
                                    }
                                }
                                generated.add(
                                    SubtitleLine(
                                        id = chunk.index.toLong(),
                                        startMs = chunk.startMs,
                                        endMs = chunk.endMs,
                                        original = chunk.transcript,
                                        translated = finalText.ifBlank { chunk.transcript },
                                        detectedLang = settings.sourceLanguage,
                                        latencyMs = chunk.asrElapsedMs + transMs
                                    )
                                )
                                doneCount++
                            }
                            val lastChunk = batch.slots.last().chunk
                            emitProgress(lastChunk.index, lastChunk.endMs, force = !channelOpen)
                        }
                    }
                }

                producer.await()
                consumer.await()
                completedNormally.set(true)
                cancelWatcher.cancel()
            }

            val normalized = normalizeTimings(generated)
            val doneProgress = advanceProgress(PROCESSOR_PROGRESS_MAX)
            updateProgressIfCurrent {
                it.copy(
                    isRunning = false,
                    stageText = "完成！共生成 ${normalized.size} 条双语字幕",
                    progress = doneProgress,
                    completedSegments = normalized.size,
                    generatedLines = normalized
                )
            }
        } catch (e: CancellationException) {
            Log.w(TAG, "Video subtitle processing cancelled: $uri")
            subtitleEngine.forceCancelTranslation()
            updateProgressIfCurrent { it.copy(isRunning = false, stageText = "已取消") }
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Video subtitle processing failed for $uri", e)
            subtitleEngine.forceCancelTranslation()
            updateProgressIfCurrent {
                it.copy(
                    isRunning = false,
                    stageText = "处理失败",
                    error = e.message ?: "未知错误"
                )
            }
        } finally {
            runCatching { preflightPfd?.close() }.onFailure {
                Log.w(TAG, "Failed to close preflight ParcelFileDescriptor", it)
            }
            if (offlineSessionId != 0L) {
                WarmupCoordinator.onOfflineVideoFinished(context, offlineSessionId)
            }
        }
    }

    private suspend fun streamDecodeAndSegment(
        uri: Uri,
        pfd: ParcelFileDescriptor?,
        vadThreshold: Int,
        vadMode: Int,
        releaseVadOnFinish: Boolean = false,
        onDecodePosition: (curMs: Long, totalDurationMs: Long) -> Unit,
        onSegment: suspend (AudioSegment) -> Unit
    ) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var sileroVad: Vad? = null
        var mimeForLog = "unknown"
        try {
            try {
                if (pfd != null) {
                    extractor.setDataSource(pfd.fileDescriptor)
                } else {
                    extractor.setDataSource(context, uri, null)
                }
            } catch (se: SecurityException) {
                Log.e(TAG, "MediaExtractor SecurityException for $uri", se)
                throw IllegalStateException("无法读取视频权限，请重新选择或分享视频文件", se)
            }
            var audioTrack = -1
            var format: MediaFormat? = null
            var fallbackDurationMs = 0L
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.containsKey(MediaFormat.KEY_DURATION)) {
                    val trackDurMs = (f.getLong(MediaFormat.KEY_DURATION) / 1000L).coerceAtLeast(0L)
                    if (trackDurMs > fallbackDurationMs) fallbackDurationMs = trackDurMs
                }
                val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                if (audioTrack < 0 && mime.startsWith("audio/")) {
                    audioTrack = i
                    format = f
                }
            }
            if (audioTrack < 0 || format == null) {
                Log.w(TAG, "No audio track found in video: $uri (trackCount=${extractor.trackCount})")
                throw IllegalStateException("视频中未检测到音轨")
            }

            val totalDurationMs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                (format.getLong(MediaFormat.KEY_DURATION) / 1000L).coerceAtLeast(0L)
            } else {
                0L
            }.let { if (it > 0L) it else fallbackDurationMs }
            if (totalDurationMs > 0L) {
                onDecodePosition(0L, totalDurationMs)
            }

            extractor.selectTrack(audioTrack)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            mimeForLog = mime
            var srcRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1)
            } else {
                TARGET_RATE
            }
            var srcChannels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            } else {
                1
            }
            var pcmEncoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }

            val dec = MediaCodec.createDecoderByType(mime)
            codec = dec
            dec.configure(format, null, null, 0)
            dec.start()

            sileroVad = PrewarmedVadPool.claimOrCreateOffline(
                context = context,
                vadMode = vadMode.coerceIn(0, 2),
                maxSpeechOverride = 5.5f
            )
            if (sileroVad == null) {
                Log.w(TAG, "Silero VAD unavailable; falling back to energy VAD (threshold=$vadThreshold)")
            }

            val hpf = BiquadHighPassFilter(cutoffHz = 85f, sampleRate = TARGET_RATE)
            val agc = SoftRmsAgc(frameDurationSec = FRAME_SAMPLES.toFloat() / TARGET_RATE)
            var antiAliasLpf: Butterworth4thOrderLowPassFilter? = if (srcRate > TARGET_RATE) {
                Butterworth4thOrderLowPassFilter(cutoffHz = min(ANTI_ALIAS_CUTOFF_HZ, srcRate * 0.45f), sampleRate = srcRate)
            } else {
                null
            }
            val frameF = FloatArray(FRAME_SAMPLES)
            var framePos = 0
            var monoFloatBuf = FloatArray(4096)
            var pcmShortScratch = ShortArray(8192)
            val vadBatchBuf = FloatArray(VAD_BATCH_SAMPLES)
            var vadBatchPos = 0

            val speechBuf = PrimitiveShortBuffer(TARGET_RATE * 6)
            var inSpeech = false
            var silenceMs = 0
            var segStartMs = 0L
            var basePtsMs = -1L
            var totalSamples16k = 0L

            // Drift-corrected PTS timeline mapping for Silero VAD 16kHz sample indices
            val ptsAnchors = ArrayList<PtsAnchor>(128)
            fun recordPtsAnchor(sample16k: Long, ptsMs: Long) {
                val safePts = ptsMs.coerceAtLeast(0L)
                if (ptsAnchors.isEmpty()) {
                    ptsAnchors.add(PtsAnchor(sample16k, safePts))
                    return
                }
                val last = ptsAnchors.last()
                if (sample16k <= last.sample16k) return
                val expectedPts = last.ptsMs + ((sample16k - last.sample16k) * 1000L) / TARGET_RATE
                val driftMs = abs(safePts - expectedPts)
                if (driftMs >= PTS_DRIFT_ANCHOR_MS || (sample16k - last.sample16k) >= TARGET_RATE) {
                    ptsAnchors.add(PtsAnchor(sample16k, safePts))
                }
            }

            fun mapSampleToPtsMs(sample16k: Long): Long {
                if (ptsAnchors.isEmpty()) {
                    return basePtsMs.coerceAtLeast(0L) + (sample16k * 1000L) / TARGET_RATE
                }
                val first = ptsAnchors.first()
                if (sample16k <= first.sample16k) {
                    return (first.ptsMs - ((first.sample16k - sample16k) * 1000L) / TARGET_RATE).coerceAtLeast(0L)
                }
                val last = ptsAnchors.last()
                if (sample16k >= last.sample16k) {
                    return (last.ptsMs + ((sample16k - last.sample16k) * 1000L) / TARGET_RATE).coerceAtLeast(0L)
                }
                var lo = 0
                var hi = ptsAnchors.lastIndex
                while (lo + 1 < hi) {
                    val mid = (lo + hi) ushr 1
                    if (ptsAnchors[mid].sample16k <= sample16k) {
                        lo = mid
                    } else {
                        hi = mid
                    }
                }
                val a = ptsAnchors[lo]
                val b = ptsAnchors[hi]
                val ds = (b.sample16k - a.sample16k).coerceAtLeast(1L)
                val dt = b.ptsMs - a.ptsMs
                return (a.ptsMs + ((sample16k - a.sample16k) * dt) / ds).coerceAtLeast(0L)
            }

            suspend fun drainVadSegments(vad: Vad) {
                while (!vad.empty()) {
                    val seg = vad.front()
                    vad.pop()
                    val raw = seg.samples
                    if (raw.size >= MIN_SEGMENT_MS * SAMPLES_PER_MS) {
                        val startSample = seg.start.toLong()
                        val endSample = startSample + raw.size.toLong()
                        val startMs = mapSampleToPtsMs(startSample)
                        val mappedEndMs = mapSampleToPtsMs(endSample)
                        val fallbackDurMs = (raw.size.toLong() * 1000L) / TARGET_RATE
                        val endMs = if (mappedEndMs > startMs) mappedEndMs else startMs + fallbackDurMs
                        onSegment(
                            AudioSegment(
                                startOffsetMs = startMs,
                                endOffsetMs = endMs,
                                floatSamples = raw
                            )
                        )
                    }
                }
            }

            suspend fun processCompletedFrame(curMs: Long) {
                hpf.processInPlace(frameF, FRAME_SAMPLES)
                agc.processInPlace(frameF, FRAME_SAMPLES)
                totalSamples16k += FRAME_SAMPLES
                recordPtsAnchor(totalSamples16k, curMs)
                onDecodePosition(curMs, totalDurationMs)

                val activeVad = sileroVad
                if (activeVad != null) {
                    System.arraycopy(frameF, 0, vadBatchBuf, vadBatchPos, FRAME_SAMPLES)
                    vadBatchPos += FRAME_SAMPLES
                    if (vadBatchPos == VAD_BATCH_SAMPLES) {
                        activeVad.acceptWaveform(vadBatchBuf)
                        vadBatchPos = 0
                        drainVadSegments(activeVad)
                    }
                } else {
                    // Energy VAD fallback with fixed 3-arg append(src, 0, count)
                    val pcmFrame = ShortArray(FRAME_SAMPLES)
                    var sumSq = 0.0
                    for (k in 0 until FRAME_SAMPLES) {
                        val v = (frameF[k].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                        pcmFrame[k] = v
                        sumSq += v.toDouble() * v.toDouble()
                    }
                    val rms = sqrt(sumSq / FRAME_SAMPLES).toInt()
                    val frameMs = (FRAME_SAMPLES * 1000) / TARGET_RATE

                    if (rms >= vadThreshold) {
                        if (!inSpeech) {
                            inSpeech = true
                            segStartMs = curMs
                        }
                        silenceMs = 0
                        speechBuf.append(pcmFrame, 0, FRAME_SAMPLES)
                        val segDurMs = (speechBuf.size * 1000L) / TARGET_RATE
                        if (segDurMs >= MAX_OFFLINE_SEGMENT_MS) {
                            onSegment(AudioSegment(speechBuf.toShortArray(), segStartMs, curMs))
                            speechBuf.clear()
                            inSpeech = false
                            silenceMs = 0
                        }
                    } else if (inSpeech) {
                        silenceMs += frameMs
                        speechBuf.append(pcmFrame, 0, FRAME_SAMPLES)
                        val segDurMs = (speechBuf.size * 1000L) / TARGET_RATE
                        if (silenceMs >= PAUSE_SPLIT_MS || segDurMs >= MAX_OFFLINE_SEGMENT_MS) {
                            if (segDurMs >= MIN_SEGMENT_MS) {
                                onSegment(AudioSegment(speechBuf.toShortArray(), segStartMs, curMs))
                            }
                            speechBuf.clear()
                            inSpeech = false
                            silenceMs = 0
                        }
                    }
                }
                framePos = 0
            }

            var resampleStep = srcRate.toDouble() / TARGET_RATE.toDouble()
            var resamplePhase = 0.0
            var decimateOffset48k = 0
            var prevSample = 0f
            var hasPrevSample = false
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var consecutiveTryAgainAfterEos = 0

            while (!outputDone) {
                coroutineContext.ensureActive()
                var fedAnyInput = false
                while (!inputDone) {
                    val inIdx = codec!!.dequeueInputBuffer(0L)
                    if (inIdx < 0) break
                    fedAnyInput = true
                    val inBuf = codec!!.getInputBuffer(inIdx)!!
                    val sampleSize = extractor.readSampleData(inBuf, 0)
                    if (sampleSize < 0) {
                        codec!!.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec!!.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }

                var drainedAnyOutput = false
                while (!outputDone) {
                    val timeoutUs = if (!fedAnyInput && !drainedAnyOutput) 1_000L else 0L
                    val outIdx = codec!!.dequeueOutputBuffer(info, timeoutUs)
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (inputDone && !fedAnyInput && !drainedAnyOutput) {
                            consecutiveTryAgainAfterEos++
                            if (consecutiveTryAgainAfterEos >= MAX_EOS_TRY_AGAIN_ATTEMPTS) {
                                Log.w(TAG, "MediaCodec EOS drain hit max try-again attempts ($MAX_EOS_TRY_AGAIN_ATTEMPTS); forcing outputDone")
                                outputDone = true
                            }
                        }
                        break
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        drainedAnyOutput = true
                        consecutiveTryAgainAfterEos = 0
                        val outFmt = codec!!.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            val newRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1)
                            if (newRate != srcRate) {
                                srcRate = newRate
                                resampleStep = srcRate.toDouble() / TARGET_RATE.toDouble()
                                resamplePhase = 0.0
                                decimateOffset48k = 0
                                hasPrevSample = false
                                prevSample = 0f
                                framePos = 0
                                antiAliasLpf = if (srcRate > TARGET_RATE) {
                                    Butterworth4thOrderLowPassFilter(
                                        cutoffHz = min(ANTI_ALIAS_CUTOFF_HZ, srcRate * 0.45f),
                                        sampleRate = srcRate
                                    )
                                } else {
                                    null
                                }
                            }
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    } else if (outIdx >= 0) {
                        drainedAnyOutput = true
                        consecutiveTryAgainAfterEos = 0
                        val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        var bufferPtsMs = 0L
                        var frameCount = 0
                        try {
                            val outBuf = codec!!.getOutputBuffer(outIdx)
                            if (outBuf != null && info.size > 0) {
                                bufferPtsMs = (info.presentationTimeUs / 1000L).coerceAtLeast(0L)
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val slice = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN)

                                frameCount = when (pcmEncoding) {
                                    AudioFormat.ENCODING_PCM_FLOAT -> {
                                        val floatBuf = slice.asFloatBuffer()
                                        val count = floatBuf.remaining() / srcChannels
                                        if (monoFloatBuf.size < count) monoFloatBuf = FloatArray(count)
                                        val invCh = 1f / srcChannels
                                        for (i in 0 until count) {
                                            var sum = 0f
                                            val base = i * srcChannels
                                            for (c in 0 until srcChannels) {
                                                sum += floatBuf.get(base + c)
                                            }
                                            monoFloatBuf[i] = (sum * invCh).coerceIn(-1f, 1f)
                                        }
                                        count
                                    }
                                    AudioFormat.ENCODING_PCM_8BIT -> {
                                        val count = slice.remaining() / srcChannels
                                        if (monoFloatBuf.size < count) monoFloatBuf = FloatArray(count)
                                        val invCh = 1f / srcChannels
                                        for (i in 0 until count) {
                                            var sum = 0f
                                            val base = i * srcChannels
                                            for (c in 0 until srcChannels) {
                                                val u8 = slice.get(base + c).toInt() and 0xFF
                                                sum += (u8 - 128) / 128f
                                            }
                                            monoFloatBuf[i] = (sum * invCh).coerceIn(-1f, 1f)
                                        }
                                        count
                                    }
                                    AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                                        val bytesPerFrame = srcChannels * 3
                                        val count = slice.remaining() / bytesPerFrame
                                        if (monoFloatBuf.size < count) monoFloatBuf = FloatArray(count)
                                        val invCh = 1f / srcChannels
                                        for (i in 0 until count) {
                                            var sum = 0f
                                            val base = i * bytesPerFrame
                                            for (c in 0 until srcChannels) {
                                                val off = base + c * 3
                                                val b0 = slice.get(off).toInt() and 0xFF
                                                val b1 = slice.get(off + 1).toInt() and 0xFF
                                                val b2 = slice.get(off + 2).toInt()
                                                val sample24 = b0 or (b1 shl 8) or (b2 shl 16)
                                                sum += sample24 / 8388608f
                                            }
                                            monoFloatBuf[i] = (sum * invCh).coerceIn(-1f, 1f)
                                        }
                                        count
                                    }
                                    AudioFormat.ENCODING_PCM_32BIT -> {
                                        val intBuf = slice.asIntBuffer()
                                        val count = intBuf.remaining() / srcChannels
                                        if (monoFloatBuf.size < count) monoFloatBuf = FloatArray(count)
                                        val invCh = 1f / srcChannels
                                        for (i in 0 until count) {
                                            var sum = 0f
                                            val base = i * srcChannels
                                            for (c in 0 until srcChannels) {
                                                sum += intBuf.get(base + c) / 2147483648f
                                            }
                                            monoFloatBuf[i] = (sum * invCh).coerceIn(-1f, 1f)
                                        }
                                        count
                                    }
                                    else -> {
                                        val shortBuf = slice.asShortBuffer()
                                        val totalShorts = shortBuf.remaining()
                                        val count = totalShorts / srcChannels
                                        if (count > 0) {
                                            if (pcmShortScratch.size < totalShorts) {
                                                pcmShortScratch = ShortArray(totalShorts)
                                            }
                                            shortBuf.get(pcmShortScratch, 0, totalShorts)
                                            if (monoFloatBuf.size < count) monoFloatBuf = FloatArray(count)
                                            when (srcChannels) {
                                                1 -> {
                                                    val invScale = 1f / 32768f
                                                    for (i in 0 until count) {
                                                        monoFloatBuf[i] = pcmShortScratch[i].toFloat() * invScale
                                                    }
                                                }
                                                2 -> {
                                                    val invScale = 1f / 65536f
                                                    var sIdx = 0
                                                    for (i in 0 until count) {
                                                        monoFloatBuf[i] = (pcmShortScratch[sIdx].toInt() + pcmShortScratch[sIdx + 1].toInt()).toFloat() * invScale
                                                        sIdx += 2
                                                    }
                                                }
                                                else -> {
                                                    val invScale = 1f / (srcChannels * 32768f)
                                                    var sIdx = 0
                                                    for (i in 0 until count) {
                                                        var sum = 0
                                                        for (c in 0 until srcChannels) {
                                                            sum += pcmShortScratch[sIdx++].toInt()
                                                        }
                                                        monoFloatBuf[i] = sum.toFloat() * invScale
                                                    }
                                                }
                                            }
                                        }
                                        count
                                    }
                                }
                            }
                        } finally {
                            codec!!.releaseOutputBuffer(outIdx, false)
                        }

                        if (frameCount > 0) {
                            if (basePtsMs < 0L) {
                                basePtsMs = bufferPtsMs
                                recordPtsAnchor(0L, bufferPtsMs)
                            }
                            val mono = monoFloatBuf
                            antiAliasLpf?.processInPlace(mono, frameCount)

                            if (srcRate == 48000) {
                                var idx = decimateOffset48k
                                while (idx < frameCount) {
                                    frameF[framePos++] = mono[idx]
                                    val sampleIdx = idx
                                    idx += 3
                                    if (framePos == FRAME_SAMPLES) {
                                        val offsetInBufMs = (sampleIdx.toLong() * 1000L) / 48000L
                                        val curMs = (bufferPtsMs + offsetInBufMs).coerceAtLeast(basePtsMs)
                                        processCompletedFrame(curMs)
                                    }
                                }
                                decimateOffset48k = idx - frameCount
                                prevSample = mono[frameCount - 1]
                                hasPrevSample = true
                            } else {
                                var pos = resamplePhase
                                if (!hasPrevSample && pos < 0.0) {
                                    pos = 0.0
                                }
                                val lastIndexD = (frameCount - 1).toDouble()
                                while (pos <= lastIndexD) {
                                    val sampleOut = if (pos < 0.0) {
                                        val frac = (pos + 1.0).toFloat()
                                        prevSample + (mono[0] - prevSample) * frac
                                    } else {
                                        val idx0 = pos.toInt()
                                        val frac = (pos - idx0).toFloat()
                                        val s0 = mono[idx0]
                                        val s1 = if (idx0 + 1 < frameCount) mono[idx0 + 1] else s0
                                        s0 + (s1 - s0) * frac
                                    }
                                    frameF[framePos++] = sampleOut
                                    val samplePosInBuf = pos.coerceAtLeast(0.0)
                                    pos += resampleStep

                                    if (framePos == FRAME_SAMPLES) {
                                        val offsetInBufMs = ((samplePosInBuf * 1000.0) / srcRate.coerceAtLeast(1)).toLong()
                                        val curMs = (bufferPtsMs + offsetInBufMs).coerceAtLeast(basePtsMs)
                                        processCompletedFrame(curMs)
                                    }
                                }
                                prevSample = mono[frameCount - 1]
                                hasPrevSample = true
                                resamplePhase = pos - frameCount.toDouble()
                            }
                        }
                        if (isEos) {
                            outputDone = true
                        }
                    }
                }
            }

            val flushVad = sileroVad
            if (flushVad != null) {
                if (framePos > 0) {
                    for (k in framePos until FRAME_SAMPLES) {
                        frameF[k] = 0f
                    }
                    hpf.processInPlace(frameF, FRAME_SAMPLES)
                    agc.processInPlace(frameF, FRAME_SAMPLES)
                    totalSamples16k += framePos
                    System.arraycopy(frameF, 0, vadBatchBuf, vadBatchPos, FRAME_SAMPLES)
                    vadBatchPos += FRAME_SAMPLES
                    framePos = 0
                }
                if (vadBatchPos > 0) {
                    flushVad.acceptWaveform(vadBatchBuf.copyOf(vadBatchPos))
                    vadBatchPos = 0
                }
                flushVad.flush()
                drainVadSegments(flushVad)
                if (releaseVadOnFinish) {
                    sileroVad = null
                    runCatching { flushVad.release() }.onFailure {
                        Log.w(TAG, "Failed to release Silero VAD after decode in 4B mode", it)
                    }
                }
            } else if (speechBuf.size >= (TARGET_RATE * MIN_SEGMENT_MS / 1000L)) {
                val endMs = mapSampleToPtsMs(totalSamples16k)
                onSegment(AudioSegment(speechBuf.toShortArray(), segStartMs, endMs))
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.e(TAG, "Audio decode/VAD failed (mime=$mimeForLog, uri=$uri)", e)
            throw e
        } finally {
            val remainingVad = sileroVad
            sileroVad = null
            if (remainingVad != null) {
                if (releaseVadOnFinish) {
                    runCatching { remainingVad.release() }.onFailure {
                        Log.w(TAG, "Failed to release Silero VAD in 4B mode", it)
                    }
                } else {
                    runCatching { PrewarmedVadPool.returnOfflineVad(remainingVad) }.onFailure {
                        Log.w(TAG, "Failed to return Silero VAD", it)
                    }
                }
            }
            runCatching { codec?.stop() }.onFailure {
                Log.w(TAG, "Failed to stop MediaCodec", it)
            }
            runCatching { codec?.release() }.onFailure {
                Log.w(TAG, "Failed to release MediaCodec", it)
            }
            runCatching { extractor.release() }.onFailure {
                Log.w(TAG, "Failed to release MediaExtractor", it)
            }
        }
    }

    private fun normalizeTimings(raw: List<SubtitleLine>): List<SubtitleLine> {
        if (raw.isEmpty()) return emptyList()
        val sorted = raw.sortedBy { it.startMs }
        val result = ArrayList<SubtitleLine>(sorted.size)
        for (i in sorted.indices) {
            val cur = sorted[i]
            val originalStart = cur.startMs.coerceAtLeast(0L)
            val maxStart = originalStart + MAX_START_SHIFT_MS
            var start = originalStart

            if (result.isNotEmpty()) {
                val prev = result.last()
                if (start < prev.endMs + MIN_CUE_GAP_MS) {
                    val trimmedPrevEnd = (start - MIN_CUE_GAP_MS).coerceAtLeast(prev.startMs + 400L)
                    if (trimmedPrevEnd < prev.endMs) {
                        result[result.lastIndex] = prev.copy(endMs = trimmedPrevEnd)
                    }
                    val actualPrevEnd = result.last().endMs
                    if (start < actualPrevEnd + MIN_CUE_GAP_MS) {
                        val desiredStart = actualPrevEnd + MIN_CUE_GAP_MS
                        if (desiredStart <= maxStart) {
                            start = desiredStart
                        } else {
                            start = maxStart
                            val cappedPrevEnd = (start - MIN_CUE_GAP_MS).coerceAtLeast(prev.startMs + 100L)
                            if (cappedPrevEnd < actualPrevEnd) {
                                result[result.lastIndex] = result.last().copy(endMs = cappedPrevEnd)
                            }
                        }
                    }
                }
            }

            val nextStart = if (i + 1 < sorted.size) sorted[i + 1].startMs.coerceAtLeast(0L) else Long.MAX_VALUE
            val targetEnd = cur.endMs.coerceAtLeast(start + MIN_CUE_DURATION_MS)
            var end = if (nextStart < Long.MAX_VALUE) {
                targetEnd.coerceAtMost((nextStart - MIN_CUE_GAP_MS).coerceAtLeast(start + 400L))
            } else {
                targetEnd
            }
            if (end - start > MAX_CUE_DURATION_MS) {
                end = start + MAX_CUE_DURATION_MS
            }
            if (end < start + 400L) {
                end = start + 400L
            }
            result.add(cur.copy(startMs = start, endMs = end))
        }
        return result
    }
}
