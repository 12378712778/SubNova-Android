package com.subnova.app.video

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import com.subnova.app.model.AppSettings
import com.subnova.app.model.SubtitleLine
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/**
 * OpenGL ES 2.0 shader program that burns bilingual subtitles onto video frames in a single pass.
 * Uses a monotonic O(1) cue cursor and only re-renders + uploads the bottom-ROI Bitmap texture
 * via GLUtils.texSubImage2D when the active subtitle cue index changes.
 */
@OptIn(UnstableApi::class)
class BilingualSubtitleShaderProgram(
    @Suppress("UNUSED_PARAMETER") context: Context,
    useHdr: Boolean,
    lines: List<SubtitleLine>,
    private val settings: AppSettings,
    val renderedFrameCount: AtomicLong = AtomicLong(0L),
    val lastFrameTimeMs: AtomicLong = AtomicLong(0L)
) : BaseGlShaderProgram(/* useHighPrecisionColorComponents = */ useHdr, /* texturePoolCapacity = */ 2) {

    private val isLinearColor: Boolean = useHdr

    private val sortedLines: List<SubtitleLine> = lines
        .filter { it.endMs > it.startMs && (it.translated.isNotBlank() || it.original.isNotBlank()) }
        .sortedBy { it.startMs }

    private var glProgram: GlProgram? = null
    private var renderer: SubtitleBitmapRenderer? = null
    private var subtitleTexId: Int = 0
    private var roiHeightNorm: Float = 0.25f

    private var cursorIndex: Int = 0
    private var lastUploadedCueIndex: Int = CUE_UNINITIALIZED
    private var hasUploadedSubtitle: Boolean = false

    @Throws(VideoFrameProcessingException::class)
    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        val safeW = inputWidth.coerceAtLeast(1)
        val safeH = inputHeight.coerceAtLeast(1)

        if (glProgram == null) {
            try {
                glProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER).apply {
                    setBufferAttribute(
                        "aFramePosition",
                        GlUtil.getNormalizedCoordinateBounds(),
                        GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE
                    )
                }
                GlUtil.checkGlError()
            } catch (e: IOException) {
                throw VideoFrameProcessingException(e)
            } catch (e: GlUtil.GlException) {
                throw VideoFrameProcessingException(e)
            }
        }

        val currentRenderer = renderer
        if (currentRenderer == null ||
            currentRenderer.videoWidth != safeW ||
            currentRenderer.videoHeight != safeH
        ) {
            releaseSubtitleResources()
            val newRenderer = SubtitleBitmapRenderer(safeW, safeH, settings)
            renderer = newRenderer
            roiHeightNorm = (newRenderer.roiHeight.toFloat() / safeH.toFloat()).coerceIn(0.01f, 1f)
            try {
                subtitleTexId = allocateSubtitleTexture(newRenderer.roiWidth, newRenderer.roiHeight)
                GlUtil.checkGlError()
            } catch (e: GlUtil.GlException) {
                releaseSubtitleResources()
                throw VideoFrameProcessingException(e)
            }
            cursorIndex = 0
            lastUploadedCueIndex = CUE_UNINITIALIZED
            hasUploadedSubtitle = false
        }

        return Size(safeW, safeH)
    }

    @Throws(VideoFrameProcessingException::class)
    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        val program = glProgram
            ?: throw VideoFrameProcessingException("GlProgram not configured", presentationTimeUs)

        try {
            updateSubtitleTextureIfNeeded(presentationTimeUs)

            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            program.setSamplerTexIdUniform("uSubtitleSampler", subtitleTexId, 1)
            program.setIntUniform("uHasSubtitle", if (hasUploadedSubtitle) 1 else 0)
            program.setFloatUniform("uRoiHeightNorm", roiHeightNorm)
            program.setIntUniform("uIsLinearColor", if (isLinearColor) 1 else 0)
            program.bindAttributesAndUniforms()

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            renderedFrameCount.incrementAndGet()
            lastFrameTimeMs.set(SystemClock.elapsedRealtime())
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        } finally {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        }
    }

    override fun flush() {
        super.flush()
        cursorIndex = 0
        lastUploadedCueIndex = CUE_UNINITIALIZED
        hasUploadedSubtitle = false
    }

    @Throws(VideoFrameProcessingException::class)
    override fun release() {
        var firstError: Throwable? = null
        try {
            super.release()
        } catch (t: Throwable) {
            firstError = t
        }
        runCatching { releaseSubtitleResources() }.onFailure {
            if (firstError == null) firstError = it
        }
        try {
            glProgram?.delete()
            glProgram = null
        } catch (e: GlUtil.GlException) {
            if (firstError == null) firstError = VideoFrameProcessingException(e)
        }
        if (firstError != null) {
            throw (firstError as? VideoFrameProcessingException)
                ?: VideoFrameProcessingException(firstError)
        }
    }

    private fun updateSubtitleTextureIfNeeded(presentationTimeUs: Long) {
        val activeRenderer = renderer ?: return
        if (sortedLines.isEmpty() || subtitleTexId == 0) {
            hasUploadedSubtitle = false
            return
        }

        val timeMs = (presentationTimeUs / 1000L).coerceAtLeast(0L)
        val matchedIndex = findCueIndexMonotonic(timeMs)
        if (matchedIndex == lastUploadedCueIndex) {
            return
        }

        lastUploadedCueIndex = matchedIndex
        if (matchedIndex >= 0) {
            val drawn = activeRenderer.render(sortedLines[matchedIndex])
            hasUploadedSubtitle = drawn
            if (drawn) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, subtitleTexId)
                GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, activeRenderer.bitmap)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            }
        } else {
            hasUploadedSubtitle = false
        }
    }

    private fun findCueIndexMonotonic(timeMs: Long): Int {
        if (sortedLines.isEmpty()) return CUE_NONE

        if (cursorIndex >= sortedLines.size) {
            cursorIndex = sortedLines.size - 1
        }
        if (cursorIndex > 0 && timeMs < sortedLines[cursorIndex - 1].endMs) {
            // Backward jump / seek: reset cursor to 0
            cursorIndex = 0
        }
        while (cursorIndex < sortedLines.size && sortedLines[cursorIndex].endMs <= timeMs) {
            cursorIndex++
        }
        if (cursorIndex < sortedLines.size) {
            val cue = sortedLines[cursorIndex]
            if (timeMs >= cue.startMs && timeMs < cue.endMs) {
                return cursorIndex
            }
        }
        return CUE_NONE
    }

    private fun allocateSubtitleTexture(width: Int, height: Int): Int {
        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        val texId = texIds[0]
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D,
            0,
            GLES20.GL_RGBA,
            width,
            height,
            0,
            GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE,
            null
        )
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        return texId
    }

    private fun releaseSubtitleResources() {
        if (subtitleTexId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(subtitleTexId), 0)
            subtitleTexId = 0
        }
        renderer?.release()
        renderer = null
    }

    companion object {
        private const val CUE_UNINITIALIZED = -2
        private const val CUE_NONE = -1

        private const val VERTEX_SHADER = """
            attribute vec4 aFramePosition;
            varying vec2 vTexSamplingCoord;
            void main() {
                gl_Position = aFramePosition;
                vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
            }
        """

        private const val FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D uTexSampler;
            uniform sampler2D uSubtitleSampler;
            uniform int uHasSubtitle;
            uniform float uRoiHeightNorm;
            uniform int uIsLinearColor;
            varying vec2 vTexSamplingCoord;
            void main() {
                vec4 videoColor = texture2D(uTexSampler, vTexSamplingCoord);
                if (uHasSubtitle == 0 || vTexSamplingCoord.y > uRoiHeightNorm) {
                    gl_FragColor = videoColor;
                    return;
                }
                float subV = (uRoiHeightNorm - vTexSamplingCoord.y) / max(uRoiHeightNorm, 0.0001);
                vec4 subColor = texture2D(uSubtitleSampler, vec2(vTexSamplingCoord.x, subV));
                vec3 subRgb = subColor.rgb;
                if (uIsLinearColor == 1 && subColor.a > 0.0001) {
                    vec3 straight = clamp(subRgb / subColor.a, 0.0, 1.0);
                    subRgb = pow(straight, vec3(2.2)) * subColor.a;
                }
                gl_FragColor = vec4(subRgb + videoColor.rgb * (1.0 - subColor.a), videoColor.a);
            }
        """
    }
}
