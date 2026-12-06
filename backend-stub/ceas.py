"""Pregatire pentru ECG-urile de pe Pixel Watch, inainte de algoritmul din ecg_recunoastere.py.

ECG-urile de ceas au artefacte mari cand degetul atinge/paraseste coroana sau cand misti
mana: semnalul sare la +-3 mV (saturat), de ~10 ori mai mare decat bataile reale (~0.3 mV).
Pragul de varf R din gaseste_varfuri_r (0.4 * percentila 99) ajunge atunci pe artefact si
algoritmul gaseste doar 1-4 "batai". Aici mascam artefactele, apoi apelam extrage_batai neschimbat.
"""
import numpy as np
from scipy.ndimage import binary_dilation

from ecg_recunoastere import extrage_batai

SATURATIE_MV = 2.9       # ceasul taie semnalul la +-3 mV: orice peste e artefact
MARGINE_S = 0.75         # cat taiem in jurul unui artefact
TAIE_INCEPUT_S = 1.0     # prima secunda e de obicei instabila


def batai_ceas(mv, fs):
    """Returneaza (batai, procent_mascat). Bataile sunt ca la extrage_batai."""
    x = np.asarray(mv, dtype=float).copy()
    x -= np.median(x)
    # Pragul se adapteaza la om: R-ul poate fi 0.3 mV la unul si 1.3 mV la altul.
    # Amplitudinea tipica = mediana maximelor pe fiecare secunda (artefactele sunt rare).
    n = int(fs)
    maxime = [np.abs(x[i:i + n]).max() for i in range(0, len(x) - n + 1, n)]
    tipic = float(np.median(maxime)) if maxime else 1.0
    prag = min(max(2.5 * tipic, 1.0), SATURATIE_MV)
    masca = (np.abs(x) > prag) | (np.abs(mv) >= SATURATIE_MV)
    masca = binary_dilation(masca, iterations=max(1, int(MARGINE_S * fs)))
    masca[: int(TAIE_INCEPUT_S * fs)] = True
    x[masca] = 0.0
    return extrage_batai(x, fs), float(masca.mean())


# ---------------------------------------------------------------- verificare mai stricta
#
# Pe ECG-urile reale (3 persoane, 5 dec 2026) corelatia singura (scor) nu separa doi oameni
# cu batai asemanatoare: impostorul a luat 0.89-0.92, tu 0.92-0.95. Ce i-a separat clar:
#   dist = diferenta RMS intre bataia MEDIANA a ECG-ului nou si sablon (ambele normalizate)
#          acelasi om: 0.04-0.18   alt om: 0.25-0.63
#   amp  = amplitudinea tipica in mV (R-ul): 0.3 mV la unii, 1.3 mV la altii.
DIST_MAX = 0.22          # peste asta: alt om
AMP_RAPORT_MAX = 1.7     # amplitudinea poate varia cu contactul, dar nu de 4 ori


def amplitudine(mv, fs):
    """Amplitudinea tipica a bataii (mV): mediana maximelor pe fiecare secunda, dupa filtrare."""
    from ecg_recunoastere import curata
    x = curata(np.asarray(mv, float) - np.median(mv), fs)
    n = int(fs)
    maxime = [np.abs(x[i:i + n]).max() for i in range(0, len(x) - n + 1, n)]
    return float(np.median(maxime)) if maxime else 0.0


def distanta(batai, sab):
    """Diferenta RMS intre bataia mediana si sablon (0 = identic)."""
    return float(np.sqrt(np.mean((np.median(batai, axis=0) - np.asarray(sab)) ** 2)))


def decide(batai, amp, sab, amp_sab, dist_max=DIST_MAX, model=None, amprenta_sab=None, lda_prag=None):
    """Returneaza (acceptat, detalii).

    Cu model (ModelLDA) si amprenta_sab: decide dupa cosinusul PCA+LDA (metoda mai puternica,
    vezi model_lda.py / evaluare.py). Fara ele: decide dupa distanta, ca inainte.
    Amplitudinea trebuie sa se potriveasca in ambele cazuri.
    """
    from ecg_recunoastere import scor
    d = distanta(batai, sab)
    raport = amp / amp_sab if amp_sab else 1.0
    ok_amp = 1 / AMP_RAPORT_MAX <= raport <= AMP_RAPORT_MAX
    det = {"corelatie": round(scor(batai, sab), 4), "distanta": round(d, 4),
           "amp_raport": round(raport, 2), "dist_max": dist_max}
    if model is not None and amprenta_sab is not None:
        from model_lda import LDA_DIST_MAX, LDA_PRAG
        prag = LDA_PRAG if lda_prag is None else lda_prag
        cos = model.cosinus(batai, amprenta_sab)
        # cosinusul LDA decide; distanta ramane plasa de siguranta (mai larga decat inainte)
        ok_forma = cos >= prag and d <= LDA_DIST_MAX
        det.update(metoda="pca_lda", lda_cosinus=round(cos, 4), lda_prag=prag, dist_max=LDA_DIST_MAX)
    else:
        ok_forma = d <= dist_max
        det.update(metoda="distanta")
    det["motiv"] = ("ok" if ok_forma and ok_amp else
                    "amplitudine diferita" if not ok_amp else "forma bataii diferita")
    return ok_forma and ok_amp, det
