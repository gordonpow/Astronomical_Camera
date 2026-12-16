# 規格：分段錄影存檔與片段頁預覽

需求：[1-requirements.md](1-requirements.md)

路徑相對 `app/src/main/java/com/gordonpow/meteorcam/`。時間軸：`EncodedSample.ptsUs` 與事件的 `startNs/1000` 是同一個相機時間軸（`ClipAssembler` 現在就直接比較兩者），以下稱「絕對 pts」。

## 1. 資料流

```
VideoEncoder.onSample ─► clip 通道 ─► 片段執行緒（launchClipConsumer，單一協程）
                                       ├─ SegmentRecorder.onSample(sample)   寫分段檔、輪替
                                       ├─ ClipPlanner.onSample/onEventStarted/onDecision  產生 ClipRange
                                       └─ ClipJobQueue：ClipRange 等到被已完成分段涵蓋 → SegmentClipper 剪出 → MediaStore
```

## 2. `encode/SegmentRecorder.kt`（新）

```kotlin
data class Segment(val index: Int, val file: File, val firstPtsUs: Long, val lastPtsUs: Long)
class SegmentRecorder(dir: File, segmentUs: Long, orientationDegrees: Int, formatProvider: () -> MediaFormat?)
```
- `onSample(s)`：
  - 第一個樣本必須是關鍵影格，在那之前的樣本丟棄；`formatProvider()` 為 null 時也丟棄。
  - 開新段：`MediaMuxer(File("seg_%05d.mp4"), MPEG_4)`，`setOrientationHint`，`addTrack(format)`，`start()`。
  - 寫入時 pts = `s.ptsUs - segFirstPts`；關鍵影格要帶 flags。
  - `s.isKeyFrame && s.ptsUs - segFirstPts >= segmentUs` 時，先結束目前分段，再以這個樣本開新段。
- 結束一段：`muxer.stop()`、`release()`，把 `Segment` 加入 `completed`，回傳給呼叫端。發生例外時記 log、刪除該檔，並把 `errorCount` 加 1。
- `finish(): Segment?`：結束錄製中的分段（停止偵測時呼叫）。
- `completed: List<Segment>`（依 index 排序）；`deleteOlderThan(keepIndex: Int, protectedRanges: List<LongRange>)`：刪除 index < keepIndex 的分段，但與任一 `protectedRanges` 時間重疊的不刪。
- 建立時清空 `dir`（AC-7：清掉異常結束留下的檔）。`release()` 會刪除整個資料夾。
- 分段資料夾：`context.filesDir/segments`。

## 3. `encode/ClipPlanner.kt`（由 `ClipAssembler` 改寫）

把 `ClipAssembler` 的決策邏輯保留，但不再保存樣本，只追蹤時間：

```kotlin
data class ClipRange<E>(val startUs: Long, val endUs: Long, val events: List<E>)
class ClipPlanner<E>(preUs: Long, postUs: Long, maxClipUs: Long)
  fun onSample(ptsUs: Long, isKey: Boolean): List<ClipRange<E>>
  fun onEventStarted(id: Long, startUs: Long)
  fun onDecision(id: Long, accepted: Boolean, endUs: Long, info: E?): List<ClipRange<E>>
  fun flush(lastPtsUs: Long): ClipRange<E>?
```
- 規則與目前相同：事件開始時，從 `startUs − preUs` 開啟待定範圍；所有事件都有決定，且最新樣本 pts ≥ 最晚結束時間 + `postUs` 時結算；有被接受的事件才輸出；重疊的事件合併（AC-5）。
- 上限 `maxClipUs = preUs + postUs + 30 s`；超過時依原本的切分規則切開，切點改為「時間」，不再是樣本索引。
- 原本 `ClipAssemblerTest` 的情境改寫成 `ClipPlannerTest`，邏輯保持一致。
- 刪除 `EncodedRingBuffer` 與其測試，以及 `ClipAssembler`。

## 4. `encode/SegmentClipper.kt`（新）

```kotlin
/** 純函式：挑出與 [startUs, endUs] 重疊的分段（依 index 排序）；第一段必須涵蓋 startUs，否則從可用的第一段開始。 */
fun selectSegments(segments: List<Segment>, startUs: Long, endUs: Long): List<Segment>

class SegmentClipper(context: Context) {
    suspend fun clip(segments: List<Segment>, startUs: Long, endUs: Long, orientationDegrees: Int,
                     startEpochMillis: (firstPtsUs: Long) -> Long,
                     buildMetadata: (fileName: String, durationMs: Long, firstPtsUs: Long) -> ClipMetadata): Result<SavedClip>
}
```
- 檔名沿用 `meteor_yyyyMMdd_HHmmss_SSS.mp4`，時間用 `startEpochMillis(firstPtsUs)`。MediaStore 寫入方式與 `ClipWriter.writeVideo` 相同（`IS_PENDING`）。插入後查回實際 `DISPLAY_NAME`，JSON 用 `writeClipJson`。
- 對每個選到的分段開 `MediaExtractor`，絕對 pts = `sampleTime + seg.firstPtsUs`。
  - 第一段：`seekTo(startUs − seg.firstPtsUs, SEEK_TO_PREVIOUS_SYNC)`；`firstPtsUs` 取第一個寫入樣本的絕對 pts。
  - 之後各段：每段都從開頭（關鍵影格）讀起。
  - 絕對 pts > `endUs` 就停止（相機編碼器沒有 B 影格，見風險）。
  - 寫入 pts = 絕對 pts − `firstPtsUs`，保證單調遞增：若 ≤ 上一個，就改成上一個 + 1。
- muxer 只有一條軌，用第一段的 `getTrackFormat(0)`。各段來自同一個編碼器工作階段，CSD 相同。
- 緩衝區大小依 `sampleSize` 動態擴充；失敗或取消時刪除 MediaStore 項目。
- 把 `VideoClipExporter` 與 `SegmentClipper` 共用的「建立 MediaStore 項目、查實際名稱、完成或清理」抽成 `encode/MediaStoreVideo.kt`，兩邊都改用它；`VideoClipExporter` 的行為不變。

## 5. `ClipJobQueue`（在 `MeteorEngine` 片段執行緒內）

- 待處理清單 `pending: List<ClipRange>`。
- 每當 `SegmentRecorder` 完成一段，以及停止偵測時，處理所有 `endUs ≤ 最新已完成分段.lastPtsUs` 的範圍：依序 `SegmentClipper.clip`（在 `Dispatchers.IO`，片段執行緒等它完成，保持順序），成功就 `clipsSaved++`，失敗就更新 `errorMessage`，與現在的 `launchWrite` 相同。
- 停止偵測：`planner.flush(lastPts)` → `recorder.finish()` → 處理全部待剪範圍（範圍結尾超出錄到的內容時剪到最後）→ `recorder.release()`。
- 保留規則：每完成一段，呼叫 `deleteOlderThan(newestIndex − 2, pending 與 planner 開啟中範圍)`。磁碟上保留 3 段已完成分段加上錄製中的 1 段；有待剪範圍需要的舊段不刪（AC-1）。
- `buildClipMetadata` 與 `CameraMeta` 照現在 `launchWrite` 的做法。`firstPtsUs` 改用剪輯結果的第一個樣本。

## 6. 設定（`AppSettings`、`SettingsRepository`、`SettingsScreen`）

- 新增 `segmentMinutes: Int = 1`，範圍 1..10。
- `preSeconds`、`postSeconds` 範圍改為 0..30，並在 `validated()` 中夾在 `segmentMinutes × 60` 以下。
- 移除 `bufferSeconds` 與 `ringRetentionSeconds`。DataStore 舊鍵忽略即可，不必刪除。
- 設定頁：移除「緩衝秒數」滑桿，新增「分段長度（分鐘）」滑桿；前後緩衝滑桿上限改為 30。
- `AppSettingsTest` 跟著更新。

## 7. 儲存空間（AC-7）

開始偵測前（`doStart`）：`可用空間 < storageStopMb + 4 × (bitrate × segmentMinutes × 60 / 8)` 時，不開始，並顯示「儲存空間不足，至少需要 N MB」。偵測中的停止條件照舊（`StopPolicy`）。

## 8. 片段頁預覽（`ui/screens/ClipsScreen.kt`、新檔 `ui/screens/ClipPlayerDialog.kt`）

- 點片段列（目前的 `onPlay`）改為開啟 `ClipPlayerDialog(item)`：全寬 `Dialog`，內含 `AndroidView(VideoView)` 與 `MediaController`（暫停、拖動進度），`setOnPreparedListener { it.isLooping = true; start() }`，影片依比例置中。
- 對話框下方顯示檔名、AI 判斷、來源，以及兩個按鈕：「以其他 APP 開啟」（原本的 `ACTION_VIEW` 行為）、「關閉」。
- 關閉時 `stopPlayback()`。

## 9. 任務

| ID | 內容 | 相依 |
|---|---|---|
| T-1 | §3 `ClipPlanner`＋測試；§4 純函式 `selectSegments`＋測試；§6 設定 | — |
| T-2 | §2 `SegmentRecorder`、§4 `SegmentClipper`、`MediaStoreVideo` 抽出 | T-1 |
| T-3 | §5 引擎整合、§7、刪除 `ClipAssembler`／`EncodedRingBuffer` | T-2 |
| T-4 | §8 片段頁預覽 | — |
| T-5 | 測試（見下）＋完整建置 | 全部 |

## 10. 驗證

| AC | 方式 |
|---|---|
| AC-9 JVM | `ClipPlannerTest`（原 `ClipAssemblerTest` 情境＋上限切分）、`SegmentSelectTest`（單段、跨兩段、起點早於第一段、結尾晚於最後一段）、`SegmentRetentionTest`（`deleteOlderThan` 的保留規則可抽成純函式 `segmentsToDelete(segments, keepIndex, protected)` 測試）、`AppSettingsTest` |
| AC-9 儀器 | `encode/SegmentClipperTest`：用 `VideoEncoder`（或 `SyntheticVideoGenerator` 的編碼流程）產生 6 秒 30 fps 樣本，`segmentUs = 2 s` 寫入 `SegmentRecorder`，對 `[1.5 s, 4.5 s]` 剪輯，`MediaExtractor` 讀回：樣本 pts 嚴格遞增、時長在 3.0～4.6 秒（起點對齊關鍵影格）；結束後刪除 |
| 其他 | 建置通過；功能待實機測試 |

## 11. 風險

- 相機的 MediaCodec 編碼器（AVC／HEVC 的 Surface 輸入）一般不輸出 B 影格。若遇到有 B 影格的裝置，結尾可能少幾格，`SegmentClipper` 的單調遞增保護可以防止 muxer 拋出例外。
- 分段切換時 `MediaMuxer.stop()` 需要數十毫秒，期間片段執行緒會延遲，但通道沒有上限，不會丟樣本。
- 程序被系統結束時，錄製中的分段無法讀取（沒有 moov）。下次開始偵測時會清掉；已完成分段中尚未剪出的流星會遺失。
- 前後緩衝最長 30 秒，片段最長約 90 秒，每個片段約 90 MB。

## 12. 回退方式

功能集中在片段執行緒。保留 git 歷史，需要時可回復成 `ClipAssembler` 加 `EncodedRingBuffer`。

## 審查紀錄

2026-12-16，由全新的 Sonnet 子代理審查。以下修正優先於正文。

1. **採用：備援編碼器會在中途改變格式。**
   - `SegmentRecorder.onSample` 新增參數 `formatGen: Int`（引擎每次建立編碼器時 +1），並配合 `formatProvider`。
   - 代數改變時，丟棄非關鍵影格，直到新代數的第一個關鍵影格，在那裡強制切段。
   - `Segment` 新增 `formatGen`。
   - `selectSegments` 只選與第一段同代數且 index 連續的分段，遇到不同代數或缺口就截斷。
2. **採用：停止流程。**
   - `SegmentRecorder` 在 `finish()` 之後設定 `closed`，之後的樣本一律丟棄。
   - `doStop` 對片段工作的等待不設上限（`clipJob.join()`），停止時剪片可能很久。
   - `doStart` 若發現上一個 `clipJob` 仍在執行，先 `join()` 再開始。
   - 分段資料夾改為 `filesDir/segments/<sessionId>`（用開始偵測的毫秒時間）。開始時只刪除其他 session 的資料夾。
3. **採用：分段缺口**，處理方式同第 1 點，`selectSegments` 只取連續 index。缺口造成範圍被截斷時記 log。
4. **採用：剪片不阻塞 recorder。**
   - 片段執行緒只負責 recorder 與 planner。
   - 剪片交給獨立的單一 worker 協程，經由 `Channel<ClipJob>` 傳送，`ClipJob` 內含範圍與當時的分段清單快照。
   - 保留規則中受保護的範圍 = 已送出但尚未完成的工作（用 `AtomicReference<List<LongRange>>`）＋ planner 開啟中的範圍。
   - worker 完成一個工作後，從受保護清單移除它，並通知片段執行緒做一次保留清理。
   - 受保護的舊段最多 6 段，超過時記 log，並刪除最舊的受保護分段。
5. **採用：儲存空間預留。**
   - 預留量改用有效位元率（HDR 時乘以 `HDR_BITRATE_FACTOR`），並以 6 段計算。
   - `StopPolicy` 用的可用空間是即時查詢，已經扣掉分段佔用的空間。這點寫在程式註解中，AC-7 的「算進去」由此滿足。
6. **採用**：第一段的 seek 時間用 `max(0, …)`；seek 後若 `sampleTime < 0`，回傳失敗。
7. **採用**：
   - 切分時，前半段的 `endUs = cutPts − 1`。
   - `ClipPlanner` 保存最近的關鍵影格時間清單（只保留開啟中範圍以後的），用來找切點。
8. **採用**：新增 `ClipPlanner.openRangeStartUs(): Long?`。
9. **採用**：`finish()` 遇到 `stop()` 例外時刪除該段，並繼續處理待剪範圍；只有 1 個樣本的分段也視為有效。
10. **採用**：`SegmentClipper` 的順序是：先開 extractor 並 seek，取得第一個樣本的絕對 pts，再插入 MediaStore（檔名與 DATE_TAKEN 需要用到這個時間）。
11. **採用**：「回退方式」改為「用 git revert 回復」。
12. **採用**：預覽不使用 `MediaController`，改用 Compose 自繪控制列：播放／暫停按鈕、`Slider`（每 250 ms 從 `VideoView.currentPosition` 更新，拖動時呼叫 `seekTo`），以及時間文字。不新增相依套件。

## 實作偏差

1. `ClipWriter` 類別已刪除（引擎改用 `SegmentClipper`，沒有其他使用者）；保留 `SavedClip` 與 `writeClipJson`。
2. `selectSegments`、`segmentsToDelete` 與 `Segment` 放在 `encode/SegmentRecorder.kt`（純函式，JVM 可測）；`SegmentClipper.clip` 內部會再呼叫 `selectSegments`，所以引擎直接傳入完成分段的快照。
3. 保留規則：每完成一段，保留最新 3 段已完成分段（`newestIndex - 2` 以上）；受保護舊段加上正常分段的已完成總數上限取 6（`SEGMENT_RESERVE_COUNT`，與空間預留同值），超過時記 log 並刪除最舊的。審查紀錄第 4 點「受保護的舊段最多 6 段」解讀為「已完成分段總數最多 6 段」。
4. 保護範圍 = 尚在等待分段涵蓋的 pending 範圍 + 已送 worker 未完成的工作 + planner 開啟中的範圍（起點到最新 pts）。
5. `ClipPlanner` 的範圍結尾直接用 `最晚事件結束 + postUs`（不是結算當下的樣本 pts）；`flush(lastPtsUs)` 的結尾取兩者較小值。
6. `ClipCommand.Flush` 改成無參數物件；`doStop` 送出 `Flush` 後立刻 `close()` 通道並 `join()` 片段工作（無上限），不再用 `CompletableDeferred` 與逾時。`Flush` 之後通道殘留的樣本會被丟棄。
7. 編碼器代數：引擎用 `AtomicInteger encoderGen`，每次 `createEncoder` +1；片段執行緒丟棄代數小於已見最大代數的樣本（舊編碼器殘留）。
8. 儲存空間預留：新增 `segmentReserveBytes`、`insufficientStorageMessage`（`EngineHelpers.kt`）與 `effectiveBitrate`（`VideoEncoder.kt`，原私有常數 `HDR_BITRATE_FACTOR` 搬到檔案層級）。HDR 判斷用 `s.hdr && caps.hdr.available`（編碼器建立前的保守估計）。可用空間用與 `Watchdog` 相同的外部儲存路徑查詢。
9. 分段寫入錯誤（`SegmentRecorder.errorCount` 增加）時，狀態列顯示「分段錄影寫入失敗」。
10. 預覽：`ClipPlayerDialog` 的 `VideoView` 放在固定 16:9 的黑底區域內（直式影片會左右留黑）；片段列與對話框共用 `aiVerdictText`。新增字串：`clips_open_external`、`clips_player_*`、`settings_segment`（取代 `settings_buffer`）。
11. 新增 `AppSettings.PRE_SECONDS_RANGE`；`POST_SECONDS_RANGE` 改為 0..30。因 `segmentMinutes ≥ 1`（60 秒）大於 30 秒，「不超過分段長度」的夾限實際不會生效，但程式仍保留。
12. 儀器測試 `SegmentClipperTest` 用 `SyntheticVideoGenerator` 產生的 H.264 影片讀出前 6 秒樣本（pts 加 10 秒位移），不另開編碼器；只確認能編譯，未在裝置上執行。
13. 另新增 JVM 測試：`ClipPlayerTimeTest`（時間格式）、`EngineHelpersTest` 的預留空間與訊息。
