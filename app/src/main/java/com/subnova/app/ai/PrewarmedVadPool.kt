package com.subnova.app.ai

import android.content.Context
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.subnova.app.audio.AudioCaptureEngine
import com.subnova.app.data.BundledModelExtractor
import java.io.File

object PrewarmedVadPool {

    private const val ASSET_VAD_PATH = "models/vad/silero_vad.onnx"

    private data class VadPreset(
        val threshold: Float,
        val minSilence: Float,
        val minSpeech: Float,
        val maxSpeech: Float
    )

    private val lock = Any()
    private var cachedVad: Vad? = null
    private var cachedMode: Int = -1
    private var cachedOfflineVad: Vad? = null
    private var cachedOfflineMode: Int = -1
    private var cachedOfflineMaxSpeech: Float = -1f
    private var lastClaimedOfflineVad: Vad? = null
    private var lastClaimedOfflineMode: Int = -1
    private var lastClaimedOfflineMaxSpeech: Float = -1f
    private var lastClaimedOfflineGen: Long = -1L
    private var releaseGen: Long = 0L
    @Volatile
    private var hasBundledAsset: Boolean? = null

    private fun presetFor(vadMode: Int): VadPreset = when (vadMode.coerceIn(0, 2)) {
        0 -> VadPreset(0.48f, 0.20f, 0.14f, 2.4f) // 快切
        2 -> VadPreset(0.35f, 0.30f, 0.16f, 3.5f) // 轻声
        else -> VadPreset(0.42f, 0.25f, 0.15f, 3.0f) // 标准
    }

    fun hasBundledVadAsset(context: Context): Boolean {
        hasBundledAsset?.let { return it }
        val exists = runCatching {
            context.assets.list("models/vad")?.any { it == "silero_vad.onnx" } == true
        }.getOrDefault(false)
        hasBundledAsset = exists
        return exists
    }

    fun createVad(context: Context, vadMode: Int, maxSpeechOverride: Float? = null): Vad? {
        val p = presetFor(vadMode)
        val effectiveMaxSpeech = maxSpeechOverride ?: p.maxSpeech
        val appCtx = context.applicationContext
        if (hasBundledVadAsset(appCtx)) {
            val fromAsset = runCatching {
                Vad(
                    assetManager = appCtx.assets,
                    config = VadModelConfig(
                        sileroVadModelConfig = SileroVadModelConfig(
                            model = ASSET_VAD_PATH,
                            threshold = p.threshold,
                            minSilenceDuration = p.minSilence,
                            minSpeechDuration = p.minSpeech,
                            windowSize = AudioCaptureEngine.FRAME_SAMPLES,
                            maxSpeechDuration = effectiveMaxSpeech
                        ),
                        sampleRate = AudioCaptureEngine.SAMPLE_RATE,
                        numThreads = 1,
                        provider = "cpu",
                        debug = false
                    )
                )
            }.getOrNull()
            if (fromAsset != null) return fromAsset
        }
        val vadFile = File(BundledModelExtractor.subDir(appCtx, "vad"), "silero_vad.onnx")
        if (!vadFile.exists() || vadFile.length() <= 0L) {
            runCatching { BundledModelExtractor.ensureFolderExtracted(appCtx, "vad") }
        }
        if (!vadFile.exists() || vadFile.length() <= 0L) return null
        return runCatching {
            Vad(
                assetManager = null,
                config = VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = vadFile.absolutePath,
                        threshold = p.threshold,
                        minSilenceDuration = p.minSilence,
                        minSpeechDuration = p.minSpeech,
                        windowSize = AudioCaptureEngine.FRAME_SAMPLES,
                        maxSpeechDuration = effectiveMaxSpeech
                    ),
                    sampleRate = AudioCaptureEngine.SAMPLE_RATE,
                    numThreads = 1,
                    provider = "cpu",
                    debug = false
                )
            )
        }.getOrNull()
    }

    fun prewarm(context: Context, vadMode: Int) {
        val targetMode = vadMode.coerceIn(0, 2)
        val gen = synchronized(lock) {
            if (cachedVad != null && cachedMode == targetMode) return
            releaseGen
        }
        val built = createVad(context, targetMode) ?: return
        synchronized(lock) {
            if (releaseGen != gen || (cachedVad != null && cachedMode == targetMode)) {
                runCatching { built.release() }
                return
            }
            runCatching { cachedVad?.release() }
            cachedVad = built
            cachedMode = targetMode
        }
    }

    fun claimOrCreate(context: Context, vadMode: Int): Vad? {
        val targetMode = vadMode.coerceIn(0, 2)
        synchronized(lock) {
            val existing = cachedVad
            val mode = cachedMode
            if (existing != null) {
                cachedVad = null
                cachedMode = -1
                if (mode == targetMode) return existing
                runCatching { existing.release() }
            }
        }
        return createVad(context, targetMode)
    }

    fun claimOrCreateOffline(
        context: Context,
        vadMode: Int,
        maxSpeechOverride: Float? = 5.5f
    ): Vad? {
        val targetMode = vadMode.coerceIn(0, 2)
        val effectiveMaxSpeech = maxSpeechOverride ?: presetFor(targetMode).maxSpeech
        val claimGen = synchronized(lock) {
            val existing = cachedOfflineVad
            val mode = cachedOfflineMode
            val maxSp = cachedOfflineMaxSpeech
            if (existing != null) {
                cachedOfflineVad = null
                cachedOfflineMode = -1
                cachedOfflineMaxSpeech = -1f
                if (mode == targetMode && maxSp == effectiveMaxSpeech) {
                    lastClaimedOfflineVad = existing
                    lastClaimedOfflineMode = targetMode
                    lastClaimedOfflineMaxSpeech = effectiveMaxSpeech
                    lastClaimedOfflineGen = releaseGen
                    return existing
                }
                runCatching { existing.release() }
            }
            releaseGen
        }
        val created = createVad(context, targetMode, maxSpeechOverride) ?: return null
        synchronized(lock) {
            lastClaimedOfflineVad = created
            lastClaimedOfflineMode = targetMode
            lastClaimedOfflineMaxSpeech = effectiveMaxSpeech
            lastClaimedOfflineGen = claimGen
        }
        return created
    }

    fun returnOfflineVad(vad: Vad?) {
        if (vad == null) return
        val genBeforeReset: Long
        val claimedMode: Int
        val claimedMaxSp: Float
        val shouldKeep = synchronized(lock) {
            genBeforeReset = releaseGen
            claimedMode = lastClaimedOfflineMode
            claimedMaxSp = lastClaimedOfflineMaxSpeech
            cachedOfflineVad == null &&
                vad === lastClaimedOfflineVad &&
                lastClaimedOfflineGen == releaseGen
        }
        if (!shouldKeep) {
            runCatching { vad.release() }
            return
        }
        val resetOk = runCatching { vad.reset() }.isSuccess
        if (!resetOk) {
            synchronized(lock) {
                if (lastClaimedOfflineVad === vad) {
                    lastClaimedOfflineVad = null
                }
            }
            runCatching { vad.release() }
            return
        }
        synchronized(lock) {
            if (releaseGen == genBeforeReset &&
                cachedOfflineVad == null &&
                vad === lastClaimedOfflineVad
            ) {
                cachedOfflineVad = vad
                cachedOfflineMode = claimedMode
                cachedOfflineMaxSpeech = claimedMaxSp
                lastClaimedOfflineVad = null
            } else {
                if (lastClaimedOfflineVad === vad) {
                    lastClaimedOfflineVad = null
                }
                runCatching { vad.release() }
            }
        }
    }

    fun release() {
        synchronized(lock) {
            releaseGen++
            runCatching { cachedVad?.release() }
            cachedVad = null
            cachedMode = -1
            runCatching { cachedOfflineVad?.release() }
            cachedOfflineVad = null
            cachedOfflineMode = -1
            cachedOfflineMaxSpeech = -1f
            lastClaimedOfflineVad = null
            lastClaimedOfflineMode = -1
            lastClaimedOfflineMaxSpeech = -1f
            lastClaimedOfflineGen = -1L
        }
    }
}
