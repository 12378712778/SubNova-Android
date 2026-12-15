package com.subnova.app.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.subnova.app.MainActivity
import com.subnova.app.data.SubtitleRepository
import com.subnova.app.model.ServiceStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class SubtitleTileService : TileService() {

    private var listeningScope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        listeningScope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        listeningScope = scope
        scope.launch {
            SubtitleRepository.status.collect { status ->
                refreshTileState(status)
            }
        }
    }

    override fun onStopListening() {
        listeningScope?.cancel()
        listeningScope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val st = SubtitleRepository.status.value
        val running = isRunningStatus(st)
        if (running) {
            stopService(Intent(this, SubtitleForegroundService::class.java))
            qsTile?.apply {
                state = Tile.STATE_INACTIVE
                updateTile()
            }
        } else {
            if (isLocked) {
                unlockAndRun { launchCaptureActivity() }
            } else {
                launchCaptureActivity()
            }
        }
    }

    private fun launchCaptureActivity() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra("auto_start_capture", true)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                1001,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refreshTileState(status: ServiceStatus = SubtitleRepository.status.value) {
        val tile = qsTile ?: return
        val running = isRunningStatus(status)
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }

    private fun isRunningStatus(st: ServiceStatus): Boolean {
        return st == ServiceStatus.LISTENING ||
            st == ServiceStatus.TRANSLATING ||
            st == ServiceStatus.PAUSED ||
            st == ServiceStatus.LOADING_MODEL ||
            st == ServiceStatus.EXTRACTING
    }
}
