# Téléchargement des accords SUPPER (Groupe Thales et LAS)

Ce script récupère tous les documents des onglets **Groupe Thales** et **LAS** de
https://syndicatsupper.fr/dossiers-thematiques/accords-groupe/ :

- « Groupe Thales » et « LAS » sont deux pages du site (`/accords-groupe/` et `/accords-las/`) ;
- les liens vers l'intranet Thales ne se téléchargent que depuis le réseau Thales (PC ou smartphone Thales) ;
- les liens Légifrance sont protégés par Cloudflare : pour l'instant, le script les liste sans pouvoir les télécharger.
- un `rapport.csv` liste chaque document avec son résultat (OK, déjà présent, erreur).
- si tu relances le script, il ne télécharge que ce qui manque.

## Sur Android (Termux)

1. Installe **Termux** depuis F-Droid. La version du Play Store est obsolète.
2. Dans Termux :
   ```sh
   pkg update && pkg install python git
   pip install requests beautifulsoup4
   termux-setup-storage          # autorise l'accès au stockage du téléphone
   git clone -b claude/beautiful-mayer-tvlxs5 https://github.com/smalinj/clowncode
   ```
3. Lancement (les fichiers arrivent dans le dossier Téléchargements du téléphone) :
   ```sh
   python clowncode/accords_supper/telecharger_accords.py -o ~/storage/downloads/Accords_SUPPER
   ```

Tu peux aussi utiliser **Pydroid 3** : ouvre le fichier, installe `requests` et
`beautifulsoup4` avec son gestionnaire pip, puis exécute le script.

## Sur PC

```sh
pip install requests beautifulsoup4
python telecharger_accords.py
```

## Options

| Option | Effet |
|---|---|
| `--liste` | affiche les liens trouvés, sans rien télécharger (à faire en premier) |
| `-o DOSSIER` | dossier de destination (par défaut `Accords_SUPPER`) |

## Application Android SupperAccord (APK)

Le dossier `android/` contient une application qui fait le même travail dans un
navigateur intégré :

- elle lit les listes « Groupe Thales » et « LAS » sur le site du syndicat ;
- elle ouvre chaque accord. Si Légifrance affiche sa vérification
  anti-robots (Cloudflare), **tu la valides toi-même à l'écran** et l'application
  continue ;
- sur la page Légifrance, elle télécharge le document. Si elle ne trouve pas de
  lien de téléchargement, elle enregistre la page en HTML ;
- les liens de l'intranet Thales ne fonctionnent que depuis un smartphone Thales ;
- les fichiers vont dans **Téléchargements/Accords_SUPPER/Groupe Thales** et
  **…/LAS**, avec un rapport CSV. Les accords déjà récupérés sont sautés aux
  lancements suivants (bouton « Tout refaire » pour repartir de zéro).

**Installation :** sur le dépôt GitHub, ouvre *Releases → supperaccord*, télécharge
`SupperAccord.apk` sur le téléphone, puis ouvre-le. Autorise l'installation
d'applications inconnues si Android le demande. L'APK est recompilé
automatiquement (GitHub Actions) à chaque modification du dossier `android/`.

**Signature :** l'APK est signé avec la clé SupperAccord, si les secrets
`SIGNING_KEYSTORE_B64` et `SIGNING_PASSWORD` sont définis dans
*Settings → Secrets and variables → Actions*. Sans ces secrets, il est signé
avec une clé de debug temporaire. Garde une copie de la clé : sans elle, les
mises à jour devront être installées après désinstallation de l'application.
