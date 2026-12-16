# 規格：YOLO 複查

需求：[1-requirements.md](1-requirements.md)。路徑相對 `app/src/main/java/com/gordonpow/meteorcam/`。
參考實作：`C:/Users/lab/AppData/Local/Temp/claude/s/413075376559/scratchpad/scripts/recheck_port.py`（Python，已與真 MetDetPy 對照），MetDetPy 原始碼 `C:/private_project/Meteor Shower Video Detection/third_party/MetDetPy/MetLib/model.py:515-648`、`collector.py:1074-1168`、`utils.py:967`。

## 1. 模型與資產

- `app/src/main/assets/yolo_meteor.tflite`：複製 `scratchpad/models/yolo_tfc/yolov5s_v2_float16.tflite`（14.4 MB）。輸入 NHWC float32 `[1,544,960,3]`（實作時以 `getInputTensor(0).shape()` 為準），輸出 `[1,32130,14]`。
- `app/src/main/assets/licenses/`：加 `AGPL-3.0.txt`；`MetDetPy-LICENSE.txt` 已存在。
- repo 根目錄 `LICENSE`：AGPL-3.0 全文（從 https://www.gnu.org/licenses/agpl-3.0.txt 取得）。
- `tools/ml/convert_metdetpy.py` 增加 YOLO 轉換子流程（onnx2tf `-tb tf_converter`，需要 `tf_keras`，寫入 `tools/ml/requirements.txt`），README 說明。

## 2. 960 寬疊加圖（`detect/FrameDetector.kt`、`detect/EventAccumulator.kt`）

- `FrameDetector.process` 另外產生 `FrameResult.recheckGray: Mat?`：來源 Y 平面以 `INTER_AREA` 縮放到寬 `min(960, 來源寬)`（高等比例），**不模糊**；`globalChange` 或暖機時仍產生（是否使用由累積器決定）。
- `EventAccumulator` 新增與既有 raw 疊加相同機制的 `recheck` 疊加：
  - 前段緩衝：最近 `clamp(ceil(250/間隔ms), 1, 8)` 張 recheck 影格（預先配置、重複使用；尺寸改變或 reset 時清空）。
  - 事件開啟時，以前段緩衝的最大值初始化；之後每張影格都做 max 疊加，直到事件結束輸出為止。追蹤器在最後活動後約 400 ms 才關閉事件，所以已涵蓋 MetDetPy 的 0.25 秒後段。
  - `EventImages` 新增 `recheckGray: ByteArray`、`recheckWidth`、`recheckHeight`，以及 `analysisToRecheckScale = recheckWidth / analysisWidth`。
- 記憶體：每個開啟中的事件約 0.5 MB；前段緩衝約 4 MB。

## 3. YOLO（新檔 `detect/YoloRecheck.kt`）

純函式（`internal`，JVM 可測）：

```kotlin
data class YoloBox(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val cls: Int, val score: Float)
val YOLO_CLASSES = listOf("METEOR","PLANE_SATELLITE","RED_SPRITE","LIGHTNING","JET","RARE_SPRITE","SPACECRAFT","BUGS","OTHERS")
/** 輸出 [N,14]（cx,cy,w,h,obj,9 類）→ 框（模型輸入座標）：obj>0.25，cls=argmax，joint=cls*obj，joint≥0.0625，class-aware NMS IoU 0.45，score=sqrt(joint)；依 score 由高到低。 */
fun decodeYolo(out: FloatArray, rows: Int, objThre: Float = 0.25f, posThre: Float = 0.25f, iouThre: Float = 0.45f): List<YoloBox>
fun nms(boxes: List<YoloBox>, iouThre: Float): List<YoloBox>   // 同類別才互相抑制
/** 取第一個（最高分）與候選框交集面積 > 0 的框；沒有回傳 null（utils.py:967 行為）。 */
fun matchCandidate(boxes: List<YoloBox>, cand: RectF-like 四個 Float): YoloBox?
```
- 前處理：960 寬灰階疊加圖 → 3 通道相同值（灰階等同 RGB 相同值）→ `/255f` → 以 OpenCV `INTER_CUBIC` 直接縮放到模型輸入寬高（不 letterbox，`model.py:515`）。框座標由模型輸入尺度換回疊加圖尺度：`x * recheckW / inputW`、`y * recheckH / inputH`。
- 候選框換到疊加圖尺度：bbox × `analysisToRecheckScale`。
- 類別 `YoloRecheck(context)`：LiteRT `Interpreter`（4 執行緒，預設 XNNPACK），只用 `assets/yolo_meteor.tflite`；載入失敗 `isAvailable=false`、`loadError`。`fun run(gray: ByteArray, w: Int, h: Int): List<YoloBox>`，記錄 `lastInferenceMs`。非執行緒安全，只在 recheck 工作執行緒使用。

## 4. MobileNet gate（`detect/MeteorClassifier.kt`）

- 新增 `fun probabilities(roiGray: ByteArray): FloatArray?`（9 類 softmax）；`classify()` 保留（回傳 index 0）。
- gate 輸入：用**960 疊加圖**依 `RoiCropper` 規則（目標長邊 64、下限 32、上限 224）以換算後的候選框裁出 ROI（`collector.py:1113-1168` 用 recheck 疊加圖）。`p_background = probs[8]`。

## 5. 決策（`engine/EngineHelpers.kt`）

```kotlin
enum class RejectReason { BACKGROUND, YOLO_NO_BOX, YOLO_OTHER_CLASS, LOW_SCORE, FLOOD, QUEUE_FULL, MODEL_MISSING }
data class RecheckResult(val accepted: Boolean?, val score: Float?, val cls: String?, val pBackground: Float?, val reason: RejectReason?)
fun decideRecheck(pBackground: Float?, match: YoloBox?, yoloAvailable: Boolean, threshold: Float, gateThre: Float = 0.47f): RecheckResult
```
- `pBackground != null && ≥ gateThre` → 否決 BACKGROUND。
- YOLO 不可用 → 回傳 `accepted = null`（由呼叫端退回舊規則：`classify() ≥ threshold`，`reason = MODEL_MISSING` 只在兩模型都不可用時）。
- `match == null` → YOLO_NO_BOX；`cls != METEOR` → YOLO_OTHER_CLASS；`score < threshold` → LOW_SCORE；否則接受。
- 接受與否再經 `decideCandidate` 既有的「仍保存否決片段」規則決定是否存檔（`save = accepted || keepRejected`）；`mlSkipped = (score == null)`。

## 6. 洪水防護（純函式，`engine/EngineHelpers.kt`）

```kotlin
class FloodGuard(windowMs: Long = 10_000, maxCandidates: Int = 6) { fun onCandidate(tsMs: Long): Boolean /* true = 洪水 */ }
fun boxTooLarge(boxW: Float, boxH: Float, frameW: Int): Boolean = max(boxW, boxH) > 0.6f * frameW
```

## 7. 非同步複查（`engine/MeteorEngine.kt`、`offline/OfflineAnalyzer.kt`）

- **即時**：
  - `onCandidate` 在相機執行緒只做輕量工作：洪水與大框判斷、複製 `EventImages`，然後送進 `RecheckWorker`。
  - `RecheckWorker` 是單一執行緒的 `Dispatchers.Default.limitedParallelism(1)` 協程，佇列為 `Channel(capacity = 16)`，用 `trySend`。
  - `trySend` 失敗時，結果為 `QUEUE_FULL` 且 `accepted = null`，也就是「未判斷」，依「仍保存」設定處理。
  - 工作完成後，送出既有的 `ClipCommand.Decision`（含 `EventInfo`），`ClipPlanner` 本來就支援延後決策。
  - 訓練樣本照舊在決策後儲存。
  - 停止偵測時，先等 worker 處理完佇列，最多 10 秒，再送 Flush。
- **影片匯入**：`OfflineAnalyzer` 在同一個 `Default` 協程內同步呼叫，因為離線分析不受即時性限制。`OfflineEvent` 新增 `recheckClass`、`pBackground`、`rejectReason`；畫面上的 AI 判斷文字照舊。
- `MeteorClassifier`（gate）與 `YoloRecheck` 只能在 worker 上使用。目前 `classify` 在相機執行緒呼叫，整個改到 worker。

## 8. 設定與介面

- `AppSettings.aiThreshold` 預設 0.25。`SettingsRepository` 讀到 0.4（舊預設）時，改用新預設，做法與 `OLD_DEFAULT_MIN_LINE_FRACTION` 相同。
- 設定頁：
  - AI 門檻說明改為「YOLO 判為流星的最低分數」。
  - 模型狀態加一行「YOLO：已載入／未載入（原因）」。
  - 授權對話框加入 AGPL 說明。
- 狀態列：洪水時顯示提示；開發者模式下顯示「YOLO 推論 N ms」。
- `EngineStatus` 新增 `yoloAvailable`、`lastYoloMs`、`floodActive`。

## 9. JSON（`encode/ClipMetadata.kt`）

`EventMeta` 新增三個欄位，型別都可為 null，預設 null：`recheck_class: String?`、`p_background: Float?`、`reject_reason: String?`（RejectReason 的小寫名稱）。

## 10. 任務

| ID | 內容 | 相依 |
|---|---|---|
| T-1 | §1 資產與授權、§3 純函式＋類別、§4、§5、§6 與 JVM 測試 | — |
| T-2 | §2 960 疊加 | — |
| T-3 | §7、§8、§9 | T-1、T-2 |
| T-4 | 儀器測試：從 `recheck_port.py` 匯出 `1000027876` 候選的 960 疊加圖 PNG 與候選框，放進 `app/src/androidTest/assets/`；檔案要小（PNG 灰階） | T-1 |
| T-5 | 完整建置 | 全部 |

## 11. 風險

- 手機上 YOLO 推論時間不明（桌面 TFLite 約 0.5 秒）。佇列上限加上洪水防護，可以避免累積過多工作。實機量測後，再決定要不要加 GPU delegate。
- `recheckGray` 每張影格多一次縮放（1280→960），約 1 ms。
- AGPL：repo 已公開，符合「提供原始碼」的要求。

## 審查紀錄

2026-12-16，全新 Sonnet 子代理審查。以下修正優先於正文。

1. **採用：存檔規則**。不沿用 `decideCandidate` 對 null 的處理，另外新增 `saveDecision(result, keepRejected)`。
   - 否決（BACKGROUND、YOLO_NO_BOX、YOLO_OTHER_CLASS、LOW_SCORE、FLOOD）：`accepted = false`，`save = keepRejected`。
   - 未判斷（QUEUE_FULL、TIMEOUT、MODEL_MISSING、NO_STACK）：一律存檔（`save = true`），寫入 `accepted = true`、`mlSkipped = true`。這樣 `aiResultOf` 會顯示「未判斷」，不會遺失可能的流星。
   - YOLO 跑過但沒有框：`score = 0f`，不寫 null。
   - `RejectReason` 增加 `TIMEOUT`、`NO_STACK`。
2. **採用：`ClipPlanner` 延後決策**。
   - `ClipPlanner` 記錄每個未決事件的起點。所有事件都未決時，`applyCap` 不可越過最早未決事件的 `start − preUs`；`openRangeStartUs()` 同樣以此為準。
   - 未決等待上限 60 秒：引擎記錄送出時間，超過的事件由 worker 端或片段執行緒送出 TIMEOUT（未判斷）決策。
3. **採用：停止流程與生命週期**。
   - 停止時，最多等 10 秒讓 worker 清空佇列。逾時就取消 worker，對仍未決的事件逐一送出 TIMEOUT 決策，再送 Flush。
   - worker 先取消並 `join`，之後才可以 close 模型。
   - 送入佇列時，`isClosedForSend` 回傳 true 代表已停止（直接丟棄）；`trySend` 失敗才是 QUEUE_FULL。
   - `MeteorClassifier` 與 `YoloRecheck` 的推論、reload、close 共用一把鎖（`modelLock`）。
   - 每個工作都帶 `sessionId`。worker 送出決策時，若 session 已不是目前的 session，就丟棄該決策。
4. **採用：前處理**。
   - 灰階 ByteArray 先轉成 `CV_32F`，乘以 1/255，再以 `INTER_CUBIC` 縮放成單通道，最後複製成 3 通道寫入 NHWC 緩衝。所有 Mat 都要釋放。
   - 非 16:9 的疊加圖（直式或其他比例）：先照 MetDetPy 的做法，`h > w` 時轉置成橫式；轉置後長寬比與 `960/544` 差距超過 0.2 時，以 0 補邊到 960:544 的比例，再縮放。框座標要依轉置與補邊換算回原圖。
   - 用 JVM 測試涵蓋座標換算。
5. **採用：疊加範圍**。
   - recheck 疊加只累積到事件最後活動時間 + 250 ms，之後的影格不再疊加。
   - 全域變化或暖機時，recheck 輸入傳 null，並清空前段緩衝（與 raw 相同）。
   - 事件沒有任何有效的 recheck 影格時，記為 NO_STACK（未判斷）。
   - 換算倍率（`analysisToRecheckScale`、`analysisToVideoScale`、`encoderWidth`）在送入佇列時就擷取，存進工作物件中。
6. **採用：執行緒**。
   - worker 改為專屬的單一執行緒：`Executors.newSingleThreadExecutor` 搭配 `THREAD_PRIORITY_BACKGROUND`，轉成 dispatcher 使用。
   - YOLO 與 MobileNet 的 `Interpreter` 執行緒數各設為 2。
   - 離線分析在每次推論之間呼叫 `ensureActive()`。
7. **採用：洪水防護的時間基準**。`FloodGuard` 用事件的 `startNs`（即時為相機時間軸，離線為影片 pts）。`boxTooLarge` 的 `frameW` 用分析影像寬度，與外框在同一個尺度。
8. **採用：離線的 Y 值範圍**。解碼輸出格式的 `KEY_COLOR_RANGE` 不是 `COLOR_RANGE_FULL`（包含沒有提供的情況）時，只對 recheck 疊加用的灰階做 `(y − 16) × 255 / 219` 拉伸並夾值；偵測流程不變。
9. **採用：設定遷移與 AC 細節**。
   - `aiThreshold` 與 `minLineFraction` 的遷移都改用一次性旗標：`settingsMigratedV2`（boolean）不存在時，把舊預設值換成新預設值，然後寫入旗標。旗標寫入後，使用者可以再自行設回 0.4 或 0.05。
   - YOLO 不可用時，退回 MobileNet，使用獨立常數 `FALLBACK_METEOR_THRESHOLD = 0.4f`，不使用 `aiThreshold`。
   - AC-4 的原因只在片段有存檔時才會寫入 JSON，這點記在文件中。
   - AC-3 的「16 個」是指佇列中的 16 個，不含正在處理的 1 個。

## 實作偏差

2026-12-16，實作者（Sonnet 子代理）。以下為規格沒涵蓋或與規格不同之處，皆不改變 AC。

1. **`RejectReason` 改名 `RecheckReason`**：`detect/EventTracker.kt` 已有同名的追蹤器否決原因列舉（`TOO_LONG` 等）。JSON 的 `reject_reason` 仍是小寫名稱（`RecheckReason.jsonName`）。
2. **`OfflineEvent` 新欄位名稱**：`recheckClass`、`pBackground` 照規格；否決原因命名為 `aiRejectReason`，因為既有的 `rejectReason` 是追蹤器否決的繁體中文說明。`VideoClipExporter` 匯出的 JSON 已寫入三個新欄位。
3. **否決時的分數**：BACKGROUND、YOLO_NO_BOX、FLOOD 的 `score = 0f`（不寫 null），否則 `OfflineEvent.mlScore == null` 會讓畫面顯示「未判斷」。未判斷（QUEUE_FULL、TIMEOUT、MODEL_MISSING、NO_STACK）仍為 null。
4. **新增 `decideFallback`、`unjudged`、`floodRejected`、`RecheckRunner`**：`decideRecheck` 只負責「有 YOLO」的規則；YOLO 不可用時由 `RecheckRunner` 退回舊行為（以 640 疊加圖的 `roiGray` 呼叫 `classify()`，門檻 `FALLBACK_METEOR_THRESHOLD = 0.4f`，不做背景過濾）。即時與離線共用 `RecheckRunner`。`YoloRecheck.run` 推論失敗時回傳 null（不是空清單），由 runner 退回 MobileNet。
5. **`ModelLock`**：`MeteorClassifier` 與 `YoloRecheck` 共用全域單一鎖物件，推論、`reload`、`close` 都在鎖內。`MeteorEngine.reloadModel()` 因此改在 `Dispatchers.IO` 執行，避免設定頁在 YOLO 推論中被卡住。
6. **補邊方式**：非 16:9 疊加圖補邊補在右側或下側（與規格「以 0 補邊」一致，沒有置中），所以框座標換算不需位移；規劃與換算在 `planYoloInput`、`mapYoloBoxToStack`，有 JVM 測試。
7. **`ClipPlanner` 既有測試改寫**：`capWithAcceptedSplitsAtKeyframe`、`capWithoutAcceptedStaysBounded` 原本假設「事件一直未決、範圍照樣被切」，與審查紀錄第 2 項（不可越過最早未決事件的 `start − preUs`）衝突，改成未決事件在較晚才開始；另外新增 2 個測試。
8. **`EventAccumulator.onFrame` 簽章**：尾端新增 `recheck: Mat? = null`、`timestampNs: Long = 0L`（有預設值，舊呼叫端不用改）。複查疊加範圍用 `TrackerOutput.Started/Updated` 的時間戳記錄「最後活動時間」，並累積到其後 250 ms。`FrameResult.recheckGray` 在寬度已等於分析寬度或來源寬度不超過 960 時直接指向 `raw` 或來源 Mat，不另外縮放。
9. **設定遷移**：`SETTINGS_MIGRATED_V2` 旗標在每次儲存設定時寫入；舊預設常數移到 `AppSettings.OLD_DEFAULT_AI_THRESHOLD`、`OLD_DEFAULT_MIN_LINE_FRACTION`。單元測試因 Windows 上 DataStore 第二次寫入檔案改名會失敗，「使用者設回舊預設」只用單次 `update` 驗證。
10. **未決逾時**：60 秒逾時只在 worker 取出工作時檢查，加上停止時補送；沒有獨立計時器。若 worker 卡在單次推論，事件會等到停止或推論結束才有決策。
11. **`EngineStatus` 新增 `yoloError`**（規格只列三個欄位），供設定頁顯示「YOLO：未載入（原因）」。洪水提示在最近一次洪水後 10 秒內顯示。
12. **授權對話框**：標題改為「開放原始碼授權」，先顯示 AGPL 與 YOLO 說明文字，再依序顯示 AGPL-3.0 與 MPL-2.0 全文。
13. **YOLO 轉換子流程未實跑**：`convert_metdetpy.py --yolo` 與 `tf_keras==2.22.0` 的版本號依 scratchpad 環境撰寫，這次沒有重新執行 onnx2tf。
14. **測試資源匯出腳本不在 repo**：`recheck_port.py` 在 scratchpad，匯出用的暫時腳本也放在 scratchpad（`scripts/export_recheck_asset.py`）。`1000027876` 只有 1 個候選（Python 版：METEOR 0.932）；資源為 `app/src/androidTest/assets/recheck_1000027876_stack.png`（960×540 灰階，135 KB）與 `recheck_1000027876_box.json`。
15. **儀器測試未執行**：`YoloRecheckTest`（androidTest）只確認可編譯，模擬器上的結果待主導者執行。

驗證結果：單元測試 226 個 0 失敗；lint 0 Error（29 Warning）；`assembleDebug`、`assembleDebugAndroidTest` 成功；debug APK 174,348,094 位元組（約 166 MB，上一版約 158 MB）。
