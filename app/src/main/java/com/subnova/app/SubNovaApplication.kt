package com.subnova.app

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import android.os.Bundle
import com.subnova.app.ai.WarmupCoordinator
import com.subnova.app.data.SubtitleRepository

class SubNovaApplication : Application(), Application.ActivityLifecycleCallbacks {

    companion object {
        const val PREFS_OFFLINE_STATE = "subnova_offline_state"
        const val KEY_OFFLINE_RUNNING = "offline_running"
        const val KEY_LAST_URI = "last_uri"
        const val KEY_LAST_USE_HQ = "last_use_hq"
    }

    private var startedActivityCount = 0

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(this)
        reportUnexpectedOfflineExitIfAny()
    }

    private fun reportUnexpectedOfflineExitIfAny() {
        val prefs = getSharedPreferences(PREFS_OFFLINE_STATE, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_OFFLINE_RUNNING, false)) return
        prefs.edit().putBoolean(KEY_OFFLINE_RUNNING, false).apply()

        val wasHq = prefs.getBoolean(KEY_LAST_USE_HQ, false)
        val modeLabel = if (wasHq) "4B 高精度模式" else "1.5B 模式"
        val diagnosticMsg = buildOfflineExitDiagnostic(modeLabel)
        SubtitleRepository.updateVideoProgress {
            it.copy(
                isRunning = false,
                error = diagnosticMsg,
                stageText = "上次后台任务意外中断"
            )
        }
    }

    private fun buildOfflineExitDiagnostic(modeLabel: String): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val exitInfo = runCatching {
                val am = getSystemService(ActivityManager::class.java)
                am?.getHistoricalProcessExitReasons(packageName, 0, 1)?.firstOrNull()
            }.getOrNull()

            if (exitInfo != null) {
                val reasonText = translateExitReason(exitInfo.reason)
                val rssMb = exitInfo.rss / 1024L
                val rssPart = if (rssMb > 0L) "，退出时内存约 ${rssMb}MB" else ""
                val desc = exitInfo.description
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.take(120)
                val descPart = if (desc != null) "（$desc）" else ""
                return "上次离线任务（$modeLabel）意外中断：$reasonText$rssPart$descPart"
            }
        }
        return "上次离线任务（$modeLabel）在后台意外中断，请重新尝试。"
    }

    private fun translateExitReason(reason: Int): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            reason == ApplicationExitInfo.REASON_FREEZER
        ) {
            return "系统后台省电/冻结强杀"
        }
        return when (reason) {
            ApplicationExitInfo.REASON_LOW_MEMORY -> "内存不足被系统回收(LMKD)"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "系统后台省电/高耗资源强杀"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "底层 Native 崩溃"
            ApplicationExitInfo.REASON_CRASH -> "应用异常崩溃"
            ApplicationExitInfo.REASON_ANR -> "无响应(ANR)"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "用户手动划掉进程"
            ApplicationExitInfo.REASON_USER_STOPPED -> "用户或系统强行停止"
            ApplicationExitInfo.REASON_SIGNALED -> "收到系统终止信号"
            ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "依赖进程意外终止"
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "权限变更导致进程重启"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "进程初始化失败"
            else -> "系统异常终止 (code=$reason)"
        }
    }

    override fun onActivityCreated(a: Activity, s: Bundle?) = Unit

    override fun onActivityStarted(activity: Activity) {
        startedActivityCount++
        WarmupCoordinator.onAppForegrounded(this)
    }

    override fun onActivityStopped(activity: Activity) {
        startedActivityCount = (startedActivityCount - 1).coerceAtLeast(0)
        if (startedActivityCount == 0 && !activity.isChangingConfigurations) {
            WarmupCoordinator.onAppBackgrounded()
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                level == ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
            ) {
                WarmupCoordinator.scheduleIdleEviction(delayMs = 120_000L)
            }
        } else {
            when {
                level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                    WarmupCoordinator.scheduleIdleEviction(delayMs = 120_000L)
                }
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                    WarmupCoordinator.releaseAllOnMemoryPressure()
                }
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        WarmupCoordinator.releaseAllOnMemoryPressure()
    }

    override fun onActivityResumed(a: Activity) = Unit
    override fun onActivityPaused(a: Activity) = Unit
    override fun onActivitySaveInstanceState(a: Activity, out: Bundle) = Unit
    override fun onActivityDestroyed(a: Activity) = Unit
}
