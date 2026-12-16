package com.gordonpow.meteorcam.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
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
        if (!isDetecting()) engine.stopPreview()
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
    UpdateDialog(app.updateManager)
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

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            if (!dark) {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    for (tab in tabs) {
                        NavigationBarItem(
                            selected = current == tab.route,
                            onClick = {
                                nav.navigate(tab.route) {
                                    popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = {},
                            label = { Text(stringResource(tab.label)) },
                            alwaysShowLabel = true,
                        )
                    }
                }
            }
        },
    ) { padding ->
        Box(if (dark) Modifier else Modifier.padding(padding)) {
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
    }
}
