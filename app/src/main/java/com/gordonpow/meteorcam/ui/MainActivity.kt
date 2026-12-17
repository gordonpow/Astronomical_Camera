package com.gordonpow.meteorcam.ui

import android.Manifest
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.gordonpow.meteorcam.MeteorApp
import com.gordonpow.meteorcam.R
import com.gordonpow.meteorcam.engine.EngineMode
import com.gordonpow.meteorcam.engine.MeteorEngine
import com.gordonpow.meteorcam.settings.AppSettings
import com.gordonpow.meteorcam.ui.screens.ClipsScreen
import com.gordonpow.meteorcam.ui.screens.MainScreen
import com.gordonpow.meteorcam.ui.screens.OfflineScreen
import com.gordonpow.meteorcam.ui.screens.SettingsScreen
import com.gordonpow.meteorcam.ui.screens.TrainingScreen
import com.gordonpow.meteorcam.ui.screens.VideoScanScreen
import com.gordonpow.meteorcam.ui.theme.MeteorCamTheme
import com.gordonpow.meteorcam.update.DownloadState
import com.gordonpow.meteorcam.update.shouldShowBadge
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private data class Tab(val route: String, val label: Int)

class MainActivity : ComponentActivity() {
    private val app get() = application as MeteorApp
    private val engine: MeteorEngine get() = app.engine

    private var visible = false
    private var darkMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 前景（STARTED）時開啟即檢查一次，之後每 60 秒一次；進背景時協程取消
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { app.updateManager.foregroundLoop() }
        }
        // 偵測中（含重連）或全螢幕播放時鎖定方向，其餘跟隨系統自動旋轉設定
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    engine.status.map {
                        it.mode == EngineMode.DETECTING || it.mode == EngineMode.RECONNECTING
                    },
                    OrientationLock.fullscreenCount,
                ) { detecting, fullscreen -> detecting || fullscreen > 0 }
                    .distinctUntilChanged()
                    .collect { lock ->
                        requestedOrientation = if (lock) {
                            ActivityInfo.SCREEN_ORIENTATION_LOCKED
                        } else {
                            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                        }
                    }
            }
        }
        setContent {
            MeteorCamTheme {
                AppRoot(
                    app = app,
                    rotationDegrees = ::displayRotationDegrees,
                    onDarkModeChange = { darkMode = it; updatePreviewEnabled() },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        updatePreviewEnabled()
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (granted && !isDetecting()) engine.startPreview()
    }

    override fun onResume() {
        super.onResume()
        app.updateManager.onActivityResumed(this)
    }

    override fun onStop() {
        visible = false
        updatePreviewEnabled()
        // 旋轉等設定變更會重建 Activity，新 Activity 的 onStart 會接手；此時不關相機
        if (!isChangingConfigurations && !isDetecting()) engine.stopPreview()
        super.onStop()
    }

    private fun isDetecting(): Boolean {
        val mode = engine.status.value.mode
        return mode == EngineMode.DETECTING || mode == EngineMode.RECONNECTING
    }

    private fun updatePreviewEnabled() {
        engine.previewEnabled = visible && !darkMode
    }

    /** 顯示旋轉角度（0／90／180／270）。 */
    @Suppress("DEPRECATION")
    private fun displayRotationDegrees(): Int {
        val rotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            windowManager.defaultDisplay.rotation
        }
        return when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }
}

@Composable
private fun AppRoot(app: MeteorApp, rotationDegrees: () -> Int, onDarkModeChange: (Boolean) -> Unit) {
    val settings by app.settingsRepository.settings.collectAsState(initial = AppSettings())
    val nav = rememberNavController()
    UpdateAutoInstall(app.updateManager)
    val updateState by app.updateManager.state.collectAsState()
    val showUpdateBadge = shouldShowBadge(
        updateState.available, app.updateManager.currentVersion, settings.skippedVersion,
        needsAction = updateState.installIssue != null || updateState.download is DownloadState.Failed,
    )
    val tabs = buildList {
        add(Tab("detect", R.string.nav_detect))
        add(Tab("clips", R.string.nav_clips))
        add(Tab("video", R.string.nav_video))
        add(Tab("settings", R.string.nav_settings))
        // 訓練資料頁只在開發者模式顯示（2026-12-16 使用者決定不收集用戶資料）
        if (settings.developerMode) add(Tab("training", R.string.nav_training))
        if (settings.developerMode) add(Tab("offline", R.string.nav_offline))
    }
    val backEntry by nav.currentBackStackEntryAsState()
    val current = backEntry?.destination?.route ?: "detect"
    var dark by remember { mutableStateOf(false) }

    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    val navigateTo: (String) -> Unit = { route ->
        nav.navigate(route) {
            popUpTo(nav.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }
    // 底部導覽列與左側導覽欄共用的標籤（設定分頁帶更新紅點）
    val tabLabel: @Composable (Tab) -> Unit = { tab ->
        if (tab.route == "settings") {
            BadgedBox(badge = { if (showUpdateBadge) Badge() }) { Text(stringResource(tab.label)) }
        } else {
            Text(stringResource(tab.label))
        }
    }
    val content: @Composable () -> Unit = {
        NavHost(nav, startDestination = "detect") {
            composable("detect") {
                MainScreen(
                    engine = app.engine,
                    rotationDegrees = rotationDegrees,
                    onDarkModeChange = {
                        dark = it
                        onDarkModeChange(it)
                    },
                )
            }
            composable("clips") { ClipsScreen() }
            composable("video") { VideoScanScreen() }
            composable("training") { TrainingScreen(app.trainingStore, app.settingsRepository) }
            composable("settings") { SettingsScreen(app.settingsRepository, app.engine) }
            composable("offline") { OfflineScreen() }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            if (!dark && !landscape) {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    for (tab in tabs) {
                        NavigationBarItem(
                            selected = current == tab.route,
                            onClick = { navigateTo(tab.route) },
                            icon = {},
                            label = { tabLabel(tab) },
                            alwaysShowLabel = true,
                        )
                    }
                }
            }
        },
    ) { padding ->
        if (landscape) {
            // 橫向：左側導覽欄；系統列 inset 已由外層 padding 處理，導覽欄不再重複扣除
            Row(if (dark) Modifier else Modifier.padding(padding)) {
                if (!dark) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface,
                        windowInsets = WindowInsets(0),
                    ) {
                        for (tab in tabs) {
                            NavigationRailItem(
                                selected = current == tab.route,
                                onClick = { navigateTo(tab.route) },
                                icon = {},
                                label = { tabLabel(tab) },
                                alwaysShowLabel = true,
                            )
                        }
                    }
                }
                Box(Modifier.weight(1f)) { content() }
            }
        } else {
            Box(if (dark) Modifier else Modifier.padding(padding)) { content() }
        }
    }
}
