package com.subnova.app.video

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.Mp4LocationData
import androidx.media3.container.Mp4OrientationData
import androidx.media3.muxer.Muxer
import com.google.common.collect.ImmutableList
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Fallback Media3 1.5.1 [Muxer.Factory] that writes MP4 output directly into a MediaStore
 * `IS_PENDING = 1` [ParcelFileDescriptor] in `Movies/SubNova`.
 */
@OptIn(UnstableApi::class)
class MediaStoreMuxerFactory private constructor(
    private val context: Context,
    val uri: Uri,
    val displayName: String,
    private val pfd: ParcelFileDescriptor
) : Muxer.Factory {

    val outputPlaceholderPath: String = "mediastore://${uri.lastPathSegment ?: "output.mp4"}"

    private val finalized = AtomicBoolean(false)

    @Volatile
    private var activeMuxer: MediaStoreMuxer? = null

    override fun create(path: String): Muxer {
        try {
            val mediaMuxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            return MediaStoreMuxer(mediaMuxer).also { activeMuxer = it }
        } catch (e: IOException) {
            throw Muxer.MuxerException("Failed to create MediaMuxer for MediaStore URI: $uri", e)
        } catch (e: RuntimeException) {
            throw Muxer.MuxerException("Failed to initialize MediaMuxer for MediaStore URI: $uri", e)
        }
    }

    override fun getSupportedSampleMimeTypes(trackType: Int): ImmutableList<String> {
        return when (trackType) {
            C.TRACK_TYPE_VIDEO -> SUPPORTED_VIDEO_MIMES
            C.TRACK_TYPE_AUDIO -> SUPPORTED_AUDIO_MIMES
            else -> ImmutableList.of()
        }
    }

    fun markSuccess() {
        if (!finalized.compareAndSet(false, true)) return
        var closeError: Throwable? = null
        try {
            activeMuxer?.close()
        } catch (t: Throwable) {
            closeError = t
        } finally {
            runCatching { pfd.close() }
        }
        if (closeError != null) {
            runCatching {
                context.contentResolver.delete(uri, null, null)
            }.onFailure {
                Log.w(TAG, "Failed to delete pending MediaStore entry after close failure $uri", it)
            }
            throw closeError
        }
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.IS_PENDING, 0)
        }
        val updatedRows = context.contentResolver.update(uri, values, null, null)
        if (updatedRows <= 0) {
            Log.w(TAG, "Clearing IS_PENDING affected $updatedRows rows for $uri")
        }
    }

    fun cleanupFailure() {
        if (!finalized.compareAndSet(false, true)) return
        activeMuxer?.closeForCancel()
        runCatching { pfd.close() }
        runCatching {
            context.contentResolver.delete(uri, null, null)
        }.onFailure {
            Log.w(TAG, "Failed to delete pending MediaStore entry $uri", it)
        }
    }

    private class TrackTokenImpl(val trackIndex: Int, val isVideo: Boolean) : Muxer.TrackToken

    private class MediaStoreMuxer(
        private val mediaMuxer: MediaMuxer
    ) : Muxer {
        private val muxerLock = ReentrantLock()
        private val closed = AtomicBoolean(false)
        private val started = AtomicBoolean(false)
        private val codecBufferInfo = MediaCodec.BufferInfo()
        private val trackPtsOffsetUs = HashMap<Int, Long>()
        private val trackLastPtsUs = HashMap<Int, Long>()
        private var orientationSet = false

        override fun addTrack(format: Format): Muxer.TrackToken {
            if (closed.get()) {
                throw Muxer.MuxerException("Muxer already closed", IllegalStateException("Muxer closed"))
            }
            return muxerLock.withLock {
                if (closed.get()) {
                    throw Muxer.MuxerException("Muxer already closed", IllegalStateException("Muxer closed"))
                }
                if (started.get()) {
                    throw Muxer.MuxerException("Cannot add track after muxer started", IllegalStateException("Muxer started"))
                }
                try {
                    val mediaFormat = MediaFormatUtil.createMediaFormatFromFormat(format)
                    if (!orientationSet && format.rotationDegrees != 0) {
                        mediaMuxer.setOrientationHint(format.rotationDegrees)
                        orientationSet = true
                    }
                    val trackIndex = mediaMuxer.addTrack(mediaFormat)
                    val isVideo = MimeTypes.isVideo(format.sampleMimeType)
                    TrackTokenImpl(trackIndex, isVideo)
                } catch (e: RuntimeException) {
                    throw Muxer.MuxerException("Failed to add track for format: $format", e)
                }
            }
        }

        override fun writeSampleData(
            trackToken: Muxer.TrackToken,
            byteBuffer: ByteBuffer,
            bufferInfo: MediaCodec.BufferInfo
        ) {
            if (closed.get()) {
                throw Muxer.MuxerException("Muxer already closed", IllegalStateException("Muxer closed"))
            }
            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 || bufferInfo.size <= 0) {
                return
            }
            val token = (trackToken as? TrackTokenImpl)
                ?: throw Muxer.MuxerException(
                    "Invalid trackToken: $trackToken",
                    IllegalArgumentException("Unknown TrackToken")
                )
            val trackIndex = token.trackIndex
            muxerLock.withLock {
                if (closed.get()) {
                    throw Muxer.MuxerException("Muxer already closed", IllegalStateException("Muxer closed"))
                }
                try {
                    if (!started.get()) {
                        mediaMuxer.start()
                        started.set(true)
                    }

                    val rawPtsUs = bufferInfo.presentationTimeUs
                    val offsetUs = trackPtsOffsetUs.getOrPut(trackIndex) {
                        if (rawPtsUs < 0L) -rawPtsUs else 0L
                    }
                    var adjustedPtsUs = (rawPtsUs + offsetUs).coerceAtLeast(0L)
                    if (!token.isVideo) {
                        val lastPtsUs = trackLastPtsUs[trackIndex]
                        if (lastPtsUs != null && adjustedPtsUs <= lastPtsUs) {
                            adjustedPtsUs = lastPtsUs + 1L
                        }
                        trackLastPtsUs[trackIndex] = adjustedPtsUs
                    }

                    val sampleBuffer = byteBuffer.duplicate()
                    val safeLimit = (bufferInfo.offset + bufferInfo.size).coerceIn(0, sampleBuffer.capacity())
                    val safeOffset = bufferInfo.offset.coerceIn(0, safeLimit)
                    sampleBuffer.limit(safeLimit)
                    sampleBuffer.position(safeOffset)

                    codecBufferInfo.set(
                        bufferInfo.offset,
                        bufferInfo.size,
                        adjustedPtsUs,
                        bufferInfo.flags
                    )
                    mediaMuxer.writeSampleData(trackIndex, sampleBuffer, codecBufferInfo)
                } catch (e: RuntimeException) {
                    throw Muxer.MuxerException(
                        "Failed to write sample for trackIndex=$trackIndex, pts=${bufferInfo.presentationTimeUs}, size=${bufferInfo.size}",
                        e
                    )
                }
            }
        }

        override fun addMetadataEntry(metadataEntry: Metadata.Entry) {
            if (closed.get() || started.get()) return
            muxerLock.withLock {
                if (closed.get() || started.get()) return
                when (metadataEntry) {
                    is Mp4OrientationData -> {
                        runCatching {
                            mediaMuxer.setOrientationHint(metadataEntry.orientation)
                            orientationSet = true
                        }
                    }
                    is Mp4LocationData -> {
                        runCatching {
                            mediaMuxer.setLocation(metadataEntry.latitude, metadataEntry.longitude)
                        }
                    }
                }
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            muxerLock.withLock {
                stopAndReleaseLocked()
            }
        }

        fun closeForCancel(timeoutMs: Long = CANCEL_LOCK_TIMEOUT_MS) {
            if (!closed.compareAndSet(false, true)) return
            val acquired = try {
                muxerLock.tryLock(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (acquired) {
                try {
                    runCatching { stopAndReleaseLocked() }
                } finally {
                    muxerLock.unlock()
                }
            } else {
                Log.w(TAG, "Timed out acquiring muxer lock during cancel; skipping blocking stop()")
            }
        }

        private fun stopAndReleaseLocked() {
            try {
                if (started.get()) {
                    mediaMuxer.stop()
                }
            } catch (e: RuntimeException) {
                throw Muxer.MuxerException("Failed to stop MediaMuxer", e)
            } finally {
                runCatching { mediaMuxer.release() }
            }
        }
    }

    companion object {
        private const val TAG = "MediaStoreMuxerFactory"
        private const val CANCEL_LOCK_TIMEOUT_MS = 1500L
        private val ILLEGAL_FILENAME_CHARS = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+")

        private val SUPPORTED_VIDEO_MIMES = ImmutableList.of(
            MimeTypes.VIDEO_H264,
            MimeTypes.VIDEO_H265,
            MimeTypes.VIDEO_MP4V,
            MimeTypes.VIDEO_H263
        )

        private val SUPPORTED_AUDIO_MIMES = ImmutableList.of(
            MimeTypes.AUDIO_AAC,
            MimeTypes.AUDIO_AMR_NB,
            MimeTypes.AUDIO_AMR_WB
        )

        fun createPending(context: Context, sourceDisplayName: String?): MediaStoreMuxerFactory {
            val rawBase = sourceDisplayName
                ?.trim()
                ?.substringBeforeLast('.')
                ?.replace(ILLEGAL_FILENAME_CHARS, "_")
                ?.trim('_', ' ')
                ?.takeIf { it.isNotBlank() }
                ?: "SubNova_${System.currentTimeMillis()}"
            val safeBase = if (rawBase.endsWith("_双语")) rawBase.removeSuffix("_双语") else rawBase
            val finalDisplayName = "${safeBase}_双语.mp4"

            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, finalDisplayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_MOVIES}/SubNova"
                )
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }

            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("无法在相册（Movies/SubNova）创建输出视频记录")

            val pfd = try {
                resolver.openFileDescriptor(uri, "rwt")
                    ?: throw IOException("无法打开输出视频文件描述符")
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }

            return MediaStoreMuxerFactory(
                context = context.applicationContext,
                uri = uri,
                displayName = finalDisplayName,
                pfd = pfd
            )
        }
    }
}
