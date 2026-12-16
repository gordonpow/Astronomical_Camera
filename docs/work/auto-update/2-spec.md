# 規格：APP 內自動更新

需求：[1-requirements.md](1-requirements.md)（使用者 2026-12-16 確認）

路徑相對 `app/src/main/java/com/gordonpow/meteorcam/`。不新增第三方相依套件；HTTP 用 `HttpURLConnection`，JSON 用專案已有的 kotlinx.serialization。

## 1. 純函式（`update/UpdateLogic.kt`，JVM 可測）

```kotlin
data class ReleaseInfo(val version: String, val tag: String, val name: String, val body: String,
                       val htmlUrl: String, val apkName: String, val apkUrl: String, val apkSize: Long)

/** 解析 GitHub releases/latest JSON：取 tag_name、name、body、html_url，
 *  assets 中第一個名稱以 .apk 結尾（不分大小寫）者；沒有 apk、draft 或 prerelease 為 true 時回傳 null。 */
fun parseRelease(json: String): ReleaseInfo?

/** 語意化版本比較，忽略開頭的 v/V；數字逐段比較（缺段視為 0）；有 -後綴（預發行）者小於同號無後綴；
 *  後綴之間以字串比較；無法解析的段落視為 0。回傳負、0、正。 */
fun compareVersions(a: String, b: String): Int

enum class PromptDecision { SHOW, NONE }
fun shouldPrompt(release: ReleaseInfo?, currentVersion: String, skippedVersion: String,
                 snoozedVersion: String?, detecting: Boolean, manual: Boolean): PromptDecision
```
- `release == null` 或不比目前新 → NONE。
- `manual`（立即檢查）→ SHOW（忽略略過與稍後；偵測中也顯示，因為是使用者主動）。
- 自動：`detecting` → NONE；`release.version == skippedVersion` → NONE；`== snoozedVersion` → NONE；否則 SHOW。

```kotlin
/** 403/429 時的暫停截止時間（毫秒）：有 X-RateLimit-Reset（epoch 秒）用它；有 Retry-After（秒）用 now + 它；
 *  都沒有用 now + 15 分鐘。截止時間最多 now + 1 小時。 */
fun rateLimitPauseUntil(resetEpochSec: Long?, retryAfterSec: Long?, nowMillis: Long): Long
```

## 2. 檢查（`update/UpdateChecker.kt`）

```kotlin
sealed interface CheckResult {
    data class Ok(val release: ReleaseInfo?) : CheckResult   // null = 最新正式版沒有 apk
    data object NotModified : CheckResult
    data class RateLimited(val untilMillis: Long) : CheckResult
    data class Failed(val message: String) : CheckResult      // 繁中
}
class UpdateChecker { suspend fun check(etag: String?): Pair<CheckResult, String?> }  // 第二個值為新 ETag
```
- `GET https://api.github.com/repos/gordonpow/Astronomical_Camera/releases/latest`，標頭 `Accept: application/vnd.github+json`、`User-Agent: MeteorCam-updater`、有 etag 時 `If-None-Match`。連線與讀取逾時各 10 秒。`Dispatchers.IO`。
- 200 → `Ok(parseRelease(body))`；304 → `NotModified`；404 → `Ok(null)`（還沒有正式版）；403/429 → `RateLimited`；其他 → `Failed("伺服器回應 <code>")`；`IOException` → `Failed("無法連線：<訊息>")`。

## 3. 管理（`update/UpdateManager.kt`，`MeteorApp.updateManager`）

```kotlin
data class UpdateUiState(
    val lastCheckMillis: Long = 0, val lastError: String? = null, val checking: Boolean = false,
    val prompt: ReleaseInfo? = null,          // 不為 null 時顯示對話框
    val manualResult: String? = null,         // 「已是最新版本」或失敗原因（設定頁顯示）
    val download: DownloadState = DownloadState.Idle,
)
sealed interface DownloadState { Idle; data class Running(val progress: Float); data class Ready(val file: File, val release: ReleaseInfo);
                                 data class Failed(val message: String) }
```
- 程序層級 `CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)`，`MutableStateFlow`，一律 `update {}`。
- 記憶體內保存：`etag`、`cachedRelease`（304 時沿用）、`pausedUntil`、`snoozedVersion`（本次程序有效）。
- `fun runForegroundLoop(): suspend` — 由 `MainActivity` 在 `lifecycleScope.launch { repeatOnLifecycle(STARTED) { updateManager.foregroundLoop() } }` 呼叫：迴圈 `{ if (settings.autoUpdateCheck) autoCheck(); delay(60_000) }`。因此開啟時立即檢查一次，前景每 60 秒一次，進背景自動停止。
- `autoCheck()`：`now < pausedUntil` 直接跳過；呼叫 checker；更新 `lastCheckMillis`；`Failed` → `lastError`（不跳出）；`RateLimited` → `pausedUntil`；成功清 `lastError`，以 `shouldPrompt(manual=false, detecting = engine.status.mode in DETECTING/RECONNECTING)` 決定是否設定 `prompt`。
- 引擎從偵測回到非偵測時（監聽 `engine.status`），若 `cachedRelease` 有新版且符合自動提醒規則 → 設定 `prompt`（AC-3）。
- `manualCheck()`：忽略 `pausedUntil` 以外的限制（暫停中顯示「檢查太頻繁，請於 HH:mm 後再試」）；結果寫 `manualResult` 或 `prompt`。
- `snooze()`：`snoozedVersion = prompt.version`，清 `prompt`。`skip()`：寫入設定 `skippedVersion`，清 `prompt`。
- `startDownload()`：清 `prompt`，`Running(0f)`；下載到 `cacheDir/updates/MeteorCam-<version>.apk`（先寫 `.part` 再改名），`HttpURLConnection`（`instanceFollowRedirects = true`，GitHub 會轉址到 https 的物件儲存），每 64 KB 更新進度（`contentLength` 未知時用 `apkSize`）；可 `cancelDownload()`（取消並刪除 `.part`）。完成後檔案大小 ≠ `apkSize` → `Failed("檔案大小不符，已刪除")`。開始下載前刪掉 `cacheDir/updates` 內其他舊檔。
- `Ready` 之後由 UI 呼叫 `install(activity)`（見 §4）。

## 4. 安裝（`update/ApkInstaller.kt`）

- 簽章預檢：`packageManager.getPackageArchiveInfo(path, GET_SIGNING_CERTIFICATES)` 的簽章與已安裝 APP 的 `signingInfo` 比對（API 28+，minSdk 29 直接用）。不同 → 回傳 `SignatureMismatch`，UI 顯示「新版的簽章與目前安裝的不同，無法直接更新。請先解除安裝目前版本，再安裝新版（片段檔案不受影響）。」並提供「開啟下載頁」按鈕（`htmlUrl`）。讀不到簽章時不阻擋。
- `packageManager.canRequestPackageInstalls()` 為 false → 回傳 `NeedPermission`；UI 顯示說明對話框，按「前往設定」開 `Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES`（`package:<pkg>`）；`MainActivity` `ON_RESUME` 且狀態為 Ready 且已允許時自動再呼叫 `install`。
- 安裝：`FileProvider`（`androidx.core.content.FileProvider`，authority `${applicationId}.updates`，`res/xml/update_paths.xml` 只開放 `cache-path name="updates" path="updates/"`），`Intent(ACTION_VIEW)`，data 為 content uri、type `application/vnd.android.package-archive`，`FLAG_GRANT_READ_URI_PERMISSION | FLAG_ACTIVITY_NEW_TASK`。

## 5. 設定與介面

- `AppSettings` 新增 `autoUpdateCheck: Boolean = true`、`skippedVersion: String = ""`；`SettingsRepository` 對應鍵。
- `ui/UpdateDialog.kt`（`AppRoot` 內，觀察 `updateManager.state`）：
  - `prompt != null`：標題「有新版本 v<version>」，內文為 body（`verticalScroll`，最多 1000 字，超過加「…」）＋「目前版本 <current>」；按鈕「更新」「稍後」「略過此版本」。
  - `download is Running`：不可點外關閉的對話框，進度條＋百分比＋「取消」。
  - `Ready`：呼叫 `install`；`NeedPermission`／`SignatureMismatch` 顯示上述對話框。
  - `Failed`：顯示原因＋「關閉」。
- 設定頁新增「更新」區塊：目前版本、上次檢查時間（`yyyy-MM-dd HH:mm`，從未檢查顯示「尚未檢查」）、`lastError`（「上次檢查失敗：…」）、「立即檢查」按鈕（`checking` 時停用並顯示「檢查中…」）、`manualResult`、「自動檢查更新」開關。
- `AndroidManifest.xml`：`INTERNET`、`REQUEST_INSTALL_PACKAGES`、`<provider>`。
- 目前版本：`packageManager.getPackageInfo(packageName, 0).versionName`。

## 6. 正式簽章（AC-7）

- Opus 用 JDK 的 `keytool` 建立 `C:\Users\lab\.meteorcam\meteorcam-release.jks`（RSA 4096、有效 10000 天、alias `meteorcam`、DN `CN=MeteorCam`），隨機密碼寫在同資料夾的 `keystore.properties`（`storeFile`、`storePassword`、`keyAlias`、`keyPassword`）。repo 內不放任何金鑰資訊。
- `~/.gradle/gradle.properties` 加 `meteorcam.keystoreProperties=C:/Users/lab/.meteorcam/keystore.properties`（使用者層級，不在 repo）。
- `app/build.gradle.kts`：讀 `providers.gradleProperty("meteorcam.keystoreProperties")`；檔案存在 → 建立 `signingConfigs.release` 並給 `buildTypes.release` 使用；否則 `logger.warn("未設定 release 金鑰，release 建置不簽章")`。
- `docs/RELEASING.md`：版本號規則（`versionCode` 每次 +1、`versionName` 語意化）、`./gradlew assembleRelease`、APK 檔名 `MeteorCam-v<版本>.apk`、建立 GitHub 正式版（tag `v<版本>`、附 APK）、金鑰備份提醒（遺失就無法再發布可覆蓋安裝的版本）。

## 7. 任務

| ID | 內容 | 相依 |
|---|---|---|
| T-1 | §1＋JVM 測試 `UpdateLogicTest` | — |
| T-2 | §2、§3、§4、§5 | T-1 |
| T-3 | §6 建立金鑰（Opus）＋ build.gradle、RELEASING.md（子代理） | — |
| T-4 | 完整建置（含 `assembleRelease` 驗證簽章：`apksigner verify --print-certs`） | 全部 |

發布 v0.2.0（AC-8）在三項功能都完成且使用者同意後另外執行。

## 8. 驗證

| AC | 方式 |
|---|---|
| AC-9 | `UpdateLogicTest`：版本比較（需求列的 4 例＋相等＋缺段）、`parseRelease`（有 apk、無 apk、prerelease、大小寫 .APK）、`shouldPrompt`（略過、稍後、偵測中、手動、非新版）、`rateLimitPauseUntil`（三種來源與 1 小時上限） |
| AC-7 | `assembleRelease` 後 `apksigner verify --print-certs` 顯示 `CN=MeteorCam` |
| AC-1～AC-6 | 建置通過；功能待使用者測試（v0.2.0 發布後，用 v0.2.0 對 v0.2.1 才能完整驗證） |

## 9. 風險

- 未登入 API 共用 IP 的次數（同一個 Wi-Fi 多支手機）：304 不計次、403 會暫停，最壞情況只是晚一點收到提醒。
- GitHub 轉址到其他網域（https）：`HttpURLConnection` 同協定轉址會跟隨。
- 大檔（約 160 MB）用行動網路下載：對話框顯示檔案大小（`apkSize`，MB），由使用者決定。

## 審查紀錄

2026-12-16，全新 Sonnet 子代理審查。以下修正優先於正文，衝突時以本節為準。

1. **採用：簽章比對**
   - 已安裝的 APP 與 APK 都用 `GET_SIGNING_CERTIFICATES` 讀取簽章。
   - 單一簽署者時取 `signingCertificateHistory`，多簽署者時取 `apkContentsSigners`。
   - 比較憑證的 SHA-256 集合：有交集就視為相同；讀不到簽章時不阻擋。
2. **採用：下載完整性**
   - `ReleaseInfo` 新增 `apkSha256: String?`，從 asset 的 `digest`（`sha256:<hex>`）取得。
   - 有值時，下載完驗證 SHA-256，不符就刪檔，並顯示「檔案驗證失敗，已刪除」。
   - 沒有值時只驗證檔案大小。
3. **採用：轉址**
   - `apkUrl` 必須以 `https://github.com/gordonpow/Astronomical_Camera/releases/download/` 開頭，否則拒絕下載。
   - 自行處理轉址：`instanceFollowRedirects = false`，最多 5 次，每次轉址都必須是 `https://`。
   - 連線與讀取逾時各 15 秒。
4. **採用：下載執行緒與中斷**
   - 下載的讀寫在 `Dispatchers.IO`。
   - 程序被結束時下載就中斷（AC-4 補充：進背景不保證繼續，中斷即視為失敗）。
   - `UpdateManager` 建立時，清除 `cacheDir/updates` 內的 `.part` 檔。
5. **採用：避免重複開啟安裝畫面**
   - 新增 `DownloadState.Installing(file, release)`。開啟安裝畫面後改成 Installing，`ON_RESUME` 不再自動安裝。
   - 只有「前往設定」返回時，才自動繼續安裝一次（用旗標 `resumeInstallAfterPermission`）。
   - Installing 狀態下，對話框顯示「重新安裝」與「關閉」。
6. **採用：FileProvider**
   - 用 `setDataAndType`；捕捉 `ActivityNotFoundException`。
   - provider 設 `android:exported="false"`、`android:grantUriPermissions="true"`，`meta-data` 指向 `@xml/update_paths`。
   - 安裝前確認 `file.exists()`，不存在時視為失敗，請使用者重新下載。
7. **採用：快取**
   - `etag` 與 `cachedRelease` 放在同一個 data class 一起更新。
   - 404 時兩者都清空。
8. **採用**：`rateLimitPauseUntil` 加下限 `now + 60 秒`，並補測試。
9. **採用：手動檢查**
   - 不受 `autoUpdateCheck` 影響。
   - 暫停期間不發請求，顯示「檢查太頻繁，請於 HH:mm 後再試」。
   - `autoCheck` 與 `manualCheck` 共用 `Mutex`，`checking` 狀態在鎖內設定。
10. **註明**：引擎從 DETECTING／RECONNECTING 變成 IDLE、PREVIEW 或 ERROR 時都視為結束偵測，可以提醒。
11. **註明**：版本比較不支援 build metadata（`+` 之後忽略）。預發行後綴依 `.` 分段，數字段以數值比較，其餘以字串比較。`skippedVersion` 與 `snoozedVersion` 都存去掉 `v` 的正規化版本。
12. **採用**：
    - Gradle 用 `.orNull`，以 `file()` 處理路徑。
    - `signingConfigs` 寫在 `buildTypes` 之前。
    - RELEASING.md 註明：沒有金鑰時輸出的是 `app-release-unsigned.apk`。
    - RELEASING.md 提醒：金鑰資料夾不要放進會公開同步的雲端資料夾。
13. **採用**：名稱統一為 `foregroundLoop()`。
14. **採用：其他邊界情況**
    - 解析時 `body` 可為 null（視為空字串），使用 `ignoreUnknownKeys`。
    - 寫入時的 `IOException`（包含空間不足）轉成 `Failed`。
    - 取消下載後回到 Idle，不顯示失敗。
    - 下載進度只在整數百分比改變時更新。
    - 說明文字截斷時避免切斷 surrogate pair。

## 實作偏差

1. `UpdateUiState` 新增 `installIssue: InstallCheck?`（NEED_PERMISSION／SIGNATURE_MISMATCH），供對話框判斷；`ApkInstaller.check` 先檢查簽章、再檢查「安裝不明應用程式」權限。
2. `UpdateLogic.kt` 另加 `normalizeVersion` 與 `truncateBody`（surrogate 安全），並測試。
3. `SettingsScreen` 簽章不變，更新區塊內部由 `LocalContext` 取得 `MeteorApp.updateManager`；時間格式用 `LocalLocale`（lint NonObservableLocale）。
4. `build.gradle.kts` 開頭加 `import java.util.Properties`（`android {}` 區塊內的 `java` 會被擴充功能遮蔽）。
5. 速率限制或失敗時，手動檢查也會把原因寫入 `lastError`；RateLimited 時 `lastError` 為「檢查太頻繁，請於 HH:mm 後再試」。
6. 下載取消時除了 `cancel()` 也呼叫 `HttpURLConnection.disconnect()`，避免卡在阻塞讀取。
7. 提醒對話框的「稍後」「略過此版本」按鈕垂直排列（空間較小時避免擠壓）；點外面關閉等同「稍後」。
8. RELEASING.md 的改名步驟（APK 改成 `MeteorCam-v<版本>.apk`）為手動步驟，Gradle 未自動改名。
