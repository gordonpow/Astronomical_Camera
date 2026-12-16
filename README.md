# MeteorCam

Android 流星即時偵測相機。手機架在腳架上整晚對著夜空，APP 即時分析畫面：偵測到流星時保存含前後緩衝的 MP4 片段，沒有流星的畫面只留在記憶體、隨即覆蓋，不佔儲存空間。

## 功能

- **手動曝光**：曝光時間、ISO、對焦固定無限遠；關閉防手震、降噪調到最低。不支援手動感光的裝置自動改用自動模式。
- **兩段式偵測**：
  1. OpenCV 影格差分（參考影像取前幾張的最大值，抑制星點閃爍）＋ HoughLinesP 找短暫亮線；跨影格串成事件，持續超過 3 秒（飛機、衛星）不算。
  2. 候選事件交給 TFLite 分類器確認；沒有模型時候選事件全部保存。
- **片段**：記憶體環形緩衝保留最近數秒已編碼影格；保存「事件前 2 秒到事件後 2 秒」的 MP4 到 `Movies/MeteorCam/`，同名 JSON 中繼資料到 `Documents/MeteorCam/`。
- **整晚運作**：前景服務 + 喚醒鎖、暗螢幕模式；電量低（未充電時）、過熱、空間不足自動停止並通知。
- **訓練資料**：開啟後每個候選事件都存下疊加圖與模型輸入圖，可在 APP 內標記並匯出 zip。模型格式見 [docs/ml-model-contract.md](docs/ml-model-contract.md)。
- **離線測試**（開發者模式）：用預錄影片或內建合成影片跑完整偵測流程，顯示事件清單與每影格處理時間。

## 需求

- Android 10（API 29）以上，建議支援 `MANUAL_SENSOR` 的手機。
- 建置：JDK 17 以上、Android SDK platform 36。

## 建置

```bash
./gradlew :app:assembleDebug          # 產生 app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testDebugUnitTest      # JVM 單元測試
./gradlew :app:lintDebug              # 靜態分析
./gradlew :app:connectedDebugAndroidTest  # 需接上裝置：OpenCV 偵測器合成影格測試
```

`local.properties` 需指定 `sdk.dir`（不納入版控）。

## 使用方式

1. 手機架上腳架、鏡頭朝向天空，接上行動電源。
2. 開啟 APP，授予相機與通知權限。
3. 到「設定」調整曝光（預設 1/30 秒、ISO 1600）。
4. 按「開始偵測」，可再按「暗螢幕」降低亮度與耗電。
5. 到「片段」查看、播放、刪除保存的片段。

部分品牌手機會在背景強制關閉 APP，建議在主畫面點「電池最佳化設定」將 MeteorCam 設為不最佳化。

## 架構

| 套件 | 內容 |
|---|---|
| `camera` | Camera2 控制、裝置能力、斷線重試 |
| `detect` | `FrameDetector`（OpenCV）、`EventTracker`（純 Kotlin）、`EventAccumulator`、`MeteorClassifier`（LiteRT） |
| `encode` | `VideoEncoder`（MediaCodec H.264）、`EncodedRingBuffer`、`ClipAssembler`、`ClipWriter`、`ClipMetadata` |
| `engine` | `MeteorEngine`（串接管線）、`DetectionService`（前景服務）、`Watchdog`、`StopPolicy` |
| `clips` | 片段查詢與刪除 |
| `training` | 訓練樣本儲存、標記、匯出 |
| `offline` | 離線分析、合成測試影片 |
| `ui` | Jetpack Compose 畫面 |
| `settings` | 設定（DataStore） |

設計文件：[需求](docs/work/meteor-detector/1-requirements.md)、[規格](docs/work/meteor-detector/2-spec.md)、[專案紀錄](docs/PROJECT_LOG.md)。

## 授權與第三方模型

本 APP 以 **AGPL-3.0** 釋出，授權全文見根目錄 [`LICENSE`](LICENSE)（APP 內「設定 → 檢視授權」也可閱讀）。使用者透過網路使用修改版時，須提供對應的原始碼，不得閉源。

AI 辨識的兩個模型都來自 [MetDetPy](https://github.com/LilacMeteorObservatory/MetDetPy)（MPL-2.0）：

- 來源 commit：`a757ee45882b11a148a56f990e289fcaee2603e2`。
- MobileNetV3 背景過濾：`mobilenet_v3_large_v2_alpha_fp16.onnx`，經 onnx2tf 轉成 float32 TFLite（`app/src/main/assets/meteor_classifier.tflite`）。
- YOLO 複查：`yolov5s_v2.onnx`，經 onnx2tf 轉成 float16 TFLite（`app/src/main/assets/yolo_meteor.tflite`，約 14.4 MB）。**YOLO 權重可能衍生自 YOLOv5（AGPL-3.0）**，這也是本 APP 採用 AGPL-3.0 的原因。
- 轉換腳本：`tools/ml/convert_metdetpy.py`（說明見 `tools/ml/README.md`）。
- 授權全文：`app/src/main/assets/licenses/AGPL-3.0.txt`、`app/src/main/assets/licenses/MetDetPy-LICENSE.txt`。

### AI 判斷流程

傳統偵測找到候選後，依序：

1. 以候選前後各 250 ms 疊加出 960 寬灰階圖。
2. MobileNet 背景過濾：背景機率 ≥ 0.47 即否決。
3. YOLO 單尺度推論；與候選外框相交的最高分框類別為 METEOR，且分數 ≥ AI 門檻（預設 0.25）才判為流星。
4. 候選洪水防護：10 秒內超過 6 個候選，或外框長邊超過畫面寬 60%（多半是鏡頭移動或雲），直接否決並略過 YOLO。
5. YOLO 在單一背景執行緒執行（佇列上限 16）。佇列滿、複查逾時（60 秒）或沒有疊加影像的候選標為「未判斷」，一律保存。
6. YOLO 模型載入失敗時，退回只用 MobileNet（流星機率 ≥ 0.4）。

片段 JSON 的事件會記錄 `ml_score`（YOLO 分數）、`recheck_class`、`p_background`、`reject_reason`（`background`、`yolo_no_box`、`yolo_other_class`、`low_score`、`flood`、`queue_full`、`model_missing`、`timeout`、`no_stack`，通過為 null）。原因只在片段有存檔時才會寫入 JSON。

## 已知限制

- 手機在 30 fps 下單張曝光最長約 1/30 秒，只拍得到較亮的流星；拉長曝光會降低幀率。
- 鏡頭移動或大量雲層會產生大量候選；洪水防護會略過 AI 並否決，但不會讓 APP 當機或丟影格。
- 預覽為灰階低解析度（來自分析影格）。
- 重新安裝 APP 後，舊片段仍在相簿，但 APP 內列表看不到。
