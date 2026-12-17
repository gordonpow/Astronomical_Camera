# 規格：橫版模式

對應需求：[1-requirements.md](1-requirements.md)

## 原因分析（旋轉後顯示「尚無預覽畫面」）

由 Explore 子代理追查、主導者抽查確認：

1. 旋轉時 Activity 重建：舊 `onStop`（`MainActivity.kt` 的 `onStop`）→ `engine.stopPreview()` → `camera.stop()` 把 `stopInternal` post 到相機執行緒（`CameraController.kt:275-277`）；新 `onStart` → `engine.startPreview()` → `camera.start(...)` 也 post 到同一個 handler（`CameraController.kt:214`）。
2. 相機執行緒正在處理影格或關閉裝置時，`stopInternal` 還沒執行，`start` 已排進佇列。
3. `stopInternal` 第一步 `handler.removeCallbacksAndMessages(null)`（`CameraController.kt:293`）把後面的 `start` 一起刪掉 → 相機停在 Closed，`previewWanted = true` 卻沒有任何路徑重開 → 預覽顯示 placeholder（`CameraPreview.kt:79`、`PreviewPane.kt:43-44`）。
4. 偵測中 `onStart`／`onStop` 不呼叫 start/stop，所以只有閒置預覽時發生。

## 設計

### A. 相機執行緒不再清空整個佇列（必要）

- `CameraController.stopInternal`：刪除 `handler.removeCallbacksAndMessages(null)`（`:293`），不引入 token。
- 7 處 post 的結論（規格審查已逐一確認）：`:214` start、`:247`、`:257`、`:276` stop、`:281`、`executor`（`:130`）、`:754` 重連。重連 runnable 有 `gen == generation` 防護，`stopInternal` 的 `generation++` 已讓它失效；`applySettings`、`setPreviewAttached` 有 `session != null`／`sessionHasPreview` 防護；`onConfigured`、`onOpened` 有 `gen` 檢查；`onImageAvailable` 對已關閉的 reader 會丟 `IllegalStateException` 並在 `:590` 接住。handler 為 FIFO，`stopInternal` 執行時佇列中只剩 stop 之後排入的項目，刪掉清空不會讓 stop 之前的工作在 stop 之後執行。實作時再確認一次，不同就記在「實作偏差」。
- `fail()` 與 `onRuntimeFailure` 加 `Log.w`（含訊息與 mode），方便使用者回報時取 log。

### B. 旋轉時不關相機（必要，與 A 一起做）

- `MainActivity.onStop`：`if (!isChangingConfigurations && !isDetecting()) engine.stopPreview()`。前提：設定變更後一定有新 Activity 的 `onStart`，之後非設定變更的 `onStop` 會照常停止（重建途中按 Home 也是新 Activity 走 `onStart`→`onStop`），相機不會一直開著。
- `MeteorEngine`：在 `handleCameraState`（`MeteorEngine.kt:632` 附近）記錄 `@Volatile private var lastCameraState: CameraState`（`CameraController.state` 是 private 且只在相機執行緒存取，不能直接讀）。
- 新增純函式（放 `engine` 套件，可單元測試）：`internal fun shouldSkipStartPreview(previewWanted: Boolean, sessionActive: Boolean, cameraState: CameraState): Boolean` = `previewWanted && !sessionActive && cameraState` 為 `Opening`、`Reconnecting` 或執行中（Running 類）；`Closed`、`Error` 回傳 false。`Error` 時 `previewWanted` 已在 `MeteorEngine.kt:649` 設為 false，也不會誤判。
- `startPreview` 取得鎖後，`sessionActive` 檢查之後呼叫上面的函式，true 就 return（避免 Opening 中再 `openDevice()` 造成 `ERROR_CAMERA_IN_USE`，見 `CameraController.kt:233-237`）。
- 單元測試：`shouldSkipStartPreview` 各狀態組合。
- `MainActivity.onStop` 中 `visible = false; updatePreviewEnabled()` 照舊；新 Activity `onStart` 會設回 true。

### C. 導覽：橫向用左側導覽欄

- `MainActivity.AppRoot`：`val landscape = LocalConfiguration.current.orientation == ORIENTATION_LANDSCAPE`。
  - 直向：維持現有 `Scaffold(bottomBar = NavigationBar)`。
  - 橫向：不放 `bottomBar`；內容改為 `Row { if (!dark) NavigationRail { ...NavigationRailItem... }; Box(Modifier.weight(1f)) { NavHost } }`。
  - 分頁項目、`onClick` 導覽邏輯、`settings` 分頁的 `BadgedBox` 紅點（`showUpdateBadge`）兩種導覽共用：把 `tabs` 迴圈抽成可共用的 lambda 或小函式，避免重複。`icon = {}` 照舊（專案沒有圖示套件，不新增相依）。
  - inset：現有 `Box(Modifier.padding(padding))`（`MainActivity.kt:178` 附近）已套 Scaffold 的系統列 inset，`NavigationRail` 設 `windowInsets = WindowInsets(0)` 避免重複扣除；整個 `Row` 套 `padding(padding)`，`dark` 時不套（與直向一致）。

### D. 方向鎖集中管理（偵測中、全螢幕播放）

- 新增 `ui/OrientationLock.kt`：`object OrientationLock { val fullscreenCount = MutableStateFlow(0) }`，提供 `acquire()`／`release()`（`update { it + 1 }`／`update { (it - 1).coerceAtLeast(0) }`）。
- `MainActivity.onCreate`：`lifecycleScope.launch { repeatOnLifecycle(STARTED) { combine(engine.status.map { 偵測中或重連中 }, OrientationLock.fullscreenCount) { d, f -> d || f > 0 }.distinctUntilChanged().collect { lock -> requestedOrientation = if (lock) SCREEN_ORIENTATION_LOCKED else SCREEN_ORIENTATION_UNSPECIFIED } } }`。`collect` 第一次一定寫入（`distinctUntilChanged` 會發出第一個值），所以回到前景或 Activity 重建時立即修正（例如偵測在背景結束時）。
- `VideoPlayerPane.kt` 全螢幕：不再自行讀寫 `requestedOrientation`；進入全螢幕 `OrientationLock.acquire()`，離開（含 `onDispose`）`release()`。
- `UNSPECIFIED` 跟隨系統自動旋轉設定（AC-5）。`LOCKED` 鎖在目前方向，不觸發設定變更。

### E. 各分頁橫向檢查

- 偵測頁：`MainScreen.kt` 已有橫向 `Row` 版面，不改；確認加上導覽欄後寬度足夠（右欄 320 dp）。
- 片段頁、影片頁、離線分析、訓練資料：清單本身是 `LazyColumn`，可捲動。檢查標頭列（`FilterChip`、按鈕列）在橫向不被裁切。
- 播放對話框（`ClipsScreen.kt` 的 `ClipPlayerDialog`、`VideoScanScreen.kt` 的 `EventPreviewDialog`）：橫向時 16:9 播放區在全寬下高度會超過螢幕。修改 `VideoPlayerPane.kt` 的播放區外框：高度上限為螢幕高度的 55%（`LocalConfiguration.current.screenHeightDp`），維持 16:9、置中（用 `heightIn(max = …)` 加 `aspectRatio`，直向時 16:9 高度本來就小於上限，不影響直向）；對話框內容可垂直捲動，確保關閉按鈕與勾選列可見。
- **不動 `SettingsScreen.kt` 與 `strings.xml`**（設定頁由 `docs/work/settings-tree/` 另行處理，避免同時修改衝突）。

## 要改的檔案

| 檔案 | 改什麼 |
|---|---|
| `app/src/main/java/com/gordonpow/meteorcam/camera/CameraController.kt` | A：刪除清空佇列、失敗時記 log |
| `app/src/main/java/com/gordonpow/meteorcam/engine/MeteorEngine.kt` | B：`lastCameraState`、`shouldSkipStartPreview` |
| `app/src/main/java/com/gordonpow/meteorcam/ui/OrientationLock.kt`（新） | D：全螢幕鎖計數 |
| `app/src/test/java/com/gordonpow/meteorcam/engine/`（新測試檔） | B：`shouldSkipStartPreview` 測試 |
| `app/src/main/java/com/gordonpow/meteorcam/ui/MainActivity.kt` | B：`isChangingConfigurations`；C：導覽欄；D：方向鎖 |
| `app/src/main/java/com/gordonpow/meteorcam/ui/screens/VideoPlayerPane.kt` | D：改用 `OrientationLock`；E：播放區高度上限 |
| `app/src/main/java/com/gordonpow/meteorcam/ui/screens/ClipsScreen.kt`、`VideoScanScreen.kt` | E：對話框可捲動（需要時） |
| `app/src/main/java/com/gordonpow/meteorcam/ui/screens/TrainingScreen.kt`、`OfflineScreen.kt` | E：只在發現裁切時修改 |

## 任務

- **T-1**：A＋B（相機與引擎、`onStop`）。
- **T-2**：C＋D（`MainActivity`、`OrientationLock`、`VideoPlayerPane` 的方向鎖）。
- **T-3**：E（各分頁與播放對話框）。

三個任務交給同一個 Sonnet 子代理依序完成。

## 驗證對應

| AC | 驗證方式 |
|---|---|
| AC-1 | 單元測試 `shouldSkipStartPreview`；程式碼檢查：`stopInternal` 不再清空整個佇列、旋轉不呼叫 `stopPreview`；實機待使用者測試（轉 10 次；失敗時取 `Log.w` 訊息） |
| AC-2 | 程式碼檢查導覽欄分支與紅點共用；實機待使用者測試 |
| AC-3 | 程式碼檢查各分頁捲動與播放區高度上限；設定頁依賴 `docs/work/settings-tree/`；實機待使用者測試 |
| AC-4、AC-5 | 程式碼檢查 `requestedOrientation` 寫入邏輯；實機待使用者測試 |
| AC-6 | 直向分支未改動（diff 檢查）；播放區高度上限在直向不生效 |
| 全部 | `./gradlew testDebugUnitTest lintDebug assembleRelease` 通過、lint 0 Error |

## 邊界情況與風險

- **旋轉時相機正在開啟中（Opening）或重連中**：B 的略過條件涵蓋，不會重複 `openDevice()`。
- **旋轉時權限被撤銷**：新 Activity 走原本的權限流程；`isChangingConfigurations` 只影響是否停止預覽。
- **使用者從最近使用畫面關閉 APP**（非設定變更）：`onStop` 照常停止預覽。
- **全螢幕播放期間偵測停止**：鎖計數仍大於 0，維持 `LOCKED`；離開全螢幕後才解鎖。
- **回退**：A、B、C、D 互相獨立，可分別還原。

## 審查紀錄

規格審查（Sonnet 子代理，2026-12-17）9 項全部採用：
1. 全螢幕方向鎖與偵測鎖互相覆寫會卡在 `LOCKED` → 集中由 `MainActivity` 依「偵測中 或 全螢幕計數 > 0」計算（`OrientationLock`）。
2. Opening 中再 `start` 會重複 `openDevice()` → 略過條件加入 Opening、Reconnecting。
3. `CameraController.state` 為 private → 引擎記 `lastCameraState`。
4. 導覽欄 inset 重複 → `windowInsets = WindowInsets(0)`。
5. token 不必要 → 直接刪清空佇列，7 處結論寫入規格。
6. 根因為推論 → 失敗時記 `Log.w`；A、B 都做。
7. `isChangingConfigurations` 前提寫入規格。
8. 略過判斷抽純函式加測試；設定頁依賴 settings-tree；高度上限不影響直向。
9. 首次 collect 一定寫入，寫入規格。

## 實作偏差

- 7 處 handler post 重新確認：與規格結論一致（stop 後排入的項目保留；重連有 gen 防護；applySettings、setPreviewAttached 有 session 防護），無偏差。
- 實際檔名：`shouldSkipStartPreview` 放 `engine/PreviewStartPolicy.kt`，測試為 `PreviewStartPolicyTest.kt`。
- 播放對話框實際在 `ClipPlayerDialog.kt`（非 ClipsScreen.kt）；兩個對話框的 Column 加 `verticalScroll`。
- 播放區高度上限改用 `BoxWithConstraints` 計算寬度（取 maxWidth 與 55% 高度×16/9 的較小值），因 aspectRatio 搭配 heightIn 行為不穩。
- ClipsScreen／TrainingScreen／OfflineScreen 檢查後無裁切疑慮，未修改。
