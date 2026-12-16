package com.gordonpow.meteorcam

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.util.Log
import com.gordonpow.meteorcam.engine.MeteorEngine
import com.gordonpow.meteorcam.settings.SettingsRepository
import com.gordonpow.meteorcam.training.TrainingSampleStore
import org.opencv.android.OpenCVLoader

/** 應用程式進入點：建立通知頻道、載入 OpenCV 原生函式庫並建立 [MeteorEngine]。 */
class MeteorApp : Application() {

    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var trainingStore: TrainingSampleStore
        private set

    /** 程序層級唯一的偵測引擎。 */
    lateinit var engine: MeteorEngine
        private set

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        val opencvOk = OpenCVLoader.initLocal()
        Log.i(TAG, "OpenCVLoader.initLocal() = $opencvOk")
        settingsRepository = SettingsRepository(this)
        trainingStore = TrainingSampleStore(this)
        engine = MeteorEngine(this, settingsRepository, trainingStore)
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_DETECTION,
                getString(R.string.channel_detection_name),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ALERTS,
                getString(R.string.channel_alerts_name),
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )
    }

    companion object {
        private const val TAG = "MeteorApp"
        const val CHANNEL_DETECTION = "detection"
        const val CHANNEL_ALERTS = "alerts"
    }
}
