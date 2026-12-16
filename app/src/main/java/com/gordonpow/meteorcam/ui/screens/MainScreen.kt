package com.gordonpow.meteorcam.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.gordonpow.meteorcam.MeteorApp
import com.gordonpow.meteorcam.R
import com.gordonpow.meteorcam.camera.CameraCapabilities
import com.gordonpow.meteorcam.camera.CameraMath
import com.gordonpow.meteorcam.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.gordonpow.meteorcam.camera.computeOrientationHint
import com.gordonpow.meteorcam.engine.DetectionService
import com.gordonpow.meteorcam.engine.EngineMode
import com.gordonpow.meteorcam.engine.MeteorEngine

private fun Context.findActivity(): Activity? {
    var c = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

private fun Context.hasCamera() =
    ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

/** 偵測主畫面：權限、預覽、狀態、開始／停止、暗螢幕、電池最佳化。 */
@Composable
fun MainScreen(
    engine: MeteorEngine,
    rotationDegrees: () -> Int,
    onDarkModeChange: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val status by engine.status.collectAsState()
    val frame by engine.preview.collectAsState()
    val overlay by engine.overlay.collectAsState()
    val textureInfo by engine.previewTexture.collectAsState()
    val nightOpt by engine.nightOpt.collectAsState()
    val repo = remember(context) { (context.applicationContext as MeteorApp).settingsRepository }
    val settings by repo.settings.collectAsState(initial = AppSettings())
    val scope = rememberCoroutineScope()
    val detecting = status.mode == EngineMode.DETECTING || status.mode == EngineMode.RECONNECTING

    var cameraGranted by remember { mutableStateOf(context.hasCamera()) }
    var notifDenied by remember { mutableStateOf(false) }
    var dark by remember { mutableStateOf(false) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { cameraGranted = context.hasCamera() }

    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        cameraGranted = it
        if (it && !detecting) engine.startPreview()
    }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notifDenied = !it
        // 無論是否授予通知權限都照常開始偵測
        DetectionService.start(context, rotationDegrees())
    }
    LaunchedEffect(Unit) { if (!cameraGranted) cameraLauncher.launch(Manifest.permission.CAMERA) }

    DarkModeEffect(dark, onDarkModeChange)
    BackHandler(enabled = dark) { dark = false }

    if (!cameraGranted) {
        CameraPermissionGate(
            onRequest = { cameraLauncher.launch(Manifest.permission.CAMERA) },
            onOpenSettings = {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                )
            },
        )
        return
    }

    // 相機能力只讀一次（有相機權限後）；讀取可能耗時，放到背景執行緒
    val caps by produceState<CameraCapabilities?>(null, cameraGranted) {
        if (cameraGranted) value = withContext(Dispatchers.Default) { engine.capabilities }
    }
    // 首次取得能力時，設定的 FPS 不在支援清單內就用 defaultFps 校正（寫回一次）
    LaunchedEffect(caps) {
        val c = caps ?: return@LaunchedEffect
        val current = repo.settings.first()
        if (c.fpsOptions.isNotEmpty() && current.fps !in c.fpsOptions) {
            val fixed = CameraMath.defaultFps(c.fpsOptions, current.fps)
            repo.update { it.copy(fps = fixed) }
        }
    }

    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val previewRotation = computeOrientationHint(caps?.sensorOrientation ?: 90, rotationDegrees())
    val controls: @Composable (Modifier) -> Unit = { mod ->
            Column(mod) {
                StatusPanel(status, developerMode = settings.developerMode)
                if (notifDenied) Text(stringResource(R.string.notif_denied_hint), color = Color(0xFFE57373))
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            if (detecting) {
                                DetectionService.stop(context)
                            } else if (Build.VERSION.SDK_INT >= 33 &&
                                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                                PackageManager.PERMISSION_GRANTED
                            ) {
                                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                notifDenied = false
                                DetectionService.start(context, rotationDegrees())
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(if (detecting) R.string.stop_detection else R.string.start_detection))
                    }
                    OutlinedButton(onClick = { dark = true }, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.dark_screen))
                    }
                }
                TextButton(onClick = {
                    context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }) { Text(stringResource(R.string.battery_optimization)) }
                Text(stringResource(R.string.battery_optimization_explain), style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
        }
    }

    val proControls: @Composable () -> Unit = {
        ProControls(
            settings = settings,
            caps = caps,
            status = status,
            nightOpt = nightOpt,
            detecting = detecting,
            onUpdate = { t -> scope.launch { repo.update(t) } },
            onNightStart = { engine.startNightOptimize() },
            onNightCancel = { engine.cancelNightOptimize() },
        )
    }
    val preview: @Composable (Modifier) -> Unit = { mod ->
        PreviewArea(
            frame = frame,
            overlay = overlay,
            textureInfo = textureInfo,
            colorPreview = status.colorPreview,
            detecting = detecting,
            rotationDegrees = previewRotation,
            onAttached = { engine.setPreviewAttached(it) },
            modifier = mod,
        )
    }

    Box(Modifier.fillMaxSize()) {
        if (landscape) {
            Row(Modifier.fillMaxSize().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                preview(Modifier.weight(1f).fillMaxHeight())
                Column(Modifier.width(320.dp).fillMaxHeight().verticalScroll(rememberScrollState())) {
                    proControls()
                    controls(Modifier)
                }
            }
        } else {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                preview(Modifier.fillMaxWidth().weight(1f).heightIn(min = 160.dp))
                Column(Modifier.fillMaxWidth().heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
                    proControls()
                    controls(Modifier)
                }
            }
        }
        if (dark) DarkOverlay { dark = false }
    }

    if (status.abnormalLastRun) {
        AlertDialog(
            onDismissRequest = { engine.clearAbnormalFlag() },
            title = { Text(stringResource(R.string.abnormal_title)) },
            text = { Text(stringResource(R.string.abnormal_message)) },
            confirmButton = {
                TextButton(onClick = { engine.clearAbnormalFlag() }) { Text(stringResource(R.string.ok)) }
            },
        )
    }
}

/** 暗螢幕啟用時：亮度 0、保持螢幕開啟；結束或離開畫面時還原。 */
@Composable
private fun DarkModeEffect(dark: Boolean, onChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    LaunchedEffect(dark) { onChange(dark) }
    DisposableEffect(dark) {
        val window = context.findActivity()?.window
        if (dark && window != null) {
            window.attributes = window.attributes.apply { screenBrightness = 0f }
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            if (dark && window != null) {
                window.attributes = window.attributes.apply {
                    screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                onChange(false)
            }
        }
    }
}

@Composable
private fun DarkOverlay(onExit: () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onExit),
    ) {
        Text(
            stringResource(R.string.dark_screen_hint),
            color = Color(0xFF3A0A0A),
            modifier = Modifier.align(Alignment.BottomCenter).padding(24.dp),
        )
    }
}

@Composable
private fun CameraPermissionGate(onRequest: () -> Unit, onOpenSettings: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(R.string.perm_camera_title), style = androidx.compose.material3.MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.perm_camera_explain), modifier = Modifier.padding(vertical = 12.dp))
        Button(onClick = onRequest) { Text(stringResource(R.string.perm_request)) }
        TextButton(onClick = onOpenSettings) { Text(stringResource(R.string.perm_open_settings)) }
    }
}
