# 流星分類模型規格（ML model contract）

> **已被取代（2026-12-16）**：APP 改用 MetDetPy MobileNetV3 分類器，模型格式改為輸入 `[1,224,224,3]`、輸出 `[1,9]`。見 `docs/work/ai-recognition/2-spec.md`。本文件只保留作為歷史紀錄。

## 目的

偵測管線先用影格差分找出候選事件，再用一個小型二元分類模型判斷「這個事件是不是流星」，
降低飛機、衛星、雲、雜訊造成的誤報。模型是選配：沒有模型時，APP 只依規則判斷。

## 輸入

- 張量形狀：`[1, 64, 64, 1]`，資料型別 float32，值域 `[0, 1]`，列優先。
- 內容：事件外框（bbox）外擴 16 px 邊界後，對「影格差分影像的最大值投影（max-projection）」裁切，
  以 INTER_AREA 縮放成 64x64，灰階。

## 輸出

- 張量形狀：`[1, 1]`，float32，為 sigmoid 機率，代表「是流星」的機率。
- 判定門檻預設 0.5，可在 APP 設定中調整。

## 檔名與載入位置

檔名固定為 `meteor_classifier.tflite`，依下列優先順序載入：

1. 使用者匯入：`<filesDir>/models/meteor_classifier.tflite`（由設定畫面匯入，原子寫入）。
2. 內建：APP assets 內的 `meteor_classifier.tflite`（目前未附）。
3. 都沒有：分類器停用，`classify` 回傳 null。

載入時會檢查輸入為 `[1,64,64,1]` float32、輸出為 `[1,1]` float32；不符則視為不可用，並顯示錯誤訊息。

## 訓練資料匯出格式

APP 匯出的 zip 內容：

- `samples/<id>/input.png`：與模型輸入完全相同的 8 位元灰階圖（64x64）。訓練時除以 255 即為輸入。
- `samples/<id>/stack.jpg`：事件的疊圖，供人工檢視。
- `labels.csv`：欄位 `id,label,ml_score,accepted,timestamp`。
  - `label`：`meteor`、`not_meteor` 或 `unlabeled`（訓練時略過 `unlabeled`）。
  - `ml_score`：當時模型的輸出（無模型則為空）。
  - `accepted`：當時管線是否接受該事件。

## 建議訓練流程（概要）

1. 讀取 `labels.csv`，取 `meteor` 為 1、`not_meteor` 為 0，依事件（而非影格）切分訓練／驗證集。
2. 用 Keras 或 PyTorch 訓練小型 CNN（數層卷積加池化，最後一個輸出單元接 sigmoid），
   可做翻轉、旋轉、亮度擾動等資料增強。
3. 以驗證集選擇門檻，注意召回率優先（寧可多留，不要漏掉流星）。
4. 轉成 float32 的 `.tflite`，確認輸入 `[1,64,64,1]`、輸出 `[1,1]`，再於 APP 設定匯入。
