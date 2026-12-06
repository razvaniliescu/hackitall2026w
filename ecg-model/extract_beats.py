"""Extracts heartbeats once, with the backend's own code (Miruna's ceas.batai_ceas -> extrage_batai),
so the CNN sees exactly what PCA+LDA sees: 175-sample beats (0.25 s before to 0.45 s after R, 250 Hz),
z-normalised.

Sources:
  CODE-15%  <code15 dir>/code15_partN.npz (from prepare_code15.py); exams with AF / RBBB / LBBB skipped
  ECG-ID    backend-stub/ecg-id (500 Hz -> 250 Hz), test only
  watch     backend-stub/ecg-samples (team's Pixel Watch ECGs), test only. Medical data: the output stays
            local, in the cache folder, never in git.

Output: <cache>/beats_<source>.npz with
  beats float16 (n_beats x 175), rec (n_beats,) index of the recording each beat comes from,
  and per recording: person, session/date, masked fraction, amplitude (mV), n_beats.

usage: python extract_beats.py --code15 C:/Users/Razvan/code15_leadI --cache C:/Users/Razvan/code15_leadI/cache
"""
import argparse
import glob
import os
import sys
import time
from concurrent.futures import ProcessPoolExecutor

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
BACKEND = os.path.join(HERE, "..", "backend-stub")
sys.path.insert(0, BACKEND)


def beats_of(x):
    import ceas
    b, masked = ceas.batai_ceas(np.asarray(x, float), 250)
    amp = ceas.amplitudine(np.asarray(x, float), 250) if len(b) else 0.0
    return b.astype(np.float16), float(masked), float(amp)


def _code15_chunk(args):
    path, idx = args
    z = np.load(path)
    sig, off = z["signal"], z["offsets"]
    return [beats_of(sig[off[i]:off[i + 1]].astype(np.float32)) for i in idx]


def save(out, results, meta):
    beats = [r[0] for r in results]
    np.savez(out, beats=np.concatenate([b for b in beats if len(b)] or [np.empty((0, 175), np.float16)]),
             rec=np.concatenate([np.full(len(b), i) for i, b in enumerate(beats)]).astype(np.int32),
             masked=np.array([r[1] for r in results]), amp=np.array([r[2] for r in results]),
             n_beats=np.array([len(b) for b in beats]), **meta)
    print(f"{os.path.basename(out)}: {len(results)} recordings, {sum(len(b) for b in beats)} beats, "
          f"{np.mean([len(b) > 0 for b in beats]):.0%} with beats", flush=True)


def code15(src, cache, workers):
    out = os.path.join(cache, "beats_code15.npz")
    if os.path.exists(out):
        return print("beats_code15.npz exists")
    results, meta = [], {k: [] for k in ("person", "exam_id", "age", "is_male", "normal_ecg")}
    for path in sorted(glob.glob(os.path.join(src, "code15_part*.npz")),
                       key=lambda p: int(os.path.basename(p)[11:-4])):
        t = time.time()
        z = np.load(path)
        keep = np.flatnonzero(~(z["af"] | z["rbbb"] | z["lbbb"]))
        chunks = [(path, c) for c in np.array_split(keep, workers * 4)]
        with ProcessPoolExecutor(workers) as ex:
            for r in ex.map(_code15_chunk, chunks):
                results += r
        for k, col in (("person", "patient_id"), ("exam_id", "exam_id"), ("age", "age"),
                       ("is_male", "is_male"), ("normal_ecg", "normal_ecg")):
            meta[k].append(z[col][keep])
        print(f"  {os.path.basename(path)}: {len(keep)} exams, {time.time() - t:.0f} s", flush=True)
    save(out, results, {k: np.concatenate(v) for k, v in meta.items()})


def ecgid(cache):
    out = os.path.join(cache, "beats_ecgid.npz")
    if os.path.exists(out):
        return print("beats_ecgid.npz exists")
    from scipy.signal import resample_poly
    import ecg_source as es
    results, person, rec_no, date = [], [], [], []
    for p, recs in es.ecgid_records().items():
        for r in recs:
            mv, _ = es.load_ecgid(p, r)
            results.append(beats_of(resample_poly(mv, 1, 2)))
            with open(os.path.join(es.ECGID_DIR, f"Person_{p:02d}", f"rec_{r}.hea")) as f:
                date.append(next((l.split(":", 1)[1].strip() for l in f if "ECG date" in l), ""))
            person.append(p)
            rec_no.append(r)
    save(out, results, {"person": np.array(person), "rec_no": np.array(rec_no), "date": np.array(date)})


def watch(cache):
    out = os.path.join(cache, "beats_watch.npz")
    import ecg_source as es
    results, person, name = [], [], []
    for who, recs in es.team_recordings().items():
        for f, mv, fs in recs:
            results.append(beats_of(mv))
            person.append(who)
            name.append(f)
    save(out, results, {"person": np.array(person), "filename": np.array(name)})


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--code15", required=True)
    ap.add_argument("--cache", required=True)
    ap.add_argument("--workers", type=int, default=max(1, (os.cpu_count() or 4) - 2))
    a = ap.parse_args()
    os.makedirs(a.cache, exist_ok=True)
    import ecg_source as es
    if os.path.isdir(es.ECGID_DIR):
        ecgid(a.cache)
    else:
        print(f"ECG-ID not found at {es.ECGID_DIR}: skipped")
    if os.path.isdir(es.SAMPLES_DIR):
        watch(a.cache)      # always redone: the team may have added recordings
    else:
        print("no watch recordings here (expected on the cluster): skipped")
    code15(a.code15, a.cache, a.workers)
