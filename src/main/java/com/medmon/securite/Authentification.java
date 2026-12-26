package com.medmon.securite;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Connexion des soignants au tableau de bord.
 * <ul>
 *   <li>Comptes : fichier properties {@code identifiant=ROLE;empreinte} (voir {@link Role} et {@link MotsDePasse}),
 *       créé avec {@link OutilCompte} ou depuis la page d'administration. Sans rôle (fichiers d'avant l'ADR 0019), le
 *       compte est infirmier. Le fichier est relu dès qu'il change, sans redémarrage ;</li>
 *   <li>Sessions : jeton aléatoire de 256 bits gardé en mémoire, envoyé au navigateur dans un cookie
 *       {@code HttpOnly; Secure; SameSite=Strict}, valable {@code dureeSession} (une garde, 12 h par défaut) ;
 *       un écran resté ouvert garde ensuite l'affichage seul (ADR 0039) ;</li>
 *   <li>Force brute : après {@value #ECHECS_MAX} échecs pour un même identifiant, il est bloqué
 *       {@link #BLOCAGE} (le message d'erreur ne dit pas si l'identifiant existe).</li>
 * </ul>
 * Thread-safe.
 */
public final class Authentification {
    static final int ECHECS_MAX = 5;
    static final Duration BLOCAGE = Duration.ofMinutes(1);
    /** Échecs tolérés depuis une même adresse IP (tous identifiants confondus) avant blocage : contre la pulvérisation. */
    static final int ECHECS_MAX_PAR_ADRESSE = 20;
    /** Vérifications PBKDF2 simultanées (~100 ms de CPU chacune) : un flot de tentatives ne peut pas saturer le CPU
     *  qui reçoit les mesures des patients. Au-delà, la tentative est refusée comme « bloquée ». */
    static final int VERIFICATIONS_SIMULTANEES = 4;
    /** Taille maximale de la table des échecs : bornée pour qu'un flot d'identifiants inventés n'épuise pas la mémoire. */
    static final int ECHECS_SUIVIS_MAX = 10_000;
    private final java.util.concurrent.Semaphore verifications = new java.util.concurrent.Semaphore(VERIFICATIONS_SIMULTANEES);
    private static final SecureRandom HASARD = new SecureRandom();

    /**
     * Sursis d'un écran de surveillance après la fin de sa session, compté depuis sa dernière seconde de flux ouvert :
     * une coupure réseau ou un navigateur rechargé ne doit pas éteindre l'écran (ADR 0039).
     */
    static final Duration SURSIS_ECRAN = Duration.ofMinutes(30);

    /** @param ecranJusqua fin du sursis d'écran (null : aucun flux temps réel ouvert avec cette session) */
    private record Session(String identifiant, Instant expiration, Instant ecranJusqua) {
        boolean terminee(Instant maintenant) { return !maintenant.isBefore(expiration); }

        boolean fermee(Instant maintenant) {
            return terminee(maintenant) && (ecranJusqua == null || !maintenant.isBefore(ecranJusqua));
        }
    }

    private record Echecs(int nombre, Instant blocageJusqua) {}

    /**
     * Un compte sans son mot de passe.
     *
     * @param ecranSeul sa session est terminée : l'écran resté ouvert affiche et sonne encore, mais ne peut plus agir
     */
    public record Compte(String identifiant, Role role, boolean ecranSeul) {
        public Compte(String identifiant, Role role) { this(identifiant, role, false); }

        /** Droits du rôle ; la seule consultation quand la session est terminée. */
        public java.util.Set<Droit> droits() {
            if (!ecranSeul) return role.droits();
            return role.peut(Droit.CONSULTER) ? java.util.Set.of(Droit.CONSULTER) : java.util.Set.of();
        }

        public boolean peut(Droit droit) { return droits().contains(droit); }
    }

    private record Fiche(Role role, String empreinte) {
        /** « ROLE;empreinte », ou « empreinte » seule : infirmier. */
        static Fiche lire(String valeur) {
            int i = valeur.indexOf(';');
            return i < 0 ? new Fiche(Role.INFIRMIER, valeur.strip())
                    : new Fiche(Role.lire(valeur.substring(0, i)), valeur.substring(i + 1).strip());
        }

        String ecrire() { return role.name() + ";" + empreinte; }
    }

    private volatile Map<String, Fiche> comptes;
    /** Fichier des comptes (null : comptes fournis en mémoire, non modifiables). */
    private final Path fichier;
    private volatile String versionFichier;
    private final Duration dureeSession;
    private final Clock horloge;
    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Echecs> echecs = new ConcurrentHashMap<>();

    public Authentification(Map<String, String> comptes, Duration dureeSession) {
        this(comptes, dureeSession, Clock.systemUTC());
    }

    Authentification(Map<String, String> comptes, Duration dureeSession, Clock horloge) {
        this(comptes, dureeSession, horloge, null);
    }

    private Authentification(Map<String, String> valeurs, Duration dureeSession, Clock horloge, Path fichier) {
        if (valeurs.isEmpty()) throw new IllegalArgumentException("aucun compte soignant");
        this.comptes = fiches(valeurs);
        this.fichier = fichier;
        this.dureeSession = dureeSession;
        this.horloge = horloge;
        this.empreinteFactice = MotsDePasse.hacher("factice".toCharArray(), iterations(this.comptes.values().iterator().next().empreinte()));
    }

    /**
     * Empreinte factice : vérifiée quand l'identifiant est inconnu, pour ne pas le révéler par le temps de réponse.
     * Même nombre d'itérations que les vrais comptes, sinon la différence de temps trahirait l'identifiant.
     */
    private final String empreinteFactice;

    private static int iterations(String empreinte) {
        try {
            return Integer.parseInt(empreinte.split("\\$")[1]);
        } catch (RuntimeException e) {
            return MotsDePasse.ITERATIONS;
        }
    }

    private static Map<String, Fiche> fiches(Map<String, String> valeurs) {
        Map<String, Fiche> r = new java.util.HashMap<>();
        valeurs.forEach((id, v) -> r.put(id, Fiche.lire(v)));
        return Map.copyOf(r);
    }

    /** Charge les comptes depuis le fichier ; les changements suivants sont pris en compte sans redémarrage. */
    public static Authentification depuisFichier(Path fichier, Duration dureeSession) {
        String version = version(fichier);
        Authentification a = new Authentification(lireFichier(fichier), dureeSession, Clock.systemUTC(), fichier);
        a.versionFichier = version;
        return a;
    }

    private static Map<String, String> lireFichier(Path fichier) {
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(fichier, StandardCharsets.UTF_8)) {
            p.load(r);
        } catch (IOException e) {
            throw new IllegalStateException("fichier des comptes illisible : " + fichier, e);
        }
        Map<String, String> comptes = new java.util.HashMap<>();
        for (String id : p.stringPropertyNames()) comptes.put(id, p.getProperty(id).strip());
        return comptes;
    }

    /** Date et taille du fichier : change à chaque écriture. */
    private static String version(Path fichier) {
        try {
            return Files.getLastModifiedTime(fichier) + "/" + Files.size(fichier);
        } catch (IOException e) {
            return "";
        }
    }

    /**
     * Relit le fichier des comptes s'il a changé (commande {@link OutilCompte}, autre processus). Un fichier devenu
     * illisible ou vide est ignoré : on garde les comptes connus plutôt que d'enfermer tout le monde dehors.
     */
    public synchronized void rechargerSiModifie() {
        if (fichier == null) return;
        String version = version(fichier);
        if (version.isEmpty() || version.equals(versionFichier)) return;
        try {
            Map<String, String> lus = lireFichier(fichier);
            if (lus.isEmpty()) return;
            adopter(fiches(lus));
            versionFichier = version;
        } catch (IllegalStateException | IllegalArgumentException e) {
            System.getLogger(Authentification.class.getName()).log(System.Logger.Level.WARNING,
                    "fichier des comptes ignoré, comptes précédents gardés : " + e.getMessage());
            versionFichier = version;   // une seule alerte par version du fichier
        }
    }

    /** Applique de nouveaux comptes ; ferme les sessions des comptes supprimés ou dont le mot de passe a changé. */
    private void adopter(Map<String, Fiche> nouveaux) {
        Map<String, Fiche> anciens = comptes;
        comptes = nouveaux;
        sessions.values().removeIf(s -> {
            Fiche avant = anciens.get(s.identifiant());
            Fiche apres = nouveaux.get(s.identifiant());
            return apres == null || avant == null || !avant.empreinte().equals(apres.empreinte());
        });
    }

    /** Comptes connus, par ordre alphabétique (sans les empreintes). */
    public java.util.List<Compte> comptes() {
        return comptes.entrySet().stream().map(e -> new Compte(e.getKey(), e.getValue().role()))
                .sorted(java.util.Comparator.comparing(Compte::identifiant)).toList();
    }

    /**
     * Crée ou modifie un compte, tout de suite et dans le fichier.
     *
     * @param motDePasse null pour garder le mot de passe actuel (changement de rôle seulement)
     * @throws IllegalArgumentException si la demande est invalide (message affichable)
     */
    public synchronized void enregistrerCompte(String identifiant, Role role, char[] motDePasse) {
        rechargerSiModifie();
        Fiche actuelle = comptes.get(identifiant);
        if (actuelle == null && motDePasse == null) throw new IllegalArgumentException("mot de passe obligatoire pour un nouveau compte");
        if (role != Role.ADMIN) refuserSiDernierAdmin(identifiant);
        ajouterCompte(fichierModifiable(), identifiant, role, motDePasse);
        rechargerSiModifie();
    }

    /** Supprime un compte et ferme ses sessions. */
    public synchronized void supprimerCompte(String identifiant) {
        rechargerSiModifie();
        if (!comptes.containsKey(identifiant)) throw new IllegalArgumentException("compte inconnu : " + identifiant);
        refuserSiDernierAdmin(identifiant);
        modifierFichier(fichierModifiable(), p -> p.remove(identifiant));
        rechargerSiModifie();
    }

    private Path fichierModifiable() {
        if (fichier == null) throw new IllegalStateException("comptes en mémoire : non modifiables");
        return fichier;
    }

    /** Sans administrateur, plus personne ne pourrait gérer les comptes depuis la page. */
    private void refuserSiDernierAdmin(String identifiant) {
        Fiche f = comptes.get(identifiant);
        if (f != null && f.role() == Role.ADMIN
                && comptes.values().stream().filter(x -> x.role() == Role.ADMIN).count() == 1) {
            throw new IllegalArgumentException("c'est le dernier administrateur : créez-en un autre d'abord");
        }
    }

    /**
     * Mode développement seulement : si le fichier des comptes n'existe pas, crée le compte {@code identifiant}
     * avec un mot de passe aléatoire et le renvoie (à afficher une fois dans la console).
     */
    public static Optional<String> creerCompteSiAbsent(Path fichier, String identifiant) {
        if (Files.exists(fichier)) return Optional.empty();
        String motDePasse = MotsDePasse.aleatoire(12);
        ajouterCompte(fichier, identifiant, motDePasse.toCharArray());
        return Optional.of(motDePasse);
    }

    /**
     * Garantit qu'il existe au moins un compte de ce rôle. S'il n'y en a pas, en crée un (nommé {@code identifiant},
     * ou {@code identifiant-2}... si le nom est pris) avec un mot de passe aléatoire.
     *
     * @return le compte créé et son mot de passe, à afficher une seule fois ; vide si le rôle existait déjà
     */
    public static Optional<Map.Entry<String, String>> garantirRole(Path fichier, String identifiant, Role role) {
        Map<String, Fiche> existants = Files.exists(fichier) ? fiches(lireFichier(fichier)) : Map.of();
        if (existants.values().stream().anyMatch(f -> f.role() == role)) return Optional.empty();
        String nom = identifiant;
        for (int i = 2; existants.containsKey(nom); i++) nom = identifiant + "-" + i;
        String motDePasse = MotsDePasse.aleatoire(12);
        ajouterCompte(fichier, nom, role, motDePasse.toCharArray());
        return Optional.of(Map.entry(nom, motDePasse));
    }

    /** Ajoute un compte infirmier, ou change le mot de passe d'un compte existant sans toucher à son rôle. */
    public static void ajouterCompte(Path fichier, String identifiant, char[] motDePasse) {
        ajouterCompte(fichier, identifiant, null, motDePasse);
    }

    /**
     * Ajoute ou modifie un compte dans le fichier.
     *
     * @param role       null pour garder le rôle actuel (infirmier pour un nouveau compte)
     * @param motDePasse null pour garder le mot de passe actuel
     */
    public static void ajouterCompte(Path fichier, String identifiant, Role role, char[] motDePasse) {
        if (identifiant == null || !identifiant.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new IllegalArgumentException("identifiant invalide (lettres, chiffres, . _ -) : " + identifiant);
        }
        if (motDePasse != null && motDePasse.length < LONGUEUR_MIN) {
            throw new IllegalArgumentException("mot de passe trop court (" + LONGUEUR_MIN + " caractères minimum)");
        }
        modifierFichier(fichier, p -> {
            Fiche avant = p.getProperty(identifiant) == null ? null : Fiche.lire(p.getProperty(identifiant));
            if (avant == null && motDePasse == null) throw new IllegalArgumentException("mot de passe obligatoire pour un nouveau compte");
            p.setProperty(identifiant, new Fiche(role != null ? role : avant != null ? avant.role() : Role.INFIRMIER,
                    motDePasse != null ? MotsDePasse.hacher(motDePasse) : avant.empreinte()).ecrire());
        });
    }

    /** Longueur minimale d'un mot de passe. */
    public static final int LONGUEUR_MIN = 10;

    /** Écrit à côté puis remplace : une coupure pendant l'écriture ne peut pas laisser un fichier à moitié vide. */
    private static void modifierFichier(Path fichier, java.util.function.Consumer<Properties> changement) {
        try {
            Path dossier = fichier.toAbsolutePath().getParent();
            Files.createDirectories(dossier);
            Properties p = new Properties();
            if (Files.exists(fichier)) {
                try (Reader r = Files.newBufferedReader(fichier, StandardCharsets.UTF_8)) { p.load(r); }
            }
            changement.accept(p);
            Path neuf = Files.createTempFile(dossier, "comptes", ".tmp");   // lisible par son seul propriétaire
            try {
                try (Writer w = Files.newBufferedWriter(neuf, StandardCharsets.UTF_8)) {
                    p.store(w, "Comptes (identifiant=ROLE;empreinte PBKDF2). Ne jamais versionner ce fichier.");
                }
                Files.move(neuf, fichier, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(neuf);
            }
        } catch (IOException e) {
            throw new IllegalStateException("écriture impossible : " + fichier, e);
        }
    }

    /** Résultat d'une tentative de connexion. */
    public sealed interface Resultat {
        record Reussie(String jeton) implements Resultat {}
        record Refusee() implements Resultat {}
        record Bloquee(Duration reste) implements Resultat {}
    }

    public Resultat connecter(String identifiant, char[] motDePasse) {
        return connecter(identifiant, motDePasse, null);
    }

    /**
     * @param adresse adresse IP du poste (null si inconnue) : au-delà de {@value #ECHECS_MAX_PAR_ADRESSE} échecs,
     *                elle est bloquée {@link #BLOCAGE}, quel que soit l'identifiant essayé.
     */
    public Resultat connecter(String identifiant, char[] motDePasse, String adresse) {
        Instant maintenant = horloge.instant();
        String cle = identifiant == null ? "" : identifiant;
        String cleAdresse = adresse == null ? null : "ip:" + adresse;
        for (String k : new String[] {cle, cleAdresse}) {
            Echecs e = k == null ? null : echecs.get(k);
            if (e != null && e.blocageJusqua() != null && maintenant.isBefore(e.blocageJusqua())) {
                return new Resultat.Bloquee(Duration.between(maintenant, e.blocageJusqua()));
            }
        }
        rechargerSiModifie();
        if (!verifications.tryAcquire()) return new Resultat.Bloquee(Duration.ofSeconds(1));
        boolean ok;
        try {
            Fiche fiche = comptes.get(cle);
            String empreinte = fiche == null ? null : fiche.empreinte();
            ok = MotsDePasse.verifier(motDePasse, empreinte == null ? empreinteFactice : empreinte) && empreinte != null;
        } finally {
            verifications.release();
        }
        if (!ok) {
            borner(maintenant);
            noterEchec(cle, ECHECS_MAX, maintenant);
            if (cleAdresse != null) noterEchec(cleAdresse, ECHECS_MAX_PAR_ADRESSE, maintenant);
            return new Resultat.Refusee();
        }
        echecs.remove(cle);
        purgerSessionsExpirees(maintenant);
        String jeton = nouveauJeton();
        sessions.put(jeton, new Session(cle, maintenant.plus(dureeSession), null));
        return new Resultat.Reussie(jeton);
    }

    private void noterEchec(String cle, int max, Instant maintenant) {
        echecs.compute(cle, (k, ancien) -> {
            int n = (ancien == null || ancien.blocageJusqua() != null ? 0 : ancien.nombre()) + 1;
            return n >= max ? new Echecs(0, maintenant.plus(BLOCAGE)) : new Echecs(n, null);
        });
    }

    /** Oublie les blocages expirés, puis tout si la table reste trop grande (identifiants inventés en masse). */
    private void borner(Instant maintenant) {
        if (echecs.size() < ECHECS_SUIVIS_MAX) return;
        echecs.values().removeIf(e -> e.blocageJusqua() != null && !maintenant.isBefore(e.blocageJusqua()));
        if (echecs.size() >= ECHECS_SUIVIS_MAX) echecs.entrySet().removeIf(en -> en.getValue().blocageJusqua() == null);
    }

    /** Compte connecté avec ce jeton, avec son rôle actuel (un changement de rôle s'applique tout de suite). */
    public Optional<Compte> compte(String jeton) {
        Session s = ouverte(jeton);
        Fiche f = s == null ? null : comptes.get(s.identifiant());
        return f == null ? Optional.empty()
                : Optional.of(new Compte(s.identifiant(), f.role(), s.terminee(horloge.instant())));
    }

    /** Identifiant du soignant connecté avec ce jeton, si la session est valide ou si son écran est en sursis. */
    public Optional<String> session(String jeton) {
        return Optional.ofNullable(ouverte(jeton)).map(Session::identifiant);
    }

    private Session ouverte(String jeton) {
        Session s = jeton == null ? null : sessions.get(jeton);
        if (s == null || !s.fermee(horloge.instant())) return s;
        sessions.remove(jeton);
        return null;
    }

    /**
     * Un écran suit les patients avec cette session en ce moment : à sa fin, il gardera l'affichage et l'alarme, sans
     * pouvoir agir ({@link Compte#ecranSeul}). Sans effet sur une session fermée : elle ne revient jamais.
     */
    public void ecranOuvert(String jeton) {
        Instant maintenant = horloge.instant();
        sessions.computeIfPresent(jeton, (j, s) -> s.fermee(maintenant) ? null
                : new Session(s.identifiant(), s.expiration(), maintenant.plus(SURSIS_ECRAN)));
    }

    public void deconnecter(String jeton) {
        if (jeton != null) sessions.remove(jeton);
    }

    public Duration dureeSession() { return dureeSession; }

    private void purgerSessionsExpirees(Instant maintenant) {
        sessions.values().removeIf(s -> s.fermee(maintenant));
    }

    private static String nouveauJeton() {
        byte[] octets = new byte[32];
        HASARD.nextBytes(octets);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(octets);
    }
}
