"""Human Key: stand-in bank backend for testing the watch app (standard library only).

Run:   python server.py            (then open http://localhost:8000 for the test page)
       python server.py --motion-min 0.03 --stress-ratio 1.25 --port 8000

It plays two roles:
  * the bank: registers watches, issues payment requests with a fresh challenge, verifies the
    watch's ECDSA signature, and applies the policy that turns measurements into approve/delay/reject;
  * the AI agent / phone: the test page creates payment requests, and can simulate phone malware
    (the phone shows one payment, the bank receives another) and a replayed approval.

Payments below --min-amount (500) are approved at once, without the watch: handy for testing the phone app.
ECG (optional): payments at or above --min-amount also need an ECG recorded on the watch after the
request, matching the ones saved at registration (Miruna's algorithm: ceas.py, ecg_recunoastere.py).
Sources: --ecg google (Pixel Watch via Google Health API, google_health.py; see ecg_source.py login),
--ecg files:<name> (team's real recordings in ecg-samples/), --ecg sim:<person> (ECG-ID), --ecg off.

Not a real backend: in-memory requests, no authentication on the test endpoints, plain HTTP.
"""
import argparse
import json
import os
import re
import secrets
import socket
import sys
import threading
import time

import numpy as np
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import p256  # noqa: E402
DEVICES_FILE = os.path.join(HERE, "devices.json")
REQUEST_TTL_S = 120

POLICY = {
    # Mean absolute change in acceleration magnitude over the 5 s hold (m/s^2).
    # Calibrate with the watch's Settings > Sensor check: pick a value between "on a table" and "on the wrist".
    "motion_min": 0.02,
    # Pulse this many times the resting pulse counts as acute stress -> delay 24 h.
    "stress_ratio": 1.25,
    "bpm_min": 40,
    "bpm_max": 180,
    # ECG second factor (only when an ECG source is configured and the watch has an enrolled ECG).
    # Below this amount the bank approves at once: no watch, no ECG. At or above it: watch + ECG.
    "min_amount": 500.0,
    "ecg_dist_max": 0.22,      # distance rule (ceas.DIST_MAX), used with --ecg-method distance
    "ecg_method": "cnn",       # "cnn": 1D CNN trained on CODE-15% (ecg_cnn.onnx) + amplitude check;
                               # "lda": Miruna's PCA+LDA (model_lda.py) + distance <= 0.30; "distance": her first rule
    "cnn_threshold": None,     # minimum CNN cosine; None = the calibrated value in ecg_cnn.json
    "lda_threshold": 0.75,     # minimum PCA+LDA cosine for "same person" (model_lda.LDA_PRAG)
    "ecg_timeout_s": 120,
}
ECG = {"source": None}         # set in main(); ecg_source.GoogleHealthSource / DatasetSource

lock = threading.Lock()
devices = {}    # deviceId -> {publicKey, restingBpm, model, registeredAt}
requests = {}   # id -> request dict
last_response = {"body": None, "requestId": None}


def load_devices():
    if os.path.exists(DEVICES_FILE):
        with open(DEVICES_FILE, encoding="utf-8") as f:
            devices.update(json.load(f))


def save_devices():
    with open(DEVICES_FILE, "w", encoding="utf-8") as f:
        json.dump(devices, f, indent=2)


def now():
    return time.time()


def expire_old():
    for r in requests.values():
        if r["status"] == "pending" and now() > r["expiresAt"]:
            r["status"], r["reason"] = "expired", "No answer from the watch in time."


def public_request(r):
    """What the watch gets: the real transaction plus the challenge to sign."""
    return {k: r[k] for k in ("id", "challenge", "agent", "amount", "currency", "payee", "note", "expiresAt")}


# ---------------------------------------------------------------------------- policy

def decide(checks, device):
    """Bank policy: measurements from the watch -> (outcome, reason)."""
    if not checks.get("pulseLocked"):
        return "rejected", "No pulse detected: the watch isn't on a living wrist."
    if checks.get("contactLost"):
        return "rejected", "The watch lost skin contact during approval."
    bpm = float(checks.get("pulseBpm", -1))
    if not POLICY["bpm_min"] <= bpm <= POLICY["bpm_max"]:
        return "rejected", f"Pulse reading not plausible ({bpm:.0f} bpm)."
    motion = float(checks.get("motionScore", -1))
    if motion < 0:
        return "rejected", "No motion data from the watch."
    if motion < POLICY["motion_min"]:
        return "rejected", "The watch isn't being worn (no wrist movement)."
    resting = float(device.get("restingBpm") or checks.get("restingBpm") or -1)
    if resting > 0 and bpm / resting >= POLICY["stress_ratio"]:
        pct = (bpm / resting - 1) * 100
        return "delayed", (f"Pulse {pct:.0f}% above resting. Payment delayed 24 h; "
                           "a trusted contact is asked to confirm.")
    return "approved", "Signed by a live, attentive human."


# ---------------------------------------------------------------------------- ECG step
#
# Recognition = Miruna's algorithm, unchanged: ceas.batai_ceas (masks the watch's touch/movement
# artefacts, then ecg_recunoastere.extrage_batai finds and normalises the beats), ecg_recunoastere.sablon
# (template = median beat of the enrolment ECGs) and ceas.decide (RMS distance between the new ECG's
# median beat and the template, and a similar amplitude in mV).
# Default method (her second version): every beat is projected with a PCA+LDA model trained on
# ECG-ID (model_lda.npz, numpy only) and the ECG's average "fingerprint" is compared by cosine with the
# fingerprint of all enrolment beats: cosine >= 0.75, distance <= 0.30 and amplitude within 1.7x.
# Her numbers: ECG-ID unseen people 0.6% impostors accepted / 23% owners rejected; team watch 0 errors.

ECG_MIN_BEATS = 20       # her second version: a good 30 s ECG has 30-45 beats; fewer = too noisy
ECG_MAX_MASKED = 0.35    # reject a recording if more than 35% is artefact
ECG_ENROL_MAX = 3        # the template uses up to this many enrolment ECGs


def ecg_needed(req, device):
    return (ECG["source"] is not None and bool(device.get("ecgTemplate"))
            and float(req["amount"]) >= POLICY["min_amount"])


def ecg_status():
    src = ECG["source"]
    return {"enabled": src is not None, "source": src.name if src else None,
            "minAmount": POLICY["min_amount"], "method": POLICY["ecg_method"],
            "distMax": POLICY["ecg_dist_max"], "ldaThreshold": POLICY["lda_threshold"],
            "cnnThreshold": POLICY["cnn_threshold"]}


def cnn_model():
    """The CNN (onnxruntime), or None unless --ecg-method cnn."""
    if POLICY["ecg_method"] != "cnn":
        return None
    if "cnn" not in _lda:
        from ecg_cnn import CnnModel
        _lda["cnn"] = CnnModel()
        if POLICY["cnn_threshold"] is None:
            POLICY["cnn_threshold"] = _lda["cnn"].threshold
    return _lda["cnn"]


def ecg_similarity(beats, reference_beats):
    """Similarity of a recording's beats to a list of reference beat sets, with the active method
    (used for the enrolment consistency report). None for the distance method."""
    ref = np.vstack([np.asarray(r) for r in reference_beats])
    if cnn_model():
        return cnn_model().similarity(beats, ref)
    if lda_model():
        return lda_model().cosinus(np.asarray(beats), lda_model().amprenta(ref))
    return None


_lda = {}


def lda_model():
    """Miruna's PCA+LDA model, or None with --ecg-method distance."""
    if POLICY["ecg_method"] != "lda":
        return None
    if "m" not in _lda:
        from model_lda import ModelLDA
        _lda["m"] = ModelLDA.incarca()
    return _lda["m"]


def ecg_compare(device, beats, amp):
    """(match, info) for a new ECG against the device's enrolment ECGs."""
    import ceas
    tpl = device["ecgTemplate"]
    if cnn_model():
        # CNN fingerprint cosine >= threshold, plus Miruna's amplitude check (within 1.7x)
        import ecg_recunoastere
        sim = cnn_model().similarity(beats, np.vstack([np.asarray(e["beats"]) for e in device["ecgEnrol"]]))
        ratio = amp / tpl["amp"] if tpl["amp"] else 1.0
        ok_amp = 1 / ceas.AMP_RAPORT_MAX <= ratio <= ceas.AMP_RAPORT_MAX
        ok_shape = sim >= POLICY["cnn_threshold"]
        info = {"metoda": "cnn", "similarity": round(sim, 4), "minSimilarity": POLICY["cnn_threshold"],
                "distanta": round(ceas.distanta(beats, np.asarray(tpl["beat"])), 4), "dist_max": None,
                "corelatie": round(ecg_recunoastere.scor(beats, np.asarray(tpl["beat"])), 4),
                "amp_raport": round(ratio, 2),
                "motiv": "ok" if ok_shape and ok_amp else
                         "amplitudine diferita" if not ok_amp else "forma bataii diferita"}
        info["text"] = f"similarity {sim:.2f} (min {POLICY['cnn_threshold']:.2f})"
        return ok_shape and ok_amp, info
    model = lda_model()
    fp = model.amprenta(np.vstack([np.asarray(e["beats"]) for e in device["ecgEnrol"]])) if model else None
    ok, info = ceas.decide(beats, amp, tpl["beat"], tpl["amp"], POLICY["ecg_dist_max"],
                           model=model, amprenta_sab=fp, lda_prag=POLICY["lda_threshold"])
    if model:
        score = f"similarity {info['lda_cosinus']:.2f} (min {info['lda_prag']:.2f}), distance {info['distanta']:.2f} (max {info['dist_max']:.2f})"
    else:
        score = f"distance {info['distanta']:.2f}, max {info['dist_max']:.2f}"
    info["text"] = score
    info["similarity"], info["minSimilarity"] = info.get("lda_cosinus"), info.get("lda_prag")
    return ok, info


def ecg_analyse(rec):
    """(beats, amplitude mV, problem or None) for one recording."""
    import ceas
    beats, masked = ceas.batai_ceas(rec["samples"], rec["fs"])
    if len(beats) < ECG_MIN_BEATS or masked > ECG_MAX_MASKED:
        return beats, 0.0, (f"only {len(beats)} clean beats, {masked * 100:.0f}% artefact. "
                            "Keep the arm still and the finger on the crown, then record again.")
    return beats, ceas.amplitudine(rec["samples"], rec["fs"]), None


def ecg_used_ids(device):
    return {e["id"] for e in device.get("ecgEnrol", [])} | set(device.get("ecgUsed", []))


def ecg_wait(request_id):
    """Background: waits for an ECG recorded after the request, compares it with the owner's, decides."""
    import ceas
    with lock:
        req = requests[request_id]
        device = devices[req["deviceId"]]
        since = req["createdAt"] - 30   # allowance for clock differences
        stranger = bool(req.get("ecgStranger"))
    deadline = now() + POLICY["ecg_timeout_s"]
    while now() < deadline:
        try:
            with lock:
                used = ecg_used_ids(device)
            recs = [r for r in ECG["source"].recordings_since(since, stranger=stranger) if r["id"] not in used]
        except Exception as e:   # network / login problems: report and keep trying until the deadline
            with lock:
                req["ecgNote"] = f"ECG service problem: {e}"
            time.sleep(3)
            continue
        if not recs:
            time.sleep(3)
            continue
        r = recs[0]
        beats, amp, problem = ecg_analyse(r)
        with lock:
            device.setdefault("ecgUsed", []).append(r["id"])   # each ECG confirms at most one payment
            save_devices()
        if problem:
            with lock:
                req["ecgNote"] = "ECG unusable: " + problem
            print(f"[{time.strftime('%H:%M:%S')}] {request_id}: ECG unusable: {problem}")
            continue
        with lock:
            ok, info = ecg_compare(device, beats, amp)
        if ok:
            outcome = "approved"
            reason = f"Signed by a live, attentive human. ECG matches the owner ({info['text']})."
        else:
            outcome = "rejected"
            why = ("heartbeat amplitude differs" if info["motiv"] == "amplitudine diferita"
                   else "heartbeat shape differs")
            reason = (f"ECG doesn't match the registered owner: {why} "
                      f"({info['text']}; amplitude x{info['amp_raport']:.2f}).")
        with lock:
            req.update(status=outcome, reason=reason, ecgNote="",
                       ecg={"method": info["metoda"], "similarity": info.get("similarity"),
                            "minSimilarity": info.get("minSimilarity"),
                            "distance": info["distanta"], "distMax": info["dist_max"],
                            "ampRatio": info["amp_raport"], "correlation": info["corelatie"],
                            "beats": len(beats), "source": r["source"],
                            "classification": r.get("classification", ""), "recordedAt": r["start"]})
        print(f"[{time.strftime('%H:%M:%S')}] {request_id}: {outcome} - {reason} [{r['source']}]")
        return
    with lock:
        req.update(status="rejected", reason="No ECG was recorded in time.", ecgNote="")
    print(f"[{time.strftime('%H:%M:%S')}] {request_id}: rejected - no ECG in time")


def ecg_enroll(device_id, reset=False, wait_s=45):
    """Adds the newest unused ECG of the last 15 minutes to the owner's reference (up to 3);
    the template is rebuilt from all of them. reset=True starts over."""
    import ceas
    import ecg_recunoastere
    if ECG["source"] is None:
        return 400, {"ok": False, "error": "ECG is turned off on the bank server."}
    with lock:
        device = devices.get(device_id)
        if device is None:
            return 404, {"ok": False, "error": "Unknown device."}
        if reset:
            device.pop("ecgEnrol", None)
            device.pop("ecgTemplate", None)
    deadline, since = now() + wait_s, now() - 900
    while now() < deadline:
        try:
            with lock:
                used = ecg_used_ids(device)
            recs = [r for r in ECG["source"].recordings_since(since, purpose="enroll") if r["id"] not in used]
        except Exception as e:
            return 502, {"ok": False, "error": f"ECG service problem: {e}"}
        if not recs:
            time.sleep(3)
            continue
        r = recs[0]
        beats, amp, problem = ecg_analyse(r)
        if problem:
            with lock:
                device.setdefault("ecgUsed", []).append(r["id"])
                save_devices()
            return 422, {"ok": False, "error": "ECG unusable: " + problem}
        with lock:
            enrol = (device.get("ecgEnrol", []) + [{"id": r["id"], "beats": beats.round(4).tolist(), "amp": amp,
                                                     "source": r["source"],
                                                     "from": ECG["source"].name}])[-ECG_ENROL_MAX:]
            tpl = ecg_recunoastere.sablon([np.asarray(e["beats"]) for e in enrol])
            device.update(ecgEnrol=enrol, ecgEnrolledAt=now(),
                          ecgTemplate={"beat": tpl.tolist(), "amp": float(np.median([e["amp"] for e in enrol]))})
            save_devices()
            count = len(enrol)
        # how well each enrolment ECG matches the template of the others (should be well under dist_max)
        consistency = []
        if count > 1:
            for i, e in enumerate(enrol):
                others = ecg_recunoastere.sablon([np.asarray(o["beats"]) for j, o in enumerate(enrol) if j != i])
                consistency.append(round(ceas.distanta(np.asarray(e["beats"]), others), 3))
            if POLICY["ecg_method"] != "distance":   # similarity of each enrolment ECG to the others
                consistency = [round(ecg_similarity(e["beats"], [o["beats"] for j, o in enumerate(enrol) if j != i]), 3)
                               for i, e in enumerate(enrol)]
        print(f"[{time.strftime('%H:%M:%S')}] {device_id}: reference ECG {count}/{ECG_ENROL_MAX} saved "
              f"({r['source']}, {len(beats)} beats, {amp:.2f} mV)" + (f", consistency {consistency}" if consistency else ""))
        return 200, {"ok": True, "count": count, "max": ECG_ENROL_MAX, "beats": len(beats),
                     "amplitudeMv": round(amp, 3), "consistency": consistency, "source": r["source"]}
    return 408, {"ok": False, "error": "No new ECG found. Record one in the ECG app, then try again."}


def handle_response(request_id, body):
    """Verifies a signed answer from a watch. Returns (http_status, json)."""
    device_id = body.get("deviceId")
    payload_str = body.get("payload")
    signature = body.get("signature")
    if not isinstance(payload_str, str) or not isinstance(signature, str):
        return 400, {"outcome": "rejected", "reason": "Missing payload or signature."}

    with lock:
        expire_old()
        device = devices.get(device_id)
        req = requests.get(request_id)
        if device is None:
            return 403, {"outcome": "rejected", "reason": "Unknown device."}
        if req is None:
            return 404, {"outcome": "rejected", "reason": "Unknown payment request."}
        if req["deviceId"] != device_id:
            return 403, {"outcome": "rejected", "reason": "This watch isn't the one asked to approve."}

        key = p256.parse_public_key(device["publicKey"])
        if not p256.verify(key, payload_str.encode("utf-8"), signature):
            return 400, {"outcome": "rejected", "reason": "Invalid signature: not signed by the registered watch."}

        p = json.loads(payload_str)
        if p.get("requestId") != request_id or p.get("challenge") != req["challenge"]:
            return 400, {"outcome": "rejected",
                         "reason": "Challenge mismatch: this approval was signed for a different request (replay)."}
        if req["status"] != "pending":
            return 409, {"outcome": "rejected", "reason": f"Request already {req['status']} (replay?)."}
        if (float(p.get("amount")) != float(req["amount"]) or p.get("payee") != req["payee"]
                or p.get("currency") != req["currency"]):
            outcome, reason = "rejected", "The watch signed a different transaction from the one the bank holds."
        elif p.get("decision") == "decline":
            outcome, reason = "declined", "Declined by the user on the watch."
        else:
            outcome, reason = decide(p.get("checks", {}), device)
        needs_ecg = outcome == "approved" and ecg_needed(req, device)
        if needs_ecg:
            outcome, reason = "awaiting_ecg", "Approved on the watch. Now confirm with an ECG."

        req.update(status=outcome, reason=reason, checks=p.get("checks"), answeredAt=now())
        last_response.update(body=body, requestId=request_id)

    if needs_ecg:
        threading.Thread(target=ecg_wait, args=(request_id,), daemon=True).start()
    print(f"[{time.strftime('%H:%M:%S')}] {request_id}: {outcome} - {reason}\n    checks: {json.dumps(p.get('checks'))}")
    return 200, {"outcome": outcome, "reason": reason}


# ---------------------------------------------------------------------------- HTTP

class Handler(BaseHTTPRequestHandler):
    server_version = "HumanKeyStub/0.1"

    def log_message(self, fmt, *args):
        pass  # keep the console for decisions only

    def send_json(self, status, obj):
        data = json.dumps(obj).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def read_json(self):
        length = int(self.headers.get("Content-Length") or 0)
        if length > 64 * 1024:
            raise ValueError("body too large")
        raw = self.rfile.read(length) if length else b"{}"
        return json.loads(raw.decode("utf-8"))

    def do_GET(self):
        if self.path == "/" or self.path.startswith("/?"):
            with open(os.path.join(HERE, "test_page.html"), "rb") as f:
                data = f.read()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return

        m = re.fullmatch(r"/api/devices/([\w-]+)/pending", self.path)
        if m:
            with lock:
                expire_old()
                pending = sorted((r for r in requests.values()
                                  if r["deviceId"] == m.group(1) and r["status"] == "pending"),
                                 key=lambda r: r["createdAt"])
                self.send_json(200, {"request": public_request(pending[0]) if pending else None})
            return

        m = re.fullmatch(r"/api/requests/([\w-]+)", self.path)
        if m:
            # Used by the banking app to follow one payment while the watch confirms it.
            with lock:
                expire_old()
                req = requests.get(m.group(1))
                if req is None:
                    self.send_json(404, {"error": "unknown request"})
                else:
                    self.send_json(200, {k: v for k, v in req.items() if k != "challenge"})
            return

        if self.path == "/api/state":
            with lock:
                expire_old()
                recent = sorted(requests.values(), key=lambda r: r["createdAt"], reverse=True)[:15]
                self.send_json(200, {
                    "devices": [{"deviceId": k, "restingBpm": v["restingBpm"], "model": v.get("model"),
                                 "keyStorage": v.get("keyStorage", ""),
                                 "ecgEnrolled": bool(v.get("ecgTemplate")),
                                 "ecgCount": len(v.get("ecgEnrol", []))}
                                for k, v in devices.items()],
                    "requests": recent,
                    "policy": POLICY,
                    "ecg": ecg_status(),
                    "canReplay": last_response["body"] is not None,
                })
            return

        self.send_json(404, {"error": "not found"})

    def do_POST(self):
        try:
            body = self.read_json()
        except (ValueError, json.JSONDecodeError):
            self.send_json(400, {"error": "invalid JSON"})
            return

        if self.path == "/api/devices/register":
            try:
                p256.parse_public_key(body["publicKey"])
                entry = {"publicKey": body["publicKey"],
                         "restingBpm": float(body.get("restingBpm", -1)),
                         "model": str(body.get("model", "")),
                         "keyStorage": str(body.get("keyStorage", "")),
                         "registeredAt": now()}
                device_id = str(body["deviceId"])
            except (KeyError, ValueError, TypeError) as e:
                self.send_json(400, {"error": f"bad registration: {e}"})
                return
            with lock:
                devices[device_id] = entry
                save_devices()
            print(f"[{time.strftime('%H:%M:%S')}] registered {device_id} ({entry['model']}), "
                  f"resting {entry['restingBpm']:.0f} bpm, key in {entry['keyStorage'] or 'unknown'}")
            self.send_json(200, {"ok": True, "ecg": ECG["source"] is not None})
            return

        m = re.fullmatch(r"/api/devices/([\w-]+)/ecg-enroll", self.path)
        if m:
            status, obj = ecg_enroll(m.group(1), reset=bool(body.get("reset")))
            self.send_json(status, obj)
            return

        if self.path == "/api/requests":
            # Called by the test page (standing in for the AI agent and the phone app).
            with lock:
                try:
                    amount = round(float(body.get("amount", 0)), 2)
                except (TypeError, ValueError):
                    self.send_json(400, {"error": "bad amount"})
                    return
                small = amount < POLICY["min_amount"]
                device_id = body.get("deviceId") or max(devices, key=lambda d: devices[d]["registeredAt"], default=None)
                if device_id not in devices and not small:
                    self.send_json(400, {"error": "no registered watch"})
                    return
                req = {
                    "id": "req-" + secrets.token_hex(4),
                    "challenge": secrets.token_urlsafe(24),
                    "deviceId": device_id,
                    "agent": str(body.get("agent") or "Ana's assistant"),
                    "amount": amount,
                    "currency": str(body.get("currency") or "EUR"),
                    "payee": str(body.get("payee") or ""),
                    "note": str(body.get("note") or ""),
                    "phoneShows": body.get("phoneShows"),   # set when simulating phone malware
                    "createdAt": now(),
                    "expiresAt": now() + REQUEST_TTL_S,
                    "status": "pending",
                    "reason": "",
                    "checks": None,
                    "ecgStranger": bool(body.get("ecgStranger")),   # demo: hand the bank a stranger's ECG
                }
                if small:
                    # Below the threshold: no Human Key checks at all.
                    req.update(status="approved", answeredAt=now(),
                               reason=f"Under {POLICY['min_amount']:.0f} {req['currency']}: no Human Key check needed.")
                requests[req["id"]] = req
                reply = dict(req, humanKeyRequired=not small,
                             ecgRequired=not small and ecg_needed(req, devices[device_id]))
            if small:
                print(f"[{time.strftime('%H:%M:%S')}] {req['id']}: approved without checks "
                      f"({amount:.2f} {req['currency']} < {POLICY['min_amount']:.0f})")
            self.send_json(200, reply)
            return

        m = re.fullmatch(r"/api/requests/([\w-]+)/response", self.path)
        if m:
            try:
                status, obj = handle_response(m.group(1), body)
            except (ValueError, TypeError, KeyError, AttributeError) as e:
                status, obj = 400, {"outcome": "rejected", "reason": f"Malformed answer: {e}"}
            self.send_json(status, obj)
            return

        if self.path == "/api/demo/policy":
            # Demo settings in the bank app: change the watch + ECG threshold while the server runs.
            try:
                value = round(float(body["minAmount"]), 2)
                if not 0 <= value <= 1e9:
                    raise ValueError
            except (KeyError, TypeError, ValueError):
                self.send_json(400, {"error": "minAmount must be a number >= 0"})
                return
            with lock:
                POLICY["min_amount"] = value
            print(f"[{time.strftime('%H:%M:%S')}] threshold changed: payments from {value:.2f} need the watch + ECG")
            self.send_json(200, {"ok": True, "minAmount": value})
            return

        if self.path == "/api/demo/replay":
            # Attack demo: resend the last signed watch answer, unchanged, against the newest pending request.
            with lock:
                captured = last_response["body"]
                pending = sorted((r for r in requests.values() if r["status"] == "pending"),
                                 key=lambda r: r["createdAt"], reverse=True)
            if captured is None or not pending:
                self.send_json(400, {"outcome": "rejected",
                                     "reason": "Need one answered request and one new pending request first."})
                return
            status, obj = handle_response(pending[0]["id"], captured)
            obj["target"] = pending[0]["id"]
            self.send_json(status, obj)
            return

        self.send_json(404, {"error": "not found"})


def lan_addresses():
    try:
        return sorted({a for a in socket.gethostbyname_ex(socket.gethostname())[2] if not a.startswith("127.")})
    except OSError:
        return []


def main():
    ap = argparse.ArgumentParser(description="Human Key stand-in bank backend")
    ap.add_argument("--port", type=int, default=8000)
    ap.add_argument("--motion-min", type=float, default=POLICY["motion_min"])
    ap.add_argument("--stress-ratio", type=float, default=POLICY["stress_ratio"])
    ap.add_argument("--ecg", default="auto",
                    help="google | files:<name> (team's real recordings, e.g. files:razvan) | "
                         "sim:<ECG-ID person> | off | auto (google if logged in)")
    ap.add_argument("--min-amount", "--ecg-min-amount", dest="min_amount", type=float,
                    default=POLICY["min_amount"], help="below this, payments need no watch or ECG")
    ap.add_argument("--ecg-method", choices=["cnn", "lda", "distance"], default=POLICY["ecg_method"],
                    help="cnn = 1D CNN via onnxruntime (default), lda = Miruna's PCA+LDA, distance = her first rule")
    ap.add_argument("--cnn-threshold", type=float, default=None,
                    help="minimum CNN similarity (default: the calibrated value in ecg_cnn.json)")
    ap.add_argument("--lda-threshold", type=float, default=POLICY["lda_threshold"])
    ap.add_argument("--ecg-dist-max", type=float, default=POLICY["ecg_dist_max"])
    args = ap.parse_args()
    sys.stdout.reconfigure(line_buffering=True)
    POLICY["motion_min"] = args.motion_min
    POLICY["stress_ratio"] = args.stress_ratio
    POLICY["min_amount"] = args.min_amount
    POLICY["ecg_dist_max"] = args.ecg_dist_max
    POLICY["ecg_method"] = args.ecg_method
    POLICY["lda_threshold"] = args.lda_threshold
    POLICY["cnn_threshold"] = args.cnn_threshold
    import ecg_source
    ECG["source"] = ecg_source.make_source(args.ecg)
    load_devices()

    server = ThreadingHTTPServer(("0.0.0.0", args.port), Handler)
    print(f"Human Key bank stub on port {args.port}. Policy: {POLICY}")
    print("Test page: http://localhost:%d/" % args.port)
    for ip in lan_addresses():
        print(f"Watch bank address: http://{ip}:{args.port}")
    print(f"Payments under {POLICY['min_amount']:.0f} are approved without the watch.")
    if ECG["source"]:
        lda_model()   # load now, so a missing model file shows at startup
        cnn_model()
    rule = {"cnn": f"CNN similarity >= {POLICY['cnn_threshold']}",
            "lda": f"PCA+LDA similarity >= {POLICY['lda_threshold']}",
            "distance": f"max distance {POLICY['ecg_dist_max']}"}[POLICY["ecg_method"]]
    print(f"ECG check: {ECG['source'].name if ECG['source'] else 'off'}"
          + (f" (payments from {POLICY['min_amount']:.0f}, {rule} + amplitude within 1.7x)" if ECG["source"] else ""))
    if ECG["source"]:
        for d, v in devices.items():
            froms = {e.get("from") for e in v.get("ecgEnrol", [])}
            if froms and froms != {ECG["source"].name}:
                print(f"WARNING: {d}'s reference ECGs came from {', '.join(str(f) for f in froms)}, not from "
                      f"{ECG['source'].name}. Record them again (watch: Settings > Record reference ECG).")
    print(f"Registered watches: {list(devices) or 'none'}")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
