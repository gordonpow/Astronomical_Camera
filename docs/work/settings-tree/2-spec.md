# 規格：設定頁改為樹狀分層選單

對應需求：[1-requirements.md](1-requirements.md)

## 設計

### 分類與狀態

- `SettingsScreen.kt` 新增 `private enum class SettingsCategory(@StringRes val title: Int) { CAMERA, RECORDING, DETECTION, UPDATE, MODEL, OTHER }`。
- 目前分類：`var category by rememberSaveable { mutableStateOf(SettingsCategory.CAMERA.name) }`（永遠非 null）；直向是否在子頁：`var inDetail by rememberSaveable { mutableStateOf(false) }`。`rememberSaveable` 讓轉向與切換分頁（`NavHost` 已用 `saveState`／`restoreState`）後保留（AC-5、AC-6）。
- 點分類：直向設 `category` 並 `inDetail = true`；橫向只設 `category`。返回按鈕與返回鍵只把 `inDetail` 設回 false。
- `val landscape = LocalConfiguration.current.orientation == ORIENTATION_LANDSCAPE`。

### 版面

- **直向**：
  - `!inDetail`：分類清單（`Column` + `verticalScroll`）。
  - `inDetail`：子頁。頂端列：返回按鈕＋分類標題；下方為該分類內容（`verticalScroll`）。`BackHandler(enabled = !landscape && inDetail) { inDetail = false }`（`androidx.activity.compose.BackHandler`，專案已有 activity-compose）。
- **橫向**：`Row`：左欄寬 240 dp 分類清單（目前分類以 `MaterialTheme.colorScheme.secondaryContainer` 背景反白）；右欄 `weight(1f)` 顯示 `category` 的內容（`verticalScroll`），右欄頂端只顯示分類標題，不顯示返回按鈕；橫向不啟用 `BackHandler`。
- 返回按鈕：專案沒有圖示套件，不新增相依。用 `TextButton` 顯示「‹ 返回」（字串 `settings_back`）。
- 外層 `Scaffold`（含 `SnackbarHost`）與匯入模型的 `importLauncher`、授權對話框 `showLicense` 維持在 `SettingsScreen` 頂層，不隨子頁切換而重建（AC-7）。

### 分類清單的列

`SettingsCategoryRow(title, summary, showBadge, selected, onClick)`：`Row`（可點擊、`padding(horizontal = 16.dp, vertical = 12.dp)`）：

- 左：`Column(weight 1f)`：標題（`titleMedium`）＋摘要（`bodySmall`、`secondary` 色、`maxLines = 1`、`TextOverflow.Ellipsis`）。
- 右：`showBadge` 時 `Badge()`，再加「›」文字。
- 列之間 `HorizontalDivider`。

摘要：

| 分類 | 標題字串 | 摘要 |
|---|---|---|
| CAMERA | `settings_cat_camera`「相機」 | 既有 `pro_summary`；把 `CameraSection` 中組字串的程式抽成 `@Composable cameraSummary(s): String`，兩處共用 |
| RECORDING | `settings_cat_recording`「錄影與片段」 | 新增 `settings_summary_recording`「分段 %1$d 分鐘｜前 %2$d 秒／後 %3$d 秒」 |
| DETECTION | `settings_cat_detection`「偵測」 | 新增 `settings_summary_detection`「分析寬度 %1$d｜AI 門檻 %2$.2f」（依 `AppSettings` 實際型別調整格式） |
| UPDATE | `settings_cat_update`「更新」 | `st.target ?: st.available` 不為 null 時 `update_available_title`（「有新版本 v%1$s」），否則 `update_settings_current`（「目前版本：%1$s」） |
| MODEL | `settings_cat_model`「AI 模型」 | 既有 `model_loaded`／`model_missing` |
| OTHER | `settings_cat_other`「其他」 | 新增 `settings_summary_other`「開發者模式：%1$s」，值用既有 `pro_on`／`pro_off` |

摘要所需狀態都在 `SettingsScreen` 頂層收集後傳入：`settings`、`status`（已有）、`updateManager.state`（`(context.applicationContext as MeteorApp).updateManager`）。

更新列的紅點：與導覽列（`MainActivity.kt` 的 `showUpdateBadge`）相同條件 `shouldShowBadge(st.available, manager.currentVersion, settings.skippedVersion, needsAction = st.installIssue != null || st.download is DownloadState.Failed)`（AC-4）。

### 各分類內容（搬移既有程式，不改行為）

- CAMERA：`CameraSection(settings, caps)`。
- RECORDING：`RecordingSection(settings, ::update)`。
- DETECTION：`DetectionSection(settings, ::update)`。
- UPDATE：`UpdateSection(...)`（已含 `UpdatePanel`）。子頁已有分類標題，移除 `UpdateSection` 內重複的「更新」區塊標題與其紅點（紅點改由分類列顯示）。`UpdatePanel` 卡片內「有新版本」旁的紅點保留（屬 update-badge AC-3）。
- MODEL：把目前 `SettingsScreen` 中「AI 模型」標題之後到「匯入模型」按鈕的程式抽成 `ModelSection(status, onImport)`；子頁已有標題，移除重複的 `settings_model_section` 標題。
- OTHER：收集訓練資料、開發者模式兩個 `SwitchRow`，加上授權按鈕；以 `onShowLicense: () -> Unit` 回呼設 `showLicense = true`。
- 各 Section 原本 `padding(top = 16.dp)` 的區塊標題若與子頁標題重複就移除；其餘排版不變。

### 字串（`res/values/strings.xml`）

新增：`settings_cat_camera`、`settings_cat_recording`、`settings_cat_detection`、`settings_cat_update`、`settings_cat_model`、`settings_cat_other`、`settings_summary_recording`、`settings_summary_detection`、`settings_summary_other`、`settings_back`「‹ 返回」。移除因此不再使用的字串（例如 `update_section_title`、`settings_model_section`），刪除前以 grep 確認。

## 要改的檔案

| 檔案 | 改什麼 |
|---|---|
| `app/src/main/java/com/gordonpow/meteorcam/ui/screens/SettingsScreen.kt` | 分類清單、子頁、橫向雙欄、`ModelSection` |
| `app/src/main/res/values/strings.xml` | 新增與移除字串 |

不改 `MainActivity.kt`（橫版導覽另由 `docs/work/landscape/` 處理）。

## 任務

- **T-1**：`SettingsScreen.kt`＋`strings.xml`，交給 Sonnet 子代理。

## 驗證對應

| AC | 驗證方式 |
|---|---|
| AC-1、AC-3 | 程式碼檢查：六個分類、每個既有設定項都在某分類內（逐項對照舊版 `SettingsScreen`） |
| AC-2 | 程式碼檢查 `BackHandler` 與返回按鈕；實機待使用者測試（直向：進子頁→返回按鈕、進子頁→系統返回鍵） |
| AC-4 | 程式碼檢查紅點條件與導覽列一致 |
| AC-5、AC-6 | 程式碼檢查 `rememberSaveable` 與橫向分支；實機待使用者測試（直向子頁→轉橫→轉直；子頁→切到片段分頁→切回） |
| AC-7 | `Scaffold`／`importLauncher` 留在頂層 |
| 全部 | `./gradlew testDebugUnitTest lintDebug` 通過、lint 0 Error |

## 邊界情況與風險

- **直向子頁轉成橫向**：右欄顯示 `category`。**橫向轉回直向**：依 `inDetail` 顯示清單或子頁（橫向點分類不改 `inDetail`）。
- **橫向寬度**：左側導覽欄（約 80 dp，見 `docs/work/landscape/`）＋分類欄 240 dp，手機橫向寬約 700～900 dp，右欄仍有 380 dp 以上。
- **下載中**：`available` 未清除且未略過，紅點維持，屬預期。
- **開發者模式關閉後**：導覽列移除訓練資料、離線分頁（既有行為），設定頁停在「其他」子頁不受影響。
- **回退**：只動兩個檔案，還原即可。

## 審查紀錄

規格審查（Haiku 子代理，2026-12-17）：
- 採用：狀態改為非 null 的 `category`＋`inDetail`；AC-2 寫明橫向返回鍵行為；更新摘要用 `target ?: available`；AC-4 寫明紅點消失時機與條件來源；驗證補手動測試步驟；摘要狀態在頂層收集、相機摘要抽共用函式；註明橫向寬度與 landscape 的依賴；OTHER 需 `onShowLicense` 回呼。
- 不採用：移除 `UpdatePanel` 卡片內紅點。理由：那是 update-badge AC-3 的要求；直向時列與卡片不會同時出現，橫向同時出現仍一致。

## 實作偏差

無實質偏差。補充：`ModelSection` 參數型別直接用完整名稱 `com.gordonpow.meteorcam.engine.EngineStatus`；分類清單與子頁以 lambda 形式在 `SettingsScreen` 內共用；分類標題用 `titleLarge`。
