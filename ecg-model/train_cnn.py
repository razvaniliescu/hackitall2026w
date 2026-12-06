"""Trains a 1D CNN that turns heartbeats into a person "fingerprint" (embedding), to replace PCA+LDA.

Input: the beats from extract_beats.py (Miruna's beat extraction: 175 samples, z-normalised, 250 Hz).
Model: residual 1D CNN, beat -> 128-d vector; a recording = normalised mean of its beats' vectors;
       two recordings are compared by cosine, as with PCA+LDA.
Training (contrastive, InfoNCE): each batch item is a patient seen twice:
  - patients with 2+ exams: 4 beats from one exam vs 4 beats from ANOTHER exam (often years apart)
  - patients with 1 exam:  two disjoint-ish sets of 4 beats from that exam
  every other patient in the batch is a stranger. Augmentation: R-peak jitter, time stretch around R
  (heart-rate change), noise, baseline wander.
Model selection: CODE-15% patients held out of training (cross-exam EER).
Tests (never used for training or selection): ECG-ID (same protocol as eval_ecgid.py: 1 reference
recording, unseen people) and the team's Pixel Watch recordings.

usage: python train_cnn.py --cache C:/Users/Razvan/code15_leadI/cache --out runs/cnn_v1
Runs the same on the HPC (CUDA); --epochs / --batch to change the length.
"""
import argparse
import json
import os
import time

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

L = 175
R_POS = 62           # R peak index inside the beat (0.25 s * 250 Hz)


# ---------------------------------------------------------------------------- model

class Block(nn.Module):
    def __init__(self, cin, cout, stride):
        super().__init__()
        self.c1 = nn.Conv1d(cin, cout, 7, stride, 3, bias=False)
        self.b1 = nn.BatchNorm1d(cout)
        self.c2 = nn.Conv1d(cout, cout, 7, 1, 3, bias=False)
        self.b2 = nn.BatchNorm1d(cout)
        self.skip = (nn.Sequential(nn.Conv1d(cin, cout, 1, stride, bias=False), nn.BatchNorm1d(cout))
                     if stride != 1 or cin != cout else nn.Identity())

    def forward(self, x):
        y = F.relu(self.b1(self.c1(x)))
        return F.relu(self.b2(self.c2(y)) + self.skip(x))


class BeatNet(nn.Module):
    """beat (N, 175) -> L2-normalised embedding (N, dim). Keeps position (flatten, no global pooling):
    where a wave sits relative to R is part of the identity."""

    def __init__(self, dim=128, width=32):
        super().__init__()
        w = width
        self.stem = nn.Sequential(nn.Conv1d(1, w, 7, 1, 3, bias=False), nn.BatchNorm1d(w), nn.ReLU())
        self.blocks = nn.Sequential(Block(w, w, 1), Block(w, 2 * w, 2), Block(2 * w, 4 * w, 2),
                                    Block(4 * w, 8 * w, 2))
        with torch.no_grad():
            n = self.blocks(self.stem(torch.zeros(1, 1, L))).numel()
        self.head = nn.Sequential(nn.Flatten(), nn.Dropout(0.2), nn.Linear(n, dim), nn.BatchNorm1d(dim))

    def forward(self, x):
        return F.normalize(self.head(self.blocks(self.stem(x.unsqueeze(1)))), dim=1)


def recording_embedding(model, beats, chunk=4096):
    """Normalised mean of the beat embeddings: one fingerprint per recording."""
    outs = [model(beats[i:i + chunk]) for i in range(0, len(beats), chunk)]
    return F.normalize(torch.cat(outs).mean(0), dim=0)


# ---------------------------------------------------------------------------- data

class Recordings:
    """Beats of many recordings, on the GPU, grouped by recording."""

    def __init__(self, path, device):
        z = np.load(path, allow_pickle=False)
        self.z = z
        self.beats = torch.from_numpy(z["beats"].astype(np.float32)).to(device)
        n = z["n_beats"]
        self.n_beats = n
        self.start = np.concatenate([[0], np.cumsum(n)[:-1]])
        self.person = z["person"]
        self.masked = z["masked"]

    def beats_of(self, i):
        return self.beats[self.start[i]:self.start[i] + self.n_beats[i]]


def augment(x, gen):
    """x (N, 175). R-peak jitter, time stretch around R, noise, baseline wander, then z-normalise again."""
    n, dev = len(x), x.device
    pos = torch.linspace(-1, 1, L, device=dev).expand(n, L)
    r = -1 + 2 * R_POS / (L - 1)
    stretch = 1 + (torch.rand(n, 1, device=dev, generator=gen) - 0.5) * 0.2      # +-10 %
    shift = (torch.rand(n, 1, device=dev, generator=gen) - 0.5) * 2 * (4 / L)     # +-4 samples
    src = r + (pos - r) * stretch + shift
    grid = torch.stack([src, torch.zeros_like(src)], -1).unsqueeze(1)             # (N, 1, L, 2)
    y = F.grid_sample(x.view(n, 1, 1, L), grid, align_corners=True, padding_mode="border").view(n, L)
    t = torch.linspace(0, 0.7, L, device=dev)
    wander = (torch.rand(n, 1, device=dev, generator=gen) * 0.3) * torch.sin(
        2 * np.pi * (torch.rand(n, 1, device=dev, generator=gen) * 0.5) * t
        + torch.rand(n, 1, device=dev, generator=gen) * 6.28)
    y = y + wander + torch.randn(n, L, device=dev, generator=gen) * 0.05
    return (y - y.mean(1, keepdim=True)) / (y.std(1, keepdim=True) + 1e-6)


def sample_beats(rec, idx, k, gen, dev):
    """k random beats from each recording in idx -> (len(idx), k, 175)."""
    idx = np.asarray(idx)
    start = torch.as_tensor(rec.start[idx], device=dev).unsqueeze(1)
    n = torch.as_tensor(rec.n_beats[idx], device=dev).unsqueeze(1)
    pick = (torch.rand(len(idx), k, device=dev, generator=gen) * n).long()
    return rec.beats[(start + pick).view(-1)].view(len(idx), k, L)


# ---------------------------------------------------------------------------- evaluation

def eer_and_frr(gen_scores, imp_scores, far_target=0.005):
    """(EER, owner-rejection rate at the threshold where strangers are accepted <= far_target, threshold)."""
    g, i = np.sort(np.asarray(gen_scores, float)), np.sort(np.asarray(imp_scores, float))
    ts = np.unique(np.concatenate([g, i]))
    far = 1 - np.searchsorted(i, ts, side="left") / len(i)     # share of strangers with score >= t
    frr = np.searchsorted(g, ts, side="left") / len(g)          # share of owners with score < t
    k = np.argmin(np.abs(far - frr))
    ok = np.flatnonzero(far <= far_target)
    t_far = ts[ok[0]] if len(ok) else ts[-1]
    return float((far[k] + frr[k]) / 2), float((g < t_far).mean()), float(t_far)


@torch.no_grad()
def embed_many(model, rec, idx, chunk=16384):
    """Fingerprints of many recordings at once: embeds all their beats in big batches, then averages."""
    idx = np.asarray(idx)
    rows = np.concatenate([np.arange(rec.start[i], rec.start[i] + rec.n_beats[i]) for i in idx])
    owner = torch.as_tensor(np.repeat(np.arange(len(idx)), rec.n_beats[idx]), device=rec.beats.device)
    rows = torch.as_tensor(rows, device=rec.beats.device)
    e = torch.cat([model(rec.beats[rows[j:j + chunk]]) for j in range(0, len(rows), chunk)])
    s = torch.zeros(len(idx), e.shape[1], device=e.device).index_add_(0, owner, e)
    return F.normalize(s, dim=1)


@torch.no_grad()
def eval_code15(model, rec, val_people, far_target=0.005):
    """Held-out CODE-15% patients: first exam = reference, later exams = probes."""
    model.eval()
    people = list(val_people)
    R = embed_many(model, rec, [val_people[p][0] for p in people])
    probe_idx = [e for p in people for e in val_people[p][1:]]
    own = np.array([j for j, p in enumerate(people) for _ in val_people[p][1:]])
    P = embed_many(model, rec, probe_idx)
    S = (P @ R.T).cpu().numpy()
    gen = S[np.arange(len(own)), own]
    # strangers: a fixed random sample of 1 M (probe, other person's reference) pairs
    r = np.random.default_rng(1)
    pi, rj = r.integers(0, len(own), 1_000_000), r.integers(0, len(people), 1_000_000)
    keep = rj != own[pi]
    return eer_and_frr(gen, S[pi[keep], rj[keep]], far_target)


@torch.no_grad()
def eval_ecgid(model, rec):
    """Same protocol as eval_ecgid.py: usable = 8+ beats and <=35% artefact; reference = first usable
    record of each person, probes = their other records; every other person's probes are strangers."""
    model.eval()
    z = rec.z
    usable = (rec.n_beats >= 8) & (rec.masked <= 0.35)
    by_p = {}
    for i in np.flatnonzero(usable):
        by_p.setdefault(int(rec.person[i]), []).append(i)
    by_p = {p: v for p, v in by_p.items() if len(v) >= 2}
    emb = {i: recording_embedding(model, rec.beats_of(i)) for v in by_p.values() for i in v}
    gen, same_day, imp = [], [], []
    for p, v in by_p.items():
        ref = emb[v[0]]
        for q, w in by_p.items():
            for i in w[1:]:
                s = float(emb[i] @ ref)
                if q == p:
                    gen.append(s)
                    same_day.append(z["date"][i] == z["date"][v[0]])
                else:
                    imp.append(s)
    eer, frr, t = eer_and_frr(gen, imp)
    g, sd = np.array(gen), np.array(same_day)
    return {"eer": eer, "frr_at_far0.5": frr, "threshold": t,
            "frr_same_day": float((g[sd] < t).mean()), "frr_other_day": float((g[~sd] < t).mean()),
            "owner_tries": len(gen), "stranger_tries": len(imp)}


@torch.no_grad()
def eval_watch(model, rec):
    """Team's Pixel Watch ECGs: each recording vs the fingerprint of the person's other recordings
    (leave-one-out, like Miruna's evaluare.py) and vs every other person."""
    model.eval()
    ok = np.flatnonzero(rec.n_beats >= 20)
    people = sorted(set(rec.person[ok]))
    gen, imp = [], []
    for i in ok:
        e = recording_embedding(model, rec.beats_of(i))
        for p in people:
            others = [j for j in ok if rec.person[j] == p and j != i]
            if not others:
                continue
            ref = F.normalize(torch.stack([recording_embedding(model, rec.beats_of(j)) for j in others]).mean(0), dim=0)
            (gen if p == rec.person[i] else imp).append(float(e @ ref))
    return {"same_person_min": min(gen), "stranger_max": max(imp), "gap": min(gen) - max(imp),
            "same_person": len(gen), "strangers": len(imp)}


# ---------------------------------------------------------------------------- training

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--cache", required=True)
    ap.add_argument("--out", default="runs/cnn_v1")
    ap.add_argument("--epochs", type=int, default=40)
    ap.add_argument("--steps", type=int, default=200, help="steps per epoch")
    ap.add_argument("--batch", type=int, default=768, help="patients per step")
    ap.add_argument("--k", type=int, default=4, help="beats per view")
    ap.add_argument("--lr", type=float, default=2e-3)
    ap.add_argument("--temp", type=float, default=0.07)
    ap.add_argument("--dim", type=int, default=128)
    ap.add_argument("--width", type=int, default=32)
    ap.add_argument("--multi-share", type=float, default=0.5, help="share of each batch from 2+-exam patients")
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--amp", action="store_true", help="bfloat16 autocast (A100/H100/RTX 50xx)")
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    dev = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    torch.manual_seed(a.seed)
    rng = np.random.default_rng(a.seed)
    gen = torch.Generator(device=dev).manual_seed(a.seed)

    code = Recordings(os.path.join(a.cache, "beats_code15.npz"), dev)
    def optional(name):   # the watch ECGs are medical data: they stay on the laptop, not on the cluster
        path = os.path.join(a.cache, name)
        return Recordings(path, dev) if os.path.exists(path) else None
    ecgid, watch = optional("beats_ecgid.npz"), optional("beats_watch.npz")
    if torch.cuda.is_available():
        print(f"GPU: {torch.cuda.get_device_name(0)}", flush=True)
    torch.backends.cudnn.benchmark = True

    # patients -> recordings with 3+ beats
    by_p = {}
    for i in np.flatnonzero(code.n_beats >= 3):
        by_p.setdefault(int(code.person[i]), []).append(i)
    multi = [p for p, v in by_p.items() if len(v) >= 2]
    val = set(rng.choice(multi, size=len(multi) // 10, replace=False).tolist())
    val_people = {p: by_p[p] for p in val}
    train_multi = [p for p in multi if p not in val]
    train_single = [p for p, v in by_p.items() if len(v) == 1]
    print(f"CODE-15%: {len(by_p)} patients ({len(multi)} with 2+ exams); training on {len(train_multi)} "
          f"multi-exam + {len(train_single)} single-exam, {len(val)} held out for selection", flush=True)

    if len(train_multi) < a.batch * a.multi_share or len(train_single) < a.batch:
        raise SystemExit(f"too little data for --batch {a.batch}: {len(train_multi)} multi-exam and "
                         f"{len(train_single)} single-exam patients (prepare more CODE-15% parts, or lower --batch)")
    model = BeatNet(a.dim, a.width).to(dev)
    print(f"model: {sum(p.numel() for p in model.parameters()) / 1e6:.2f} M parameters, device {dev}", flush=True)
    opt = torch.optim.AdamW(model.parameters(), lr=a.lr, weight_decay=1e-4)
    total = a.epochs * a.steps
    sched = torch.optim.lr_scheduler.OneCycleLR(opt, a.lr, total_steps=total, pct_start=0.1)
    n_multi = int(a.batch * a.multi_share)
    best, log = None, []

    for epoch in range(1, a.epochs + 1):
        model.train()
        t0, losses = time.time(), []
        for _ in range(a.steps):
            pm = rng.choice(train_multi, n_multi, replace=False)
            ps = rng.choice(train_single, a.batch - n_multi, replace=False)
            va, vb = [], []
            for p in pm:                                    # two different exams of the same patient
                i, j = rng.choice(by_p[p], 2, replace=False)
                va.append(i)
                vb.append(j)
            for p in ps:                                    # two beat sets of the only exam
                va.append(by_p[p][0])
                vb.append(by_p[p][0])
            xa = sample_beats(code, va, a.k, gen, dev)
            xb = sample_beats(code, vb, a.k, gen, dev)
            x = augment(torch.cat([xa, xb]).view(-1, L), gen)
            with torch.autocast(dev.type, dtype=torch.bfloat16, enabled=a.amp):
                e = model(x).float().view(2 * a.batch, a.k, -1).mean(1)
            e = F.normalize(e, dim=1)
            ea, eb = e[:a.batch], e[a.batch:]
            logits = ea @ eb.T / a.temp
            target = torch.arange(a.batch, device=dev)
            loss = (F.cross_entropy(logits, target) + F.cross_entropy(logits.T, target)) / 2
            opt.zero_grad(set_to_none=True)
            loss.backward()
            opt.step()
            sched.step()
            losses.append(loss.item())
        val_eer, val_frr, _ = eval_code15(model, code, val_people)
        ei = eval_ecgid(model, ecgid) if ecgid else None
        w = eval_watch(model, watch) if watch else None
        row = {"epoch": epoch, "loss": float(np.mean(losses)), "code15_val_eer": val_eer,
               "code15_val_frr_at_far0.5": val_frr, "ecgid": ei, "watch": w, "seconds": time.time() - t0}
        log.append(row)
        flag = ""
        if best is None or val_eer < best:
            best = val_eer
            torch.save({"state": model.state_dict(), "args": vars(a), "epoch": epoch, "row": row},
                       os.path.join(a.out, "best.pt"))
            flag = "  <- best (CODE val)"
        txt = f"ep {epoch:3d}  loss {row['loss']:.3f}  CODE-val EER {100 * val_eer:5.2f}%"
        if ei:
            txt += (f"  |  ECG-ID EER {100 * ei['eer']:5.2f}%  FRR@FAR0.5% {100 * ei['frr_at_far0.5']:5.1f}% "
                    f"(same day {100 * ei['frr_same_day']:4.1f} / other {100 * ei['frr_other_day']:4.1f})")
        if w:
            txt += f"  |  watch gap {w['gap']:+.2f}"
        print(f"{txt}  |  {row['seconds']:.0f} s{flag}", flush=True)
        with open(os.path.join(a.out, "log.json"), "w") as f:
            json.dump(log, f, indent=1)
    print(f"done. best CODE-val EER {100 * best:.2f}%  model: {os.path.join(a.out, 'best.pt')}")


if __name__ == "__main__":
    main()
