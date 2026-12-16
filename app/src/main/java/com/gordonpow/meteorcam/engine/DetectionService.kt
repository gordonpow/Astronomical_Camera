package com.gordonpow.meteorcam.engine

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.gordonpow.meteorcam.MeteorApp
import com.gordonpow.meteorcam.R
import com.gordonpow.meteorcam.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 偵測用前景服務（foregroundServiceType=camera）：持有常駐通知、WakeLock 與 [Watchdog]，
 * 實際偵測由 [MeteorEngine] 執行。只應從可見的 MainActivity 啟動。
 */
class DetectionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var engine: MeteorEngine
    private var wakeLock: PowerManager.WakeLock? = null
    private var watchdog: Watchdog? = null
    private var running = false
    private var finished = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        engine = (application as MeteorApp).engine
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MeteorCam:detection").apply {
            setReferenceCounted(false)
            acquire(WAKELOCK_TIMEOUT_MS)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            engine.stopDetection(MeteorEngine.REASON_USER)
            if (!running) stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            postAlert("沒有相機權限，無法開始偵測")
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(0, 0),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA,
            )
        } catch (e: Exception) {
            Log.e(TAG, "startForeground 失敗", e)
            val reason = "系統不允許啟動前景服務：${e.message ?: e.javaClass.simpleName}"
            engine.stopDetection(reason)
            postAlert(reason)
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        engine.startDetection(intent?.getIntExtra(EXTRA_ROTATION, 0) ?: 0)
        val app = application as MeteorApp
        watchdog = Watchdog(this, engine, app.settingsRepository, scope) {
            wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
        }.also { it.start() }
        scope.launch { watchEngine() }
        scope.launch { updateNotificationLoop() }
        return START_NOT_STICKY
    }

    /** 引擎離開偵測狀態後結束服務；自動停止時發出提醒通知。 */
    private suspend fun watchEngine() {
        // startDetection 在 onStartCommand 內已同步把模式設為 DETECTING
        engine.status.first { it.mode != EngineMode.DETECTING && it.mode != EngineMode.RECONNECTING }
        val st = engine.status.value
        val reason = when {
            st.mode == EngineMode.ERROR -> st.errorMessage ?: st.lastStopReason
            isAutomaticStop(st.lastStopReason) -> st.lastStopReason
            else -> null
        }
        if (reason != null) postAlert("偵測已停止：$reason")
        finished = true
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private suspend fun updateNotificationLoop() {
        while (scope.isActive && !finished) {
            delay(NOTIFICATION_INTERVAL_MS)
            if (finished) break
            val st = engine.status.value
            try {
                NotificationManagerCompat.from(this)
                    .notify(NOTIFICATION_ID, buildNotification(st.clipsSaved, st.candidates))
            } catch (e: SecurityException) {
                Log.w(TAG, "沒有通知權限", e)
            }
        }
    }

    private fun buildNotification(clips: Int, candidates: Int): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, DetectionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, MeteorApp.CHANNEL_DETECTION)
            .setSmallIcon(R.drawable.ic_stat_meteor)
            .setContentTitle("流星偵測中")
            .setContentText(detectionNotificationText(clips, candidates))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "停止", stop)
            .build()
    }

    private fun postAlert(text: String) {
        val open = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(this, MeteorApp.CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_meteor)
            .setContentTitle("流星偵測")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        try {
            NotificationManagerCompat.from(this).notify(ALERT_NOTIFICATION_ID, n)
        } catch (e: SecurityException) {
            Log.w(TAG, "沒有通知權限，略過提醒", e)
        }
    }

    override fun onDestroy() {
        watchdog?.stop()
        scope.cancel()
        engine.stopDetection(SERVICE_ENDED_REASON)
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "DetectionService"
        const val ACTION_STOP = "com.gordonpow.meteorcam.action.STOP_DETECTION"
        const val EXTRA_ROTATION = "rotation"
        private const val NOTIFICATION_ID = 1001
        private const val ALERT_NOTIFICATION_ID = 1002
        private const val NOTIFICATION_INTERVAL_MS = 5_000L
        private const val WAKELOCK_TIMEOUT_MS = 12 * 60 * 60 * 1000L
        private const val SERVICE_ENDED_REASON = "偵測服務已結束"

        /** 從可見的 Activity 啟動偵測。[rotationDegrees] 為顯示旋轉角度（0／90／180／270）。 */
        fun start(context: Context, rotationDegrees: Int) {
            val intent = Intent(context, DetectionService::class.java)
                .putExtra(EXTRA_ROTATION, rotationDegrees)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, DetectionService::class.java).setAction(ACTION_STOP),
            )
        }
    }
}
