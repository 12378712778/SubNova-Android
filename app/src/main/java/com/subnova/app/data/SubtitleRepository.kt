package com.subnova.app.data

import com.subnova.app.model.LocalVideoProgress
import com.subnova.app.model.ServiceStatus
import com.subnova.app.model.SubtitleLine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

object SubtitleRepository {
    private val _status = MutableStateFlow(ServiceStatus.IDLE)
    val status: StateFlow<ServiceStatus> = _status.asStateFlow()

    private val _initMessage = MutableStateFlow<String?>(null)
    val initMessage: StateFlow<String?> = _initMessage.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _isOverlayLocked = MutableStateFlow(false)
    val isOverlayLocked: StateFlow<Boolean> = _isOverlayLocked.asStateFlow()

    private val _history = MutableStateFlow<List<SubtitleLine>>(emptyList())
    val history: StateFlow<List<SubtitleLine>> = _history.asStateFlow()

    private val _videoProgress = MutableStateFlow(LocalVideoProgress())
    val videoProgress: StateFlow<LocalVideoProgress> = _videoProgress.asStateFlow()

    private val _videoSourceDisplayName = MutableStateFlow<String?>(null)
    val videoSourceDisplayName: StateFlow<String?> = _videoSourceDisplayName.asStateFlow()

    private var sessionStartEpochMs: Long = System.currentTimeMillis()

    fun resetSession() {
        sessionStartEpochMs = System.currentTimeMillis()
        _history.value = emptyList()
        _lastError.value = null
    }

    fun sessionElapsedMs(): Long = (System.currentTimeMillis() - sessionStartEpochMs).coerceAtLeast(0L)

    fun setStatus(newStatus: ServiceStatus, errorMsg: String? = null) {
        _status.value = newStatus
        _lastError.value = if (newStatus == ServiceStatus.ERROR) errorMsg else null
        if (newStatus != ServiceStatus.ERROR) {
            _initMessage.value = errorMsg?.takeIf { it.isNotBlank() }
        }
    }

    fun updateStatus(newStatus: ServiceStatus, message: String? = null) {
        setStatus(newStatus, message)
    }

    fun setInitMessage(msg: String?) {
        _initMessage.value = msg
    }

    fun setOverlayLocked(locked: Boolean) {
        _isOverlayLocked.value = locked
    }

    fun appendSubtitle(line: SubtitleLine) {
        _history.update { list -> (list + line).takeLast(1200) }
    }

    fun appendLine(line: SubtitleLine) {
        appendSubtitle(line)
    }

    fun recentContext(maxLines: Int = 4): List<SubtitleLine> = _history.value.takeLast(maxLines)

    fun updateVideoProgress(updater: (LocalVideoProgress) -> LocalVideoProgress) {
        _videoProgress.update(updater)
    }

    fun setVideoSourceDisplayName(name: String?) {
        _videoSourceDisplayName.value = name?.takeIf { it.isNotBlank() }
    }
}
