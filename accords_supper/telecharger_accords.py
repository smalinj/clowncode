#!/usr/bin/env python3
"""
Télécharge les accords et documents des onglets « Groupe Thales » et « LAS »
de la page https://syndicatsupper.fr/dossiers-thematiques/accords-groupe/

- Liens directs (PDF, DOC, wp-content/uploads...) : téléchargés tels quels.
- Liens Légifrance : la page Légifrance est ouverte, le lien de
  téléchargement (PDF) y est cherché puis téléchargé. À défaut, la page
  est sauvegardée en HTML pour ne rien perdre.
- Les fichiers déjà présents ne sont pas retéléchargés : on peut relancer
  le script à tout moment pour récupérer uniquement les nouveautés.

Dépendances : pip install requests beautifulsoup4
Usage       : python telecharger_accords.py [-o DOSSIER] [--liste] [--onglet NOM ...]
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

PAGE = "https://syndicatsupper.fr/dossiers-thematiques/accords-groupe/"
ONGLETS_DEFAUT = ["Groupe Thales", "LAS"]
EXT_FICHIERS = (".pdf", ".doc", ".docx", ".odt", ".xls", ".xlsx", ".zip", ".ppt", ".pptx", ".rtf")
UA = ("Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36")
PAUSE = 1.0  # secondes entre deux requêtes, pour ménager les serveurs


# ----------------------------------------------------------------- utilitaires
def norm(txt):
    """minuscules, sans accents, espaces compactés"""
    txt = unicodedata.normalize("NFKD", txt or "")
    txt = "".join(c for c in txt if not unicodedata.combining(c))
    return re.sub(r"\s+", " ", txt).strip().lower()


def correspond(titre, onglet):
    """'LAS' doit être un mot entier (pour ne pas matcher 'classes')."""
    t, o = norm(titre), norm(onglet)
    return re.search(r"(?<![a-z0-9])" + re.escape(o) + r"(?![a-z0-9])", t) is not None


def nom_fichier(txt, maxi=150):
    txt = unicodedata.normalize("NFKD", txt)
    txt = "".join(c for c in txt if not unicodedata.combining(c))
    txt = re.sub(r'[\\/:*?"<>|\r\n\t]+', " ", txt)
    txt = re.sub(r"\s+", " ", txt).strip(" .")
    return (txt[:maxi].rstrip(" .")) or "document"


def est_legifrance(url):
    return "legifrance.gouv.fr" in urlparse(url).netloc


def est_fichier_direct(url):
    p = urlparse(url)
    chemin = unquote(p.path).lower()
    return chemin.endswith(EXT_FICHIERS) or "/wp-content/uploads/" in chemin


def ext_depuis_reponse(resp, url):
    cd = resp.headers.get("Content-Disposition", "")
    m = re.search(r"filename\*?=(?:UTF-8'')?\"?([^\";]+)", cd, re.I)
    if m:
        e = os.path.splitext(unquote(m.group(1)))[1]
        if e:
            return e.lower()
    ct = resp.headers.get("Content-Type", "").split(";")[0].strip().lower()
    table = {
        "application/pdf": ".pdf",
        "application/msword": ".doc",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document": ".docx",
        "application/vnd.oasis.opendocument.text": ".odt",
        "application/zip": ".zip",
        "text/html": ".html",
    }
    if ct in table:
        return table[ct]
    e = os.path.splitext(unquote(urlparse(url).path))[1].lower()
    return e if e in EXT_FICHIERS else ".bin"


# ------------------------------------------------- repérage des onglets
def _contenu_par_lien(soup, titre_el):
    """Panneau associé à un titre d'onglet (aria-controls, href=#id, data-tab)."""
    el = titre_el
    for _ in range(3):  # le titre peut être un <span> dans le vrai bouton
        if el is None:
            break
        cible = el.get("aria-controls") or el.get("data-target") or el.get("data-bs-target")
        if not cible and (el.get("href") or "").startswith("#"):
            cible = el["href"]
        if cible:
            panneau = soup.find(id=cible.lstrip("#"))
            if panneau:
                return panneau
        tab = el.get("data-tab")
        if tab:  # Elementor (ancien widget Onglets / Accordéon)
            conteneur = el.find_parent(class_=re.compile(r"elementor-(tabs|accordion|toggle)"))
            zone = conteneur or soup
            panneau = zone.find(class_=re.compile(r"elementor-tab-content"), attrs={"data-tab": tab})
            if panneau:
                return panneau
        el = el.parent
    return None


def _contenu_par_titre(titre_el):
    """Repli : tout ce qui suit un titre jusqu'au prochain titre de même niveau."""
    if titre_el.name == "summary":
        return titre_el.parent  # <details>
    niveau = titre_el.name
    morceaux = []
    for sib in titre_el.find_all_next():
        if sib.name == niveau or (sib.name in ("h1", "h2", "h3", "h4") and sib.name <= niveau):
            break
        if sib.name == "a":
            morceaux.append(sib)
    return morceaux


def trouver_onglets(soup, noms):
    """Renvoie {nom_onglet: [balises <a>]}"""
    candidats = soup.select(
        "[role=tab], .elementor-tab-title, .e-n-tab-title, .elementor-accordion-title, "
        ".elementor-toggle-title, .e-n-accordion-item-title, summary, "
        ".nav-tabs a, .tabs a, .vc_tta-tab a, .et_pb_tab_title a, .su-tabs-nav span, "
        "h1, h2, h3, h4, button"
    )
    resultat = {}
    for nom in noms:
        liens = None
        for c in candidats:
            titre = c.get_text(" ", strip=True)
            if not titre or len(titre) > 80 or not correspond(titre, nom):
                continue
            panneau = _contenu_par_lien(soup, c)
            if panneau is not None:
                liens = panneau.find_all("a", href=True)
            elif c.name in ("h1", "h2", "h3", "h4", "summary"):
                p = _contenu_par_titre(c)
                liens = p.find_all("a", href=True) if hasattr(p, "find_all") else p
            if liens:
                break
        resultat[nom] = liens or []
    return resultat


# ------------------------------------------------------------- Légifrance
def lien_pdf_legifrance(html, base):
    soup = BeautifulSoup(html, "html.parser")
    meilleurs = []
    for a in soup.find_all("a", href=True):
        href = a["href"]
        txt = norm(a.get_text(" ", strip=True) + " " + (a.get("title") or ""))
        u = urljoin(base, href)
        score = 0
        if "/download/" in href:
            score += 3
        if href.lower().split("?")[0].endswith(".pdf"):
            score += 3
        if "pdf" in txt:
            score += 2
        if "telecharger" in txt or "download" in txt:
            score += 2
        if "accord" in txt or "texte" in txt:
            score += 1
        if score >= 3:
            meilleurs.append((score, u))
    meilleurs.sort(key=lambda x: -x[0])
    return meilleurs[0][1] if meilleurs else None


# ------------------------------------------------------------ téléchargement
class Telechargeur:
    def __init__(self, dossier):
        self.dossier = dossier
        self.s = requests.Session()
        self.s.headers.update({"User-Agent": UA, "Accept-Language": "fr-FR,fr;q=0.9"})
        self.rapport = []

    def get(self, url, **kw):
        time.sleep(PAUSE)
        r = self.s.get(url, timeout=60, allow_redirects=True, **kw)
        r.raise_for_status()
        return r

    def _deja_la(self, sous_dossier, base):
        if not os.path.isdir(sous_dossier):
            return None
        for f in os.listdir(sous_dossier):
            if os.path.splitext(f)[0] == base and os.path.getsize(os.path.join(sous_dossier, f)) > 0:
                return f
        return None

    def _ecrire(self, resp, chemin_sans_ext, url):
        chemin = chemin_sans_ext + ext_depuis_reponse(resp, url)
        tmp = chemin + ".part"
        with open(tmp, "wb") as fh:
            for bloc in resp.iter_content(65536):
                fh.write(bloc)
        os.replace(tmp, chemin)
        return chemin

    def traiter(self, onglet, titre, url, numero):
        sous = os.path.join(self.dossier, nom_fichier(onglet))
        os.makedirs(sous, exist_ok=True)
        base = nom_fichier(f"{numero:03d} - {titre}")
        existant = self._deja_la(sous, base)
        if existant:
            self._noter(onglet, titre, url, "déjà présent", existant)
            return
        cible = os.path.join(sous, base)
        try:
            if est_legifrance(url):
                self._legifrance(onglet, titre, url, cible)
            else:
                r = self.get(url, stream=True)
                ct = r.headers.get("Content-Type", "")
                if "text/html" in ct and not est_fichier_direct(url):
                    # page web quelconque : on cherche un PDF dedans, sinon on garde la page
                    html = r.text
                    pdf = lien_pdf_legifrance(html, r.url)
                    if pdf:
                        r2 = self.get(pdf, stream=True)
                        if "text/html" not in r2.headers.get("Content-Type", ""):
                            f = self._ecrire(r2, cible, pdf)
                            self._noter(onglet, titre, url, "OK (PDF trouvé dans la page)", f)
                            return
                    with open(cible + ".html", "w", encoding="utf-8") as fh:
                        fh.write(html)
                    self._noter(onglet, titre, url, "page HTML sauvegardée", cible + ".html")
                else:
                    f = self._ecrire(r, cible, url)
                    self._noter(onglet, titre, url, "OK", f)
        except requests.RequestException as e:
            self._noter(onglet, titre, url, f"ERREUR : {e}", "")

    def _legifrance(self, onglet, titre, url, cible):
        r = self.get(url)
        if "text/html" not in r.headers.get("Content-Type", ""):
            f = self._ecrire(r, cible, url)
            self._noter(onglet, titre, url, "OK (Légifrance direct)", f)
            return
        pdf = lien_pdf_legifrance(r.text, r.url)
        if pdf:
            r2 = self.get(pdf, stream=True, headers={"Referer": r.url})
            if "text/html" not in r2.headers.get("Content-Type", ""):
                f = self._ecrire(r2, cible, pdf)
                self._noter(onglet, titre, url, "OK (PDF Légifrance)", f)
                return
        # pas de PDF : on garde la page (le texte de l'accord y est en général)
        with open(cible + ".html", "w", encoding="utf-8") as fh:
            fh.write(r.text)
        self._noter(onglet, titre, url, "Légifrance : pas de PDF, page HTML sauvegardée", cible + ".html")

    def _noter(self, onglet, titre, url, statut, fichier):
        print(f"  [{statut}] {titre}")
        self.rapport.append({"onglet": onglet, "titre": titre, "url": url,
                             "statut": statut, "fichier": fichier})

    def ecrire_rapport(self):
        chemin = os.path.join(self.dossier, "rapport.csv")
        with open(chemin, "w", newline="", encoding="utf-8-sig") as fh:
            w = csv.DictWriter(fh, fieldnames=["onglet", "titre", "url", "statut", "fichier"], delimiter=";")
            w.writeheader()
            w.writerows(self.rapport)
        return chemin


# ---------------------------------------------------------------------- main
def liens_utiles(balises, base):
    vus, out = set(), []
    for a in balises:
        href = (a.get("href") or "").strip()
        if not href or href.startswith(("#", "mailto:", "tel:", "javascript:")):
            continue
        url = urljoin(base, href)
        if url in vus:
            continue
        # on garde fichiers, Légifrance et liens externes ; on ignore la navigation interne du site
        hote = urlparse(url).netloc
        if "syndicatsupper.fr" in hote and not est_fichier_direct(url):
            continue
        vus.add(url)
        titre = a.get_text(" ", strip=True) or a.get("title") or os.path.basename(unquote(urlparse(url).path))
        out.append((titre, url))
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("-o", "--dossier", default="Accords_SUPPER", help="dossier de destination")
    ap.add_argument("--onglet", action="append", help="onglet à traiter (répétable). Défaut : Groupe Thales, LAS")
    ap.add_argument("--liste", action="store_true", help="liste les liens trouvés sans rien télécharger")
    ap.add_argument("--html", help="utiliser un fichier HTML local de la page au lieu de la télécharger")
    args = ap.parse_args()
    noms = args.onglet or ONGLETS_DEFAUT

    dl = Telechargeur(args.dossier)
    if args.html:
        with open(args.html, encoding="utf-8") as fh:
            html = fh.read()
    else:
        print(f"Lecture de {PAGE}")
        html = dl.get(PAGE).text
    soup = BeautifulSoup(html, "html.parser")
    onglets = trouver_onglets(soup, noms)

    total = 0
    for nom, balises in onglets.items():
        liens = liens_utiles(balises, PAGE)
        print(f"\n== {nom} : {len(liens)} lien(s)")
        if not liens:
            print("   Aucun lien trouvé pour cet onglet : vérifie son nom exact avec --onglet.")
        for i, (titre, url) in enumerate(liens, 1):
            if args.liste:
                genre = "Légifrance" if est_legifrance(url) else ("fichier" if est_fichier_direct(url) else "autre")
                print(f"  {i:3d}. [{genre}] {titre}\n       {url}")
            else:
                dl.traiter(nom, titre, url, i)
        total += len(liens)

    if not args.liste and total:
        os.makedirs(args.dossier, exist_ok=True)
        print(f"\nTerminé. Rapport : {dl.ecrire_rapport()}")
    if total == 0:
        sys.exit(1)


if __name__ == "__main__":
    main()
