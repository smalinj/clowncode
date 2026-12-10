package fr.supper.accords;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.View;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Récupère les accords des rubriques « Groupe Thales » et « LAS » du site
 * syndicatsupper.fr, en ouvrant chaque lien dans un navigateur intégré (WebView).
 *
 * - Légifrance : la page de l'accord est ouverte ; si Cloudflare affiche sa
 *   vérification, l'utilisateur la valide lui-même à l'écran. Le lien de
 *   téléchargement de la page est ensuite récupéré. À défaut, la page est
 *   enregistrée en HTML.
 * - Intranet Thales / fichiers directs : téléchargés via le navigateur intégré
 *   (fonctionne seulement là où l'intranet est accessible : smartphone Thales).
 *
 * Fichiers enregistrés dans Téléchargements/Accords_SUPPER/<rubrique>/.
 */
public class MainActivity extends Activity {

    private static final String[][] RUBRIQUES = {
            {"Groupe Thales", "https://syndicatsupper.fr/dossiers-thematiques/accords-groupe/"},
            {"LAS", "https://syndicatsupper.fr/dossiers-thematiques/accords-las/"},
    };
    private static final String DOSSIER = Environment.DIRECTORY_DOWNLOADS + "/Accords_SUPPER/";
    private static final long PAUSE_MS = 2500;      // entre deux accords
    private static final long DELAI_MAX_MS = 90000; // abandon d'un accord bloqué (hors vérification)

    /** Un accord à récupérer. */
    static class Job {
        String rubrique, titre, url, cle, type;
        int num;
        String statut = "", fichier = "";
    }

    private enum Phase { ARRET, LISTE, TELECHARGEMENT, FIN }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private WebView web;
    private TextView etat;
    private Button btnGo, btnPasser;
    private SharedPreferences prefs;

    private Phase phase = Phase.ARRET;
    private boolean enPause = false;
    private final List<Job> jobs = new ArrayList<>();
    private int iRubrique = 0;
    private int iJob = -1;
    private int jeton = 0;          // identifie le job en cours (ignore les rappels périmés)
    private boolean traite = false; // le job en cours a déjà été pris en charge
    private int essais = 0;
    private boolean lance = false;  // un téléchargement/enregistrement est déjà parti pour ce job

    // ------------------------------------------------------------------ UI
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("accords", MODE_PRIVATE);

        LinearLayout racine = new LinearLayout(this);
        racine.setOrientation(LinearLayout.VERTICAL);

        etat = new TextView(this);
        etat.setPadding(24, 24, 24, 8);
        etat.setTextSize(14);
        etat.setText("Appuie sur « Démarrer ». Les accords seront enregistrés dans "
                + "Téléchargements/Accords_SUPPER.\nSi Légifrance affiche une vérification "
                + "« Je ne suis pas un robot », valide-la à l'écran : la suite repart seule.");
        racine.addView(etat);

        LinearLayout barre = new LinearLayout(this);
        barre.setOrientation(LinearLayout.HORIZONTAL);
        btnGo = new Button(this);
        btnGo.setText("Démarrer");
        btnGo.setOnClickListener(v -> appuiGo());
        btnPasser = new Button(this);
        btnPasser.setText("Passer");
        btnPasser.setEnabled(false);
        btnPasser.setOnClickListener(v -> {
            if (phase == Phase.TELECHARGEMENT && iJob >= 0) terminer(jeton, "passé manuellement", "");
        });
        Button btnRaz = new Button(this);
        btnRaz.setText("Tout refaire");
        btnRaz.setOnClickListener(v -> {
            prefs.edit().remove("faits").apply();
            etat.setText("Mémoire effacée : au prochain démarrage, tout sera retéléchargé.");
        });
        barre.addView(btnGo, new LinearLayout.LayoutParams(0, -2, 1));
        barre.addView(btnPasser, new LinearLayout.LayoutParams(0, -2, 1));
        barre.addView(btnRaz, new LinearLayout.LayoutParams(0, -2, 1));
        racine.addView(barre);

        web = new WebView(this);
        racine.addView(web, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(racine);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        web.addJavascriptInterface(new Pont(), "AccordsApp");
        web.setWebViewClient(new Client());
        web.setDownloadListener((url, ua, cd, mime, taille) -> telechargementDirect(jeton, url, ua, cd, mime));
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack() && phase == Phase.ARRET) web.goBack();
        else moveTaskToBack(true);
    }

    private void appuiGo() {
        if (phase == Phase.ARRET || phase == Phase.FIN) {
            jobs.clear();
            iRubrique = 0;
            iJob = -1;
            enPause = false;
            phase = Phase.LISTE;
            btnGo.setText("Pause");
            btnPasser.setEnabled(true);
            chargerRubrique();
        } else {
            enPause = !enPause;
            btnGo.setText(enPause ? "Reprendre" : "Pause");
            if (!enPause && phase == Phase.TELECHARGEMENT && traite) suivant();
            else afficher(enPause ? "En pause." : "Reprise…");
        }
    }

    private void afficher(String msg) {
        ui.post(() -> etat.setText(msg));
    }

    // ----------------------------------------------------- phase 1 : liste
    private void chargerRubrique() {
        String[] r = RUBRIQUES[iRubrique];
        afficher("Lecture de la liste « " + r[0] + " »…");
        jeton++;
        traite = false;
        web.loadUrl(r[1]);
    }

    private static final String JS_LISTE =
            "(function(){var z=document.querySelector('[data-elementor-type=\"wp-page\"]')||document;"
            + "var out=[],vu={};z.querySelectorAll('a[href]').forEach(function(a){"
            + "var u=a.href,m=u.match(/legifrance\\.gouv\\.fr\\/acco\\/id\\/(ACCOTEXT\\d+)/i),t=null,k=u,p;"
            + "if(m){t='legifrance';k=m[1];u='https://www.legifrance.gouv.fr/acco/id/'+m[1];}"
            + "else{try{p=new URL(u);}catch(e){return;}"
            + "if(/peopleonline\\.corp\\.thales$/i.test(p.hostname)&&(p.pathname.indexOf('/download')===0||/\\.pdf$/i.test(p.pathname)))t='intranet';"
            + "else if(/\\.(pdf|docx?|odt)$/i.test(p.pathname))t='fichier';}"
            + "if(!t)return;var ti=(a.innerText||a.textContent||'').replace(/\\s+/g,' ').trim();"
            + "if(k in vu){var o=out[vu[k]];if(o.titre===o.url&&ti)o.titre=ti;return;}"
            + "vu[k]=out.length;out.push({titre:ti||u,url:u,cle:k,type:t});});"
            + "return JSON.stringify(out);})()";

    private void listeChargee() {
        web.evaluateJavascript(JS_LISTE, res -> {
            try {
                String json = (String) new JSONTokener(res).nextValue();
                JSONArray arr = new JSONArray(json);
                String rub = RUBRIQUES[iRubrique][0];
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    Job j = new Job();
                    j.rubrique = rub;
                    j.num = i + 1;
                    j.titre = o.getString("titre");
                    j.url = o.getString("url");
                    j.cle = o.getString("cle");
                    j.type = o.getString("type");
                    jobs.add(j);
                }
            } catch (Exception e) {
                afficher("Impossible de lire la liste « " + RUBRIQUES[iRubrique][0] + " » : " + e);
            }
            iRubrique++;
            if (iRubrique < RUBRIQUES.length) {
                chargerRubrique();
            } else {
                phase = Phase.TELECHARGEMENT;
                afficher(jobs.size() + " accords trouvés. Début des téléchargements…");
                ui.postDelayed(this::suivant, 1500);
            }
        });
    }

    // -------------------------------------------- phase 2 : téléchargements
    private Set<String> faits() {
        return new HashSet<>(prefs.getStringSet("faits", new HashSet<>()));
    }

    private void suivant() {
        if (enPause || phase != Phase.TELECHARGEMENT) return;
        iJob++;
        Set<String> faits = faits();
        while (iJob < jobs.size() && faits.contains(jobs.get(iJob).cle)) {
            jobs.get(iJob).statut = "déjà téléchargé";
            iJob++;
        }
        if (iJob >= jobs.size()) {
            fin();
            return;
        }
        Job j = jobs.get(iJob);
        jeton++;
        traite = false;
        lance = false;
        essais = 0;
        afficher((iJob + 1) + "/" + jobs.size() + " — " + j.rubrique + "\n" + j.titre);
        final int monJeton = jeton;
        ui.postDelayed(() -> {
            if (monJeton == jeton && !traite && !lance && !enChallenge) terminer(monJeton, "ÉCHEC : délai dépassé", "");
        }, DELAI_MAX_MS);
        enChallenge = false;
        web.loadUrl(j.url);
    }

    private boolean enChallenge = false;

    /** Termine le job courant puis passe au suivant après une pause. */
    private void terminer(int tok, String statut, String fichier) {
        ui.post(() -> {
            if (tok != jeton || traite || iJob < 0 || iJob >= jobs.size()) return;
            traite = true;
            Job j = jobs.get(iJob);
            j.statut = statut;
            j.fichier = fichier;
            if (statut.startsWith("OK")) {
                Set<String> f = faits();
                f.add(j.cle);
                prefs.edit().putStringSet("faits", f).apply();
            }
            afficher((iJob + 1) + "/" + jobs.size() + " — " + statut + "\n" + j.titre);
            ui.postDelayed(this::suivant, PAUSE_MS);
        });
    }

    private static final String JS_LEGIFRANCE =
            "(function(){var t=document.title||'';"
            + "if(/just a moment|un instant|attention required|v[ée]rification/i.test(t)"
            + "||document.querySelector('#challenge-form,#challenge-stage,.cf-turnstile,[id^=cf-chl]'))return 'CHALLENGE';"
            + "var c=[];document.querySelectorAll('a[href]').forEach(function(a){"
            + "var h=a.href,x=((a.innerText||'')+' '+(a.title||'')+' '+(a.getAttribute('aria-label')||'')).toLowerCase(),s=0;"
            + "if(/\\/download\\//i.test(h))s+=3;"
            + "if(/\\.(pdf|docx?|odt|rtf)(\\?|$)/i.test(h))s+=3;"
            + "if(/t[ée]l[ée]charg|download/.test(x))s+=2;"
            + "if(/pdf|word|docx/.test(x))s+=1;"
            + "if(s>=3&&h.indexOf('http')===0)c.push([s,h]);});"
            + "c.sort(function(a,b){return b[0]-a[0];});return c.length?c[0][1]:'NONE';})()";

    private void pageLegifranceChargee(int tok) {
        web.evaluateJavascript(JS_LEGIFRANCE, res -> {
            if (tok != jeton || traite) return;
            String r;
            try {
                r = (String) new JSONTokener(res).nextValue();
            } catch (Exception e) {
                r = "NONE";
            }
            if ("CHALLENGE".equals(r)) {
                enChallenge = true;
                afficher("Légifrance demande une vérification : valide-la à l'écran.\n"
                        + jobs.get(iJob).titre);
                return; // la page se rechargera après validation
            }
            enChallenge = false;
            if (lance) return;
            if ("NONE".equals(r)) {
                if (essais++ < 2) { // page pas encore complète : on réessaie
                    ui.postDelayed(() -> pageLegifranceChargee(tok), 2500);
                } else {
                    lance = true;
                    sauverPageHtml(tok, "OK (page enregistrée en HTML, pas de lien de téléchargement trouvé)");
                }
                return;
            }
            lance = true;
            telechargerDansPage(tok, r);
        });
    }

    /** Télécharge un fichier depuis la page courante (mêmes cookies que le navigateur). */
    private void telechargerDansPage(int tok, String url) {
        String js = "(function(u,k){fetch(u,{credentials:'include'}).then(function(r){"
                + "var ct=r.headers.get('content-type')||'',cd=r.headers.get('content-disposition')||'';"
                + "if(!r.ok||ct.indexOf('text/html')>=0){AccordsApp.echec(k,'HTTP '+r.status+' '+ct);return;}"
                + "return r.blob().then(function(b){var f=new FileReader();"
                + "f.onload=function(){AccordsApp.fichier(k,ct,cd,u,String(f.result).split(',')[1]||'');};"
                + "f.readAsDataURL(b);});}).catch(function(e){AccordsApp.echec(k,String(e));});})("
                + JSONObject.quote(url) + "," + tok + ")";
        web.evaluateJavascript(js, null);
    }

    private void sauverPageHtml(int tok, String statut) {
        web.evaluateJavascript("document.documentElement.outerHTML", res -> {
            if (tok != jeton || traite) return;
            try {
                String html = (String) new JSONTokener(res).nextValue();
                Job j = jobs.get(iJob);
                String nom = enregistrer(j, ".html", "text/html",
                        ("<!-- " + j.url + " -->\n" + html).getBytes(StandardCharsets.UTF_8));
                terminer(tok, statut, nom);
            } catch (Exception e) {
                terminer(tok, "ÉCHEC : " + e.getMessage(), "");
            }
        });
    }

    /** Pont appelé par le JavaScript de la page. */
    class Pont {
        @JavascriptInterface
        public void fichier(int tok, String mime, String cd, String url, String b64) {
            ui.post(() -> {
                if (tok != jeton || traite) return;
                try {
                    byte[] data = Base64.decode(b64, Base64.DEFAULT);
                    Job j = jobs.get(iJob);
                    String nom = enregistrer(j, extension(cd, mime, url), mime, data);
                    terminer(tok, "OK", nom);
                } catch (Exception e) {
                    terminer(tok, "ÉCHEC : " + e.getMessage(), "");
                }
            });
        }

        @JavascriptInterface
        public void echec(int tok, String msg) {
            ui.post(() -> {
                if (tok != jeton || traite) return;
                sauverPageHtml(tok, "OK (page enregistrée en HTML ; téléchargement refusé : " + msg + ")");
            });
        }
    }

    /** Fichier servi directement (intranet, PDF) : WebView le signale ici. */
    private void telechargementDirect(int tok, String url, String ua, String cd, String mime) {
        if (phase != Phase.TELECHARGEMENT || tok != jeton || traite || lance || iJob < 0) return;
        lance = true;
        final Job j = jobs.get(iJob);
        afficher((iJob + 1) + "/" + jobs.size() + " — téléchargement…\n" + j.titre);
        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setRequestProperty("User-Agent", ua);
                String cookies = CookieManager.getInstance().getCookie(url);
                if (cookies != null) c.setRequestProperty("Cookie", cookies);
                c.setConnectTimeout(30000);
                c.setReadTimeout(60000);
                int code = c.getResponseCode();
                if (code != 200) throw new Exception("HTTP " + code);
                String ct = c.getContentType() != null ? c.getContentType() : mime;
                String disp = c.getHeaderField("Content-Disposition");
                if (disp == null) disp = cd;
                byte[] data;
                try (InputStream in = c.getInputStream()) {
                    data = lireTout(in);
                }
                String nom = enregistrer(j, extension(disp, ct, url), ct, data);
                terminer(tok, "OK", nom);
            } catch (Exception e) {
                terminer(tok, "ÉCHEC : " + e.getMessage(), "");
            } finally {
                if (c != null) c.disconnect();
            }
        }).start();
    }

    private class Client extends WebViewClient {
        @Override
        public void onPageFinished(WebView v, String url) {
            if (phase == Phase.LISTE && !traite && url != null && url.contains("syndicatsupper.fr")) {
                traite = true;
                listeChargee();
            } else if (phase == Phase.TELECHARGEMENT && iJob >= 0 && iJob < jobs.size() && !traite) {
                Job j = jobs.get(iJob);
                if ("legifrance".equals(j.type)) {
                    if (url != null && url.contains("legifrance.gouv.fr")) {
                        essais = 0;
                        pageLegifranceChargee(jeton);
                    }
                } else if (!lance) {
                    // Une page s'affiche au lieu d'un fichier : connexion intranet requise,
                    // ou intranet inaccessible. On laisse 20 s pour un éventuel login.
                    final int tok = jeton;
                    afficher((iJob + 1) + "/" + jobs.size() + " — une page s'affiche au lieu du fichier"
                            + " (connexion intranet ?). Connecte-toi ou appuie sur « Passer ».\n" + j.titre);
                    ui.postDelayed(() -> {
                        if (tok == jeton && !traite && !lance)
                            terminer(tok, "ÉCHEC : intranet Thales non accessible (page au lieu du fichier)", "");
                    }, 20000);
                }
            }
        }

        @Override
        public void onPageStarted(WebView v, String url, Bitmap favicon) {
            super.onPageStarted(v, url, favicon);
        }

        @Override
        public void onReceivedError(WebView v, WebResourceRequest req, WebResourceError err) {
            if (!req.isForMainFrame() || phase != Phase.TELECHARGEMENT || traite) return;
            String host = req.getUrl().getHost();
            String msg = (host != null && host.endsWith("corp.thales"))
                    ? "intranet Thales injoignable (hors réseau Thales)"
                    : String.valueOf(err.getDescription());
            terminer(jeton, "ÉCHEC : " + msg, "");
        }
    }

    // ------------------------------------------------------------ fichiers
    private static byte[] lireTout(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    static String nettoyer(String s, int max) {
        s = Normalizer.normalize(s, Normalizer.Form.NFKD).replaceAll("\\p{M}", "");
        s = s.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]+", " ").replaceAll("\\s+", " ").trim();
        if (s.length() > max) s = s.substring(0, max).trim();
        return s.isEmpty() ? "document" : s;
    }

    static String extension(String cd, String mime, String url) {
        if (cd != null) {
            Matcher m = Pattern.compile("filename\\*?=(?:UTF-8'')?\"?([^\";]+)", Pattern.CASE_INSENSITIVE).matcher(cd);
            if (m.find()) {
                String f = Uri.decode(m.group(1));
                int p = f.lastIndexOf('.');
                if (p >= 0 && f.length() - p <= 6) return f.substring(p).toLowerCase(Locale.ROOT);
            }
        }
        String mm = mime == null ? "" : mime.split(";")[0].trim().toLowerCase(Locale.ROOT);
        switch (mm) {
            case "application/pdf": return ".pdf";
            case "application/msword": return ".doc";
            case "application/vnd.openxmlformats-officedocument.wordprocessingml.document": return ".docx";
            case "application/vnd.oasis.opendocument.text": return ".odt";
            case "application/rtf": return ".rtf";
            case "text/html": return ".html";
        }
        String g = URLUtil.guessFileName(url, cd, mime);
        int p = g.lastIndexOf('.');
        return p >= 0 ? g.substring(p).toLowerCase(Locale.ROOT) : ".bin";
    }

    /** Enregistre dans Téléchargements/Accords_SUPPER/<rubrique>/ ; renvoie le nom du fichier. */
    private String enregistrer(Job j, String ext, String mime, byte[] data) throws Exception {
        String nom = nettoyer(String.format(Locale.ROOT, "%03d - %s", j.num, j.titre), 140) + ext;
        ecrire(DOSSIER + nettoyer(j.rubrique, 60) + "/", nom, mime, data);
        return nom;
    }

    private void ecrire(String chemin, String nom, String mime, byte[] data) throws Exception {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) { // Android 7 à 9 : écriture directe
            java.io.File dir = new java.io.File(Environment.getExternalStorageDirectory(), chemin);
            if (!dir.isDirectory() && !dir.mkdirs()) throw new Exception("dossier impossible à créer (autorisation stockage ?)");
            java.io.File f = new java.io.File(dir, nom);
            for (int n = 1; f.exists(); n++) {
                int p = nom.lastIndexOf('.');
                f = new java.io.File(dir, p > 0 ? nom.substring(0, p) + " (" + n + ")" + nom.substring(p) : nom + " (" + n + ")");
            }
            try (OutputStream out = new java.io.FileOutputStream(f)) {
                out.write(data);
            }
            return;
        }
        ContentResolver cr = getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.DISPLAY_NAME, nom);
        v.put(MediaStore.Downloads.MIME_TYPE, mime == null ? "application/octet-stream" : mime.split(";")[0]);
        v.put(MediaStore.Downloads.RELATIVE_PATH, chemin);
        v.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new Exception("impossible de créer le fichier");
        try (OutputStream out = cr.openOutputStream(uri)) {
            if (out == null) throw new Exception("impossible d'écrire le fichier");
            out.write(data);
        }
        v.clear();
        v.put(MediaStore.Downloads.IS_PENDING, 0);
        cr.update(uri, v, null, null);
    }

    // ----------------------------------------------------------------- fin
    private void fin() {
        phase = Phase.FIN;
        btnGo.setText("Démarrer");
        btnPasser.setEnabled(false);
        int ok = 0, ko = 0;
        StringBuilder csv = new StringBuilder("﻿rubrique;titre;source;url;statut;fichier\n");
        for (Job j : jobs) {
            if (j.statut.startsWith("OK") || j.statut.startsWith("déjà")) ok++;
            else ko++;
            csv.append(champ(j.rubrique)).append(';').append(champ(j.titre)).append(';')
                    .append(j.type).append(';').append(j.url).append(';')
                    .append(champ(j.statut)).append(';').append(champ(j.fichier)).append('\n');
        }
        String nomRapport = "rapport " + new java.text.SimpleDateFormat("yyyy-MM-dd HH-mm", Locale.ROOT)
                .format(new java.util.Date()) + ".csv";
        String msg = "Terminé : " + ok + " récupérés, " + ko + " en échec.\n";
        try {
            ecrire(DOSSIER, nomRapport, "text/csv", csv.toString().getBytes(StandardCharsets.UTF_8));
            msg += "Détail dans Téléchargements/Accords_SUPPER/" + nomRapport;
        } catch (Exception e) {
            msg += "Rapport non enregistré : " + e.getMessage();
        }
        afficher(msg);
    }

    private static String champ(String s) {
        return "\"" + (s == null ? "" : s.replace("\"", "\"\"")) + "\"";
    }
}
