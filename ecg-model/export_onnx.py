"""Exports a trained BeatNet (train_cnn.py) to ONNX for the backend, and calibrates its threshold.

Output (in --out, normally backend-stub/):
  ecg_cnn.onnx        beats (N, 175) float32 -> embeddings (N, dim), L2-normalised per beat
  ecg_cnn.json        threshold + where it came from, so the backend needs no PyTorch

The threshold is chosen on the CODE-15% patients held out during training (strangers accepted <= 0.5 %),
not on ECG-ID or the watch, so those stay independent tests.

usage: python export_onnx.py --run C:/Users/Razvan/code15_leadI/runs/cnn_v1 --cache C:/Users/Razvan/code15_leadI/cache
       --out ../backend-stub
"""
import argparse
import json
import os

import numpy as np
import torch

import train_cnn as T


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--run", required=True)
    ap.add_argument("--cache", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--far", type=float, default=0.005)
    a = ap.parse_args()
    ck = torch.load(os.path.join(a.run, "best.pt"), map_location="cpu", weights_only=False)
    args = ck["args"]
    model = T.BeatNet(args["dim"], args["width"])
    model.load_state_dict(ck["state"])
    model.eval()

    # --- threshold on the held-out CODE-15% patients (same split as in training: same seed)
    dev = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    code = T.Recordings(os.path.join(a.cache, "beats_code15.npz"), dev)
    rng = np.random.default_rng(args["seed"])
    by_p = {}
    for i in np.flatnonzero(code.n_beats >= 3):
        by_p.setdefault(int(code.person[i]), []).append(i)
    multi = [p for p, v in by_p.items() if len(v) >= 2]
    val = set(rng.choice(multi, size=len(multi) // 10, replace=False).tolist())
    m = model.to(dev)
    eer, frr, thr = T.eval_code15(m, code, {p: by_p[p] for p in val}, far_target=a.far)
    print(f"CODE-15% held-out: EER {100 * eer:.2f}%, at strangers accepted <= {100 * a.far:.1f}%: "
          f"threshold {thr:.3f}, owners rejected {100 * frr:.1f}%")

    # --- ONNX export
    model = model.cpu()
    onnx_path = os.path.join(a.out, "ecg_cnn.onnx")
    x = torch.randn(64, T.L)
    torch.onnx.export(model, (x,), onnx_path, input_names=["beats"], output_names=["embeddings"],
                      dynamic_axes={"beats": {0: "n"}, "embeddings": {0: "n"}}, opset_version=17,
                      dynamo=False)
    import onnxruntime as ort
    sess = ort.InferenceSession(onnx_path, providers=["CPUExecutionProvider"])
    test = torch.from_numpy(np.load(os.path.join(a.cache, "beats_ecgid.npz"))["beats"][:500].astype(np.float32))
    with torch.no_grad():
        ref = model(test).numpy()
    got = sess.run(None, {"beats": test.numpy()})[0]
    print(f"ONNX vs PyTorch: max difference {np.abs(ref - got).max():.2e} on 500 real beats")
    meta = {"threshold": round(thr, 4), "far_target": a.far, "code15_val_eer": round(eer, 4),
            "code15_val_frr": round(frr, 4), "epoch": ck["epoch"], "dim": args["dim"], "width": args["width"],
            "trained_on": "CODE-15% parts 0-5 (lead I, AF/RBBB/LBBB excluded)",
            "input": "beats from ecg_recunoastere.extrage_batai via ceas.batai_ceas: 175 samples, z-normalised"}
    with open(os.path.join(a.out, "ecg_cnn.json"), "w") as f:
        json.dump(meta, f, indent=2)
    print(f"saved {onnx_path} ({os.path.getsize(onnx_path) / 1e6:.1f} MB) and ecg_cnn.json")


if __name__ == "__main__":
    main()
