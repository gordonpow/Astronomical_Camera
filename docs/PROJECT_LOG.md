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

- v0.3.3（commit `d5a5c7a`、`0873649`，tag `v0.3.3`）：更新改紅點提示、橫版模式（含轉向預覽修正）、設定分層選單、影片分析只列 AI 流星。Release：https://github.com/gordonpow/Astronomical_Camera/releases/tag/v0.3.3
- v0.3.2（commit `0fade90`、`8a80227`，tag `v0.3.2`）：預覽播放器改用 Media3 ExoPlayer、全螢幕播放。Release：https://github.com/gordonpow/Astronomical_Camera/releases/tag/v0.3.2
- v0.3.1（commit `9a67347`、`65290fd`、`a2eb831`，tag `v0.3.1`）：影片分頁事件片段預覽、相機參數預設全自動。Release：https://github.com/gordonpow/Astronomical_Camera/releases/tag/v0.3.1
- v0.3.0（commit `36079c1`、`c1de3df`、`f4c9dfa`，tag `v0.3.0`）：預覽方向修正、分段錄影、片段預覽、偵測門檻、YOLO 複查、AGPL-3.0。Release：https://github.com/gordonpow/Astronomical_Camera/releases/tag/v0.3.0
- v0.2.0（commit `f289eb5`、`d911b48`，tag `v0.2.0`）：影片匯入偵測、相機專業模式、APP 內自動更新；正式金鑰簽章。Release：https://github.com/gordonpow/Astronomical_Camera/releases/tag/v0.2.0
- **v0.1.0 預覽版**（2026-12-16，commit `1678722`）：下方所列全部功能。GitHub Release：https://github.com/gordonpow/Astronomical_Camera/releases/tag/v0.1.0（附 debug APK，標為 pre-release）。

### 已實作未 commit

（無）

### v0.3.3 包含的內容

- **更新提醒改為紅點**（2026-12-17，`docs/work/update-badge/`）：不再彈出更新對話框。有新版且未略過時，底部導覽列「設定」與設定頁更新區顯示紅點；設定頁更新卡片顯示新版說明、「更新」「略過此版本」，下載進度、需要權限、簽章不同、失敗都在卡片內處理（`UpdatePanel.kt`，刪除 `UpdateDialog.kt`）。需要處理的安裝狀況即使已略過也顯示紅點。規格經 Sonnet 審查（8 項全採用）。單元測試、lint 0 Error 通過；未實機驗證。
- **影片分析只列 AI 判為流星的事件**（2026-12-17，精簡流程）：`VideoScanController.listedEvents` 只保留 `accepted == true`（沒有模型時的未判斷也保留）；標頭「候選」改用分析報告總數；無結果時顯示「AI 沒有偵測到流星」。新增單元測試；測試、lint 0 Error 通過。
- **橫版模式**（2026-12-17，`docs/work/landscape/`）：修正轉向後預覽停在「尚無預覽畫面」（`CameraController.stopInternal` 清空整個佇列刪掉新 Activity 的啟動指令；改為不清空、旋轉時不關相機）；橫向改左側導覽欄；偵測中與全螢幕播放時鎖定方向；播放對話框橫向可捲動、播放區高度上限為螢幕 55%。新增 `shouldSkipStartPreview` 單元測試。
- **設定頁樹狀選單**（2026-12-17，`docs/work/settings-tree/`）：分類清單（相機、錄影與片段、偵測、更新、AI 模型、其他）→ 子頁；橫向左右雙欄；「更新」列顯示紅點。
- 以上四項合計：233 個單元測試 0 失敗、lint 0 Error、`assembleRelease` 通過；未做 diff 審查，未實機驗證（轉向、紅點、設定子頁待使用者測試）。

### v0.3.2 包含的內容

- **預覽播放器改用 Media3 ExoPlayer**（2026-12-17）：使用者回報影片分頁事件預覽按播放沒反應。`VideoPlayerPane` 從 `VideoView` 改為 ExoPlayer＋`PlayerView`（`texture_view`），標準控制列（播放／暫停、倒轉／快轉 2 秒、進度條、時間），以 `ClippingConfiguration` 只播事件前後範圍並循環；新增全螢幕（隱藏系統列、鎖定方向、直向時畫面轉 90 度）。片段頁共用。新增相依 `androidx.media3` 1.11.1。228 個單元測試 0 失敗、lint 0 Error、release APK 169 MB；未在裝置上驗證。需求與規格在 `docs/work/video-player/`。

### v0.3.1 包含的內容

- **相機參數預設全自動**（2026-12-16）：快門、ISO、白平衡、對焦預設 AUTO；以一次性旗標 `settingsMigratedV3` 讓已安裝者也切成 AUTO 一次，之後可自行改回手動。建置通過、lint 0 Error。
- **影片分頁事件片段預覽**（2026-12-16）：點事件列開啟對話框，循環播放來源影片中事件前後（pre／post 秒）的片段，可暫停、拖動，勾選與清單同步；播放器抽成共用 `VideoPlayerPane`，片段頁沿用。建置通過、lint 0 Error；未在裝置上播放驗證。

### v0.3.0 包含的內容

- **相機預覽方向修正**（2026-12-16）：實機發現彩色預覽轉了兩次 90°（相機服務已依感光元件方向轉正緩衝），`CameraPreview.kt` 改為只補償顯示旋轉。
- **分段錄影存檔與片段頁預覽**（2026-12-16，`docs/work/segment-recording/`）：偵測中持續錄 1 分鐘（1～10 可調）分段到 APP 私有資料夾，最多保留 3 段；即時偵測到流星時從分段剪出前後 X 秒（上限 30 秒），跨段自動接續；記憶體環形緩衝移除。片段頁點片段可在 APP 內循環預覽。
- **偵測門檻調整**（2026-12-16）：使用者 4 支 4K 實拍流星影片原本 0 候選（Hough 單段門檻 18 px，流星每段僅 12～17 px）。改為 Hough 票數 8、單段門檻為軌跡門檻一半、軌跡門檻預設 0.05→0.04（儲存值等於舊預設者自動改用新值）。Python 模擬：4 支中 3 支判為流星；Starlink、鴨子仍 0 誤判；移動鏡頭的北極星影片誤判 10→46。
- **YOLO 複查**（2026-12-16，`docs/work/yolo-recheck/`）：候選先以 960 寬灰階疊加圖做 MobileNet 背景過濾（p_bg ≥ 0.47 否決），再由 YOLOv5s（MetDetPy 權重，fp16 TFLite 14.4 MB）判類別，METEOR 且分數 ≥ 0.25 才接受；專屬背景執行緒、佇列 16、候選洪水防護；授權改 AGPL-3.0（LICENSE、README、設定頁）。
- 合計：完整建置通過、226 個單元測試 0 失敗、lint 0 Error、release APK 165 MB；模擬器 17 個儀器測試通過（修正 1 個合成線段角度測試）。模擬器上 APP 實際流程：使用者 876／877／878 判 METEOR（0.93／0.91／0.58），westhavelland 2／2，Starlink、鴨子、移動鏡頭北極星、火流星 0 誤判；直式 4K（2160×3840）在模擬器解碼失敗（模擬器解碼器限制，待實機確認）。未做 diff 審查。
- **YOLO 複查**（2026-12-16，`docs/work/yolo-recheck/`，T-1～T-5 已實作）：候選依序經 960 寬疊加圖 → MobileNet 背景過濾（p_bg ≥ 0.47 否決）→ YOLO 單尺度推論（`yolo_meteor.tflite`，14.4 MB）→ 與候選相交的最高分框為 METEOR 且分數 ≥ AI 門檻（預設 0.4→0.25）才判流星；洪水防護（10 秒 > 6 個候選或外框長邊 > 畫面寬 60%）；單一背景 worker 非同步複查（佇列 16）；`ClipPlanner` 支援延後決策；片段 JSON 新增 `recheck_class`、`p_background`、`reject_reason`；YOLO 載入失敗退回 MobileNet；repo 加 `LICENSE`（AGPL-3.0）、設定頁授權對話框與 README 說明。單元測試 226 個 0 失敗、lint 0 Error、debug APK 約 166 MB；儀器測試 `YoloRecheckTest` 只確認可編譯，待模擬器執行。偏差見規格文末「實作偏差」。

### v0.2.0 包含的內容

- **匯入影片偵測流星並匯出片段**（2026-12-16，`docs/work/video-import/`）：新增「影片」分頁，可選多部影片依序分析，列出候選事件（AI 判為流星的預設勾選），勾選後不重新編碼直接剪成含前後緩衝的 MP4，存進片段庫並標示來源影片。建置通過、118 個單元測試 0 失敗、lint 0 Error；尚未在實機測試、未做 diff 審查、儀器測試只編譯未執行。

- **相機頁專業模式**（2026-12-16，`docs/work/pro-camera/`）：彩色即時預覽（控制器擁有的 SurfaceTexture，畫面接上時才列入請求目標；不支援三串流時退回灰階）、參數列（快門、ISO、EV、白平衡、對焦、FPS、HDR）逐項 AUTO、軟體自動曝光、偵測中逐張比對 capture result 抑制參數跳變、夜空一鍵最佳化、FPS 預設 60（快門優先降幀）、HLG 10 位元 HDR 錄影（只用於偵測，預覽為 SDR）。尚未在實機測試。
- **APP 內自動更新**（2026-12-16，`docs/work/auto-update/`）：開啟時與前景每分鐘檢查 GitHub `releases/latest`（ETag 條件請求、速率限制暫停），對話框「更新／稍後／略過此版本」，下載驗證 SHA-256 與大小、簽章預檢、FileProvider 安裝；設定頁可手動檢查與關閉自動檢查。release 建置以正式金鑰簽章（`CN=MeteorCam`），發布步驟見 `docs/RELEASING.md`。尚未實機驗證。
- **訓練資料頁**改為只在開發者模式顯示。
- 三項合計：完整建置（含 assembleRelease）通過、176 個單元測試 0 失敗、lint 0 Error；未做 diff 審查。

### v0.1.0 包含的內容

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

- 以 NightSkyUCP 訓練新分類器（進行中）；若採用，模型需依 CC BY-NC-SA 4.0 標示出處、不得商業使用，README 授權段落要補上。
- 流星在畫面邊緣時 ROI 補黑使 AI 分數偏低（1000027878.mp4 得 0.015）。

- 實機測試：三串流彩色預覽、60 fps、HDR、手動白平衡色溫、夜空最佳化、影片匯入、自動更新。

- 實機測試（AC-1～3、9～13），尤其是夜空實拍的誤判率
- 縮圖在模擬器上仍偶爾全黑（約 9 筆中 2 筆；影片內容正常），需在實機確認
- AI 門檻 0.25（YOLO 分數）沿用 MetDetPy 設定，要用實拍夜空校正
- YOLO 推論耗時尚未在手機上量測（開發者模式狀態列顯示最近一次毫秒數）；實機量測後再決定是否加 GPU delegate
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
- **使用者要求加入和 MeteorScan（本機 `Meteor Shower Video Detection` 專案）一樣的影片偵測**：決定勾選後匯出、直接剪原始影片、可選多部、存進片段庫。規格經 Sonnet 子代理審查（採用 8 項，不採用「片段日期改用匯出時間」）。Sonnet 子代理實作完成，建置通過。
- **使用者要求相機頁專業模式**（即時參數、HLG HDR、逐項自動與夜空一鍵最佳化、FPS 預設 60）：需求已寫在 `docs/work/pro-camera/1-requirements.md`，等使用者確認驗收條件。
- **使用者確認相機專業模式驗收條件**：規格經 Sonnet 子代理審查（採用 10 項，不採用「UI 不可見時不建預覽串流」，因預覽只在畫面接上時才列入請求目標），交由 Sonnet 子代理實作 T-1～T-3。
- **使用者詢問可否刪除「訓練資料」頁、是否能匯集用戶資料訓練 AI**：使用者決定不收集用戶資料；訓練資料頁將移到開發者模式。
- **使用者要求 APP 內自動更新**：決定開啟時檢查、前景每分鐘檢查、只用正式版、建立正式 release 金鑰。已把 GitHub v0.1.0 改為正式版（Latest）。release 金鑰建立在 `C:\Users\lab\.meteorcam\`（repo 外，需備份），Gradle 透過 `~/.gradle/gradle.properties` 的 `meteorcam.keystoreProperties` 讀取。需求與規格在 `docs/work/auto-update/`。
- **使用者要求推上 GitHub 並發布 v0.2.0**：commit `f289eb5`（三項功能，因共用檔案交織合為一個）、`d911b48`（版本號 0.2.0）推到 `main`；建立 v0.2.0 正式版（Latest），附 `MeteorCam-v0.2.0.apk`（150 MB，`CN=MeteorCam` 簽章，GitHub digest 與本機 SHA-256 一致）。已用 APP 相同的 `releases/latest` 網址確認可取得。
- **使用者回報四件事**：(1) 相機頁預覽被轉成橫的 → 已修正；(2) 片段頁要能預覽 → 已做；(3) 錄影改為 3 段 X 分鐘分段、跨段合併剪輯 → 決定保留即時偵測、分段 1 分鐘，已做（規格經審查 12 項全採用）；(4) 4 支有流星的實拍影片 APP 都說沒有、要求從網路抓大量樣本 → 找出是傳統偵測門檻過嚴並調整；網路上授權清楚的流星影片很少，NightSkyUCP 需使用者手動下載。
- **NightSkyUCP 資料集**：使用者以瀏覽器下載 `cr_dataset.zip`（figshare 16451625，程式下載被 403／打包逾時）。內含 2 萬支 640×360 裁切事件短片（1 萬流星、1 萬非流星，含飛機、鳥、雲等子類別）與 train／test 切分，授權 CC BY-NC-SA 4.0。目前 MetDetPy 分類器在其 test 子集召回率僅 1.4%（門檻 0.4），顯示 AI 對小而暗的流星很弱；交由 Sonnet 子代理以 MobileNetV3Small 訓練新分類器並比較。
- **使用者問「為何 MeteorScan 抓得準、APP 抓不到」**：MeteorScan 直接跑 MetDetPy，4 支影片都判 METEOR（0.81～0.97）。差異：MetDetPy 解析度 960、自適應二值化、Hough 最短 10 px；最關鍵是由 YOLO 對疊加圖判類別，MobileNet 只做背景過濾（p_bg ≥ 0.47 排除）；APP 只用 MobileNet 的 p_meteor ≥ 0.4，在 NightSkyUCP test 只抓到 1%。
- **使用者決定把 YOLO 放進 APP，並接受 AGPL-3.0 授權**（MetDetPy 的 YOLO 權重可能衍生自 YOLOv5）。第 1 步由 Sonnet 子代理在 Python 忠實重現 MetDetPy recheck 並轉 TFLite 驗證；之後與自訓分類器比較再整合。待辦：repo 加 LICENSE（AGPL-3.0）與 README 授權說明。
- **自訓分類器結果（不採用）**：MobileNetV3Small 以 NightSkyUCP 訓練 55 分鐘（3.75 MB）。資料集 test 召回 86%／誤報 9.8%（門檻 0.4），但實拍泛化差：westhavelland 2 顆真流星 ≤0.14、火球 0.06、移動鏡頭 polaris 誤報 28 筆（最高 0.95）。推測資料集為固定攝影機 360p，與手機實拍差異大。訓練程式保留在 `tools/ml/train_nightsky.py`；模型不放進 APP。
- **使用者指示依規格實作 YOLO 複查 T-1～T-5**（Sonnet 子代理）：完成；建置通過、226 個單元測試 0 失敗、lint 0 Error；儀器測試待模擬器執行。
- **使用者同意發布 v0.3.0**：三個 commit 推到 `main`；建立 v0.3.0 正式版（Latest），附 `MeteorCam-v0.3.0.apk`（165 MB，`CN=MeteorCam` 簽章，GitHub digest 與本機 SHA-256 一致），`releases/latest` 已可取得，v0.2.0 的自動更新應會提示。
- **使用者說明「影片分頁要片段影片預覽，不是只有圖」**：新增事件片段預覽（見上）。
- **使用者要求相機參數預設都用自動**：已改預設並遷移既有安裝（見上）。
- **使用者同意發布 v0.3.1**：已推送並建立正式版（Latest），附 `MeteorCam-v0.3.1.apk`（165 MB，`CN=MeteorCam` 簽章，digest 一致）。

### 2026-12-17

- **使用者回報影片分頁的預覽片段按播放沒反應，希望像一般影片播放器**：推測原因為 `VideoView`（`SurfaceView`）放在 `Dialog` 中不顯示，以及範圍輪詢一直拉回起點。使用者選擇改用 Media3 ExoPlayer 並加全螢幕。規格經 Sonnet 子代理審查（採用 5 項；不採用加 `configChanges`，因相機預覽旋轉角度在組合時讀取；不採用「進度條用原始座標」，查證 1.11.1 原始碼用 `getX`／`getY`），由 Sonnet 子代理實作；單元測試、建置、lint 通過，待使用者實機測試。
- **使用者要求發布 v0.3.2**：commit `0fade90`（播放器改版）、`8a80227`（版本號）推到 `main`；建立 v0.3.2 正式版（Latest），附 `MeteorCam-v0.3.2.apk`（169 MB，`CN=MeteorCam` 簽章，GitHub digest 與本機 SHA-256 一致），`releases/latest` 已可取得。播放器仍未實機驗證。
- **使用者要求更新不要彈出視窗，改用紅點引導手動更新**：選定紅點在設定分頁與設定頁更新區、略過或更新後消失、下載與安裝提示都改在設定頁內。已實作（見上）。
- **使用者要求橫版模式（開啟自動旋轉時手機放橫就用橫版）**：使用者回報轉橫後預覽高機率顯示「尚無預覽畫面」；選定全部分頁＋側邊導覽、偵測中鎖定方向。Explore 子代理找出根因（相機執行緒停止時清空佇列）。規格經 Sonnet 審查（9 項全採用）。
- **使用者要求設定採用樹狀分層選單**：選定點進子頁形式。規格經 Haiku 審查（採用 7 項，不採用移除更新卡片內紅點）。
- **使用者要求影片分析只輸出 AI 有偵測到的**：已實作（見上）。
- **使用者要求發布 v0.3.3**：commit `d5a5c7a`（四項功能，因 `MainActivity.kt`、`strings.xml` 交織合為一個）、`0873649`（版本號）推到 `main`；建立 v0.3.3 正式版（Latest），附 `MeteorCam-v0.3.3.apk`（169 MB，`CN=MeteorCam` 簽章，GitHub digest 與本機 SHA-256 一致）。v0.3.2 以前的版本仍會以舊的對話框提示這次更新。四項功能未實機驗證。
