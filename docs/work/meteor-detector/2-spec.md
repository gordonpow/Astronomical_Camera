# 規格：流星即時偵測相機 APP（MeteorCam）

對應需求：[1-requirements.md](1-requirements.md)

## 設計

### 總覽與資料流

```
Camera2 ──┬── 編碼器輸入 Surface（MediaCodec H.264, 1920x1080@30, I 幀間隔 1 s）
          │      └─► EncodedRingBuffer（記憶體，保留最近 N 秒已編碼樣本）
          │             └─► ClipAssembler（待定片段：前緩衝 + 事件 + 後緩衝）
          │                    └─(接受)► ClipWriter（MediaMuxer → MediaStore MP4 + JSON）
          │
          └── ImageReader YUV_420_888（1280x720，只取 Y 平面）
                 └─► FrameDetector（OpenCV：縮到 640 寬、背景抑制、差分、門檻、HoughLinesP）
                        └─► EventTracker（純 Kotlin：跨影格把線段串成事件，判斷時長）
                               └─► EventAccumulator（每個事件的差分最大值投影）
                                      └─(事件結束)► MeteorClassifier（LiteRT/TFLite，可缺）
                                                     └─► ClipAssembler.decide(event, accepted)
```

兩條串流的時間戳都來自相機感光元件（`Image.timestamp` 與編碼器輸出的 `presentationTimeUs`，同一時鐘），用時間戳對齊偵測事件與影片樣本。

### 主要決策

1. **直接用 Camera2，不用 CameraX**：CameraX 的 `VideoCapture` 只能錄到檔案，拿不到已編碼的樣本，無法做記憶體環形緩衝。Camera2 可同時輸出到 MediaCodec 輸入 Surface 與 ImageReader，並設定 `SENSOR_EXPOSURE_TIME`、`SENSOR_SENSITIVITY`、`LENS_FOCUS_DISTANCE = 0`（無限遠）。
2. **只開兩條串流（編碼器 PRIV 1080p + YUV 720p）**：預覽畫面用分析影格（灰階）轉 Bitmap 畫在 Compose 上，約 10 fps，並疊上偵測到的線段。這樣避開三串流組合在部分裝置不支援的問題，也讓預覽可隨時關閉而不必重建相機工作階段。代價：預覽是灰階、解析度較低（夜空可接受）。
3. **環形緩衝存已編碼樣本，不存原始影格**：1080p、8 Mbps 下 3 秒約 3 MB；原始影格要數百 MB。片段開頭必須是關鍵幀，所以緩衝實際保留到「前緩衝秒數之前的最近一個關鍵幀」。
4. **待定片段放在記憶體，ML 決定後才寫檔**：事件開始時就建立待定片段（從環形緩衝取前緩衝），持續追加樣本直到事件結束 + 後緩衝秒數；期間如有新事件就延長。所有事件都有決定後：任一事件被接受 → 寫成 MP4；全部被否決 → 丟棄。待定片段總長上限 30 秒（常數），超過時：已有被接受的事件 → 先寫出、從下一個關鍵幀開新片段；否則丟棄最舊的部分。
5. **事件時長規則放在純 Kotlin 的 EventTracker**，方便 JVM 單元測試；OpenCV 只在 FrameDetector 與 EventAccumulator 中使用。
6. **ML 模型可缺**：載入順序 `filesDir/models/meteor_classifier.tflite`（使用者匯入）→ `assets/meteor_classifier.tflite`（打包）→ 沒有（略過 ML，`ml_skipped: true`）。第一版兩者都沒有。
7. **JSON 中繼資料存在 `Documents/MeteorCam/<影片檔名去副檔名>.json`**：Android 11 以後 APP 不能在 `Movies/` 建立非媒體檔，但可以用 `MediaStore.Files`（`RELATIVE_PATH = Documents/MeteorCam`）寫入 `Documents/`。使用者在檔案管理員看得到，解除安裝 APP 也不會遺失。片段列表用影片檔名對應 JSON。
8. **整晚運作**：偵測期間由前景服務（`foregroundServiceType="camera"`）持有引擎與部分喚醒鎖（Partial WakeLock，12 小時逾時，Watchdog 每輪續約）。Android 14+ 規定相機類型前景服務必須在 APP 可見時啟動、且已授予 CAMERA 權限，所以只從可見的 MainActivity 按「開始偵測」啟動；`onStartCommand` 回傳 `START_NOT_STICKY`（系統重啟服務時 APP 不可見，會被拒），`startForeground` 用 try/catch 包住，失敗時停止並顯示原因。「暗螢幕模式」用全黑覆蓋 + 視窗亮度 0 + 保持螢幕常亮，點一下退出。
9. **執行緒模型**：
   - 相機影格與偵測在「偵測執行緒」（HandlerThread）。
   - 編碼器輸出在「編碼執行緒」，每個樣本複製成不可變 `EncodedSample` 後丟到「片段執行緒」。
   - EncodedRingBuffer 與 ClipAssembler **只在片段執行緒**存取（單一執行緒的 `CoroutineDispatcher`，`Dispatchers.Default.limitedParallelism(1)`）。偵測執行緒的事件與決定也 post 到這個執行緒。所以這兩個類別本身不需要鎖，但不是執行緒安全的，類別註解要寫明。
   - ClipWriter 在 IO 協程，拿到的是樣本清單的不可變複本。
10. **參數依幀率換算**：長曝光會讓幀率降到 4 fps 左右，固定毫秒數的參數會失效。FrameDetector 與 EventTracker 以實際影格間隔 `frameIntervalMs`（最近 30 影格時間戳差的中位數）換算：
    - `ref` 視窗 K = clamp(ceil(500 / frameIntervalMs), 3, 8) 影格。
    - `maxGapMs` = max(250, 2.5 × frameIntervalMs)。
    - `closeAfterMs` = max(400, 3 × frameIntervalMs)。
    - 有效 `minFrames` = 單格間隔 > 100 ms 時為 1，否則用設定值。
    - 設定頁在曝光 > 1/10 s 時提示「長曝光會降低幀率，可能漏掉短暫流星」。

考慮過但不採用：
- CameraX `ImageAnalysis` + `VideoCapture`：無法取得已編碼樣本（見決策 1）。
- 待定片段寫到暫存檔：記憶體上限 30 秒約 30 MB 可接受，寫檔反而增加 I/O 與清理邏輯。
- 每個影格都跑 ML：耗電發熱，與整晚運作衝突。

### 偵測演算法（FrameDetector）

輸入：Y 平面（依 `rowStride` 複製成連續 `ByteArray`）→ `Mat` CV_8UC1 → 等比例縮到寬 `analysisWidth`（預設 640）。

1. `GaussianBlur` 3x3。
2. 參考影像 `ref` = 前 K 張（K 依決策 10 換算，30 fps 時為 8）縮小影格的逐像素最大值（星點閃爍不會被當成新亮點）。前 K 張還沒滿時只更新、不輸出偵測。
3. `diff = subtract(cur, ref)`（飽和減法，只留變亮的部分）。
4. 門檻 `thr = max(minThreshold=12, mean(diff) + 4 * std(diff))`，`threshold` 二值化；`morphologyEx(OPEN, 2x2)` 去除孤立雜點。
5. 全域變化判斷：二值圖非零像素比例 > 2%（閃電、車燈、曝光改變）→ 回傳 `FrameResult(globalChange = true)`，不輸出線段，清空 `ref` 歷史重新累積。
6. `HoughLinesP(rho=1, theta=π/180, threshold=15, minLineLength = minLineFraction × 短邊, maxLineGap=4)`。
7. 同一影格內方向差 ≤ 10° 且端點距離 ≤ 8 px 的線段合併成一條。
8. 每條線段計算沿線最大亮度（取 `cur` 原值）。
9. 輸出 `FrameResult(timestampNs, segments: List<LineSegment>, diffMat, globalChange)`；座標換算回「分析影像座標」並附縮放比例，JSON 輸出時換成 1920x1080 影片座標。

### 事件追蹤（EventTracker，純 Kotlin）

- 新線段與進行中事件的關聯條件：線段中點到事件擬合直線的垂直距離 ≤ 12 px，且方向差 ≤ 12°，且與該事件最後一次偵測相隔 ≤ `maxGapMs`（依決策 10 換算）。符合多個事件時選距離最近的。不符合任何事件 → 新事件。
- 事件在最後一次偵測後 `closeAfterMs`（依決策 10 換算）沒有新線段時結束。EventTracker 每影格都要被呼叫（即使沒有線段），才能依時間戳關閉事件。
- 事件持續時間（最後 − 最初時間戳）超過 `maxEventMs`（預設 3000）→ 狀態改為 `TOO_LONG`，立即通知 ClipAssembler 否決；之後同一條軌跡上的線段繼續被這個事件吸收（避免飛機分段產生新候選），直到它結束。
- 結束時判定為候選事件的條件：狀態不是 `TOO_LONG`，偵測影格數 ≥ 有效 `minFrames`（預設 2，長曝光時為 1，見決策 10），整條軌跡長度（所有端點投影到擬合直線上的跨距）≥ 最短線長。
- 對外事件：`onEventStarted(id, tsNs)`、`onEventUpdated(id, segment)`、`onEventRejected(id, reason)`、`onCandidate(CandidateEvent)`。介面用回傳值（`TrackerOutput` 清單）而非回呼，方便測試。

### 事件累積與 ML（EventAccumulator、MeteorClassifier）

- EventAccumulator：每個進行中事件持有一張 `Mat`，每影格做 `max(acc, diff)`；事件結束時取事件外框（外擴 16 px）、裁切、縮放到 64x64、正規化成 `float[0,1]`，作為 ML 輸入；同時輸出整張 640 寬的疊加圖（供訓練資料與縮圖）。
- MeteorClassifier：LiteRT `Interpreter`，輸入 `[1,64,64,1] float32`，輸出 `[1,1] float32`（sigmoid 機率）。模型合約寫在 `docs/ml-model-contract.md`。推論在偵測執行緒上同步執行。

### 編碼、緩衝、片段（VideoEncoder、EncodedRingBuffer、ClipAssembler、ClipWriter）

- VideoEncoder：`MediaCodec` `video/avc`，`COLOR_FormatSurface`，`KEY_BIT_RATE` = 設定值（預設 8 Mbps），`KEY_BITRATE_MODE` = CBR（`EncoderCapabilities.isBitrateModeSupported` 不支援時用預設），`KEY_FRAME_RATE` 30，`KEY_I_FRAME_INTERVAL` 1；在自己的 HandlerThread 用非同步回呼取輸出；`INFO_OUTPUT_FORMAT_CHANGED` 時保存 `MediaFormat`（含 csd-0/csd-1）給 ClipWriter。輸出樣本複製成 `EncodedSample(ptsUs, isKeyFrame, data: ByteArray)`。
- EncodedRingBuffer（純 Kotlin）：`add(sample)`；保留最近 `max(bufferSeconds, preSeconds + 2)` 秒（多出的 2 秒涵蓋 1 秒 I 幀間隔與偵測、通知延遲，避免事件晚到時前緩衝已被修剪），但永遠保留「`now − bufferSeconds` 之前最近的關鍵幀」以後的所有樣本；`snapshotFrom(ptsUs)` 回傳從 `≤ ptsUs` 的最近關鍵幀開始的樣本。
- ClipAssembler（純 Kotlin 狀態機）：
  - 狀態 `IDLE` / `PENDING`。
  - `onEventStarted(id, tsUs)`：IDLE → 以 `ring.snapshotFrom(tsUs − pre)` 建立待定片段，進入 PENDING；PENDING → 把 id 加入待決清單。
  - `onSample(sample)`：PENDING 時追加；`ptsUs > 最後事件結束 + post` 且所有事件已有決定 → 結算。
  - `onDecision(id, accepted, info)`：記錄決定。
  - 結算：任一接受 → 回傳 `ClipToWrite(samples, events)`；否則丟棄。結算後回 IDLE。
  - 總長 30 秒上限處理見決策 4。
  - `bufferSeconds` 必須 ≥ `preSeconds`，設定頁強制。
- ClipWriter：檔名 `meteor_yyyyMMdd_HHmmss_SSS.mp4`；用 `MediaStore.Video.Media`（`RELATIVE_PATH = Movies/MeteorCam`，`IS_PENDING` 1 → 寫完設 0），`openFileDescriptor(uri, "rw")`（MediaMuxer 需要可讀寫、可 seek 的 fd）後 `MediaMuxer(FileDescriptor, MUXER_OUTPUT_MPEG_4)`。`muxer.setOrientationHint` 依 `SENSOR_ORIENTATION` 與開始偵測時的顯示旋轉計算（與 `CameraCharacteristics` 標準公式相同），方向同時寫入 JSON。`presentationTimeUs` 以片段第一個樣本為 0 重新起算。寫入在 IO 協程，不阻塞偵測執行緒。失敗時刪除 pending 項目。
- JSON 用 kotlinx.serialization 產生（`ClipMetadata` 為 `@Serializable` 資料類別，序列化可在 JVM 測試）。
- JSON 中繼資料欄位：`file`、`start_time`（ISO 8601，含時區）、`duration_ms`、`events[]`（`start_offset_ms`、`duration_ms`、`segments[]`（影片座標 x1,y1,x2,y2）、`peak_brightness`、`ml_score`（無模型為 null）、`ml_skipped`、`accepted`）、`camera`（`exposure_ns`、`iso`、`manual`、`width`、`height`、`fps`、`orientation_degrees`）、`app_version`。`exposure_ns`、`iso` 取自最近一筆 `TotalCaptureResult` 的 `SENSOR_EXPOSURE_TIME`、`SENSOR_SENSITIVITY`（自動模式也有實際值）。
- 牆鐘時間換算：相機 `SENSOR_INFO_TIMESTAMP_SOURCE == REALTIME` 時 `wall = currentTimeMillis − (elapsedRealtimeNanos − ts)/1e6`；否則用收到影格當下的 `currentTimeMillis` 近似。
- 編碼器 Surface 輸入時，輸出 `presentationTimeUs` 即為相機時間戳 / 1000。第一版不做校正，只在第一個輸出樣本時記錄 log：與最近分析影格時間戳的差值，超過 1 秒時記 warning，留待實機確認。

### 相機（CameraController）

- 選後鏡頭中 `LENS_FACING_BACK` 第一個；讀取能力：`REQUEST_AVAILABLE_CAPABILITIES` 是否含 `MANUAL_SENSOR`、曝光與 ISO 範圍、`LENS_INFO_MINIMUM_FOCUS_DISTANCE`（0 表示定焦，跳過對焦設定）、`SENSOR_INFO_TIMESTAMP_SOURCE`。
- 兩種模式：`PREVIEW`（只有 ImageReader）與 `DETECTING`（ImageReader + 編碼器 Surface）；切換時重建工作階段（約 0.5 秒空檔，可接受）。
- 工作階段建立失敗時把編碼器降到 1280x720 再試一次；再失敗 → 回報錯誤狀態並顯示訊息。
- 手動模式：`CONTROL_AE_MODE_OFF`、`SENSOR_EXPOSURE_TIME`、`SENSOR_SENSITIVITY`、`SENSOR_FRAME_DURATION = max(exposure, 33_333_333)`；自動模式：`CONTROL_AE_TARGET_FPS_RANGE` 取包含 30 的最低下限範圍。兩種模式都 `CONTROL_AF_MODE_OFF` + `LENS_FOCUS_DISTANCE = 0`（支援時）。
- 腳架固定：關閉 `LENS_OPTICAL_STABILIZATION_MODE`、`CONTROL_VIDEO_STABILIZATION_MODE`（防手震會讓整幅畫面漂移，觸發全域變化）；`NOISE_REDUCTION_MODE` 用支援清單中的 `MINIMAL`，沒有就 `OFF`，再沒有就 `FAST`（時域降噪會抹掉短暫亮線）。
- 每筆 `TotalCaptureResult` 記下實際曝光時間與 ISO，供 JSON 使用。
- 相機斷線或錯誤（`onDisconnected`、`ERROR_CAMERA_IN_USE` 等）：偵測中時以 2、4、8 秒退避重試 3 次，重試期間狀態顯示「相機重新連線中」；都失敗才停止偵測並發通知。
- 設定變更（曝光、ISO）時只更新重複請求（`setRepeatingRequest`），不重建工作階段。
- ImageReader `maxImages = 3`，用 `acquireLatestImage`；跳過的影格計入「丟棄影格數」。

### 引擎與服務（MeteorEngine、DetectionService、Watchdog）

- `MeteorEngine`：程序層級單例（在 `MeteorApp : Application` 建立），持有 CameraController、偵測管線、編碼器、ClipAssembler；對外 `status: StateFlow<EngineStatus>`、`preview: StateFlow<PreviewFrame?>`、`startPreview()`、`stopPreview()`、`startDetection()`、`stopDetection(reason)`。
- `EngineStatus`：`mode`（IDLE/PREVIEW/DETECTING/ERROR）、`processingFps`、`framesAnalyzed`、`framesDropped`、`candidates`、`clipsSaved`、`lastStopReason`、`errorMessage`、`manualSupported`。
- `DetectionService`：`startForeground` 帶常駐通知（顯示片段數，有「停止」動作）；`onCreate` 取 Partial WakeLock（12 小時逾時）；`onStartCommand` 回傳 `START_NOT_STICKY`；`onDestroy` 釋放並停止偵測。UI 按「開始偵測」→ 檢查 CAMERA 權限 → `startForegroundService` → 服務呼叫 `engine.startDetection()`。
- 非正常結束提示：開始偵測時在 SharedPreferences 寫 `detectionRunning = true`，正常停止時清掉；下次啟動 APP 若仍為 true，主畫面顯示「上次偵測非正常結束（可能被系統關閉），進行中的片段已遺失」並清掉旗標。
- `Watchdog`：每 30 秒取樣電量、充電狀態、熱狀態、可用空間，交給純函式 `StopPolicy.check(battery, charging, thermalStatus, freeBytes, settings): StopReason?`（JVM 測試），有理由就 `stopDetection(reason)`，服務發出另一則通知說明原因。規則：電量 < 門檻且未充電；熱狀態 ≥ `THERMAL_STATUS_SEVERE`；可用空間 < 門檻。同時續約 WakeLock。
- 生命週期：MainActivity `onStart` → 有權限且未偵測時 `startPreview()`；`onStop` → 未偵測時 `stopPreview()`。偵測中離開 APP，相機與偵測繼續。

### 介面（Jetpack Compose，文字全為繁體中文）

- **主畫面**：權限處理（AC-1）、預覽 Bitmap + 線段疊加、狀態列（AC-3）、「開始偵測／停止」、「暗螢幕」按鈕、底部導覽到「片段」「設定」「訓練資料」「離線測試」（開發者模式才顯示）。
- **設定**：手動曝光開關、曝光時間（滑桿，對數刻度，範圍取裝置能力與 1/1000–1/4 s 的交集）、ISO、緩衝秒數（1–10）、前後秒數（0–緩衝秒數）、最短線長比例、事件最長時間、ML 門檻、收集訓練資料、電量／空間門檻、位元率、匯入模型（SAF 開啟 `.tflite`，複製到 `filesDir/models/`）、開發者模式。
- **片段**：用 MediaStore 查 `Movies/MeteorCam` 的影片，顯示縮圖、時間、ML 分數（讀 JSON）；點擊用 `ACTION_VIEW` 交給系統播放器；長按或按鈕刪除（API 30+ 用 `MediaStore.createDeleteRequest`；API 29 捕捉 `RecoverableSecurityException`；自己建立的檔案直接刪），同時刪 JSON。
- **訓練資料**（AC-10）：格狀顯示樣本疊加圖，每張可標「是流星／不是流星／未標」；「匯出」用 SAF 建立 zip。
- **離線測試**（AC-13）：SAF 選 MP4 → OfflineAnalyzer 解碼並跑 FrameDetector + EventTracker + 分類器 → 顯示事件清單（影片內時間、持續時間、ML 分數、是否接受）與效能：平均與 P95 每影格處理時間、換算處理幀率，並標示是否達到「≥ 擷取幀率的一半」。
- 開發者模式另有「產生測試影片」按鈕：用 MediaCodec 編出 10 秒合成影片（黑底、隨機閃爍星點、第 3 秒一條 0.3 秒亮線、第 6–9 秒一個緩慢移動的亮點），存到 APP 快取並直接跑離線測試，預期結果：1 個候選事件、緩慢亮點不是候選。

### 訓練資料（TrainingSampleStore、TrainingExporter）

- 開啟收集時，**每個候選事件**（不論 ML 結果、不論有沒有模型）都存一筆：`filesDir/training/<id>/input.png`（64x64 ML 輸入）、`stack.jpg`（640 寬疊加圖）、`meta.json`（時間、ML 分數、是否接受、標籤）。
- 只存疊加圖與 ML 輸入圖，不存影片（需求 AC-10 已於 2026-12-15 修訂）。原因：訓練只需要 ML 輸入圖；疊加圖已能看出軌跡供人工標註；被否決的候選事件可能整晚上百個。
- 匯出 zip：`samples/<id>/input.png`、`samples/<id>/stack.jpg`、`labels.csv`（`id,label,ml_score,accepted,timestamp`）。

### 要改的檔案

全部為新增。

| 檔案 | 內容 |
|---|---|
| `settings.gradle.kts`、`build.gradle.kts`、`gradle.properties`、`gradle/libs.versions.toml`、`gradle/wrapper/*`、`gradlew`、`gradlew.bat` | Gradle 專案設定與 wrapper |
| `app/build.gradle.kts` | Android 應用模組：`applicationId = "com.gordonpow.meteorcam"`、`minSdk 29`、kotlinx.serialization 外掛、`compileSdk/targetSdk 36`、Compose、`abiFilters arm64-v8a, x86_64`、相依套件 |
| `app/src/main/AndroidManifest.xml` | 權限：`CAMERA`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_CAMERA`、`POST_NOTIFICATIONS`、`WAKE_LOCK`（APP 自己建立的媒體不需讀取權限）；`DetectionService`（`foregroundServiceType="camera"`） |
| `app/src/main/res/values/strings.xml` | 繁體中文字串 |
| `app/src/main/java/com/gordonpow/meteorcam/MeteorApp.kt` | Application，建立 MeteorEngine、通知頻道、`OpenCVLoader.initLocal()` |
| `.../settings/AppSettings.kt`、`SettingsRepository.kt` | 設定資料類別、預設值、驗證、DataStore 讀寫 |
| `.../detect/LineSegment.kt`、`FrameDetector.kt`、`EventTracker.kt`、`EventAccumulator.kt`、`MeteorClassifier.kt`、`CandidateEvent.kt` | 偵測管線 |
| `.../encode/EncodedSample.kt`、`EncodedRingBuffer.kt`、`ClipAssembler.kt`、`VideoEncoder.kt`、`ClipWriter.kt`、`ClipMetadata.kt` | 編碼、緩衝、片段 |
| `.../camera/CameraController.kt`、`CameraCapabilities.kt` | Camera2 控制 |
| `.../engine/MeteorEngine.kt`、`EngineStatus.kt`、`DetectionService.kt`、`Watchdog.kt` | 引擎、前景服務、自動停止 |
| `.../clips/ClipRepository.kt` | 片段查詢、刪除、讀 JSON |
| `.../training/TrainingSampleStore.kt`、`TrainingExporter.kt` | 訓練資料 |
| `.../offline/OfflineAnalyzer.kt` | 離線測試解碼與分析 |
| `.../ui/MainActivity.kt`、`ui/theme/*`、`ui/screens/MainScreen.kt`、`SettingsScreen.kt`、`ClipsScreen.kt`、`TrainingScreen.kt`、`OfflineScreen.kt` | 介面 |
| `.../engine/StopPolicy.kt` | 自動停止的純函式判斷 |
| `.../offline/SyntheticVideoGenerator.kt` | 產生合成測試影片 |
| `app/src/test/java/.../EventTrackerTest.kt`、`EncodedRingBufferTest.kt`、`ClipAssemblerTest.kt`、`AppSettingsTest.kt`、`ClipMetadataTest.kt`、`StopPolicyTest.kt` | JVM 單元測試 |
| `app/src/androidTest/java/.../FrameDetectorTest.kt` | 合成影格的偵測測試（需裝置執行） |
| `docs/ml-model-contract.md` | 模型輸入輸出合約、放置位置 |
| `README.md` | 專案說明、建置方式 |
| `.gitignore` | 加入 Android 建置產物 |

### 介面與設定

`AppSettings` 鍵與預設值：

| 鍵 | 預設 | 範圍／規則 |
|---|---|---|
| `manualExposure` | `true`（裝置不支援時視為 false） | — |
| `exposureTimeNs` | 33_333_333（1/30 s） | 裝置範圍 ∩ [1 ms, 250 ms] |
| `iso` | 1600 | 裝置範圍 |
| `bufferSeconds` | 3 | 1–10（實際保留 `max(bufferSeconds, preSeconds + 2)`） |
| `preSeconds` | 2 | 0–`bufferSeconds` |
| `postSeconds` | 2 | 0–10 |
| `minLineFraction` | 0.05 | 0.01–0.3 |
| `maxEventMs` | 3000 | 500–10000 |
| `minFrames` | 2 | 1–10 |
| `mlThreshold` | 0.5 | 0.0–1.0 |
| `collectTrainingData` | false | — |
| `batteryStopPercent` | 15 | 0–50 |
| `storageStopMb` | 1024 | 100–10240 |
| `bitrate` | 8_000_000 | 2–20 Mbps |
| `analysisWidth` | 640 | 320、480、640、960 |
| `developerMode` | false | — |

## 任務

建置工具：本機已快取 Gradle 9.1.0、AGP 8.13.1、Kotlin 2.2.21、Android SDK platform 36、build-tools 36.0.0。T-1 優先用這些版本；若 AGP 與 Gradle 版本不相容，改用 AGP 支援的 Gradle 版本（可連網下載）。其他套件（Compose BOM、LiteRT `com.google.ai.edge.litert:litert`、DataStore、coroutines、lifecycle、kotlinx-serialization-json）用目前最新穩定版。

OpenCV `org.opencv:opencv` 必須鎖定一個**原生函式庫支援 16 KB 頁面對齊**的版本（Android 15+ 的 16 KB 頁面裝置需要）。T-1 建置後用 `zipalign -c -P 16 -v 4 app-debug.apk` 檢查，`.so` 全部對齊才算完成；不對齊就換版本，並在「實作偏差」記錄。

| ID | 任務 | 相依 | 完成條件 |
|---|---|---|---|
| T-1 | 專案骨架：Gradle wrapper、版本目錄（加入所有後續任務需要的相依）、Manifest、MeteorApp、空白 MainActivity（Compose 顯示「MeteorCam」）、strings.xml、`.gitignore` | — | `./gradlew :app:assembleDebug` 成功；`./gradlew :app:testDebugUnitTest` 可執行；`zipalign -c -P 16` 檢查通過 |
| T-2 | AppSettings + SettingsRepository + `AppSettingsTest`；StopPolicy + `StopPolicyTest` | T-1 | 單元測試通過（預設值、範圍限制、`preSeconds ≤ bufferSeconds`；三種停止理由與充電中不因電量停止） |
| T-3 | LineSegment、CandidateEvent、EventTracker + `EventTrackerTest` | T-1 | 測試涵蓋：單一短事件 → 候選；30 fps 下只出現 1 影格 → 不是候選；4 fps（長曝光）下 1 影格 → 是候選；持續 > maxEventMs → TOO_LONG 並吸收後續線段；兩條平行但距離遠的軌跡 → 兩個事件；間隔 > maxGapMs → 新事件；全部通過 |
| T-4 | EncodedSample、EncodedRingBuffer、ClipAssembler、ClipMetadata + 測試 | T-1 | 測試涵蓋：快照從關鍵幀開始；修剪保留關鍵幀；事件延遲 1 秒才通知時前緩衝仍完整；事件接受 → 輸出片段且涵蓋前後秒數；否決 → 丟棄；後緩衝期間新事件 → 合併；TOO_LONG 否決；30 秒上限；ClipMetadata 序列化欄位名稱與 ISO 8601 時間；全部通過 |
| T-5 | FrameDetector、EventAccumulator（OpenCV）+ `FrameDetectorTest`（androidTest：合成黑底 + 隨機星點 + 一條亮線 → 偵測到線段；只有星點閃爍 → 無線段；整張變亮 → globalChange） | T-1、T-3 | 編譯通過；androidTest 編譯通過（`assembleDebugAndroidTest`） |
| T-6 | MeteorClassifier（模型可缺）+ `docs/ml-model-contract.md` | T-1、T-3 | 編譯通過；沒有模型時 `isAvailable == false`、`classify` 回傳 null |
| T-7 | CameraCapabilities、CameraController | T-2 | 編譯通過 |
| T-8 | VideoEncoder、ClipWriter、ClipRepository | T-4 | 編譯通過 |
| T-9 | TrainingSampleStore、TrainingExporter | T-3、T-5 | 編譯通過 |
| T-10 | MeteorEngine、EngineStatus、DetectionService、Watchdog（串起全部管線） | T-2～T-9 | 編譯通過；`lint` 無 error |
| T-11 | UI：MainActivity、主畫面、設定、片段、訓練資料、暗螢幕模式 | T-10 | 編譯通過；`lint` 無 error |
| T-12 | OfflineAnalyzer、SyntheticVideoGenerator + 離線測試畫面（含效能數據） | T-5、T-6、T-11 | 編譯通過 |
| T-13 | README、PROJECT_LOG 更新 | T-12 | 文件完成 |

平行分派：T-2、T-3、T-4 可平行；T-5、T-6、T-7、T-8 可平行（各自只新增自己的檔案，Gradle 相依已在 T-1 加齊）。

## 驗證計畫

預設只做程式碼層面驗證（建置、單元測試、lint、diff 審查）；功能面由使用者實機測試。

| AC | 驗證方式 | 證據 |
|---|---|---|
| AC-1 | 實機：首次啟動授權／拒絕 | 待使用者測試 |
| AC-2 | 實機：調曝光、ISO；在不支援裝置看到提示 | 待使用者測試；程式碼審查 CameraController 能力判斷 |
| AC-3 | 實機：開始／停止偵測看狀態列 | 待使用者測試 |
| AC-4 | `EncodedRingBufferTest` | 單元測試輸出 |
| AC-5 | `EventTrackerTest`、`FrameDetectorTest`（裝置）、離線測試的「產生測試影片」 | 單元測試輸出；待使用者跑 androidTest 與合成影片測試 |
| AC-6 | `ClipAssemblerTest`（接受／否決）；程式碼審查 MeteorClassifier 缺模型路徑 | 單元測試輸出 |
| AC-7 | `ClipAssemblerTest`（前後秒數、合併） | 單元測試輸出；實機片段長度待使用者確認 |
| AC-8 | `ClipMetadataTest` | 單元測試輸出 |
| 效能限制 | 離線測試畫面的每影格處理時間與「是否達標」 | 待使用者在實機跑 |
| AC-9 | 實機：相簿可見、APP 內播放與刪除 | 待使用者測試 |
| AC-10 | 實機：開啟收集、標註、匯出 zip | 待使用者測試 |
| AC-11 | 實機：關螢幕 30 分鐘後仍在偵測 | 待使用者測試 |
| AC-12 | `StopPolicyTest`；程式碼審查 Watchdog 取樣 | 單元測試輸出；待使用者測試 |
| AC-13 | 實機：選預錄影片跑離線測試 | 待使用者測試 |

## 邊界情況與風險

- **權限被拒**：相機拒絕 → 說明 + 前往設定；通知拒絕（Android 13+）→ 仍可偵測，只是看不到通知，主畫面提示。
- **相機被其他 APP 佔用或斷線**（例如來電）：依「相機」一節退避重試 3 次，都失敗才停止偵測，狀態 ERROR，服務發通知。
- **重新安裝 APP 後的舊片段**：MediaStore 只回傳本 APP 安裝期間建立的檔案；重裝後舊片段仍在相簿，但 APP 內列表看不到（不申請讀取權限的代價）。
- **處理太慢**：`acquireLatestImage` 自動丟棄舊影格，狀態列顯示丟棄數；偵測漏掉的機率提高但不會累積延遲。
- **時間戳不同步**：部分裝置的編碼器 `presentationTimeUs` 可能不是相機時間戳。對策：VideoEncoder 啟動後比較第一個輸出樣本與最近分析影格的時間差，若超過 1 秒，改以「單調時鐘差」換算的偏移量校正，並記錄 log。
- **編碼器格式變更前沒有 csd**：ClipWriter 等收到 `outputFormat` 後才能寫；之前觸發的片段延後寫入。
- **待定片段期間停止偵測**：已有接受事件 → 寫出現有樣本；否則丟棄。
- **儲存空間寫滿中途**：寫入失敗 → 刪除未完成檔案（API 29+ 刪 pending 項目），狀態顯示錯誤，Watchdog 下一輪會停止。
- **長時間記憶體**：所有 `Mat` 重複使用預先配置的緩衝；事件結束時釋放 EventAccumulator 的 `Mat`，避免整晚洩漏原生記憶體。
- **OEM 省電殺背景**：部分品牌仍會殺前景服務。主畫面提供「電池最佳化」說明與跳轉 `Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`（只開設定頁，不需額外權限；只在使用者點擊時）。
- **OpenCV APK 體積**：只打包 `arm64-v8a` 與 `x86_64`（模擬器）。
- **定焦鏡頭**：`LENS_INFO_MINIMUM_FOCUS_DISTANCE == 0` 時不設定對焦。
- 回退方式：全新專案，問題以 git 還原到前一個 commit。

## 審查紀錄

| 來源 | 意見 | 處理 |
|---|---|---|
| 規格審查（Sonnet） | FrameDetector 只要求編譯、效能限制無驗證 | 採用：離線測試加效能數據與合成影片產生器。不採用「agent 跑 connectedAndroidTest」：使用者規定功能測試由使用者自己做 |
| 規格審查 | AC-8 JSON 只靠程式碼審查 | 採用：kotlinx.serialization + `ClipMetadataTest` |
| 規格審查 | 自動模式下沒有曝光、ISO 可寫 | 採用：從 `TotalCaptureResult` 取實際值 |
| 規格審查 | Watchdog 無測試 | 採用：抽出 `StopPolicy` 純函式 + 測試 |
| 規格審查 | 長曝光下固定毫秒參數失效、`minFrames=2` 會漏掉單格流星 | 採用：決策 10，參數依實際幀率換算 |
| 規格審查 | `bufferSeconds == preSeconds` 時前緩衝會被修剪 | 採用：實際保留 `max(N, pre + 2)` 秒，加延遲通知測試 |
| 規格審查 | RingBuffer、ClipAssembler 跨執行緒存取 | 採用：決策 9，單一片段執行緒 |
| 規格審查 | 相機前景服務在 Android 14+ 的啟動限制、`START_STICKY` 重啟會失敗 | 採用：`START_NOT_STICKY`、權限檢查、try/catch，改寫決策 8 理由 |
| 規格審查 | 來電等搶走相機就直接停止 | 採用：退避重試 3 次 |
| 規格審查 | WakeLock 無逾時 | 採用：12 小時逾時 + 續約 |
| 規格審查 | 進程被殺無提示 | 採用：`detectionRunning` 旗標，下次啟動提示。不採用 `onTimeout`：只適用 dataSync／mediaProcessing 類型服務 |
| 規格審查 | 電池最佳化 intent 需要權限；讀取權限多餘 | 採用：改 `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`；移除讀取權限 |
| 規格審查 | MediaMuxer fd 要 `"rw"`；缺方向提示 | 採用 |
| 規格審查 | JSON 放 APP 專屬目錄，使用者看不到、解除安裝會遺失 | 採用：改寫入 `Documents/MeteorCam/` |
| 規格審查 | OIS／EIS、時域降噪會干擾偵測；夜空雜訊讓 VBR 位元率暴增 | 採用：關閉防手震、降噪 MINIMAL、CBR |
| 規格審查 | OpenCV 16 KB 頁面對齊 | 採用：鎖定版本並用 zipalign 檢查 |
| 規格審查 | `minSdk` 提到 29 可刪掉 API 26–28 分支 | 採用：使用者 2026-12-15 確認 minSdk 29 |
| 規格審查 | 時間戳偏移校正可簡化 | 採用：只記 log，實機確認後再補 |
| 規格審查 | AC-10 改存疊加圖、AC-12 加「未充電」條件，與需求不一致 | 採用：使用者 2026-12-15 確認，需求已修訂 |

## 模擬器測試後修正（2026-12-16，使用者同意修正）

模擬器測試（2026-12-15）發現 4 個介面問題，依下列方式修正。

| 任務 | 問題 | 做法 | 完成條件 |
|---|---|---|---|
| F-1 | 偵測頁預覽沒有依感光元件方向旋轉，直拿手機時畫面轉 90 度 | 旋轉角度 = `computeOrientationHint(sensorOrientation, displayRotationDegrees)`；`sensorOrientation` 取自 `engine.capabilities`，顯示旋轉取自目前 `Display.rotation`（介面層計算，不改引擎）。`PreviewPane` 新增 `rotationDegrees` 參數：90／270 度時用對調後的寬高計算等比例縮放，用 `withTransform { rotate(...) }` 以中心旋轉繪製影像與線段疊圖 | 直拿手機時預覽與錄下的影片方向一致；線段疊圖仍對準影像 |
| F-2 | 橫向時預覽縮成約 160×90 小圖 | `MainScreen` 依 `LocalConfiguration.orientation`：橫向時改成左右排列，左邊預覽（`weight(1f)`、填滿高度），右邊狀態面板與按鈕（固定寬度約 320dp，可捲動）；直向維持原樣 | 橫向時預覽佔畫面主要區域 |
| F-3 | 裝置不支援手動曝光時，設定頁仍可調曝光與 ISO | `capabilities.manualSensorSupported == false` 時，手動曝光開關與曝光時間、ISO 滑桿停用，並顯示「此裝置不支援手動曝光，使用自動模式」。支援時，滑桿範圍取設定範圍與 `exposureRangeNs`、`isoRange` 的交集（交集為空就用設定範圍）。`capabilities` 為 null（尚未開過相機）時維持可調 | 模擬器上設定頁滑桿停用並顯示提示 |
| F-4 | 片段剛存好時縮圖可能全黑 | 縮圖改由 APP 自己產生：`MediaMetadataRetriever.getFrameAtTime(第一個事件的 start_offset_ms + duration_ms/2，OPTION_CLOSEST)` 取出事件畫面（沒有 JSON 或事件時取影片中間）並縮小；失敗才退回 `ContentResolver.loadThumbnail`。記憶體快取以 uri + 修改時間為鍵 | 剛存好的片段縮圖顯示事件畫面，不是全黑 |

## 真實流星影片測試後修正（2026-12-16）

背景：用 Wikimedia Commons 的真實英仙座流星影片（固定機位、即時速度）測試。
- 1080p 影片中，流星每張畫面只移動約 10～15 個分析像素，單張差分的線段短於最短線長（短邊 × 0.05 = 18 px），整段流星都沒有線段。
- 以 Python 重現同一套演算法驗證：把最近約 120 ms 的差分取逐像素最大值後再找線段，1080p 與 720p 影片的流星都成為候選（各 1 個，10～13 張畫面）。最少畫面數改成 3 後，720p 影片沒有多出誤判。
- 模擬器的 `c2.goldfish.vp9.decoder` 把部分 720p VP9 影片解成錯誤畫面（左右重複的雜訊），會一直觸發全域變化。這是模擬器解碼器的問題，不改 APP。測試改用 H.264 MP4。

| 任務 | 做法 | 完成條件 |
|---|---|---|
| D-1 | `FrameDetector` 新增差分累積：`DetectorConfig.accumulateMs = 120`。張數 M = `clamp(round(accumulateMs / 影格間隔), 1, 8)`。保留最近 M 張單張差分，自適應門檻、開運算、霍夫線段都改在「最近 M 張差分的逐像素最大值」上做。全域變化仍用**單張**差分判斷。`reset()` 時清空累積。`FrameResult.diff` 維持單張差分（EventAccumulator 與 ML 輸入不變） | androidTest：每張畫面只出現一小段（短於最短線長）、沿同一直線前進的合成流星，連續 ≥ 3 張畫面輸出共線線段 |
| D-2 | `AppSettings.minFrames` 預設改為 3（範圍不變） | 單元測試更新 |
| D-3 | `ClipRepository` 縮圖：`getFrameAtTime` 改用 `OPTION_CLOSEST_SYNC`（片段 I 幀間隔 1 秒）；取到的畫面幾乎全黑（取樣平均亮度 < 3）時視為失敗，退回系統縮圖 | 模擬器片段頁縮圖不是全黑 |
| D-4 | 診斷工具保留：`OfflineAnalyzer.analyze` 新增選用參數 `frameLog`；androidTest `RealVideoProbeTest` 會把 `/sdcard/Download/MeteorTest/` 的影片複製到外部檔案目錄後逐張記錄（tag `MeteorProbe`），沒有影片時略過 | 已由 Opus 加入 |

## 實作偏差

- T-1：Kotlin 由快取的 2.2.21 改為 2.4.10。原因：LiteRT 2.4.2、kotlinx-serialization 1.13.0 與 kotlin-stdlib 2.4.10 的中繼資料版本為 2.4.0，Kotlin 2.2.x 編譯器讀不了。AGP 維持 8.13.1、Gradle 9.1.0。
- T-1：AndroidX 套件鎖在 compileSdk 36 與 AGP 8.13.1 可用的版本（最新版需要 AGP 9.1 與 compileSdk 37）：Compose BOM 2026.05.00、navigation-compose 2.9.8、lifecycle 2.10.0、core-ktx 1.18.0、activity-compose 1.12.4。
- T-1：OpenCV 4.14.0、LiteRT 2.4.2 的 .so 通過 `zipalign -c -P 16`，不需換版本。
- T-1：另新增 `res/values/colors.xml`（圖示背景色）。
- T-2：`detectionRunning` 旗標改存 DataStore（與設定同一個檔），不用 SharedPreferences。ISO 範圍暫定 50–25600（`AppSettings.MIN_ISO`／`MAX_ISO`），介面再以裝置能力縮小。`analysisWidth` 等距時取較小值。
- T-3：`flush()` 沒有影格間隔參數，沿用最近一次 `process` 的間隔。TOO_LONG 以「最後偵測 − 起始」判斷。擬合直線用全部端點的 TLS（PCA）。
- T-4：30 秒上限切點取「不超過上限的最後一個關鍵幀」；後半段保留未決事件與後緩衝仍涵蓋到的已決事件，所以一次可能輸出多段。座標、亮度用 Float，`ml_score` 為 `Float?`。`formatIsoTime` 固定 `yyyy-MM-dd'T'HH:mm:ss.SSSXXX`。
- 模擬器測試修正（2026-12-15）：全域變化原本用自適應門檻後的二值圖判斷，大面積變亮會把 mean + sigmaK × std 一起拉高，導致判斷不出全域變化（`FrameDetectorTest` 在模擬器失敗）。改為先用固定門檻 `minThreshold` 二值化並開運算後計算比例；自適應門檻只用於線段偵測。
- T-5：暖機判斷為「歷史張數 < K」；`analysisWidth` 改變時 `updateConfig` 自動 `reset()`；參考影格環固定預配 8 張。全域變化時 `FrameResult.diff` 仍是該次差分，T-10 不可把它疊進事件累積圖。
- T-6：使用 LiteRT 2.4.2 內的經典 `org.tensorflow.lite.Interpreter`（CPU、2 執行緒）；`build.gradle.kts` 加 `androidResources.noCompress += "tflite"`。
- T-7：`closestSizeIndex` 先偏好 16:9 再比面積；`droppedFrames` 以「onImageAvailable 次數 − 取得影格數」估算；工作階段設定在降級後仍失敗直接進 Error，不重連；`AnalysisFrame` 只在回呼期間有效，所以偵測在相機執行緒上同步執行（規格原寫獨立偵測執行緒）。
- T-8：`VideoEncoder.stop()` 排空最多等 500 ms；`list()` 查詢失敗回傳空清單；刪除一律先直接刪，刪不掉的才請使用者同意（API 30+ `createDeleteRequest`）。`ClipMetadata` 解析為頂層函式 `parseClipMetadata`。
- T-9：影像用 OpenCV `Imgcodecs.imencode`（PNG 單通道灰階）；`export` 在 `object TrainingExporter` 內；寫入先進 `.tmp_<id>` 再改名，所有寫入以 `Mutex` 保護。
- T-10：偵測在相機執行緒同步執行（`ReentrantLock` 保護管線）；片段協程讀無上限 `Channel<ClipCommand>`，編碼執行緒只 `trySend`；start／stop 在單一平行度調度器上以 `Mutex` 依序執行，`startDetection` 先同步把狀態設為 DETECTING 擋重複呼叫。編碼器建立失敗時先試 1080p 再試 720p；編碼器錯誤自動停止並進入 ERROR。暖機影格也傳全 0 差分給 `EventAccumulator`。事件偏移為負時夾到 0。
- T-12 拆成兩部分：離線分析與合成影片（與 T-11 平行），離線測試畫面在 T-11 完成後再做。
- T-11：導覽列只有文字（未引入 material-icons-extended）；暗螢幕時隱藏導覽列；曝光滑桿範圍只用 `AppSettings` 常數，未與裝置能力取交集（CameraController 套用時仍會夾到裝置範圍）；ISO 與曝光滑桿皆為對數刻度；手動曝光關閉時兩個滑桿停用。`MeteorEngine` 新增唯讀 `capabilities`；通知小圖示改用向量 `ic_stat_meteor`。
- T-12：`OfflineEvent.accepted` 對追蹤器否決的事件為 null；P95 用最近排名法。
- T-12：離線測試畫面的分析狀態用 `remember` 保存；離開頁面或旋轉螢幕會取消分析並清除結果。
- F-1：預覽旋轉縮放抽成 `fitScale`（internal）；`PreviewPane` 簽章改為 `(frame, rotationDegrees, modifier)`。`sensorOrientation` 取不到時預設 90。
- F-3：範圍交集抽成 `intersectSliderRange`（交集為空或只剩一點時用設定範圍）；`SwitchRow` 新增 `enabled` 參數。重用既有字串 `manual_unsupported`。
- F-4：`ClipItem` 新增 `dateModifiedSeconds`（預設 0）與 `thumbnailKey`（uri、修改時間、大小）當快取鍵；`loadThumbnail` 簽章改為 `(ClipItem, Size)`，取時間點抽成 `thumbnailTimeUs`。
- D-2：`EventTracker` 的 `TrackerConfig.minFrames` 預設同步改為 3；`MeteorEngine` 兩處建立 tracker 皆已使用設定值，不需修改。
- D-1：`accumulateMs` 以 `DetectorConfig` 欄位（預設 120）實作；全域變化判斷通過後才把單張差分放入差分環，暖機與全域變化期間不放入。
