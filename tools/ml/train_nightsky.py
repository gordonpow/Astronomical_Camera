# SPDX-License-Identifier: MPL-2.0
"""用 NightSkyUCP 資料集訓練流星／非流星分類器（MobileNetV3Small），並轉成 TFLite。

資料集：NightSkyUCP（Meteor / non-meteor 事件區塊影片）
  來源   https://doi.org/10.6084/m9.figshare.16451625
  授權   CC BY-NC-SA 4.0（非商業、相同方式分享；資料請勿放進 repo）
  解壓後應有 <root>/cr_dataset/dataset.csv 與 <root>/cr_dataset/raw/samples/{meteor,non_meteor}/*.mp4

輸入規則與 APP 完全一致（見 eval_videos.py）：
  全部影格灰階、未模糊的逐像素最大值 -> 軌跡外框（int 截斷）-> plan_roi_size / crop_roi
  -> 縮放到 224（<224 用 INTER_LINEAR，否則 INTER_AREA）-> 灰階複製 3 通道 -> ImageNet 標準化。
模型輸出 logits [1,2]，index 0 = 流星。

用法（建議用 python -I 執行）：
  python -I train_nightsky.py preprocess --root <root> --cache <cache_dir>
  python -I train_nightsky.py train      --cache <cache_dir> --out <model_dir> [--minutes 60]
  python -I train_nightsky.py convert    --out <model_dir> --cache <cache_dir>   # 輸出 nightsky_mnv3s.tflite 並比對 100 筆
  python -I train_nightsky.py eval       --cache <cache_dir> --model <a.tflite> [--model <b.tflite> ...]
  python -I train_nightsky.py all        --root <root> --cache <cache_dir> --out <model_dir>

注意：資料不含 APP 偵測外框的誤差，訓練時對 ROI 做小幅平移／縮放抖動來模擬。
"""
import argparse
import csv
import os
import sys
import time
from multiprocessing import Pool

import cv2
import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import eval_videos as ev  # noqa: E402  plan_roi_size / crop_roi 與 APP 同源

MEAN = np.array([0.485, 0.456, 0.406], np.float32)
STD = np.array([0.229, 0.224, 0.225], np.float32)
SIZE = 224
THRESHOLDS = (0.2, 0.3, 0.4, 0.5, 0.6, 0.7)


# ---------------------------------------------------------------- 前處理
def _tup(s):
    return [float(v) for v in s.strip('()').split(',') if v.strip()]


def make_roi(video_path, row):
    """單一樣本 -> 224x224 uint8 灰階 ROI；影片讀不到回傳 None。"""
    c = cv2.VideoCapture(video_path)
    mx = None
    while True:
        ok, f = c.read()
        if not ok:
            break
        g = cv2.cvtColor(f, cv2.COLOR_BGR2GRAY)
        mx = g if mx is None else np.maximum(mx, g)
    c.release()
    if mx is None:
        return None
    xs, ys, dx, dy = (_tup(row[k]) for k in ('x', 'y', 'dx', 'dy'))
    px = xs + [a + b for a, b in zip(xs, dx)]
    py = ys + [a + b for a, b in zip(ys, dy)]
    x1, y1, x2, y2 = int(min(px)), int(min(py)), int(max(px)), int(max(py))
    roi = ev.crop_roi(mx, x1, y1, x2, y2, ev.plan_roi_size(x2 - x1, y2 - y1))
    interp = cv2.INTER_LINEAR if roi.shape[0] < SIZE else cv2.INTER_AREA
    return cv2.resize(roi, (SIZE, SIZE), interpolation=interp)


def _work(a):
    path, row = a
    return make_roi(path, row)


def preprocess(root, cache):
    os.makedirs(cache, exist_ok=True)
    rows = list(csv.DictReader(open(os.path.join(root, 'cr_dataset/dataset.csv'), encoding='utf-8'), delimiter=';'))
    jobs = [(os.path.join(root, 'cr_dataset/raw/samples', r['class'], r['sample_id'] + '.mp4'), r) for r in rows]
    with Pool(max(1, (os.cpu_count() or 2) - 1)) as p:
        rois = p.map(_work, jobs, chunksize=64)
    keep = [i for i, r in enumerate(rois) if r is not None]
    print(f'有效樣本 {len(keep)}/{len(rows)}')
    X = np.stack([rois[i] for i in keep])
    rs = [rows[i] for i in keep]
    y = np.array([0 if r['class'] == 'meteor' else 1 for r in rs], np.int8)  # 0 = 流星
    test = np.array([r['subset'] == 'test' for r in rs])
    sub = np.array([r['subclass'] or 'other' for r in rs])
    ids = np.array([r['sample_id'] for r in rs])
    np.savez_compressed(os.path.join(cache, 'nightsky_roi.npz'), X=X, y=y, test=test, sub=sub, ids=ids)


def load_cache(cache):
    d = np.load(os.path.join(cache, 'nightsky_roi.npz'))
    return d['X'], d['y'], d['test'], d['sub']


def to_input(X):
    """uint8 [N,224,224] -> float32 [N,224,224,3]，ImageNet 標準化。"""
    x = X.astype(np.float32)[..., None] / 255.0
    return (np.repeat(x, 3, -1) - MEAN) / STD


# ---------------------------------------------------------------- 訓練
def build_model():
    import tensorflow as tf
    base = tf.keras.applications.MobileNetV3Small(
        input_shape=(SIZE, SIZE, 3), include_top=False, weights='imagenet',
        include_preprocessing=False, pooling='avg')
    x = tf.keras.layers.Dropout(0.2)(base.output)
    out = tf.keras.layers.Dense(2, name='logits')(x)  # logits，index 0 = 流星
    return tf.keras.Model(base.input, out)


def augment(img):
    """img: float32 [B,224,224,1]，0..255。回傳已標準化的 [B,224,224,3]。"""
    import tensorflow as tf
    B = tf.shape(img)[0]
    # 90 度旋轉（整批同一個 k，批次間隨機）與翻轉
    img = tf.image.rot90(img, k=tf.random.uniform([], 0, 4, tf.int32))
    img = tf.image.random_flip_left_right(img)
    img = tf.image.random_flip_up_down(img)
    # 外框位置與大小小幅抖動：隨機裁切框（縮放 0.85~1.15、平移 ±8%）再縮回 224
    s = tf.random.uniform([B], 0.85, 1.15)
    cx = 0.5 + tf.random.uniform([B], -0.08, 0.08)
    cy = 0.5 + tf.random.uniform([B], -0.08, 0.08)
    h = s / 2
    boxes = tf.stack([cy - h, cx - h, cy + h, cx + h], 1)
    img = tf.image.crop_and_resize(img, boxes, tf.range(B), (SIZE, SIZE), extrapolation_value=0.0)
    # 亮度／對比抖動與雜訊
    c = tf.random.uniform([B, 1, 1, 1], 0.7, 1.4)
    b = tf.random.uniform([B, 1, 1, 1], -20.0, 20.0)
    m = tf.reduce_mean(img, [1, 2, 3], keepdims=True)
    img = (img - m) * c + m + b
    img += tf.random.normal(tf.shape(img), 0.0, 1.0) * tf.random.uniform([B, 1, 1, 1], 0.0, 6.0)
    img = tf.clip_by_value(img, 0.0, 255.0) / 255.0
    img = tf.repeat(img, 3, -1)
    return (img - MEAN) / STD


def train(cache, out, minutes, batch, lr):
    import tensorflow as tf
    os.makedirs(out, exist_ok=True)
    X, y, test, _ = load_cache(cache)
    idx = np.where(~test)[0]
    rng = np.random.RandomState(0)
    rng.shuffle(idx)
    nv = len(idx) // 10
    vi, ti = idx[:nv], idx[nv:]
    Xtr = X[ti][..., None]; ytr = y[ti].astype(np.int32)
    Xva = to_input(X[vi]); yva = y[vi]
    print(f'train {len(ti)} / val {len(vi)}')

    ds = tf.data.Dataset.from_tensor_slices((Xtr, ytr)).shuffle(4096, reshuffle_each_iteration=True) \
        .repeat().batch(batch, drop_remainder=True) \
        .map(lambda a, b: (augment(tf.cast(a, tf.float32)), b), num_parallel_calls=4).prefetch(2)
    steps_per_epoch = len(ti) // batch
    model = build_model()
    deadline = time.time() + minutes * 60

    class Budget(tf.keras.callbacks.Callback):
        """超過時間預算就在 epoch 結束或批次中停止。"""
        def on_train_batch_end(self, step, logs=None):
            if time.time() > deadline:
                self.model.stop_training = True

    # 時間預算估算：先量測前幾步速度，依此決定總步數，讓餘弦退火能收斂
    model.compile(tf.keras.optimizers.Adam(lr), tf.keras.losses.SparseCategoricalCrossentropy(from_logits=True),
                  metrics=['accuracy'])
    it = iter(ds)
    t0 = time.time()
    for _ in range(5):
        xb, yb = next(it)
        model.train_on_batch(xb, yb)
    t0 = time.time()
    for _ in range(10):
        xb, yb = next(it)
        model.train_on_batch(xb, yb)
    sps = 10 / (time.time() - t0)
    total = int(sps * minutes * 60 * 0.92)  # 預留驗證與存檔時間
    spe = steps_per_epoch // 2  # 每 "半個 epoch" 驗證一次
    n_ep = max(1, int(total / spe))
    print(f'{sps:.2f} step/s -> 總步數 {n_ep * spe}（約 {n_ep * spe / steps_per_epoch:.1f} epoch）')
    sched = tf.keras.optimizers.schedules.CosineDecay(lr, n_ep * spe, alpha=0.01)
    model.compile(tf.keras.optimizers.Adam(sched), tf.keras.losses.SparseCategoricalCrossentropy(from_logits=True),
                  metrics=['accuracy'])
    ckpt = tf.keras.callbacks.ModelCheckpoint(os.path.join(out, 'best.weights.h5'), monitor='val_accuracy',
                                              save_best_only=True, save_weights_only=True)
    model.fit(ds, steps_per_epoch=spe, epochs=n_ep, validation_data=(Xva, yva), callbacks=[ckpt, Budget()],
              verbose=2)
    model.load_weights(os.path.join(out, 'best.weights.h5'))
    model.save(os.path.join(out, 'model.keras'))


# ---------------------------------------------------------------- 轉換
def convert(out, cache, n_check=100):
    import tensorflow as tf
    from ai_edge_litert.interpreter import Interpreter
    model = tf.keras.models.load_model(os.path.join(out, 'model.keras'))
    # 固定 batch=1，輸入 [1,224,224,3]
    inp = tf.keras.Input(batch_shape=(1, SIZE, SIZE, 3))
    fixed = tf.keras.Model(inp, model(inp, training=False))
    conv = tf.lite.TFLiteConverter.from_keras_model(fixed)
    path = os.path.join(out, 'nightsky_mnv3s.tflite')
    open(path, 'wb').write(conv.convert())
    print('tflite 大小', os.path.getsize(path), 'bytes')
    X, y, test, _ = load_cache(cache)
    sel = np.random.RandomState(1).choice(len(X), n_check, replace=False)
    it = Interpreter(model_path=path); it.allocate_tensors()
    i = it.get_input_details()[0]; o = it.get_output_details()[0]
    print('輸入', i['shape'], '輸出', o['shape'])
    xs = to_input(X[sel])
    ref = model.predict(xs, verbose=0)
    got = np.concatenate([(it.set_tensor(i['index'], xs[k:k + 1]), it.invoke(), it.get_tensor(o['index']))[2]
                          for k in range(n_check)])
    print(f'Keras vs TFLite 最大 logits 差 {np.abs(ref - got).max():.2e}，argmax 一致 {(ref.argmax(1) == got.argmax(1)).mean():.2f}')


# ---------------------------------------------------------------- 評估 (a)
def tflite_scores(path, X):
    from ai_edge_litert.interpreter import Interpreter
    it = Interpreter(model_path=path, num_threads=4); it.allocate_tensors()
    i = it.get_input_details()[0]; o = it.get_output_details()[0]
    xs = to_input(X)
    res = []
    for k in range(len(xs)):
        it.set_tensor(i['index'], xs[k:k + 1]); it.invoke()
        lg = it.get_tensor(o['index'])[0].astype(np.float64)
        e = np.exp(lg - lg.max()); res.append((e / e.sum())[0])
    return np.array(res)


def evaluate(cache, models):
    X, y, test, sub = load_cache(cache)
    Xt, yt, st = X[test], y[test], sub[test]
    pos = yt == 0
    print(f'test：流星 {pos.sum()}，非流星 {(~pos).sum()}')
    for m in models:
        sc = tflite_scores(m, Xt)
        print(f'== {os.path.basename(m)}')
        for t in THRESHOLDS:
            pred = sc >= t
            tp = (pred & pos).sum(); fp = (pred & ~pos).sum()
            subs = {k: int((pred & ~pos & (st == k)).sum()) for k in ('plane', 'birds', 'clouds', 'trees', 'rain', 'light', 'other')}
            print(f'thr={t}: 召回 {tp / pos.sum():.3f} ({tp}/{pos.sum()}) 誤報率 {fp / (~pos).sum():.3f} ({fp}/{(~pos).sum()}) '
                  f'精確率 {tp / max(tp + fp, 1):.3f} 誤報子類 {subs}')


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('cmd', choices=['preprocess', 'train', 'convert', 'eval', 'all'])
    ap.add_argument('--root'); ap.add_argument('--cache'); ap.add_argument('--out')
    ap.add_argument('--model', action='append')
    ap.add_argument('--minutes', type=float, default=60)
    ap.add_argument('--batch', type=int, default=32)
    ap.add_argument('--lr', type=float, default=1e-3)
    a = ap.parse_args()
    if a.cmd in ('preprocess', 'all'):
        preprocess(a.root, a.cache)
    if a.cmd in ('train', 'all'):
        train(a.cache, a.out, a.minutes, a.batch, a.lr)
    if a.cmd in ('convert', 'all'):
        convert(a.out, a.cache)
    if a.cmd in ('eval', 'all'):
        evaluate(a.cache, a.model or [os.path.join(a.out, 'nightsky_mnv3s.tflite')])


if __name__ == '__main__':
    main()
