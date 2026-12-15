package com.subnova.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.text.LineBreaker
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.MainThread
import com.subnova.app.model.AppSettings
import com.subnova.app.model.ServiceStatus
import com.subnova.app.model.SubtitleLine
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * v9.0 Cinema-grade Dual-Window Subtitle Overlay:
 * - Never auto-hides; smoothly dims pill to 0.45 alpha after 10s silence, snaps to 1.0 on speech.
 * - Clears transient loading status text ("加载中…", "释放模型…", "正在…") immediately when LISTENING begins.
 * - Stores separate Y-ratio for portrait vs landscape with safe-area & system-insets clamping.
 * - Excludes right-edge capsule from Android system edge-back gestures and auto-collapses on outside touch.
 */
class SubtitleOverlayController(
    private val context: Context,
    private val onTogglePause: () -> Unit,
    private val onToggleLock: () -> Unit,
    private val onToggleBilingual: () -> Unit,
    private val onStopRequested: () -> Unit
) {
    companion object {
        private const val TAG = "SubtitleOverlayCtrl"
        private const val OVERLAY_ADD_FAILED_MSG = "悬浮窗创建失败，请检查悬浮窗权限"
    }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val overlayPrefs = context.getSharedPreferences("subnova_overlay_pos", Context.MODE_PRIVATE)

    // Window 1: Subtitle Pill
    private var pillContainer: LinearLayout? = null
    private var originalView: TextView? = null
    private var translatedView: TextView? = null
    private var pillParams: WindowManager.LayoutParams? = null
    private var pillBg: GradientDrawable? = null

    // Window 2: Floating Edge Control Capsule
    private var capsuleRoot: LinearLayout? = null
    private var capsuleBar: LinearLayout? = null
    private var handleBtn: TextView? = null
    private var lockBtn: TextView? = null
    private var pauseBtn: TextView? = null
    private var bilingualBtn: TextView? = null
    private var capsuleParams: WindowManager.LayoutParams? = null

    private var isShown = false
    private var isLocked = false
    private var isPaused = false
    @Volatile private var showBilingual = true
    private var isMenuExpanded = false
    private var lastLandscape = false
    @Volatile private var lastStreamPostMs = 0L
    @Volatile private var lastStreamOriginal: String = ""
    private var lastOriginalText: String = ""
    private var lastTranslatedText: String = ""
    @Volatile private var isDraftStyle: Boolean = false
    private val subtitleSeq = AtomicLong(0L)
    private val streamLock = Any()
    private var pendingStreamOriginal: String? = null
    private var pendingStreamTranslated: String? = null
    private var pendingStreamIsDraft: Boolean = false
    private var pendingStreamSeq: Long = 0L

    private val flushPendingStreamRunnable = Runnable {
        val orig: String
        val trans: String
        val draft: Boolean
        val seq: Long
        synchronized(streamLock) {
            orig = pendingStreamOriginal ?: return@Runnable
            trans = pendingStreamTranslated ?: return@Runnable
            draft = pendingStreamIsDraft
            seq = pendingStreamSeq
            pendingStreamOriginal = null
            pendingStreamTranslated = null
        }
        if (seq != subtitleSeq.get()) return@Runnable
        lastStreamPostMs = SystemClock.uptimeMillis()
        lastStreamOriginal = orig
        renderSubtitleText(orig, trans, asDraft = draft)
    }

    private val idleDimPillRunnable = Runnable {
        pillContainer?.animate()
            ?.alpha(0.45f)
            ?.setDuration(350L)
            ?.start()
    }

    private val dimCapsuleRunnable = Runnable {
        if (!isMenuExpanded) {
            capsuleRoot?.animate()?.alpha(0.28f)?.setDuration(250L)?.start()
        }
    }

    @MainThread
    @SuppressLint("ClickableViewAccessibility")
    fun show(settings: AppSettings, onError: ((String) -> Unit)? = null): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return showOnMainThread(settings, onError)
        }
        val latch = CountDownLatch(1)
        val result = AtomicBoolean(false)
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.post {
            try {
                result.set(showOnMainThread(settings, onError))
            } finally {
                latch.countDown()
            }
        }
        return try {
            if (latch.await(3L, TimeUnit.SECONDS)) {
                result.get()
            } else {
                Log.e(TAG, "Timed out waiting for overlay show on main thread")
                onError?.invoke(OVERLAY_ADD_FAILED_MSG)
                false
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showOnMainThread(settings: AppSettings, onError: ((String) -> Unit)?): Boolean {
        mainHandler.removeCallbacksAndMessages(null)
        showBilingual = settings.showBilingual
        if (isShown) {
            applySettings(settings)
            return true
        }

        return try {
            createSubtitlePillWindow(settings)
            createEdgeCapsuleWindow()
            isShown = true
            scheduleCapsuleDim()
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to add overlay window", t)
            cleanupWindowsOnMainThread()
            onError?.invoke(OVERLAY_ADD_FAILED_MSG)
            false
        }
    }

    private fun getDisplaySize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val windowMetrics = windowManager.currentWindowMetrics
            val bounds = windowMetrics.bounds
            val insets = windowMetrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            val usableW = (bounds.width() - insets.left - insets.right).coerceAtLeast(1)
            val usableH = (bounds.height() - insets.top - insets.bottom).coerceAtLeast(1)
            usableW to usableH
        } else {
            val dm = context.resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun isLandscapeNow(): Boolean {
        val (screenW, screenH) = getDisplaySize()
        return screenW > screenH
    }

    private fun computePillWidthPx(): Int {
        val (screenW, screenH) = getDisplaySize()
        return if (screenW > screenH) {
            min((screenW * 0.75f).roundToInt(), dp(600))
        } else {
            (screenW * 0.94f).roundToInt()
        }
    }

    private fun loadSavedY(isLand: Boolean): Int {
        val (_, screenH) = getDisplaySize()
        val key = if (isLand) "pill_y_ratio_land" else "pill_y_ratio_port"
        val defaultRatio = if (isLand) 0.08f else 0.14f
        val ratio = overlayPrefs.getFloat(key, defaultRatio).coerceIn(0.03f, 0.80f)
        val maxY = (screenH - dp(120)).coerceAtLeast(dp(12))
        return (screenH * ratio).roundToInt().coerceIn(dp(12), maxY)
    }

    private fun clampCapsuleToScreenBounds(screenW: Int, screenH: Int) {
        val capsule = capsuleRoot ?: return
        val cParams = capsuleParams ?: return
        val maxOffX = (screenW - dp(48)).coerceAtLeast(0)
        val maxOffY = (screenH / 2 - dp(48)).coerceAtLeast(0)
        cParams.x = cParams.x.coerceIn(0, maxOffX)
        cParams.y = cParams.y.coerceIn(-maxOffY, maxOffY)
        runCatching { windowManager.updateViewLayout(capsule, cParams) }
    }

    fun onConfigurationChanged() {
        mainHandler.post {
            if (!isShown) return@post
            val (screenW, screenH) = getDisplaySize()
            val isLand = screenW > screenH
            lastLandscape = isLand

            val container = pillContainer
            val pParams = pillParams
            if (container != null && pParams != null) {
                pParams.width = computePillWidthPx()
                pParams.y = loadSavedY(isLand)
                runCatching { windowManager.updateViewLayout(container, pParams) }
            }

            clampCapsuleToScreenBounds(screenW, screenH)
        }
    }

    private fun syncOrientationLayoutIfNeeded() {
        val container = pillContainer ?: return
        val params = pillParams ?: return
        val (screenW, screenH) = getDisplaySize()
        val isLand = screenW > screenH
        if (isLand != lastLandscape) {
            lastLandscape = isLand
            params.width = computePillWidthPx()
            params.y = loadSavedY(isLand)
            runCatching { windowManager.updateViewLayout(container, params) }
            clampCapsuleToScreenBounds(screenW, screenH)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createSubtitlePillWindow(settings: AppSettings) {
        lastLandscape = isLandscapeNow()

        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (isLocked) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }

        val params = WindowManager.LayoutParams(
            computePillWidthPx(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = loadSavedY(lastLandscape)
            alpha = 1.0f
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        pillParams = params

        val drawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14).toFloat()
            setColor(bgColorFor(settings.bgOpacity))
            setStroke(dp(1), Color.argb(36, 255, 255, 255))
        }
        pillBg = drawable

        val origTv = TextView(context).apply {
            setTextColor(Color.parseColor("#B8D0D4DC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, (settings.fontSizeSp - 6f).coerceAtLeast(12f))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            text = ""
        }
        originalView = origTv

        val transTv = TextView(context).apply {
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, settings.fontSizeSp)
            setShadowLayer(3.5f, 0f, 1.5f, Color.argb(210, 0, 0, 0))
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_HORIZONTAL
            breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
            setPadding(0, dp(2), 0, 0)
            text = "就绪"
        }
        translatedView = transTv

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(10))
            background = drawable
            addView(origTv)
            addView(transTv)
        }
        pillContainer = container

        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        var startY = 0
        var touchY = 0f
        var hasMoved = false
        container.setOnTouchListener { _, event ->
            val (_, screenH) = getDisplaySize()
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startY = params.y
                    touchY = event.rawY
                    hasMoved = false
                    revealPill(scheduleIdleDim = false)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaY = event.rawY - touchY
                    if (!hasMoved && kotlin.math.abs(deltaY) > touchSlop) {
                        hasMoved = true
                    }
                    if (hasMoved) {
                        val maxY = (screenH - dp(120)).coerceAtLeast(dp(12))
                        params.y = (startY - deltaY.roundToInt()).coerceIn(dp(12), maxY)
                        runCatching { windowManager.updateViewLayout(container, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (hasMoved) {
                        val isLand = isLandscapeNow()
                        val key = if (isLand) "pill_y_ratio_land" else "pill_y_ratio_port"
                        val ratio = (params.y.toFloat() / screenH.coerceAtLeast(1)).coerceIn(0.03f, 0.80f)
                        overlayPrefs.edit().putFloat(key, ratio).apply()
                        hasMoved = false
                    }
                    scheduleIdleDim()
                    true
                }
                else -> false
            }
        }

        windowManager.addView(container, params)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createEdgeCapsuleWindow() {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            x = dp(6)
            y = dp(40)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        capsuleParams = params

        val capsuleBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(18).toFloat()
            setColor(Color.argb(190, 18, 22, 30))
            setStroke(dp(1), Color.argb(60, 255, 255, 255))
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = capsuleBg
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        capsuleRoot = root

        root.addOnLayoutChangeListener { v, left, top, right, bottom, _, _, _, _ ->
            val w = right - left
            val h = bottom - top
            if (w > 0 && h > 0) {
                v.systemGestureExclusionRects = listOf(Rect(0, 0, w, h))
            }
        }

        root.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_OUTSIDE && isMenuExpanded) {
                setCapsuleMenuExpanded(false)
                true
            } else {
                false
            }
        }

        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        capsuleBar = bar

        pauseBtn = makeMiniBtn(if (isPaused) "继续" else "暂停") {
            onTogglePause()
            scheduleCapsuleDim()
        }
        lockBtn = makeMiniBtn(if (isLocked) "解锁" else "锁定") {
            onToggleLock()
            scheduleCapsuleDim()
        }
        updateLockButtonUi()
        bilingualBtn = makeMiniBtn(if (showBilingual) "双语" else "仅中") {
            onToggleBilingual()
            scheduleCapsuleDim()
        }

        val stopBtn = makeMiniBtn("关闭") {
            onStopRequested()
        }

        bar.addView(pauseBtn)
        bar.addView(lockBtn)
        bar.addView(bilingualBtn)
        bar.addView(stopBtn)

        val handle = TextView(context).apply {
            text = "字"
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            minWidth = dp(42)
            minHeight = dp(42)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        handleBtn = handle

        var downY = 0f
        var startParamY = 0
        var dragged = false
        handle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    mainHandler.removeCallbacks(dimCapsuleRunnable)
                    root.alpha = 1f
                    downY = event.rawY
                    startParamY = params.y
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (event.rawY - downY).roundToInt()
                    if (kotlin.math.abs(dy) > dp(6)) {
                        dragged = true
                        val (_, screenH) = getDisplaySize()
                        val maxOff = (screenH / 2 - dp(48)).coerceAtLeast(0)
                        params.y = (startParamY + dy).coerceIn(-maxOff, maxOff)
                        runCatching { windowManager.updateViewLayout(root, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) {
                        setCapsuleMenuExpanded(!isMenuExpanded)
                    } else {
                        dragged = false
                        scheduleCapsuleDim()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    dragged = false
                    scheduleCapsuleDim()
                    true
                }
                else -> false
            }
        }

        root.addView(bar)
        root.addView(handle)
        windowManager.addView(root, params)
    }

    private fun setCapsuleMenuExpanded(expanded: Boolean) {
        if (isMenuExpanded == expanded) return
        isMenuExpanded = expanded
        capsuleBar?.visibility = if (expanded) View.VISIBLE else View.GONE
        handleBtn?.text = if (expanded) "×" else "字"
        val root = capsuleRoot
        val params = capsuleParams
        if (root != null && params != null) {
            params.flags = if (expanded) {
                params.flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            } else {
                params.flags and WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH.inv()
            }
            runCatching { windowManager.updateViewLayout(root, params) }
        }
        if (expanded) {
            mainHandler.removeCallbacks(dimCapsuleRunnable)
            root?.alpha = 1f
        } else {
            scheduleCapsuleDim()
        }
    }

    private fun makeMiniBtn(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.parseColor("#E6F0FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            minWidth = dp(42)
            minHeight = dp(42)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener { onClick() }
        }
    }

    private fun updateLockButtonUi() {
        lockBtn?.apply {
            text = if (isLocked) "解锁" else "锁定"
            setTextColor(if (isLocked) Color.parseColor("#FFD54F") else Color.parseColor("#E6F0FF"))
            typeface = if (isLocked) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }

    fun applySettings(settings: AppSettings) {
        mainHandler.post {
            showBilingual = settings.showBilingual
            pillBg?.setColor(bgColorFor(settings.bgOpacity))
            translatedView?.setTextSize(TypedValue.COMPLEX_UNIT_SP, settings.fontSizeSp)
            originalView?.setTextSize(
                TypedValue.COMPLEX_UNIT_SP,
                (settings.fontSizeSp - 6f).coerceAtLeast(12f)
            )
            originalView?.visibility = if (showBilingual && lastOriginalText.isNotBlank()) View.VISIBLE else View.GONE
            bilingualBtn?.text = if (showBilingual) "双语" else "仅中"
        }
    }

    fun setLocked(locked: Boolean) {
        mainHandler.post {
            isLocked = locked
            val container = pillContainer
            val params = pillParams
            if (container != null && params != null) {
                params.flags = if (locked) {
                    params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                } else {
                    params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                }
                runCatching { windowManager.updateViewLayout(container, params) }
            }
            updateLockButtonUi()
        }
    }

    fun setPaused(paused: Boolean) {
        mainHandler.post {
            isPaused = paused
            pauseBtn?.text = if (paused) "继续" else "暂停"
        }
    }

    fun updateStatus(status: ServiceStatus, detail: String = "") {
        mainHandler.post {
            syncOrientationLayoutIfNeeded()
            when (status) {
                ServiceStatus.EXTRACTING, ServiceStatus.LOADING_MODEL, ServiceStatus.ERROR -> {
                    revealPill(scheduleIdleDim = false)
                    originalView?.visibility = View.GONE
                    isDraftStyle = false
                    translatedView?.alpha = 1f
                    translatedView?.typeface = Typeface.DEFAULT_BOLD
                    translatedView?.setTextColor(Color.WHITE)
                    val msg = detail.ifBlank { status.label }
                    lastOriginalText = ""
                    lastTranslatedText = msg
                    translatedView?.text = msg
                }
                ServiceStatus.LISTENING -> {
                    revealPill(scheduleIdleDim = true)
                    val isTransient = lastTranslatedText.isBlank() ||
                        lastTranslatedText == "加载中…" ||
                        lastTranslatedText == "释放模型…" ||
                        lastTranslatedText == "就绪" ||
                        lastTranslatedText.startsWith("正在")
                    if (detail.isNotBlank()) {
                        originalView?.visibility = View.GONE
                        isDraftStyle = false
                        translatedView?.alpha = 1f
                        translatedView?.typeface = Typeface.DEFAULT_BOLD
                        translatedView?.setTextColor(Color.WHITE)
                        lastOriginalText = ""
                        lastTranslatedText = detail
                        translatedView?.text = detail
                    } else if (isTransient) {
                        originalView?.visibility = View.GONE
                        isDraftStyle = false
                        translatedView?.alpha = 1f
                        translatedView?.typeface = Typeface.DEFAULT_BOLD
                        translatedView?.setTextColor(Color.WHITE)
                        lastOriginalText = ""
                        lastTranslatedText = "就绪"
                        translatedView?.text = "就绪"
                    }
                }
                else -> {}
            }
        }
    }

    /**
     * Immediately displays recognized Japanese (~63ms) on the top line while keeping
     * the current Chinese subtitle crisp white (alpha = 1.0f) until new translation streams in.
     */
    fun updateRecognizedOriginal(original: String) {
        if (original.isBlank()) return
        val seq = subtitleSeq.get()
        lastStreamPostMs = 0L
        if (!showBilingual) return
        mainHandler.post {
            if (seq != subtitleSeq.get()) return@post
            if (!showBilingual) return@post
            syncOrientationLayoutIfNeeded()
            revealPill(scheduleIdleDim = true)
            if (originalView?.visibility != View.VISIBLE) {
                originalView?.visibility = View.VISIBLE
            }
            if (lastOriginalText != original) {
                lastOriginalText = original
                originalView?.text = original
            }
            if (lastTranslatedText == "加载中…" ||
                lastTranslatedText == "就绪" ||
                lastTranslatedText == "释放模型…" ||
                lastTranslatedText.startsWith("正在")
            ) {
                lastTranslatedText = "…"
                translatedView?.text = "…"
            }
        }
    }

    private fun cancelPendingStream() {
        synchronized(streamLock) {
            pendingStreamOriginal = null
            pendingStreamTranslated = null
        }
        mainHandler.removeCallbacks(flushPendingStreamRunnable)
    }

    private fun renderSubtitleText(original: String, translated: String, asDraft: Boolean) {
        syncOrientationLayoutIfNeeded()
        revealPill(scheduleIdleDim = true)
        val wantOrigVis = if (showBilingual && original.isNotBlank()) View.VISIBLE else View.GONE
        if (originalView?.visibility != wantOrigVis) originalView?.visibility = wantOrigVis
        if (lastOriginalText != original) {
            lastOriginalText = original
            originalView?.text = original
        }
        if (asDraft) {
            if (!isDraftStyle) {
                isDraftStyle = true
                translatedView?.alpha = 0.85f
                translatedView?.setTypeface(null, Typeface.ITALIC)
                translatedView?.setTextColor(Color.parseColor("#D8E6F5"))
            }
        } else {
            if (isDraftStyle) {
                isDraftStyle = false
                translatedView?.alpha = 1f
                translatedView?.typeface = Typeface.DEFAULT_BOLD
                translatedView?.setTextColor(Color.WHITE)
            }
        }
        val t = translated.ifBlank { "…" }
        if (lastTranslatedText != t) {
            lastTranslatedText = t
            translatedView?.text = t
        }
    }

    fun updateDraftSubtitle(original: String, draftTranslated: String, force: Boolean = false) {
        val seq = subtitleSeq.get()
        val now = SystemClock.uptimeMillis()
        val elapsed = now - lastStreamPostMs
        if (!force && original == lastStreamOriginal && elapsed < 85L) {
            synchronized(streamLock) {
                if (seq != subtitleSeq.get()) return
                pendingStreamOriginal = original
                pendingStreamTranslated = draftTranslated
                pendingStreamIsDraft = true
                pendingStreamSeq = seq
            }
            mainHandler.removeCallbacks(flushPendingStreamRunnable)
            mainHandler.postDelayed(flushPendingStreamRunnable, (85L - elapsed).coerceAtLeast(1L))
            return
        }
        cancelPendingStream()
        if (seq != subtitleSeq.get()) return
        lastStreamPostMs = now
        lastStreamOriginal = original
        mainHandler.post {
            if (seq != subtitleSeq.get()) return@post
            renderSubtitleText(original, draftTranslated, asDraft = true)
        }
    }

    fun updateStreamingTranslation(original: String, partialTranslated: String) {
        val seq = subtitleSeq.get()
        val now = SystemClock.uptimeMillis()
        val elapsed = now - lastStreamPostMs
        if (!isDraftStyle && original == lastStreamOriginal && elapsed < 85L) {
            synchronized(streamLock) {
                if (seq != subtitleSeq.get()) return
                pendingStreamOriginal = original
                pendingStreamTranslated = partialTranslated
                pendingStreamIsDraft = false
                pendingStreamSeq = seq
            }
            mainHandler.removeCallbacks(flushPendingStreamRunnable)
            mainHandler.postDelayed(flushPendingStreamRunnable, (85L - elapsed).coerceAtLeast(1L))
            return
        }
        cancelPendingStream()
        if (seq != subtitleSeq.get()) return
        lastStreamPostMs = now
        lastStreamOriginal = original
        mainHandler.post {
            if (seq != subtitleSeq.get()) return@post
            renderSubtitleText(original, partialTranslated, asDraft = false)
        }
    }

    fun updateSubtitle(line: SubtitleLine) {
        subtitleSeq.incrementAndGet()
        cancelPendingStream()
        lastStreamPostMs = 0L
        lastStreamOriginal = ""
        mainHandler.post {
            syncOrientationLayoutIfNeeded()
            revealPill(scheduleIdleDim = true)
            val wantOrigVis = if (showBilingual && line.original.isNotBlank()) View.VISIBLE else View.GONE
            if (originalView?.visibility != wantOrigVis) originalView?.visibility = wantOrigVis
            if (lastOriginalText != line.original) {
                lastOriginalText = line.original
                originalView?.text = line.original
            }
            if (isDraftStyle) {
                isDraftStyle = false
                translatedView?.alpha = 1f
                translatedView?.typeface = Typeface.DEFAULT_BOLD
                translatedView?.setTextColor(Color.WHITE)
            }
            val t = line.translated.ifBlank { line.original }
            if (lastTranslatedText != t) {
                lastTranslatedText = t
                translatedView?.text = t
            }
        }
    }

    private fun revealPill(scheduleIdleDim: Boolean) {
        val c = pillContainer ?: return
        if (c.visibility != View.VISIBLE || c.alpha < 0.99f) {
            c.animate().cancel()
            c.visibility = View.VISIBLE
            c.alpha = 1f
        }
        if (scheduleIdleDim) {
            scheduleIdleDim()
        } else {
            mainHandler.removeCallbacks(idleDimPillRunnable)
        }
    }

    private fun scheduleIdleDim() {
        mainHandler.removeCallbacks(idleDimPillRunnable)
        mainHandler.postDelayed(idleDimPillRunnable, 10_000L)
    }

    private fun scheduleCapsuleDim() {
        mainHandler.removeCallbacks(dimCapsuleRunnable)
        mainHandler.postDelayed(dimCapsuleRunnable, 3000L)
    }

    private fun cleanupWindowsOnMainThread() {
        mainHandler.removeCallbacks(idleDimPillRunnable)
        mainHandler.removeCallbacks(dimCapsuleRunnable)
        pillContainer?.animate()?.cancel()
        capsuleRoot?.animate()?.cancel()
        pillContainer?.let { runCatching { windowManager.removeView(it) } }
        capsuleRoot?.let { runCatching { windowManager.removeView(it) } }
        pillContainer = null
        originalView = null
        translatedView = null
        pillBg = null
        pillParams = null
        capsuleRoot = null
        capsuleBar = null
        capsuleParams = null
        handleBtn = null
        lockBtn = null
        pauseBtn = null
        bilingualBtn = null
        lastOriginalText = ""
        lastTranslatedText = ""
        isDraftStyle = false
        isShown = false
        isLocked = false
        isMenuExpanded = false
        isPaused = false
    }

    fun hide() {
        subtitleSeq.incrementAndGet()
        cancelPendingStream()
        lastStreamPostMs = 0L
        lastStreamOriginal = ""
        mainHandler.removeCallbacksAndMessages(null)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            cleanupWindowsOnMainThread()
        } else {
            mainHandler.post {
                cleanupWindowsOnMainThread()
            }
        }
    }

    private fun bgColorFor(opacity: Float): Int {
        val alpha = (opacity.coerceIn(0.25f, 0.92f) * 255).roundToInt()
        return Color.argb(alpha, 11, 13, 18)
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).roundToInt()
    }
}
