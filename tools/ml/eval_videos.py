# SPDX-License-Identifier: MPL-2.0
"""Evaluate the meteor classifier (TFLite) on candidates found in videos.

The ROI crop logic (plan_roi_size / crop_roi) is ported from MetDetPy
`MetLib/imgproc.py` (MPL-2.0, https://github.com/LilacMeteorObservatory/MetDetPy).
This file is therefore licensed under MPL-2.0.

Pipeline (mirrors the Android app):
  detect (blur + frame difference + Hough lines + tracker)
  -> max-stack of unblurred 640-wide gray frames over [start-250ms, end+250ms]
  -> ROI crop -> 224x224 -> TFLite (NHWC float32) -> softmax -> class 0 (METEOR)

Usage:
    python eval_videos.py <model.tflite> [--threshold 0.4] <video> [<video> ...]
"""
import argparse
import math
import os

import cv2
import numpy as np
from ai_edge_litert.interpreter import Interpreter

PAD_MS = 250


def angle(s):
    return math.degrees(math.atan2(s[3] - s[1], s[2] - s[0])) % 180


def adiff(a, b):
    d = abs(a - b) % 180
    return min(d, 180 - d)


class Tracker:
    def __init__(s, minlen, maxev=3000, minf=3, maxd=12, maxa=12):
        s.minlen = minlen; s.maxev = maxev; s.minf = minf; s.maxd = maxd; s.maxa = maxa
        s.open = []; s.nid = 1; s.out = []

    def fit(s, ev):
        pts = np.array([p for _, sg in ev['segs'] for p in ((sg[0], sg[1]), (sg[2], sg[3]))], float)
        c = pts.mean(0); d = pts - c
        sxx = (d[:, 0] ** 2).sum(); syy = (d[:, 1] ** 2).sum(); sxy = (d[:, 0] * d[:, 1]).sum()
        th = math.radians(angle(ev['segs'][0][1])) if sxx + syy < 1e-9 else 0.5 * math.atan2(2 * sxy, sxx - syy)
        return c, math.cos(th), math.sin(th)

    def process(s, t, segs, iv):
        gap = max(250, 2.5 * iv); close = max(400, 3 * iv)
        for sg in segs:
            best = None; bd = 1e9
            for ev in s.open:
                if t - ev['last'] > gap:
                    continue
                c, dx, dy = s.fit(ev); fa = math.degrees(math.atan2(dy, dx)) % 180
                if adiff(angle(sg), fa) > s.maxa:
                    continue
                mx = (sg[0] + sg[2]) / 2; my = (sg[1] + sg[3]) / 2
                d = abs(-(mx - c[0]) * dy + (my - c[1]) * dx)
                if d > s.maxd:
                    continue
                if d < bd:
                    bd = d; best = ev
            if best is None:
                best = {'id': s.nid, 'start': t, 'last': t, 'segs': [], 'frames': 0, 'long': False}
                s.nid += 1; s.open.append(best)
            if not best['segs'] or best['segs'][-1][0] != t:
                best['frames'] += 1
            best['segs'].append((t, sg)); best['last'] = t
            if not best['long'] and best['last'] - best['start'] > s.maxev:
                best['long'] = True
        for ev in list(s.open):
            if t - ev['last'] > close:
                s.open.remove(ev); s.close(ev, iv)

    def close(s, ev, iv):
        if ev['long']:
            return
        if ev['frames'] < (1 if iv > 100 else s.minf):
            return
        c, dx, dy = s.fit(ev)
        pr = [(x - c[0]) * dx + (y - c[1]) * dy for _, sg in ev['segs'] for x, y in ((sg[0], sg[1]), (sg[2], sg[3]))]
        if max(pr) - min(pr) < s.minlen:
            return
        xs = [v for _, sg in ev['segs'] for v in (sg[0], sg[2])]
        ys = [v for _, sg in ev['segs'] for v in (sg[1], sg[3])]
        s.out.append(dict(start=ev['start'], end=ev['last'], frames=ev['frames'],
                          bbox=(min(xs), min(ys), max(xs), max(ys))))

    def flush(s, iv):
        for ev in s.open:
            s.close(ev, iv)
        s.open = []


def detect(path, Mms=120):
    c = cv2.VideoCapture(path); fps = c.get(cv2.CAP_PROP_FPS); iv = 1000 / fps
    K = max(3, min(math.ceil(500 / iv), 8)); M = max(1, min(8, round(Mms / iv)))
    kern = cv2.getStructuringElement(cv2.MORPH_RECT, (2, 2)); hist = []; dq = []; i = 0; tr = None
    while True:
        ok, fr = c.read()
        if not ok:
            break
        g = cv2.cvtColor(fr, cv2.COLOR_BGR2GRAY); h = int(round(g.shape[0] * 640 / g.shape[1]))
        b = cv2.GaussianBlur(cv2.resize(g, (640, h), interpolation=cv2.INTER_AREA), (3, 3), 0)
        if tr is None:
            tr = Tracker(0.04 * min(640, h))  # 與 APP 預設 minLineFraction 0.04 一致
        t = i * iv; i += 1
        if len(hist) < K:
            hist.append(b); tr.process(t, [], iv); continue
        d = cv2.subtract(b, np.max(np.stack(hist[-K:]), axis=0))
        _, bn = cv2.threshold(d, 12, 255, cv2.THRESH_BINARY); op = cv2.morphologyEx(bn, cv2.MORPH_OPEN, kern)
        if cv2.countNonZero(op) > 0.02 * 640 * h:
            hist = [b]; dq = []; tr.process(t, [], iv); continue
        dq.append(d); dq = dq[-M:]; acc = np.max(np.stack(dq), axis=0)
        m, sd = cv2.meanStdDev(acc); thr = max(12, m[0][0] + 4 * sd[0][0])
        _, bn = cv2.threshold(acc, thr, 255, cv2.THRESH_BINARY); op = cv2.morphologyEx(bn, cv2.MORPH_OPEN, kern)
        L = cv2.HoughLinesP(op, 1, np.pi / 180, 8, minLineLength=0.02 * min(640, h), maxLineGap=4)  # 票數 8、單段門檻為軌跡門檻一半，與 FrameDetector 一致
        segs = [] if L is None else [tuple(map(float, x)) for x in L.reshape(-1, 4)]
        segs = sorted(segs, key=lambda s: -math.hypot(s[2] - s[0], s[3] - s[1])); kept = []
        for sg in segs:
            if any(adiff(angle(sg), angle(k)) < 10 and min(math.hypot(sg[a] - k[b], sg[a + 1] - k[b + 1])
                                                          for a in (0, 2) for b in (0, 2)) < 8 for k in kept):
                continue
            kept.append(sg)
        tr.process(t, kept, iv)
        hist.append(b); hist = hist[-K:]
    tr.flush(iv)
    return tr.out, iv


def stacks(path, cands, iv):
    """Max-stack of unblurred 640-wide gray frames over [start-PAD, end+PAD]."""
    c = cv2.VideoCapture(path); i = 0; res = [None] * len(cands)
    while True:
        ok, fr = c.read()
        if not ok:
            break
        t = i * iv; i += 1
        need = [k for k, e in enumerate(cands) if e['start'] - PAD_MS <= t <= e['end'] + PAD_MS]
        if not need:
            continue
        g = cv2.cvtColor(fr, cv2.COLOR_BGR2GRAY); H, W = g.shape
        g = cv2.resize(g, (640, int(round(H * 640 / W))), interpolation=cv2.INTER_AREA)
        for k in need:
            res[k] = g.copy() if res[k] is None else np.maximum(res[k], g)
    return res


def plan_roi_size(w, h, canvas=224, min_side=224, scale=1.2, target_long=64, floor=32):
    box_long = max(w, h, 1.0); desired = int(math.ceil(canvas * box_long / target_long))
    crop = min(max(desired, floor), min_side)
    crop = max(crop, int(math.ceil(scale * box_long)), int(math.ceil(scale * min(w, h))))
    return max(1, crop)


def crop_roi(img, x1, y1, x2, y2, size):
    cx = (x1 + x2) / 2; cy = (y1 + y2) / 2
    l = int(math.floor(cx - size / 2)); t = int(math.floor(cy - size / 2))
    roi = np.zeros((size, size) + img.shape[2:], img.dtype)
    sx1, sy1 = max(0, l), max(0, t); sx2 = min(img.shape[1], l + size); sy2 = min(img.shape[0], t + size)
    if sx2 > sx1 and sy2 > sy1:
        roi[sy1 - t:sy2 - t, sx1 - l:sx2 - l] = img[sy1:sy2, sx1:sx2]
    return roi


class Classifier:
    MEAN = np.array([0.485, 0.456, 0.406], np.float32)
    STD = np.array([0.229, 0.224, 0.225], np.float32)

    def __init__(s, path):
        s.it = Interpreter(model_path=path, num_threads=2); s.it.allocate_tensors()
        s.i = s.it.get_input_details()[0]; s.o = s.it.get_output_details()[0]

    def meteor_score(s, roi_gray):
        interp = cv2.INTER_LINEAR if roi_gray.shape[0] < 224 else cv2.INTER_AREA
        r = cv2.resize(roi_gray, (224, 224), interpolation=interp)
        x = (np.repeat(r[..., None], 3, 2).astype(np.float32) / 255.0 - s.MEAN) / s.STD
        s.it.set_tensor(s.i['index'], x[None].astype(np.float32)); s.it.invoke()
        lg = s.it.get_tensor(s.o['index'])[0].astype(np.float64)
        e = np.exp(lg - lg.max()); return float((e / e.sum())[0])


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('model'); ap.add_argument('videos', nargs='+')
    ap.add_argument('--threshold', type=float, default=0.4)
    a = ap.parse_args()
    clf = Classifier(a.model)
    for p in a.videos:
        cands, iv = detect(p); st = stacks(p, cands, iv)
        print(f"== {os.path.basename(p)}: {len(cands)} 個候選")
        for e, img in zip(cands, st):
            if img is None:
                continue
            bx = [int(v) for v in e['bbox']]  # 截斷取整，與 MetDetPy 一致
            w = bx[2] - bx[0]; h = bx[3] - bx[1]
            sc = clf.meteor_score(crop_roi(img, *bx, plan_roi_size(w, h)))
            print(f"  t={e['start'] / 1000:6.2f}-{e['end'] / 1000:6.2f}s f={e['frames']:2d} "
                  f"box={bx} meteor={sc:.2f} -> {'流星' if sc >= a.threshold else '否決'}")


if __name__ == '__main__':
    main()
