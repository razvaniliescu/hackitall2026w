"""Where the bank gets ECG recordings from.

google        Real recordings from the Pixel Watch's ECG app, pulled from the Google Health API with
              google_health.py (Miruna's client). One-time login:  python ecg_source.py login
              Check it works:  python ecg_source.py list
              Needs google_client.json (the OAuth client JSON from Google Cloud console, "web" or
              "installed") next to this file; the login writes google_token.json. Both are secrets.
              ecg-export's credentials.json / token.json have the same format and can be copied here.
files:<name>  Rehearsal with the team's real Pixel Watch recordings in ecg-samples/ (labelled in
              etichete.csv): <name> plays the owner, the others are strangers.
sim:<n>       Rehearsal with ECG-ID dataset person <n> as the owner (ecg-id/, PhysioNet).

Each recording is a dict: {id, start (epoch s), samples (mV), fs (Hz), bpm, classification, source}.
"""
import base64
import csv
import hashlib
import http.server
import json
import os
import random
import secrets
import sys
import time
import urllib.parse
import urllib.request
import webbrowser
from datetime import datetime, timezone

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
CLIENT_FILE = os.path.join(HERE, "google_client.json")
TOKEN_FILE = os.path.join(HERE, "google_token.json")
SAMPLES_DIR = os.path.join(HERE, "ecg-samples")
ECGID_DIR = os.path.join(HERE, "ecg-id", "ecg-id-database-1.0.0")
SCOPE = "https://www.googleapis.com/auth/googlehealth.ecg.readonly"
AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
TOKEN_URL = "https://oauth2.googleapis.com/token"


def rfc3339(epoch):
    return datetime.fromtimestamp(epoch, timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def parse_time(s):
    return datetime.fromisoformat(s.replace("Z", "+00:00")).timestamp()


# ---------------------------------------------------------------------------- Google Health API

class GoogleHealthSource:
    name = "Google Health API (Pixel Watch ECG app)"

    def __init__(self):
        import google_health as gh
        self.gh = gh
        client = load_client()
        gh.CLIENT_ID, gh.CLIENT_SECRET = client["client_id"], client.get("client_secret", "")
        with open(TOKEN_FILE, encoding="utf-8") as f:
            self.refresh_token = json.load(f).get("refresh_token")
        if not self.refresh_token:
            raise RuntimeError("google_token.json has no refresh_token: run  python ecg_source.py login")

    def recordings_since(self, since_epoch, stranger=False, purpose="verify"):
        """ECGs recorded at or after since_epoch, newest first."""
        try:
            ecgs = self.gh.list_ecgs_since(self.refresh_token, rfc3339(since_epoch))
        except self.gh.GoogleHealthError as e:
            raise RuntimeError(str(e)) from e
        out = [{"id": e.id, "start": parse_time(e.start_time), "samples": e.mv, "fs": e.fs,
                "bpm": e.avg_bpm, "classification": e.result, "source": "Pixel Watch"}
               for e in ecgs if e.start_time]
        out.sort(key=lambda r: r["start"], reverse=True)
        if stranger and out:
            # Demo: the user really recorded, but the bank is handed a stranger's ECG instead.
            fake = random_stranger(exclude=None)
            fake.update(id=out[0]["id"] + "#stranger", start=out[0]["start"])
            return [fake]
        return out


def load_client():
    if not os.path.exists(CLIENT_FILE):
        raise RuntimeError(f"Missing {CLIENT_FILE}: download the OAuth client JSON from Google Cloud console")
    with open(CLIENT_FILE, encoding="utf-8") as f:
        c = json.load(f)
    kind = "installed" if "installed" in c else "web"
    client = dict(c[kind])
    client["kind"] = kind
    return client


def login():
    """OAuth consent in the browser. "installed" clients use a loopback redirect; "web" clients
    (redirect https://www.google.com) ask you to paste the address you land on."""
    client = load_client()
    verifier = secrets.token_urlsafe(48)
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
    state = secrets.token_urlsafe(16)
    result = {}

    if client["kind"] == "installed":
        class Catch(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                q = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
                result.update({k: v[0] for k, v in q.items()})
                self.send_response(200)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.end_headers()
                self.wfile.write("Human Key: login received, you can close this tab.".encode())

            def log_message(self, *a):
                pass

        srv = http.server.HTTPServer(("127.0.0.1", 0), Catch)
        redirect = f"http://127.0.0.1:{srv.server_port}"
    else:
        srv = None
        redirect = client["redirect_uris"][0]

    url = AUTH_URL + "?" + urllib.parse.urlencode({
        "client_id": client["client_id"], "redirect_uri": redirect, "response_type": "code",
        "scope": SCOPE, "access_type": "offline", "prompt": "consent", "state": state,
        "code_challenge": challenge, "code_challenge_method": "S256",
    })
    print("Opening the browser for Google consent. If it doesn't open, visit:\n" + url)
    webbrowser.open(url)

    if srv:
        while "code" not in result and "error" not in result:
            srv.handle_request()
        srv.server_close()
    else:
        landed = input("After approving, paste the full address of the page you landed on:\n> ").strip()
        result.update({k: v[0] for k, v in urllib.parse.parse_qs(urllib.parse.urlparse(landed).query).items()})

    if "error" in result or result.get("state") != state:
        sys.exit(f"Login failed: {result.get('error', 'state mismatch')}")
    data = urllib.parse.urlencode({
        "client_id": client["client_id"], "client_secret": client.get("client_secret", ""),
        "code": result["code"], "code_verifier": verifier, "grant_type": "authorization_code",
        "redirect_uri": redirect,
    }).encode()
    with urllib.request.urlopen(urllib.request.Request(TOKEN_URL, data=data), timeout=20) as r:
        t = json.loads(r.read())
    with open(TOKEN_FILE, "w", encoding="utf-8") as f:
        json.dump({"access_token": t["access_token"], "refresh_token": t.get("refresh_token"),
                   "expires_at": time.time() + int(t.get("expires_in", 3600))}, f, indent=2)
    print(f"Saved {TOKEN_FILE}. Test with:  python ecg_source.py list")


# ---------------------------------------------------------------------------- team recordings

def team_recordings():
    """{name: [(file, samples mV, fs)]} from ecg-samples/ (Pixel Watch exports + etichete.csv)."""
    labels = os.path.join(SAMPLES_DIR, "etichete.csv")
    out = {}
    if not os.path.exists(labels):
        return out
    with open(labels, encoding="utf-8") as f:
        for row in csv.DictReader(f):
            path = os.path.join(SAMPLES_DIR, row["fisier"])
            if os.path.exists(path):
                d = np.loadtxt(path, delimiter=",", skiprows=1)
                fs = round(1 / float(np.median(np.diff(d[:, 0]))))
                out.setdefault(row["nume"], []).append((row["fisier"], d[:, 1], fs))
    return out


class FileSource:
    """Pretends team member `owner` is wearing the watch, serving their real Pixel Watch recordings
    timestamped now. Their first recordings (up to 3) are used for enrolment, the others for payments."""

    def __init__(self, owner):
        self.recs = team_recordings()
        if len(self.recs.get(owner, [])) < 2:
            raise RuntimeError(f"Need 2+ recordings of {owner!r} in ecg-samples/ (have: "
                               f"{ {k: len(v) for k, v in self.recs.items()} })")
        self.owner = owner
        self.name = f"rehearsal: {owner}'s real Pixel Watch ECGs"
        self.calls = 0
        self.enrolls = 0

    def recordings_since(self, since_epoch, stranger=False, purpose="verify"):
        time.sleep(3)   # like the real sync delay
        self.calls += 1
        if stranger:
            return [random_stranger(exclude=self.owner)]
        mine = self.recs[self.owner]
        k = min(3, len(mine) - 1)   # enrolment recordings; the rest are for payments
        if purpose == "enroll":
            f, mv, fs = mine[self.enrolls % k]
            self.enrolls += 1
        else:
            f, mv, fs = mine[k + self.calls % (len(mine) - k)]
        return [{"id": f"{f}#{self.calls}", "start": time.time(), "samples": mv, "fs": fs, "bpm": None,
                 "classification": "", "source": f"{self.owner} ({f[4:23]})"}]


def random_stranger(exclude):
    """Someone else's ECG: a team member's real Pixel recording if available, else ECG-ID."""
    team = {n: r for n, r in team_recordings().items() if n != exclude}
    if team:
        name = random.choice(list(team))
        f, mv, fs = random.choice(team[name])
        return {"id": f"stranger-{f}-{time.time()}", "start": time.time(), "samples": mv, "fs": fs,
                "bpm": None, "classification": "", "source": f"stranger: {name}'s ECG"}
    recs = ecgid_records()
    person = random.choice([p for p in recs if str(p) != str(exclude)])
    rec = random.choice(recs[person])
    mv, fs = load_ecgid(person, rec)
    return {"id": f"stranger-{person}-{rec}-{time.time()}", "start": time.time(), "samples": mv, "fs": fs,
            "bpm": None, "classification": "", "source": f"stranger: ECG-ID person {person}"}


# ---------------------------------------------------------------------------- ECG-ID dataset

def load_ecgid(person, rec, channel=1):
    """One ECG-ID record (lead I, 500 Hz) in millivolts. channel 0 = raw, 1 = filtered."""
    base = os.path.join(ECGID_DIR, f"Person_{person:02d}", f"rec_{rec}")
    raw = np.fromfile(base + ".dat", dtype="<i2").reshape(-1, 2)[:, channel]
    return raw / 200.0, 500


def ecgid_records():
    """{person: [record numbers]} for the downloaded dataset."""
    out = {}
    if not os.path.isdir(ECGID_DIR):
        return out
    for d in sorted(os.listdir(ECGID_DIR)):
        if d.startswith("Person_"):
            recs = sorted(int(f[4:-4]) for f in os.listdir(os.path.join(ECGID_DIR, d)) if f.endswith(".dat"))
            out[int(d.split("_")[1])] = recs
    return out


class DatasetSource:
    """Pretends ECG-ID person `owner` wears the watch (record 1 = enrolment, later ones = payments)."""

    def __init__(self, owner):
        self.owner = owner
        self.recs = ecgid_records().get(owner)
        if not self.recs or len(self.recs) < 2:
            raise RuntimeError(f"ECG-ID person {owner} not found or has <2 records (dataset downloaded?)")
        self.name = f"rehearsal: ECG-ID person {owner}"
        self.calls = 0

    def recordings_since(self, since_epoch, stranger=False, purpose="verify"):
        time.sleep(3)
        self.calls += 1
        if stranger:
            return [random_stranger(exclude=self.owner)]
        rec = self.recs[0] if purpose == "enroll" else self.recs[1 + self.calls % (len(self.recs) - 1)]
        mv, fs = load_ecgid(self.owner, rec)
        return [{"id": f"ecgid-{self.owner}-{rec}-{self.calls}", "start": time.time(), "samples": mv,
                 "fs": fs, "bpm": None, "classification": "", "source": f"ECG-ID person {self.owner} rec {rec}"}]


def make_source(spec):
    """'google', 'files:<name>', 'sim:<person>' or 'off'. 'auto' = google if logged in, else off."""
    if spec == "auto":
        spec = "google" if os.path.exists(TOKEN_FILE) else "off"
    if spec == "off":
        return None
    if spec == "google":
        return GoogleHealthSource()
    if spec.startswith("files:"):
        return FileSource(spec[6:])
    if spec.startswith("sim:"):
        return DatasetSource(int(spec[4:]))
    raise ValueError(f"unknown ECG source {spec!r}")


if __name__ == "__main__":
    cmd = sys.argv[1] if len(sys.argv) > 1 else ""
    if cmd == "login":
        login()
    elif cmd == "list":
        hours = float(sys.argv[2]) if len(sys.argv) > 2 else 24
        for r in GoogleHealthSource().recordings_since(time.time() - hours * 3600):
            print(f"{rfc3339(r['start'])}  {len(r['samples'])} samples @ {r['fs']:.0f} Hz  "
                  f"{r['classification']}  bpm {r['bpm']}  {r['id']}")
    else:
        print(__doc__)
