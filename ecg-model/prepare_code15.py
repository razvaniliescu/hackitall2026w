"""Converts CODE-15% (Zenodo) to compact lead-I files for training an ECG-recognition model.

Input : exams.csv + exams_partN.hdf5 (tracings: exams x 4096 x 12 leads, 400 Hz, zero-padded; lead I = 0)
Output: <out>/code15_partN.npz per part, with
          signal   float16, all exams' lead I at 250 Hz (the watch's rate), mV, concatenated
          offsets  int64, exam i = signal[offsets[i]:offsets[i+1]]
          exam_id, patient_id, age, is_male, normal_ecg, af, rbbb, lbbb (one per exam)
Parts are converted one at a time; a part that is already converted is skipped, so it can be rerun
after downloading more parts. Each part's .hdf5 can be deleted after its .npz exists.

usage: python prepare_code15.py --csv C:/Users/Razvan/Downloads/exams.csv --parts C:/Users/Razvan --out C:/Users/Razvan/code15_leadI
"""
import argparse
import glob
import os
import time

import csv

import h5py
import numpy as np
from scipy.signal import resample_poly

FS_IN, FS_OUT = 400, 250
BLOCK = 1000


def trim(x):
    """Removes the zero padding at both ends (7 s exams are padded to 4096 samples)."""
    nz = np.flatnonzero(x)
    return x[nz[0]:nz[-1] + 1] if len(nz) else x[:0]


def convert(h5, meta, out):
    with h5py.File(h5, "r") as f:
        ids = f["exam_id"][:]
        tr = f["tracings"]
        sigs, rows = [], []
        for start in range(0, len(ids), BLOCK):
            block = tr[start:start + BLOCK, :, 0]          # lead I only
            for j, x in enumerate(block):
                eid = int(ids[start + j])
                if eid == 0 or eid not in meta:                # padding rows at the end of a part
                    continue
                x = trim(x)
                if len(x) < 5 * FS_IN:                         # under 5 s: skip
                    continue
                sigs.append(resample_poly(x, 5, 8).astype(np.float16))   # 400 -> 250 Hz
                rows.append(eid)
    col = lambda k, t: np.array([t(meta[e][k]) for e in rows])  # noqa: E731
    flag = lambda v: v.strip().lower() == "true"                 # noqa: E731
    offsets = np.concatenate([[0], np.cumsum([len(s) for s in sigs])])
    np.savez(out, signal=np.concatenate(sigs), offsets=offsets, exam_id=np.array(rows),
             patient_id=col("patient_id", int), age=col("age", int), is_male=col("is_male", flag),
             normal_ecg=col("normal_ecg", flag), af=col("AF", flag), rbbb=col("RBBB", flag),
             lbbb=col("LBBB", flag))
    return len(rows)


def load_meta(path):
    """exams.csv -> {exam_id: row} (csv module only, no pandas needed)."""
    with open(path, newline="", encoding="utf-8") as f:
        return {int(r["exam_id"]): r for r in csv.DictReader(f)}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--csv", required=True)
    ap.add_argument("--parts", required=True, help="folder searched (recursively) for exams_part*.hdf5")
    ap.add_argument("--out", required=True)
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    meta = load_meta(a.csv)
    files = sorted(glob.glob(os.path.join(a.parts, "**", "exams_part*.hdf5"), recursive=True),
                   key=lambda p: int(os.path.basename(p)[10:-5]))
    print(f"{len(files)} part files found")
    for h5 in files:
        name = os.path.basename(h5)[:-5].replace("exams_", "code15_")
        out = os.path.join(a.out, name + ".npz")
        if os.path.exists(out):
            print(f"{name}: already converted")
            continue
        t = time.time()
        n = convert(h5, meta, out + ".tmp.npz")
        os.replace(out + ".tmp.npz", out)
        print(f"{name}: {n} exams, {os.path.getsize(out) / 1e6:.0f} MB, {time.time() - t:.0f} s", flush=True)


if __name__ == "__main__":
    main()
