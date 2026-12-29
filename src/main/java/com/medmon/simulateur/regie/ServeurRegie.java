package com.medmon.simulateur.regie;

import com.medmon.modele.TypeParametre;
import com.medmon.reception.ContexteTls;
import com.medmon.securite.Authentification;
import com.medmon.simulateur.AppareilSimule;
import com.medmon.simulateur.GenerateurPilote;
import com.medmon.simulateur.scenario.LangageScenario;
import com.medmon.simulateur.scenario.Scenario;
import com.medmon.web.Json;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Panneau de régie de la simulation (HTTPS), servi par le simulateur et non par le poste de surveillance :
 * il fabrique les constantes des patients simulés, il n'a donc rien à faire dans le programme de l'hôpital
 * (aucune porte dérobée capable d'inventer des mesures dans le serveur). Voir docs/adr/0015-regie-simulation.md.
 * <ul>
 *   <li>Comptes <b>administrateurs</b> séparés des soignants (fichier {@code simulateur.regie.comptes}), même
 *       mécanisme (PBKDF2, session, anti force brute), cookie de nom différent ;</li>
 *   <li>écoute par défaut sur 127.0.0.1 seulement (le poste de la régie) ;</li>
 *   <li>toute commande est un POST avec l'en-tête {@code X-Medmon-Action} et une origine vérifiée (CSRF) ;</li>
 *   <li>chaque commande est tracée dans le {@link JournalRegie} avec l'identifiant de l'administrateur.</li>
 * </ul>
 * API :
 * <pre>
 * GET  /api/etat?journal=N     patients (valeurs envoyées, consignes, capteurs, réseau), scénarios en cours, journal après N
 * GET  /api/scenarios          bibliothèque (titre, catégorie, description, attendu, durée, texte)
 * POST /api/verifier           script=...  → étapes lues ou erreurs avec numéro de ligne
 * POST /api/executer           script=... | scenario=id, cibles=tous|hasard:N|PAT-001,PAT-002
 * POST /api/arreter            id=N | id=tout, normaliser=1
 * POST /api/normaliser         cibles=..., transition=10s
 * </pre>
 */
public final class ServeurRegie implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(ServeurRegie.class.getName());
    static final String COOKIE = "__Host-medmon_regie";
    private static final String RACINE = "/regie/";
    private static final int TAILLE_MAX_FORMULAIRE = 64 * 1024;
    private static final java.util.Set<String> PUBLICS = java.util.Set.of("/connexion.html", "/regie.css", "/connexion.js", "/favicon.svg",
            "/appli.webmanifest", "/icone-192.png", "/icone-512.png");
    private static final Map<String, String> TYPES = Map.of(
            "html", "text/html; charset=utf-8", "css", "text/css; charset=utf-8",
            "js", "text/javascript; charset=utf-8", "svg", "image/svg+xml",
            "png", "image/png", "webmanifest", "application/manifest+json");

    private final HttpsServer serveur;
    static { com.medmon.web.ExecuteurWeb.preparerServeurHttp(); }

    private final ExecutorService executeur = com.medmon.web.ExecuteurWeb.creer("regie");
    private final Map<String, AppareilSimule> patients = new LinkedHashMap<>();
    private final MoteurScenarios moteur;
    private final CatalogueScenarios catalogue;
    private final JournalRegie journal;
    private final Authentification authentification;

    /**
     * @param authentification comptes administrateurs ; null : régie ouverte sans connexion (tests seulement)
     */
    public ServeurRegie(InetSocketAddress adresse, SSLContext tls, List<AppareilSimule> appareils,
                        CatalogueScenarios catalogue, JournalRegie journal, Authentification authentification) {
        // Clé : l'appareil (le lit). Le patient d'un lit change à chaque séjour (hôpital simulé).
        for (AppareilSimule a : appareils) patients.put(a.appareilId(), a);
        this.catalogue = Objects.requireNonNull(catalogue);
        this.journal = Objects.requireNonNull(journal);
        this.moteur = new MoteurScenarios(journal);
        this.authentification = authentification;
        try {
            serveur = HttpsServer.create(adresse, 0);
        } catch (IOException e) {
            throw new IllegalStateException("impossible d'ouvrir la régie sur " + adresse, e);
        }
        serveur.setHttpsConfigurator(new HttpsConfigurator(tls) {
            @Override
            public void configure(HttpsParameters p) {
                SSLParameters ssl = getSSLContext().getDefaultSSLParameters();
                ssl.setProtocols(ContexteTls.PROTOCOLES);
                p.setSSLParameters(ssl);
            }
        });
        serveur.setExecutor(executeur);
        serveur.createContext("/api/connexion", gerer(this::connexion, false));
        serveur.createContext("/api/deconnexion", gerer(this::deconnexion, false));
        serveur.createContext("/api/etat", gerer(this::etat, true));
        serveur.createContext("/api/scenarios", gerer(this::scenarios, true));
        serveur.createContext("/api/verifier", gerer(this::verifier, true));
        serveur.createContext("/api/executer", gerer(this::executer, true));
        serveur.createContext("/api/arreter", gerer(this::arreter, true));
        serveur.createContext("/api/normaliser", gerer(this::normaliser, true));
        serveur.createContext("/", gerer(this::statique, true));
    }

    public void demarrer() { serveur.start(); }

    public int port() { return serveur.getAddress().getPort(); }

    public MoteurScenarios moteur() { return moteur; }

    /** Hôpital simulé : la régie affiche l'identité et le séjour de chaque lit, et peut faire sortir ou admettre. */
    private volatile com.medmon.simulateur.HopitalSimule hopital;

    public void relierHopital(com.medmon.simulateur.HopitalSimule h) {
        this.hopital = h;
        serveur.createContext("/api/sortie", gerer(this::faireSortir, true));
        serveur.createContext("/api/admettre", gerer(this::admettre, true));
        serveur.createContext("/api/transferer", gerer(this::transferer, true));
        serveur.createContext("/api/anomalies", gerer(this::reglerAnomalies, true));
    }

    /** Seuils par défaut de la configuration : ceux du poste si les deux programmes lisent le même fichier. */
    private volatile Map<TypeParametre, com.medmon.modele.Seuil> seuilsParDefaut = Map.of();

    /** Permet d'afficher, pour chaque patient, la plage que le poste applique vraiment (selon sa pathologie). */
    public void definirSeuils(Map<TypeParametre, com.medmon.modele.Seuil> parDefaut) {
        this.seuilsParDefaut = Map.copyOf(parDefaut);
    }

    /** POST /api/anomalies : probabilite=0.0002, fréquence des épisodes spontanés de toute l'unité. */
    private void reglerAnomalies(HttpExchange ex) throws IOException {
        Map<String, String> f = formulaireCommande(ex);
        if (f == null) return;
        try {
            double p = Double.parseDouble(f.getOrDefault("probabilite", ""));
            hopital.definirProbabiliteAnomalie(p);
            journal.noter(utilisateur(ex), "toute l'unité", "épisodes spontanés : probabilité " + p + " par mesure");
            repondreJson(ex, 200, "{\"probabilite\":" + Json.nombre(p) + "}");
        } catch (IllegalArgumentException e) {   // couvre aussi un nombre illisible
            repondreJson(ex, 400, Json.erreur("'probabilite' : un nombre entre 0 et 1"));
        }
    }

    /** POST /api/sortie : appareil=APP-101, motif=RETOUR_DOMICILE (DECES, TRANSFERT_REANIMATION...). */
    private void faireSortir(HttpExchange ex) throws IOException {
        Map<String, String> f = formulaireCommande(ex);
        if (f == null) return;
        var h = hopital;
        com.medmon.patients.MotifSortie motif;
        try {
            motif = com.medmon.patients.MotifSortie.valueOf(f.getOrDefault("motif", "RETOUR_DOMICILE"));
        } catch (IllegalArgumentException e) {
            repondreJson(ex, 400, Json.erreur("motif inconnu"));
            return;
        }
        String appareil = f.getOrDefault("appareil", "");
        boolean ok = h != null && h.faireSortir(appareil, motif);
        if (ok) journal.noter(utilisateur(ex), appareil, "sortie demandée (" + motif.libelle() + ")");
        repondreJson(ex, ok ? 200 : 404, ok ? "{\"ok\":true}" : Json.erreur("aucun patient dans ce lit"));
    }

    /** POST /api/admettre : appareil=APP-101 (lit vide) : un nouveau patient arrive tout de suite. */
    private void admettre(HttpExchange ex) throws IOException {
        Map<String, String> f = formulaireCommande(ex);
        if (f == null) return;
        var h = hopital;
        String appareil = f.getOrDefault("appareil", "");
        boolean ok = h != null && h.admettreMaintenant(appareil);
        if (ok) journal.noter(utilisateur(ex), appareil, "admission demandée");
        repondreJson(ex, ok ? 200 : 404, ok ? "{\"ok\":true}" : Json.erreur("lit inconnu ou déjà occupé"));
    }

    /**
     * POST /api/transferer : appareil=APP-101 et vers=APP-104 (lit vide), ou service=REA (le poste choisit le lit) : le
     * patient change de lit et de moniteur.
     */
    private void transferer(HttpExchange ex) throws IOException {
        Map<String, String> f = formulaireCommande(ex);
        if (f == null) return;
        var h = hopital;
        String de = f.getOrDefault("appareil", ""), vers = f.getOrDefault("vers", "");
        if (f.containsKey("service")) {
            transfererVersService(ex, h, de, f.get("service"));
            return;
        }
        boolean ok = h != null && h.transferer(de, vers);
        if (ok) journal.noter(utilisateur(ex), de, "transfert vers " + vers);
        repondreJson(ex, ok ? 200 : 404, ok ? "{\"ok\":true}" : Json.erreur("il faut un patient et un lit d'arrivée vide"));
    }

    private void transfererVersService(HttpExchange ex, com.medmon.simulateur.HopitalSimule h, String de, String service)
            throws IOException {
        com.medmon.patients.UniteSoins unite;
        try {
            unite = com.medmon.patients.UniteSoins.valueOf(service);
        } catch (IllegalArgumentException e) {
            repondreJson(ex, 400, Json.erreur("service inconnu"));
            return;
        }
        if (h == null || h.sejourDe(de).isEmpty()) {
            repondreJson(ex, 404, Json.erreur("aucun patient dans ce lit"));
            return;
        }
        var place = h.transfererVers(de, unite);
        if (place.isEmpty()) {
            repondreJson(ex, 409, Json.erreur(unite.libelle() + " : aucun lit libre"));
            return;
        }
        journal.noter(utilisateur(ex), de, "transfert vers " + unite + ", chambre " + place.get().chambre());
        repondreJson(ex, 200, "{\"ok\":true,\"chambre\":" + Json.texte(place.get().chambre()) + "}");
    }

    // ------------------------------------------------------------------ lecture

    private void etat(HttpExchange ex) throws IOException {
        if (!lecture(ex)) return;
        long apres = 0;
        try {
            apres = Long.parseLong(parametres(ex.getRequestURI().getRawQuery()).getOrDefault("journal", "0"));
        } catch (NumberFormatException ignoree) { /* tout le journal */ }
        StringBuilder sb = new StringBuilder("{\"maintenant\":").append(System.currentTimeMillis());
        sb.append(",\"utilisateur\":").append(Json.texte(utilisateur(ex)));
        sb.append(",\"hopital\":").append(hopital != null);
        if (hopital != null) sb.append(",\"anomalies\":").append(Json.nombre(hopital.probabiliteAnomalie()));
        sb.append(",\"patients\":[");
        boolean premier = true;
        for (AppareilSimule a : patients.values()) {
            if (!premier) sb.append(',');
            premier = false;
            patientJson(sb, a, hopital, seuilsParDefaut);
        }
        sb.append("],\"executions\":[");
        premier = true;
        for (MoteurScenarios.Execution e : moteur.executions()) {
            if (!premier) sb.append(',');
            premier = false;
            sb.append("{\"id\":").append(e.id())
              .append(",\"scenario\":").append(Json.texte(e.scenario().id()))
              .append(",\"titre\":").append(Json.texte(e.scenario().titre()))
              .append(",\"qui\":").append(Json.texte(e.qui()))
              .append(",\"cibles\":").append(Json.tableau(e.cibles().stream().map(AppareilSimule::appareilId).toList(), Json::texte))
              .append(",\"debut\":").append(e.debutMs())
              .append(",\"fin\":").append(e.finMs() == 0 ? "null" : Long.toString(e.finMs()))
              .append(",\"duree\":").append(e.scenario().dureeMs())
              .append(",\"etapes\":").append(e.etapes())
              .append(",\"faites\":").append(e.etapesFaites())
              .append(",\"etat\":").append(Json.texte(e.etat().name())).append('}');
        }
        sb.append("],\"journal\":[");
        premier = true;
        for (JournalRegie.Entree e : journal.depuis(apres)) {
            if (!premier) sb.append(',');
            premier = false;
            sb.append("{\"n\":").append(e.numero()).append(",\"t\":").append(e.instantMs())
              .append(",\"qui\":").append(Json.texte(e.qui())).append(",\"cible\":").append(Json.texte(e.cible()))
              .append(",\"texte\":").append(Json.texte(e.texte())).append('}');
        }
        repondreJson(ex, 200, sb.append("]}").toString());
    }

    private static void patientJson(StringBuilder sb, AppareilSimule a, com.medmon.simulateur.HopitalSimule h,
                                    Map<TypeParametre, com.medmon.modele.Seuil> parDefaut) {
        Map<TypeParametre, com.medmon.modele.Seuil> seuils = parDefaut;
        long maintenant = System.currentTimeMillis();
        sb.append("{\"patient\":").append(Json.texte(a.patientId()))
          .append(",\"enVeille\":").append(a.enVeille());
        if (h != null) {
            h.uniteDe(a.appareilId()).ifPresent(u -> sb.append(",\"unite\":").append(Json.texte(u.name()))
                    .append(",\"uniteLibelle\":").append(Json.texte(u.libelle())));
            var s = h.sejourDe(a.appareilId());
            if (s.isPresent()) {
                var p = s.get().patient();
                var pathologie = s.get().pathologieConnue();
                seuils = pathologie.seuils(parDefaut);   // même calcul que le poste (RegistreSejours)
                sb.append(",\"nom\":").append(Json.texte(p.nomAffiche()))
                  .append(",\"age\":").append(p.age(java.time.LocalDate.now()))
                  .append(",\"sexe\":").append(Json.texte(p.sexe()))
                  .append(",\"motif\":").append(Json.texte(s.get().motif()))
                  .append(",\"pathologie\":").append(Json.texte(pathologie.libelle()))
                  .append(",\"sejour\":").append(Json.texte(s.get().id()));
            }
            h.prochainEvenement(a.appareilId()).ifPresent(t -> sb.append(",\"prochain\":").append(t.toEpochMilli()));
        }
        sb
          .append(",\"appareil\":").append(Json.texte(a.appareilId()))
          .append(",\"chambre\":").append(Json.texte(a.chambre()))
          .append(",\"connecte\":").append(a.connecte())
          .append(",\"silencieux\":").append(a.silencieux())
          .append(",\"reseauCoupe\":").append(a.reseauCoupeJusqua() > maintenant)
          .append(",\"reseauJusqua\":").append(a.reseauCoupeJusqua() == Long.MAX_VALUE ? "\"indefini\""
                  : a.reseauCoupeJusqua() > maintenant ? Long.toString(a.reseauCoupeJusqua()) : "null")
          .append(",\"decalageHorlogeMs\":").append(a.decalageHorlogeMs())
          .append(",\"derniereEmission\":").append(a.derniereEmissionMs())
          .append(",\"parametres\":[");
        var valeurs = a.dernieresValeurs();
        var coupes = a.parametresCoupes();
        boolean premier = true;
        for (AppareilSimule.Voie v : a.voies()) {
            TypeParametre t = v.generateur().type();
            if (!premier) sb.append(',');
            premier = false;
            sb.append("{\"type\":").append(Json.texte(t.name()))
              .append(",\"code\":").append(Json.texte(LangageScenario.code(t)))
              .append(",\"periodeMs\":").append(v.periode().toMillis())
              .append(",\"valeur\":").append(valeurs.containsKey(t) ? Json.nombre(Math.round(valeurs.get(t) * 10) / 10.0) : "null")
              .append(",\"coupe\":").append(coupes.contains(t))
              .append(seuilJson(seuils.get(t), parDefaut.get(t)))
              .append(",\"episode\":").append(Json.texte(v.generateur().etat().name()));
            if (v.generateur() instanceof GenerateurPilote p) {
                sb.append(",\"pilote\":").append(p.pilote())
                  .append(",\"cible\":").append(Json.nombre(p.cible()));
            }
            sb.append('}');
        }
        sb.append("]}");
    }

    /** Plage normale et seuils critiques du patient ; {@code adapte} : la pathologie change ceux par défaut. */
    private static String seuilJson(com.medmon.modele.Seuil s, com.medmon.modele.Seuil parDefaut) {
        if (s == null) return "";
        return ",\"seuil\":{\"min\":" + Json.nombre(s.min()) + ",\"max\":" + Json.nombre(s.max())
                + ",\"critiqueMin\":" + Json.nombre(s.critiqueMin()) + ",\"critiqueMax\":" + Json.nombre(s.critiqueMax())
                + ",\"adapte\":" + !s.equals(parDefaut) + "}";
    }

    private void scenarios(HttpExchange ex) throws IOException {
        if (!lecture(ex)) return;
        repondreJson(ex, 200, Json.tableau(catalogue.tous(), s -> "{\"id\":" + Json.texte(s.id())
                + ",\"titre\":" + Json.texte(s.titre())
                + ",\"categorie\":" + Json.texte(s.categorie())
                + ",\"description\":" + Json.texte(s.description())
                + ",\"attendu\":" + Json.texte(s.attendu())
                + ",\"duree\":" + s.dureeMs()
                + ",\"texte\":" + Json.texte(s.texte()) + "}"));
    }

    // ------------------------------------------------------------------ commandes

    /** POST /api/verifier : lit le script sans l'exécuter (aide de l'éditeur). */
    private void verifier(HttpExchange ex) throws IOException {
        Map<String, String> f = formulaireCommande(ex);
        if (f == null) return;
        try {
            Scenario s = LangageScenario.lire("brouillon", f.getOrDefault("script", ""));
            repondreJson(ex, 200, "{\"ok\":true,\"titre\":" + Json.texte(s.titre()) + ",\"duree\":" + s.dureeMs()
                    + ",\"etapes\":" + Json.tableau(s.etapes(), e -> "{\"t\":" + e.instantMs() + ",\"ligne\":" + e.ligne()
                    + ",\"action\":" + Json.texte(e.action().decrire()) + "}") + "}");
        } catch (LangageScenario.ErreurScenario e) {
            repondreJson(ex, 200, "{\"ok\":false,\"erreurs\":" + Json.tableau(e.erreurs(), Json::texte) + "}");
        }
    }

    /** POST /api/executer : un scénario de la bibliothèque (scenario=id) ou un script (script=...), sur des patients. */
    private void executer(HttpExchange ex) throws IOException {
        Map<String, String> f = formulaireCommande(ex);
        if (f == null) return;
        List<AppareilSimule> cibles;
        try {
            cibles = cibles(f.getOrDefault("cibles", ""));
        } catch (IllegalArgumentException e) {
            repondreJson(ex, 400, Json.erreur(e.getMessage()));
            return;
        }
        Scenario s;
        String id = f.getOrDefault("scenario", "");
        if (!id.isEmpty()) {
            var trouve = catalogue.trouver(id);
            if (trouve.isEmpty()) {
                repondreJson(ex, 404, Json.erreur("scénario inconnu"));
                return;
            }
            s = trouve.get();
        } else {
            try {
                String nom = f.getOrDefault("nom", "commande").strip();
                s = LangageScenario.lire(nom.isEmpty() || nom.length() > 80 ? "commande" : nom, f.getOrDefault("script", ""));
            } catch (LangageScenario.ErreurScenario e) {
                repondreJson(ex, 400, "{\"erreur\":\"script invalide\",\"erreurs\":" + Json.tableau(e.erreurs(), Json::texte) + "}");
                return;
            }
        }
        var execution = moteur.lancer(s, cibles, utilisateur(ex));
        repondreJson(ex, 200, "{\"id\":" + execution.id() + ",\"titre\":" + Json.texte(s.titre())
                + ",\"patients\":" + cibles.size() + "}");
    }

    private void arreter(HttpExchange ex) throws IOException {
        Map<String, String> f = formulaireCommande(ex);
        if (f == null) return;
        boolean normaliser = "1".equals(f.get("normaliser"));
        String id = f.getOrDefault("id", "");
        String qui = utilisateur(ex);
        if (id.equals("tout")) {
            int n = moteur.arreterTout(qui);
            if (normaliser) moteur.normaliser(new ArrayList<>(patients.values()), 10_000, qui);
            repondreJson(ex, 200, "{\"arretes\":" + n + "}");
            return;
        }
        try {
            boolean ok = moteur.arreter(Long.parseLong(id), normaliser, 10_000, qui);
            repondreJson(ex, ok ? 200 : 404, ok ? "{\"arretes\":1}" : Json.erreur("exécution inconnue"));
        } catch (NumberFormatException e) {
            repondreJson(ex, 400, Json.erreur("'id' : un nombre ou « tout »"));
        }
    }

    private void normaliser(HttpExchange ex) throws IOException {
        Map<String, String> f = formulaireCommande(ex);
        if (f == null) return;
        try {
            List<AppareilSimule> c = cibles(f.getOrDefault("cibles", "tous"));
            long t = LangageScenario.duree(f.getOrDefault("transition", "10s"));
            moteur.normaliser(c, t, utilisateur(ex));
            repondreJson(ex, 200, "{\"patients\":" + c.size() + "}");
        } catch (IllegalArgumentException e) {
            repondreJson(ex, 400, Json.erreur(e.getMessage()));
        }
    }

    /** « tous », « hasard:N » (N patients tirés au sort) ou une liste d'identifiants séparés par des virgules. */
    List<AppareilSimule> cibles(String texte) {
        String t = texte.strip();
        if (t.isEmpty()) throw new IllegalArgumentException("aucun patient choisi");
        // Lits vides exclus : un scénario sur un moniteur en veille ne montrerait rien.
        if (t.equals("tous")) return new ArrayList<>(patients.values().stream().filter(a -> !a.enVeille()).toList());
        if (t.startsWith("hasard:")) {
            int n;
            try {
                n = Integer.parseInt(t.substring(7));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("hasard:N attend un nombre");
            }
            if (n < 1) throw new IllegalArgumentException("hasard:N avec N ≥ 1");
            List<AppareilSimule> tous = new ArrayList<>(patients.values().stream().filter(a -> !a.enVeille()).toList());
            Collections.shuffle(tous);
            return tous.subList(0, Math.min(n, tous.size()));
        }
        List<AppareilSimule> r = new ArrayList<>();
        for (String id : t.split(",")) {
            // Identifiant d'appareil, ou du patient actuellement branché.
            AppareilSimule a = patients.get(id.strip());
            if (a == null) a = patients.values().stream().filter(x -> x.patientId().equals(id.strip())).findFirst().orElse(null);
            if (a == null) throw new IllegalArgumentException("patient inconnu : " + com.medmon.securite.PourJournal.nettoyer(id.strip()));
            if (!r.contains(a)) r.add(a);
        }
        return r;
    }

    // ------------------------------------------------------------------ connexion des administrateurs

    private void connexion(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equals("POST")) {
            repondreTexte(ex, 405, "méthode non autorisée");
            return;
        }
        if (authentification == null) {
            rediriger(ex, "/");
            return;
        }
        if (!origineAutorisee(ex)) {
            repondreTexte(ex, 403, "origine refusée");
            return;
        }
        byte[] corps = ex.getRequestBody().readNBytes(4097);
        if (corps.length > 4096) {
            repondreTexte(ex, 413, "formulaire trop long");
            return;
        }
        Map<String, String> f = parametres(new String(corps, StandardCharsets.UTF_8));
        String qui = com.medmon.securite.PourJournal.nettoyer(f.get("identifiant"));
        String ip = ex.getRemoteAddress().getAddress().getHostAddress();
        switch (authentification.connecter(f.getOrDefault("identifiant", "").strip(), f.getOrDefault("motdepasse", "").toCharArray(), ip)) {
            case Authentification.Resultat.Reussie(String jeton) -> {
                ex.getResponseHeaders().add("Set-Cookie", COOKIE + "=" + jeton + "; Path=/; Max-Age="
                        + authentification.dureeSession().toSeconds() + "; Secure; HttpOnly; SameSite=Strict");
                journal.noter(qui, null, "connexion à la régie depuis " + ip);
                rediriger(ex, "/");
            }
            case Authentification.Resultat.Refusee() -> {
                journal.noter(qui, null, "connexion refusée depuis " + ip);
                rediriger(ex, "/connexion.html?erreur=identifiants");
            }
            case Authentification.Resultat.Bloquee(var reste) -> rediriger(ex, "/connexion.html?erreur=bloque");
        }
    }

    private void deconnexion(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equals("POST")) {
            repondreTexte(ex, 405, "méthode non autorisée");
            return;
        }
        if (authentification != null) {
            String jeton = jeton(ex);
            authentification.session(jeton).ifPresent(qui -> journal.noter(qui, null, "déconnexion"));
            authentification.deconnecter(jeton);
        }
        ex.getResponseHeaders().add("Set-Cookie", COOKIE + "=; Path=/; Max-Age=0; Secure; HttpOnly; SameSite=Strict");
        rediriger(ex, "/connexion.html");
    }

    private String utilisateur(HttpExchange ex) {
        return authentification == null ? "régie" : authentification.session(jeton(ex)).orElse("inconnu");
    }

    private static String jeton(HttpExchange ex) {
        for (String entete : ex.getRequestHeaders().getOrDefault("Cookie", List.of())) {
            for (String morceau : entete.split(";")) {
                String m = morceau.strip();
                if (m.startsWith(COOKIE + "=")) return m.substring(COOKIE.length() + 1);
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ HTTP

    private void statique(HttpExchange ex) throws IOException {
        if (!lecture(ex)) return;
        String chemin = ex.getRequestURI().getPath();
        if (chemin.equals("/")) chemin = "/index.html";
        String relatif = chemin.substring(1);
        String ext = relatif.substring(relatif.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        String type = TYPES.get(ext);
        if (!relatif.matches("[a-z0-9-]+\\.[a-z0-9]+") || type == null) {
            repondreTexte(ex, 404, "introuvable");
            return;
        }
        String ressource = relatif.equals("favicon.svg") ? "/web/favicon.svg" : RACINE + relatif;
        byte[] contenu;
        try (InputStream in = ServeurRegie.class.getResourceAsStream(ressource)) {
            if (in == null) {
                repondreTexte(ex, 404, "introuvable");
                return;
            }
            contenu = in.readAllBytes();
        }
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        if (ext.equals("html")) {
            ex.getResponseHeaders().set("Content-Security-Policy",
                    "default-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'; connect-src 'self'; form-action 'self'; frame-ancestors 'none'");
        }
        envoyer(ex, 200, contenu);
    }

    @FunctionalInterface
    private interface Traitement {
        void traiter(HttpExchange ex) throws IOException;
    }

    /** En-têtes de sécurité, contrôle de session (si {@code protege}), erreurs journalisées, échange toujours fermé. */
    private HttpHandler gerer(Traitement t, boolean protege) {
        return ex -> {
            try (ex) {
                var h = ex.getResponseHeaders();
                h.set("X-Content-Type-Options", "nosniff");
                h.set("Strict-Transport-Security", "max-age=31536000");
                h.set("X-Frame-Options", "DENY");
                h.set("Referrer-Policy", "same-origin");
                h.set("Cross-Origin-Opener-Policy", "same-origin");
                h.set("Cross-Origin-Resource-Policy", "same-origin");
                if (protege && authentification != null && !PUBLICS.contains(ex.getRequestURI().getPath())
                        && authentification.session(jeton(ex)).isEmpty()) {
                    String chemin = ex.getRequestURI().getPath();
                    if (chemin.equals("/") || chemin.endsWith(".html")) rediriger(ex, "/connexion.html");
                    else repondreJson(ex, 401, Json.erreur("connexion requise"));
                    return;
                }
                t.traiter(ex);
            } catch (IOException e) {
                LOG.log(Level.FINE, "échange interrompu : " + ex.getRequestURI(), e);
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "erreur sur " + ex.getRequestURI(), e);
                try {
                    repondreJson(ex, 500, Json.erreur("erreur interne"));
                } catch (IOException | RuntimeException ignoree) { /* déjà répondu */ }
            }
        };
    }

    /** Formulaire d'une commande : POST, origine du même site, en-tête X-Medmon-Action ; null si refusé (déjà répondu). */
    private Map<String, String> formulaireCommande(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equals("POST")) {
            ex.getResponseHeaders().set("Allow", "POST");
            repondreTexte(ex, 405, "méthode non autorisée");
            return null;
        }
        if (!origineAutorisee(ex) || ex.getRequestHeaders().getFirst("X-Medmon-Action") == null) {
            repondreJson(ex, 403, Json.erreur("requête refusée"));
            return null;
        }
        byte[] corps = ex.getRequestBody().readNBytes(TAILLE_MAX_FORMULAIRE + 1);
        if (corps.length > TAILLE_MAX_FORMULAIRE) {
            repondreJson(ex, 413, Json.erreur("script trop long"));
            return null;
        }
        return parametres(new String(corps, StandardCharsets.UTF_8));
    }

    private static boolean origineAutorisee(HttpExchange ex) {
        String origine = ex.getRequestHeaders().getFirst("Origin");
        String hote = ex.getRequestHeaders().getFirst("Host");
        if (origine == null || origine.equals("null")) return origine == null;
        return hote != null && origine.equals("https://" + hote);
    }

    private static boolean lecture(HttpExchange ex) throws IOException {
        String m = ex.getRequestMethod();
        if (m.equals("GET") || m.equals("HEAD")) return true;
        ex.getResponseHeaders().set("Allow", "GET, HEAD");
        repondreTexte(ex, 405, "méthode non autorisée");
        return false;
    }

    private static void rediriger(HttpExchange ex, String destination) throws IOException {
        ex.getResponseHeaders().set("Location", destination);
        envoyer(ex, 303, new byte[0]);
    }

    private static void repondreJson(HttpExchange ex, int statut, String json) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        envoyer(ex, statut, json.getBytes(StandardCharsets.UTF_8));
    }

    private static void repondreTexte(HttpExchange ex, int statut, String texte) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        envoyer(ex, statut, texte.getBytes(StandardCharsets.UTF_8));
    }

    private static void envoyer(HttpExchange ex, int statut, byte[] corps) throws IOException {
        com.medmon.web.Http.viderRequete(ex);
        if (ex.getRequestMethod().equals("HEAD")) {
            ex.sendResponseHeaders(statut, -1);
            return;
        }
        ex.sendResponseHeaders(statut, corps.length == 0 ? -1 : corps.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(corps);
        }
    }

    static Map<String, String> parametres(String requete) {
        Map<String, String> p = new HashMap<>();
        if (requete == null || requete.isEmpty()) return p;
        for (String paire : requete.split("&")) {
            int i = paire.indexOf('=');
            try {
                p.putIfAbsent(URLDecoder.decode(i < 0 ? paire : paire.substring(0, i), StandardCharsets.UTF_8),
                        URLDecoder.decode(i < 0 ? "" : paire.substring(i + 1), StandardCharsets.UTF_8));
            } catch (IllegalArgumentException ignoree) { /* encodage invalide : ignoré */ }
        }
        return p;
    }

    @Override
    public void close() {
        moteur.close();
        serveur.stop(0);
        executeur.shutdownNow();
    }
}
