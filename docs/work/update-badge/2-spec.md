# 規格：更新提醒改為紅點引導

對應需求：[1-requirements.md](1-requirements.md)

## 設計

### 狀態（`UpdateManager`）

- `UpdateUiState.prompt` 改名為 `available: ReleaseInfo?`：**快取的最新版比目前版本新**就設定（不看略過、不看偵測中、不看是否下載中）；否則為 null。每次檢查成功（`Ok`、`NotModified`）後重新計算。
- 新增 `target: ReleaseInfo?`：`startDownload()` 時存入當時的 `available`，`dismissDownload()` 時清為 null。下載、安裝相關畫面（標題版本、開啟下載頁）一律用 `target`，避免下載中 `available` 換成更新的版本或變成 null 時對不上。
- 紅點不另開 `StateFlow`：在 Compose 中以 `shouldShowBadge(st.available, manager.currentVersion, settings.skippedVersion, needsAction = st.installIssue != null || st.download is DownloadState.Failed)` 計算（導覽列與設定頁共用同一個呼叫方式）。
- `skip()`：以 `available` 的版本寫入 `skippedVersion`，不清除 `available`（卡片保留，AC-4）。
- `startDownload()`：以 `available` 為來源並存入 `target`；開始下載時不清除 `available`。
- 移除：`snoozedVersion`、`snooze()`、`dismissPrompt()`、`maybePromptFromCache()`、`init` 中監聽 `engine.status` 的協程、`isDetecting()`。`engine` 參數不再使用，從建構子移除（`MeteorApp.kt:43` 同步修改），並移除 `EngineMode`／`MeteorEngine` import。
- `evaluate(manual)`：
  - `available = cache.release?.takeIf { isNewer(it.version, currentVersion) }`
  - `manual && available == null` → `manualResult = "已是最新版本"`。
  - `available != null`（不論手動或自動）→ `manualResult = null`，避免「已是最新版本」與新版卡片同時出現。

### 判斷邏輯（`UpdateLogic.kt`）

- 移除 `PromptDecision`、`shouldPrompt`。
- 新增：
  - `fun isNewer(version: String, currentVersion: String): Boolean = compareVersions(version, currentVersion) > 0`
  - `fun shouldShowBadge(available: ReleaseInfo?, currentVersion: String, skippedVersion: String, needsAction: Boolean = false): Boolean`：`needsAction || (available != null && isNewer(available.version, currentVersion) && normalizeVersion(available.version) != normalizeVersion(skippedVersion))`。`needsAction` 為「需要權限／簽章不同／失敗」：使用者按更新後切到其他分頁，下載完成才發生這些狀況時，以紅點引導回設定頁（即使該版本已略過）。`skippedVersion` 為空字串時不視為略過（`normalizeVersion("")` 不等於任何有效版本，實作時確認）。

### 畫面

- **刪除** `ui/UpdateDialog.kt`。新增 `ui/UpdatePanel.kt`：
  - `@Composable fun UpdateAutoInstall(manager: UpdateManager)`：只保留「`download is DownloadState.Ready` 時 `LaunchedEffect(download.file.path) { manager.install(context) }`」。放在 `AppRoot`（取代 `UpdateDialog` 呼叫），讓使用者下載中切到其他分頁也會自動開啟安裝畫面。
  - `@Composable fun UpdatePanel(manager: UpdateManager, skippedVersion: String)`：`available != null || download !is Idle || installIssue != null` 時顯示（`release = target ?: available`，標題與說明都用它），用 `OutlinedCard`（或 `Card`）包住：
    1. 標題列：`Text("有新版本 vX")`（`titleSmall`）＋未略過時右側紅點（`Badge()`，Material3 小紅點）。
    2. 下載大小（`update_download_size`）。已略過時加一行 `update_skipped_note`「已略過此版本，不再顯示紅點」（`bodySmall`、`secondary` 色）。
    3. 版本說明：`truncateBody(release.body)`，`Modifier.heightIn(max = 200.dp).verticalScroll(...)`。
    4. 依狀態顯示的操作區（`download` 優先，`installIssue` 不為 null 時優先於 `download`）：

| 狀態 | 文字 | 按鈕 |
|---|---|---|
| `installIssue == NEED_PERMISSION` | `update_permission_text` | 前往設定（`openPermissionSettings`）、取消（`dismissDownload`） |
| `installIssue == SIGNATURE_MISMATCH` | `update_signature_text` | 開啟下載頁（`openPage(target ?: available)`）、關閉（`dismissDownload`） |
| `Idle`（此時 `available != null`） | — | 更新（`startDownload`）、略過此版本（`skip`，已略過時不顯示） |
| `Running` | `update_downloading`＋`LinearProgressIndicator`＋百分比 | 取消（`cancelDownload`） |
| `Ready` | `update_preparing`「準備安裝…」（自動安裝由 `UpdateAutoInstall` 觸發） | 取消（`dismissDownload`），避免權限流程中斷後卡住 |
| `Installing` | `update_installing_text` | 重新安裝（`install`）、關閉（`dismissDownload`） |
| `Failed` | `update_failed_title`：`message`（`error` 色） | 關閉（`dismissDownload`） |

  - `openPage` 從 `UpdateDialog.kt` 搬過來（僅接受 `https://` 網址）。
- **`SettingsScreen.UpdateSection`**：在「目前版本」上方插入 `UpdatePanel(manager, skippedVersion)`；`UpdateSection` 新增參數 `skippedVersion: String`（呼叫端傳 `settings.skippedVersion`）。區塊標題「更新」旁，紅點條件成立時也顯示 `Badge()`。
- **`MainActivity.AppRoot`**：`UpdateDialog(...)` 改為 `UpdateAutoInstall(app.updateManager)`；收集 `app.updateManager.state`，以 `shouldShowBadge(...)` 計算紅點；`settings` 分頁的 `label` 改為 `BadgedBox(badge = { if (showBadge) Badge() }) { Text(...) }`，其他分頁不變（`icon = {}` 不變）。

### 字串（`res/values/strings.xml`）

- 新增：`update_skipped_note`「已略過此版本，不再顯示紅點」、`update_preparing`「準備安裝…」。
- 移除不再使用：`update_action_later`、`update_current_version`、`update_installing_title`、`update_permission_title`、`update_signature_title`（實作時以 grep 確認無其他使用者再刪；仍有使用就保留）。
- `update_failed_title`「更新失敗」保留，作為失敗文字前綴。

## 要改的檔案

| 檔案 | 改什麼 |
|---|---|
| `app/src/main/java/com/gordonpow/meteorcam/update/UpdateLogic.kt` | 移除 `PromptDecision`／`shouldPrompt`，新增 `isNewer`、`shouldShowBadge` |
| `app/src/main/java/com/gordonpow/meteorcam/update/UpdateManager.kt` | `prompt`→`available`、新增 `target`、移除稍後與偵測監聽、建構子去掉 `engine` |
| `app/src/main/java/com/gordonpow/meteorcam/MeteorApp.kt` | 建構 `UpdateManager` 不傳 `engine` |
| `app/src/main/java/com/gordonpow/meteorcam/ui/UpdateDialog.kt` | 刪除 |
| `app/src/main/java/com/gordonpow/meteorcam/ui/UpdatePanel.kt` | 新增 `UpdateAutoInstall`、`UpdatePanel`、`openPage` |
| `app/src/main/java/com/gordonpow/meteorcam/ui/screens/SettingsScreen.kt` | `UpdateSection` 嵌入 `UpdatePanel`、標題紅點 |
| `app/src/main/java/com/gordonpow/meteorcam/ui/MainActivity.kt` | `UpdateAutoInstall`、設定分頁紅點 |
| `app/src/main/res/values/strings.xml` | 新增／移除字串 |
| `app/src/test/java/com/gordonpow/meteorcam/update/UpdateLogicTest.kt` | `prompt_*` 測試改為 `isNewer`／`shouldShowBadge` 測試 |

## 任務

- **T-1**（無相依）：`UpdateLogic.kt`＋`UpdateLogicTest.kt`。測試涵蓋：較新→true、相同或較舊→false、null→false、略過同版（含 `v` 前綴）→false、略過舊版但有更新版→true、`skippedVersion` 空字串→true、`needsAction=true` 時即使 `available` 為 null 或已略過也→true。
- **T-2**（依 T-1）：`UpdateManager.kt`、`MeteorApp.kt`。
- **T-3**（依 T-2）：`UpdatePanel.kt`、刪 `UpdateDialog.kt`、`SettingsScreen.kt`、`MainActivity.kt`、`strings.xml`。

工作量不大，T-1～T-3 交給同一個 Sonnet 子代理依序完成。

## 驗證對應

| AC | 驗證方式 |
|---|---|
| AC-1 | 程式碼檢查：全專案 grep `UpdateDialog\|snooze\|dismissPrompt\|\.prompt\b\|shouldPrompt` 無殘留；`ui/UpdatePanel.kt` 無 `AlertDialog`；`UpdateManager(` 只在 `MeteorApp.kt` 建構 |
| AC-2、AC-4 | 單元測試 `shouldShowBadge`；`badge` 與偵測狀態無關（程式碼檢查）；實機待使用者測試 |
| AC-3、AC-5、AC-6 | 程式碼檢查狀態表每列都有對應分支；實機待使用者測試 |
| AC-7 | 程式碼檢查 `evaluate`；實機待使用者測試 |
| AC-8 | 單元測試 `isNewer` 相同版本→false |
| 全部 | `./gradlew testDebugUnitTest lintDebug assembleRelease` 通過、lint 0 Error |

## 邊界情況與風險

- **下載中又檢查到更新的版本，或 release 被撤下（`available` 變 null）**：下載畫面用 `target`，面板顯示條件含下載／安裝狀態，仍可看到進度與關閉按鈕。
- **關閉「自動檢查更新」**：`cache` 只在記憶體，重開 APP 後不會出現紅點，直到手動檢查。屬預期。
- **暗色模式**：底部導覽列隱藏，紅點一併隱藏，屬預期。
- **已略過後手動檢查**：卡片顯示、無紅點、「略過此版本」按鈕隱藏；使用者仍可按「更新」。
- **`Ready` 時離開 APP**：`UpdateAutoInstall` 在 `AppRoot`，回到 APP 重新組合時 `LaunchedEffect` key 不變不會重複觸發；同現行。
- **權限設定返回**：`onActivityResumed` 不變。
- **回退**：還原這次 commit 即可；`skippedVersion` 資料格式不變。

## 審查紀錄

規格審查（Sonnet 子代理，2026-12-17）8 項全部採用：
1. 下載／安裝畫面改用 `target`，面板顯示條件加入下載與安裝狀態。
2. 需要權限、簽章不同、失敗時也顯示紅點（`needsAction`）。
3. 有新版時一律清除 `manualResult`。
4. 不用 `badge` StateFlow，改在 Compose 計算。
5. `Ready` 統一用 `update_preparing` 並加「取消」。
6. 關閉自動檢查時不出現紅點，寫入邊界情況。
7. AC-1 改為全專案 grep，並確認 `UpdateManager` 只有一處建構。
8. 暗色模式隱藏紅點，寫入邊界情況。

## 實作偏差

- 下載被取消（`CancellationException` 分支）回到 `Idle` 時，一併清除 `target`，避免卡片殘留舊的鎖定版本（規格只寫 `dismissDownload` 清除）。
- `evaluate` 改為非 suspend：`skippedVersion` 不再於此讀取（紅點在 Compose 計算）。
- `UpdateDialog.kt` 以 `git rm` 刪除（已暫存刪除，未 commit）。
