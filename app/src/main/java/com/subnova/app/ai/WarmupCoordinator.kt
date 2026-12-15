package com.subnova.app.ai

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import android.os.SystemClock
import com.subnova.app.data.BundledModelExtractor
import com.subnova.app.data.SettingsStore
import com.subnova.app.model.AppSettings
import com.subnova.app.model.LocalAsrProfile
import com.subnova.app.model.TranslatorBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.coroutines.coroutineContext

sealed interface WarmupState {
    data object Idle : WarmupState
    data object Warming : WarmupState
    data class Ready(val elapsedMs: Long) : WarmupState
    data class Failed(val error: Throwable) : WarmupState
}

object WarmupCoordinator {

    private const val DEFAULT_IDLE_EVICT_MS = 120_000L
    private const val ASR_IDLE_EVICT_MS = 600_000L
    private const val OFFLINE_RETENTION_EVICT_MS = 4 * 60_000L
    private const val HIGH_RAM_KEEP_ASR_BYTES = 10L * 1024L * 1024L * 1024L
    private const val PREFETCH_DEBOUNCE_MS = 15_000L

    private class WarmupEvictedException(message: String) : CancellationException(message)

    private data class LiveKey(
        val language: String,
        val cpuThreads: Int,
        val backend: TranslatorBackend,
        val asrProfile: LocalAsrProfile,
        val vadMode: Int,
        val preferHighQualityLive: Boolean
    )

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()
    private val asrLifecycleLock = ReentrantReadWriteLock()
    private val llmLifecycleLock = ReentrantReadWriteLock()
    private val asrLoadGen = AtomicLong(0L)
    private val llmLoadGen = AtomicLong(0L)

    private val _state = MutableStateFlow<WarmupState>(WarmupState.Idle)
    val state: StateFlow<WarmupState> = _state.asStateFlow()

    private var activeLiveKey: LiveKey? = null
    private var asrJob: Job? = null
    private var llmJob: Job? = null
    private var pendingCancelLlmJob: Job? = null
    private var activeLlmIsHq: Boolean = false
    private var liveWarmupStartNanos: Long = 0L
    private var asrReadyDeferred: CompletableDeferred<Unit>? = null
    private var llmReadyDeferred: CompletableDeferred<Unit>? = null
    private var asrCompletedOk: Boolean = false
    private var llmCompletedOk: Boolean = false
    private var idleEvictJob: Job? = null
    private var asrIdleEvictJob: Job? = null
    private var offlineRetentionJob: Job? = null
    private var prefetchJob: Job? = null
    private var lastPrefetchElapsedMs: Long = 0L
    private var hasRequestedLiveWarmup: Boolean = false

    private var evictionGen: Long = 0L
    private var offlineSessionGen: Long = 0L
    @Volatile private var appContext: Context? = null
    @Volatile private var lastEngine: SubtitleEngine? = null
    @Volatile private var evictedOrCancelled = false
    @Volatile private var appInForeground = false
    @Volatile private var liveServiceActive = false
    @Volatile private var offlineVideoActive = false
    @Volatile private var offlineModelRetained = false
    @Volatile private var activeExtractListener: ((String) -> Unit)? = null

    private fun liveKeyFor(settings: AppSettings): LiveKey =
        LiveKey(
            language = settings.sourceLanguage,
            cpuThreads = settings.cpuThreads.coerceIn(2, 8),
            backend = settings.translatorBackend,
            asrProfile = settings.localAsrProfile,
            vadMode = settings.vadMode.coerceIn(0, 2),
            preferHighQualityLive = settings.preferHighQualityLive
        )

    private fun getOrTrackEngine(appCtx: Context): SubtitleEngine {
        appContext = appCtx
        return SubtitleEngineHolder.get(appCtx).also { lastEngine = it }
    }

    fun isAsrReady(settings: AppSettings): Boolean = synchronized(stateLock) {
        val key = liveKeyFor(settings)
        val def = asrReadyDeferred
        activeLiveKey == key && def != null && asrCompletedOk && !def.isCancelled
    }

    fun isLlmReady(settings: AppSettings): Boolean = synchronized(stateLock) {
        val key = liveKeyFor(settings)
        val def = llmReadyDeferred
        activeLiveKey == key && def != null && llmCompletedOk && !def.isCancelled && _state.value is WarmupState.Ready
    }

    fun isLiveReady(settings: AppSettings): Boolean = isAsrReady(settings) && isLlmReady(settings)

    /** Idempotent non-blocking trigger called from MainActivity when on Tab 0. */
    fun triggerLiveWarmup(context: Context, settingsOverride: AppSettings? = null) {
        val appCtx = context.applicationContext
        appContext = appCtx
        val settings = settingsOverride ?: SettingsStore(appCtx).load()
        synchronized(stateLock) {
            if (offlineVideoActive) return
            hasRequestedLiveWarmup = true
            offlineModelRetained = false
            offlineRetentionJob?.cancel()
            offlineRetentionJob = null
            idleEvictJob?.cancel()
            idleEvictJob = null
            asrIdleEvictJob?.cancel()
            asrIdleEvictJob = null
        }
        ensureLiveJobStarted(appCtx, settings)
    }

    /**
     * Phase 1: Suspends until Silero VAD + SenseVoice ASR are resident (~0.8-1.2s cold, <1ms warm).
     * Allows live capture and 0ms fast-table translations to start immediately while Sakura-1.5B finishes in parallel.
     */
    suspend fun awaitAsrReady(
        context: Context,
        settings: AppSettings,
        onExtracting: ((String) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        appContext = appCtx
        while (true) {
            val startEvictGen = synchronized(stateLock) { evictionGen }
            val (asrDef, _) = ensureLiveJobStarted(appCtx, settings, onExtracting)
            try {
                asrDef.await()
                return
            } catch (ce: CancellationException) {
                val wasEvicted = ce is WarmupEvictedException ||
                    synchronized(stateLock) { evictedOrCancelled || evictionGen != startEvictGen }
                if (!coroutineContext.isActive || wasEvicted || offlineVideoActive) throw ce
            }
        }
    }

    /**
     * Phase 1 + Phase 2: Suspends until Silero VAD + SenseVoice + Sakura-1.5B are all resident.
     * Returns in <1ms if eager prewarm already completed; joins seamlessly if mid-flight.
     */
    suspend fun awaitLiveReady(
        context: Context,
        settings: AppSettings,
        onExtracting: ((String) -> Unit)? = null,
        allowDuringOffline: Boolean = false
    ) {
        val appCtx = context.applicationContext
        appContext = appCtx
        while (true) {
            val startEvictGen = synchronized(stateLock) { evictionGen }
            val (asrDef, llmDef) = ensureLiveJobStarted(appCtx, settings, onExtracting, allowDuringOffline = allowDuringOffline)
            try {
                asrDef.await()
                llmDef.await()
                return
            } catch (ce: CancellationException) {
                val wasEvicted = ce is WarmupEvictedException ||
                    synchronized(stateLock) { evictedOrCancelled || evictionGen != startEvictGen }
                if (!coroutineContext.isActive || wasEvicted || (!allowDuringOffline && offlineVideoActive)) throw ce
                // Superseded by a newer live warmup job; rejoin the replacement job
            }
        }
    }

    fun onLiveSettingsChanged(context: Context, updated: AppSettings) {
        val appCtx = context.applicationContext
        appContext = appCtx
        if (offlineVideoActive) return
        appScope.launch {
            PrewarmedVadPool.prewarm(appCtx, updated.vadMode)
            triggerLiveWarmup(appCtx, updated)
        }
    }

    /**
     * Returns true when device total RAM is >= 10GB (e.g., 12GB/16GB/24GB SM8850),
     * where SenseVoice ASR + Silero VAD can stay resident alongside the 4B LLM.
     */
    fun isHighRamDevice(context: Context): Boolean {
        val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return false
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        return memInfo.totalMem >= HIGH_RAM_KEEP_ASR_BYTES
    }

    /**
     * Lightweight, non-blocking Linux page-cache prefetch (`posix_fadvise(POSIX_FADV_WILLNEED)`)
     * for the offline 4B (or fallback 1.5B) GGUF model file. Allocates no model heap memory and
     * acquires no llama mutex; debounced so repeated tab switches or picker opens are safe.
     */
    fun prefetchOfflineLlmFile(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        val nowMs = SystemClock.elapsedRealtime()
        synchronized(stateLock) {
            if (offlineVideoActive) return
            if (prefetchJob?.isActive == true) return
            if (lastPrefetchElapsedMs > 0L && (nowMs - lastPrefetchElapsedMs) < PREFETCH_DEBOUNCE_MS) {
                return
            }
            lastPrefetchElapsedMs = nowMs
            prefetchJob = appScope.launch(Dispatchers.IO) {
                if (!NativeLlamaTranslator.isNativeLibraryLoaded) return@launch
                val prevPrio = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                try {
                    val hqDir = BundledModelExtractor.existingSubDir(appCtx, "translator-hq")
                    val targetFile = hqDir?.listFiles().orEmpty().firstOrNull {
                        it.isFile && it.name.lowercase().endsWith(".gguf") && it.length() > 1024 * 1024
                    } ?: BundledModelExtractor.existingSubDir(appCtx, "translator")?.listFiles().orEmpty().firstOrNull {
                        it.isFile && it.name.lowercase().endsWith(".gguf") && it.length() > 1024 * 1024
                    }
                    val path = targetFile?.absolutePath ?: return@launch
                    NativeLlamaTranslator.prefetchModelFile(path)
                } finally {
                    if (prevPrio != null) {
                        runCatching { Process.setThreadPriority(prevPrio) }
                    }
                }
            }
        }
    }

    /**
     * Immediately acquires an offline video session at T=0 without blocking on ASR or LLM loads,
     * cancelling any incompatible in-flight live LLM warmup asynchronously so ASR and 4B LLM can
     * load truly in parallel. Caller MUST pair with `onOfflineVideoFinished(context, sessionId)`.
     */
    fun beginOfflineSession(
        context: Context,
        settings: AppSettings,
        useHighQuality: Boolean = false
    ): Long {
        val appCtx = context.applicationContext
        val effectiveHq = useHighQuality && BundledModelExtractor.hasBundledOrExtractedHqTranslator(appCtx)
        val engine = getOrTrackEngine(appCtx)

        var sessionId = 0L
        var shouldCancelPendingLlmInit = false
        synchronized(stateLock) {
            offlineVideoActive = true
            offlineModelRetained = true
            sessionId = ++offlineSessionGen
            offlineRetentionJob?.cancel()
            offlineRetentionJob = null
            idleEvictJob?.cancel()
            idleEvictJob = null
            asrIdleEvictJob?.cancel()
            asrIdleEvictJob = null
            prefetchJob?.cancel()
            prefetchJob = null

            val oldLlm = llmJob
            val willNotReuseLiveLlm = effectiveHq ||
                activeLlmIsHq ||
                settings.translatorBackend != TranslatorBackend.BUILTIN_SAKURA_JNI
            if (oldLlm?.isActive == true && willNotReuseLiveLlm) {
                llmJob = null
                pendingCancelLlmJob = oldLlm
                evictionGen++
                evictedOrCancelled = true
                llmLoadGen.incrementAndGet()
                val preemptCause = WarmupEvictedException("Preempted by offline video")
                llmReadyDeferred?.cancel(preemptCause)
                llmReadyDeferred = null
                llmCompletedOk = false
                activeLiveKey = null
                activeExtractListener = null
                _state.value = WarmupState.Idle
                oldLlm.cancel(preemptCause)
                shouldCancelPendingLlmInit = true
            }
        }
        if (shouldCancelPendingLlmInit) {
            engine.nativeLlama.cancelPendingInit()
        }
        return sessionId
    }

    /**
     * Loads SenseVoice offline ASR for an already-acquired offline session (safe to run concurrently
     * at T=0 alongside `ensureOfflineLlmReady`).
     */
    suspend fun ensureOfflineAsrReady(
        context: Context,
        settings: AppSettings,
        sessionId: Long,
        onStageText: (String) -> Unit
    ) {
        val appCtx = context.applicationContext
        val engine = getOrTrackEngine(appCtx)
        ensureOfflineSessionActive(sessionId)

        val asrJobToJoin: Job? = synchronized(stateLock) {
            if (sessionId != offlineSessionGen || !offlineVideoActive) {
                throw CancellationException("Offline session $sessionId superseded")
            }
            asrJob?.takeIf { it.isActive }
        }
        asrJobToJoin?.join()
        ensureOfflineSessionActive(sessionId)

        onStageText("正在准备语音识别引擎…")
        withContext(Dispatchers.IO) {
            val readLock = asrLifecycleLock.readLock()
            readLock.lock()
            try {
                ensureOfflineSessionActive(sessionId)
                withDisplayPriority {
                    engine.localAsr.ensureLoaded(settings, preferHighQualityAsr = false)
                }
            } finally {
                readLock.unlock()
            }
        }
    }

    /**
     * Marks offline video active, cancels incompatible in-flight live LLM warmup asynchronously
     * (without blocking), and ONLY joins in-flight ASR warmup so MediaCodec + SenseVoice start immediately.
     */
    suspend fun prepareOfflineAsrOnly(
        context: Context,
        settings: AppSettings,
        useHighQuality: Boolean = false,
        onStageText: (String) -> Unit
    ): Long {
        val sessionId = beginOfflineSession(context, settings, useHighQuality)
        try {
            ensureOfflineAsrReady(context, settings, sessionId, onStageText)
            return sessionId
        } catch (t: Throwable) {
            synchronized(stateLock) {
                if (sessionId == offlineSessionGen) {
                    offlineVideoActive = false
                    offlineModelRetained = false
                }
            }
            throw t
        }
    }

    private suspend fun ensureOfflineSessionActive(sessionId: Long) {
        coroutineContext.ensureActive()
        val isCurrent = synchronized(stateLock) {
            sessionId == offlineSessionGen && offlineVideoActive
        }
        if (!isCurrent) {
            throw CancellationException("Offline session $sessionId superseded")
        }
    }

    /**
     * Extracts & loads 1.5B or 4B GGUF for offline video translation inside the Consumer coroutine
     * in parallel with MediaCodec + Silero VAD + SenseVoice ASR.
     */
    suspend fun ensureOfflineLlmReady(
        context: Context,
        settings: AppSettings,
        useHighQuality: Boolean,
        sessionId: Long,
        onStageText: (String) -> Unit
    ) {
        val appCtx = context.applicationContext
        val effectiveHq = useHighQuality && BundledModelExtractor.hasBundledOrExtractedHqTranslator(appCtx)
        val engine = getOrTrackEngine(appCtx)
        if (settings.translatorBackend != TranslatorBackend.BUILTIN_SAKURA_JNI ||
            !NativeLlamaTranslator.isNativeLibraryLoaded
        ) {
            return
        }
        ensureOfflineSessionActive(sessionId)

        var pendingJobToJoin: Job? = null
        var liveLlmJobToJoin: Job? = null
        var needCancelPendingInit = false
        var reusableLiveLlm = false

        synchronized(stateLock) {
            if (sessionId != offlineSessionGen || !offlineVideoActive) {
                throw CancellationException("Offline session $sessionId superseded")
            }
            val oldPending = pendingCancelLlmJob
            if (oldPending?.isActive == true) {
                pendingJobToJoin = oldPending
                needCancelPendingInit = true
            }
            pendingCancelLlmJob = null

            val runningLiveLlm = llmJob
            if (runningLiveLlm?.isActive == true) {
                if (effectiveHq || activeLlmIsHq) {
                    // 4B offline (or mismatched live 4B): abort in-flight live init in ~50ms and join before loading.
                    llmJob = null
                    evictionGen++
                    evictedOrCancelled = true
                    llmLoadGen.incrementAndGet()
                    val preemptCause = WarmupEvictedException("Replaced by offline LLM")
                    llmReadyDeferred?.cancel(preemptCause)
                    llmReadyDeferred = null
                    llmCompletedOk = false
                    activeLiveKey = null
                    activeExtractListener = null
                    _state.value = WarmupState.Idle
                    runningLiveLlm.cancel(preemptCause)
                    liveLlmJobToJoin = runningLiveLlm
                    needCancelPendingInit = true
                } else {
                    // 1.5B offline while live 1.5B warmup is in-flight: join it cleanly so ensureLoaded
                    // can fast-reconfigure via nativeReconfigureContext without racing.
                    activeExtractListener = onStageText
                    liveLlmJobToJoin = runningLiveLlm
                    reusableLiveLlm = true
                }
            } else {
                llmCompletedOk = false
                llmReadyDeferred?.cancel(WarmupEvictedException("Replaced by offline LLM"))
                llmReadyDeferred = null
                activeLiveKey = null
                if (_state.value is WarmupState.Ready) {
                    _state.value = WarmupState.Idle
                }
            }
        }

        if (needCancelPendingInit) {
            engine.nativeLlama.cancelPendingInit()
        }
        pendingJobToJoin?.join()
        liveLlmJobToJoin?.join()

        if (reusableLiveLlm) {
            synchronized(stateLock) {
                if (sessionId != offlineSessionGen || !offlineVideoActive) {
                    throw CancellationException("Offline session $sessionId superseded")
                }
                if (llmJob === liveLlmJobToJoin) {
                    llmJob = null
                }
                llmCompletedOk = false
                llmReadyDeferred?.cancel(WarmupEvictedException("Replaced by offline LLM"))
                llmReadyDeferred = null
                activeLiveKey = null
                activeExtractListener = null
                if (_state.value is WarmupState.Ready) {
                    _state.value = WarmupState.Idle
                }
            }
        }

        ensureOfflineSessionActive(sessionId)
        withContext(Dispatchers.IO) {
            if (effectiveHq) {
                BundledModelExtractor.ensureHqExtracted(appCtx, onStageText)
            } else {
                BundledModelExtractor.ensureTranslatorExtracted(appCtx, onStageText)
            }
            ensureOfflineSessionActive(sessionId)
            val readLock = llmLifecycleLock.readLock()
            readLock.lock()
            try {
                ensureOfflineSessionActive(sessionId)
                onStageText("正在加载 ${if (effectiveHq) "4B" else "1.5B"} 翻译引擎…")
                withDisplayPriority {
                    engine.nativeLlama.ensureLoaded(
                        threads = settings.cpuThreads.coerceIn(2, 8),
                        preferHighQuality = effectiveHq,
                        isOffline = true
                    )
                }
            } finally {
                readLock.unlock()
            }
        }
    }

    /**
     * Releases SenseVoice ASR + Silero VAD (~300MB native RSS) immediately after offline audio decode
     * finishes in 4B mode on low-RAM devices (< 10GB), while keeping the 4B LLM resident for translation.
     * On high-RAM devices (>= 10GB, e.g. 12GB/16GB/24GB), keeps SenseVoice resident to avoid cold reloads.
     */
    fun releaseAsrFor4bMemory(context: Context, engine: SubtitleEngine) {
        lastEngine = engine
        if (isHighRamDevice(context)) {
            return
        }
        synchronized(stateLock) {
            asrLoadGen.incrementAndGet()
            val cause = WarmupEvictedException("ASR released for 4B offline memory")
            asrJob?.cancel(cause)
            asrJob = null
            asrReadyDeferred?.cancel(cause)
            asrReadyDeferred = null
            asrCompletedOk = false
            activeLiveKey = null
            if (_state.value is WarmupState.Ready) {
                _state.value = WarmupState.Idle
            }
        }
        val writeLock = asrLifecycleLock.writeLock()
        writeLock.lock()
        try {
            runCatching { engine.localAsr.release() }
            runCatching { PrewarmedVadPool.release() }
        } finally {
            writeLock.unlock()
        }
    }

    suspend fun prepareOfflineVideo(
        context: Context,
        settings: AppSettings,
        useHighQuality: Boolean,
        onStageText: (String) -> Unit
    ) {
        val appCtx = context.applicationContext
        val hasHq = BundledModelExtractor.hasBundledOrExtractedHqTranslator(appCtx)
        val effectiveHq = useHighQuality && hasHq
        val effectiveLiveHq = settings.preferHighQualityLive && hasHq
        val engine = getOrTrackEngine(appCtx)

        var canReuseLive = false
        var asrJobToJoin: Job? = null
        var llmJobToJoin: Job? = null
        var pendingLlmToJoin: Job? = null
        synchronized(stateLock) {
            offlineVideoActive = true
            offlineModelRetained = true
            offlineRetentionJob?.cancel()
            offlineRetentionJob = null
            idleEvictJob?.cancel()
            idleEvictJob = null
            asrIdleEvictJob?.cancel()
            asrIdleEvictJob = null
            canReuseLive = !effectiveHq &&
                !effectiveLiveHq &&
                !(activeLiveKey != null && activeLlmIsHq)
            if (!canReuseLive) {
                val oldAsr = asrJob
                val oldLlm = llmJob
                val oldPending = pendingCancelLlmJob
                asrJob = null
                llmJob = null
                pendingCancelLlmJob = null
                evictionGen++
                evictedOrCancelled = true
                asrLoadGen.incrementAndGet()
                llmLoadGen.incrementAndGet()
                val preemptCause = WarmupEvictedException(
                    if (effectiveHq) "Preempted by offline HQ video" else "Preempted by offline 1.5B video"
                )
                asrReadyDeferred?.cancel(preemptCause)
                asrReadyDeferred = null
                llmReadyDeferred?.cancel(preemptCause)
                llmReadyDeferred = null
                asrCompletedOk = false
                llmCompletedOk = false
                activeLiveKey = null
                activeExtractListener = null
                _state.value = WarmupState.Idle
                oldAsr?.cancel(preemptCause)
                oldLlm?.cancel(preemptCause)
                oldPending?.cancel(preemptCause)
                asrJobToJoin = oldAsr
                llmJobToJoin = oldLlm
                pendingLlmToJoin = oldPending
            }
        }
        try {
            if (!canReuseLive) {
                engine.forceCancelTranslation()
                engine.nativeLlama.cancelPendingInit()
            }
            asrJobToJoin?.join()
            llmJobToJoin?.join()
            pendingLlmToJoin?.join()

            if (canReuseLive) {
                val offlineFastSettings = settings.copy(preferHighQualityLive = false)
                awaitLiveReady(appCtx, offlineFastSettings, onExtracting = onStageText, allowDuringOffline = true)
                if (settings.translatorBackend == TranslatorBackend.BUILTIN_SAKURA_JNI &&
                    NativeLlamaTranslator.isNativeLibraryLoaded
                ) {
                    val readLock = llmLifecycleLock.readLock()
                    readLock.lock()
                    try {
                        if (engine.nativeLlama.findBundledGguf(preferHighQuality = false) != null) {
                            onStageText("正在加载 1.5B 翻译引擎…")
                            engine.nativeLlama.ensureLoaded(settings.cpuThreads.coerceIn(2, 8), preferHighQuality = false, isOffline = true)
                        }
                    } finally {
                        readLock.unlock()
                    }
                }
                return
            }

            coroutineScope {
                val offlineAsrTask = async(Dispatchers.IO) {
                    val readLock = asrLifecycleLock.readLock()
                    readLock.lock()
                    try {
                        engine.localAsr.ensureLoaded(settings, preferHighQualityAsr = false)
                    } finally {
                        readLock.unlock()
                    }
                }
                val offlineLlmTask = async(Dispatchers.IO) {
                    if (settings.translatorBackend == TranslatorBackend.BUILTIN_SAKURA_JNI &&
                        NativeLlamaTranslator.isNativeLibraryLoaded
                    ) {
                        if (effectiveHq) {
                            BundledModelExtractor.ensureHqExtracted(appCtx, onStageText)
                        } else {
                            BundledModelExtractor.ensureTranslatorExtracted(appCtx, onStageText)
                        }
                        val readLock = llmLifecycleLock.readLock()
                        readLock.lock()
                        try {
                            onStageText("正在加载 ${if (effectiveHq) "4B" else "1.5B"} 翻译引擎…")
                            engine.nativeLlama.ensureLoaded(
                                settings.cpuThreads.coerceIn(2, 8),
                                preferHighQuality = effectiveHq,
                                isOffline = true
                            )
                        } finally {
                            readLock.unlock()
                        }
                    }
                }
                offlineAsrTask.await()
                offlineLlmTask.await()
            }
        } catch (t: Throwable) {
            synchronized(stateLock) {
                offlineVideoActive = false
                offlineModelRetained = false
            }
            throw t
        }
    }

    fun onOfflineVideoFinished(context: Context, sessionId: Long? = null) {
        val appCtx = context.applicationContext
        appContext = appCtx
        synchronized(stateLock) {
            if (sessionId != null && sessionId != offlineSessionGen) {
                return
            }
            offlineVideoActive = false
            offlineModelRetained = true
            idleEvictJob?.cancel()
            idleEvictJob = null
            asrIdleEvictJob?.cancel()
            asrIdleEvictJob = null
            offlineRetentionJob?.cancel()
            offlineRetentionJob = appScope.launch {
                delay(OFFLINE_RETENTION_EVICT_MS)
                val shouldSwitchToLive: Boolean
                val shouldRelease: Boolean
                synchronized(stateLock) {
                    if (offlineVideoActive || liveServiceActive || !offlineModelRetained) {
                        return@launch
                    }
                    offlineModelRetained = false
                    shouldSwitchToLive = appInForeground && hasRequestedLiveWarmup
                    shouldRelease = !appInForeground
                }
                if (shouldSwitchToLive) {
                    triggerLiveWarmup(appCtx)
                } else if (shouldRelease) {
                    releaseLlmIfIdle()
                }
            }
        }
    }

    fun setLiveServiceActive(active: Boolean, context: Context? = null) {
        if (context != null) {
            appContext = context.applicationContext
        }
        synchronized(stateLock) {
            liveServiceActive = active
            if (active) {
                offlineModelRetained = false
                offlineRetentionJob?.cancel()
                offlineRetentionJob = null
                idleEvictJob?.cancel()
                idleEvictJob = null
                asrIdleEvictJob?.cancel()
                asrIdleEvictJob = null
            }
        }
        if (!active) {
            if (appInForeground && context != null) {
                val appCtx = context.applicationContext
                appScope.launch { PrewarmedVadPool.prewarm(appCtx, SettingsStore(appCtx).load().vadMode) }
            } else {
                scheduleIdleEviction(DEFAULT_IDLE_EVICT_MS)
            }
        }
    }

    fun onAppForegrounded(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        val shouldRewarm = synchronized(stateLock) {
            appInForeground = true
            idleEvictJob?.cancel()
            idleEvictJob = null
            asrIdleEvictJob?.cancel()
            asrIdleEvictJob = null
            hasRequestedLiveWarmup && !offlineVideoActive && !offlineModelRetained
        }
        if (shouldRewarm) {
            triggerLiveWarmup(appCtx)
        }
    }

    fun onAppBackgrounded() {
        synchronized(stateLock) {
            appInForeground = false
        }
        scheduleIdleEviction(DEFAULT_IDLE_EVICT_MS)
    }

    fun scheduleIdleEviction(delayMs: Long) {
        synchronized(stateLock) {
            if (appInForeground || liveServiceActive || offlineVideoActive) return
            idleEvictJob?.cancel()
            idleEvictJob = appScope.launch {
                delay(delayMs)
                releaseLlmIfIdle()
            }
            if (asrIdleEvictJob?.isActive != true) {
                asrIdleEvictJob = appScope.launch {
                    delay(ASR_IDLE_EVICT_MS)
                    releaseIfIdle()
                }
            }
        }
    }

    /**
     * Tier-1 background eviction (120s): releases ONLY the multi-GB LLM while keeping the 239MB
     * SenseVoice ASR + Silero VAD resident for instant resume, and ensures the 10-minute Tier-2
     * ASR/VAD eviction timer is armed.
     */
    fun releaseLlmIfIdle() {
        val oldLlmJob: Job?
        val oldPendingLlmJob: Job?
        val releaseLlmGen: Long
        val shouldRelease = synchronized(stateLock) {
            if (appInForeground || liveServiceActive || offlineVideoActive) {
                oldLlmJob = null
                oldPendingLlmJob = null
                releaseLlmGen = -1L
                false
            } else {
                offlineModelRetained = false
                offlineRetentionJob?.cancel()
                offlineRetentionJob = null
                evictionGen++
                evictedOrCancelled = true
                releaseLlmGen = llmLoadGen.incrementAndGet()
                val evictCause = WarmupEvictedException("LLM evicted due to background idle")
                oldLlmJob = llmJob
                llmJob?.cancel(evictCause)
                llmJob = null
                oldPendingLlmJob = pendingCancelLlmJob
                pendingCancelLlmJob?.cancel(evictCause)
                pendingCancelLlmJob = null
                llmReadyDeferred?.cancel(evictCause)
                llmReadyDeferred = null
                llmCompletedOk = false
                activeLiveKey = null
                activeExtractListener = null
                if (_state.value is WarmupState.Ready || _state.value is WarmupState.Warming) {
                    _state.value = WarmupState.Idle
                }
                if (asrIdleEvictJob?.isActive != true) {
                    asrIdleEvictJob = appScope.launch {
                        delay(ASR_IDLE_EVICT_MS)
                        releaseIfIdle()
                    }
                }
                true
            }
        }
        if (shouldRelease) {
            appScope.launch {
                val engine = lastEngine ?: appContext?.let { SubtitleEngineHolder.get(it) }
                if (oldLlmJob?.isActive == true || oldPendingLlmJob?.isActive == true) {
                    runCatching { engine?.nativeLlama?.cancelPendingInit() }
                }
                runCatching { oldLlmJob?.join() }
                runCatching { oldPendingLlmJob?.join() }
                val writeLock = llmLifecycleLock.writeLock()
                writeLock.lock()
                try {
                    val stillIdle = synchronized(stateLock) {
                        llmLoadGen.get() == releaseLlmGen &&
                            !appInForeground && !liveServiceActive && !offlineVideoActive &&
                            llmJob == null
                    }
                    if (stillIdle) {
                        runCatching { engine?.nativeLlama?.release() }
                    }
                } finally {
                    writeLock.unlock()
                }
            }
        }
    }

    /**
     * Tier-2 background eviction (10m): releases LLM + SenseVoice ASR + Silero VAD when completely idle in background.
     */
    fun releaseIfIdle() {
        releaseAllInternal(requireBackground = true, reason = "Warmup evicted due to background idle")
    }

    /**
     * Immediate full release under OS memory pressure (onLowMemory / TRIM_MEMORY_RUNNING_CRITICAL+):
     * releases LLM + SenseVoice ASR + Silero VAD even if app is foregrounded, as long as no live
     * capture or offline video processing is actively running.
     */
    fun releaseAllOnMemoryPressure() {
        releaseAllInternal(requireBackground = false, reason = "Warmup evicted due to memory pressure")
    }

    private fun releaseAllInternal(requireBackground: Boolean, reason: String) {
        val oldAsrJob: Job?
        val oldLlmJob: Job?
        val oldPendingLlmJob: Job?
        val releaseAsrGen: Long
        val releaseLlmGen: Long
        val shouldRelease = synchronized(stateLock) {
            if ((requireBackground && appInForeground) || liveServiceActive || offlineVideoActive) {
                oldAsrJob = null
                oldLlmJob = null
                oldPendingLlmJob = null
                releaseAsrGen = -1L
                releaseLlmGen = -1L
                false
            } else {
                offlineModelRetained = false
                offlineRetentionJob?.cancel()
                offlineRetentionJob = null
                idleEvictJob?.cancel()
                idleEvictJob = null
                asrIdleEvictJob?.cancel()
                asrIdleEvictJob = null
                evictionGen++
                evictedOrCancelled = true
                releaseAsrGen = asrLoadGen.incrementAndGet()
                releaseLlmGen = llmLoadGen.incrementAndGet()
                val evictCause = WarmupEvictedException(reason)
                oldAsrJob = asrJob
                asrJob?.cancel(evictCause)
                asrJob = null
                oldLlmJob = llmJob
                llmJob?.cancel(evictCause)
                llmJob = null
                oldPendingLlmJob = pendingCancelLlmJob
                pendingCancelLlmJob?.cancel(evictCause)
                pendingCancelLlmJob = null
                asrReadyDeferred?.cancel(evictCause)
                asrReadyDeferred = null
                llmReadyDeferred?.cancel(evictCause)
                llmReadyDeferred = null
                asrCompletedOk = false
                llmCompletedOk = false
                activeLiveKey = null
                activeExtractListener = null
                _state.value = WarmupState.Idle
                true
            }
        }
        if (shouldRelease) {
            appScope.launch {
                val engine = lastEngine ?: appContext?.let { SubtitleEngineHolder.get(it) }
                if (oldLlmJob?.isActive == true || oldPendingLlmJob?.isActive == true) {
                    runCatching { engine?.nativeLlama?.cancelPendingInit() }
                }
                runCatching { oldAsrJob?.join() }
                runCatching { oldLlmJob?.join() }
                runCatching { oldPendingLlmJob?.join() }
                val asrWriteLock = asrLifecycleLock.writeLock()
                val llmWriteLock = llmLifecycleLock.writeLock()
                asrWriteLock.lock()
                try {
                    llmWriteLock.lock()
                    try {
                        val stillIdle = synchronized(stateLock) {
                            asrLoadGen.get() == releaseAsrGen &&
                                llmLoadGen.get() == releaseLlmGen &&
                                (!requireBackground || !appInForeground) &&
                                !liveServiceActive && !offlineVideoActive &&
                                asrJob == null && llmJob == null
                        }
                        if (stillIdle) {
                            PrewarmedVadPool.release()
                            SubtitleEngineHolder.releaseIfCreated()
                        }
                    } finally {
                        llmWriteLock.unlock()
                    }
                } finally {
                    asrWriteLock.unlock()
                }
            }
        }
    }

    private inline fun <T> withDisplayPriority(block: () -> T): T {
        val prevPrio = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
        return try {
            block()
        } finally {
            if (prevPrio != null) {
                runCatching { Process.setThreadPriority(prevPrio) }
            }
        }
    }

    private fun ensureLiveJobStarted(
        appCtx: Context,
        settings: AppSettings,
        onExtracting: ((String) -> Unit)? = null,
        allowDuringOffline: Boolean = false
    ): Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>> {
        appContext = appCtx
        val effectiveHq = settings.preferHighQualityLive && BundledModelExtractor.hasBundledOrExtractedHqTranslator(appCtx)
        val key = liveKeyFor(settings)
        synchronized(stateLock) {
            if (!allowDuringOffline && offlineVideoActive) {
                val cause = WarmupEvictedException("Offline video active")
                return CompletableDeferred<Unit>().apply { cancel(cause) } to
                    CompletableDeferred<Unit>().apply { cancel(cause) }
            }
            if (!allowDuringOffline) {
                hasRequestedLiveWarmup = true
            }
            if (onExtracting != null) {
                activeExtractListener = onExtracting
            }
            val existingAsrDef = asrReadyDeferred
            val existingLlmDef = llmReadyDeferred
            val existingAsrJob = asrJob
            val existingLlmJob = llmJob
            if (activeLiveKey == key && activeLlmIsHq == effectiveHq && existingAsrDef != null && existingLlmDef != null) {
                if (asrCompletedOk && llmCompletedOk &&
                    existingAsrDef.isCompleted && !existingAsrDef.isCancelled &&
                    existingLlmDef.isCompleted && !existingLlmDef.isCancelled &&
                    _state.value is WarmupState.Ready
                ) {
                    return existingAsrDef to existingLlmDef
                }
                if (existingAsrJob?.isActive == true || existingLlmJob?.isActive == true) {
                    return existingAsrDef to existingLlmDef
                }
            }

            evictedOrCancelled = false
            val myAsrGen = asrLoadGen.incrementAndGet()
            val myLlmGen = llmLoadGen.incrementAndGet()
            val previousAsrJob = asrJob
            val previousLlmJob = llmJob
            val previousPendingLlmJob = pendingCancelLlmJob
            pendingCancelLlmJob = null
            val supersedeCause = CancellationException("Superseded warmup")
            previousAsrJob?.cancel(supersedeCause)
            previousLlmJob?.cancel(supersedeCause)
            previousPendingLlmJob?.cancel(supersedeCause)
            asrReadyDeferred?.cancel(supersedeCause)
            llmReadyDeferred?.cancel(supersedeCause)

            val asrDef = CompletableDeferred<Unit>()
            val llmDef = CompletableDeferred<Unit>()
            val t0 = System.nanoTime()
            liveWarmupStartNanos = t0
            activeLiveKey = key
            activeLlmIsHq = effectiveHq
            asrReadyDeferred = asrDef
            llmReadyDeferred = llmDef
            asrCompletedOk = false
            llmCompletedOk = false
            _state.value = WarmupState.Warming

            // Parallel Live Warmup:
            // Job 1 (asrJob): Silero VAD + SenseVoice ASR with THREAD_PRIORITY_DISPLAY.
            // Job 2 (llmJob): Sakura-1.5B (or live HQ) extract/mmap/syskv load in parallel with THREAD_PRIORITY_DISPLAY.
            asrJob = appScope.launch {
                try {
                    previousAsrJob?.join()
                    if (myAsrGen != asrLoadGen.get()) {
                        throw CancellationException("Superseded warmup")
                    }
                    val engine = getOrTrackEngine(appCtx)
                    coroutineScope {
                        val vadTask = async(Dispatchers.IO) {
                            val readLock = asrLifecycleLock.readLock()
                            readLock.lock()
                            try {
                                if (myAsrGen != asrLoadGen.get()) throw CancellationException("Superseded warmup")
                                withDisplayPriority {
                                    PrewarmedVadPool.prewarm(appCtx, settings.vadMode)
                                }
                            } finally {
                                readLock.unlock()
                            }
                        }
                        val asrTask = async(Dispatchers.IO) {
                            val readLock = asrLifecycleLock.readLock()
                            readLock.lock()
                            try {
                                if (myAsrGen != asrLoadGen.get()) throw CancellationException("Superseded warmup")
                                withDisplayPriority {
                                    engine.localAsr.ensureLoaded(settings, preferHighQualityAsr = false)
                                }
                            } finally {
                                readLock.unlock()
                            }
                        }
                        vadTask.await()
                        asrTask.await()
                    }
                    val asrCurrent = synchronized(stateLock) {
                        if (myAsrGen == asrLoadGen.get() && asrReadyDeferred === asrDef) {
                            asrCompletedOk = true
                            if (llmCompletedOk && _state.value !is WarmupState.Failed) {
                                val elapsedMs = (System.nanoTime() - liveWarmupStartNanos) / 1_000_000L
                                _state.value = WarmupState.Ready(elapsedMs)
                            }
                            true
                        } else {
                            false
                        }
                    }
                    if (asrCurrent) {
                        asrDef.complete(Unit)
                    } else {
                        asrDef.cancel(CancellationException("Superseded warmup"))
                    }
                } catch (ce: CancellationException) {
                    if (!asrDef.isCompleted) asrDef.cancel(ce)
                    throw ce
                } catch (t: Throwable) {
                    val isCurrent = synchronized(stateLock) {
                        if (myAsrGen == asrLoadGen.get() && asrReadyDeferred === asrDef) {
                            _state.value = WarmupState.Failed(t)
                            true
                        } else {
                            false
                        }
                    }
                    if (isCurrent) {
                        if (!asrDef.isCompleted) asrDef.completeExceptionally(t)
                    } else {
                        if (!asrDef.isCompleted) asrDef.cancel(CancellationException("Superseded warmup"))
                    }
                }
            }

            llmJob = appScope.launch {
                try {
                    val engine = getOrTrackEngine(appCtx)
                    if (previousLlmJob?.isActive == true || previousPendingLlmJob?.isActive == true) {
                        engine.nativeLlama.cancelPendingInit()
                    }
                    previousLlmJob?.join()
                    previousPendingLlmJob?.join()
                    if (myLlmGen != llmLoadGen.get()) {
                        throw CancellationException("Superseded warmup")
                    }
                    if (settings.translatorBackend == TranslatorBackend.BUILTIN_SAKURA_JNI) {
                        try {
                            if (effectiveHq) {
                                BundledModelExtractor.ensureHqExtracted(appCtx) { msg ->
                                    if (myLlmGen == llmLoadGen.get()) {
                                        activeExtractListener?.invoke(msg)
                                    }
                                }
                            } else {
                                BundledModelExtractor.ensureTranslatorExtracted(appCtx) { msg ->
                                    if (myLlmGen == llmLoadGen.get()) {
                                        activeExtractListener?.invoke(msg)
                                    }
                                }
                            }
                        } finally {
                            synchronized(stateLock) {
                                if (myLlmGen == llmLoadGen.get()) {
                                    activeExtractListener = null
                                }
                            }
                        }
                        val readLock = llmLifecycleLock.readLock()
                        readLock.lock()
                        try {
                            if (myLlmGen != llmLoadGen.get()) throw CancellationException("Superseded warmup")
                            withDisplayPriority {
                                if (NativeLlamaTranslator.isNativeLibraryLoaded &&
                                    engine.nativeLlama.findBundledGguf(preferHighQuality = effectiveHq) != null
                                ) {
                                    engine.nativeLlama.ensureLoaded(key.cpuThreads, preferHighQuality = effectiveHq)
                                }
                            }
                        } finally {
                            readLock.unlock()
                        }
                    }
                    val isCurrent = synchronized(stateLock) {
                        if (myLlmGen == llmLoadGen.get() && llmReadyDeferred === llmDef) {
                            llmCompletedOk = true
                            if (asrCompletedOk && _state.value !is WarmupState.Failed) {
                                val elapsedMs = (System.nanoTime() - liveWarmupStartNanos) / 1_000_000L
                                _state.value = WarmupState.Ready(elapsedMs)
                            }
                            true
                        } else {
                            false
                        }
                    }
                    if (isCurrent) {
                        llmDef.complete(Unit)
                    } else {
                        llmDef.cancel(CancellationException("Superseded warmup"))
                    }
                } catch (ce: CancellationException) {
                    if (!llmDef.isCompleted) llmDef.cancel(ce)
                    throw ce
                } catch (t: Throwable) {
                    val isCurrent = synchronized(stateLock) {
                        if (myLlmGen == llmLoadGen.get() && llmReadyDeferred === llmDef) {
                            _state.value = WarmupState.Failed(t)
                            true
                        } else {
                            false
                        }
                    }
                    if (isCurrent) {
                        if (!llmDef.isCompleted) llmDef.completeExceptionally(t)
                    } else {
                        if (!llmDef.isCompleted) llmDef.cancel(CancellationException("Superseded warmup"))
                    }
                }
            }
            return asrDef to llmDef
        }
    }
}
