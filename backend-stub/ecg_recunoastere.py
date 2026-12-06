"""
Human Key - recunoasterea unei persoane dupa ECG (baza ECG-ID de pe PhysioNet)

Rulare:
    pip install wfdb numpy scipy matplotlib
    python ecg_recunoastere.py --date "C:/cale/catre/ecgiddb"

Folderul trebuie sa contina Person_01 ... Person_90, fiecare cu rec_X.dat/.hea/.atr.

Ce face:
  1. Citeste toate inregistrarile (canalul filtrat, sau brut cu --brut).
  2. Curata semnalul (trece-banda 0.5-40 Hz + notch 50 Hz).
  3. Gaseste batai (varfurile R), taie fiecare bataie, arunca bataile proaste.
  4. Inrolare: din primele inregistrari ale fiecarui om face un sablon.
  5. Test: fiecare inregistrare ramasa e comparata cu TOATE sabloanele.
     - Identificare: cel mai asemanator sablon e al persoanei corecte?
     - Verificare: scoruri "acelasi om" vs "alt om" -> EER si pragul recomandat.
  6. Salveaza graficele in folderul rezultate/.
"""

import argparse
import glob
import os
import warnings

import numpy as np
from scipy.signal import butter, filtfilt, iirnotch, find_peaks, resample

PRE_S = 0.25   # secunde inainte de varful R
POST_S = 0.45  # secunde dupa varful R
LUNGIME_BATAIE = 175  # toate bataile sunt aduse la aceeasi lungime


# ---------------------------------------------------------------- semnal

def curata(x, fs):
    """Trece-banda 0.5-40 Hz si notch la 50 Hz."""
    b, a = butter(2, [0.5, 40], btype="band", fs=fs)
    x = filtfilt(b, a, x)
    b, a = iirnotch(50, 30, fs=fs)
    return filtfilt(b, a, x)


def corecteaza_polaritatea(x):
    """Daca varfurile R sunt in jos (electrozi inversati), intoarce semnalul."""
    if abs(np.percentile(x, 0.5)) > abs(np.percentile(x, 99.5)):
        return -x
    return x


def gaseste_varfuri_r(x, fs):
    prag = 0.4 * np.percentile(x, 99)
    varfuri, _ = find_peaks(x, height=prag, distance=int(0.35 * fs))
    return varfuri


def extrage_batai(x, fs, prag_calitate=0.8):
    """Returneaza bataile normalizate (matrice: batai x esantioane)."""
    x = corecteaza_polaritatea(curata(x, fs))
    pre, post = int(PRE_S * fs), int(POST_S * fs)
    batai = []
    for p in gaseste_varfuri_r(x, fs):
        if p - pre >= 0 and p + post < len(x):
            b = resample(x[p - pre:p + post], LUNGIME_BATAIE)
            b = (b - b.mean()) / (b.std() + 1e-9)
            batai.append(b)
    if len(batai) < 3:
        return np.empty((0, LUNGIME_BATAIE))
    batai = np.array(batai)
    mediana = np.median(batai, axis=0)
    corelatii = np.array([np.corrcoef(b, mediana)[0, 1] for b in batai])
    return batai[corelatii > prag_calitate]


# ---------------------------------------------------------------- inrolare / verificare

def sablon(liste_batai):
    """Sablonul unei persoane = mediana tuturor bataielor bune din inrolare."""
    toate = np.vstack([b for b in liste_batai if len(b)])
    return np.median(toate, axis=0)


def scor(batai, sab):
    """Media corelatiilor dintre bataile noi si sablon (intre -1 si 1)."""
    if len(batai) == 0:
        return np.nan
    return float(np.mean([np.corrcoef(b, sab)[0, 1] for b in batai]))


def identifica(semnal, fs, sabloane):
    """Pentru date noi (ex. de pe ceas): cine e cel mai probabil si cu ce scor."""
    batai = extrage_batai(semnal, fs)
    scoruri = {p: scor(batai, s) for p, s in sabloane.items()}
    cine = max(scoruri, key=lambda p: -1 if np.isnan(scoruri[p]) else scoruri[p])
    return cine, scoruri[cine], scoruri


# ---------------------------------------------------------------- date

def incarca_baza(cale, brut=False):
    import wfdb  # doar pentru experimentul pe ECG-ID; backendul nu are nevoie de el

    canal = 0 if brut else 1
    date = {}
    for folder in sorted(glob.glob(os.path.join(cale, "Person_*"))):
        persoana = os.path.basename(folder)
        heas = sorted(glob.glob(os.path.join(folder, "rec_*.hea")),
                      key=lambda f: int(os.path.basename(f)[4:-4]))
        inregistrari = []
        for hea in heas:
            with warnings.catch_warnings():
                warnings.simplefilter("ignore")
                rec = wfdb.rdrecord(hea[:-4])
            c = min(canal, rec.p_signal.shape[1] - 1)
            inregistrari.append((rec.p_signal[:, c], rec.fs))
        if inregistrari:
            date[persoana] = inregistrari
    return date


def eer(genuine, impostori):
    """Equal Error Rate: pragul la care respingerile false = acceptarile false."""
    praguri = np.linspace(-1, 1, 2001)
    frr = np.array([np.mean(genuine < t) for t in praguri])
    far = np.array([np.mean(impostori >= t) for t in praguri])
    i = int(np.argmin(np.abs(frr - far)))
    return (frr[i] + far[i]) / 2, praguri[i], praguri, frr, far


# ---------------------------------------------------------------- experiment

def ruleaza(cale, n_inrolare=1, brut=False, iesire="rezultate"):
    os.makedirs(iesire, exist_ok=True)
    date = incarca_baza(cale, brut)
    print(f"Persoane incarcate: {len(date)}")

    # pastram doar persoanele cu cel putin o inregistrare de test
    eligibile = {p: r for p, r in date.items() if len(r) > n_inrolare}
    print(f"Persoane cu date de test (>{n_inrolare} inregistrari): {len(eligibile)}")

    batai = {p: [extrage_batai(x, fs) for x, fs in r] for p, r in eligibile.items()}
    sabloane = {}
    for p, lista in batai.items():
        inrol = [b for b in lista[:n_inrolare] if len(b)]
        if inrol:
            sabloane[p] = sablon(inrol)
    print(f"Sabloane create: {len(sabloane)}")

    persoane = list(sabloane)
    corecte, total = 0, 0
    genuine, impostori = [], []
    for p in persoane:
        for b in batai[p][n_inrolare:]:
            if len(b) == 0:
                continue
            scoruri = np.array([scor(b, sabloane[q]) for q in persoane])
            total += 1
            corecte += persoane[int(np.nanargmax(scoruri))] == p
            for q, s in zip(persoane, scoruri):
                (genuine if q == p else impostori).append(s)

    genuine, impostori = np.array(genuine), np.array(impostori)
    rata_eer, prag, praguri, frr, far = eer(genuine, impostori)

    print("\n=========== REZULTATE ===========")
    print(f"Teste de identificare:       {total}")
    print(f"Identificare corecta (rank-1): {100 * corecte / total:.1f}%")
    print(f"EER (verificare):            {100 * rata_eer:.1f}%")
    print(f"Prag recomandat (corelatie): {prag:.3f}")
    print(f"Scor mediu acelasi om:       {genuine.mean():.3f}")
    print(f"Scor mediu alt om:           {impostori.mean():.3f}")

    try:
        import matplotlib
        matplotlib.use("Agg")
        import matplotlib.pyplot as plt

        plt.figure(figsize=(8, 4))
        bins = np.linspace(-0.2, 1, 61)
        plt.hist(impostori, bins=bins, alpha=0.6, density=True, label="alt om (impostor)")
        plt.hist(genuine, bins=bins, alpha=0.6, density=True, label="acelasi om")
        plt.axvline(prag, color="k", ls="--", label=f"prag {prag:.2f} (EER {100*rata_eer:.1f}%)")
        plt.xlabel("scor de corelatie cu sablonul"); plt.ylabel("densitate")
        plt.title("Cat de bine deosebeste algoritmul oamenii")
        plt.legend(); plt.tight_layout()
        plt.savefig(os.path.join(iesire, "scoruri.png"), dpi=150)

        plt.figure(figsize=(8, 4))
        t = np.linspace(-PRE_S, POST_S, LUNGIME_BATAIE) * 1000
        for p in persoane[:4]:
            plt.plot(t, sabloane[p], label=p)
        plt.xlabel("ms fata de varful R"); plt.ylabel("amplitudine normalizata")
        plt.title("Sabloane ECG: fiecare om are alta forma a bataii")
        plt.legend(); plt.tight_layout()
        plt.savefig(os.path.join(iesire, "sabloane.png"), dpi=150)

        plt.figure(figsize=(5, 5))
        plt.plot(far * 100, frr * 100)
        plt.xlabel("acceptari false (%)"); plt.ylabel("respingeri false (%)")
        plt.title("Compromisul securitate / comoditate")
        plt.xlim(0, 50); plt.ylim(0, 50); plt.grid(alpha=0.3); plt.tight_layout()
        plt.savefig(os.path.join(iesire, "far_frr.png"), dpi=150)
        print(f"\nGrafice salvate in: {os.path.abspath(iesire)}")
    except ImportError:
        print("matplotlib lipseste, nu am salvat graficele")

    return sabloane, prag


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--date", required=True, help="folderul ecgiddb (cu Person_XX)")
    ap.add_argument("--inrolare", type=int, default=1,
                    help="cate inregistrari per om folosim pentru sablon (implicit 1)")
    ap.add_argument("--brut", action="store_true", help="foloseste semnalul brut, nu cel filtrat")
    ap.add_argument("--iesire", default="rezultate")
    a = ap.parse_args()
    ruleaza(a.date, a.inrolare, a.brut, a.iesire)
