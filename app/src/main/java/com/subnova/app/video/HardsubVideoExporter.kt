package com.subnova.app.video

import android.content.ContentValues
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.EncoderSelector
import androidx.media3.transformer.EncoderUtil
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.TransformationRequest
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.google.common.collect.ImmutableList
import com.subnova.app.model.AppSettings
import com.subnova.app.model.SubtitleLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class ExportedVideoResult(
    val uri: Uri,
    val displayName: String
)

enum class ExportPhase {
    TRANSCODING,
    SAVING_TO_GALLERY
}

data class ExportProgress(
    val phase: ExportPhase,
    val stageText: String,
    val fraction: Float?,
    val percent: Int?,
    val renderedFrames: Long = 0L
)

/**
 * Hardware-accelerated Media3 [Transformer] hardsub exporter:
 * - Audio 100% passthrough (no audio processors, no audioMimeType transcoding)
 * - Smart hardware codec selection: HEVC (c2.qti.hevc.encoder) for HEVC or >1080p input, H.264 otherwise
 * - Safe DefaultEncoderFactory performance defaults (no Int.MAX_VALUE operating rate or priority=1)
 * - Fast local cacheDir MP4 transcoding followed by 1MB-buffered Dispatchers.IO stream copy to MediaStore
 * - Real-time progress polling with frame-count fallback, 60s stall watchdog, and fallback logging
 */
@OptIn(UnstableApi::class)
object HardsubVideoExporter {

    private const val TAG = "HardsubVideoExporter"
    private const val MIN_BITRATE = 2_000_000
    private const val MAX_BITRATE = 20_000_000
    private const val DEFAULT_BITRATE = 8_000_000
    private const val ESTIMATED_AUDIO_BITRATE = 256_000L
    private const val BYTES_PER_MB = 1024L * 1024L
    private const val MIN_REQUIRED_FREE_BYTES = 256L * BYTES_PER_MB
    private const val PROGRESS_POLL_MS = 500L
    private const val STALL_TIMEOUT_MS = 60_000L
    private const val COPY_BUFFER_BYTES = 1024 * 1024
    private const val TEMP_FILE_PREFIX = "subnova_export_"
    private const val TEMP_FILE_SUFFIX = ".mp4"
    private val ILLEGAL_FILENAME_CHARS = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+")

    private data class VideoProbeInfo(
        val targetBitrate: Int,
        val outputMimeType: String,
        val inputMimeType: String?,
        val width: Int,
        val height: Int,
        val durationMs: Long,
        val frameRate: Float,
        val estimatedTotalFrames: Long
    )

    private class ActiveTransformerHandle {
        val stopped = AtomicBoolean(false)
        @Volatile var transformer: Transformer? = null
        @Volatile var mainHandler: Handler? = null
        @Volatile var pollRunnable: Runnable? = null

        fun stopSynchronouslyOnMain() {
            if (!stopped.compareAndSet(false, true)) return
            pollRunnable?.let { runnable ->
                mainHandler?.removeCallbacks(runnable)
            }
            transformer?.let { active ->
                runCatching { active.cancel() }
                    .onFailure { err ->
                        Log.w(TAG, "Error cancelling Transformer synchronously", err)
                    }
            }
        }
    }

    suspend fun export(
        context: Context,
        sourceUri: Uri,
        lines: List<SubtitleLine>,
        settings: AppSettings,
        sourceDisplayName: String? = null,
        onProgress: (ExportProgress) -> Unit = {}
    ): ExportedVideoResult {
        val appContext = context.applicationContext

        withContext(Dispatchers.IO) {
            cleanupStaleTempExports(appContext.cacheDir)
        }

        val probeInfo = withContext(Dispatchers.IO) {
            probeVideoInfo(appContext, sourceUri)
        }
        Log.i(
            TAG,
            "Probed video: inputMime=${probeInfo.inputMimeType}, size=${probeInfo.width}x${probeInfo.height}, " +
                "outputMime=${probeInfo.outputMimeType}, targetBitrate=${probeInfo.targetBitrate}, " +
                "durationMs=${probeInfo.durationMs}, fps=${probeInfo.frameRate}, estFrames=${probeInfo.estimatedTotalFrames}"
        )

        withContext(Dispatchers.IO) {
            checkAvailableStorageSpace(appContext, sourceUri, probeInfo)
        }

        val tempFile = File(
            appContext.cacheDir,
            "$TEMP_FILE_PREFIX${System.currentTimeMillis()}$TEMP_FILE_SUFFIX"
        )
        val subtitleEffect = BilingualSubtitleEffect(lines, settings)
        val transformerHandle = ActiveTransformerHandle()

        return try {
            runTransformerOnMain(
                context = appContext,
                sourceUri = sourceUri,
                subtitleEffect = subtitleEffect,
                probeInfo = probeInfo,
                outputFile = tempFile,
                transformerHandle = transformerHandle,
                onProgress = onProgress
            )

            withContext(Dispatchers.IO) {
                copyTempFileToMediaStore(
                    context = appContext,
                    tempFile = tempFile,
                    sourceDisplayName = sourceDisplayName,
                    renderedFrames = subtitleEffect.renderedFrameCount.get(),
                    onProgress = onProgress
                )
            }
        } finally {
            if (!transformerHandle.stopped.get() && transformerHandle.transformer != null) {
                withContext(Dispatchers.Main.immediate + NonCancellable) {
                    transformerHandle.stopSynchronouslyOnMain()
                }
            }
            withContext(Dispatchers.IO + NonCancellable) {
                runCatching {
                    if (tempFile.exists() && !tempFile.delete()) {
                        Log.w(TAG, "Failed to delete temp export file: ${tempFile.name}")
                    }
                }.onFailure { err ->
                    Log.w(TAG, "Error deleting temp export file: ${tempFile.name}", err)
                }
            }
        }
    }

    private fun checkAvailableStorageSpace(
        context: Context,
        sourceUri: Uri,
        probeInfo: VideoProbeInfo
    ) {
        val totalBitrateBps = probeInfo.targetBitrate.toLong() + ESTIMATED_AUDIO_BITRATE
        val bitrateEstimateBytes = if (probeInfo.durationMs > 0L) {
            ((totalBitrateBps.toDouble() * probeInfo.durationMs.toDouble()) / 8000.0)
                .toLong()
                .coerceAtLeast(0L)
        } else {
            0L
        }
        val inputFileSizeBytes = runCatching {
            context.contentResolver.openAssetFileDescriptor(sourceUri, "r")?.use { afd ->
                afd.length.takeIf { it > 0L } ?: 0L
            } ?: 0L
        }.getOrDefault(0L)

        val estimatedOutputBytes = maxOf(bitrateEstimateBytes, inputFileSizeBytes)
        val requiredBytes = maxOf(MIN_REQUIRED_FREE_BYTES, (estimatedOutputBytes * 2.2).toLong())

        val availableBytes = runCatching {
            StatFs(context.cacheDir.absolutePath).availableBytes
        }.getOrElse { err ->
            Log.w(TAG, "Failed to query available storage via StatFs (continuing)", err)
            return
        }

        Log.i(
            TAG,
            "Storage preflight: estimatedOutput=${estimatedOutputBytes / BYTES_PER_MB}MB, " +
                "required=${requiredBytes / BYTES_PER_MB}MB, available=${availableBytes / BYTES_PER_MB}MB"
        )

        if (availableBytes < requiredBytes) {
            val neededMb = (requiredBytes + BYTES_PER_MB - 1L) / BYTES_PER_MB
            val availableMb = availableBytes / BYTES_PER_MB
            throw IOException(
                "手机剩余存储空间不足，无法压制导出视频（至少需要约 ${neededMb} MB，当前可用约 ${availableMb} MB），请清理空间后重试"
            )
        }
    }

    private suspend fun runTransformerOnMain(
        context: Context,
        sourceUri: Uri,
        subtitleEffect: BilingualSubtitleEffect,
        probeInfo: VideoProbeInfo,
        outputFile: File,
        transformerHandle: ActiveTransformerHandle,
        onProgress: (ExportProgress) -> Unit
    ) = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine<Unit> { cont ->
            val mainHandler = Handler(Looper.getMainLooper())
            transformerHandle.mainHandler = mainHandler
            val progressHolder = ProgressHolder()

            val hardwareSelector = EncoderSelector { mimeType ->
                val all = EncoderUtil.getSupportedEncoders(mimeType)
                val hardwareOnly = all.filter { info ->
                    val name = info.name.lowercase(Locale.US)
                    val isSoftware = name.startsWith("c2.android.") ||
                        name.startsWith("omx.google.") ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info.isSoftwareOnly)
                    !isSoftware
                }
                if (hardwareOnly.isNotEmpty()) ImmutableList.copyOf(hardwareOnly) else all
            }

            val encoderSettings = VideoEncoderSettings.Builder()
                .setBitrate(probeInfo.targetBitrate)
                .build()

            val encoderFactory = DefaultEncoderFactory.Builder(context)
                .setRequestedVideoEncoderSettings(encoderSettings)
                .setVideoEncoderSelector(hardwareSelector)
                .setEnableFallback(true)
                .build()

            var pollRunnable: Runnable? = null
            lateinit var transformer: Transformer

            val listener = object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    if (!transformerHandle.stopped.compareAndSet(false, true)) return
                    pollRunnable?.let { mainHandler.removeCallbacks(it) }
                    Log.i(
                        TAG,
                        "Transformer completed: videoEncoder=${exportResult.videoEncoderName}, " +
                            "videoDecoder=${exportResult.processedInputs.firstOrNull()?.videoDecoderName}, " +
                            "audioEncoder=${exportResult.audioEncoderName}, " +
                            "videoFrameCount=${exportResult.videoFrameCount}, " +
                            "fileSizeBytes=${exportResult.fileSizeBytes}"
                    )
                    runCatching {
                        onProgress(
                            ExportProgress(
                                phase = ExportPhase.TRANSCODING,
                                stageText = "正在硬件压制双语字幕到相册… 100%",
                                fraction = 1f,
                                percent = 100,
                                renderedFrames = subtitleEffect.renderedFrameCount.get()
                            )
                        )
                    }
                    if (cont.isActive) {
                        cont.resume(Unit)
                    }
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    if (!transformerHandle.stopped.compareAndSet(false, true)) return
                    pollRunnable?.let { mainHandler.removeCallbacks(it) }
                    Log.e(
                        TAG,
                        "Transformer error (errorCode=${exportException.errorCodeName}): ${exportException.message}",
                        exportException
                    )
                    if (cont.isActive) {
                        cont.resumeWithException(exportException)
                    }
                }

                override fun onFallbackApplied(
                    composition: Composition,
                    originalTransformationRequest: TransformationRequest,
                    fallbackTransformationRequest: TransformationRequest
                ) {
                    Log.w(
                        TAG,
                        "Transformer fallback applied: " +
                            "videoMime=${originalTransformationRequest.videoMimeType}->${fallbackTransformationRequest.videoMimeType}, " +
                            "audioMime=${originalTransformationRequest.audioMimeType}->${fallbackTransformationRequest.audioMimeType}, " +
                            "hdrMode=${originalTransformationRequest.hdrMode}->${fallbackTransformationRequest.hdrMode}, " +
                            "outputHeight=${originalTransformationRequest.outputHeight}->${fallbackTransformationRequest.outputHeight}"
                    )
                }
            }

            transformer = Transformer.Builder(context)
                .setVideoMimeType(probeInfo.outputMimeType)
                .setEncoderFactory(encoderFactory)
                .setLooper(Looper.getMainLooper())
                .addListener(listener)
                .build()
            transformerHandle.transformer = transformer

            val editedMediaItem = EditedMediaItem.Builder(MediaItem.fromUri(sourceUri))
                .setRemoveAudio(false)
                .setEffects(
                    Effects(
                        /* audioProcessors = */ emptyList(),
                        /* videoEffects = */ listOf(subtitleEffect)
                    )
                )
                .build()

            val composition = Composition.Builder(EditedMediaItemSequence(editedMediaItem))
                .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
                .build()

            var lastActivityElapsedMs = SystemClock.elapsedRealtime()
            var lastObservedProgress = -1
            var lastObservedFrames = 0L

            pollRunnable = object : Runnable {
                override fun run() {
                    if (transformerHandle.stopped.get() || !cont.isActive) return

                    val now = SystemClock.elapsedRealtime()
                    val state = runCatching { transformer.getProgress(progressHolder) }
                        .getOrDefault(Transformer.PROGRESS_STATE_NOT_STARTED)
                    val frames = subtitleEffect.renderedFrameCount.get()
                    val currentProgress = if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                        progressHolder.progress.coerceIn(0, 100)
                    } else {
                        -1
                    }

                    val progressChanged = currentProgress >= 0 && currentProgress != lastObservedProgress
                    val framesIncreased = frames > lastObservedFrames
                    if (progressChanged || framesIncreased) {
                        lastActivityElapsedMs = now
                        if (currentProgress >= 0) {
                            lastObservedProgress = currentProgress
                        }
                        if (frames > lastObservedFrames) {
                            lastObservedFrames = frames
                        }
                    } else if (now - lastActivityElapsedMs >= STALL_TIMEOUT_MS) {
                        Log.e(
                            TAG,
                            "Hardware transcode stalled for ${now - lastActivityElapsedMs}ms " +
                                "(state=$state, progress=$currentProgress, frames=$frames); aborting"
                        )
                        if (transformerHandle.stopped.compareAndSet(false, true)) {
                            mainHandler.removeCallbacks(this)
                            runCatching { transformer.cancel() }
                            if (cont.isActive) {
                                cont.resumeWithException(
                                    IOException("硬件压制超时无响应，已自动中止，请重试")
                                )
                            }
                        }
                        return
                    }

                    when {
                        state == Transformer.PROGRESS_STATE_AVAILABLE -> {
                            val pct = currentProgress.coerceIn(0, 100)
                            runCatching {
                                onProgress(
                                    ExportProgress(
                                        phase = ExportPhase.TRANSCODING,
                                        stageText = "正在硬件压制双语字幕到相册… $pct%",
                                        fraction = pct / 100f,
                                        percent = pct,
                                        renderedFrames = frames
                                    )
                                )
                            }
                        }

                        frames > 0L && probeInfo.estimatedTotalFrames > 0L -> {
                            val estFrac = (frames.toDouble() / probeInfo.estimatedTotalFrames.toDouble())
                                .toFloat()
                                .coerceIn(0f, 0.99f)
                            val estPct = (estFrac * 100f).toInt().coerceIn(0, 99)
                            runCatching {
                                onProgress(
                                    ExportProgress(
                                        phase = ExportPhase.TRANSCODING,
                                        stageText = "正在硬件压制双语字幕到相册… $estPct%",
                                        fraction = estFrac,
                                        percent = estPct,
                                        renderedFrames = frames
                                    )
                                )
                            }
                        }

                        frames > 0L -> {
                            val formattedFrames = String.format(Locale.US, "%,d", frames)
                            runCatching {
                                onProgress(
                                    ExportProgress(
                                        phase = ExportPhase.TRANSCODING,
                                        stageText = "正在硬件压制双语字幕… 已渲染 $formattedFrames 帧",
                                        fraction = null,
                                        percent = null,
                                        renderedFrames = frames
                                    )
                                )
                            }
                        }
                    }

                    if (!transformerHandle.stopped.get() && cont.isActive) {
                        mainHandler.postDelayed(this, PROGRESS_POLL_MS)
                    }
                }
            }
            transformerHandle.pollRunnable = pollRunnable

            cont.invokeOnCancellation {
                pollRunnable?.let { mainHandler.removeCallbacks(it) }
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    transformerHandle.stopSynchronouslyOnMain()
                }
                // Off-main cancellation leaves transformerHandle.stopped == false so export()'s
                // finally block cancels Transformer synchronously on Main before deleting tempFile.
            }

            try {
                transformer.start(composition, outputFile.absolutePath)
                mainHandler.postDelayed(pollRunnable, PROGRESS_POLL_MS)
            } catch (t: Throwable) {
                if (transformerHandle.stopped.compareAndSet(false, true)) {
                    pollRunnable?.let { mainHandler.removeCallbacks(it) }
                    if (cont.isActive) {
                        cont.resumeWithException(t)
                    }
                }
            }
        }
    }

    private suspend fun copyTempFileToMediaStore(
        context: Context,
        tempFile: File,
        sourceDisplayName: String?,
        renderedFrames: Long,
        onProgress: (ExportProgress) -> Unit
    ): ExportedVideoResult {
        if (!tempFile.exists() || tempFile.length() <= 0L) {
            throw IOException("临时压制视频文件不存在或为空，无法保存到相册")
        }

        val finalDisplayName = buildOutputDisplayName(sourceDisplayName)
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, finalDisplayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/SubNova")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("无法在相册（Movies/SubNova）创建输出视频记录")

        try {
            val totalBytes = tempFile.length().coerceAtLeast(1L)
            var copiedBytes = 0L
            var lastReportedPct = -1

            runCatching {
                onProgress(
                    ExportProgress(
                        phase = ExportPhase.SAVING_TO_GALLERY,
                        stageText = "正在保存到相册… 0%",
                        fraction = 0f,
                        percent = 0,
                        renderedFrames = renderedFrames
                    )
                )
            }

            val outputStream = resolver.openOutputStream(uri, "w")
                ?: throw IOException("无法打开相册视频输出流")

            outputStream.use { out ->
                FileInputStream(tempFile).use { input ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        copiedBytes += read
                        val frac = (copiedBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
                        val pct = (frac * 100f).toInt().coerceIn(0, 100)
                        if (pct != lastReportedPct) {
                            lastReportedPct = pct
                            runCatching {
                                onProgress(
                                    ExportProgress(
                                        phase = ExportPhase.SAVING_TO_GALLERY,
                                        stageText = "正在保存到相册… $pct%",
                                        fraction = frac,
                                        percent = pct,
                                        renderedFrames = renderedFrames
                                    )
                                )
                            }
                        }
                    }
                }
                out.flush()
            }

            coroutineContext.ensureActive()

            val publishValues = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            val updated = resolver.update(uri, publishValues, null, null)
            if (updated <= 0) {
                Log.e(TAG, "Publishing MediaStore video affected $updated rows for $uri")
                throw IOException("相册媒体库发布失败（IS_PENDING 状态更新返回 0），导出未完成")
            }

            return ExportedVideoResult(uri = uri, displayName = finalDisplayName)
        } catch (t: Throwable) {
            withContext(Dispatchers.IO + NonCancellable) {
                runCatching { resolver.delete(uri, null, null) }
                    .onFailure { delErr ->
                        Log.w(TAG, "Failed to delete pending MediaStore entry $uri", delErr)
                    }
            }
            throw t
        }
    }

    private fun cleanupStaleTempExports(cacheDir: File) {
        runCatching {
            cacheDir.listFiles { file ->
                file.isFile &&
                    file.name.startsWith(TEMP_FILE_PREFIX) &&
                    file.name.endsWith(TEMP_FILE_SUFFIX)
            }?.forEach { stale ->
                runCatching {
                    if (stale.delete()) {
                        Log.d(TAG, "Cleaned up stale temp export file: ${stale.name}")
                    }
                }
            }
        }.onFailure { err ->
            Log.w(TAG, "Stale temp export cleanup failed (continuing)", err)
        }
    }

    private fun buildOutputDisplayName(sourceDisplayName: String?): String {
        val rawBase = sourceDisplayName
            ?.trim()
            ?.substringBeforeLast('.')
            ?.replace(ILLEGAL_FILENAME_CHARS, "_")
            ?.trim('_', ' ')
            ?.takeIf { it.isNotBlank() }
            ?: "SubNova_${System.currentTimeMillis()}"
        val safeBase = if (rawBase.endsWith("_双语")) rawBase.removeSuffix("_双语") else rawBase
        return "${safeBase}_双语.mp4"
    }

    private fun probeVideoInfo(context: Context, uri: Uri): VideoProbeInfo {
        var inputMime: String? = null
        var width = 0
        var height = 0
        var durationMs = 0L
        var frameRate = 0f
        var frameCount = 0L
        var rawBitrate: Long? = null

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith("video/", ignoreCase = true)) {
                    inputMime = mime
                    if (format.containsKey(MediaFormat.KEY_WIDTH)) {
                        width = format.getInteger(MediaFormat.KEY_WIDTH)
                    }
                    if (format.containsKey(MediaFormat.KEY_HEIGHT)) {
                        height = format.getInteger(MediaFormat.KEY_HEIGHT)
                    }
                    if (format.containsKey(MediaFormat.KEY_DURATION)) {
                        durationMs = (format.getLong(MediaFormat.KEY_DURATION) / 1000L).coerceAtLeast(0L)
                    }
                    if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        frameRate = runCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE) }.getOrNull()
                            ?: runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }.getOrNull()
                            ?: 0f
                    }
                    break
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "MediaExtractor probe failed for $uri", t)
        } finally {
            runCatching { extractor.release() }
        }

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            rawBitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                ?.toLongOrNull()
            if (width <= 0) {
                width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    ?.toIntOrNull() ?: 0
            }
            if (height <= 0) {
                height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    ?.toIntOrNull() ?: 0
            }
            if (durationMs <= 0L) {
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            }
            if (frameRate <= 0f) {
                frameRate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                    ?.toFloatOrNull() ?: 0f
            }
            frameCount = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
                ?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        } catch (t: Throwable) {
            Log.w(TAG, "MediaMetadataRetriever probe failed for $uri", t)
        } finally {
            runCatching { retriever.release() }
        }

        val targetBitrate = if (rawBitrate != null && rawBitrate > 0L) {
            (rawBitrate * 1.15f).toLong().coerceIn(MIN_BITRATE.toLong(), MAX_BITRATE.toLong()).toInt()
        } else {
            DEFAULT_BITRATE
        }

        val isInputHevc = inputMime.equals(MimeTypes.VIDEO_H265, ignoreCase = true)
        val isAbove1080p = width > 1920 || height > 1920
        val outputMimeType = if (isInputHevc || isAbove1080p) {
            MimeTypes.VIDEO_H265
        } else {
            MimeTypes.VIDEO_H264
        }

        val estimatedTotalFrames = when {
            frameCount > 0L -> frameCount
            durationMs > 0L && frameRate > 0f -> (durationMs / 1000.0 * frameRate).toLong().coerceAtLeast(1L)
            else -> 0L
        }

        return VideoProbeInfo(
            targetBitrate = targetBitrate,
            outputMimeType = outputMimeType,
            inputMimeType = inputMime,
            width = width,
            height = height,
            durationMs = durationMs,
            frameRate = frameRate,
            estimatedTotalFrames = estimatedTotalFrames
        )
    }
}
