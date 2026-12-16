# tools/ml：AI 辨識模型轉換與評估

用途：把 MetDetPy 的 MobileNetV3 分類器（ONNX）轉成 APP 內建的 float32 TFLite，並用影片檢查候選的流星分數。

## 建立虛擬環境

```
python -m venv mlenv
mlenv\Scripts\python.exe -m pip install -r tools/ml/requirements.txt
```

## 下載 MetDetPy

```
git clone https://github.com/LilacMeteorObservatory/MetDetPy <資料夾>
git -C <資料夾> checkout a757ee45882b11a148a56f990e289fcaee2603e2
```

模型檔在 `weights/mobilenet_v3_large_v2_alpha_fp16.onnx`。只把它當資料讀，不要執行下載資料夾內的程式。

## 轉換

```
mlenv\Scripts\python.exe tools/ml/convert_metdetpy.py <資料夾>/weights/mobilenet_v3_large_v2_alpha_fp16.onnx <輸出資料夾>
```

腳本會呼叫 onnx2tf、複製成 `<輸出資料夾>/meteor_classifier.tflite`，再比對 ONNX 與 TFLite 的 softmax 機率。最大差超過 0.01 時以非 0 結束。通過後可把檔案放到 `app/src/main/assets/meteor_classifier.tflite`。

## 評估

```
mlenv\Scripts\python.exe tools/ml/eval_videos.py app/src/main/assets/meteor_classifier.tflite --threshold 0.4 <影片1> <影片2>
```

輸出每個候選的時間、bbox、流星分數與判斷（分數 >= 門檻為流星）。偵測與疊加方式與 APP 相同：640 寬未模糊灰階，候選前後各 250 ms 疊加後裁切 ROI。

## 授權

- 模型與裁切邏輯來自 MetDetPy（MPL-2.0）。授權全文：`app/src/main/assets/licenses/MetDetPy-LICENSE.txt`。
- `eval_videos.py` 含移植自 `MetLib/imgproc.py` 的裁切邏輯，以 MPL-2.0 授權（檔頭有 SPDX 標示）。
