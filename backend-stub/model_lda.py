"""Model PCA + LDA pentru recunoastere ECG (mai puternic decat distanta/corelatia simpla).

Idee: bataile tale (extrase cu extrage_batai din ecg_recunoastere.py) sunt proiectate intr-un
spatiu invatat pe ECG-ID (90 de oameni) in care diferentele DINTRE oameni sunt mari, iar
variatiile aceluiasi om (puls, zgomot, zile diferite) sunt mici:
    bataie (175 valori) -> PCA (40) -> LDA (89) -> media pe toate bataile -> normalizare
Doua ECG-uri se compara prin cosinus (1 = identic, 0 = fara legatura).

Modelul e invatat pe oameni din ECG-ID si folosit pe oameni noi (cei de la ceas), fara
reantrenare: e testat exact asa in evaluare.py (validare pe oameni nevazuti).

Folosire in backend (doar numpy):
    m = ModelLDA.incarca()            # model_lda.npz din acelasi folder
    e = m.amprenta(batai)             # vector normalizat
    c = m.cosinus(batai, e_sablon)

Reantrenare (cere scikit-learn + wfdb):
    python model_lda.py --date ..\\data\\ecg-id-database-1.0.0
"""
import os

import numpy as np

AICI = os.path.dirname(os.path.abspath(__file__))
FISIER_MODEL = os.path.join(AICI, "model_lda.npz")
FS_MODEL = 250            # ceasul inregistreaza la 250 Hz; ECG-ID (500 Hz) e adus la 250
N_PCA = 40
LDA_PRAG = 0.75           # cosinus minim pentru "acelasi om" (vezi evaluare.py)
LDA_DIST_MAX = 0.30       # plasa de siguranta: si distanta veche trebuie sa fie sub atat
# Regula din backend: cosinus >= 0.75 SI distanta <= 0.30 SI amplitudine potrivita.
# Pe ECG-ID (oameni nevazuti): impostor acceptat 0.6%, tu respins 23% (vechea regula: 1.1% / 30%).


class ModelLDA:
    def __init__(self, pca_medie, pca_comp, lda_medie, lda_proiectie):
        self.pca_medie, self.pca_comp = pca_medie, pca_comp
        self.lda_medie, self.lda_proiectie = lda_medie, lda_proiectie

    # ------------------------------------------------------------ folosire
    def proiecteaza(self, batai):
        z = (np.asarray(batai, float) - self.pca_medie) @ self.pca_comp.T
        return (z - self.lda_medie) @ self.lda_proiectie

    def amprenta(self, batai):
        """Vectorul unui ECG (sau al mai multor ECG-uri: dai toate bataile impreuna)."""
        e = self.proiecteaza(batai).mean(axis=0)
        return e / (np.linalg.norm(e) + 1e-12)

    def cosinus(self, batai, amprenta_sablon):
        return float(self.amprenta(batai) @ np.asarray(amprenta_sablon, float))

    # ------------------------------------------------------------ salvare / incarcare
    def salveaza(self, fisier=FISIER_MODEL):
        np.savez(fisier, pca_medie=self.pca_medie, pca_comp=self.pca_comp,
                 lda_medie=self.lda_medie, lda_proiectie=self.lda_proiectie)

    @classmethod
    def incarca(cls, fisier=FISIER_MODEL):
        z = np.load(fisier)
        return cls(z["pca_medie"], z["pca_comp"], z["lda_medie"], z["lda_proiectie"])

    # ------------------------------------------------------------ antrenare
    @classmethod
    def antreneaza(cls, X, y, n_pca=N_PCA):
        """X = batai (n x 175), y = persoana fiecarei batai."""
        from sklearn.decomposition import PCA
        from sklearn.discriminant_analysis import LinearDiscriminantAnalysis
        pca = PCA(n_pca).fit(X)
        lda = LinearDiscriminantAnalysis().fit(pca.transform(X), y)
        k = lda._max_components
        return cls(pca.mean_, pca.components_, lda.xbar_, lda.scalings_[:, :k])


def batai_ecgid(folder, fs=FS_MODEL):
    """Citeste ECG-ID: {persoana: [(data, batai), ...]} cu bataile extrase de algoritmul tau."""
    import glob
    import re
    import warnings

    import wfdb
    from scipy.signal import resample_poly

    from ecg_recunoastere import extrage_batai
    date = {}
    for d in sorted(glob.glob(os.path.join(folder, "Person_*"))):
        inreg = []
        for h in sorted(glob.glob(os.path.join(d, "rec_*.hea")),
                        key=lambda f: int(os.path.basename(f)[4:-4])):
            with open(h) as f:
                m = re.search(r"ECG date: (\S+)", f.read())
            with warnings.catch_warnings():
                warnings.simplefilter("ignore")
                r = wfdb.rdrecord(h[:-4])
            x = resample_poly(r.p_signal[:, 1], fs, int(r.fs))   # canalul filtrat
            inreg.append((m.group(1) if m else "", extrage_batai(x, fs)))
        date[os.path.basename(d)] = inreg
    return date


def stivuieste(date, persoane):
    X = [b for p in persoane for _, b in date[p] if len(b)]
    y = [p for p in persoane for _, b in date[p] for _ in range(len(b))]
    return np.vstack(X), np.array(y)


if __name__ == "__main__":
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument("--date", default=os.path.join(AICI, "..", "data", "ecg-id-database-1.0.0"))
    a = ap.parse_args()
    date = batai_ecgid(a.date)
    X, y = stivuieste(date, list(date))
    m = ModelLDA.antreneaza(X, y)
    m.salveaza()
    print(f"Model salvat in {FISIER_MODEL}: {len(date)} oameni, {len(X)} batai")
