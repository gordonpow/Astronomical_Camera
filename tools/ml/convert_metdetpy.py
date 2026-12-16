"""Convert MetDetPy's MobileNetV3 ONNX classifier to a float32 TFLite model.

Usage:
    python convert_metdetpy.py <mobilenet_v3_large_v2_alpha_fp16.onnx> <output_dir>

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
