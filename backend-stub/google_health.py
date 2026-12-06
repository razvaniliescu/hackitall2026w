"""Reads the ECGs a user recorded on a Pixel Watch / Fitbit from the Google Health API.

Pixel Watch ECG = 30 s, a single lead (lead I, like ECG-ID), 250 Hz.
The API returns integer samples; millivolts = sample / millivoltsScalingFactor.
"""
import os
import time
from dataclasses import dataclass

import httpx
import numpy as np

API = "https://health.googleapis.com/v4"
TOKEN_URL = "https://oauth2.googleapis.com/token"
SCOPE = "https://www.googleapis.com/auth/googlehealth.ecg.readonly"

CLIENT_ID = os.environ.get("GH_CLIENT_ID", "")
CLIENT_SECRET = os.environ.get("GH_CLIENT_SECRET", "")


class GoogleHealthError(Exception):
    pass


@dataclass
class Ecg:
    id: str               # Google data point name (or "upload:<n>" for demo uploads)
    start_time: str       # RFC 3339, UTC
    fs: float             # Hz
    mv: np.ndarray        # signal in millivolts
    result: str = ""      # SINUS_RHYTHM / ATRIAL_FIBRILLATION / INCONCLUSIVE
    avg_bpm: str = ""


def exchange_code(code: str, redirect_uri: str = "", code_verifier: str | None = None) -> dict:
    """Swap an authorization code for tokens.

    From an Android app (AuthorizationClient / requestOfflineAccess) the redirect_uri is "".
    """
    data = {
        "code": code,
        "client_id": CLIENT_ID,
        "client_secret": CLIENT_SECRET,
        "redirect_uri": redirect_uri,
        "grant_type": "authorization_code",
    }
    if code_verifier:
        data["code_verifier"] = code_verifier
    r = httpx.post(TOKEN_URL, data=data, timeout=20)
    if r.status_code != 200:
        raise GoogleHealthError(f"token exchange failed ({r.status_code}): {r.text}")
    return r.json()


class TokenCache:
    """Access tokens per refresh token, refreshed when they expire."""

    def __init__(self):
        self._cache: dict[str, tuple[str, float]] = {}

    def access_token(self, refresh_token: str) -> str:
        tok, exp = self._cache.get(refresh_token, ("", 0.0))
        if tok and time.time() < exp:
            return tok
        r = httpx.post(TOKEN_URL, data={
            "refresh_token": refresh_token,
            "client_id": CLIENT_ID,
            "client_secret": CLIENT_SECRET,
            "grant_type": "refresh_token",
        }, timeout=20)
        if r.status_code != 200:
            raise GoogleHealthError(
                f"refresh failed ({r.status_code}): {r.text}. In Testing mode Google expires "
                "refresh tokens after 7 days; sign in again.")
        j = r.json()
        self._cache[refresh_token] = (j["access_token"], time.time() + int(j.get("expires_in", 3600)) - 60)
        return j["access_token"]


tokens = TokenCache()


def parse_data_point(dp: dict) -> Ecg | None:
    e = dp.get("electrocardiogram")
    if not e or not e.get("waveformSamples"):
        return None
    scale = float(e.get("millivoltsScalingFactor") or 1000)
    return Ecg(
        id=dp.get("name", ""),
        start_time=(e.get("interval") or {}).get("startTime", ""),
        fs=float(e.get("samplingFrequencyHertz") or 250),
        mv=np.asarray(e["waveformSamples"], dtype=float) / scale,
        result=e.get("resultClassification", ""),
        avg_bpm=str(e.get("beatsPerMinuteAvg", "")),
    )


def list_ecgs_since(refresh_token: str, since_rfc3339: str) -> list[Ecg]:
    """All ECGs that started at or after `since`, oldest first."""
    token = tokens.access_token(refresh_token)
    params = {"pageSize": 100, "filter": f'electrocardiogram.interval.start_time >= "{since_rfc3339}"'}
    out: list[Ecg] = []
    while True:
        r = httpx.get(f"{API}/users/me/dataTypes/electrocardiogram/dataPoints",
                      params=params, headers={"Authorization": f"Bearer {token}"}, timeout=30)
        if r.status_code != 200:
            raise GoogleHealthError(f"Google Health API {r.status_code}: {r.text[:500]}")
        j = r.json()
        for dp in j.get("dataPoints", []):
            ecg = parse_data_point(dp)
            if ecg:
                out.append(ecg)
        if not j.get("nextPageToken"):
            break
        params["pageToken"] = j["nextPageToken"]
    out.sort(key=lambda e: e.start_time)  # API returns newest first
    return out
