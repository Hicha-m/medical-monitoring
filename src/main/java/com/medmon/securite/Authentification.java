package com.medmon.securite;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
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
 *   <li>Comptes : fichier properties {@code identifiant=empreinte} (voir {@link MotsDePasse},
 *       créé avec {@link OutilCompte}) ;</li>
 *   <li>Sessions : jeton aléatoire de 256 bits gardé en mémoire, envoyé au navigateur dans un cookie
 *       {@code HttpOnly; Secure; SameSite=Strict}, valable {@code dureeSession} (une garde, 12 h par défaut) ;</li>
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

    private record Session(String identifiant, Instant expiration) {}

    private record Echecs(int nombre, Instant blocageJusqua) {}

    private final Map<String, String> comptes;
    private final Duration dureeSession;
    private final Clock horloge;
    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Echecs> echecs = new ConcurrentHashMap<>();

    public Authentification(Map<String, String> comptes, Duration dureeSession) {
        this(comptes, dureeSession, Clock.systemUTC());
    }

    Authentification(Map<String, String> comptes, Duration dureeSession, Clock horloge) {
        if (comptes.isEmpty()) throw new IllegalArgumentException("aucun compte soignant");
        this.comptes = Map.copyOf(comptes);
        this.dureeSession = dureeSession;
        this.horloge = horloge;
        this.empreinteFactice = MotsDePasse.hacher("factice".toCharArray(), iterations(this.comptes.values().iterator().next()));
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

    /** Charge les comptes depuis le fichier (identifiant=empreinte). */
    public static Authentification depuisFichier(Path fichier, Duration dureeSession) {
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(fichier, StandardCharsets.UTF_8)) {
            p.load(r);
        } catch (IOException e) {
            throw new IllegalStateException("fichier des comptes illisible : " + fichier, e);
        }
        Map<String, String> comptes = new ConcurrentHashMap<>();
        for (String id : p.stringPropertyNames()) comptes.put(id, p.getProperty(id).strip());
        return new Authentification(comptes, dureeSession);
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

    /** Ajoute (ou remplace) un compte dans le fichier. */
    public static void ajouterCompte(Path fichier, String identifiant, char[] motDePasse) {
        if (!identifiant.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new IllegalArgumentException("identifiant invalide (lettres, chiffres, . _ -) : " + identifiant);
        }
        try {
            if (fichier.getParent() != null) Files.createDirectories(fichier.getParent());
            Properties p = new Properties();
            if (Files.exists(fichier)) {
                try (Reader r = Files.newBufferedReader(fichier, StandardCharsets.UTF_8)) { p.load(r); }
            }
            p.setProperty(identifiant, MotsDePasse.hacher(motDePasse));
            try (Writer w = Files.newBufferedWriter(fichier, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                p.store(w, "Comptes des soignants (identifiant=empreinte PBKDF2). Ne jamais versionner ce fichier.");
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
        if (!verifications.tryAcquire()) return new Resultat.Bloquee(Duration.ofSeconds(1));
        boolean ok;
        try {
            String empreinte = comptes.get(cle);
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
        sessions.put(jeton, new Session(cle, maintenant.plus(dureeSession)));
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

    /** Identifiant du soignant connecté avec ce jeton, si la session est valide. */
    public Optional<String> session(String jeton) {
        if (jeton == null) return Optional.empty();
        Session s = sessions.get(jeton);
        if (s == null) return Optional.empty();
        if (!horloge.instant().isBefore(s.expiration())) {
            sessions.remove(jeton);
            return Optional.empty();
        }
        return Optional.of(s.identifiant());
    }

    public void deconnecter(String jeton) {
        if (jeton != null) sessions.remove(jeton);
    }

    public Duration dureeSession() { return dureeSession; }

    private void purgerSessionsExpirees(Instant maintenant) {
        sessions.values().removeIf(s -> !maintenant.isBefore(s.expiration()));
    }

    private static String nouveauJeton() {
        byte[] octets = new byte[32];
        HASARD.nextBytes(octets);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(octets);
    }
}
