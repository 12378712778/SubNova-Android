package com.subnova.app

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.subnova.app.ai.SubtitleEngine
import com.subnova.app.ai.SubtitleEngineHolder
import com.subnova.app.ai.WarmupCoordinator
import com.subnova.app.data.SettingsStore
import com.subnova.app.data.SubtitleRepository
import com.subnova.app.model.AppSettings
import com.subnova.app.model.LocalVideoProgress
import com.subnova.app.model.ServiceStatus
import com.subnova.app.service.SubtitleForegroundService
import com.subnova.app.video.OfflineVideoSubtitleService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    companion object {
        private const val STATE_PENDING_VIDEO_URI = "state_pending_video_uri"
        private const val STATE_PENDING_VIDEO_NAME = "state_pending_video_name"
        private const val STATE_PENDING_LOCAL_USE_HQ = "state_pending_local_use_hq"
        private const val STATE_SELECTED_TAB = "state_selected_tab"
    }

    private lateinit var settingsStore: SettingsStore
    private lateinit var settingsPrefs: SharedPreferences
    private lateinit var offlineEngine: SubtitleEngine

    private val settingsState = mutableStateOf(AppSettings())
    private val hasHqTranslatorState = mutableStateOf<Boolean?>(null)
    private val selectedTabState = mutableIntStateOf(0)
    private val pendingVideoUriState = mutableStateOf<Uri?>(null)
    private val pendingVideoNameState = mutableStateOf<String?>(null)
    private var pendingLocalUseHq = false

    private val settingsPrefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (::settingsStore.isInitialized) {
            runOnUiThread {
                settingsState.value = settingsStore.load()
            }
        }
    }

    private var offlineNotifPrompted = false
    private var pendingOfflineStartAction: (() -> Unit)? = null
    private var pendingReturnToBackAfterCaptureStart = false

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Settings.canDrawOverlays(this)) {
            startSubtitleFlow()
        } else {
            pendingReturnToBackAfterCaptureStart = false
        }
    }

    private val offlineNotifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        val action = pendingOfflineStartAction
        pendingOfflineStartAction = null
        action?.invoke()
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            requestAudioProjection()
        } else {
            pendingReturnToBackAfterCaptureStart = false
            Toast.makeText(this, "需要录音权限才能捕获视频音频", Toast.LENGTH_LONG).show()
        }
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val intent = Intent(this, SubtitleForegroundService::class.java).apply {
                action = SubtitleForegroundService.ACTION_START
                putExtra(SubtitleForegroundService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(SubtitleForegroundService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, intent)
            if (pendingReturnToBackAfterCaptureStart) {
                pendingReturnToBackAfterCaptureStart = false
                moveTaskToBack(true)
            }
        } else {
            pendingReturnToBackAfterCaptureStart = false
            Toast.makeText(this, "已取消录屏授权", Toast.LENGTH_SHORT).show()
        }
    }

    private val pickVideoLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            pendingVideoUriState.value = null
            val useHq = pendingLocalUseHq && (hasHqTranslatorState.value == true)
            lifecycleScope.launch {
                val pickedName = withContext(Dispatchers.IO) { queryDisplayName(uri) }
                pendingVideoNameState.value = pickedName
                launchLocalVideoProcessing(uri, useHq, pickedName)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        if (savedInstanceState != null) {
            pendingVideoUriState.value = savedInstanceState
                .getString(STATE_PENDING_VIDEO_URI)
                ?.takeIf { it.isNotBlank() }
                ?.let(Uri::parse)
            pendingVideoNameState.value = savedInstanceState.getString(STATE_PENDING_VIDEO_NAME)
            pendingLocalUseHq = savedInstanceState.getBoolean(STATE_PENDING_LOCAL_USE_HQ, false)
            selectedTabState.intValue = savedInstanceState.getInt(STATE_SELECTED_TAB, 0)
        }
        settingsStore = SettingsStore(this)
        settingsPrefs = getSharedPreferences("subnova_v5_settings", Context.MODE_PRIVATE)
        settingsPrefs.registerOnSharedPreferenceChangeListener(settingsPrefListener)
        settingsState.value = settingsStore.load()
        offlineEngine = SubtitleEngineHolder.get(this)
        if (intent != null &&
            (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0
        ) {
            consumeNavigationTabIntent(intent)
            if (savedInstanceState == null) {
                if (intent.getBooleanExtra("auto_start_capture", false)) {
                    intent.removeExtra("auto_start_capture")
                    pendingReturnToBackAfterCaptureStart = true
                    startSubtitleFlow()
                }
                handleIncomingVideoIntent(intent)
            }
        }

        // Start eager progressive prewarm (VAD + SenseVoice -> Sakura-1.5B) only when starting on Tab 0 (Live Subtitle).
        // Skip when launched directly into Tab 1 (Local Video, e.g. via ACTION_SEND / ACTION_VIEW).
        if (selectedTabState.intValue == 0) {
            WarmupCoordinator.triggerLiveWarmup(this)
        } else {
            WarmupCoordinator.prefetchOfflineLlmFile(this)
        }
        lifecycleScope.launch {
            hasHqTranslatorState.value = withContext(Dispatchers.IO) {
                offlineEngine.hasHighQualityTranslator()
            }
        }

        val scheme = darkColorScheme(
            primary = Color(0xFF6366F1),
            onPrimary = Color.White,
            secondary = Color(0xFF34D399),
            background = Color(0xFF0B1120),
            surface = Color(0xFF111827),
            surfaceVariant = Color(0xFF1E293B)
        )

        val appVersionName = resolveAppVersionName()

        setContent {
            MaterialTheme(colorScheme = scheme) {
                SubNovaApp(
                    appVersionName = appVersionName,
                    settings = settingsState.value,
                    selectedTab = selectedTabState.intValue,
                    onSelectTab = { tab ->
                        selectedTabState.intValue = tab
                        if (tab == 0) {
                            WarmupCoordinator.triggerLiveWarmup(this)
                        } else if (tab == 1) {
                            WarmupCoordinator.prefetchOfflineLlmFile(this)
                        }
                    },
                    hasHqTranslator = hasHqTranslatorState.value,
                    pendingVideoUri = pendingVideoUriState.value,
                    pendingVideoName = pendingVideoNameState.value,
                    onProcessPendingVideo = { useHq ->
                        val uri = pendingVideoUriState.value
                        val name = pendingVideoNameState.value
                        if (uri != null) {
                            pendingVideoUriState.value = null
                            pendingVideoNameState.value = null
                            intent = Intent(this, MainActivity::class.java)
                            launchLocalVideoProcessing(uri, useHq && (hasHqTranslatorState.value == true), name)
                        }
                    },
                    onClearPendingVideo = {
                        pendingVideoUriState.value = null
                        pendingVideoNameState.value = null
                        intent = Intent(this, MainActivity::class.java)
                    },
                    onSaveSettings = { updated ->
                        val prev = settingsStore.load()
                        val cleaned = if (updated.showBilingual == settingsState.value.showBilingual) {
                            updated.copy(showBilingual = prev.showBilingual, preferHighQualityLive = false)
                        } else {
                            updated.copy(preferHighQualityLive = false)
                        }
                        settingsState.value = cleaned
                        settingsStore.save(cleaned)
                        if (prev.sourceLanguage != cleaned.sourceLanguage ||
                            prev.vadMode != cleaned.vadMode ||
                            prev.cpuThreads != cleaned.cpuThreads ||
                            prev.translatorBackend != cleaned.translatorBackend
                        ) {
                            WarmupCoordinator.onLiveSettingsChanged(this, cleaned)
                        }
                        val st = SubtitleRepository.status.value
                        if (st != ServiceStatus.IDLE && st != ServiceStatus.ERROR) {
                            startService(
                                Intent(this, SubtitleForegroundService::class.java)
                                    .setAction(SubtitleForegroundService.ACTION_REFRESH_SETTINGS)
                            )
                        }
                    },
                    onStartRequested = {
                        pendingReturnToBackAfterCaptureStart = false
                        startSubtitleFlow()
                    },
                    onStopRequested = {
                        startService(
                            Intent(this, SubtitleForegroundService::class.java)
                                .setAction(SubtitleForegroundService.ACTION_STOP)
                        )
                    },
                    onPickLocalVideo = { useHq ->
                        pendingLocalUseHq = useHq && (hasHqTranslatorState.value == true)
                        WarmupCoordinator.prefetchOfflineLlmFile(this)
                        pickVideoLauncher.launch(arrayOf("video/*"))
                    },
                    onCancelLocalVideo = {
                        OfflineVideoSubtitleService.cancel(this)
                    }
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PENDING_VIDEO_URI, pendingVideoUriState.value?.toString())
        outState.putString(STATE_PENDING_VIDEO_NAME, pendingVideoNameState.value)
        outState.putBoolean(STATE_PENDING_LOCAL_USE_HQ, pendingLocalUseHq)
        outState.putInt(STATE_SELECTED_TAB, selectedTabState.intValue)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("auto_start_capture", false)) {
            intent.removeExtra("auto_start_capture")
            pendingReturnToBackAfterCaptureStart = true
            startSubtitleFlow()
        }
        consumeNavigationTabIntent(intent)
        handleIncomingVideoIntent(intent)
    }

    private fun consumeNavigationTabIntent(intent: Intent?) {
        if (intent == null) return
        val openLocalVideo = intent.getBooleanExtra("open_local_video_tab", false)
        val requestedTab = intent.getIntExtra("selected_tab", -1)
        if (openLocalVideo || requestedTab == 1) {
            selectedTabState.intValue = 1
            WarmupCoordinator.prefetchOfflineLlmFile(this)
        } else if (requestedTab == 0) {
            selectedTabState.intValue = 0
        }
        if (intent.hasExtra("open_local_video_tab")) {
            intent.removeExtra("open_local_video_tab")
        }
        if (intent.hasExtra("selected_tab")) {
            intent.removeExtra("selected_tab")
        }
    }

    override fun onResume() {
        super.onResume()
        if (::settingsStore.isInitialized) {
            settingsState.value = settingsStore.load()
        }
    }

    override fun onDestroy() {
        if (::settingsPrefs.isInitialized) {
            settingsPrefs.unregisterOnSharedPreferenceChangeListener(settingsPrefListener)
        }
        super.onDestroy()
    }

    private fun handleIncomingVideoIntent(intent: Intent?) {
        if (intent == null) return
        val uri: Uri? = when (intent.action) {
            Intent.ACTION_SEND -> {
                val streamUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                streamUri ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            }
            Intent.ACTION_VIEW -> intent.data
            else -> null
        }
        if (uri == null) return
        if ((intent.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0) {
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }

        val extraName = intent.getStringExtra(Intent.EXTRA_TITLE)?.takeIf { it.isNotBlank() }
            ?: intent.getStringExtra(Intent.EXTRA_SUBJECT)?.takeIf { it.isNotBlank() }

        pendingVideoUriState.value = uri
        pendingVideoNameState.value = extraName ?: "导入的视频"
        selectedTabState.intValue = 1
        WarmupCoordinator.prefetchOfflineLlmFile(this)

        if (extraName == null) {
            lifecycleScope.launch {
                val queriedName = withContext(Dispatchers.IO) { queryDisplayName(uri) }
                if (pendingVideoUriState.value == uri && !queriedName.isNullOrBlank()) {
                    pendingVideoNameState.value = queriedName
                }
            }
        }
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

    private fun runWithOptionalOfflineNotifPermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !offlineNotifPrompted &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            offlineNotifPrompted = true
            pendingOfflineStartAction = action
            offlineNotifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            action()
        }
    }

    private fun launchLocalVideoProcessing(uri: Uri, requestedHq: Boolean, displayName: String? = null) {
        val effectiveHq = requestedHq && (hasHqTranslatorState.value == true)
        val knownName = displayName?.takeIf { it.isNotBlank() }
            ?: pendingVideoNameState.value?.takeIf { it.isNotBlank() }
        runWithOptionalOfflineNotifPermission {
            val st = SubtitleRepository.status.value
            if (st != ServiceStatus.IDLE && st != ServiceStatus.ERROR) {
                startService(
                    Intent(this, SubtitleForegroundService::class.java)
                        .setAction(SubtitleForegroundService.ACTION_STOP)
                )
            }
            if (knownName != null) {
                SubtitleRepository.setVideoSourceDisplayName(knownName)
                OfflineVideoSubtitleService.start(
                    this,
                    uri,
                    useHighQuality = effectiveHq,
                    displayName = knownName
                )
            } else {
                lifecycleScope.launch {
                    val resolvedName = withContext(Dispatchers.IO) { queryDisplayName(uri) }
                    SubtitleRepository.setVideoSourceDisplayName(resolvedName)
                    OfflineVideoSubtitleService.start(
                        this@MainActivity,
                        uri,
                        useHighQuality = effectiveHq,
                        displayName = resolvedName
                    )
                }
            }
        }
    }

    private fun startSubtitleFlow() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先开启悬浮窗权限", Toast.LENGTH_LONG).show()
            overlayPermissionLauncher.launch(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            requestAudioProjection()
        }
    }

    private fun resolveAppVersionName(): String {
        return runCatching {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            pkgInfo.versionName?.takeIf { it.isNotBlank() }
        }.getOrNull() ?: "10.0.0"
    }

    private fun requestAudioProjection() {
        WarmupCoordinator.triggerLiveWarmup(this)
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mgr.createScreenCaptureIntent())
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SubNovaApp(
    appVersionName: String,
    settings: AppSettings,
    selectedTab: Int,
    onSelectTab: (Int) -> Unit,
    hasHqTranslator: Boolean?,
    pendingVideoUri: Uri?,
    pendingVideoName: String?,
    onProcessPendingVideo: (Boolean) -> Unit,
    onClearPendingVideo: () -> Unit,
    onSaveSettings: (AppSettings) -> Unit,
    onStartRequested: () -> Unit,
    onStopRequested: () -> Unit,
    onPickLocalVideo: (Boolean) -> Unit,
    onCancelLocalVideo: () -> Unit
) {
    val status by SubtitleRepository.status.collectAsState()
    val lastError by SubtitleRepository.lastError.collectAsState()
    val videoProgress by SubtitleRepository.videoProgress.collectAsState()
    val isRunning = status != ServiceStatus.IDLE && status != ServiceStatus.ERROR
    var useHighQuality by rememberSaveable { mutableStateOf(false) }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Scaffold(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding(),
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = "SubNova v$appVersionName",
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    windowInsets = WindowInsets(0, 0, 0, 0)
                )
            },
            bottomBar = {
                NavigationBar(windowInsets = WindowInsets(0, 0, 0, 0)) {
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { onSelectTab(0) },
                        icon = { Icon(Icons.Default.Subtitles, null) },
                        label = { Text("实时字幕") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { onSelectTab(1) },
                        icon = { Icon(Icons.Default.Movie, null) },
                        label = { Text("本地导字幕") }
                    )
                }
            }
        ) { padding ->
            Column(modifier = Modifier.fillMaxSize().padding(padding)) {
                if (selectedTab == 0) {
                    LiveTab(
                        settings = settings,
                        status = status,
                        lastError = lastError,
                        isRunning = isRunning,
                        onUpdateSettings = { onSaveSettings(it) },
                        onStart = onStartRequested,
                        onStop = onStopRequested
                    )
                } else {
                    LocalVideoTab(
                        progress = videoProgress,
                        hasHqTranslator = hasHqTranslator,
                        useHighQuality = useHighQuality && (hasHqTranslator == true),
                        onUseHighQualityChange = { useHighQuality = it && (hasHqTranslator == true) },
                        pendingVideoUri = pendingVideoUri,
                        pendingVideoName = pendingVideoName,
                        onProcessPendingVideo = onProcessPendingVideo,
                        onClearPendingVideo = onClearPendingVideo,
                        onPickVideo = onPickLocalVideo,
                        onCancel = onCancelLocalVideo
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveTab(
    settings: AppSettings,
    status: ServiceStatus,
    lastError: String?,
    isRunning: Boolean,
    onUpdateSettings: (AppSettings) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit
) {
    var sliderFontSize by remember(settings.fontSizeSp) { mutableFloatStateOf(settings.fontSizeSp) }
    var sliderBgOpacity by remember(settings.bgOpacity) { mutableFloatStateOf(settings.bgOpacity) }
    val bilingualLabel = when (settings.sourceLanguage) {
        "ja" -> "双语显示（中 + 日）"
        "en" -> "双语显示（中 + 英）"
        "ko" -> "双语显示（中 + 韩）"
        else -> "双语显示（译文 + 原文）"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (isRunning) {
                    Text(
                        text = status.label,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
                if (!lastError.isNullOrBlank()) {
                    Text(lastError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Button(
                    onClick = { if (isRunning) onStop() else onStart() },
                    modifier = Modifier.fillMaxWidth().height(54.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isRunning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                ) {
                    Icon(if (isRunning) Icons.Default.Stop else Icons.Default.PlayArrow, null)
                    Spacer(Modifier.padding(4.dp))
                    Text(
                        text = if (isRunning) "停止字幕" else "开启悬浮字幕",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("视频语言", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    listOf("ja" to "日语", "en" to "英语", "auto" to "自动").forEach { (code, label) ->
                        FilterChip(
                            selected = settings.sourceLanguage == code,
                            onClick = { onUpdateSettings(settings.copy(sourceLanguage = code)) },
                            label = { Text(label) }
                        )
                    }
                }

                Text("断句节奏", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    listOf(0 to "快切", 1 to "标准", 2 to "轻声").forEach { (mode, label) ->
                        FilterChip(
                            selected = settings.vadMode == mode,
                            onClick = { onUpdateSettings(settings.copy(vadMode = mode)) },
                            label = { Text(label) }
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(bilingualLabel, style = MaterialTheme.typography.bodyLarge)
                    Switch(
                        checked = settings.showBilingual,
                        onCheckedChange = { onUpdateSettings(settings.copy(showBilingual = it)) }
                    )
                }

                Column {
                    Text("字号 ${sliderFontSize.toInt()} sp", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = sliderFontSize,
                        onValueChange = { sliderFontSize = it },
                        onValueChangeFinished = { onUpdateSettings(settings.copy(fontSizeSp = sliderFontSize)) },
                        valueRange = 14f..24f
                    )
                }

                Column {
                    Text("背景透明度 ${(sliderBgOpacity * 100).toInt()}%", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = sliderBgOpacity,
                        onValueChange = { sliderBgOpacity = it },
                        onValueChangeFinished = { onUpdateSettings(settings.copy(bgOpacity = sliderBgOpacity)) },
                        valueRange = 0.30f..0.90f
                    )
                }
            }
        }
    }
}

@Composable
private fun LocalVideoTab(
    progress: LocalVideoProgress,
    hasHqTranslator: Boolean?,
    useHighQuality: Boolean,
    onUseHighQualityChange: (Boolean) -> Unit,
    pendingVideoUri: Uri?,
    pendingVideoName: String?,
    onProcessPendingVideo: (Boolean) -> Unit,
    onClearPendingVideo: () -> Unit,
    onPickVideo: (Boolean) -> Unit,
    onCancel: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val powerManager = remember(context) {
        context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    }

    fun checkIgnoringBattery(): Boolean =
        powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: true

    fun checkNotifPerm(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED

    var isIgnoringBattery by remember { mutableStateOf(checkIgnoringBattery()) }
    var hasNotifPerm by remember { mutableStateOf(checkNotifPerm()) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isIgnoringBattery = checkIgnoringBattery()
                hasNotifPerm = checkNotifPerm()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (!isIgnoringBattery || !hasNotifPerm) {
            item(key = "background_permission_banner") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF2B2111))
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "开启「后台无限制」与「通知权限」可防止系统在后台清理或中断视频字幕生成。",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFFDE68A)
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            if (!isIgnoringBattery) {
                                Button(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(
                                                Intent(
                                                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                                    Uri.parse("package:${context.packageName}")
                                                )
                                            )
                                        }.onFailure {
                                            runCatching {
                                                context.startActivity(
                                                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                                )
                                            }
                                        }
                                    },
                                    modifier = Modifier.weight(1f).height(40.dp),
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp)
                                ) {
                                    Text("后台无限制", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (!hasNotifPerm) {
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                            )
                                        }
                                    },
                                    modifier = Modifier.weight(1f).height(40.dp),
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp)
                                ) {
                                    Text("开启通知", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }
        if (pendingVideoUri != null) {
            item(key = "pending_video_card") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = pendingVideoName ?: "导入的视频",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = onClearPendingVideo, enabled = !progress.isRunning) {
                                Icon(Icons.Default.Close, contentDescription = "清除")
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(
                                onClick = { onProcessPendingVideo(false) },
                                enabled = !progress.isRunning,
                                modifier = Modifier.weight(1f).height(44.dp),
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp)
                            ) {
                                Text("1.5B 极速生成", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (hasHqTranslator == true) {
                                OutlinedButton(
                                    onClick = { onProcessPendingVideo(true) },
                                    enabled = !progress.isRunning,
                                    modifier = Modifier.weight(1f).height(44.dp),
                                    shape = RoundedCornerShape(12.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp)
                                ) {
                                    Text("4B 精翻生成", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }

        item(key = "local_video_controls") {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("本地视频生成双语字幕版", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

                    val effectiveUseHighQuality = useHighQuality && (hasHqTranslator == true)
                    when (hasHqTranslator) {
                        true -> {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                FilterChip(
                                    selected = !effectiveUseHighQuality,
                                    onClick = { onUseHighQualityChange(false) },
                                    enabled = !progress.isRunning,
                                    label = { Text("1.5B 极速（几秒出片）") }
                                )
                                FilterChip(
                                    selected = effectiveUseHighQuality,
                                    onClick = { onUseHighQualityChange(true) },
                                    enabled = !progress.isRunning,
                                    label = { Text("4B 精翻") }
                                )
                            }
                        }
                        false -> {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.14f)
                            ) {
                                Text(
                                    text = "Lite 版（Sakura-1.5B 极速模式）",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                )
                            }
                        }
                        null -> Unit
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(
                            onClick = { onPickVideo(effectiveUseHighQuality) },
                            enabled = !progress.isRunning,
                            modifier = Modifier.weight(1f).height(48.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text(if (progress.isRunning) "处理中…" else "选择视频")
                        }
                        if (progress.isRunning) {
                            OutlinedButton(onClick = onCancel, modifier = Modifier.height(48.dp)) { Text("取消") }
                        }
                    }
                    if (progress.isRunning || progress.progress > 0f) {
                        LinearProgressIndicator(progress = { progress.progress }, modifier = Modifier.fillMaxWidth())
                        Text(progress.stageText, style = MaterialTheme.typography.bodySmall)
                    }
                    progress.savedVideoUri?.takeIf { !progress.isRunning }?.let { savedUri ->
                        val savedLabel = progress.savedDisplayName
                            ?.takeIf { it.isNotBlank() }
                            ?.let { "已保存到相册（Movies/SubNova）：$it" }
                            ?: "已保存到相册（Movies/SubNova）"
                        Text(
                            text = savedLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                        Button(
                            onClick = {
                                val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(savedUri, "video/mp4")
                                    clipData = ClipData.newRawUri("subnova_video", savedUri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                val chooser = Intent.createChooser(viewIntent, "选择视频播放器").apply {
                                    putExtra(
                                        Intent.EXTRA_EXCLUDE_COMPONENTS,
                                        arrayOf(ComponentName(context, MainActivity::class.java))
                                    )
                                }
                                runCatching { context.startActivity(chooser) }
                                    .onFailure {
                                        Toast.makeText(context, "未找到可用的视频播放器", Toast.LENGTH_SHORT).show()
                                    }
                            },
                            modifier = Modifier.fillMaxWidth().height(48.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null)
                            Spacer(Modifier.padding(4.dp))
                            Text("立即播放")
                        }
                    }
                    progress.error?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        items(progress.generatedLines, key = { it.id }) { line ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(line.translated, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Text(line.original, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
