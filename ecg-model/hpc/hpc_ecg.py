"""ECG recognition model on the FEP cluster: one entry point for every step, run inside the
pytorch_24.08.sif apptainer (see hpc_ecg.sh, which wraps each step in the right Slurm job).

Steps (each can be rerun: finished work is skipped):
  check     environment: Python, PyTorch, CUDA/GPU, packages, data and paths
  download  CODE-15% from Zenodo (record 4916206, CC BY 4.0): exams.csv + exams_partN.zip.
            Needs internet: run it on the login node (compute nodes usually have none).
  prepare   per part: unzip -> lead I at 250 Hz (prepare_code15.py) -> delete the unpacked .hdf5
            (and the .zip unless --keep-zips), then extract beats for all parts (extract_beats.py).
            Peak disk use is about one part (~4 GB unpacked), not the whole dataset (~70 GB).
  train     train_cnn.py on the beats; any extra arguments go to train_cnn.py
            (e.g. --epochs 60 --batch 2048 --width 64).

Layout under --root (default ~/ecg), the same as in the HumanKey repo so the imports work:
  ecg-model/            this code (prepare_code15.py, extract_beats.py, train_cnn.py, hpc/)
  backend-stub/         ceas.py, ecg_recunoastere.py, ecg_source.py (Miruna's beat extraction)
  backend-stub/ecg-id/  PhysioNet ECG-ID (test set; public)
  data/raw/             downloads (temporary)    data/code15_leadI/  converted parts
  data/cache/           beats_*.npz              runs/<name>/        log.json, best.pt
The team's watch ECGs are medical data and are not uploaded: on the cluster the model is tested on
ECG-ID only; the watch test is run on the laptop.
"""
import argparse
import importlib
import os
import shutil
import subprocess
import sys
import time
import urllib.request
import zipfile

ZENODO = "https://zenodo.org/records/4916206/files/{name}?download=1"
N_PARTS = 18


def paths(root):
    root = os.path.abspath(os.path.expanduser(root))
    d = {"root": root, "model": os.path.join(root, "ecg-model"),
         "backend": os.path.join(root, "backend-stub"),
         "ecgid": os.path.join(root, "backend-stub", "ecg-id", "ecg-id-database-1.0.0"),
         "raw": os.path.join(root, "data", "raw"), "leadI": os.path.join(root, "data", "code15_leadI"),
         "cache": os.path.join(root, "data", "cache"), "runs": os.path.join(root, "runs")}
    for k in ("raw", "leadI", "cache", "runs"):
        os.makedirs(d[k], exist_ok=True)
    return d


def parts_arg(s):
    """'0-17', '6-17' or '0,3,5' -> list of part numbers."""
    out = []
    for piece in s.split(","):
        a, _, b = piece.partition("-")
        out += list(range(int(a), int(b or a) + 1))
    return out


# ---------------------------------------------------------------------------- check

def check(p, need_gpu, need=("numpy", "scipy", "torch", "h5py")):
    ok = True
    print(f"python {sys.version.split()[0]} at {sys.executable}")
    for mod in ("numpy", "scipy", "torch", "h5py"):
        try:
            m = importlib.import_module(mod)
            print(f"  {mod:6} {getattr(m, '__version__', '?')}")
        except ImportError:
            ok = ok and mod not in need
            print(f"  {mod:6} MISSING -> inside the container: pip install --user {mod}"
                  + ("" if mod in need else "  (not needed for this step)"))
    try:
        import torch
        if torch.cuda.is_available():
            print(f"  CUDA {torch.version.cuda}, GPU: {torch.cuda.get_device_name(0)}, "
                  f"{torch.cuda.get_device_properties(0).total_memory / 2**30:.0f} GB, "
                  f"bf16 {'yes' if torch.cuda.is_bf16_supported() else 'no'}")
        else:
            print("  no GPU visible" + (" (needed for training: run via sbatch, apptainer exec --nv)"
                                        if need_gpu else ""))
            ok = ok and not need_gpu
    except ImportError:
        pass
    for k in ("model", "backend", "ecgid"):
        there = os.path.isdir(p[k])
        print(f"  {k:8} {'ok' if there else 'MISSING'}  {p[k]}")
        ok = ok and (there or k == "ecgid")
    for f in ("ceas.py", "ecg_recunoastere.py", "ecg_source.py"):
        if not os.path.exists(os.path.join(p["backend"], f)):
            ok = False
            print(f"  MISSING {os.path.join(p['backend'], f)}")
    have = sorted(f for f in os.listdir(p["leadI"]) if f.endswith(".npz"))
    print(f"  converted CODE-15% parts: {len(have)}/{N_PARTS}; beats cache: "
          f"{sorted(f for f in os.listdir(p['cache']) if f.endswith('.npz')) or 'none'}")
    free = shutil.disk_usage(p["root"]).free / 2**30
    print(f"  free disk at {p['root']}: {free:.0f} GB")
    print("check: OK" if ok else "check: problems above")
    return ok


# ---------------------------------------------------------------------------- download

def fetch(url, dest):
    """Download with resume (.part file) and a progress line every ~10 %."""
    tmp = dest + ".part"
    have = os.path.getsize(tmp) if os.path.exists(tmp) else 0
    req = urllib.request.Request(url, headers={"Range": f"bytes={have}-"} if have else {})
    with urllib.request.urlopen(req, timeout=60) as r:
        if have and r.status != 206:            # server ignored the range: start over
            have = 0
        total = have + int(r.headers.get("Content-Length", 0))
        with open(tmp, "ab" if have else "wb") as f:
            done, mark, t0 = have, 0, time.time()
            while chunk := r.read(1 << 22):
                f.write(chunk)
                done += len(chunk)
                if total and done * 10 // total > mark:
                    mark = done * 10 // total
                    print(f"    {os.path.basename(dest)} {100 * done / total:3.0f}%  "
                          f"{(done - have) / 2**20 / max(time.time() - t0, 1e-3):.0f} MB/s", flush=True)
    os.replace(tmp, dest)


def download(p, parts):
    csv_path = os.path.join(p["raw"], "exams.csv")
    if not os.path.exists(csv_path):
        print("exams.csv")
        fetch(ZENODO.format(name="exams.csv"), csv_path)
    for i in parts:
        if os.path.exists(os.path.join(p["leadI"], f"code15_part{i}.npz")):
            print(f"part {i}: already converted")
            continue
        z = os.path.join(p["raw"], f"exams_part{i}.zip")
        if os.path.exists(z):
            print(f"part {i}: already downloaded")
            continue
        print(f"part {i}: downloading")
        fetch(ZENODO.format(name=f"exams_part{i}.zip"), z)


# ---------------------------------------------------------------------------- prepare

def run(cmd, cwd):
    print("+ " + " ".join(cmd), flush=True)
    subprocess.run(cmd, cwd=cwd, check=True)


def prepare(p, parts, keep_zips, workers):
    csv_path = os.path.join(p["raw"], "exams.csv")
    if not os.path.exists(csv_path):
        sys.exit(f"{csv_path} missing: run the download step first (on the login node)")
    for i in parts:
        out = os.path.join(p["leadI"], f"code15_part{i}.npz")
        if os.path.exists(out):
            continue
        z = os.path.join(p["raw"], f"exams_part{i}.zip")
        if not os.path.exists(z):
            print(f"part {i}: not downloaded, skipped")
            continue
        work = os.path.join(p["raw"], f"unzip_{i}")
        os.makedirs(work, exist_ok=True)
        print(f"part {i}: unzipping", flush=True)
        with zipfile.ZipFile(z) as zf:
            zf.extractall(work)
        run([sys.executable, "prepare_code15.py", "--csv", csv_path, "--parts", work, "--out", p["leadI"]],
            p["model"])
        shutil.rmtree(work)                       # the 4 GB .hdf5 is not needed anymore
        if not keep_zips:
            os.remove(z)
    # beats are re-extracted when new parts were converted since the last extraction
    beats = os.path.join(p["cache"], "beats_code15.npz")
    newest = max((os.path.getmtime(os.path.join(p["leadI"], f)) for f in os.listdir(p["leadI"])
                  if f.endswith(".npz")), default=0)
    if os.path.exists(beats) and os.path.getmtime(beats) < newest:
        os.remove(beats)
    run([sys.executable, "extract_beats.py", "--code15", p["leadI"], "--cache", p["cache"],
         "--workers", str(workers)], p["model"])


# ---------------------------------------------------------------------------- train

def train(p, name, extra):
    if not os.path.exists(os.path.join(p["cache"], "beats_code15.npz")):
        sys.exit("no beats cache: run the prepare step first")
    out = os.path.join(p["runs"], name)
    if os.path.exists(os.path.join(out, "best.pt")) and "--force" not in extra:
        sys.exit(f"{out} already has a trained model; choose another --name (or pass --force)")
    extra = [x for x in extra if x != "--force"]
    run([sys.executable, "-u", "train_cnn.py", "--cache", p["cache"], "--out", out, "--amp", *extra], p["model"])


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("step", choices=["check", "download", "prepare", "train"])
    ap.add_argument("--root", default=os.environ.get("ECG_ROOT", "~/ecg"))
    ap.add_argument("--parts", type=parts_arg, default=list(range(N_PARTS)), help="e.g. 0-17 or 6-17")
    ap.add_argument("--keep-zips", action="store_true")
    ap.add_argument("--workers", type=int, default=int(os.environ.get("SLURM_CPUS_PER_TASK", os.cpu_count() or 4)))
    ap.add_argument("--name", default=os.environ.get("RUN_NAME", "cnn_full"), help="run folder under runs/")
    a, extra = ap.parse_known_args()
    p = paths(a.root)
    if a.step == "check":
        sys.exit(0 if check(p, need_gpu=False) else 1)
    if a.step == "download":
        download(p, a.parts)
    elif a.step == "prepare":
        if not check(p, need_gpu=False, need=("numpy", "scipy", "h5py")):
            sys.exit("environment check failed")
        prepare(p, a.parts, a.keep_zips, a.workers)
    else:
        if not check(p, need_gpu=True, need=("numpy", "scipy", "torch")):
            sys.exit("environment check failed")
        train(p, a.name, extra)


if __name__ == "__main__":
    main()
