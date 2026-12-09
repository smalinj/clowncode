# Téléchargement des accords SUPPER (Groupe Thales et LAS)

Ce script récupère tous les documents des onglets **Groupe Thales** et **LAS** de
https://syndicatsupper.fr/dossiers-thematiques/accords-groupe/ :

- les liens directs (PDF, Word…) sont téléchargés tels quels ;
- les liens Légifrance : le script ouvre la page Légifrance et télécharge le PDF.
  S'il n'y en a pas, il enregistre la page en HTML.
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
| `--onglet "Nom"` | traite un autre onglet. Option répétable ; remplace les onglets par défaut |
| `--html page.html` | utilise une copie locale de la page |
