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

## 第三方模型與授權

APP 內建的 AI 辨識模型來自 [MetDetPy](https://github.com/LilacMeteorObservatory/MetDetPy)，以 MPL-2.0 授權。

- 來源 commit：`a757ee45882b11a148a56f990e289fcaee2603e2`。
- 模型：`mobilenet_v3_large_v2_alpha_fp16.onnx`，經 onnx2tf 轉成 float32 TFLite（`app/src/main/assets/meteor_classifier.tflite`）。
- 轉換腳本：`tools/ml/convert_metdetpy.py`（說明見 `tools/ml/README.md`）。
- 授權全文：`app/src/main/assets/licenses/MetDetPy-LICENSE.txt`。

## 已知限制

- 手機在 30 fps 下單張曝光最長約 1/30 秒，只拍得到較亮的流星；拉長曝光會降低幀率。
- 第一版沒有附模型，候選事件（含飛機、雜訊）都會保存，需實拍標註後訓練模型改善。
- 預覽為灰階低解析度（來自分析影格）。
- 重新安裝 APP 後，舊片段仍在相簿，但 APP 內列表看不到。
