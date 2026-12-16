# 需求：以 MetDetPy 的 YOLO 複查取代 MobileNet 單獨判斷

日期：2026-12-16（台灣時間）

## 目標

讓 APP 的 AI 判斷與 MeteorScan（MetDetPy）一致：傳統偵測找到候選後，先用 MobileNet 排除明顯背景，再由 YOLO 判斷類別，判為 METEOR 才算流星。解決實拍影片中小流星被 AI 否決的問題。

## 使用者決定（2026-12-16）

- 把 YOLO 放進 APP。
- 接受 AGPL-3.0 授權：MetDetPy 的 YOLO 權重可能衍生自 YOLOv5。

## 依據

Python 移植驗證（`scratchpad/scripts/recheck_port.py`）在 960 寬灰階疊加圖上，以 gate＋YOLO（單一尺度）判斷，結果如下：

| 影片 | 結果 |
|---|---|
| 使用者 4 支 4K 實拍 | 全部判為 METEOR（0.93、0.93、0.93、0.58） |
| Starlink | 0 個誤判 |
| 鴨子（地面場景） | 0 個誤判 |
| 鏡頭移動（北極星影片） | 73 個誤判，問題出在候選太多 |

- 640 寬疊加圖放大後會漏判，所以需要 960 寬。
- TFLite fp16 權重版（14.4 MB）與 onnx 版的 18 個框全部一致。

## 驗收條件

- **AC-1**：即時偵測與影片匯入，對每個候選都依序執行以下判斷：
  1. 960 寬灰階疊加圖（範圍見規格）。
  2. MobileNet 背景過濾：`p_background ≥ 0.47` 時否決。
  3. YOLO 單尺度推論。
  4. 與候選外框相交的最高分 YOLO 框類別為 METEOR，且分數 ≥ AI 門檻時，判為流星；否則否決。
- **AC-2**：AI 門檻（設定頁）預設改為 0.25，套用在 YOLO 分數上。儲存值等於舊預設 0.4 的使用者，自動改用新預設。
- **AC-3**：YOLO 推論不在相機執行緒進行，不可造成丟影格。用單一背景工作執行緒處理；待處理超過 16 個時，多出的候選標為「未判斷」，並依「仍保存」設定處理。
- **AC-4**：候選洪水防護：10 秒內有超過 6 個候選，或候選外框長邊 > 畫面寬 60% 時，不跑 YOLO，直接否決。片段 JSON 記錄原因，狀態列顯示「候選過多（可能鏡頭移動或雲），已略過 AI」。
- **AC-5**：片段 JSON 的事件新增：
  - `recheck_class`：YOLO 類別名稱，沒有時為 null。
  - `p_background`
  - `reject_reason`：`background`、`yolo_no_box`、`yolo_other_class`、`low_score`、`flood`、`queue_full`、`model_missing`，或 null。
  
  `ml_score` 改為 YOLO 分數。舊 JSON 仍可解析。
- **AC-6**：YOLO 模型載入失敗時，退回現行行為：只用 MobileNet，且 `p_meteor ≥ 門檻`。設定頁顯示「YOLO 模型未載入」。
- **AC-7**：授權：
  - repo 加上 `LICENSE`（AGPL-3.0 全文）。
  - README 的授權段落說明：本 APP 以 AGPL-3.0 釋出；YOLO 與 MobileNet 權重來自 MetDetPy（MPL-2.0，YOLO 權重可能衍生自 YOLOv5 AGPL-3.0）。
  - 設定頁的授權對話框加上 YOLO 說明，`assets/licenses/` 附上授權文字。
- **AC-8**：自動測試：
  - JVM：YOLO 輸出解碼、NMS、分數開根號、候選框對應、前處理尺寸與換算、洪水防護、決策規則。
  - 儀器測試：載入 YOLO 模型；用 `1000027876` 的 960 疊加圖（測試資源）推論，必須得到 METEOR 且分數 ≥ 0.5；用全黑圖不得有 METEOR。
- **AC-9**：手機效能：狀態列（開發者模式）顯示最近一次 YOLO 推論的毫秒數。

## 不做的範圍

- 多尺度分塊（`multiscale_pred=2`）。驗證顯示單尺度結果相同；之後若實機時間允許，再另外評估。
- MetDetPy 的規則式 `raw_score` 與 M3Detector；候選仍來自 APP 現有的傳統偵測。
- 火流星的亮度事件判斷。
- GPU delegate。

## 限制

- APK 增加約 14.4 MB。
- 授權改為 AGPL-3.0：APP 必須公開原始碼，不得閉源。
