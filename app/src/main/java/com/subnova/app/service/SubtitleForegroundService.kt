package com.subnova.app.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.service.quicksettings.TileService
import android.util.Log
import androidx.core.app.NotificationCompat
import com.subnova.app.MainActivity
import com.subnova.app.R
import com.subnova.app.ai.SubtitleEngine
import com.subnova.app.ai.SubtitleEngineHolder
import com.subnova.app.ai.WarmupCoordinator
import com.subnova.app.audio.AudioCaptureEngine
import com.subnova.app.audio.AudioSegment
import com.subnova.app.data.SettingsStore
import com.subnova.app.data.SubtitleRepository
import com.subnova.app.model.ServiceStatus
import com.subnova.app.model.SubtitleLine
import com.subnova.app.model.TranslatorBackend
import com.subnova.app.overlay.SubtitleOverlayController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import java.util.concurrent.atomic.AtomicLong

data class TranscribedSegment(
    val segment: AudioSegment,
    val transcript: String,
    val asrStartMs: Long,
    val isEarlyClause: Boolean = false,
    val isDraft: Boolean = false,
    val sessionGen: Long = 0L
)

class SubtitleForegroundService : Service() {

    companion object {
        const val ACTION_START = "com.subnova.app.action.START"
        const val ACTION_STOP = "com.subnova.app.action.STOP"
        const val ACTION_TOGGLE_PAUSE = "com.subnova.app.action.TOGGLE_PAUSE"
        const val ACTION_TOGGLE_LOCK = "com.subnova.app.action.TOGGLE_LOCK"
        const val ACTION_REFRESH_SETTINGS = "com.subnova.app.action.REFRESH_SETTINGS"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val TAG = "SubtitleFgService"
        private const val CHANNEL_ID = "subnova_live_subtitles"
        private const val NOTIFICATION_ID = 1001
        private const val CONTEXT_RESET_SILENCE_MS = 25_000L
        private const val SYSTEM_STOPPED_CAPTURE_MSG = "系统已停止音频捕获（锁屏或切换），请重新开启"
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val asrDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val llmDispatcher = Dispatchers.IO.limitedParallelism(1)

    private val finalSegmentQueue = Channel<AudioSegment>(capacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val previewSegmentQueue = Channel<AudioSegment>(capacity = Channel.CONFLATED)
    private val finalTranslateQueue = Channel<TranscribedSegment>(capacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val draftTranslateQueue = Channel<TranscribedSegment>(capacity = Channel.CONFLATED)

    private lateinit var settingsStore: SettingsStore
    private lateinit var overlayController: SubtitleOverlayController
    private lateinit var subtitleEngine: SubtitleEngine

    private val projectionLock = Any()
    private var mediaProjection: MediaProjection? = null
    @Volatile private var captureEngine: AudioCaptureEngine? = null
    @Volatile private var isPaused = false
    private var isLocked = false
    @Volatile private var sessionStartMs = 0L
    @Volatile private var lastSubtitleTimeMs = 0L
    private val lastFinalUtteranceId = AtomicLong(-1L)
    @Volatile
    private var isTranslatingFinal = false
    @Volatile
    private var isTranslatingDraft = false
    @Volatile private var sessionGen = 0L
    @Volatile private var cachedSettings = com.subnova.app.model.AppSettings()
    @Volatile private var preservedStopReason: String? = null
    private var initJob: Job? = null
    private val rollingContext = ArrayDeque<SubtitleLine>(4)

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            preservedStopReason = SYSTEM_STOPPED_CAPTURE_MSG
            SubtitleRepository.updateStatus(ServiceStatus.ERROR, SYSTEM_STOPPED_CAPTURE_MSG)
            requestTileRefresh()
            stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        settingsStore = SettingsStore(this)
        subtitleEngine = SubtitleEngineHolder.get(this)
        overlayController = SubtitleOverlayController(
            context = this,
            onTogglePause = { togglePause() },
            onToggleLock = { toggleLock() },
            onToggleBilingual = { toggleBilingual() },
            onStopRequested = { stopSelf() }
        )
        createNotificationChannel()
        startAsrStage()
        startTranslateStage()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::overlayController.isInitialized) {
            overlayController.onConfigurationChanged()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    startCaptureSession(resultCode, resultData)
                } else {
                    Log.w(TAG, "ACTION_START missing valid MediaProjection grant (resultCode=$resultCode, hasData=${resultData != null}); stopping service")
                    stopSelf()
                }
            }
            ACTION_TOGGLE_PAUSE -> togglePause()
            ACTION_TOGGLE_LOCK -> toggleLock()
            ACTION_REFRESH_SETTINGS -> {
                val updated = settingsStore.load()
                cachedSettings = updated
                overlayController.applySettings(updated)
                captureEngine?.updateVadMode(updated.vadMode)
            }
            ACTION_STOP -> stopSelf()
            else -> {
                Log.w(TAG, "Ignoring null or unhandled intent action=${intent?.action}; stopping service")
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun requestTileRefresh() {
        runCatching {
            TileService.requestListeningState(this, ComponentName(this, SubtitleTileService::class.java))
        }.onFailure { e ->
            Log.w(TAG, "requestTileRefresh failed", e)
        }
    }

    private fun startCaptureSession(resultCode: Int, resultData: Intent) {
        preservedStopReason = null

        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "startForeground SecurityException", e)
            SubtitleRepository.updateStatus(
                ServiceStatus.ERROR,
                "前台服务权限不足，无法启动系统内录：${e.message ?: "SecurityException"}"
            )
            requestTileRefresh()
            stopSelf()
            return
        } catch (e: Throwable) {
            Log.e(TAG, "startForeground failed", e)
            SubtitleRepository.updateStatus(
                ServiceStatus.ERROR,
                "前台服务启动失败：${e.message ?: e.javaClass.simpleName}"
            )
            requestTileRefresh()
            stopSelf()
            return
        }

        val gen = ++sessionGen
        initJob?.cancel()
        initJob = null
        subtitleEngine.forceCancelTranslation()
        synchronized(projectionLock) {
            captureEngine?.stop()
            captureEngine = null
            mediaProjection?.let { oldProj ->
                runCatching { oldProj.unregisterCallback(projectionCallback) }
                    .onFailure { e -> Log.w(TAG, "Failed to unregister previous MediaProjection callback", e) }
                runCatching { oldProj.stop() }
                    .onFailure { e -> Log.w(TAG, "Failed to stop previous MediaProjection", e) }
            }
            mediaProjection = null
        }

        SubtitleRepository.resetSession()
        subtitleEngine.clearSessionCache()
        synchronized(rollingContext) { rollingContext.clear() }
        while (finalSegmentQueue.tryReceive().isSuccess) {}
        while (previewSegmentQueue.tryReceive().isSuccess) {}
        while (finalTranslateQueue.tryReceive().isSuccess) {}
        while (draftTranslateQueue.tryReceive().isSuccess) {}
        isTranslatingFinal = false
        isTranslatingDraft = false
        WarmupCoordinator.setLiveServiceActive(true, this)
        lastFinalUtteranceId.set(-1L)
        isPaused = false
        isLocked = false
        sessionStartMs = System.currentTimeMillis()
        lastSubtitleTimeMs = sessionStartMs
        SubtitleRepository.setOverlayLocked(false)

        val settings = settingsStore.load()
        cachedSettings = settings
        val initialAsrWarm = WarmupCoordinator.isAsrReady(settings)
        val overlayOk = overlayController.show(settings) { err ->
            SubtitleRepository.updateStatus(ServiceStatus.ERROR, err)
            requestTileRefresh()
        }
        if (!overlayOk) {
            SubtitleRepository.updateStatus(ServiceStatus.ERROR, "悬浮窗创建失败，请检查悬浮窗权限")
            requestTileRefresh()
            stopSelf()
            return
        }
        overlayController.setLocked(false)
        if (initialAsrWarm) {
            overlayController.updateStatus(ServiceStatus.LISTENING, "就绪")
        } else {
            overlayController.updateStatus(ServiceStatus.LOADING_MODEL, "加载中…")
        }

        val projection = try {
            val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionManager.getMediaProjection(resultCode, resultData)
        } catch (e: SecurityException) {
            Log.e(TAG, "getMediaProjection SecurityException", e)
            SubtitleRepository.updateStatus(ServiceStatus.ERROR, "系统内录授权已失效或被拒绝，请重新开启")
            requestTileRefresh()
            stopSelf()
            return
        } catch (e: Throwable) {
            Log.e(TAG, "getMediaProjection failed", e)
            SubtitleRepository.updateStatus(
                ServiceStatus.ERROR,
                "获取系统内录句柄失败：${e.message ?: e.javaClass.simpleName}"
            )
            requestTileRefresh()
            stopSelf()
            return
        }
        if (projection == null) {
            Log.e(TAG, "getMediaProjection returned null")
            SubtitleRepository.updateStatus(ServiceStatus.ERROR, "无法获取系统内录句柄")
            requestTileRefresh()
            stopSelf()
            return
        }
        synchronized(projectionLock) {
            projection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
            mediaProjection = projection
        }
        requestTileRefresh()

        initJob = serviceScope.launch(Dispatchers.IO) {
            try {
                val alreadyAsrWarm = WarmupCoordinator.isAsrReady(settings)
                val asrWarmupJob = launch(Dispatchers.IO) {
                    WarmupCoordinator.awaitAsrReady(this@SubtitleForegroundService, settings)
                }

                val startCapture: () -> Unit = {
                    synchronized(projectionLock) {
                        val activeProjection = mediaProjection
                        if (gen != sessionGen || activeProjection == null || activeProjection !== projection) {
                            return@synchronized
                        }
                        captureEngine = AudioCaptureEngine(
                            context = this@SubtitleForegroundService,
                            mediaProjection = activeProjection,
                            settingsProvider = { cachedSettings },
                            elapsedMsProvider = { (System.currentTimeMillis() - sessionStartMs).coerceAtLeast(0L) },
                            onSegmentReady = { seg ->
                                if (seg.isPartial) {
                                    previewSegmentQueue.trySend(seg)
                                } else {
                                    previewSegmentQueue.tryReceive()
                                    draftTranslateQueue.tryReceive()
                                    if (isTranslatingDraft) {
                                        subtitleEngine.preemptDraftTranslation()
                                    }
                                    finalSegmentQueue.trySend(seg)
                                }
                            },
                            onError = { err ->
                                Log.e(TAG, "AudioCaptureEngine error: $err")
                                if (gen == sessionGen) {
                                    SubtitleRepository.updateStatus(ServiceStatus.ERROR, err)
                                    overlayController.updateStatus(ServiceStatus.ERROR, err)
                                    requestTileRefresh()
                                }
                            },
                            shouldEmitPartial = { !isPaused },
                            onSilenceWarning = { msg ->
                                if (!isPaused && !isTranslatingFinal &&
                                    (lastFinalUtteranceId.get() < 0L || System.currentTimeMillis() - lastSubtitleTimeMs > 8_000L)
                                ) {
                                    overlayController.updateStatus(ServiceStatus.LISTENING, msg)
                                }
                            }
                        ).also { it.start(serviceScope) }
                    }
                }

                if (alreadyAsrWarm) {
                    // VAD + SenseVoice already resident: start capture immediately (<1ms)!
                    coroutineContext.ensureActive()
                    if (gen != sessionGen) return@launch
                    startCapture()
                    asrWarmupJob.join()
                } else {
                    SubtitleRepository.updateStatus(ServiceStatus.LOADING_MODEL, "加载中…")
                    requestTileRefresh()
                    asrWarmupJob.join()
                    coroutineContext.ensureActive()
                    if (gen != sessionGen) return@launch
                    startCapture()
                }
                coroutineContext.ensureActive()
                if (gen != sessionGen) return@launch

                if (!isPaused && !isTranslatingFinal && lastFinalUtteranceId.get() < 0L) {
                    SubtitleRepository.updateStatus(ServiceStatus.LISTENING, "")
                    overlayController.updateStatus(ServiceStatus.LISTENING, "")
                    requestTileRefresh()
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to initialize model or start audio capture", e)
                val msg = e.message ?: "模型初始化失败"
                SubtitleRepository.updateStatus(ServiceStatus.ERROR, msg)
                overlayController.updateStatus(ServiceStatus.ERROR, msg)
                requestTileRefresh()
            }
        }
    }

    private fun splitCompletedEarlyClause(text: String): Pair<String, String>? {
        var splitIdx = -1
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '。' || c == '！' || c == '？' || c == '!' || c == '?') {
                var end = i
                while (end + 1 < text.length && text[end + 1] in "。！？!?」』）)") {
                    end++
                }
                val beforeLen = end + 1
                val afterLen = text.length - beforeLen
                if (beforeLen >= 6 && afterLen >= 3) {
                    splitIdx = end
                }
                i = end + 1
            } else {
                i++
            }
        }
        if (splitIdx < 0) return null
        val committed = text.substring(0, splitIdx + 1).trim()
        val tail = text.substring(splitIdx + 1).trim()
        return if (committed.length >= 6 && tail.length >= 3) committed to tail else null
    }

    private fun stripCommittedPrefix(fullText: String, committedPrefix: String): String {
        if (committedPrefix.isEmpty()) return fullText
        if (fullText.startsWith(committedPrefix)) {
            return fullText.substring(committedPrefix.length).trim()
        }
        val cleanCommitted = committedPrefix.trimEnd('。', '！', '？', '!', '?', '、', '」', '』', '）', ')')
        if (cleanCommitted.length >= 3) {
            val anchor = cleanCommitted.takeLast(minOf(4, cleanCommitted.length))
            val searchEnd = (committedPrefix.length + 4).coerceAtMost(fullText.lastIndex)
            if (searchEnd >= 0) {
                val idx = fullText.lastIndexOf(anchor, startIndex = searchEnd)
                if (idx >= 0) {
                    var cut = idx + anchor.length
                    while (cut < fullText.length && fullText[cut] in "。！？!?、」』）) \t") {
                        cut++
                    }
                    return fullText.substring(cut).trim()
                }
            }
        }
        return fullText
    }

    private fun startAsrStage() {
        serviceScope.launch(asrDispatcher) {
            var lastPreviewText = ""
            var activeUtteranceId = -1L
            var committedPrefix = ""
            var lastGen = -1L
            while (true) {
                val seg = finalSegmentQueue.tryReceive().getOrNull() ?: select {
                    finalSegmentQueue.onReceive { it }
                    previewSegmentQueue.onReceive { it }
                }
                val curGen = sessionGen
                if (curGen != lastGen) {
                    lastGen = curGen
                    activeUtteranceId = -1L
                    committedPrefix = ""
                    lastPreviewText = ""
                }
                if (isPaused) {
                    activeUtteranceId = -1L
                    committedPrefix = ""
                    lastPreviewText = ""
                    continue
                }
                if (seg.isPartial && seg.utteranceId <= lastFinalUtteranceId.get()) {
                    continue
                }
                val t0 = System.currentTimeMillis()
                val settings = cachedSettings
                try {
                    val transcript = if (seg.floatSamples != null) {
                        subtitleEngine.transcribeFloatOnly(seg.floatSamples, settings)
                    } else {
                        subtitleEngine.transcribeLocalOnly(seg.pcm16, settings)
                    }
                    if (curGen != sessionGen) continue
                    if (transcript.isNullOrBlank()) {
                        if (!seg.isPartial) {
                            activeUtteranceId = -1L
                            committedPrefix = ""
                            lastPreviewText = ""
                            lastFinalUtteranceId.accumulateAndGet(seg.utteranceId) { cur, next -> maxOf(cur, next) }
                        }
                        continue
                    }
                    if (seg.isPartial) {
                        if (seg.utteranceId <= lastFinalUtteranceId.get()) continue
                        if (seg.utteranceId != activeUtteranceId) {
                            activeUtteranceId = seg.utteranceId
                            committedPrefix = ""
                        }
                        val remaining = stripCommittedPrefix(transcript, committedPrefix)
                        val earlySplit = splitCompletedEarlyClause(remaining)
                        if (earlySplit != null) {
                            val (readyClause, _) = earlySplit
                            committedPrefix += readyClause
                            lastPreviewText = ""
                            if (!isTranslatingFinal) {
                                overlayController.updateRecognizedOriginal(readyClause)
                            }
                            draftTranslateQueue.tryReceive()
                            subtitleEngine.requestPreemptDraftOrStuck()
                            finalTranslateQueue.trySend(
                                TranscribedSegment(
                                    segment = seg.copy(isPartial = false),
                                    transcript = readyClause,
                                    asrStartMs = t0,
                                    isEarlyClause = true,
                                    isDraft = false,
                                    sessionGen = curGen
                                )
                            )
                            continue
                        }
                        if (remaining.isNotEmpty() && remaining != lastPreviewText && !isTranslatingFinal) {
                            lastPreviewText = remaining
                            // <0.05ms FastPath/LRU cache hit renders draft Chinese with ZERO LLM cost!
                            val ctxSnap = synchronized(rollingContext) { rollingContext.toList() }
                            val instant = subtitleEngine.lookupInstantOrCache(remaining, settings, ctxSnap)
                            if (instant != null) {
                                overlayController.updateDraftSubtitle(remaining, instant, force = true)
                            } else {
                                overlayController.updateRecognizedOriginal(remaining)
                                if (remaining.length >= 6 && !settings.preferHighQualityLive) {
                                    draftTranslateQueue.trySend(
                                        TranscribedSegment(
                                            segment = seg,
                                            transcript = remaining,
                                            asrStartMs = t0,
                                            isEarlyClause = false,
                                            isDraft = true,
                                            sessionGen = curGen
                                        )
                                    )
                                }
                            }
                        }
                        continue
                    }

                    val finalText = if (seg.utteranceId == activeUtteranceId && committedPrefix.isNotEmpty()) {
                        stripCommittedPrefix(transcript, committedPrefix)
                    } else {
                        transcript
                    }
                    activeUtteranceId = -1L
                    committedPrefix = ""
                    lastPreviewText = ""
                    lastFinalUtteranceId.accumulateAndGet(seg.utteranceId) { cur, next -> maxOf(cur, next) }
                    if (finalText.length < 2) continue

                    if (!isTranslatingFinal) {
                        overlayController.updateRecognizedOriginal(finalText)
                    }
                    draftTranslateQueue.tryReceive()
                    subtitleEngine.requestPreemptDraftOrStuck()
                    finalTranslateQueue.trySend(
                        TranscribedSegment(
                            segment = seg,
                            transcript = finalText,
                            asrStartMs = t0,
                            isEarlyClause = false,
                            isDraft = false,
                            sessionGen = curGen
                        )
                    )
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.e(TAG, "ASR stage failed (utteranceId=${seg.utteranceId}, isPartial=${seg.isPartial})", e)
                    if (!seg.isPartial) {
                        activeUtteranceId = -1L
                        committedPrefix = ""
                        lastPreviewText = ""
                    }
                    // Transient per-segment ASR error: keep active LISTENING/PAUSED state without entering ERROR.
                    if (curGen == sessionGen && !isPaused && !isTranslatingFinal) {
                        overlayController.updateStatus(ServiceStatus.LISTENING, "单句识别跳过")
                    }
                }
            }
        }
    }

    private fun startTranslateStage() {
        serviceScope.launch(llmDispatcher) {
            while (true) {
                val item = finalTranslateQueue.tryReceive().getOrNull() ?: select {
                    finalTranslateQueue.onReceive { it }
                    draftTranslateQueue.onReceive { it }
                }
                if (isPaused || item.sessionGen != sessionGen) continue
                if (item.isDraft && item.segment.utteranceId <= lastFinalUtteranceId.get()) continue

                val now = System.currentTimeMillis()
                if (now - lastSubtitleTimeMs > CONTEXT_RESET_SILENCE_MS) {
                    synchronized(rollingContext) { rollingContext.clear() }
                }
                var settings = cachedSettings
                val ctxSnapshot = synchronized(rollingContext) { rollingContext.toList() }

                // Progressive Phase-2 gating: while Sakura-1.5B is still finishing background load,
                // skip LLM for drafts and await LLM readiness only for non-cached finals (never blocking ASR).
                if (settings.translatorBackend == TranslatorBackend.BUILTIN_SAKURA_JNI &&
                    !WarmupCoordinator.isLlmReady(settings)
                ) {
                    val instantHit = subtitleEngine.lookupInstantOrCache(item.transcript, settings, ctxSnapshot)
                    if (instantHit == null) {
                        if (item.isDraft) {
                            continue
                        }
                        isTranslatingFinal = true
                        try {
                            WarmupCoordinator.awaitLiveReady(this@SubtitleForegroundService, settings)
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            Log.e(TAG, "Translation engine warmup failed", e)
                            val errMsg = "翻译引擎加载失败：${e.message}"
                            SubtitleRepository.updateStatus(ServiceStatus.ERROR, errMsg)
                            overlayController.updateStatus(ServiceStatus.ERROR, errMsg)
                            requestTileRefresh()
                            continue
                        } finally {
                            isTranslatingFinal = false
                        }
                        if (isPaused || item.sessionGen != sessionGen) continue
                        settings = cachedSettings
                    }
                }

                if (item.isDraft) isTranslatingDraft = true else isTranslatingFinal = true
                try {
                    if (!item.isDraft) {
                        SubtitleRepository.updateStatus(ServiceStatus.TRANSLATING, "")
                    }
                    val uttId = item.segment.utteranceId
                    val outcome = subtitleEngine.translateTextStreamOutcome(
                        transcript = item.transcript,
                        settings = settings,
                        recentContext = ctxSnapshot,
                        onPartial = { partial ->
                            if (item.sessionGen == sessionGen && !isPaused) {
                                if (item.isDraft) {
                                    if (uttId > lastFinalUtteranceId.get()) {
                                        overlayController.updateDraftSubtitle(item.transcript, partial)
                                    }
                                } else {
                                    overlayController.updateStreamingTranslation(item.transcript, partial)
                                }
                            }
                        },
                        preferHighQuality7B = !item.isDraft && settings.preferHighQualityLive,
                        isDraft = item.isDraft
                    )
                    if (item.sessionGen != sessionGen || outcome.cancelled) continue

                    if (item.isDraft) {
                        if (!isPaused && uttId > lastFinalUtteranceId.get()) {
                            overlayController.updateDraftSubtitle(item.transcript, outcome.text, force = true)
                        }
                        continue
                    }

                    if (!item.isEarlyClause) {
                        lastFinalUtteranceId.accumulateAndGet(uttId) { cur, next -> maxOf(cur, next) }
                    }
                    val finalLine = SubtitleLine(
                        id = System.currentTimeMillis(),
                        startMs = item.segment.startOffsetMs,
                        endMs = item.segment.endOffsetMs,
                        original = item.transcript,
                        translated = outcome.text,
                        detectedLang = settings.sourceLanguage,
                        latencyMs = (System.currentTimeMillis() - item.asrStartMs).coerceAtLeast(1L)
                    )
                    lastSubtitleTimeMs = System.currentTimeMillis()
                    if (outcome.highQuality) {
                        synchronized(rollingContext) {
                            rollingContext.addLast(finalLine)
                            if (rollingContext.size >= 3) {
                                val newest = rollingContext.last()
                                rollingContext.clear()
                                rollingContext.addLast(newest)
                            }
                        }
                    }
                    SubtitleRepository.appendLine(finalLine)
                    overlayController.updateSubtitle(finalLine)
                    if (!isPaused) {
                        SubtitleRepository.updateStatus(ServiceStatus.LISTENING, "${finalLine.latencyMs}ms")
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.e(TAG, "Translation failed (isDraft=${item.isDraft})", e)
                    if (!item.isDraft && item.sessionGen == sessionGen) {
                        val fallback = SubtitleLine(
                            startMs = item.segment.startOffsetMs,
                            endMs = item.segment.endOffsetMs,
                            original = item.transcript,
                            translated = item.transcript,
                            detectedLang = settings.sourceLanguage,
                            latencyMs = (System.currentTimeMillis() - item.asrStartMs).coerceAtLeast(1L)
                        )
                        overlayController.updateSubtitle(fallback)
                        // Transient per-utterance translation error: restore active running state instead of ERROR.
                        val activeStatus = if (isPaused) ServiceStatus.PAUSED else ServiceStatus.LISTENING
                        SubtitleRepository.updateStatus(activeStatus, "单句翻译失败，已回退原文")
                    }
                } finally {
                    if (item.isDraft) isTranslatingDraft = false else isTranslatingFinal = false
                }
            }
        }
    }

    private fun togglePause() {
        isPaused = !isPaused
        captureEngine?.isPaused = isPaused
        overlayController.setPaused(isPaused)
        SubtitleRepository.updateStatus(if (isPaused) ServiceStatus.PAUSED else ServiceStatus.LISTENING)
        requestTileRefresh()
    }

    private fun toggleLock() {
        isLocked = !isLocked
        overlayController.setLocked(isLocked)
        SubtitleRepository.setOverlayLocked(isLocked)
    }

    private fun toggleBilingual() {
        val current = settingsStore.load()
        val updated = current.copy(showBilingual = !current.showBilingual)
        cachedSettings = updated
        settingsStore.save(updated)
        overlayController.applySettings(updated)
    }

    private fun createNotificationChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "SubNova 实时离线字幕",
            NotificationManager.IMPORTANCE_LOW
        )
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val pauseIntent = PendingIntent.getService(
            this, 1,
            Intent(this, SubtitleForegroundService::class.java).setAction(ACTION_TOGGLE_PAUSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 2,
            Intent(this, SubtitleForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_subtitles)
            .setContentTitle("SubNova")
            .setContentText("运行中")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, "暂停/继续", pauseIntent)
            .addAction(0, "停止", stopIntent)
            .build()
    }

    override fun onDestroy() {
        sessionGen++
        subtitleEngine.forceCancelTranslation()
        WarmupCoordinator.setLiveServiceActive(false, this)
        synchronized(projectionLock) {
            captureEngine?.stop()
            captureEngine = null
            runCatching { mediaProjection?.unregisterCallback(projectionCallback) }
                .onFailure { e -> Log.w(TAG, "Failed to unregister MediaProjection callback on destroy", e) }
            runCatching { mediaProjection?.stop() }
                .onFailure { e -> Log.w(TAG, "Failed to stop MediaProjection on destroy", e) }
            mediaProjection = null
        }
        if (::overlayController.isInitialized) {
            overlayController.hide()
        }
        serviceScope.cancel()
        // Keep SenseVoice + Sakura-1.5B warm in SubtitleEngineHolder for ~0.1s instant reopen!
        if (SubtitleRepository.status.value != ServiceStatus.ERROR) {
            val reason = preservedStopReason
            if (reason != null) {
                SubtitleRepository.updateStatus(ServiceStatus.IDLE, reason)
            } else {
                SubtitleRepository.updateStatus(ServiceStatus.IDLE)
            }
        }
        requestTileRefresh()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
