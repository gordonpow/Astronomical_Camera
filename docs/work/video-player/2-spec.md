# 規格：預覽播放器改用 Media3 ExoPlayer

對應需求：[1-requirements.md](1-requirements.md)

## 設計

`VideoPlayerPane` 改用 Media3 ExoPlayer 加 `PlayerView`，呼叫端（`EventPreviewDialog`、`ClipPlayerDialog`）的介面不變：`VideoPlayerPane(uri, rangeStartMs, rangeEndMs, errorText)`。

1. **播放器**：在 `DisposableEffect(uri, rangeStartMs, rangeEndMs)` 中建立 `ExoPlayer`，存進 `mutableStateOf<ExoPlayer?>`，`onDispose` 中 `release()` 並設回 null（不在 `remember` 中建立有副作用的物件）：
   - `setSeekBackIncrementMs(2_000)`、`setSeekForwardIncrementMs(2_000)`（流星片段只有幾秒，預設的 5 秒／15 秒太長）。
   - `MediaItem.Builder().setUri(uri)`；有範圍時加 `ClippingConfiguration`（`setStartPositionMs(rangeStartMs)`、`setEndPositionMs(rangeEndMs)`）。剪輯後時間軸從 0 開始，進度條與時間自然以範圍起點為 0（AC-2）。
   - `repeatMode = Player.REPEAT_MODE_ONE`（有範圍且 `rangeEndMs <= rangeStartMs` 時改 `REPEAT_MODE_OFF`，避免長度 0 無限重播）、`playWhenReady = true`、`prepare()`。
   - `Player.Listener.onPlayerError` 設 `failed = true`：對話框與全螢幕畫面中央都疊錯誤文字，並隱藏全螢幕按鈕（`setFullscreenButtonClickListener(null)`），已在全螢幕時自動離開（AC-6）。
   - `onDispose` 呼叫 `player.release()`（AC-7）。
   - 觀察 `LocalLifecycleOwner`：`ON_PAUSE` 時 `player.pause()`（App 進背景不繼續播）；回前景不自動恢復，由使用者按播放。
2. **畫面**：新增 `res/layout/media_player_view.xml`，根元素是 `androidx.media3.ui.PlayerView`，設 `app:surface_type="texture_view"`（避開 `SurfaceView` 在 `Dialog` 視窗中不顯示的問題）、`app:resize_mode="fit"`、`app:show_buffering="when_playing"`。Compose 端用 `AndroidView` 以 `LayoutInflater` 載入。程式中設定：
   - `setShowNextButton(false)`、`setShowPreviousButton(false)`、`setShowShuffleButton(false)`、`setShowSubtitleButton(false)`（AC-3）。
   - `setFullscreenButtonClickListener { fullscreen = it }`，讓控制列出現全螢幕按鈕；兩個 `PlayerView` 都要以 `setFullscreenButtonState(...)` 同步按鈕圖示（若 1.11.1 沒有這個方法，改用其他公開 API 並記在「實作偏差」）。
   - 對話框內：外框 `fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black)`，同原本。
3. **全螢幕**（AC-4）：`fullscreen == true` 時另開一個 `Dialog`：
   - `DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)`，內容 `fillMaxSize()`、黑底。
   - 取得對話框視窗（`(LocalView.current.parent as? DialogWindowProvider)?.window`），用 `WindowCompat.getInsetsController(window, view)` 隱藏 `systemBars()`，行為設 `BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE`；必要時 `window.setLayout(MATCH_PARENT, MATCH_PARENT)`，並設 `layoutInDisplayCutoutMode = SHORT_EDGES`。
   - **不讓 Activity 換方向**：`MainActivity` 沒有 `configChanges`，方向一變就重建 Activity，對話框狀態與播放器都會消失。不加 `configChanges`：相機預覽的旋轉角度在組合時讀一次（`MainActivity.kt:168` → `CameraPreview.kt:75`），加了之後不會更新。做法：
     - 進入全螢幕時記下 `activity.requestedOrientation`，改成 `ActivityInfo.SCREEN_ORIENTATION_LOCKED`（鎖在目前方向，不觸發設定變更）；離開全螢幕（含對話框被關閉、`onDispose`）時還原。Activity 由 `LocalContext` 往上找 `ContextWrapper` 取得。
     - 用 `BoxWithConstraints` 判斷，可用區域直向（高 > 寬）時，把 `PlayerView` 放進 `FrameLayout`，`PlayerView` 的版面大小設為（寬 = 容器高、高 = 容器寬、`Gravity.CENTER`），`rotation = 90f`；橫向時不旋轉、填滿。旋轉在 Android View 層做，觸控座標由 `ViewGroup` 反轉換；`DefaultTimeBar`（1.11.1 原始碼第 878 行）用 `getX`／`getY`，拖動不受影響。使用者把手機逆時針轉 90 度即可正向觀看。
   - 換畫面用 `setPlayer`：在各自 `AndroidView` 的 `update` 中設定，對話框內的 `PlayerView.player = if (fullscreen) null else player`，全螢幕的 `PlayerView.player = player`。播放器狀態不變、位置不跳（切換瞬間可能短暫黑一下）。兩個 `PlayerView` 都用同一個版面（`texture_view`）。
   - 全螢幕按鈕再按一次，或返回鍵（`onDismissRequest`）→ `fullscreen = false`。
4. **移除**：`shouldLoopBack`、`relativeToRange` 與 250 ms 輪詢、`VideoView`；`clips_player_play`、`clips_player_pause` 字串（不再使用）。`previewRangeMs` 保留。`formatPlayerTime` 保留（`ClipPlayerTimeTest` 在用）。

考慮過但不採用：
- 保留 `VideoView` 自行修：使用者選擇 Media3。
- `media3-ui-compose`：目前只有基本元件，沒有完整的標準控制列。
- 全螢幕時 `requestedOrientation = SENSOR_LANDSCAPE`：會重建 Activity（見上）。

### 要改的檔案

| 檔案 | 改什麼 |
|---|---|
| `gradle/libs.versions.toml` | 新增 `media3 = "1.11.1"`、`androidx-media3-exoplayer`、`androidx-media3-ui` |
| `app/build.gradle.kts` | `implementation(libs.androidx.media3.exoplayer)`、`implementation(libs.androidx.media3.ui)` |
| `app/src/main/res/layout/media_player_view.xml` | 新增，`PlayerView` 版面 |
| `app/src/main/java/.../ui/screens/VideoPlayerPane.kt` | 重寫為 ExoPlayer＋`PlayerView`＋全螢幕對話框 |
| `app/src/main/res/values/strings.xml` | 刪除 `clips_player_play`、`clips_player_pause` |
| `app/src/test/java/.../ui/screens/VideoPlayerPaneMathTest.kt` | 刪除 `loopBackAtEnd`、`relativePosition` 測試 |

`EventPreviewDialog`（`VideoScanScreen.kt`）與 `ClipPlayerDialog.kt` 不改。

### 介面與設定

- `VideoPlayerPane(uri: Uri, rangeStartMs: Long?, rangeEndMs: Long?, errorText: String)` 不變。
- 新相依：`androidx.media3:media3-exoplayer:1.11.1`、`androidx.media3:media3-ui:1.11.1`。

## 任務

| ID | 任務 | 相依 | 完成條件 |
|---|---|---|---|
| T-1 | 加入 Media3 相依套件與 `media_player_view.xml` | — | `assembleDebug` 通過 |
| T-2 | 重寫 `VideoPlayerPane`（播放器、剪輯、循環、錯誤、釋放、背景暫停、控制列設定） | T-1 | 編譯通過 |
| T-3 | 全螢幕對話框（隱藏系統列、鎖定方向、直向時旋轉 90 度、`setPlayer` 換畫面） | T-2 | 編譯通過 |
| T-4 | 刪除不再使用的函式、測試、字串 | T-2 | `testDebugUnitTest`、`lintDebug` 無新增錯誤 |

由同一個 Sonnet 子代理依序完成（同一檔案）。

## 驗證計畫

| AC | 驗證方式 | 證據 |
|---|---|---|
| AC-1、AC-2、AC-3、AC-4、AC-5、AC-6、AC-7 | 使用者實機測試；程式碼審查確認剪輯設定、`REPEAT_MODE_ONE`、按鈕設定、`release()` | 待使用者測試；diff 審查結果 |
| AC-8 | `./gradlew testDebugUnitTest assembleDebug` | 指令結果行 |

## 邊界情況與風險

- `durationUs` 未知（0）時範圍終點未夾值：`ClippingMediaSource` 會把超過長度的終點夾到影片長度；起點超過長度會丟 `IllegalClippingException`，走 `onPlayerError` 顯示錯誤文字。
- 範圍長度為 0（起點 = 終點）：不循環（`REPEAT_MODE_OFF`），顯示黑畫面不當機即可。
- 事件時間（`MediaExtractor` 的 `sampleTime`）與播放器時間基準不同（影片第一個時間戳不是 0）：本次不處理，記為已知限制。
- 全螢幕中實體旋轉手機：方向已鎖定，不重建。離開全螢幕還原方向時，若手機已橫放，Activity 會重建、預覽對話框關閉（現有的旋轉行為），接受。
- 對話框（非全螢幕）時旋轉手機：Activity 重建、對話框關閉，現有行為，不在本次範圍。
- `PlayerView` 預設控制列有「設定」按鈕（播放速度），保留。
- APK 增加約 1–2 MB。
- 回退：`git revert` 這次的 commit。

## 審查紀錄

| 來源 | 意見 | 處理 |
|---|---|---|
| 審查者（Sonnet） | 未鎖方向時轉手機會重建 Activity，全螢幕失效；建議加 `configChanges` | 部分採用：改用 `SCREEN_ORIENTATION_LOCKED`。不加 `configChanges`，因為相機預覽旋轉角度在組合時讀取（`MainActivity.kt:168`），不會隨設定變更更新 |
| 審查者 | 旋轉後 `DefaultTimeBar` 用原始座標，拖動錯位 | 不採用：1.11.1 `DefaultTimeBar.java:878` 用 `getX`／`getY` |
| 審查者 | `switchTargetView` 時序風險 | 採用：改用各自 `update` 中 `setPlayer` |
| 審查者 | `remember` 中建立播放器可能洩漏 | 採用：改在 `DisposableEffect` 中建立 |
| 審查者 | 失敗後按全螢幕是黑畫面 | 採用：失敗時隱藏全螢幕按鈕，全螢幕畫面也疊錯誤文字 |
| 審查者 | 時間基準不一致時 AC-1 不成立 | 不採用：本次不改分析時間基準，維持已知限制 |
| 審查者 | 長度 0 無限重播；背景暫停後不恢復 | 採用：長度 0 不循環；不恢復寫入規格 |

## 實作偏差

- `media_player_view.xml` 以 `inflate(..., FrameLayout(ctx), false)` 載入（避開 lint `InflateParams`）。
- 全螢幕畫面一律用 `FrameLayout` 包住 `PlayerView`；橫向時不旋轉、填滿。
- 全螢幕 `AndroidView` 加 `onRelease` 把 `PlayerView.player` 設為 null，離開全螢幕時解除綁定（主導者補上）。
