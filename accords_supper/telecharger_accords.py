#!/usr/bin/env python3
"""
Liste et télécharge les accords des rubriques « Groupe Thales » et « LAS »
du site syndicatsupper.fr.

Les boutons « Groupe Thales » et « LAS » du site mènent à deux pages :
  - https://syndicatsupper.fr/dossiers-thematiques/accords-groupe/
  - https://syndicatsupper.fr/dossiers-thematiques/accords-las/

Chaque accord y renvoie vers :
  - Légifrance (legifrance.gouv.fr/acco/id/ACCOTEXT...) : le site est protégé
    par Cloudflare, donc un téléchargement automatique simple est refusé (403).
    Ces liens sont listés dans le rapport.
  - l'intranet Thales (intranet.peopleonline.corp.thales) : accessible seulement
    depuis un PC ou un smartphone Thales. Le script essaie de télécharger ; hors
    du réseau Thales, il note l'échec dans le rapport.

Dépendances : pip install requests beautifulsoup4
Usage       : python telecharger_accords.py [-o DOSSIER] [--liste]
"""
import argparse
import csv
import os
import re
import sys
import time
import unicodedata
from urllib.parse import urljoin, urlparse, unquote

import requests
from bs4 import BeautifulSoup

PAGES = {
    "Groupe Thales": "https://syndicatsupper.fr/dossiers-thematiques/accords-groupe/",
    "LAS": "https://syndicatsupper.fr/dossiers-thematiques/accords-las/",
}
UA = ("Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36")
PAUSE = 1.0
RE_ACCO = re.compile(r"legifrance\.gouv\.fr/acco/id/(ACCOTEXT\d+)", re.I)


def nom_fichier(txt, maxi=150):
    txt = unicodedata.normalize("NFKD", txt)
    txt = "".join(c for c in txt if not unicodedata.combining(c))
    txt = re.sub(r'[\\/:*?"<>|\r\n\t]+', " ", txt)
    txt = re.sub(r"\s+", " ", txt).strip(" .")
    return txt[:maxi].rstrip(" .") or "document"


def type_lien(url):
    """'legifrance', 'intranet' ou None (lien sans accord à télécharger)."""
    if RE_ACCO.search(url):
        return "legifrance"
    p = urlparse(url)
    if p.netloc.endswith("peopleonline.corp.thales") and (
            p.path.startswith("/download") or p.path.lower().endswith(".pdf")):
        return "intranet"
    if p.path.lower().endswith((".pdf", ".doc", ".docx")):
        return "fichier"
    return None


def extraire_accords(html, base):
    """[(titre, url, type)] sans doublons, dans l'ordre de la page."""
    soup = BeautifulSoup(html, "html.parser")
    zone = soup.select_one('[data-elementor-type="wp-page"]') or soup
    vus, out = set(), []
    for a in zone.find_all("a", href=True):
        url = urljoin(base, a["href"].strip())
        genre = type_lien(url)
        if not genre:
            continue
        m = RE_ACCO.search(url)
        cle = m.group(1) if m else url  # même accord Légifrance = même ID
        if cle in vus:
            continue
        vus.add(cle)
        if m:  # URL Légifrance propre, sans les paramètres de recherche
            url = f"https://www.legifrance.gouv.fr/acco/id/{m.group(1)}"
        titre = a.get_text(" ", strip=True) or os.path.basename(unquote(urlparse(url).path))
        out.append((titre, url, genre))
    return out


def ext_depuis_reponse(resp, url):
    cd = resp.headers.get("Content-Disposition", "")
    m = re.search(r"filename\*?=(?:UTF-8'')?\"?([^\";]+)", cd, re.I)
    if m and os.path.splitext(unquote(m.group(1)))[1]:
        return os.path.splitext(unquote(m.group(1)))[1].lower()
    ct = resp.headers.get("Content-Type", "").split(";")[0].strip().lower()
    return {"application/pdf": ".pdf", "application/msword": ".doc",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document": ".docx",
            }.get(ct) or os.path.splitext(urlparse(url).path)[1].lower() or ".bin"


class Telechargeur:
    def __init__(self, dossier):
        self.dossier = dossier
        self.s = requests.Session()
        self.s.headers.update({"User-Agent": UA, "Accept-Language": "fr-FR,fr;q=0.9"})
        self.rapport = []

    def get(self, url, **kw):
        time.sleep(PAUSE)
        return self.s.get(url, timeout=60, allow_redirects=True, **kw)

    def traiter(self, rubrique, num, titre, url, genre):
        sous = os.path.join(self.dossier, nom_fichier(rubrique))
        os.makedirs(sous, exist_ok=True)
        base = nom_fichier(f"{num:03d} - {titre}")
        for f in os.listdir(sous):
            if os.path.splitext(f)[0] == base:
                return self.noter(rubrique, titre, url, genre, "déjà présent", f)
        try:
            r = self.get(url, stream=True)
        except requests.RequestException as e:
            msg = "intranet Thales injoignable (hors réseau Thales ?)" if genre == "intranet" else str(e)
            return self.noter(rubrique, titre, url, genre, "ÉCHEC : " + msg, "")
        ct = r.headers.get("Content-Type", "")
        if r.status_code != 200 or "text/html" in ct:
            if genre == "legifrance":
                msg = "Légifrance bloque les téléchargements automatiques (Cloudflare)"
            elif genre == "intranet":
                msg = "intranet Thales : accès refusé ou connexion requise"
            else:
                msg = f"HTTP {r.status_code}, pas un fichier"
            return self.noter(rubrique, titre, url, genre, "ÉCHEC : " + msg, "")
        chemin = os.path.join(sous, base + ext_depuis_reponse(r, url))
        with open(chemin + ".part", "wb") as fh:
            for bloc in r.iter_content(65536):
                fh.write(bloc)
        os.replace(chemin + ".part", chemin)
        self.noter(rubrique, titre, url, genre, "OK", os.path.basename(chemin))

    def noter(self, rubrique, titre, url, genre, statut, fichier):
        print(f"  [{statut}] {titre}")
        self.rapport.append(dict(rubrique=rubrique, titre=titre, source=genre,
                                 url=url, statut=statut, fichier=fichier))

    def ecrire_rapport(self):
        chemin = os.path.join(self.dossier, "rapport.csv")
        with open(chemin, "w", newline="", encoding="utf-8-sig") as fh:
            w = csv.DictWriter(fh, fieldnames=["rubrique", "titre", "source", "url", "statut", "fichier"],
                               delimiter=";")
            w.writeheader()
            w.writerows(self.rapport)
        return chemin


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("-o", "--dossier", default="Accords_SUPPER")
    ap.add_argument("--liste", action="store_true", help="liste les accords sans télécharger")
    args = ap.parse_args()

    dl = Telechargeur(args.dossier)
    total = 0
    for rubrique, page in PAGES.items():
        r = dl.get(page)
        r.raise_for_status()
        accords = extraire_accords(r.text, page)
        print(f"\n== {rubrique} : {len(accords)} accord(s)  ({page})")
        for i, (titre, url, genre) in enumerate(accords, 1):
            if args.liste:
                print(f"  {i:3d}. [{genre}] {titre}\n       {url}")
            else:
                dl.traiter(rubrique, i, titre, url, genre)
        total += len(accords)
    if not args.liste:
        os.makedirs(args.dossier, exist_ok=True)
        print(f"\nRapport : {dl.ecrire_rapport()}")
    sys.exit(0 if total else 1)


if __name__ == "__main__":
    main()
