"""Convert MetDetPy's ONNX models to TFLite for the app.

Usage:
    python convert_metdetpy.py <mobilenet_v3_large_v2_alpha_fp16.onnx> <output_dir>
    python convert_metdetpy.py --yolo <yolov5s_v2.onnx> <output_dir>

The first form converts the MobileNetV3 classifier (see below).
The second form converts the YOLO model (yolov5s_v2, input 1x3x544x960, output 1x32130x14) with
onnx2tf's "-tb tf_converter" backend (needs the tf_keras package), copies the float16 result to
<output_dir>/yolo_meteor.tflite and compares ONNX vs TFLite raw outputs.
Exit code 1 when the maximum objectness/class probability difference exceeds 0.05.

Steps:
  1. Run onnx2tf (input fixed to images:1,3,224,224).
  2. Copy the generated *_float32.tflite to <output_dir>/meteor_classifier.tflite.
  3. Parity check: ONNX (float16 NCHW) vs TFLite (float32 NHWC), softmax probabilities.
     Exit code 1 when the maximum probability difference exceeds 0.01.

The model comes from MetDetPy (MPL-2.0): https://github.com/LilacMeteorObservatory/MetDetPy
"""
import glob
import os
import shutil
import subprocess
import sys

import numpy as np

MAX_DIFF = 0.01
MEAN = np.array([0.485, 0.456, 0.406], np.float32)
STD = np.array([0.229, 0.224, 0.225], np.float32)


def softmax(x):
    e = np.exp(x - x.max())
    return e / e.sum()


def run_onnx2tf(onnx_path, out_dir):
    cmd = [sys.executable, "-m", "onnx2tf", "-i", onnx_path, "-o", out_dir,
           "-ois", "images:1,3,224,224"]
    print("執行:", " ".join(cmd))
    subprocess.run(cmd, check=True)


def run_onnx2tf_yolo(onnx_path, out_dir):
    # tf_converter 後端需要 tf_keras；轉出 *_float16.tflite（fp16 權重，約 14 MB）
    cmd = [sys.executable, "-m", "onnx2tf", "-i", onnx_path, "-o", out_dir, "-tb", "tf_converter"]
    print("執行:", " ".join(cmd))
    subprocess.run(cmd, check=True)


def parity_yolo(onnx_path, tflite_path, n=6, max_diff_allowed=0.05):
    import onnxruntime as ort
    from ai_edge_litert.interpreter import Interpreter

    sess = ort.InferenceSession(onnx_path, providers=["CPUExecutionProvider"])
    it = Interpreter(model_path=tflite_path, num_threads=4)
    it.allocate_tensors()
    i = it.get_input_details()[0]
    o = it.get_output_details()[0]
    print("tflite 輸入", i["shape"], i["dtype"], "輸出", o["shape"], o["dtype"])
    rng = np.random.default_rng(0)
    worst = 0.0
    for k in range(n):
        g = (rng.random((544, 960)) ** 8 * 255).astype(np.uint8)  # sparse bright stars
        if k % 2:
            g[200:204, 300:600] = 240  # streak
        x = np.repeat(g[None, None], 3, 1).astype(np.float32) / 255
        a = sess.run(None, {"images": x})[0][0]
        nhwc = i["shape"][-1] == 3
        it.set_tensor(i["index"], (x.transpose(0, 2, 3, 1) if nhwc else x).astype(np.float32))
        it.invoke()
        b = it.get_tensor(o["index"])[0].astype(np.float32)
        worst = max(worst, float(np.abs(a[:, 4:] - b[:, 4:]).max()))
    print(f"objectness 與類別機率最大差 {worst:.4f}")
    return worst <= max_diff_allowed


def main_yolo(argv):
    if len(argv) != 2:
        print(__doc__)
        return 2
    onnx_path, out_dir = os.path.abspath(argv[0]), os.path.abspath(argv[1])
    os.makedirs(out_dir, exist_ok=True)
    run_onnx2tf_yolo(onnx_path, out_dir)
    found = glob.glob(os.path.join(out_dir, "*_float16.tflite"))
    if not found:
        print("找不到 *_float16.tflite", file=sys.stderr)
        return 1
    dst = os.path.join(out_dir, "yolo_meteor.tflite")
    shutil.copyfile(found[0], dst)
    print("已輸出", dst)
    if not parity_yolo(onnx_path, dst):
        print("一致性檢查失敗", file=sys.stderr)
        return 1
    print("一致性檢查通過")
    return 0


def parity(onnx_path, tflite_path, n=40):
    import onnxruntime as ort
    from ai_edge_litert.interpreter import Interpreter

    sess = ort.InferenceSession(onnx_path, providers=["CPUExecutionProvider"])
    it = Interpreter(model_path=tflite_path, num_threads=2)
    it.allocate_tensors()
    i = it.get_input_details()[0]
    o = it.get_output_details()[0]
    print("tflite 輸入", i["shape"], i["dtype"], "輸出", o["shape"], o["dtype"])
    rng = np.random.default_rng(0)
    max_diff, agree = 0.0, 0
    for k in range(n):
        g = (rng.random((224, 224)) ** 6 * 255).astype(np.uint8)  # sparse bright stars
        if k % 2:
            g[100:104, 20:200] = 230  # streak
        x = (np.repeat(g[..., None], 3, 2).astype(np.float32) / 255 - MEAN) / STD
        a = sess.run(None, {"images": x.transpose(2, 0, 1)[None].astype(np.float16)})[0][0].astype(np.float64)
        nhwc = i["shape"][-1] == 3
        it.set_tensor(i["index"], (x[None] if nhwc else x.transpose(2, 0, 1)[None]).astype(np.float32))
        it.invoke()
        b = it.get_tensor(o["index"])[0].astype(np.float64)
        pa, pb = softmax(a), softmax(b)
        max_diff = max(max_diff, float(np.abs(pa - pb).max()))
        agree += int(pa.argmax() == pb.argmax())
    print(f"最大機率差 {max_diff:.4f}，argmax 一致 {agree}/{n}")
    return max_diff


def main():
    if len(sys.argv) > 1 and sys.argv[1] == "--yolo":
        return main_yolo(sys.argv[2:])
    if len(sys.argv) != 3:
        print(__doc__)
        return 2
    onnx_path, out_dir = os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2])
    os.makedirs(out_dir, exist_ok=True)
    run_onnx2tf(onnx_path, out_dir)
    found = glob.glob(os.path.join(out_dir, "*_float32.tflite"))
    if not found:
        print("找不到 *_float32.tflite", file=sys.stderr)
        return 1
    dst = os.path.join(out_dir, "meteor_classifier.tflite")
    shutil.copyfile(found[0], dst)
    print("已輸出", dst)
    diff = parity(onnx_path, dst)
    if diff > MAX_DIFF:
        print(f"一致性檢查失敗：最大差 {diff:.4f} > {MAX_DIFF}", file=sys.stderr)
        return 1
    print("一致性檢查通過")
    return 0


if __name__ == "__main__":
    sys.exit(main())
