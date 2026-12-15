package com.subnova.app.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Process
import android.util.Log
import com.k2fsa.sherpa.onnx.Vad
import com.subnova.app.ai.PrewarmedVadPool
import com.subnova.app.data.BundledModelExtractor
import com.subnova.app.model.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

data class AudioSegment(
    val pcm16: ShortArray = ShortArray(0),
    val startOffsetMs: Long,
    val endOffsetMs: Long,
    val isPartial: Boolean = false,
    val utteranceId: Long = 0L,
    val floatSamples: FloatArray? = null
)

/**
 * v7.7 Zero-Copy Float Audio Capture Engine:
 * - Passes FloatArray directly from Silero VAD to SenseVoice (zero Float->Short->Float round-trip!).
 * - Silence fast-skip: bypasses AGC math during dead-silent frames to prevent SM8850 thermal throttling.
 */
class AudioCaptureEngine(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val settingsProvider: () -> AppSettings,
    private val elapsedMsProvider: () -> Long,
    private val onSegmentReady: suspend (AudioSegment) -> Unit,
    private val onError: (String) -> Unit,
    private val shouldEmitPartial: () -> Boolean = { true },
    private val onSilenceWarning: ((String) -> Unit)? = null
) {
    companion object {
        private const val TAG = "AudioCaptureEngine"
        const val SAMPLE_RATE = 16000
        const val SAMPLES_PER_MS = 16
        const val FRAME_SAMPLES = 512 // 32 ms
        const val MIN_SPEECH_MS = 160L
        const val PRE_ROLL_SAMPLES = 300 * SAMPLES_PER_MS
        const val OVERLAP_TAIL_SAMPLES = 220 * SAMPLES_PER_MS
        const val SPECULATIVE_EMIT_SAMPLES = 900 * SAMPLES_PER_MS
        const val MAX_DRAFT_SAMPLES = SAMPLE_RATE * 30
        private const val MAX_READ_ERROR_RETRIES = 3
        private const val ZERO_PCM_WARNING_SAMPLES = SAMPLE_RATE * 5
    }

    private val lifecycleLock = Any()
    @Volatile
    private var audioRecord: AudioRecord? = null
    private var captureJob: Job? = null
    private var captureDispatcher: ExecutorCoroutineDispatcher? = null
    private var activeCaptureCoroutines: Int = 0
    private val recordReleased = AtomicBoolean(false)
    private val activeVadRef = AtomicReference<Vad?>(null)

    private val hpf = BiquadHighPassFilter(cutoffHz = 85f, sampleRate = SAMPLE_RATE)
    private val agc = SoftRmsAgc(frameDurationSec = FRAME_SAMPLES.toFloat() / SAMPLE_RATE)
    private val preRollRing = FloatRingBuffer(PRE_ROLL_SAMPLES)

    @Volatile
    var isPaused: Boolean = false

    @Volatile
    private var requestedVadMode: Int = 1

    fun updateVadMode(mode: Int) {
        requestedVadMode = mode.coerceIn(0, 2)
    }

    @SuppressLint("MissingPermission")
    fun start(scope: CoroutineScope) {
        val prevJob = stopInternal()

        val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "SubNova-AudioCap").apply { isDaemon = true }
        }
        val dispatcher = executor.asCoroutineDispatcher()

        val job = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
            if (prevJob != null) {
                prevJob.cancelAndJoin()
            }
            if (!currentCoroutineContext().isActive) return@launch

            recordReleased.set(false)
            hpf.reset()
            agc.reset()
            preRollRing.clear()

            val initialVadMode = settingsProvider().vadMode.coerceIn(0, 2)
            requestedVadMode = initialVadMode
            val vadFile = File(BundledModelExtractor.subDir(context, "vad"), "silero_vad.onnx")
            val initialVad: Vad? = createSileroVad(vadFile, initialVadMode)
            if (initialVad == null) {
                Log.w(TAG, "Silero VAD unavailable (mode=$initialVadMode, fileExists=${vadFile.exists()}); falling back to energy VAD")
            }
            val vadRef = AtomicReference<Vad?>(initialVad)
            activeVadRef.set(initialVad)

            var createdRecord: AudioRecord? = null

            fun releaseVadOnce() {
                val v = vadRef.getAndSet(null)
                if (v != null) {
                    activeVadRef.compareAndSet(v, null)
                    try { v.release() } catch (e: Exception) { Log.w(TAG, "Failed to release Silero VAD", e) }
                }
            }

            fun releaseRecordOnce(record: AudioRecord) {
                if (recordReleased.compareAndSet(false, true)) {
                    try { record.stop() } catch (e: Exception) { Log.w(TAG, "Failed to stop AudioRecord", e) }
                    try { record.release() } catch (e: Exception) { Log.w(TAG, "Failed to release AudioRecord", e) }
                }
                synchronized(lifecycleLock) {
                    if (audioRecord === record) {
                        audioRecord = null
                    }
                }
            }

            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            try {
                val playbackConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()

                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()

                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(FRAME_SAMPLES * 8)

                val record = AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(minBuf * 2)
                    .setAudioPlaybackCaptureConfig(playbackConfig)
                    .build()
                createdRecord = record

                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    Log.e(TAG, "AudioRecord failed to initialize (state=${record.state}, minBuf=$minBuf)")
                    releaseRecordOnce(record)
                    releaseVadOnce()
                    onError("AudioRecord 初始化失败，请确认录音权限与系统内录可用")
                    return@launch
                }

                val activeForRecording = synchronized(lifecycleLock) {
                    if (isActive) {
                        audioRecord = record
                        true
                    } else {
                        false
                    }
                }
                if (!activeForRecording) {
                    releaseRecordOnce(record)
                    releaseVadOnce()
                    return@launch
                }

                record.startRecording()

                if (initialVad != null) {
                    runSileroVadLoop(record, initialVad, vadRef, vadFile, initialVadMode)
                } else {
                    runEnergyVadLoop(record)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Audio capture failed during creation/start/loop", e)
                onError("启动系统音频捕获失败：${e.message}")
            } finally {
                releaseVadOnce()
                createdRecord?.let { releaseRecordOnce(it) }
            }
        }
        val racedJob: Job?
        synchronized(lifecycleLock) {
            racedJob = captureJob
            captureDispatcher = dispatcher
            captureJob = job
            activeCaptureCoroutines++
            job.invokeOnCompletion {
                synchronized(lifecycleLock) {
                    if (captureJob === job) {
                        captureJob = null
                    }
                    if (captureDispatcher === dispatcher) {
                        captureDispatcher = null
                    }
                    activeCaptureCoroutines = (activeCaptureCoroutines - 1).coerceAtLeast(0)
                }
                try {
                    dispatcher.close()
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to close capture dispatcher", e)
                }
            }
            job.start()
        }
        racedJob?.cancel()
    }

    private data class VadPreset(
        val threshold: Float,
        val minSilence: Float,
        val minSpeech: Float,
        val maxSpeech: Float
    )

    private fun createSileroVad(vadFile: File, vadMode: Int): Vad? {
        return try {
            PrewarmedVadPool.claimOrCreate(context, vadMode).also { vad ->
                if (vad == null) {
                    Log.w(TAG, "createSileroVad returned null (mode=$vadMode, fileExists=${vadFile.exists()})")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create Silero VAD (mode=$vadMode)", e)
            null
        }
    }

    private suspend fun runSileroVadLoop(
        record: AudioRecord,
        initialVad: Vad,
        vadRef: AtomicReference<Vad?>,
        vadFile: File,
        initialVadMode: Int
    ) {
        var vad = initialVad
        var activeVadMode = initialVadMode
        val readBuf = ShortArray(FRAME_SAMPLES)
        val floatFrame = FloatArray(FRAME_SAMPLES)
        val preRollScratch = FloatArray(PRE_ROLL_SAMPLES)
        var draftFloatBuf = FloatArray(SAMPLE_RATE * 6)
        var draftLen = 0
        var wasSpeech = false
        var nextDraftTriggerSamples = PRE_ROLL_SAMPLES + SPECULATIVE_EMIT_SAMPLES
        var utteranceSeq = 1L
        var activeStartMs = 0L
        var consecutiveSilentFrames = 0
        var inSilenceFastSkip = false
        var consecutiveZeroSamples = 0
        var silenceWarningSent = false
        var consecutiveReadErrors = 0
        var wasPaused = false

        try {
            while (currentCoroutineContext().isActive) {
                val desiredMode = requestedVadMode
                if (desiredMode != activeVadMode) {
                    activeVadMode = desiredMode
                    val newVad = createSileroVad(vadFile, desiredMode)
                    if (newVad != null) {
                        val oldVad = vadRef.getAndSet(newVad)
                        activeVadRef.set(newVad)
                        if (oldVad != null) {
                            try { oldVad.release() } catch (e: Exception) { Log.w(TAG, "Failed to release previous Silero VAD on mode switch", e) }
                        }
                        vad = newVad
                        preRollRing.clear()
                        draftLen = 0
                        if (wasSpeech) utteranceSeq++
                        wasSpeech = false
                        nextDraftTriggerSamples = PRE_ROLL_SAMPLES + SPECULATIVE_EMIT_SAMPLES
                    }
                }

                val n = record.read(readBuf, 0, readBuf.size)
                if (n < 0) {
                    if (!currentCoroutineContext().isActive || recordReleased.get()) break
                    consecutiveReadErrors++
                    if (consecutiveReadErrors <= MAX_READ_ERROR_RETRIES) {
                        Log.w(TAG, "AudioRecord.read error code=$n (retry $consecutiveReadErrors/$MAX_READ_ERROR_RETRIES)")
                        delay(100L)
                        continue
                    }
                    Log.e(TAG, "AudioRecord.read failed after $MAX_READ_ERROR_RETRIES retries (code=$n)")
                    onError("音频采集已中断（错误码：$n）")
                    break
                }
                consecutiveReadErrors = 0
                if (n == 0) {
                    delay(10L)
                    continue
                }

                if (isPaused) {
                    if (!wasPaused) {
                        wasPaused = true
                        vad.clear()
                        preRollRing.clear()
                        draftLen = 0
                        if (wasSpeech) utteranceSeq++
                        wasSpeech = false
                        consecutiveSilentFrames = 0
                        inSilenceFastSkip = false
                        consecutiveZeroSamples = 0
                        nextDraftTriggerSamples = PRE_ROLL_SAMPLES + SPECULATIVE_EMIT_SAMPLES
                    }
                    continue
                }
                wasPaused = false

                var peakAbs = 0
                for (i in 0 until n) {
                    val s = readBuf[i].toInt()
                    val a = if (s < 0) -s else s
                    if (a > peakAbs) peakAbs = a
                    floatFrame[i] = s * (1f / 32768f)
                }

                if (peakAbs == 0) {
                    consecutiveZeroSamples += n
                    if (!silenceWarningSent && consecutiveZeroSamples >= ZERO_PCM_WARNING_SAMPLES) {
                        silenceWarningSent = true
                        onSilenceWarning?.invoke("当前应用可能禁止内录或无声音")
                    }
                } else {
                    consecutiveZeroSamples = 0
                    silenceWarningSent = false
                }

                // Thermal guard: skip HPF/AGC & Silero ONNX during sustained dead silence (< -55 dBFS)
                if (peakAbs > 55) {
                    consecutiveSilentFrames = 0
                    inSilenceFastSkip = false
                    hpf.processInPlace(floatFrame, n)
                    agc.processInPlace(floatFrame, n)
                } else {
                    consecutiveSilentFrames++
                    if (consecutiveSilentFrames >= 16 && !wasSpeech && vad.empty()) {
                        if (!inSilenceFastSkip) {
                            inSilenceFastSkip = true
                            hpf.reset()
                            agc.reset()
                        }
                        preRollRing.write(floatFrame, n)
                        continue
                    }
                }

                val samplesForVad = if (n == FRAME_SAMPLES) floatFrame else floatFrame.copyOf(n)
                vad.acceptWaveform(samplesForVad)

                val isSpeechNow = vad.isSpeechDetected()
                if (!wasSpeech && isSpeechNow) {
                    val preCount = preRollRing.copyTo(preRollScratch, 0)
                    if (draftFloatBuf.size < preCount + SAMPLE_RATE * 6) {
                        draftFloatBuf = FloatArray(preCount + SAMPLE_RATE * 6)
                    }
                    System.arraycopy(preRollScratch, 0, draftFloatBuf, 0, preCount)
                    draftLen = preCount
                    activeStartMs = (elapsedMsProvider() - 300L).coerceAtLeast(0L)
                    nextDraftTriggerSamples = preCount + SPECULATIVE_EMIT_SAMPLES
                }

                if (isSpeechNow) {
                    if (draftLen + n > MAX_DRAFT_SAMPLES) {
                        if (draftFloatBuf.size < MAX_DRAFT_SAMPLES) {
                            draftFloatBuf = draftFloatBuf.copyOf(MAX_DRAFT_SAMPLES)
                        }
                        val keep = (MAX_DRAFT_SAMPLES - n).coerceAtLeast(0)
                        if (keep > 0 && draftLen > keep) {
                            System.arraycopy(draftFloatBuf, draftLen - keep, draftFloatBuf, 0, keep)
                        }
                        draftLen = keep
                        nextDraftTriggerSamples = (draftLen + SPECULATIVE_EMIT_SAMPLES).coerceAtMost(MAX_DRAFT_SAMPLES)
                    } else if (draftLen + n > draftFloatBuf.size) {
                        val newSize = (draftFloatBuf.size * 2)
                            .coerceAtMost(MAX_DRAFT_SAMPLES)
                            .coerceAtLeast(draftLen + n)
                        draftFloatBuf = draftFloatBuf.copyOf(newSize)
                    }
                    System.arraycopy(floatFrame, 0, draftFloatBuf, draftLen, n)
                    draftLen += n
                    if (draftLen >= nextDraftTriggerSamples) {
                        nextDraftTriggerSamples += SPECULATIVE_EMIT_SAMPLES
                        if (shouldEmitPartial()) {
                            val draftCopy = draftFloatBuf.copyOf(draftLen)
                            onSegmentReady(
                                AudioSegment(
                                    startOffsetMs = activeStartMs,
                                    endOffsetMs = elapsedMsProvider(),
                                    isPartial = true,
                                    utteranceId = utteranceSeq,
                                    floatSamples = draftCopy
                                )
                            )
                        }
                    }
                } else {
                    preRollRing.write(floatFrame, n)
                }
                wasSpeech = isSpeechNow

                while (!vad.empty()) {
                    val seg = vad.front()
                    vad.pop()
                    draftLen = 0
                    nextDraftTriggerSamples = SPECULATIVE_EMIT_SAMPLES
                    val endMs = elapsedMsProvider()
                    activeStartMs = endMs
                    val raw = seg.samples
                    val thisUtt = utteranceSeq++
                    if (raw.size >= MIN_SPEECH_MS * SAMPLES_PER_MS) {
                        val durMs = (raw.size / SAMPLES_PER_MS).toLong()
                        onSegmentReady(
                            AudioSegment(
                                startOffsetMs = (endMs - durMs).coerceAtLeast(0L),
                                endOffsetMs = endMs,
                                isPartial = false,
                                utteranceId = thisUtt,
                                floatSamples = raw
                            )
                        )
                    }
                }
            }
        } finally {
            val v = vadRef.getAndSet(null)
            if (v != null) {
                activeVadRef.compareAndSet(v, null)
                try { v.release() } catch (e: Exception) { Log.w(TAG, "Failed to release Silero VAD in finally", e) }
            }
        }
    }

    private suspend fun runEnergyVadLoop(record: AudioRecord) {
        val readBuf = ShortArray(FRAME_SAMPLES)
        var utteranceSeq = 1L
        val floatFrame = FloatArray(FRAME_SAMPLES)
        val preRollScratch = FloatArray(PRE_ROLL_SAMPLES)
        val speechBuf = PrimitiveShortBuffer(SAMPLE_RATE * 6)

        var inSpeech = false
        var silenceMs = 0
        var speechStartMs = 0L
        var consecutiveSilentFrames = 0
        var inSilenceFastSkip = false
        var consecutiveZeroSamples = 0
        var silenceWarningSent = false
        var consecutiveReadErrors = 0

        while (currentCoroutineContext().isActive) {
            val n = record.read(readBuf, 0, readBuf.size)
            if (n < 0) {
                if (!currentCoroutineContext().isActive || recordReleased.get()) break
                consecutiveReadErrors++
                if (consecutiveReadErrors <= MAX_READ_ERROR_RETRIES) {
                    Log.w(TAG, "AudioRecord.read error code=$n in energy VAD (retry $consecutiveReadErrors/$MAX_READ_ERROR_RETRIES)")
                    delay(100L)
                    continue
                }
                Log.e(TAG, "AudioRecord.read failed in energy VAD after $MAX_READ_ERROR_RETRIES retries (code=$n)")
                onError("音频采集已中断（错误码：$n）")
                break
            }
            consecutiveReadErrors = 0
            if (n == 0) {
                delay(10L)
                continue
            }

            if (isPaused) {
                speechBuf.clear()
                preRollRing.clear()
                inSpeech = false
                silenceMs = 0
                consecutiveSilentFrames = 0
                inSilenceFastSkip = false
                consecutiveZeroSamples = 0
                continue
            }

            var peakAbs = 0
            for (i in 0 until n) {
                val sv = readBuf[i].toInt()
                val a = if (sv < 0) -sv else sv
                if (a > peakAbs) peakAbs = a
                floatFrame[i] = sv * (1f / 32768f)
            }

            if (peakAbs == 0) {
                consecutiveZeroSamples += n
                if (!silenceWarningSent && consecutiveZeroSamples >= ZERO_PCM_WARNING_SAMPLES) {
                    silenceWarningSent = true
                    onSilenceWarning?.invoke("当前应用可能禁止内录或无声音")
                }
            } else {
                consecutiveZeroSamples = 0
                silenceWarningSent = false
            }

            if (peakAbs > 55) {
                consecutiveSilentFrames = 0
                inSilenceFastSkip = false
                hpf.processInPlace(floatFrame, n)
                agc.processInPlace(floatFrame, n)
            } else {
                consecutiveSilentFrames++
                if (consecutiveSilentFrames >= 16 && !inSpeech && !inSilenceFastSkip) {
                    inSilenceFastSkip = true
                    hpf.reset()
                    agc.reset()
                }
            }

            var sumSq = 0.0
            for (i in 0 until n) {
                val s = (floatFrame[i].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                readBuf[i] = s
                sumSq += s.toDouble() * s.toDouble()
            }
            val rms = kotlin.math.sqrt(sumSq / n).toInt()
            val settings = settingsProvider()
            val isSpeechFrame = rms >= settings.vadThreshold
            val frameMs = (n * 1000) / SAMPLE_RATE

            if (isSpeechFrame) {
                if (!inSpeech) {
                    inSpeech = true
                    silenceMs = 0
                    speechStartMs = (elapsedMsProvider() - 300L).coerceAtLeast(0L)
                    val preCount = preRollRing.copyTo(preRollScratch, 0)
                    for (i in 0 until preCount) {
                        speechBuf.appendSingle((preRollScratch[i].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort())
                    }
                }
                speechBuf.append(readBuf, 0, n)
                silenceMs = 0
            } else if (inSpeech) {
                speechBuf.append(readBuf, 0, n)
                silenceMs += frameMs
            } else {
                preRollRing.write(floatFrame, n)
            }

            val maxSamples = (settings.maxChunkSeconds * SAMPLE_RATE).toInt().coerceAtLeast(SAMPLE_RATE * 2)
            val shouldFlushBySilence = inSpeech && silenceMs >= settings.silenceHoldMs
            val shouldFlushByLength = inSpeech && speechBuf.size >= maxSamples

            if (shouldFlushBySilence || shouldFlushByLength) {
                val durMs = (speechBuf.size / SAMPLES_PER_MS).toLong()
                if (durMs >= MIN_SPEECH_MS) {
                    val out = speechBuf.toShortArray()
                    val endMs = elapsedMsProvider()
                    onSegmentReady(AudioSegment(pcm16 = out, startOffsetMs = speechStartMs, endOffsetMs = endMs, isPartial = false, utteranceId = utteranceSeq++))
                    if (shouldFlushByLength && out.size > OVERLAP_TAIL_SAMPLES) {
                        speechBuf.clear()
                        val tail = out.copyOfRange(out.size - OVERLAP_TAIL_SAMPLES, out.size)
                        speechBuf.append(tail, 0, tail.size)
                        speechStartMs = (endMs - 220L).coerceAtLeast(0L)
                    } else {
                        speechBuf.clear()
                        inSpeech = false
                    }
                } else {
                    speechBuf.clear()
                    inSpeech = false
                }
                silenceMs = 0
            }
        }
    }

    private fun stopInternal(): Job? {
        val job: Job?
        val rec: AudioRecord?
        val disp: ExecutorCoroutineDispatcher?
        val hasRunningCoroutine: Boolean
        synchronized(lifecycleLock) {
            job = captureJob
            captureJob = null
            rec = audioRecord
            audioRecord = null
            disp = captureDispatcher
            captureDispatcher = null
            hasRunningCoroutine = (job != null || activeCaptureCoroutines > 0)
        }
        job?.cancel()
        try { rec?.stop() } catch (e: Exception) { Log.w(TAG, "Failed to stop AudioRecord in stopInternal", e) }
        if (!hasRunningCoroutine) {
            if (rec != null && recordReleased.compareAndSet(false, true)) {
                try { rec.release() } catch (e: Exception) { Log.w(TAG, "Failed to release AudioRecord in stopInternal", e) }
            }
            activeVadRef.getAndSet(null)?.let {
                try { it.release() } catch (e: Exception) { Log.w(TAG, "Failed to release Silero VAD in stopInternal", e) }
            }
            try { disp?.close() } catch (e: Exception) { Log.w(TAG, "Failed to close capture dispatcher in stopInternal", e) }
        }
        return job
    }

    fun stop() {
        stopInternal()
    }
}
