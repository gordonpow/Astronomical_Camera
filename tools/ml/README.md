# tools/ml：AI 辨識模型轉換與評估

用途：把 MetDetPy 的 MobileNetV3 分類器與 YOLO（ONNX）轉成 APP 內建的 TFLite，並用影片檢查候選的流星分數。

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

## 轉換 YOLO

YOLO 模型為 `weights/yolov5s_v2.onnx`（輸入 `[1,3,544,960]`，輸出 `[1,32130,14]`）。

```
mlenv\Scripts\python.exe tools/ml/convert_metdetpy.py --yolo <資料夾>/weights/yolov5s_v2.onnx <輸出資料夾>
```

腳本用 onnx2tf 的 `-tb tf_converter` 後端（需要 `tf_keras`，已列在 `requirements.txt`），把 `*_float16.tflite` 複製成 `<輸出資料夾>/yolo_meteor.tflite`（約 14.4 MB），再比對 ONNX 與 TFLite 的 objectness／類別機率；最大差超過 0.05 時以非 0 結束。通過後放到 `app/src/main/assets/yolo_meteor.tflite`。

## 評估

```
mlenv\Scripts\python.exe tools/ml/eval_videos.py app/src/main/assets/meteor_classifier.tflite --threshold 0.4 <影片1> <影片2>
```

輸出每個候選的時間、bbox、流星分數與判斷（分數 >= 門檻為流星）。偵測與疊加方式與 APP 相同：640 寬未模糊灰階，候選前後各 250 ms 疊加後裁切 ROI。

## 授權

- 模型與裁切邏輯來自 MetDetPy（MPL-2.0）。授權全文：`app/src/main/assets/licenses/MetDetPy-LICENSE.txt`。
- YOLO 權重（yolov5s_v2）可能衍生自 YOLOv5（AGPL-3.0）；本 repo 以 AGPL-3.0 釋出，全文見根目錄 `LICENSE`。
- `eval_videos.py` 含移植自 `MetLib/imgproc.py` 的裁切邏輯，以 MPL-2.0 授權（檔頭有 SPDX 標示）。
