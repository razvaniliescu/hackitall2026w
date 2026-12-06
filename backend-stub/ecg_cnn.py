"""ECG recognition with the 1D CNN trained on CODE-15% (HumanKey/ecg-model/train_cnn.py), run with
onnxruntime (no PyTorch needed here).

Input: beats from Miruna's pipeline (ceas.batai_ceas -> ecg_recunoastere.extrage_batai): 175 samples,
z-normalised. Each beat -> 128-d vector; a recording (or a set of reference recordings) -> the
normalised mean of its beats' vectors. Two fingerprints are compared by cosine: 1 = identical.
Files: ecg_cnn.onnx (the network) and ecg_cnn.json (threshold calibrated on held-out CODE-15% patients,
strangers accepted <= 0.5 %; see export_onnx.py).
"""
import json
import os

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
MODEL_FILE = os.path.join(HERE, "ecg_cnn.onnx")
META_FILE = os.path.join(HERE, "ecg_cnn.json")


class CnnModel:
    def __init__(self, model_file=MODEL_FILE, meta_file=META_FILE):
        import onnxruntime as ort
        opts = ort.SessionOptions()
        opts.log_severity_level = 3
        self.session = ort.InferenceSession(model_file, opts, providers=["CPUExecutionProvider"])
        with open(meta_file, encoding="utf-8") as f:
            self.meta = json.load(f)
        self.threshold = float(self.meta["threshold"])

    def fingerprint(self, beats):
        """(n, 175) beats -> normalised mean embedding."""
        b = np.asarray(beats, dtype=np.float32)
        e = self.session.run(None, {"beats": b})[0].mean(axis=0)
        return e / (np.linalg.norm(e) + 1e-12)

    def similarity(self, beats, reference_beats):
        return float(self.fingerprint(beats) @ self.fingerprint(reference_beats))
