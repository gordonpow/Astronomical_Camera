# 規格：匯入影片偵測流星並匯出片段

需求：[1-requirements.md](1-requirements.md)

## 資料流

```
選擇影片（OpenMultipleDocuments, video/*）
  → VideoScanController（MeteorApp 持有，程序層級 CoroutineScope）
      依序對每部影片：
        OfflineAnalyzer.analyze(uri, settings)  （沿用，擴充事件欄位）
        → 只取候選事件（accepted != null），預設勾選 = accepted == true
  → 使用者勾選，按「匯出勾選（N）」
  → VideoClipExporter.export(source, event, settings, report)
        clipRange() 算範圍
        → MediaExtractor（影片軌、音訊軌各一個）+ MediaMuxer 直接複製壓縮資料
        → MediaStore Movies/MeteorCam/*.mp4（IS_PENDING）
        → Documents/MeteorCam/*.json（ClipMetadata，新增 source 欄位）
  → 片段頁（ClipRepository 不改，自動列出）
```

## 檔案

| 路徑 | 動作 | 內容 |
|---|---|---|
| `offline/OfflineAnalyzer.kt` | 改 | `OfflineEvent` 新增欄位；`OfflineReport` 新增影片資訊 |
| `offline/VideoClipExporter.kt` | 新 | 純函式 `clipRange`、`importedClipBaseName`、`parseVideoDate`；類別 `VideoClipExporter` |
| `offline/VideoScanController.kt` | 新 | 狀態機與佇列；純函式 `defaultChecked` |
| `encode/ClipMetadata.kt` | 改 | 新增 `SourceMeta` 與 `ClipMetadata.source` |
| `encode/ClipWriter.kt` | 改 | `writeJson` 抽成同檔頂層 `internal fun writeClipJson(resolver, base, text): Uri?`，`ClipWriter` 改呼叫它 |
| `MeteorApp.kt` | 改 | 建立 `videoScan: VideoScanController` |
| `ui/screens/VideoScanScreen.kt` | 新 | 「影片」分頁畫面 |
| `ui/MainActivity.kt` | 改 | 新增分頁 `Tab("video", R.string.nav_video)`，放在 clips 之後；`composable("video")` |
| `ui/screens/ClipsScreen.kt` | 改 | 有 `metadata.source` 時顯示「來源：<檔名>」 |
| `res/values/strings.xml` | 改 | 新字串（前綴 `video_`、`nav_video`） |
| 測試 | 新／改 | 見「驗證」 |

路徑都相對於 `app/src/main/java/com/gordonpow/meteorcam/`（strings 在 `app/src/main/res/`）。

## 設計細節

### 1. `OfflineEvent`／`OfflineReport` 擴充（`OfflineAnalyzer.kt`）

`OfflineEvent` 新增（全部有預設值，開發者「離線」畫面不需改）：

- `endSec: Double`：事件結束時間（秒，`e.endNs / 1e9`）；被追蹤器否決的事件用 `t.lastNs`。
- `segments: List<SegmentMeta> = emptyList()`：候選事件的線段，換算成影片像素座標。做法與 `MeteorEngine.onCandidate` 相同：`scaleSegments(e.segments.map { it.segment }, analysisToVideoScale(image.width, r.gray.cols()))`。在處理迴圈中記下最近一次的 `image.width` 與 `r.gray.cols()`。
- `peakBrightness: Float = 0f`
- `mlSkipped: Boolean = false`：`decision.mlSkipped`。
- `preview: ByteArray? = null`：候選事件的 `img.roiGray`（224×224 灰階，row-major）；沒有影像時為 null。

`OfflineReport` 新增：`videoWidth: Int = 0`、`videoHeight: Int = 0`（第一張解碼影格的 `image.width/height`）、`durationUs: Long = 0`（format 的 `KEY_DURATION`，沒有時用最後影格 pts）、`rotationDegrees: Int = 0`（format 的 `KEY_ROTATION`，沒有時 0）。

`analyze()` 的行為與回傳的既有欄位不變。

### 2. `ClipMetadata.source`（`encode/ClipMetadata.kt`）

```kotlin
@Serializable
data class SourceMeta(
    @SerialName("file") val file: String,          // 來源影片顯示名稱
    @SerialName("clip_start_ms") val clipStartMs: Long, // 片段第一個樣本在來源影片中的時間
)
// ClipMetadata 最後新增：
@SerialName("source") val source: SourceMeta? = null,
```

即時拍攝的片段 `source = null`（因 `explicitNulls = true`，JSON 會輸出 `"source": null`）。`parseClipMetadata` 使用 `ignoreUnknownKeys`，舊 JSON 沒有 `source` 時取預設 null。

### 3. 純函式（`offline/VideoClipExporter.kt`）

```kotlin
/** 片段範圍（微秒），夾在 [0, durationUs]；durationUs <= 0 視為未知，只夾下界。 */
fun clipRange(eventStartUs: Long, eventEndUs: Long, preSeconds: Int, postSeconds: Int, durationUs: Long): LongRange
```
- `start = max(0, eventStartUs - preSeconds*1_000_000)`，`end = eventEndUs + postSeconds*1_000_000`，`durationUs > 0` 時 `end = min(end, durationUs)`；`end < start` 時 `end = start`。

```kotlin
/** 匯入片段的主檔名（不含副檔名）。 */
fun importedClipBaseName(sourceDisplayName: String, eventStartUs: Long): String
```
- 取來源主檔名（去掉最後一個 `.` 之後），把 `[^A-Za-z0-9_-]` 換成 `_`，連續 `_` 合併，去頭尾 `_`，截到 40 字元；結果為空時用 `video`。
- 回傳 `"meteor_${name}_${"%08d".format(eventStartUs / 1000)}ms"`，例如 `meteor_PXL_20261215_213000_00012345ms`。

```kotlin
/** 解析 MediaMetadataRetriever.METADATA_KEY_DATE（例如 "20261215T213000.000Z"），失敗回傳 null。 */
fun parseVideoDate(text: String?): Long?
```
- 支援 `yyyyMMdd'T'HHmmss.SSS'Z'` 與 `yyyyMMdd'T'HHmmss'Z'`（UTC）。年份 < 1971 視為無效（有些手機寫 1904）。

### 4. `VideoClipExporter`

```kotlin
data class ExportOutcome(val fileName: String, val videoUri: Uri, val jsonUri: Uri?, val audioDropped: Boolean)

class VideoClipExporter(context: Context) {
    suspend fun export(
        source: Uri, sourceName: String, event: OfflineEvent, report: OfflineReport,
        settings: AppSettings, appVersion: String,
    ): Result<ExportOutcome>  // Dispatchers.IO；取消時丟 CancellationException 並刪除未完成的檔案
}
```

步驟：

1. `range = clipRange(event.startSec*1e6, event.endSec*1e6, s.preSeconds, s.postSeconds, report.durationUs)`。
2. 開兩個 `MediaExtractor`（同一個 `source`）：`vEx` 選第一條 `video/` 軌，`aEx` 選第一條 `audio/` 軌（沒有就不用）。沒有影片軌 → 失敗「找不到影片軌」。
3. `vEx.seekTo(range.first, SEEK_TO_PREVIOUS_SYNC)`；`syncUs = vEx.sampleTime`（`< 0` → 失敗「無法定位影片」）。`aEx.seekTo(syncUs, SEEK_TO_PREVIOUS_SYNC)`。
4. 建 MediaStore 項目（與 `ClipWriter.writeVideo` 相同的欄位與 `IS_PENDING`），`DISPLAY_NAME = importedClipBaseName(...) + ".mp4"`，`DATE_TAKEN = (videoDate ?: now) + syncUs/1000`，其中 `videoDate = parseVideoDate(retriever.extractMetadata(METADATA_KEY_DATE))`。插入後查回實際 `DISPLAY_NAME`（MediaStore 遇到同名會改名），JSON 主檔名用實際名稱。
5. `MediaMuxer(MPEG_4)`：`setOrientationHint(report.rotationDegrees)`；`addTrack(影片 format)`；音訊 `addTrack` 丟例外時略過音訊，`audioDropped = true`。
6. 複製樣本，緩衝區大小 `max(KEY_MAX_INPUT_SIZE, 4 MiB)`，兩軌依 `sampleTime` 交錯寫入（每次寫時間較小的那一軌）：
   - 影片：跳過 `sampleTime < syncUs` 的樣本（開放 GOP 的前導 B 影格）。`sampleTime > range.last` 之後，遇到關鍵影格（`sampleFlags and SAMPLE_FLAG_SYNC`）就停；或 `sampleTime > range.last + 3_000_000` 就停；EOF 停。
   - 音訊：`sampleTime < syncUs` 跳過；`sampleTime > 影片最後寫入樣本的時間` 就停。
   - 寫入的 pts = `sampleTime - syncUs`；flags 帶 `BUFFER_FLAG_KEY_FRAME`（影片 sync 樣本）。
   - 每 30 個樣本呼叫 `coroutineContext.ensureActive()`。
   - 寫入的影片樣本數為 0 → 失敗「片段沒有影格」。
7. `muxer.stop()`，`IS_PENDING = 0`。任一步失敗或取消：`stop`／`release` 並刪除 MediaStore 項目。
8. 寫 JSON：`writeClipJson(resolver, base, metadata.toJson())`，失敗只記 log（影片保留，與即時拍攝相同）。metadata：
   - `file` 實際檔名；`startTime = formatIsoTime(DATE_TAKEN)`；`durationMs = (最後影片 pts - 0)/1000`。
   - `events`：一個 `EventMeta`：`startOffsetMs = (eventStartUs - syncUs)/1000`（不小於 0）、`durationMs = event.durationMs`、`segments = event.segments`、`peakBrightness`、`mlScore`、`mlSkipped`、`accepted = event.accepted == true`。
   - `camera`：`exposureNs = 0`、`iso = 0`、`manual = false`、`width/height = report.videoWidth/Height`、`fps = round(report.videoFps)`、`orientationDegrees = report.rotationDegrees`。
   - `source = SourceMeta(sourceName, syncUs/1000)`；`appVersion` 由呼叫端傳入（`BuildConfig.VERSION_NAME`）。

### 5. `VideoScanController`（`offline/VideoScanController.kt`）

```kotlin
enum class VideoStatus { WAITING, ANALYZING, DONE, FAILED, CANCELLED }
enum class ExportState { NONE, EXPORTING, DONE, FAILED }
data class ScanEvent(val event: OfflineEvent, val checked: Boolean, val export: ExportState = NONE,
                     val error: String? = null, val audioDropped: Boolean = false)
data class ScanVideo(val key: Int, val uri: Uri, val name: String, val status: VideoStatus,
                     val progress: Float = 0f, val report: OfflineReport? = null,
                     val events: List<ScanEvent> = emptyList(), val error: String? = null)
data class VideoScanState(val videos: List<ScanVideo> = emptyList(), val analyzing: Boolean = false,
                          val exporting: Boolean = false, val exportIndex: Int = 0, val exportTotal: Int = 0,
                          val note: String? = null)

/** AI 判為流星（含沒有模型時的未判斷）預設勾選。 */
fun defaultChecked(e: OfflineEvent): Boolean = e.accepted == true
```

`class VideoScanController(app: MeteorApp, engine: MeteorEngine, settings: SettingsRepository)`，持有 `CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)` 與 `MutableStateFlow<VideoScanState>`：

- `fun addAndScan(uris: List<Uri>)`：分析或匯出中、或引擎 `DETECTING`／`RECONNECTING` 時忽略。用 `OpenableColumns.DISPLAY_NAME` 取名稱（取不到用 `uri.lastPathSegment` 或「影片 N」）。新影片附加到清單後面（狀態 WAITING），啟動分析工作：讀一次 `settings.first()`，依序跑 `OfflineAnalyzer(app).analyze(...)`；`report.error != null` → FAILED（`error = report.error`），否則 DONE，`events = report.events.filter { it.accepted != null }.map { ScanEvent(it, defaultChecked(it)) }`。取消時目前與等待中的影片改 CANCELLED。
- `fun toggle(videoKey, eventId)`、`fun setAll(checked: Boolean)`：已匯出（DONE）的事件不改。
- `fun exportChecked()`：收集 `checked && export != DONE` 的事件，依序呼叫 `VideoClipExporter.export`，更新 `exportIndex/exportTotal` 與每列狀態。成功 → DONE；失敗 → FAILED 加 `error`；`audioDropped` 記到該列。
- `fun cancel()`：取消分析與匯出工作。
- `fun clear()`：非忙碌時清空清單。
- 監聽 `engine.status`：mode 變成 `DETECTING` 或 `RECONNECTING` 且分析或匯出中 → 取消，`note = "因開始即時偵測而取消"`。
- 分析與匯出不可同時進行（UI 也停用）。
- 取消後未完成的匯出事件回到 NONE（不是 FAILED）。

`MeteorApp.onCreate` 最後建立 `videoScan = VideoScanController(this, engine, settingsRepository)`。

### 6. `VideoScanScreen`（`ui/screens/VideoScanScreen.kt`）

- 上方：「選擇影片」按鈕（`OpenMultipleDocuments`，`arrayOf("video/*")`）、「取消」（忙碌時）、「清除清單」（非忙碌且有影片時）。即時偵測中顯示「即時偵測中，無法分析影片」，按鈕停用。`note` 有值時顯示。
- 匯出列：「匯出勾選（N）」按鈕（N = 勾選且未匯出），「全選」「全不選」。匯出中顯示「正在匯出 i／N」與進度條。
- 清單（`LazyColumn`）：每部影片一個標題列：檔名、狀態（分析中加進度條、失敗原因）、完成時「候選 X／AI 流星 Y」。其下每個候選事件一列：
  - 64dp 縮圖：`preview` 轉灰階 `Bitmap`（`remember(event.id)` 快取）；沒有時顯示空白方塊。
  - 文字：「開始 mm:ss.SS／持續 N ms」、「AI：流星 0.83」或「AI：否決 0.12」或「AI：未判斷」。
  - 勾選框（已匯出時停用）。
  - 狀態：已匯出（加「無聲」）、匯出中、失敗原因。
- 完成但沒有候選時顯示「沒有偵測到流星候選」。
- 分析或匯出中，用 `DisposableEffect` 設定 `LocalView.current.keepScreenOn = true`，結束或離開畫面時還原為 false。

### 7. 片段頁（`ClipsScreen.kt`）

清單項目在現有資訊下方加一行「來源：<source.file>」（`metadata?.source` 不為 null 時）。

## 任務

| ID | 內容 | 相依 |
|---|---|---|
| T-1 | §1、§2、`writeClipJson` 抽出、§7；更新受影響的既有測試 | — |
| T-2 | §3、§4 | T-1 |
| T-3 | §5、`MeteorApp` | T-2 |
| T-4 | §6、`MainActivity` 分頁、strings | T-3 |
| T-5 | 測試（見下） | T-1～T-4 |

## 驗證

| AC | 方式 |
|---|---|
| AC-1、2、3、6、7、8 | 建置通過；功能面待使用者在手機測試 |
| AC-4、5 | 儀器測試 `VideoClipExporterTest`（見下）；功能面待使用者測試 |
| AC-9 | 程式碼檢查：`OfflineAnalyzer` 失敗回傳 `error`，控制器標 FAILED 後繼續下一部 |
| AC-10 | JVM：`VideoClipExporterMathTest`（`clipRange` 夾上下界、duration 未知、`importedClipBaseName` 中文與特殊字元、空名稱、截斷、`parseVideoDate` 兩種格式、1904 年、null）、`ClipMetadataTest` 新增 source 序列化往返、`ClipMetadataParseTest` 新增舊 JSON 無 source、`VideoScanControllerTest` 只測 `defaultChecked`。儀器：`offline/VideoClipExporterTest` 用 `SyntheticVideoGenerator.generate` 產生影片 → `OfflineAnalyzer.analyze` → 對第一個候選事件 `export` → `MediaExtractor` 讀出影片軌、時長 > 0 且 ≤ 範圍長度 + 3 秒 + 1 個關鍵影格間隔、JSON 可解析且 `source.file` 正確；`finally` 刪除產生的影片與 JSON |

建置指令（Opus 執行）：`./gradlew testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest`。

## 邊界情況與風險

- 選取 URI 的讀取權限只在本次程序內有效；APP 重啟後清單本來就不保留，所以不取永久權限。匯出時權限失效 → 該事件 FAILED「無法讀取來源影片」。
- 音訊格式 MP4 不支援（例如部分 AC-3）→ 無聲片段。
- VFR 影片：範圍以時間戳計算，不受影響。
- 關鍵影格間隔很長（例如 10 秒）的影片：開頭可能多出 10 秒；結尾最多延長 3 秒，之後的 B 影格可能無法解碼，播放器通常略過。
- 時間軸起點不是 0 的影片：`OfflineAnalyzer` 的事件時間與 `MediaExtractor.sampleTime` 同一個時間軸，範圍計算一致；`clipRange` 的上界用 `durationUs` 夾，可能略短，不影響正確性。
- 長影片的候選很多（測試中鴨子影片 377 個）：`preview` 每個 50 KB，377 個約 19 MB，可接受。
- 匯出時即時偵測無法啟動？不阻擋即時偵測；開始即時偵測會取消匯出（AC-8），已完成的片段保留，未完成的檔案刪除。
- 分析中 APP 進入背景：程序沒被結束就繼續；被結束則清單遺失（不做的範圍）。

## 回退方式

功能集中在新檔案；移除「影片」分頁與 `MeteorApp.videoScan` 即可停用。`ClipMetadata.source` 為選用欄位，回退後舊版仍可讀新 JSON（`ignoreUnknownKeys`）。

## 審查紀錄

2026-12-16，全新 Sonnet 子代理審查。以下修正**優先於正文**，實作時以此為準。

1. **採用：事件 id 跨影片重複**（`EventTracker` 每部影片從 1 起算）。`ScanEvent` 新增 `videoKey`；LazyColumn key、縮圖 `remember`、`toggle` 一律用 `(videoKey, event.id)`。
2. **採用：剪片流程改寫**（取代 §4 步驟 2、3、6）：
   - 用**單一** `MediaExtractor`。先只選影片軌，`seekTo(range.first, SEEK_TO_PREVIOUS_SYNC)` 取得 `syncUs`；再選音訊軌（有的話），再 `seekTo(syncUs, SEEK_TO_PREVIOUS_SYNC)`。之後用 `getSampleTrackIndex()` 依檔案順序讀取。
   - 緩衝區初始 `max(KEY_MAX_INPUT_SIZE, 1 MiB)`；每次讀取前 `sampleSize` 大於容量時重新配置。
   - 影片樣本：`sampleTime < syncUs` 跳過。`sampleTime > range.last` 之後遇到關鍵影格就停止。`sampleTime > range.last + 3 秒` 的非關鍵影格不寫入，但繼續讀（因 B 影格依解碼順序在後）。硬上限：`sampleTime > range.last + 10 秒` 或 EOF 停止。
   - 音訊樣本：`sampleTime < syncUs` 不寫；`sampleTime > range.last + 3 秒` 不寫。
   - `durationMs` 用寫入過的**最大**影片 pts。
   - 影片 `addTrack` 丟例外 → 失敗「此影片格式無法剪成 MP4」。
   - 風險段「B 影格無法解碼」作廢：結尾截在關鍵影格前，最多少幾個超過 3 秒上限的影格。
3. **採用：JSON 檔名對不上**。`writeClipJson` 插入前，先查 `Documents/MeteorCam` 下同名 JSON 並刪除（刪不掉忽略）；插入後查回實際 `DISPLAY_NAME`，與預期不同時記 log。
4. **採用（註明行為）**：同一事件在新一輪分析後再匯出，會產生新檔（MediaStore 自動加「(1)」），不覆蓋。
5. **採用：背景執行**。
   - 分析或匯出中持有 `PARTIAL_WAKE_LOCK`（tag `MeteorCam:videoScan`，逾時 4 小時，結束時釋放）。manifest 已有 `WAKE_LOCK`。
   - 選到的每個 uri 呼叫 `takePersistableUriPermission(uri, FLAG_GRANT_READ_URI_PERMISSION)`，失敗忽略。
6. **採用**：
   - `handle()` 之前宣告 `lastImageWidth`、`lastGrayCols`。
   - 寬度用 `image.cropRect.width()`（為 0 時用 `image.width`）；`videoWidth/Height` 同樣用 cropRect。
   - 控制器一律用 `_state.update {}`。
   - 取消時 catch `CancellationException`，把目前與等待中的影片設為 CANCELLED 後 rethrow。
7. **採用**：
   - `String.format(Locale.US, ...)`。
   - **不採用**：`DATE_TAKEN` 改匯出時間。維持來源拍攝時間，因為那才是流星出現的時刻。
8. **註明**：
   - FAILED／CANCELLED 影片不提供重試，清除後重選。
   - 忙碌時「選擇影片」按鈕停用，不需提示。
   - `engine.status` 監聽在控制器 `init` 啟動。
   - 開發者「離線」分頁並行不處理。
9. **採用**：
   - 儀器測試新增：對非影片檔（寫入 cacheDir 的文字檔 uri）呼叫 `OfflineAnalyzer.analyze`，`report.error != null`（AC-9）。
   - 合成影片的關鍵影格間隔是 1 秒（`SyntheticVideoGenerator` 的 `KEY_I_FRAME_INTERVAL = 1`），因此片段時長上限寫死為 `範圍長度 + 1 秒 + 0.1 秒`，下限為 `範圍長度 - 0.1 秒`（範圍未被影片長度截斷時）。
   - 取消清理與音訊略過不做自動測試，改為程式碼審查時檢查。

## 實作偏差

1. `importedClipBaseName`：副檔名判斷用 `lastIndexOf('.') >= 0`，因此 `.mp4` 這類只有副檔名的名稱會得到 `video`（與規格「名稱為空用 video」一致）。
2. `appVersion` 在 `VideoScanController` 內用 `packageManager.getPackageInfo(...).versionName` 取得（專案沒有啟用 `BuildConfig`，與 `MeteorEngine` 作法相同）。
3. `ScanVideo`／`VideoScanState` 額外加了 `busy` 計算屬性；`ScanEvent` 依審查紀錄新增 `videoKey`。
4. 取消匯出時，該列若為 `EXPORTING` 回到 `NONE`；匯出進度條以「已完成個數／總數」顯示。
5. 儀器測試額外加入 `analyze_non_video_reports_error`（審查紀錄第 9 項）。
