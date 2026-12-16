# 規格：相機頁專業模式

需求：[1-requirements.md](1-requirements.md)（使用者 2026-12-16 確認驗收條件）

路徑相對 `app/src/main/java/com/gordonpow/meteorcam/`。

## 1. 設定模型（`settings/AppSettings.kt`、`settings/SettingsRepository.kt`）

移除 `manualExposure`，新增：

| 欄位 | 型別 | 預設 | 範圍 |
|---|---|---|---|
| `shutterAuto` | Boolean | false | — |
| `exposureTimeNs` | Long | **16_666_667**（1/60，原本 1/30） | 既有 1 ms～250 ms |
| `isoAuto` | Boolean | false | — |
| `iso` | Int | 1600 | 既有 |
| `evCompensation` | Float | 0f | -3..3，`validated()` 取最近的 1/3 |
| `wbAuto` | Boolean | true | — |
| `wbKelvin` | Int | 4500 | 2500..10000，取最近的 100 |
| `wbPreset` | Int | 0 | 0 = 不用預設（用色溫）；否則為 `CONTROL_AWB_MODE_*` 值 |
| `focusAuto` | Boolean | false | — |
| `focusDiopters` | Float | 0f（無限遠） | 0..20（實際以手機最小對焦距離夾住） |
| `fps` | Int | 60 | {24, 30, 60}，`validated()` 取最近的 |
| `hdr` | Boolean | false | — |

`SettingsRepository` 遷移：新鍵不存在而舊鍵 `manualExposure` 存在時，`shutterAuto = isoAuto = !manualExposure`。舊使用者的 `exposureTimeNs` 照舊沿用（只有新安裝才是 1/60）。`AppSettingsTest` 更新。

## 2. 純函式（新檔 `camera/CameraMath.kt`，全部 JVM 可測）

- `fun fpsOptions(fixedRanges: List<Pair<Int, Int>>, minFrameDurationsNs: List<Long>): List<Int>`：候選 {24, 30, 60}；保留滿足兩條件的值：有某個範圍 `upper == f`，且所有串流的最小影格時間 ≤ `1e9 / f`。空清單時回傳 `[30]`。
- `fun defaultFps(options: List<Int>, wanted: Int): Int`：`wanted` 在清單內就用它；否則用清單中 ≤ wanted 的最大值；再否則用最小值。
- `fun frameDurationNs(fps: Int, exposureNs: Long): Long = max(exposureNs, 1e9/fps)`；`fun effectiveFps(fps, exposureNs, shutterAuto): Float`：快門 AUTO 時等於 `fps`；否則 `1e9 / frameDurationNs(...)`。
- `val SHUTTER_STOPS_NS: LongArray`：1/8000 到 1/4 秒，以 1/3 級列出：1/8000、1/6400、1/5000、1/4000、1/3200、1/2500、1/2000、1/1600、1/1250、1/1000、1/800、1/640、1/500、1/400、1/320、1/250、1/200、1/160、1/125、1/100、1/80、1/60、1/50、1/40、1/30、1/25、1/20、1/15、1/13、1/10、1/8、1/6、1/5、1/4。`fun shutterStops(range: LongRange?): List<Long>` 以手機範圍與 `AppSettings` 的上下限過濾。
- `val ISO_STOPS`：50、64、80、100、125、160、200、250、320、400、500、640、800、1000、1250、1600、2000、2500、3200、4000、5000、6400、8000、10000、12800、16000、20000、25600。`fun isoStops(range: IntRange?)` 依手機範圍過濾。
- `fun nearestIndex(stops, value): Int`。
- 顯示文字：`fun shutterLabel(ns): String`。≥ 1 秒顯示 `"1s"`；否則顯示 `"1/N"`，N 取四捨五入到 SHUTTER_STOPS 的分母。`fun evLabel(ev)` 顯示 `"+1.3"`、`"0.0"`、`"-0.7"`。`fun focusLabel(d)`：0 時 `"∞"`，否則 `"%.2f m".format(1/d)`。
- `fun kelvinToGains(kelvin: Int): FloatArray`（R, Geven, Godd, B）：用 Tanner Helland 黑體近似算 RGB，增益 = `G/R, 1, 1, G/B`，夾在 0.5～4。
- 軟體自動曝光（只有一項是 AUTO 時）：`fun softwareAeStep(meanLuma: Double, evComp: Float, shutterAuto: Boolean, isoAuto: Boolean, exposureNs: Long, iso: Int, shutterRange: LongRange, isoRange: IntRange, maxShutterNs: Long, maxStepEv: Double): Pair<Long, Int>?`
  - 目標亮度 `target = 46 × 2^evComp`，夾在 8～200。
  - `errEv = log2(target / max(meanLuma, 1))`；`|errEv| < 1/6` 回傳 null。
  - 步長夾在 ±maxStepEv。
  - 優先調 ISO（若 isoAuto），超出範圍的部分再調快門（若 shutterAuto，上限 `maxShutterNs = 1e9/fps`）。結果與目前相同時回傳 null。
  - 預覽時呼叫端用 `maxStepEv = 1.0`，每 300 ms 一次。偵測中改用 `slowAeStep`。
- `fun slowAeStep(...)`：同上，但 `|errEv| ≤ 0.5` 回傳 null，步長固定 1/3 EV（AC-8）。
- 夜空最佳化：`data class NightOptState(val exposureNs: Long, val iso: Int, val iteration: Int)`、`sealed interface NightOptResult { Continue(state); Done(exposureNs, iso); }`、`fun nightOptimizeStep(state, medianLuma: Double, shutterMaxForFps: Long, isoRange: IntRange, shutterRange: LongRange): NightOptResult`：
  - 目標背景中位數 40，可接受 32～50；在範圍內回傳 Done。
  - 先改 ISO：`iso × 40 / max(median, 1)`，夾在範圍內並取最近的 ISO_STOPS。
  - ISO 已到上限仍 < 32：快門 ×1.5，上限 `min(100 ms, 手機上限)`。
  - ISO 已到下限仍 > 50：快門 ÷1.5，下限為手機下限。
  - `iteration ≥ 8`，或參數不再變化時，回傳 Done（使用目前值）。
- `fun medianLuma(gray: ByteArray): Double`：用 256 格直方圖算。
- `fun p010ToY8(src: ByteBuffer, rowStride: Int, width: Int, height: Int, dst: ByteArray)`：P010 Y 平面每像素 2 bytes（little-endian，有效值在高 10 位元），取每像素的高位元組（offset `2x+1`）。

## 3. 相機能力（`camera/CameraCapabilities.kt`）

新增欄位（`equals`/`hashCode` 一併更新）：

- `minFocusDiopters: Float`：`LENS_INFO_MINIMUM_FOCUS_DISTANCE`。
- `awbModes: IntArray`。
- `afModes: IntArray`。
- `manualPostProcessing: Boolean`：`REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING`，且 `AWB_MODE_OFF` 在 `awbModes` 內。
- `evRange: IntRange?`、`evStep: Float`（`CONTROL_AE_COMPENSATION_RANGE`／`STEP`）。
- `fpsOptions: List<Int>`：用 `fpsOptions()`。最小影格時間取 YUV 分析尺寸（`closestSizeIndex` 選 1280×720）、編碼尺寸 1920×1080（`MediaRecorder::class.java` 或 `SurfaceTexture`）、預覽尺寸的 `getOutputMinFrameDuration`。
- `hdr: HdrSupport`：`data class HdrSupport(val available: Boolean, val reason: String?, val standardMixable: Boolean, val p010Sizes: List<Size>)`。
  - `available` 的條件：API ≥ 33、`REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT`、`REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES` 含 `HLG10`、且 `MediaCodecList(REGULAR_CODECS)` 有編碼器支援 `video/hevc` 的 `HEVCProfileMain10`。
  - `reason` 是繁中停用原因：「需要 Android 13 以上」「此手機鏡頭不支援 10 位元 HDR」「此手機沒有 10 位元 HEVC 編碼器」。
  - `standardMixable`：`getProfileCaptureRequestConstraints(HLG10)` 含 `STANDARD`。

讀 API 33 欄位要用 `Build.VERSION.SDK_INT` 判斷，並加上 `@RequiresApi`。

## 4. 相機控制器（`camera/CameraController.kt`）

### 4.1 預覽串流

- 控制器持有一個 `SurfaceTexture(false)`（分離模式，API 26 建構子），整個程序只建一次。尺寸設為與分析串流相同比例的 PRIV 尺寸：優先 1920×1080，其次 1280×720。每次建工作階段前呼叫 `setDefaultBufferSize`，並重建 `Surface(previewTexture)`。
- 對外 `val previewTexture: StateFlow<PreviewTextureInfo?>`，`PreviewTextureInfo(texture, width, height, sensorOrientation)`。工作階段含預覽串流時有值，否則為 null。
- `fun setPreviewAttached(attached: Boolean)`：UI 的 TextureView 接上或離開時呼叫。重複請求**只在 attached 時**加入預覽目標，切換只呼叫 `startRepeating()`，不重建工作階段。原因：沒有消費者時若仍輸出到該 Surface，緩衝區用完會卡住整個請求，連編碼器也會停。

### 4.2 工作階段嘗試順序

`createSession()` 依序嘗試以下組合，直到成功：

1. 依設定（HDR 開啟時用 HDR）、含預覽。
2. 若 HDR：改 SDR、含預覽。`hdrFallback = true`。
3. 不含預覽（目前的 SDR）。`colorPreview = false`。
4. 偵測模式：呼叫 `encoderFallback(EncoderRequest(1280, 720, hdr = false))`，不含預覽。

每個組合先用 `CameraDevice.isSessionConfigurationSupported()` 檢查（API 29 可用）：回傳 false 就跳下一個；丟 `UnsupportedOperationException` 就直接嘗試建立。`onConfigureFailed` 時接著試下一個。

- `encoderFallback` 改為 `(EncoderRequest) -> Surface?`，在步驟 2 也會呼叫，用來重建 SDR H.264 編碼器。
- 對外 `val sessionInfo: StateFlow<SessionInfo>`，`SessionInfo(colorPreview: Boolean, hdrActive: Boolean, hdrFallback: Boolean)`。

### 4.3 HDR 輸出設定（API 33）

- 編碼器的 `OutputConfiguration.setDynamicRangeProfile(HLG10)`，預覽也設為 HLG10。
- 分析串流：`standardMixable` 時維持 `YUV_420_888` 加 `STANDARD`；否則用 `ImageReader` 格式 `YCBCR_P010`（尺寸從 `p010Sizes` 用 `closestSizeIndex` 選 1280×720），profile 設 HLG10。
- `onImageAvailable` 遇到 P010 時，用 `p010ToY8` 轉進重複使用的 `ByteArray`，再包成 `ByteBuffer`、`rowStride = width` 傳出。

### 4.4 請求建構（`startRepeating`）

- **FPS**：
  - 快門與 ISO 都 AUTO：`CONTROL_AE_MODE_ON`、`CONTROL_AE_TARGET_FPS_RANGE = [fps, fps]`（沒有就用 `upper == fps` 的範圍）、`CONTROL_AE_EXPOSURE_COMPENSATION = round(ev / evStep)` 夾在 `evRange`。
  - 其他情況：`AE_MODE_OFF`、`SENSOR_EXPOSURE_TIME`、`SENSOR_SENSITIVITY`，`SENSOR_FRAME_DURATION = frameDurationNs(fps, exposure)`。
  - 沒有手動感光元件時一律 AE ON。
- **AE 鎖**：新增控制器參數 `aeLocked: Boolean`，由引擎設定。只用在「沒有手動感光元件且正在偵測」時，設定 `CONTROL_AE_LOCK = true`。
- **白平衡**：
  - `wbAuto`：`CONTROL_AWB_MODE_AUTO`。
  - `wbPreset != 0` 且在 `awbModes` 內：用該模式。
  - 手動色溫且 `manualPostProcessing`：設定 `AWB_MODE_OFF`、`COLOR_CORRECTION_MODE_TRANSFORM_MATRIX`、`COLOR_CORRECTION_GAINS = kelvinToGains`、`COLOR_CORRECTION_TRANSFORM`。矩陣用最近一次 AWB AUTO 結果的 `COLOR_CORRECTION_TRANSFORM`（在 capture callback 保存）；沒有時用單位矩陣。
  - 其他情況退回 AUTO。
- **對焦**：
  - 定焦：不設定。
  - `focusAuto` 且 `afModes` 含 `CONTINUOUS_VIDEO`：用 `CONTINUOUS_VIDEO`。
  - 其他情況：`AF_MODE_OFF`，`LENS_FOCUS_DISTANCE = focusDiopters` 夾在 `0..minFocusDiopters`。
- 防手震、降噪照舊。
- capture callback 記錄 `CaptureInfo(exposureNs, iso, frameDurationNs)` 與色彩矩陣。

## 5. 編碼器（`encode/VideoEncoder.kt`）

建構子改為 `VideoEncoder(width, height, bitrate, fps, hdr: Boolean, listener)`。

- `hdr = true`：
  - MIME 為 `video/hevc`。
  - `KEY_PROFILE = HEVCProfileMain10`，`KEY_COLOR_STANDARD = COLOR_STANDARD_BT2020`，`KEY_COLOR_TRANSFER = COLOR_TRANSFER_HLG`，`KEY_COLOR_RANGE = COLOR_RANGE_LIMITED`。
  - 位元率 ×1.25，夾在上限內。
- `hdr = false`：與目前相同（H.264）。
- `KEY_FRAME_RATE = fps`。

`ClipWriter` 與 `ClipAssembler` 不需改（它們用編碼器輸出格式）。

## 6. 引擎（`engine/MeteorEngine.kt`、`engine/EngineStatus.kt`）

- **建立編碼器**：`createEncoder(w, h, s, channel, hdr)` 使用 `s.fps` 與 `hdr`。`doStart` 時 `hdr = s.hdr && caps.hdr.available`。HDR 建立失敗時改用 SDR，並設定 `hdrMessage`。
- **套用設定**（`applySettings`）：
  - 相機參數（快門、ISO 與兩者的 AUTO、EV、白平衡三欄、對焦兩欄）有任何改變，就呼叫 `camera.applySettings`。
  - `fps` 或 `hdr` 改變且正在預覽（未偵測）：以新設定重新 `camera.start(PREVIEW…)`。偵測中不套用，下次啟動才生效。
- **偵測中參數改變的保護**（AC-8）：
  - 相機參數在偵測中改變（使用者手動或慢速自動曝光）時，設定 `suppressUntilNs = lastFrameTs + 700 ms`。
  - 在這之前的影格，`processDetection` 一律當作 `globalChange`：線段給空、差分給 0、raw 給 null。
  - 抑制結束後的第一張影格先呼叫 `detector.reset()`。
- **軟體自動曝光**：在 `handleFrame` 中，由 `r.gray` 算平均亮度。
  - **預覽中**：只有一項 AUTO 時，每 300 ms 呼叫 `softwareAeStep(maxStepEv = 1.0)`。有結果就用 `settings.copy(...)` 更新本機設定，並呼叫 `camera.applySettings`。**不寫回 DataStore**，避免一直寫入；畫面上顯示 AUTO 與目前實際值。
  - **偵測開始時**（有手動感光元件）：
    - 兩項都 AUTO：用 `latestCaptureInfo` 的曝光與 ISO 當起點，改成 AE OFF。
    - 之後每 60 秒用 `slowAeStep` 調整 AUTO 的項目，並觸發上面的保護機制。
  - **偵測開始時**（沒有手動感光元件）：`aeLocked = true`。
- **夜空最佳化**：
  - 新增 `fun startNightOptimize()` 與 `fun cancelNightOptimize()`，以及 `val nightOpt: StateFlow<NightOptUi?>`，`NightOptUi(running, progress, message, result: Pair<Long, Int>?)`。
  - 只在預覽中、有手動感光元件時可用，否則不動作。
  - 流程：
    1. 從 `NightOptState(1e9/fps, 800, 0)` 開始，設定手動值。
    2. 等 capture result 的曝光與 ISO 等於請求值後，再等 3 張影格。
    3. 用 `medianLuma(r.gray)` 量背景亮度，呼叫 `nightOptimizeStep`。
  - 總時間上限 10 秒，逾時用目前值。
  - 完成時寫入 DataStore：`shutterAuto = false`、`isoAuto = false`、`exposureTimeNs`、`iso`。
  - 取消時還原開始前的設定。
- **狀態**（`EngineStatus`）新增：
  - `colorPreview`、`hdrActive`、`hdrMessage: String?`。
  - `effectiveFps: Float`：用 `effectiveFps()` 算出。
  - `cameraFps: Float`：由 `frameIntervalMs` 換算。
  - `autoExposureNs: Long?`、`autoIso: Int?`：自動時的實際值，來自 `latestCaptureInfo` 或軟體自動曝光。
- **預覽灰階圖**：`colorPreview` 為 true 時，`publishPreviewIfDue` 不轉 Bitmap，只更新線段。新增 `val overlay: StateFlow<OverlayFrame?>`，`OverlayFrame(segments, analysisWidth, analysisHeight)`。灰階模式維持現狀。
- **片段 JSON**：`CameraMeta.fps = round(effectiveFps)`；`manual = !(shutterAuto && isoAuto) && manualSupported`。
- **暴露給 UI**：`camera.previewTexture`、`camera.setPreviewAttached`。

## 7. 介面

### 7.1 `ui/screens/CameraPreview.kt`（新）

- `AndroidView` 建立 `TextureView`。`previewTexture` 有值時：
  - 若 `view.surfaceTexture !== texture`，呼叫 `view.setSurfaceTexture(texture)`。
  - `SurfaceTextureListener.onSurfaceTextureDestroyed` 回傳 **false**，SurfaceTexture 由控制器擁有，不可被釋放。
- `onSurfaceTextureAvailable`／`attach` 時呼叫 `setPreviewAttached(true)`，`DisposableEffect` 的 onDispose 呼叫 `setPreviewAttached(false)`。
- 旋轉與比例：用 `TextureView.setTransform(Matrix)`，依感光元件方向與顯示旋轉（`computeOrientationHint`）做 fit-center。計算寫成純函式 `previewTransform(viewW, viewH, bufW, bufH, rotationDegrees): FloatArray`（3×3），並寫 JVM 測試。
- 線段疊圖用 Canvas 畫在上面，映射方式與 `PreviewPane` 相同。
- `colorPreview == false` 或 `previewTexture == null` 時，退回現有的 `PreviewPane`。偵測中退回時顯示「此手機偵測中只能顯示灰階預覽」。

### 7.2 `ui/screens/ProControls.kt`（新）

- 預覽下方一排可橫向捲動的參數 chip：快門、ISO、EV、白平衡、對焦、FPS、HDR，加上「夜空最佳化」按鈕。
- chip 顯示目前值：
  - AUTO 時顯示「AUTO」，下方小字顯示實際值（`autoExposureNs`／`autoIso`）。
  - FPS 顯示「60」，`effectiveFps` 比 fps 小 0.5 以上時加上「實際 N fps」。
- 點 chip 展開面板，再點一次或點另一個 chip 收合或切換：
  - 快門、ISO：「AUTO」切換，加上以 `shutterStops`／`isoStops` 索引為值的 `Slider`（steps = 數量 - 2）。值改變就寫 DataStore（離散級數，寫入次數有限）。
  - EV：-3..+3，以 1/3 為級距。快門與 ISO 都是手動時停用，顯示「快門或 ISO 設為 AUTO 時才可調」。
  - 白平衡：
    - AUTO 切換。
    - `manualPostProcessing` 時提供 2500～10000K 滑桿（以 100K 為級距）。
    - 否則提供預設模式按鈕（日光、陰天、白熾燈、螢光燈，依 `awbModes` 過濾）。
  - 對焦：
    - AUTO 切換（`afModes` 沒有 `CONTINUOUS_VIDEO` 時不提供）。
    - 手動滑桿 0..`minFocusDiopters`（左端為 ∞），加上「∞」按鈕。
    - 定焦手機停用整個 chip。
  - FPS：`caps.fpsOptions` 分段按鈕，偵測中停用並顯示「偵測中不能變更 FPS」。
  - HDR：開關。`caps.hdr.available == false` 時停用並顯示 `reason`；偵測中停用並顯示「偵測中不能切換 HDR」；有 `hdrMessage` 時顯示。
  - 夜空最佳化：偵測中或沒有手動感光元件時停用。執行中顯示進度與「取消」，完成時顯示結果文字。
- 沒有手動感光元件時，快門、ISO 固定 AUTO，滑桿停用，並顯示既有的 `manual_unsupported`。

### 7.3 `MainScreen.kt`

- 預覽區改用 `CameraPreview`，下方放 `ProControls`，再下方是原本的控制區。直向與橫向都要能用（橫向時 `ProControls` 放在右欄最上方）。
- 黑屏模式不變。
- FPS 的初始值：`settings.fps` 不在 `caps.fpsOptions` 內時，UI 首次取得能力後，用 `defaultFps` 寫回一次。

### 7.4 `SettingsScreen.kt`

- 曝光區塊（手動曝光開關、快門與 ISO 滑桿）移除。
- 改成唯讀摘要：「相機參數：快門 1/60、ISO 1600、白平衡 AUTO、對焦 ∞、60 fps、HDR 關」，加上說明「請在相機頁調整」。
- 刪除不再使用的字串。

### 7.5 `strings.xml`

新字串前綴 `pro_`，全部用繁中。

## 8. 任務

| ID | 內容 | 相依 |
|---|---|---|
| T-1 | §1、§2 與 JVM 測試 | — |
| T-2 | §3、§4 | T-1 |
| T-3 | §5、§6 | T-2 |
| T-4 | §7 | T-3 |
| T-5 | 完整建置 | 全部 |

## 9. 驗證

| AC | 方式 |
|---|---|
| AC-10 | JVM 測試：`CameraMathTest`（fpsOptions、defaultFps、frameDurationNs／effectiveFps、shutterStops 過濾、shutterLabel、evLabel、focusLabel、kelvinToGains 單調性與 6500K 接近 1、softwareAeStep 方向與上限、slowAeStep 門檻、nightOptimizeStep 收斂（模擬：median = k × iso × exposure）、medianLuma、p010ToY8）、`PreviewTransformTest`、`AppSettingsTest`（新欄位驗證與遷移） |
| AC-1～AC-9 | 建置通過；功能待使用者在實機測試（模擬器沒有手動感光元件、HDR、60 fps，無法驗證） |

## 10. 風險

- 三條串流（PRIV 預覽、PRIV 編碼、YUV 分析）在 1080p 不一定保證支援。已有退回順序。
- 色溫手動時沿用 AUTO 的色彩矩陣，顏色只是近似。
- 分離模式的 `SurfaceTexture` 交給 `TextureView.setSurfaceTexture` 是官方支援的用法，但需確認 TextureView 銷毀時不會釋放它（`onSurfaceTextureDestroyed` 回傳 false）。
- HLG 影像的亮度曲線和 SDR 不同，偵測門檻是自適應的（mean + 4×std），影響應該不大，但尚未驗證。
- 匯入的 HDR（10 位元）影片，`OfflineAnalyzer` 可能無法解碼成 `YUV420Flexible`，屬已知限制，不在本次範圍。
- 60 fps 時每張影格的處理時間預算是 16.7 ms，處理跟不上會丟影格（`acquireLatestImage`）。`EventTracker` 用實測的影格間隔，不會因此出錯，但偵測靈敏度可能下降。

## 11. 回退方式

`fps = 30`、`hdr = false` 就和目前行為接近；預覽串流失敗會自動退回灰階預覽。

## 審查紀錄

2026-12-16，全新 Sonnet 子代理審查。以下修正**優先於正文**，實作時以此為準。

1. **採用：軟體自動曝光的覆寫值**
   - 不放進 `settings`，改存在引擎的 `@Volatile aeOverride: Pair<Long, Int>?`，由 `camera.applySettings(s, aeOverride)` 傳入。
   - `applySettings` 只比較使用者設定。
   - 使用者把該項改成手動，或 AUTO 狀態改變時，清除 `aeOverride`。
2. **採用：FPS 容差**
   - `fpsOptions` 比較時用 `minFrameDuration ≤ 1e9/f × 1.01`。
   - `effectiveFps` 在 `exposureNs ≤ 1e9/fps × 1.01` 時回傳 `fps`。
   - `fpsOptions` 另外要求編碼器 `VideoCapabilities.areSizeAndRateSupported(1920, 1080, f)`：SDR 用 AVC。
   - 預設快門 `DEFAULT_EXPOSURE_NS = 16_666_667`，同步修改。
3. **採用：編碼器選擇**
   - §3 檢查 HDR 時，記下支援 Main10 的編碼器名稱 `hdrEncoderName`。
   - `VideoEncoder` 用 `MediaCodec.createByCodecName`：HDR 用 `hdrEncoderName`；SDR 用 `MediaCodecList.findEncoderForFormat`，找不到就退回 `createEncoderByType`。
   - CBR 檢查與 MIME 隨 `hdr` 切換。
4. **採用：HDR 嘗試順序**（取代 §4.2）
   1. HDR＋預覽：`standardMixable` 時預覽用 STANDARD，否則用 HLG10。
   2. HDR、不含預覽。
   3. SDR＋預覽。設定 `hdrFallback`。
   4. SDR、不含預覽。
   5. 偵測模式：720p SDR 編碼器、不含預覽。
   - HDR 但 `!standardMixable` 且 `p010Sizes` 為空：跳過 1、2。
5. **採用**：`applySettings` 中 fps／hdr 變更而重啟預覽的動作，改成在 `controlDispatcher` 上 `control.withLock` 執行，鎖內再檢查 `sessionActive`。
6. **採用：偵測中參數改變的保護**（取代 §6 的 700 ms）
   - `CameraController` 在 `onCaptureCompleted` 以 `SENSOR_TIMESTAMP` 為鍵，保存最近 16 筆結果：曝光、ISO、對焦距離、WB 增益。
   - `onImageAvailable` 依 `image.timestamp` 找對應結果，與前一張影格比較。曝光、ISO 不同，對焦距離差 > 0.05，或增益差 > 2%，就設定 `AnalysisFrame.captureChanged = true`；找不到結果時視為 false。
   - 引擎收到 `captureChanged`，或自己剛送出參數變更（請求值改變）時，進入抑制。抑制條件：找到 capture result 與新請求值一致的影格，或沒有請求變更，之後再過 3 張影格結束；最長 3 秒。
   - 抑制期間的影格當作 `globalChange` 處理。
   - 抑制結束時呼叫 `detector.reset()`，並重建 `estimator`。
   - 抑制狀態只在相機執行緒的 `pipelineLock` 內讀寫；請求變更的旗標用 `@Volatile`。
7. **採用：亮度量測**
   - 軟體自動曝光與夜空最佳化都用 `medianLuma`。
   - 誤差 EV = `2.2 × log2(target / median)`（gamma 校正）。
   - 目標中位數：自動曝光 `40 × 2^(ev/2.2)`；夜空最佳化 40（可接受 32～50）。
   - ISO 調整倍率 = `(40/median)^2.2`，夾在 1/4～4。
   - 預覽中的軟體自動曝光不再固定 300 ms：每次調整後，等 capture result 確認生效再多 3 張影格，才計算下一步。最大步長 1 EV。
8. **不採用：「UI 不可見時不建立預覽串流」**
   - 預覽串流只在 TextureView 接上時才列入請求目標，沒接上時不產生影格，所以不會增加發熱或頻寬。
   - 偵測中途回到 APP 時可以直接顯示彩色預覽，不必重建工作階段。
   - 採用其中一部分：`overlay` 的發布受 `previewEnabled` 控制。
9. **採用：TextureView 的緩衝尺寸**
   - 在 `AndroidView` 的 factory 中，於掛到視窗前呼叫 `setSurfaceTexture`。
   - `setSurfaceTexture` 之後與 `onSurfaceTextureSizeChanged` 中，都重新呼叫 `texture.setDefaultBufferSize(info.width, info.height)`。
   - 矩陣用 `PreviewTextureInfo` 的寬高計算。
10. **採用**：FPS 或快門改變時，`estimator` 的重建併入第 6 點。`CameraMeta.fps` 改用實測幀率（`1000 / frameIntervalMs` 四捨五入）。
11. **採用**：
    - `isSessionConfigurationSupported` 不作為跳過的依據，只寫 log；依序嘗試，只有 `onConfigureFailed` 或例外才換下一組。
    - 只有在 `CONTROL_AE_LOCK_AVAILABLE` 為 true 時才使用 AE 鎖。限制：天亮後鎖定的參數會過曝，但規格已有電量、儲存空間的停止條件，使用者也會在早上停止偵測，因此不另外處理。
    - 對焦 AUTO 在偵測中造成的變化，由第 6 點的逐張比對涵蓋。

## 實作偏差

T-1～T-3 實作時的偏差與補充（2026-12-16）。皆不改變 AC。

1. `CameraMath` 做成 `object`（呼叫方式 `CameraMath.xxx`）；`NightOptState`、`NightOptResult` 巢狀在其中。`softwareAeStep` 的第一個參數改名 `luma`（中位數，依審查紀錄 7）。
2. `fpsOptions` 多一個參數 `encoderSupports: (Int) -> Boolean`（預設全支援），給 `CameraCapabilities` 傳入 AVC 1080p 檢查（審查紀錄 2）。
3. `nearestIndex` 在對數空間比較，參數為 `List<Number>`。`shutterLabel` 的分母超出級數範圍（快門長於 1/4 秒）時直接四捨五入，不吸附。
4. `kelvinToGains`：Tanner Helland 近似在 6600K 附近有不連續，高於 6600K 時 R 增益下限取 1，以維持單調。
5. `medianLuma(gray, length)` 多一個長度參數，引擎重複使用緩衝時用。
6. `HdrSupport` 多一個欄位 `hdrEncoderName`（審查紀錄 3）；`CameraCapabilities` 多 `aeLockAvailable`；`chooseAutoFpsRange()` 改為 `fpsRangeFor(fps)`，另新增 `previewSize()`、`analysisSize()`。
7. 預覽模式（PREVIEW）的工作階段一律 SDR。HDR 只在偵測（有編碼器）時使用，因為偵測開始一定會重建工作階段。所以 `hdr` 設定改變不重啟預覽，只有 `fps` 改變會重啟（偵測中兩者都不套用）。
8. `CameraController.start(...)` 新增參數 `hdr`、`aeOverride`、`aeLocked`；`applySettings(settings, aeOverride, aeLocked)`。`EncoderRequest(width: Int?, height: Int?, hdr)`，null 表示沿用目前編碼器尺寸（HDR 改 SDR 時不改解析度）。
9. `VideoEncoder` 建構子多 `hdrEncoderName` 參數（`hdr` 之後）；公開 `hdr` 屬性。SDR 編碼器用 `findEncoderForFormat` 挑選。
10. 偵測中沿用軟體自動曝光時，兩項都 AUTO 也用 `aeOverride`（AE OFF，起點為偵測開始時的實際曝光與 ISO）。AUTO 狀態在偵測中改變時，以目前實際值設定新的覆寫值（不是清為 null），避免亮度跳變。
11. 夜空最佳化期間的暫時設定只送給相機（`NightRun.cameraSettings`），不改引擎的 `settings`；使用者在期間改相機參數視同取消。完成時先更新本機設定再寫 DataStore。
12. 參數變更保護的 capture result 比對只在「影格到達時結果已到」才能找到（找不到視為未變化，依審查紀錄 6）；使用者與慢速自動曝光造成的變更另由引擎「請求旗標」涵蓋。
13. `SettingsScreen` 曝光區塊改為唯讀摘要，新增字串 `pro_auto`、`pro_on`、`pro_off`、`pro_wb_preset`、`pro_summary`、`pro_adjust_on_camera_page`；刪除 `settings_manual_exposure`、`settings_exposure`、`settings_exposure_long_warn`、`settings_iso`。
14. 新增測試：`CameraMathTest`、`SettingsRepositoryMigrationTest`（以暫存檔 DataStore 驗證遷移），並更新 `AppSettingsTest`。`PreviewTransformTest` 屬 T-4。

T-4 實作時的偏差與補充（2026-12-16）。

15. `MainScreen` 簽章不變：用 `(applicationContext as MeteorApp).settingsRepository` 取得設定儲存庫（`MainActivity` 由另一位實作者負責，不修改）。相機能力以 `produceState` 在背景執行緒讀取一次；FPS 校正在 `LaunchedEffect(caps)` 內用 `repo.settings.first()` 比對後才寫回。
16. 新增 `PreviewArea`（`CameraPreview.kt`）負責「彩色或退回灰階」的判斷：`status.colorPreview && previewTexture != null` 才用 TextureView；偵測中退回時顯示 `pro_gray_only_detecting`。
17. TextureView 的 attach 另以 `OnAttachStateChangeListener` 呼叫 `setPreviewAttached`（`setSurfaceTexture` 後不一定會觸發 `onSurfaceTextureAvailable`）；矩陣在每次 layout、更新與尺寸改變時重算。
18. 版面：直向時 `ProControls` 與原控制區放在同一個可捲動區塊（最高 380dp），預覽區吃剩餘高度；橫向時放右欄最上方。原控制區不再自帶捲動。
19. 夜空最佳化按鈕在執行中變成「取消」；面板內另顯示進度、結果與停用原因（偵測中或無手動感光元件）。快門／ISO 滑桿的值在放開時才寫 DataStore。對焦 chip 在定焦（`minFocusDiopters <= 0`）時停用。
