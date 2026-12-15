package com.subnova.app.video

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import com.subnova.app.model.AppSettings
import com.subnova.app.model.SubtitleLine
import java.util.concurrent.atomic.AtomicLong

/**
 * Media3 GlEffect that composites bilingual hardsubs onto video frames via an OpenGL ES
 * bottom-ROI shader program and exposes live frame-render counters for progress and stall tracking.
 */
@OptIn(UnstableApi::class)
class BilingualSubtitleEffect(
    private val lines: List<SubtitleLine>,
    private val settings: AppSettings
) : GlEffect {

    val renderedFrameCount: AtomicLong = AtomicLong(0L)
    val lastFrameTimeMs: AtomicLong = AtomicLong(0L)

    @Throws(VideoFrameProcessingException::class)
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return BilingualSubtitleShaderProgram(
            context = context,
            useHdr = useHdr,
            lines = lines,
            settings = settings,
            renderedFrameCount = renderedFrameCount,
            lastFrameTimeMs = lastFrameTimeMs
        )
    }

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean {
        return lines.isEmpty()
    }
}
