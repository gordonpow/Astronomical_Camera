# 規格：AI 辨識（MetDetPy MobileNetV3 分類器）

需求：[1-requirements.md](1-requirements.md)

## 資料流

```
每個影格：FrameDetector.process → FrameResult(diff, gray, raw)
   raw = 縮到分析寬度、未模糊的灰階影格（= 現有的 cur：寬度 ≤ 分析寬度時是 src，否則是 small）
EventAccumulator.onFrame(diff, raw, outputs)
   - 平常：raw 複製進「最近 8 張」環形緩衝（前段緩衝，約 0.27 秒 @30fps）
   - Started：新事件的 rawStack = 環形緩衝逐像素最大值
   - 每張：所有進行中事件 rawStack = max(rawStack, raw)
   - 全域變化／暖機影格：diff 傳全 0（現狀），raw 傳 null（不疊、不進緩衝）
   - Candidate：RoiCropper 依事件 bbox 裁出正方形 ROI → 縮到 224×224 → EventImages.roiGray
MeteorClassifier.classify(roiGray) → 流星分數（softmax 後第 0 類 METEOR 的機率）
MeteorEngine／OfflineAnalyzer：
   aiAccepted = score == null || score >= mlThreshold
   save       = aiAccepted || keepRejectedClips
```

## 模型格式

- 檔案：`app/src/main/assets/meteor_classifier.tflite`（onnx2tf 由 `mobilenet_v3_large_v2_alpha_fp16.onnx` 轉出的 float32 版，約 16 MB）。
- 輸入 `[1,224,224,3]` float32，NHWC，RGB；前處理：灰階值複製成 3 通道，`x/255`，再減 ImageNet 平均 `(0.485,0.456,0.406)`、除以標準差 `(0.229,0.224,0.225)`。
- 輸出 `[1,9]` float32 logits，類別順序：`METEOR, PLANE_SATELLITE, RED_SPRITE, LIGHTNING, JET, RARE_SPRITE, SPACECRAFT, BUGS, BACKGROUND`。APP 做 softmax，分數取第 0 類。
- 載入驗證：輸入必須是 `[1,224,224,3]` float32；輸出必須是 `[1,N]` float32 且 N ≥ 2。不符時 `loadError` 說明預期格式。

## ROI 裁切（移植自 MetDetPy `plan_roi_size`／`crop_roi`，參數用 MetDetPy 預設的 gate 設定）

- 參數：canvas 224、min_side 224、scale 1.2、target_long_side 64、side_floor 32。
- `boxLong = max(w, h, 1)`；`desired = ceil(224 × boxLong / 64)`；`side = min(max(desired, 32), 224)`；`side = max(side, ceil(1.2 × boxLong), ceil(1.2 × min(w, h)))`；`side = max(1, side)`。
- 以 bbox 中心為中心：`left = floor(cx − side/2)`、`top = floor(cy − side/2)`；超出影像的部分補 0（黑）。
- 縮放到 224×224：`side < 224` 用 `INTER_LINEAR`，否則 `INTER_AREA`。
- 取整（與 MetDetPy 一致）：bbox 四角先截斷成整數 `x1 = left.toInt()` 等，`w = x2 − x1`、`h = y2 − y1`、`cx = (x1 + x2) / 2.0`。
- 測試向量（整數 w, h → side）：(0,0→32)、(5,3→32)、(9,2→34)、(20,10→70)、(66,22→224)、(167,54→224)、(201,33→242)、(400,300→480)、(558,67→670)。
- 與 MetDetPy 的刻意差異：MetDetPy 用 `p_background ≥ 0.47` 拒絕，並在 960 寬執行；本 APP 用 `p_meteor ≥ 門檻`，在分析寬度（640）執行（依需求文件的評估結果）。

## 檔案與改動

| 檔案 | 改動 |
|---|---|
| `detect/FrameDetector.kt` | `FrameResult` 新增 `raw: Mat`（現有 `small`，縮小後未模糊）。確認 `small` 之後沒有被原地修改；KDoc 說明生命週期與 `gray` 相同 |
| `detect/RoiCropper.kt`（新） | 純 Kotlin `planRoiSide(w,h)` 與 `roiRect(bbox, side)`（可 JVM 測試）；OpenCV 的 `cropAndResize(stack, bbox): ByteArray(224*224)`。檔頭加 MPL-2.0 授權聲明與來源（MetDetPy `MetLib/imgproc.py`） |
| `detect/EventAccumulator.kt` | 新增前段環形緩衝（8 張）與每事件 `rawStack`；`onFrame(diff, raw: Mat?, outputs)`；`EventImages` 新增 `roiGray: ByteArray`（224×224）。`mlInput`／`mlInputGray`（64×64 差分圖）保留給訓練資料 |
| `detect/MeteorClassifier.kt` | 改成上面的模型格式；`classify(roiGray: ByteArray): Float?`（長度須為 224×224）。前處理與 softmax 抽成可 JVM 測試的純函式。`INPUT_SIZE = 224` |
| `engine/MeteorEngine.kt` | 傳 `r.raw`（全域變化或暖機時傳 null）；`onCandidate` 用 `roiGray`；儲存決定 `save = aiAccepted \|\| settings.keepRejectedClips`；`EventInfo.accepted` 存 AI 判斷，送給 `ClipCommand.Decision` 的是 `save` |
| `offline/OfflineAnalyzer.kt` | 同上（傳 raw、用 roiGray）。`OfflineEvent.accepted` 為 AI 判斷 |
| `settings/AppSettings.kt`、`SettingsRepository.kt` | 新增 `keepRejectedClips: Boolean = true`；`mlThreshold` 預設改 0.4 |
| `ui/screens/SettingsScreen.kt` | ML 區段：新增「AI 否決的片段仍保存」開關；顯示模型來源（內建：MetDetPy MobileNetV3，MPL-2.0；或已匯入）；「授權」文字或按鈕顯示 `assets/licenses/MetDetPy-LICENSE.txt` |
| `clips/ClipRepository.kt`、`ui/screens/ClipsScreen.kt` | 由中繼資料算出片段的 AI 結果：任一事件 `accepted && !ml_skipped` → 流星；全部 `ml_skipped` 或沒有中繼資料 → 未判斷；其他 → 否決。顯示標籤與最高分；頁首加「只看 AI 判為流星」篩選（畫面狀態，不存設定） |
| `ui/screens/OfflineScreen.kt` | 結果列顯示 AI 判斷（流星／否決／未判斷） |
| `training/TrainingSampleStore.kt`、`TrainingExporter.kt` | 每個樣本多存 `roi.png`（224×224 灰階）；匯出 zip 包含它 |
| `res/values/strings.xml` | 新文字（繁中） |
| `assets/meteor_classifier.tflite`、`assets/licenses/MetDetPy-LICENSE.txt` | 模型與 MPL-2.0 全文 |
| `androidTest/.../RealVideoProbeTest.kt` | 報告每個候選的分數與 AI 判斷 |
| `tools/ml/` | `convert_metdetpy.py`、`eval_videos.py`、`requirements.txt`、`README.md`（繁中）。`eval_videos.py` 含移植的裁切邏輯，檔頭標 MPL-2.0 |
| `README.md` | 新增「第三方模型與授權」段落：MetDetPy、MPL-2.0、來源 commit `a757ee45882b11a148a56f990e289fcaee2603e2`、轉換方式 |

## 審查紀錄（2026-12-16，全新 Sonnet 審查者）

全部採用：
1. raw 來源改為 `cur`（原規格寫 small；寬度 ≤ 640 時 small 是空的）。
2. 前段緩衝：每張有效影格都推入（不論有無進行中事件）；張數 `clamp(ceil(250 / 間隔ms), 1, 8)`，`onFrame` 增加 `frameIntervalMs` 參數；raw 為 null（全域變化、暖機）、影像尺寸改變、reset 時清空；`releaseAll` 釋放緩衝。
3. `ClipCommand.Decision.accepted` 改名 `save`；`mlSkipped = (mlScore == null)`（推論失敗也算未判斷）；判斷抽成 `EngineHelpers` 純函式 `decideCandidate(score, threshold, keepRejected): CandidateDecision(aiAccepted, save, mlSkipped)`，Engine 與 Offline 共用並有 JVM 測試；混合片段（同片段內有流星與否決事件）的 JSON 照實寫出每個事件的 `accepted`。
4. bbox 取整規則改與 MetDetPy 一致；`tools/ml/eval_videos.py` 同步修改。
5. 門檻改用新的設定鍵 `aiThreshold`（預設 0.4），舊 `mlThreshold` 的值不沿用（舊值是給另一種模型的）。匯入的模型驗證失敗時退回內建模型，`loadError` 保留說明。輸出驗證改為 `[1,9]`。
6. 訓練樣本的 `roi.png` 對舊樣本為選用；`listLocked` 與匯出不得因缺 `roi.png` 而略過樣本或失敗。
7. 推論在 `pipelineLock` 內同步執行，可能讓該影格延遲數十毫秒；可接受，列為風險。
8. 邊界：bbox 寬或高為 0 由 `planRoiSide` 的下限處理；ROI 超出影像時補黑；停止偵測或離線結尾時，以 raw=null 結束的事件照常輸出。

風險補充：「AI 否決仍保存」預設開啟時，誤判多的場景（例如地面場景 348 個候選）仍會全部存檔；這是使用者選擇的取捨。

## 任務

| 任務 | 內容 | 相依 |
|---|---|---|
| T-1 | 模型與授權檔放進 assets；`tools/ml/` 腳本與說明；README 授權段落 | — |
| T-2 | `FrameDetector.raw`、`RoiCropper`、`EventAccumulator` 疊加與裁切；JVM 測試 `RoiCropperTest`（測試向量） | — |
| T-3 | `MeteorClassifier` 新格式；JVM 測試前處理與 softmax | — |
| T-4 | Engine／Offline 接線、設定 `keepRejectedClips`、門檻預設 0.4；更新 `AppSettingsTest` | T-2、T-3 |
| T-5 | 片段頁 AI 標籤與篩選、離線結果顯示、設定頁開關與授權、訓練樣本 `roi.png` | T-4 |
| T-6 | androidTest：分類器載入內建模型；合成亮線 ROI 分數高於全黑 ROI；`RealVideoProbeTest` 輸出分數 | T-4 |

## 驗證方式

| AC | 方式 |
|---|---|
| AC-1、AC-2 | JVM 測試（裁切、前處理、softmax）；androidTest 分類器測試 |
| AC-3、AC-4 | JVM 測試儲存決定；檢查 JSON 欄位 |
| AC-5、AC-6、AC-9 | 建置與 lint；畫面待使用者測試 |
| AC-7 | 程式檢查 |
| AC-8 | 模擬器 `RealVideoProbeTest`，與 Python 結果對照 |
| AC-10 | 在 scratchpad 的環境實際執行轉換腳本，產生的檔案與 assets 中的模型雜湊值相同或一致性檢查通過 |

## 風險

- 測試資料只有 4 顆真流星，門檻可能需要調整。AI 否決的片段預設仍保存，不會遺失。
- 每個進行中事件多一張分析大小的 Mat（640×360 約 230 KB），加上 8 張前段緩衝（約 1.8 MB）。
- 推論在偵測執行緒同步執行；MobileNetV3-Large 224 在手機 CPU 約數十毫秒，只在候選事件結束時執行一次。

## 回退

- 刪除 `assets/meteor_classifier.tflite`：分類器不可用，所有候選照舊保存並標記 `ml_skipped`。

## 實作偏差

T-2～T-6 實作時與規格不同或規格未涵蓋之處：

1. `EventAccumulator.onFrame` 簽名為 `onFrame(diff, raw, outputs, frameIntervalMs = 33.33)`（間隔放最後並有預設值，避免尾隨 lambda 綁定問題）。
2. `RoiCropper` 另提供 `truncatedBox(bbox)` 與 `planRoiSide(bbox)`（外框版本）；`roiRect` 只算位置，越界補黑在 `cropAndResize` 處理。新增資料類別 `RoiRect(left, top, side)`。
3. `ClassifierMath`（前處理、softmax、`meteorScore`）放在 `MeteorClassifier.kt` 內的獨立 object，不依賴 Android，供 JVM 測試。輸出驗證採 `[1,9]`（審查紀錄第 5 點）。匯入的模型失敗時 `loadError` 寫「…；已改用內建模型」。
4. `EngineStatus` 新增 `modelSource`、`modelError`，供設定頁顯示模型來源與載入問題。
5. 片段的 AI 結果判斷抽成純函式 `clips/AiResult.kt`（`aiResultOf`）並有 JVM 測試。
6. 設定頁「檢視授權」以對話框顯示 `assets/licenses/MetDetPy-LICENSE.txt` 全文。
7. `OfflineEvent` 沒有 `mlSkipped` 欄位；離線結果列以「accepted 為 true 且分數為 null」表示未判斷。
8. `TrainingSample` 新增選用欄位 `roiFile`（舊樣本為 null）；匯出 zip 只在檔案存在時加入 `roi.png`。
9. 新增 androidTest `MeteorClassifierTest`（載入內建模型、亮線高於全黑、匯入模型格式錯誤時退回內建）。該測試會刪除 `filesDir/models/` 下已匯入的模型。
10. `FrameDetectorTest.accumulator_builds_ml_input` 配合新簽名更新，並加上 `roiGray` 檢查。
11. 規格測試向量 (9,2→34) 與公式不符：`ceil(224×9/64)=32`，`ceil(1.2×9)=11`，結果為 32（`eval_videos.py` 的 `plan_roi_size(9,2)` 也是 32，其餘 8 組向量全部吻合）。`RoiCropperTest` 改用 32；公式與移植邏輯不變，不影響 AC。
