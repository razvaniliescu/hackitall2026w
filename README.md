# Human Key – watch tier demo

## Pieces
- `app/` – Android app for the D41 watch (Android 8.1, plain Java). Shows the payment,
  checks pulse + wrist motion, signs with a software ECDSA P-256 key.
- `backend-stub/` – stand-in bank (Python, standard library only) plus a test page that plays the AI agent / phone.

## Run
1. Backend: `cd backend-stub` then `python server.py`. It prints the address the watch should use.
   Allow Python through the Windows firewall (private network) when asked.
2. Watch app: `gradlew assembleDebug -PhumankeyBackend=http://<laptop-ip>:8000`, then install
   `app/build/outputs/apk/debug/app-debug.apk` on the watch. The address can also be changed in the app's Settings.
3. On the watch: Register (measures resting pulse ~35 s). Then open http://localhost:8000 on the laptop
   and send a payment.

## Calibrate
Watch Settings > Sensor check shows the motion value. Note it on the wrist and on a table, then start the
backend with `--motion-min <value in between>`.

## Demo attacks (test page)
- Watch on the table -> rejected (no pulse / no movement).
- "Simulate phone malware" -> the watch shows the real amount and recipient; decline it.
- "Replay the last watch approval" -> rejected: challenge mismatch.
- Jumping jacks before approving -> delayed 24 h (pulse above resting).

## ECG check for large payments (Pixel Watch)
Payments of 500 € or more (`--ecg-min-amount`) also need an ECG recorded on the watch **after** the
request. The bank pulls it from the Google Health API and compares it with the owner's reference ECGs
(1-3, recorded after registering the watch).
The limit can also be changed while the server runs: bank app → More → Demo settings → "Watch + ECG
required from" (or `POST /api/demo/policy {"minAmount": 1000}`). It resets to the command-line value on restart.

Recognition (default `--ecg-method cnn`): Miruna's beat extraction (`ceas.py`, `ecg_recunoastere.py`:
mask the watch's artefacts, find and normalise the beats; a recording needs 20+ clean beats), then a 1D CNN
trained on CODE-15% (`ecg_cnn.onnx`, run with onnxruntime; trained with `ecg-model/train_cnn.py`) turns
the beats into a fingerprint. A payment ECG is accepted if its cosine similarity to the fingerprint of
the 1-3 reference ECGs is >= the threshold in `ecg_cnn.json` (calibrated on held-out CODE-15% patients;
`--cnn-threshold` overrides) and its amplitude is within 1.7x of theirs.
On ECG-ID (people the CNN never saw): EER 3.7% vs 8.0% for PCA+LDA.
`--ecg-method lda` = Miruna's PCA+LDA (`model_lda.py`: similarity >= 0.75, distance <= 0.30, amplitude);
`--ecg-method distance` = her first rule (distance <= 0.22).
Record the reference ECGs shortly before the demo, sitting the same way you will for the payment.
Each ECG confirms at most one payment; reference ECGs can't be reused for payments.
The Google pull is Miruna's `google_health.py`. Needs `pip install numpy scipy httpx onnxruntime`.

Rehearse without the watch, with the team's real recordings in `backend-stub/ecg-samples/`
(labelled in `etichete.csv`): `python server.py --ecg files:razvan` (razvan plays the owner; strangers
are the others). Don't register the real watch while in rehearsal mode: its reference ECGs would be
the saved recordings. `--ecg sim:<n>` uses ECG-ID dataset person n instead (`backend-stub/ecg-id/`,
PhysioNet ECG-ID, ODC-By, https://doi.org/10.13026/C2J01F).

Real Pixel Watch:
1. Google Cloud project with the Google Health API, consent screen in Testing with the watch's Google
   account as test user, scope `.../auth/googlehealth.ecg.readonly` (Miruna's `ecg-export/README.md`).
2. Save the OAuth client JSON as `backend-stub/google_client.json` ("web" with redirect
   https://www.google.com, or "Desktop app"). `ecg-export/credentials.json` has this format.
3. `python ecg_source.py login` (paste the google.com address you land on), then record an ECG and run
   `python ecg_source.py list`. `ecg-export/token.json` has the same format as `google_token.json`.
   Testing-mode logins last 7 days: log in again before the demo.
4. `python server.py` (uses Google automatically once `google_token.json` exists; `--ecg off` to disable).
5. On the watch: register (it then asks for reference ECGs), or Settings > Record reference ECG.

Demo: bank app More > Demo settings > "Use a stranger's ECG" hands the bank a teammate's recorded ECG
instead of yours, and the payment is rejected.
