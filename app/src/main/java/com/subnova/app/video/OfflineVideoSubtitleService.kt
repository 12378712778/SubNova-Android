package com.subnova.app.video

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.subnova.app.MainActivity
import com.subnova.app.R
import com.subnova.app.ai.SubtitleEngine
import com.subnova.app.ai.SubtitleEngineHolder
import com.subnova.app.data.SettingsStore
import com.subnova.app.data.SubtitleRepository
import com.subnova.app.model.LocalVideoProgress
import com.subnova.app.model.ServiceStatus
import com.subnova.app.service.SubtitleForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Lightweight Foreground Service (mediaProcessing) dedicated to offline local video subtitle
 * generation and hardware-accelerated hardsub export to MediaStore (Movies/SubNova).
 */
class OfflineVideoSubtitleService : Service() {

    companion object {
        private const val TAG = "OfflineVideoSubSvc"

        const val ACTION_START = "com.subnova.app.video.action.START"
        const val ACTION_CANCEL = "com.subnova.app.video.action.CANCEL"

        private const val EXTRA_VIDEO_URI = "extra_video_uri"
        private const val EXTRA_USE_HIGH_QUALITY = "extra_use_high_quality"
        private const val EXTRA_DISPLAY_NAME = "extra_display_name"
        private const val EXTRA_OPEN_LOCAL_VIDEO_TAB = "open_local_video_tab"
        private const val EXTRA_SELECTED_TAB = "selected_tab"

        private const val CHANNEL_ID = "subnova_offline_video_v2"
        private const val PREFS_OFFLINE_STATE = "subnova_offline_state"
        private const val KEY_OFFLINE_RUNNING = "offline_running"
        private const val KEY_LAST_URI = "last_uri"
        private const val KEY_LAST_USE_HQ = "last_use_hq"
        private const val NOTIF_ID = 1002
        private const val RESULT_NOTIF_ID = 1003
        private const val NOTIFY_THROTTLE_MS = 500L
        private const val CANCEL_JOIN_TIMEOUT_MS = 2000L
        private const val WAKE_LOCK_TAG = "SubNova:OfflineVideoWakeLock"
        private const val WAKE_LOCK_TIMEOUT_MS = 6L * 60L * 60L * 1000L

        @Volatile
        private var activeInstance: OfflineVideoSubtitleService? = null

        fun start(
            context: Context,
            videoUri: Uri,
            useHighQuality: Boolean = false,
            displayName: String? = null
        ) {
            val intent = Intent(context, OfflineVideoSubtitleService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_VIDEO_URI, videoUri)
                putExtra(EXTRA_USE_HIGH_QUALITY, useHighQuality)
                putExtra(EXTRA_DISPLAY_NAME, displayName)
                clipData = ClipData.newRawUri("offline_video", videoUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancel(context: Context) {
            val instance = activeInstance
            if (instance != null) {
                instance.requestCancelFromInProcess()
            } else {
                runCatching {
                    context.stopService(Intent(context, OfflineVideoSubtitleService::class.java))
                }
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var settingsStore: SettingsStore
    private lateinit var offlineEngine: SubtitleEngine
    private lateinit var videoProcessor: LocalVideoSubtitleProcessor
    private lateinit var notificationManager: NotificationManager

    @Volatile
    private var videoJob: Job? = null
    @Volatile
    private var progressJob: Job? = null
    private val activeRunId = AtomicLong(0L)
    private val notifLock = Any()
    @Volatile
    private var foregroundActive = false
    private val wakeLockGuard = Any()
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        settingsStore = SettingsStore(this)
        offlineEngine = SubtitleEngineHolder.get(this)
        videoProcessor = LocalVideoSubtitleProcessor(this, offlineEngine)
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val initialNotification = buildNotification(
                    stageText = "正在准备离线视频字幕…",
                    progressPercent = 0
                )
                try {
                    startForegroundCompat(initialNotification)
                } catch (t: Throwable) {
                    Log.e(TAG, "Failed to start foreground service", t)
                    SubtitleRepository.updateVideoProgress {
                        it.copy(
                            isRunning = false,
                            stageText = "启动失败",
                            error = "无法启动后台转字幕服务：${t.message ?: t.javaClass.simpleName}"
                        )
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }

                val videoUri = extractVideoUri(intent)
                if (videoUri == null) {
                    SubtitleRepository.updateVideoProgress {
                        it.copy(
                            isRunning = false,
                            stageText = "处理失败",
                            error = "未提供有效的视频 URI"
                        )
                    }
                    stopForegroundAndSelf()
                    return START_NOT_STICKY
                }

                val useHighQuality = intent.getBooleanExtra(EXTRA_USE_HIGH_QUALITY, false)
                val displayName = intent.getStringExtra(EXTRA_DISPLAY_NAME)?.takeIf { it.isNotBlank() }

                handleStartProcessing(videoUri, useHighQuality, displayName)
            }

            ACTION_CANCEL -> {
                if (videoJob?.isActive != true) {
                    runCatching {
                        startForegroundCompat(
                            buildNotification(stageText = "已取消", progressPercent = 0)
                        )
                    }
                }
                requestCancelFromInProcess()
            }

            else -> {
                if (videoJob?.isActive != true) {
                    runCatching {
                        startForegroundCompat(
                            buildNotification(stageText = "正在结束离线视频字幕服务…", progressPercent = 0)
                        )
                    }
                    stopForegroundAndSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    internal fun requestCancelFromInProcess() {
        val runId = activeRunId.incrementAndGet()
        clearOfflineRunning()
        progressJob?.cancel()
        progressJob = null
        val jobToStop = videoJob
        jobToStop?.cancel()
        offlineEngine.forceCancelTranslation()
        offlineEngine.nativeLlama.cancelPendingInit()
        releaseWakeLock()
        SubtitleRepository.updateVideoProgress {
            if (it.isRunning) it.copy(isRunning = false, stageText = "已取消") else it
        }
        serviceScope.launch {
            withTimeoutOrNull(CANCEL_JOIN_TIMEOUT_MS) {
                jobToStop?.join()
            }
            withContext(Dispatchers.Main.immediate + NonCancellable) {
                if (runId == activeRunId.get()) {
                    stopForegroundAndSelf()
                }
            }
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
        synchronized(notifLock) {
            foregroundActive = true
        }
    }

    private fun handleStartProcessing(
        videoUri: Uri,
        requestedHq: Boolean,
        displayName: String?
    ) {
        val liveStatus = SubtitleRepository.status.value
        if (liveStatus != ServiceStatus.IDLE && liveStatus != ServiceStatus.ERROR) {
            runCatching {
                startService(
                    Intent(this, SubtitleForegroundService::class.java)
                        .setAction(SubtitleForegroundService.ACTION_STOP)
                )
            }
        }

        runCatching { notificationManager.cancel(RESULT_NOTIF_ID) }

        if (displayName != null) {
            SubtitleRepository.setVideoSourceDisplayName(displayName)
        }
        val settings = settingsStore.load()

        val runId = activeRunId.incrementAndGet()
        val prevVideoJob = videoJob
        val prevWasActive = prevVideoJob?.isActive == true
        prevVideoJob?.cancel()
        if (prevWasActive) {
            offlineEngine.forceCancelTranslation()
            offlineEngine.nativeLlama.cancelPendingInit()
        }
        progressJob?.cancel()
        progressJob = null
        markOfflineRunning(videoUri, requestedHq)
        acquireWakeLock()

        SubtitleRepository.updateVideoProgress {
            LocalVideoProgress(
                isRunning = true,
                stageText = "正在准备离线视频字幕…",
                progress = 0f
            )
        }

        progressJob = serviceScope.launch {
            var lastNotifyElapsedMs = 0L
            var maxNotifiedPct = 0
            SubtitleRepository.videoProgress.collect { progress ->
                if (runId != activeRunId.get() || !progress.isRunning) return@collect
                val now = SystemClock.elapsedRealtime()
                val normalizedProgress = progress.progress.coerceIn(0f, 1f)
                val pct = maxOf(maxNotifiedPct, (normalizedProgress * 100f).roundToInt().coerceIn(0, 100))
                maxNotifiedPct = pct
                val stage = progress.stageText.ifBlank { "离线视频字幕处理中…" }
                if (lastNotifyElapsedMs == 0L || now - lastNotifyElapsedMs >= NOTIFY_THROTTLE_MS) {
                    lastNotifyElapsedMs = now
                    val notification = buildNotification(stageText = stage, progressPercent = pct)
                    synchronized(notifLock) {
                        if (foregroundActive && runId == activeRunId.get()) {
                            runCatching {
                                notificationManager.notify(NOTIF_ID, notification)
                            }
                        }
                    }
                }
            }
        }

        videoJob = serviceScope.launch {
            val selfJob = coroutineContext[Job]
            var completedNormally = false
            try {
                prevVideoJob?.join()
                if (runId != activeRunId.get()) return@launch

                val resolvedDisplayName = displayName ?: withContext(Dispatchers.IO) {
                    queryDisplayName(videoUri)
                }
                if (displayName == null && runId == activeRunId.get()) {
                    SubtitleRepository.setVideoSourceDisplayName(resolvedDisplayName)
                }

                val useHq = if (requestedHq) {
                    withContext(Dispatchers.IO) { offlineEngine.hasHighQualityTranslator() }
                } else {
                    false
                }
                if (runId != activeRunId.get()) return@launch
                if (useHq != requestedHq) {
                    markOfflineRunning(videoUri, useHq)
                }

                videoProcessor.processVideo(
                    uri = videoUri,
                    settings = settings,
                    useHighQuality = useHq,
                    isCurrentRun = { runId == activeRunId.get() }
                )
                if (runId != activeRunId.get()) return@launch

                val afterAsr = SubtitleRepository.videoProgress.value
                if (afterAsr.error.isNullOrBlank() && afterAsr.generatedLines.isNotEmpty()) {
                    SubtitleRepository.updateVideoProgress {
                        it.copy(
                            isRunning = true,
                            stageText = "正在硬件压制双语字幕到相册… 0%",
                            progress = maxOf(it.progress, 0.85f),
                            error = null
                        )
                    }
                    val exportName = SubtitleRepository.videoSourceDisplayName.value ?: resolvedDisplayName
                    val exported = HardsubVideoExporter.export(
                        context = this@OfflineVideoSubtitleService,
                        sourceUri = videoUri,
                        lines = afterAsr.generatedLines,
                        settings = settings,
                        sourceDisplayName = exportName
                    ) { exportProgress ->
                        if (runId == activeRunId.get()) {
                            val overall = when (exportProgress.phase) {
                                ExportPhase.TRANSCODING -> {
                                    val frac = exportProgress.fraction
                                    if (frac != null) {
                                        (0.85f + 0.12f * frac.coerceIn(0f, 1f)).coerceIn(0.85f, 0.97f)
                                    } else {
                                        val frames = exportProgress.renderedFrames.coerceAtLeast(0L)
                                        val crawl = (frames.toFloat() / (frames.toFloat() + 1800f)).coerceIn(0f, 0.92f)
                                        (0.85f + 0.12f * crawl).coerceIn(0.85f, 0.96f)
                                    }
                                }
                                ExportPhase.SAVING_TO_GALLERY -> {
                                    val frac = (exportProgress.fraction ?: 0f).coerceIn(0f, 1f)
                                    (0.97f + 0.025f * frac).coerceIn(0.97f, 0.995f)
                                }
                            }
                            SubtitleRepository.updateVideoProgress {
                                it.copy(
                                    isRunning = true,
                                    stageText = exportProgress.stageText,
                                    progress = maxOf(it.progress, overall)
                                )
                            }
                        }
                    }
                    if (runId == activeRunId.get()) {
                        SubtitleRepository.updateVideoProgress {
                            it.copy(
                                isRunning = false,
                                stageText = "已保存到相册（Movies/SubNova）",
                                progress = 1f,
                                savedVideoUri = exported.uri,
                                savedDisplayName = exported.displayName,
                                error = null
                            )
                        }
                    }
                } else if (afterAsr.error.isNullOrBlank()) {
                    SubtitleRepository.updateVideoProgress {
                        it.copy(isRunning = false, progress = 1f)
                    }
                }
                completedNormally = true
            } catch (ce: CancellationException) {
                if (runId == activeRunId.get()) {
                    SubtitleRepository.updateVideoProgress {
                        if (it.isRunning) it.copy(isRunning = false, stageText = "已取消") else it
                    }
                }
                throw ce
            } catch (t: Throwable) {
                Log.e(TAG, "Offline video subtitle task failed for $videoUri", t)
                val errorMessage = when (t) {
                    is OutOfMemoryError -> "设备内存不足（OOM），无法继续处理视频，请关闭其他应用后重试"
                    else -> t.message?.takeIf { it.isNotBlank() } ?: "${t.javaClass.simpleName}: 视频压制失败"
                }
                if (runId == activeRunId.get()) {
                    SubtitleRepository.updateVideoProgress {
                        it.copy(
                            isRunning = false,
                            stageText = "压制失败",
                            error = errorMessage
                        )
                    }
                }
                completedNormally = true
            } finally {
                withContext(Dispatchers.Main.immediate + NonCancellable) {
                    if (videoJob === selfJob) {
                        videoJob = null
                    }
                    if (runId == activeRunId.get()) {
                        clearOfflineRunning()
                        progressJob?.cancel()
                        progressJob = null
                        releaseWakeLock()
                        val finalProgress = SubtitleRepository.videoProgress.value
                        stopForegroundAndSelf()
                        if (completedNormally) {
                            postResultNotification(finalProgress)
                        }
                    }
                }
            }
        }
    }

    private fun extractVideoUri(intent: Intent): Uri? {
        val extraUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_VIDEO_URI, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_VIDEO_URI)
        }
        return extraUri ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx)?.takeIf { it.isNotBlank() } else null
                } else {
                    null
                }
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "SubNova 离线视频字幕",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            setSound(null, null)
            enableVibration(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun createOpenLocalVideoPendingIntent(requestCode: Int): PendingIntent {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_LOCAL_VIDEO_TAB, true)
            putExtra(EXTRA_SELECTED_TAB, 1)
        }
        return PendingIntent.getActivity(
            this,
            requestCode,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun createPlaySavedVideoPendingIntent(savedUri: Uri, requestCode: Int): PendingIntent {
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(savedUri, "video/mp4")
            clipData = ClipData.newRawUri("subnova_video", savedUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(viewIntent, "选择视频播放器").apply {
            putExtra(
                Intent.EXTRA_EXCLUDE_COMPONENTS,
                arrayOf(ComponentName(this@OfflineVideoSubtitleService, MainActivity::class.java))
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return PendingIntent.getActivity(
            this,
            requestCode,
            chooser,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun buildNotification(stageText: String, progressPercent: Int): Notification {
        val safePercent = progressPercent.coerceIn(0, 100)
        val openIntent = createOpenLocalVideoPendingIntent(requestCode = 10)
        val cancelIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, OfflineVideoSubtitleService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_subtitles)
            .setContentTitle("SubNova 离线字幕 ($safePercent%)")
            .setContentText(stageText)
            .setProgress(100, safePercent, safePercent == 0)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "取消", cancelIntent)
            .build()
    }

    private fun postResultNotification(progress: LocalVideoProgress) {
        val errorMsg = progress.error?.takeIf { it.isNotBlank() }
        val savedUri = progress.savedVideoUri
        val title: String
        val contentText: String
        val contentIntent: PendingIntent
        when {
            errorMsg != null -> {
                title = "SubNova 离线字幕失败"
                contentText = "离线字幕处理失败：$errorMsg"
                contentIntent = createOpenLocalVideoPendingIntent(requestCode = 12)
            }
            savedUri != null -> {
                title = "SubNova 双语字幕视频已就绪"
                contentText = "带字幕视频已保存到相册（Movies/SubNova）"
                contentIntent = createPlaySavedVideoPendingIntent(savedUri, requestCode = 13)
            }
            else -> {
                val count = progress.generatedLines.size
                title = "SubNova 离线字幕完成"
                contentText = "离线字幕生成完成（共 $count 条）"
                contentIntent = createOpenLocalVideoPendingIntent(requestCode = 12)
            }
        }

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_subtitles)
            .setContentTitle(title)
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setOngoing(false)
            .build()

        runCatching {
            notificationManager.notify(RESULT_NOTIF_ID, notification)
        }.onFailure {
            Log.w(TAG, "Failed to post result notification", it)
        }
    }

    private fun acquireWakeLock() {
        synchronized(wakeLockGuard) {
            releaseWakeLockLocked()
            runCatching {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return@runCatching
                val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                    setReferenceCounted(false)
                }
                wl.acquire(WAKE_LOCK_TIMEOUT_MS)
                wakeLock = wl
            }.onFailure {
                Log.w(TAG, "Failed to acquire partial wake lock", it)
            }
        }
    }

    private fun releaseWakeLock() {
        synchronized(wakeLockGuard) {
            releaseWakeLockLocked()
        }
    }

    private fun releaseWakeLockLocked() {
        val wl = wakeLock
        wakeLock = null
        if (wl != null) {
            runCatching {
                if (wl.isHeld) {
                    wl.release()
                }
            }.onFailure {
                Log.w(TAG, "Failed to release partial wake lock", it)
            }
        }
    }

    private fun stopForegroundAndSelf() {
        releaseWakeLock()
        synchronized(notifLock) {
            foregroundActive = false
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            runCatching { notificationManager.cancel(NOTIF_ID) }
        }
        stopSelf()
    }

    private fun markOfflineRunning(videoUri: Uri, useHighQuality: Boolean) {
        runCatching {
            getSharedPreferences(PREFS_OFFLINE_STATE, MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_OFFLINE_RUNNING, true)
                .putString(KEY_LAST_URI, videoUri.toString())
                .putBoolean(KEY_LAST_USE_HQ, useHighQuality)
                .apply()
        }.onFailure {
            Log.w(TAG, "Failed to persist offline running state", it)
        }
    }

    private fun clearOfflineRunning() {
        runCatching {
            getSharedPreferences(PREFS_OFFLINE_STATE, MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_OFFLINE_RUNNING, false)
                .apply()
        }.onFailure {
            Log.w(TAG, "Failed to clear offline running state", it)
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground service timed out (startId=$startId, fgsType=$fgsType)")
        activeRunId.incrementAndGet()
        clearOfflineRunning()
        progressJob?.cancel()
        progressJob = null
        videoJob?.cancel()
        offlineEngine.forceCancelTranslation()
        offlineEngine.nativeLlama.cancelPendingInit()
        releaseWakeLock()
        SubtitleRepository.updateVideoProgress {
            if (it.isRunning) {
                it.copy(
                    isRunning = false,
                    stageText = "处理超时",
                    error = "系统限制后台转字幕时长，已自动中止，请重试"
                )
            } else {
                it
            }
        }
        val finalProgress = SubtitleRepository.videoProgress.value
        stopForegroundAndSelf()
        if (!finalProgress.error.isNullOrBlank()) {
            postResultNotification(finalProgress)
        }
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        activeRunId.incrementAndGet()
        clearOfflineRunning()
        progressJob?.cancel()
        progressJob = null
        val hadUnfinishedJob = videoJob?.isCompleted == false
        videoJob?.cancel()
        videoJob = null
        offlineEngine.forceCancelTranslation()
        if (hadUnfinishedJob) {
            offlineEngine.nativeLlama.cancelPendingInit()
        }
        releaseWakeLock()
        synchronized(notifLock) {
            foregroundActive = false
            if (::notificationManager.isInitialized) {
                runCatching { notificationManager.cancel(NOTIF_ID) }
            }
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
