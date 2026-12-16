# 專案紀錄：MeteorCam（Astronomical_Camera）

## 專案介紹

- **名稱**：MeteorCam（資料夾 `Astronomical_Camera`）
- **目標**：Android 手機架在腳架上整晚拍攝夜空，即時偵測流星；有流星時保存前後含緩衝的影片片段，沒有流星的畫面直接丟棄。
- **技術**：Android 原生 Kotlin、CameraX／Camera2（手動曝光）、OpenCV（影格差分、Hough 直線偵測）、TFLite（候選事件二次確認）、MediaCodec（MP4 編碼）。
- **Repo**：https://github.com/gordonpow/Astronomical_Camera（分支 `main`）。
- **架構重點**：
  - 環形緩衝在記憶體保留最近數秒的已編碼影格，沒事件就覆蓋。
  - 兩段式偵測：傳統影像處理找候選事件 → TFLite 分類器確認。
  - 前景服務執行，支援整晚運作；電量、溫度、空間不足時自動停止。
- **工作文件**：`docs/work/meteor-detector/`

## 新增功能

### 已發布

- **v0.1.0 預覽版**（2026-12-16，commit `1678722`）：下方所列全部功能。GitHub Release：https://github.com/gordonpow/Astronomical_Camera/releases/tag/v0.1.0（附 debug APK，標為 pre-release）。

### 已實作未 commit

（無；以下為 v0.1.0 包含的內容）

- T-1～T-13 全部實作完成（約 6,900 行 Kotlin）：專案骨架、設定與自動停止規則、事件追蹤、環形緩衝與片段組裝、OpenCV 偵測、TFLite 分類器、Camera2 控制、編碼與寫檔、訓練資料、引擎與前景服務、Compose 介面、離線測試與合成影片、README。
  - 驗證：`assembleDebug`、`assembleDebugAndroidTest` 成功；68 個 JVM 單元測試全過；lint 0 error（22 warning）；`zipalign -c -P 16` 通過。
  - 尚未驗證：實機功能測試、實作 diff 審查。
- 模擬器與真實影片測試後修正（2026-12-16）：
  - F-1～F-4：預覽依感光元件方向旋轉、橫向左右排版、不支援手動曝光時停用設定、縮圖改由 APP 取事件畫面（失敗或全黑時退回系統縮圖）。
  - D-1：偵測改為疊加最近約 120 ms 的差分再找線段（真實 1080p 流星每張畫面移動距離短於最短線長，原本抓不到）；D-2：最少畫面數預設改 3。
  - D-4：新增診斷用 androidTest `RealVideoProbeTest`（讀 `/sdcard/Download/MeteorTest/`）與 `OfflineAnalyzer` 的 `frameLog` 參數。
  - 驗證：80 個單元測試、4 個 androidTest 通過，lint 0 error。
- 模擬器測試修正（2026-12-15）：`FrameDetector` 全域變化改用固定門檻判斷（原本大面積變亮時判斷不出來）。修正後模擬器 androidTest 2 個全過。

- AI 辨識（2026-12-16，工作文件 `docs/work/ai-recognition/`）：
  - 內建 MetDetPy（MPL-2.0）的 MobileNetV3 區域分類器，經 onnx2tf 轉成 float32 TFLite（16 MB，`assets/meteor_classifier.tflite`）；與 ONNX 輸出機率最大差 0.0014。
  - 候選事件結束時，用事件期間未模糊的原始灰階疊加圖，依 MetDetPy 規則裁出 ROI（224×224），分數為 METEOR 類別機率；門檻預設 0.4（新設定鍵 `aiThreshold`）。
  - 「AI 否決的片段仍保存」預設開啟；片段頁顯示 AI 結果並可篩選；離線分析顯示 AI 判斷；訓練樣本多存 `roi.png`；設定頁顯示模型來源與授權。
  - `tools/ml/`：轉換、評估腳本與說明。README 新增第三方模型授權段落。
  - 驗證：99 個單元測試、8 個 androidTest 通過，lint 0 error。
### 待辦

- 實機測試（AC-1～3、9～13），尤其是夜空實拍的誤判率
- 縮圖在模擬器上仍偶爾全黑（約 9 筆中 2 筆；影片內容正常），需在實機確認
- AI 門檻 0.4 只用 4 顆真流星定出，要用實拍夜空校正
- 推論在偵測執行緒同步執行，手機上的耗時尚未量測
- 尚未做實作 diff 審查
- 正式版需要 release 簽章設定（目前發布的是 debug 簽章 APK）
- debug APK 約 158 MB（含 16 MB 模型）（OpenCV 兩種 ABI），之後可考慮 release 版只打包 arm64-v8a、開啟 R8
- 實拍收集、標註資料後微調模型（微調程式尚未寫）
- 這台電腦沒有 `gh`，無法直接開 GitHub issue；需要時先記在這裡

## 對話紀錄

### 2026-12-15

- **16:48** 使用者請求：寫一個手機 APP，即時偵測鏡頭畫面是否有流星雨，有則擷取片段，沒有則丟棄。
  - 決定：Android 原生 Kotlin；傳統影像處理 + 機器學習二次確認；MP4 片段含前後緩衝；腳架固定、整晚拍攝。
  - 結果：完成需求草稿（13 條驗收條件），等待使用者確認。
- **16:55** 使用者確認驗收條件；模型來源選「先收集資料，之後再訓練」；提供 GitHub repo 網址。
  - 結果：`git init`（`main`），origin 設為 GitHub repo；建立 CodeGraph 索引（當時 0 個檔案），`.gitignore` 加 `.codegraph/`。
- **17:10** 規格完成，經 Sonnet 子代理審查，19 項意見中 16 項直接採用。
  - 使用者確認三項需求修訂：`minSdk` 改 29；AC-10 只存疊加圖與 ML 輸入圖；AC-12 充電中不因電量停止。
  - 開始實作 T-1（專案骨架）。
- **使用者要求繼續**：依序完成 T-1～T-10，每批完成後由 Opus 重跑建置、單元測試與 lint 驗收；T-11（介面）與 T-12 非介面部分平行進行中。
- **T-11～T-13 完成**：介面、離線測試、README；最終建置、68 個單元測試、lint 0 error 通過。依工作流預設未做 diff 審查與實機測試，未 commit。
- **使用者要求開模擬器測試**：既有模擬器是 Android TV 版，另下載 `android-36;google_apis;x86_64` 並建立 `MeteorCam_Pixel8`（後鏡頭 virtualscene）。
  - androidTest 抓到全域變化判斷的 bug，已修正並重跑通過。
  - Sonnet 子代理操作介面：安裝、權限、預覽、設定、離線測試（候選 1 個，第 3.00 秒；每影格平均 7.7 ms、P95 19.8 ms）、前景服務與通知、停止、偵測中旋轉、異常結束提示都正常，logcat 沒有 FATAL 與 ANR。
  - 發現 4 個介面問題（見待辦），尚未修正。室內虛擬場景在自動曝光下約 3 分鐘產生 49 個候選、存 3 個片段，不能代表夜空的誤判率。

### 2026-12-16

- **使用者要求修正 4 個介面問題，並下載網路上的測試影片看能不能偵測**：
  - 從 Wikimedia Commons 下載 6 支影片（CC0／CC BY／CC BY-SA／公有領域），轉成 H.264 MP4 測試（模擬器的 VP9 解碼器會把部分影片解壞）。
  - 修正前：兩支固定機位的英仙座影片，候選事件都是 0。原因是每張畫面的流星線段太短。
  - 修正後：兩支英仙座影片各抓到 2 個候選（就是影片中的 2 顆流星），慢速衛星沒被誤抓；合成測試影片仍是 1 個候選。
  - 其他影片：斯洛維尼亞火流星被拆成 9 個候選；有移動與剪接的北極星影片、地面鴨子影片誤判很多；Starlink 縮時影片 2 個候選。
  - 介面：直向與實體橫向預覽方向正確，設定頁正確停用手動曝光；縮圖在模擬器上仍偶爾全黑。
- **使用者要求加入 AI 辨識，指定使用 MetDetPy**：
  - 決定：AI 否決的片段仍保存並標記；工具程式放 `tools/ml/`。
  - 評估 MetDetPy 兩個模型（用 APP 同款偵測產生候選）：MobileNetV3 分類器保留全部 4 顆真流星；YOLOv5s 漏 1 顆且慢很多，因此只用分類器。
  - 規格經 Sonnet 子代理審查，8 項意見全部採用。
  - 模擬器上 `RealVideoProbeTest`（APP 實際流程）的 AI 判斷結果：

    | 影片 | 候選 | AI 判為流星 |
    |---|---|---|
    | 英仙座 720p | 2 | 2（0.83、0.66） |
    | 英仙座 1080p | 2 | 2（0.69、0.76） |
    | Starlink | 2 | 0 |
    | 斯洛維尼亞火流星 | 9 | 0 |
    | 北極星（移動鏡頭、含 1 顆真流星） | 98 | 10 |
    | 鴨子（地面場景） | 377 | 0 |
- **使用者要求推上 GitHub 並發布**：初次 commit `1678722` 推到 `main`；建立 v0.1.0 預覽版（pre-release），附 `MeteorCam-v0.1.0-debug.apk`（158 MB）。這台沒有 `gh`，改用 Git 已存的 GitHub 登入呼叫 GitHub API。
