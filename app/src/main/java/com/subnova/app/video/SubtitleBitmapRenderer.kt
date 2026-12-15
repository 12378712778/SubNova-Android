package com.subnova.app.video

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.subnova.app.model.AppSettings
import com.subnova.app.model.SubtitleLine
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Renders cinema-grade bilingual subtitles into a single reusable bottom-ROI ARGB_8888 Bitmap
 * (zero per-cue Bitmap allocation / GC churn) with 100% transparent background, crisp rounded
 * outlines, and subtle drop shadows using system CJK fonts and StaticLayout.
 */
class SubtitleBitmapRenderer(
    val videoWidth: Int,
    val videoHeight: Int,
    private val settings: AppSettings
) {
    val roiWidth: Int = videoWidth.coerceAtLeast(1)
    val roiHeight: Int

    val bitmap: Bitmap
    private val canvas: Canvas

    private val isPortrait = videoHeight > videoWidth
    private val shortSide = min(roiWidth, videoHeight.coerceAtLeast(1)).coerceAtLeast(240)
    private val userScale = (settings.fontSizeSp / 16f).coerceIn(0.75f, 1.75f)

    private val primaryTextSizePx =
        (shortSide * (if (isPortrait) 0.028f else 0.034f) * userScale).coerceIn(14f, 64f)
    private val originalTextSizePx =
        (primaryTextSizePx * 0.74f).coerceIn(11f, 48f)

    private val primaryStrokeWidth = (primaryTextSizePx * 0.16f).coerceIn(2.5f, 8f)
    private val originalStrokeWidth = (originalTextSizePx * 0.14f).coerceIn(2.0f, 6f)

    private val sideMarginPx =
        (roiWidth * (if (isPortrait) 0.04f else 0.07f)).roundToInt().coerceAtLeast(10)
    private val bottomMarginPx =
        (videoHeight * (if (isPortrait) 0.032f else 0.035f)).roundToInt().coerceAtLeast(8)
    private val lineGapPx = (primaryTextSizePx * 0.10f).roundToInt().coerceAtLeast(2)

    // Anti-clipping safety margin covering stroke outline + drop shadow radius on all ROI edges.
    private val safetyPadPx = ceil(primaryStrokeWidth).toInt() + ceil(PRIMARY_SHADOW_RADIUS).toInt()
    private val maxTextWidth = (roiWidth - sideMarginPx * 2 - safetyPadPx * 2)
        .coerceAtLeast(min(80, (roiWidth - safetyPadPx * 2).coerceAtLeast(1)))

    private val primaryFillPaint: TextPaint
    private val primaryStrokePaint: TextPaint
    private val originalFillPaint: TextPaint
    private val originalStrokePaint: TextPaint

    init {
        val estimatedMaxContentHeight =
            (primaryTextSizePx * 3.8f + originalTextSizePx * 3.2f + safetyPadPx * 2 + lineGapPx + bottomMarginPx)
                .roundToInt()
        val safeVideoHeight = videoHeight.coerceAtLeast(1)
        val minRoiHeight = min(safeVideoHeight, 48)
        val maxRoiHeight = max(minRoiHeight, (safeVideoHeight * 0.42f).roundToInt())
        roiHeight = estimatedMaxContentHeight.coerceIn(minRoiHeight, maxRoiHeight)

        bitmap = Bitmap.createBitmap(roiWidth, roiHeight, Bitmap.Config.ARGB_8888)
        canvas = Canvas(bitmap)

        primaryFillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = primaryTextSizePx
            typeface = Typeface.DEFAULT_BOLD
            textLocale = Locale.SIMPLIFIED_CHINESE
        }

        primaryStrokePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = primaryStrokeWidth
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(240, 0, 0, 0)
            textSize = primaryTextSizePx
            typeface = Typeface.DEFAULT_BOLD
            textLocale = Locale.SIMPLIFIED_CHINESE
            setShadowLayer(
                PRIMARY_SHADOW_RADIUS,
                0f,
                PRIMARY_SHADOW_DY,
                Color.argb(190, 0, 0, 0)
            )
        }

        originalFillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 232, 236, 242)
            textSize = originalTextSizePx
            typeface = Typeface.DEFAULT
            textLocale = Locale.JAPANESE
        }

        originalStrokePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = originalStrokeWidth
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(240, 0, 0, 0)
            textSize = originalTextSizePx
            typeface = Typeface.DEFAULT
            textLocale = Locale.JAPANESE
            setShadowLayer(
                ORIGINAL_SHADOW_RADIUS,
                0f,
                ORIGINAL_SHADOW_DY,
                Color.argb(180, 0, 0, 0)
            )
        }
    }

    /**
     * Clears the reusable ROI Bitmap to 100% transparent and draws [line].
     * Returns true if visible subtitle content was drawn, false if the cue had no text.
     */
    fun render(line: SubtitleLine): Boolean {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

        val rawTranslated = line.translated.trim()
        val rawOriginal = line.original.trim()

        val primaryText: String
        val originalText: String
        if (rawTranslated.isNotEmpty()) {
            primaryText = rawTranslated
            originalText = if (settings.showBilingual) rawOriginal else ""
        } else if (rawOriginal.isNotEmpty()) {
            primaryText = rawOriginal
            originalText = ""
        } else {
            return false
        }

        val primaryStrokeLayout = buildLayout(primaryText, primaryStrokePaint)
        val primaryFillLayout = buildLayout(primaryText, primaryFillPaint)

        val originalStrokeLayout = if (originalText.isNotEmpty()) {
            buildLayout(originalText, originalStrokePaint)
        } else {
            null
        }
        val originalFillLayout = if (originalText.isNotEmpty()) {
            buildLayout(originalText, originalFillPaint)
        } else {
            null
        }

        val gap = if (originalFillLayout != null) lineGapPx else 0
        val textBlockHeight = primaryFillLayout.height + gap + (originalFillLayout?.height ?: 0)

        val safePad = min(safetyPadPx, (roiHeight / 4).coerceAtLeast(0)).toFloat()
        val preferredBottom = (roiHeight - max(bottomMarginPx.toFloat(), safePad))
        val maxBottom = (roiHeight - safePad).coerceAtLeast(safePad)
        val desiredTop = preferredBottom - textBlockHeight
        val primaryTop = if (desiredTop >= safePad) {
            desiredTop
        } else {
            (maxBottom - textBlockHeight).coerceAtLeast(safePad)
        }

        val layoutLeft = (roiWidth - maxTextWidth) * 0.5f
        val originalOffsetY = (primaryFillLayout.height + gap).toFloat()

        // Pass 1: stroke + drop shadow so shadows frame outlines cleanly without muddying fills.
        canvas.save()
        canvas.translate(layoutLeft, primaryTop)
        primaryStrokeLayout.draw(canvas)
        if (originalStrokeLayout != null) {
            canvas.translate(0f, originalOffsetY)
            originalStrokeLayout.draw(canvas)
        }
        canvas.restore()

        // Pass 2: crisp shadow-free fill on top for razor-sharp edges on bright and dark frames.
        canvas.save()
        canvas.translate(layoutLeft, primaryTop)
        primaryFillLayout.draw(canvas)
        if (originalFillLayout != null) {
            canvas.translate(0f, originalOffsetY)
            originalFillLayout.draw(canvas)
        }
        canvas.restore()

        return true
    }

    fun release() {
        if (!bitmap.isRecycled) {
            bitmap.recycle()
        }
    }

    private fun buildLayout(text: String, paint: TextPaint): StaticLayout {
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, maxTextWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.08f)
            .build()
    }

    companion object {
        private const val PRIMARY_SHADOW_RADIUS = 3f
        private const val PRIMARY_SHADOW_DY = 1.5f
        private const val ORIGINAL_SHADOW_RADIUS = 2.5f
        private const val ORIGINAL_SHADOW_DY = 1.2f
    }
}
