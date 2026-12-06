#!/usr/bin/env python3
"""Export the OSNet person re-identification model to TFLite for the app, and check it.

Run from an empty working folder, in the same Python 3.12 environment as export_pose_model.py
plus `boxmot` (only used for the OSNet network definition) and `gdown`:

    python export_reid_model.py --assets <repo>/app/src/main/assets

Produces osnet_x1_0_msmt17_256x128_float32.tflite: input [1, 256, 128, 3] RGB (NHWC), already
normalised with ImageNet mean/std; output [1, 512] appearance features (L2-normalise them and
compare with cosine similarity). The app runs it on the Qualcomm NPU in FP16.

Weights: torchreid model zoo, OSNet x1.0 trained on MSMT17 (code MIT; the dataset is for
research use).
"""
import argparse
import shutil
from pathlib import Path

import numpy as np

WEIGHTS_URL = "https://drive.google.com/uc?id=112EMUfBPYeYg70w-syK6V6Mx8-Qb9Q1M"
WEIGHTS = "osnet_x1_0_msmt17.pt"
H, W = 256, 128
OUT_NAME = "osnet_x1_0_msmt17_256x128_float32.tflite"
MEAN = np.array([0.485, 0.456, 0.406], np.float32)
STD = np.array([0.229, 0.224, 0.225], np.float32)


def preprocess(crop_rgb):
    """Same as the app: resize the person crop to 128x256 (no padding), RGB, ImageNet-normalise."""
    import cv2
    x = cv2.resize(crop_rgb, (W, H), interpolation=cv2.INTER_LINEAR).astype(np.float32) / 255.0
    return (x - MEAN) / STD


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--assets", required=True, help="the app's assets folder")
    args = ap.parse_args()

    import cv2
    import torch
    from boxmot.reid.backbones.families.osnet.variants import osnet_x1_0

    if not Path(WEIGHTS).exists():
        import gdown
        gdown.download(WEIGHTS_URL, WEIGHTS, quiet=True)
    # weights_only=True: load tensors only, never run code from the downloaded file.
    ckpt = torch.load(WEIGHTS, map_location="cpu", weights_only=True)
    state = ckpt.get("state_dict", ckpt)
    state = {k.removeprefix("module."): v for k, v in state.items() if "classifier" not in k}
    model = osnet_x1_0(num_classes=1000, pretrained=False, loss="softmax")
    missing, unexpected = model.load_state_dict(state, strict=False)
    missing = [k for k in missing if "classifier" not in k]
    if missing or unexpected:
        raise SystemExit(f"Weights don't match the network: missing={missing[:5]} unexpected={unexpected[:5]}")
    model.eval()
    print(f"Loaded {WEIGHTS}: {sum(p.numel() for p in model.parameters()) / 1e6:.2f} M parameters")

    onnx_path = Path("osnet_x1_0_msmt17.onnx")
    torch.onnx.export(
        model, torch.zeros(1, 3, H, W), str(onnx_path), opset_version=17,
        input_names=["images"], output_names=["features"], dynamo=False,
    )

    # Person crops from the Ultralytics sample image (4 people), via the pose model's boxes.
    from ultralytics import YOLO
    from ultralytics.utils import ASSETS
    bus = cv2.cvtColor(cv2.imread(str(ASSETS / "bus.jpg")), cv2.COLOR_BGR2RGB)
    boxes = YOLO("yolo11s-pose.pt").predict(str(ASSETS / "bus.jpg"), conf=0.5, verbose=False)[0].boxes.xyxy.numpy()
    crops = [bus[int(y1):int(y2), int(x1):int(x2)] for x1, y1, x2, y2 in boxes]
    inputs = np.stack([preprocess(c) for c in crops])  # NHWC

    import onnx2tf
    np.save("sample_input.npy", inputs[:1])
    small = cv2.resize(bus, (128, 128)).astype(np.float32) / 255.0  # see export_pose_model.py
    np.save("calibration_image_sample_data_20x128x128x3_float32.npy", np.repeat(small[None], 20, axis=0))
    out_dir = Path("tflite_reid")
    onnx2tf.convert(
        input_onnx_file_path=str(onnx_path),
        output_folder_path=str(out_dir),
        # Already-normalised input: mean 0, std 1.
        custom_input_op_name_np_data_path=[["images", "sample_input.npy", [[[[0, 0, 0]]]], [[[[1, 1, 1]]]]]],
        verbosity="error",
        disable_group_convolution=True,
    )
    tflite = next(out_dir.glob("*_float32.tflite"))
    print("Exported:", tflite, f"{tflite.stat().st_size / 1e6:.1f} MB")

    # --- Check: TFLite features vs PyTorch features on the same crops ---
    try:
        from ai_edge_litert.interpreter import Interpreter
    except ImportError:
        import tensorflow as tf
        Interpreter = tf.lite.Interpreter
    interp = Interpreter(model_path=str(tflite))
    interp.allocate_tensors()
    inp, outp = interp.get_input_details()[0], interp.get_output_details()[0]
    print("Input ", inp["shape"], "| Output", outp["shape"])

    def norm(v):
        return v / np.linalg.norm(v, axis=-1, keepdims=True)

    tfl = []
    for x in inputs:
        interp.set_tensor(inp["index"], x[None].astype(np.float32))
        interp.invoke()
        tfl.append(interp.get_tensor(outp["index"])[0])
    tfl = norm(np.array(tfl))
    with torch.no_grad():
        ref = norm(model(torch.from_numpy(inputs).permute(0, 3, 1, 2)).numpy())
    agreement = (tfl * ref).sum(1)
    print("Cosine(TFLite, PyTorch) per crop:", np.round(agreement, 5))
    sim = tfl @ tfl.T
    print("Similarity between the", len(crops), "different people (should be well below 1):")
    print(np.round(sim, 2))
    ok = agreement.min() > 0.999
    print("CHECK", "PASSED" if ok else "FAILED")

    dest = Path(args.assets) / OUT_NAME
    shutil.copyfile(tflite, dest)
    print("Copied to", dest)
    if not ok:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
