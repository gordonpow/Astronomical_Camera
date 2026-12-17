package com.gordonpow.meteorcam.offline

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.OpenableColumns
import android.util.Log
import com.gordonpow.meteorcam.MeteorApp
import com.gordonpow.meteorcam.engine.EngineMode
import com.gordonpow.meteorcam.engine.MeteorEngine
import com.gordonpow.meteorcam.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class VideoStatus { WAITING, ANALYZING, DONE, FAILED, CANCELLED }

enum class ExportState { NONE, EXPORTING, DONE, FAILED }

/** 清單中的一個候選事件。事件 id 只在單一影片內唯一，需搭配 [videoKey] 識別。 */
data class ScanEvent(
    val videoKey: Int,
    val event: OfflineEvent,
    val checked: Boolean,
    val export: ExportState = ExportState.NONE,
    val error: String? = null,
    val audioDropped: Boolean = false,
)

data class ScanVideo(
    val key: Int,
    val uri: Uri,
    val name: String,
    val status: VideoStatus,
    val progress: Float = 0f,
    val report: OfflineReport? = null,
    val events: List<ScanEvent> = emptyList(),
    val error: String? = null,
)

data class VideoScanState(
    val videos: List<ScanVideo> = emptyList(),
    val analyzing: Boolean = false,
    val exporting: Boolean = false,
    val exportIndex: Int = 0,
    val exportTotal: Int = 0,
    val note: String? = null,
) {
    val busy: Boolean get() = analyzing || exporting
}

/** AI 判為流星（含沒有模型時的未判斷）預設勾選。 */
fun defaultChecked(e: OfflineEvent): Boolean = e.accepted == true

/** 影片分析結果只列出 AI 判為流星的事件（沒有模型時為未判斷，也列出）；AI 否決與追蹤器否決的不列出。 */
fun listedEvents(events: List<OfflineEvent>): List<OfflineEvent> = events.filter { it.accepted == true }

/**
 * 匯入影片偵測與匯出的狀態機。程序層級存活（由 [MeteorApp] 持有），切換分頁不中斷。
 * 分析與匯出不會同時進行；即時偵測開始時自動取消。
 */
class VideoScanController(
    private val app: MeteorApp,
    private val engine: MeteorEngine,
    private val settings: SettingsRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(VideoScanState())
    val state: StateFlow<VideoScanState> = _state.asStateFlow()

    private val appVersion: String = runCatching {
        app.packageManager.getPackageInfo(app.packageName, 0).versionName
    }.getOrNull() ?: "unknown"

    private var work: Job? = null
    private var nextKey = 1
    private var wakeLock: PowerManager.WakeLock? = null

    init {
        scope.launch {
            engine.status.collect { st ->
                val live = st.mode == EngineMode.DETECTING || st.mode == EngineMode.RECONNECTING
                if (live && _state.value.busy) {
                    work?.cancel()
                    _state.update { it.copy(note = NOTE_CANCELLED_BY_LIVE) }
                }
            }
        }
    }

    private fun liveDetecting(): Boolean {
        val mode = engine.status.value.mode
        return mode == EngineMode.DETECTING || mode == EngineMode.RECONNECTING
    }

    /** 加入影片並依序分析。忙碌或即時偵測中時忽略。 */
    fun addAndScan(uris: List<Uri>) {
        if (uris.isEmpty() || _state.value.busy || liveDetecting()) return
        val added = uris.map { uri ->
            runCatching {
                app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val key = nextKey++
            ScanVideo(key, uri, displayName(uri) ?: "影片 $key", VideoStatus.WAITING)
        }
        _state.update { it.copy(videos = it.videos + added, analyzing = true, note = null) }
        val keys = added.map { it.key }
        work = scope.launch {
            acquireWakeLock()
            try {
                val s = settings.settings.first()
                for (key in keys) {
                    val video = _state.value.videos.first { it.key == key }
                    updateVideo(key) { it.copy(status = VideoStatus.ANALYZING, progress = 0f) }
                    val report = OfflineAnalyzer(app).analyze(video.uri, s, onProgress = { p ->
                        updateVideo(key) { it.copy(progress = p) }
                    })
                    if (report.error != null) {
                        updateVideo(key) { it.copy(status = VideoStatus.FAILED, error = report.error, report = report) }
                    } else {
                        val events = listedEvents(report.events)
                            .map { ScanEvent(key, it, defaultChecked(it)) }
                        updateVideo(key) {
                            it.copy(status = VideoStatus.DONE, progress = 1f, report = report, events = events)
                        }
                    }
                }
            } catch (e: CancellationException) {
                _state.update { st ->
                    st.copy(videos = st.videos.map {
                        if (it.status == VideoStatus.ANALYZING || it.status == VideoStatus.WAITING) {
                            it.copy(status = VideoStatus.CANCELLED)
                        } else it
                    })
                }
                throw e
            } finally {
                releaseWakeLock()
                _state.update { it.copy(analyzing = false) }
            }
        }
    }

    fun toggle(videoKey: Int, eventId: Long) {
        updateEvent(videoKey, eventId) { if (it.export == ExportState.DONE) it else it.copy(checked = !it.checked) }
    }

    fun setAll(checked: Boolean) {
        _state.update { st ->
            st.copy(videos = st.videos.map { v ->
                v.copy(events = v.events.map { if (it.export == ExportState.DONE) it else it.copy(checked = checked) })
            })
        }
    }

    /** 依序匯出勾選且尚未匯出的事件。 */
    fun exportChecked() {
        if (_state.value.busy || liveDetecting()) return
        val targets = _state.value.videos.flatMap { v ->
            v.events.filter { it.checked && it.export != ExportState.DONE }.map { v.key to it.event.id }
        }
        if (targets.isEmpty()) return
        _state.update { it.copy(exporting = true, exportIndex = 0, exportTotal = targets.size, note = null) }
        work = scope.launch {
            acquireWakeLock()
            val exporter = VideoClipExporter(app)
            var current: Pair<Int, Long>? = null
            try {
                val s = settings.settings.first()
                for ((i, t) in targets.withIndex()) {
                    current = t
                    val (vKey, eId) = t
                    val video = _state.value.videos.first { it.key == vKey }
                    val ev = video.events.first { it.event.id == eId }
                    val report = video.report ?: continue
                    _state.update { it.copy(exportIndex = i + 1) }
                    updateEvent(vKey, eId) { it.copy(export = ExportState.EXPORTING, error = null) }
                    val result = exporter.export(
                        video.uri, video.name, ev.event, report, s, appVersion,
                    )
                    result.onSuccess { out ->
                        updateEvent(vKey, eId) {
                            it.copy(export = ExportState.DONE, error = null, audioDropped = out.audioDropped)
                        }
                    }.onFailure { e ->
                        Log.w(TAG, "匯出失敗", e)
                        updateEvent(vKey, eId) {
                            it.copy(export = ExportState.FAILED, error = e.message ?: "匯出失敗")
                        }
                    }
                    current = null
                }
            } catch (e: CancellationException) {
                // 未完成的匯出回到 NONE
                _state.update { st ->
                    st.copy(videos = st.videos.map { v ->
                        v.copy(events = v.events.map {
                            if (it.export == ExportState.EXPORTING) it.copy(export = ExportState.NONE) else it
                        })
                    })
                }
                throw e
            } finally {
                releaseWakeLock()
                _state.update { it.copy(exporting = false) }
            }
        }
    }

    /** 取消分析或匯出；已完成的結果保留。 */
    fun cancel() {
        work?.cancel()
    }

    /** 非忙碌時清空清單。 */
    fun clear() {
        if (_state.value.busy) return
        _state.update { VideoScanState() }
    }

    private fun updateVideo(key: Int, f: (ScanVideo) -> ScanVideo) {
        _state.update { st -> st.copy(videos = st.videos.map { if (it.key == key) f(it) else it }) }
    }

    private fun updateEvent(videoKey: Int, eventId: Long, f: (ScanEvent) -> ScanEvent) {
        updateVideo(videoKey) { v ->
            v.copy(events = v.events.map { if (it.event.id == eventId) f(it) else it })
        }
    }

    private fun displayName(uri: Uri): String? {
        val fromProvider = runCatching {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull()
        return fromProvider?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.takeIf { it.isNotBlank() }
    }

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MeteorCam:videoScan").apply {
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    companion object {
        private const val TAG = "VideoScanController"
        private const val WAKE_LOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L
        const val NOTE_CANCELLED_BY_LIVE = "因開始即時偵測而取消"
    }
}
