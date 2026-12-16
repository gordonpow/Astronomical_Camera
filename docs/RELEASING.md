# 發布步驟

## 一次性設定：release 金鑰

- 金鑰檔放在 repo 以外（目前為 `C:\Users\lab\.meteorcam\meteorcam-release.jks`），設定檔 `keystore.properties` 在同一資料夾，鍵為 `storeFile`、`storePassword`、`keyAlias`、`keyPassword`。
- 使用者層級的 `~/.gradle/gradle.properties` 加一行（不要放進 repo）：
  `meteorcam.keystoreProperties=C:/Users/lab/.meteorcam/keystore.properties`
- 沒有設定金鑰時，`./gradlew assembleRelease` 仍可建置，但只輸出未簽章的 `app-release-unsigned.apk`，並印出警告「未設定 release 金鑰，release 建置不簽章」。未簽章的 APK 不能安裝，也不能用來發布。
- **備份金鑰與密碼**：金鑰遺失就無法再發布可覆蓋安裝的版本，使用者只能解除安裝後重裝。請備份到安全的離線位置。金鑰資料夾不要放進會公開同步的雲端資料夾。

## 每次發布

1. 修改 `app/build.gradle.kts`：
   - `versionCode` 每次發布加 1。
   - `versionName` 用語意化版本（例如 `0.2.0`）。自動更新依這個值比較新舊。
2. 建置並確認簽章：
   ```
   ./gradlew testDebugUnitTest lintDebug assembleRelease
   apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk
   ```
   輸出應含 `CN=MeteorCam`。
3. 把 APK 改名為 `MeteorCam-v<版本>.apk`（例如 `MeteorCam-v0.2.0.apk`）。
4. 建立 GitHub 正式版（不是預發行、不是草稿）：
   - tag：`v<版本>`，例如 `v0.2.0`。
   - 說明：寫更新內容，APP 會在更新對話框顯示前 1,000 字。
   - 附上 APK。每個正式版只附一個 `.apk`，APP 取第一個 `.apk`。
5. 用已安裝的舊版（同一把金鑰簽章）確認收到更新提醒並能安裝。

## 注意

- 自動更新只看「最新正式版」；預發行與草稿不會被偵測到。
- 簽章不同（例如舊的 debug 版）無法直接覆蓋安裝，需先解除安裝。
