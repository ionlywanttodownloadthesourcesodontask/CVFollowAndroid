#!/usr/bin/env python3
"""Export YOLO11s-pose to TFLite for the app, and check the export against PyTorch.

Run from an empty working folder (Ultralytics downloads weights and writes the export there),
in a Python 3.12 environment with: torch (CPU), ultralytics, tensorflow-cpu, onnx2tf & co.

    python export_pose_model.py --assets <repo>/app/src/main/assets

Produces yolo11s-pose_384x640_float32.tflite: input [1, 384, 640, 3] RGB float 0..1 (NHWC),
output [1, 56, 5040] (cx, cy, w, h, score, 17 x (x, y, visibility)), no NMS. The app runs it on
the Qualcomm NPU in FP16. 384x640 fits 16:9 landscape camera frames with little padding.

Licence: Ultralytics YOLO models are AGPL-3.0.
"""
import argparse
import shutil
from pathlib import Path

import numpy as np

MODEL = "yolo11s-pose.pt"
IMGSZ = (384, 640)  # (height, width)
OUT_NAME = "yolo11s-pose_384x640_float32.tflite"


def letterbox(img_rgb, h, w):
    """Same fit as the app: keep aspect ratio, centre, pad with grey 114."""
    ih, iw = img_rgb.shape[:2]
    s = min(w / iw, h / ih)
    nw, nh = round(iw * s), round(ih * s)
    import cv2
    resized = cv2.resize(img_rgb, (nw, nh), interpolation=cv2.INTER_LINEAR)
    out = np.full((h, w, 3), 114, np.uint8)
    px, py = (w - nw) / 2, (h - nh) / 2
    out[int(py):int(py) + nh, int(px):int(px) + nw] = resized
    return out, s, int(px), int(py)


def decode(out, s, px, py, h, w, score_thr=0.5, iou_thr=0.6):
    """Python twin of the app's PoseDecoder."""
    c, n = out.shape
    normalized = out[0].max() <= 2.0
    sx, sy = (w, h) if normalized else (1, 1)
    keep = np.where(out[4] >= score_thr)[0]
    dets = []
    for i in keep:
        cx, cy, bw, bh = out[0, i] * sx, out[1, i] * sy, out[2, i] * sx, out[3, i] * sy
        box = [(cx - bw / 2 - px) / s, (cy - bh / 2 - py) / s, (cx + bw / 2 - px) / s, (cy + bh / 2 - py) / s]
        kp = out[5:, i].reshape(17, 3).copy()
        kp[:, 0] = (kp[:, 0] * sx - px) / s
        kp[:, 1] = (kp[:, 1] * sy - py) / s
        dets.append((float(out[4, i]), np.array(box), kp))
    dets.sort(key=lambda d: -d[0])

    def iou(a, b):
        ix = max(0, min(a[2], b[2]) - max(a[0], b[0]))
        iy = max(0, min(a[3], b[3]) - max(a[1], b[1]))
        inter = ix * iy
        return inter / ((a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - inter)

    kept = []
    for d in dets:
        if all(iou(k[1], d[1]) <= iou_thr for k in kept):
            kept.append(d)
    return kept, normalized


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--assets", required=True, help="the app's assets folder")
    args = ap.parse_args()

    from ultralytics import YOLO
    from ultralytics.utils import ASSETS
    import cv2

    model = YOLO(MODEL)
    # Ultralytics' own TFLite/LiteRT export only runs on Linux/macOS, so go via ONNX + onnx2tf
    # (the route Ultralytics itself used before). ONNX output coordinates are in input pixels.
    onnx_path = Path(model.export(format="onnx", imgsz=IMGSZ, opset=17, simplify=True, nms=False))
    import onnx2tf
    out_dir = Path("tflite_out")
    # onnx2tf wants sample input data; give it a local image rather than letting it download one.
    bus = cv2.cvtColor(cv2.imread(str(ASSETS / "bus.jpg")), cv2.COLOR_BGR2RGB)
    sample, *_ = letterbox(bus, *IMGSZ)
    np.save("sample_input.npy", sample[None].astype(np.float32))
    # It also checks the conversion with this fixed-name file, downloading it if missing;
    # write it ourselves (20 small images, values 0..1, no pickle).
    small = cv2.resize(bus, (128, 128)).astype(np.float32) / 255.0
    np.save("calibration_image_sample_data_20x128x128x3_float32.npy", np.repeat(small[None], 20, axis=0))
    onnx2tf.convert(
        input_onnx_file_path=str(onnx_path),
        output_folder_path=str(out_dir),
        custom_input_op_name_np_data_path=[["images", "sample_input.npy", [[[[0, 0, 0]]]], [[[[255, 255, 255]]]]]],
        not_use_onnxsim=True,
        verbosity="error",
        # Plain convolutions instead of grouped ones: friendlier to the NPU delegate.
        disable_group_convolution=True,
        enable_batchmatmul_unfold=True,
    )
    tflite = next(out_dir.glob("*_float32.tflite"))
    print("Exported:", tflite, f"{tflite.stat().st_size / 1e6:.1f} MB")

    # --- Check the TFLite file the way the app uses it ---
    try:
        from ai_edge_litert.interpreter import Interpreter
    except ImportError:
        import tensorflow as tf
        Interpreter = tf.lite.Interpreter
    interp = Interpreter(model_path=str(tflite))
    interp.allocate_tensors()
    inp, outp = interp.get_input_details()[0], interp.get_output_details()[0]
    print("Input ", inp["shape"], inp["dtype"], "| Output", outp["shape"], outp["dtype"])

    img = cv2.cvtColor(cv2.imread(str(ASSETS / "bus.jpg")), cv2.COLOR_BGR2RGB)
    h, w = IMGSZ
    lb, s, px, py = letterbox(img, h, w)
    interp.set_tensor(inp["index"], (lb.astype(np.float32) / 255.0)[None])
    interp.invoke()
    out = interp.get_tensor(outp["index"])[0]
    print(f"x-centre range {out[0].min():.3f}..{out[0].max():.3f}  score max {out[4].max():.3f}")
    ours, normalized = decode(out, s, px, py, h, w)
    print(f"Coordinates normalised: {normalized}; people found: {len(ours)}")

    # Reference: the original PyTorch model on the *same* input tensor, decoded the same way, so
    # any difference is conversion error (not resizing differences). Compared in model-input pixels.
    import torch
    with torch.no_grad():
        t_in = torch.from_numpy(lb.astype(np.float32) / 255.0).permute(2, 0, 1)[None]
        t_out = model.model.float().eval()(t_in)
        t_out = (t_out[0] if isinstance(t_out, (list, tuple)) else t_out)[0].numpy()
    ref, _ = decode(t_out, 1.0, 0, 0, h, w)
    ours_in, _ = decode(out, 1.0, 0, 0, h, w)
    print(f"PyTorch reference: {len(ref)} people")
    worst_box = worst_kp = worst_score = 0.0
    for score, box, kp in ours_in:
        j = int(np.argmin([np.abs(r[1] - box).sum() for r in ref]))
        r_score, r_box, r_kp = ref[j]
        worst_score = max(worst_score, abs(score - r_score))
        worst_box = max(worst_box, float(np.abs(r_box - box).max()))
        confident = (r_kp[:, 2] > 0.5) & (kp[:, 2] > 0.5)
        if confident.any():
            worst_kp = max(worst_kp, float(np.abs(r_kp[confident, :2] - kp[confident, :2]).max()))
        print(f"  score {score:.3f} (ref {r_score:.3f}) box {np.round(box, 1)}  ref {np.round(r_box, 1)}")
    print(f"Max difference vs PyTorch (model-input pixels, {w}x{h}): score {worst_score:.4f}, "
          f"box {worst_box:.2f} px, confident keypoints {worst_kp:.2f} px")
    ok = len(ours_in) == len(ref) and worst_score < 0.01 and worst_box < 1.0 and worst_kp < 1.0
    print("CHECK", "PASSED" if ok else "FAILED")

    dest = Path(args.assets) / OUT_NAME
    dest.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(tflite, dest)
    print("Copied to", dest)
    if not ok:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
