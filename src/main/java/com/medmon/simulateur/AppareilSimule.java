package com.medmon.simulateur;

import com.medmon.modele.Mesure;
import com.medmon.protocole.CodecMessage;
import com.medmon.protocole.NumeroMessage;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.logging.Logger;

/**
 * Un appareil simulé au chevet d'un patient (moniteur multiparamètre) : ouvre une connexion TLS persistante vers
 * le serveur de réception et y envoie chaque paramètre à sa propre fréquence (une ligne {@link CodecMessage} par
 * mesure) : par exemple la fréquence cardiaque chaque seconde, la tension toutes les 30 s.
 * Chaque message porte un numéro ({@link NumeroMessage}). Pendant une coupure, le moniteur continue de mesurer et de
 * numéroter, sans garder les valeurs : le trou dans les numéros dit au poste combien de mesures il n'a pas reçues.
 * Si la connexion tombe ou si le serveur n'est pas encore lancé, l'appareil réessaie après
 * {@code delaiReconnexion}. S'exécute dans son propre thread ; {@link #arreter()} l'interrompt.
 */
public final class AppareilSimule implements Runnable {
    private static final Logger JOURNAL = Logger.getLogger(AppareilSimule.class.getName());

    private final String appareilId;
    /** Patient branché (change à chaque nouveau séjour dans le lit, voir {@link HopitalSimule}). */
    private volatile String patientId;
    private final String chambre;
    /** Un paramètre mesuré par l'appareil et sa période. Les voies d'un même instant partent ensemble, dans l'ordre. */
    public record Voie(GenerateurParametre generateur, Duration periode) {}

    /** Paramètres et générateurs du patient branché (remplacés à chaque nouveau patient). */
    private volatile java.util.List<Voie> voies;
    /** Lit vide : l'appareil est en veille, déconnecté, et n'envoie rien. */
    private volatile boolean enVeille;
    private final SSLSocketFactory fabriqueSockets;
    private final String hote;
    private final int port;
    /** Plus petite période : sert au décalage de démarrage. */
    private final Duration periode;
    private final Duration delaiReconnexion;

    private final java.util.concurrent.atomic.AtomicLong envoyees = new java.util.concurrent.atomic.AtomicLong();
    private volatile boolean actif = true;

    /** Prochain numéro de message ; repart de 1 à chaque allumage (nouvel objet). Lu et écrit par le seul thread de l'appareil. */
    private NumeroMessage numero = new NumeroMessage(System.currentTimeMillis(), 1);
    /** Prochaine mesure de chaque voie (System.nanoTime) : gardée entre deux connexions pour compter les mesures manquées. */
    private long[] echeances;
    /** Patient branché ou parti depuis la dernière connexion : l'attente au lit vide n'est pas une perte. */
    private volatile boolean echeancesPerimees = true;

    // ---- Commandes du panneau de régie (lues par le thread de l'appareil, écrites par la régie) ----
    /** Paramètres dont le capteur est « débranché » : ils ne sont plus envoyés. */
    private final java.util.Set<com.medmon.modele.TypeParametre> coupes = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** L'appareil reste connecté mais n'envoie plus rien (appareil figé). */
    private volatile boolean silencieux;
    /** Pas de connexion avant cet instant (epoch ms) : coupure réseau. Long.MAX_VALUE : débranché. */
    private volatile long reseauCoupeJusqua;
    /** Décalage ajouté à l'horodatage des mesures (horloge de l'appareil qui dérive). */
    private volatile long decalageHorlogeMs;
    /** Lignes brutes à écrire telles quelles à la prochaine émission (trames corrompues, usurpations, rafales). */
    private final java.util.concurrent.ConcurrentLinkedQueue<String> injections = new java.util.concurrent.ConcurrentLinkedQueue<>();
    /** Dernière valeur envoyée de chaque paramètre (affichée par la régie). */
    private final java.util.Map<com.medmon.modele.TypeParametre, Double> dernieres = new java.util.concurrent.ConcurrentHashMap<>();
    /** Courbes ECG et pouls (null : ce moniteur n'en envoie pas). */
    private volatile Ondes ondes;
    /** Le patient branché est en fibrillation atriale : son ECG est irrégulier. */
    private volatile boolean rythmeIrregulier;
    private volatile boolean connecte;
    private volatile long derniereEmissionMs;
    private volatile SSLSocket socket;
    private volatile Thread thread;

    public AppareilSimule(String appareilId, String patientId, String chambre, GenerateurParametre generateur,
                          SSLSocketFactory fabriqueSockets, String hote, int port,
                          Duration periode, Duration delaiReconnexion) {
        this(appareilId, patientId, chambre, java.util.List.of(new Voie(generateur, periode)), fabriqueSockets, hote, port,
                delaiReconnexion);
    }

    public AppareilSimule(String appareilId, String patientId, String chambre, java.util.List<Voie> voies,
                          SSLSocketFactory fabriqueSockets, String hote, int port, Duration delaiReconnexion) {
        if (voies.isEmpty()) throw new IllegalArgumentException("aucun paramètre pour " + appareilId);
        this.appareilId = appareilId;
        this.patientId = patientId;
        this.chambre = chambre;
        this.voies = java.util.List.copyOf(voies);
        this.fabriqueSockets = fabriqueSockets;
        this.hote = hote;
        this.port = port;
        this.periode = voies.stream().map(Voie::periode).min(Duration::compareTo).orElseThrow();
        this.delaiReconnexion = delaiReconnexion;
    }

    public String appareilId() { return appareilId; }

    public String patientId() { return patientId; }

    /**
     * Un nouveau patient est branché : nouvelles voies (sa physiologie), nouvel identifiant dans les mesures.
     * Les paramètres doivent être les mêmes que ceux de l'appareil (mêmes capteurs). L'appareil sort de veille.
     */
    public void brancher(String nouveauPatient, java.util.List<Voie> nouvellesVoies) {
        if (nouvellesVoies.size() != voies.size()) throw new IllegalArgumentException("mêmes paramètres attendus");
        this.voies = java.util.List.copyOf(nouvellesVoies);
        this.patientId = nouveauPatient;
        dernieres.clear();
        normaliserAppareil();
        echeancesPerimees = true;
        enVeille = false;
    }

    /** Le patient est parti : l'appareil passe en veille (connexion fermée, plus aucune mesure). */
    public void mettreEnVeille() {
        enVeille = true;
        echeancesPerimees = true;
        fermerSocket();
    }

    public boolean enVeille() { return enVeille; }

    /** Envoie aussi les courbes ECG et pouls, un morceau de chaque toutes les {@code periode} (ADR 0035). */
    public void activerOndes(Duration periode, java.util.Random aleatoire) {
        ondes = new Ondes(new GenerateurOndes(aleatoire), Math.max(1, (int) (periode.toMillis() / GenerateurOndes.PAS_POULS_MS)));
    }

    public void rythmeIrregulier(boolean irregulier) { rythmeIrregulier = irregulier; }

    /** Courbes d'un moniteur : la suite d'échantillons avance avec l'horloge, sans trou ni recouvrement. */
    private final class Ondes {
        private final GenerateurOndes generateur;
        /** Échantillons de pouls par morceau. */
        private final int pas;
        private final long dureeNs;
        /** Fin du dernier morceau, en ns de {@link System#nanoTime()} ; seulement lu et écrit par le thread de l'appareil. */
        private long finNs;
        private boolean commencee;

        Ondes(GenerateurOndes generateur, int pas) {
            this.generateur = generateur;
            this.pas = pas;
            this.dureeNs = pas * GenerateurOndes.PAS_POULS_MS * 1_000_000L;
        }

        /** Ajoute au lot les morceaux finis. Un capteur débranché n'envoie plus sa courbe, comme sa valeur. */
        void ajouter(StringBuilder lot, String patientId, boolean muet) {
            long maintenant = System.nanoTime();
            // Connexion rétablie après une coupure : la courbe reprend maintenant, le trou reste visible.
            if (!commencee || maintenant - finNs > 2 * dureeNs + 1_000_000_000L) finNs = maintenant - dureeNs;
            commencee = true;
            while (maintenant - finNs >= dureeNs) {
                GenerateurOndes.Morceau m = generateur.avancer(pas, valeur(com.medmon.modele.TypeParametre.FREQUENCE_CARDIAQUE),
                        valeur(com.medmon.modele.TypeParametre.PRESSION_SYSTOLIQUE), rythmeIrregulier);
                Instant debut = Instant.now().minusNanos(maintenant - finNs).plusMillis(decalageHorlogeMs);
                finNs += dureeNs;
                if (muet) continue;
                ajouter(lot, patientId, com.medmon.modele.TypeOnde.ECG, com.medmon.modele.TypeParametre.FREQUENCE_CARDIAQUE,
                        debut, GenerateurOndes.PAS_ECG_MS, m);
                ajouter(lot, patientId, com.medmon.modele.TypeOnde.POULS, com.medmon.modele.TypeParametre.SATURATION_OXYGENE,
                        debut, GenerateurOndes.PAS_POULS_MS, m);
            }
        }

        private void ajouter(StringBuilder lot, String patientId, com.medmon.modele.TypeOnde type,
                             com.medmon.modele.TypeParametre capteur, Instant debut, int pasMs, GenerateurOndes.Morceau m) {
            if (coupes.contains(capteur) || !dernieres.containsKey(capteur)) return;
            lot.append(com.medmon.protocole.CodecOnde.encoder(new com.medmon.modele.Onde(appareilId, patientId, chambre, type,
                    debut, pasMs, m.de(type)))).append('\n');
        }

        /** Temps avant la fin du morceau suivant. */
        long attenteNs() { return finNs + dureeNs - System.nanoTime(); }

        private double valeur(com.medmon.modele.TypeParametre t) { return dernieres.getOrDefault(t, Double.NaN); }
    }

    public String chambre() { return chambre; }

    /** Voies de l'appareil (paramètre, générateur, période), dans l'ordre d'envoi. */
    public java.util.List<Voie> voies() { return voies; }

    /** Générateur pilotable d'un paramètre, s'il est mesuré par cet appareil. */
    public java.util.Optional<GenerateurPilote> pilote(com.medmon.modele.TypeParametre type) {
        for (Voie v : voies) {
            if (v.generateur().type() == type && v.generateur() instanceof GenerateurPilote p) return java.util.Optional.of(p);
        }
        return java.util.Optional.empty();
    }

    public boolean connecte() { return connecte; }

    public long derniereEmissionMs() { return derniereEmissionMs; }

    public java.util.Map<com.medmon.modele.TypeParametre, Double> dernieresValeurs() { return java.util.Map.copyOf(dernieres); }

    public java.util.Set<com.medmon.modele.TypeParametre> parametresCoupes() { return java.util.Set.copyOf(coupes); }

    public boolean silencieux() { return silencieux; }

    public long reseauCoupeJusqua() { return reseauCoupeJusqua; }

    public long decalageHorlogeMs() { return decalageHorlogeMs; }

    /** Capteur d'un paramètre débranché (true) ou rebranché (false). */
    public void couper(com.medmon.modele.TypeParametre type, boolean coupe) {
        if (coupe) coupes.add(type); else coupes.remove(type);
    }

    /** Appareil figé : connecté, mais plus aucune mesure (true), ou reprise (false). */
    public void silence(boolean actifSilence) { silencieux = actifSilence; }

    /**
     * Coupe le réseau de l'appareil pendant {@code duree} (null : jusqu'à {@link #retablirReseau()}) :
     * la connexion est fermée et l'appareil ne se reconnecte qu'après.
     */
    public void couperReseau(Duration duree) {
        reseauCoupeJusqua = duree == null ? Long.MAX_VALUE : System.currentTimeMillis() + duree.toMillis();
        fermerSocket();
    }

    public void retablirReseau() { reseauCoupeJusqua = 0; }

    public void decalerHorloge(long decalageMs) { decalageHorlogeMs = decalageMs; }

    /** Ajoute une ligne brute (sans '\n') à envoyer telle quelle à la prochaine émission. */
    public void injecter(String ligne) {
        if (ligne.indexOf('\n') >= 0 || ligne.indexOf('\r') >= 0) throw new IllegalArgumentException("une seule ligne");
        injections.add(ligne);
    }

    /** Ligne au format du protocole pour ce paramètre, avec les identifiants donnés (usurpation, valeur brute). */
    public String ligne(String appareil, String patient, com.medmon.modele.TypeParametre type, double valeur) {
        return CodecMessage.encoder(new Mesure(appareil, patient, chambre, type, valeur,
                Instant.now().plusMillis(decalageHorlogeMs)));
    }

    /** Remet l'appareil dans son état normal : capteurs rebranchés, réseau rétabli, horloge juste, envois repris. */
    public void normaliserAppareil() {
        coupes.clear();
        silencieux = false;
        reseauCoupeJusqua = 0;
        decalageHorlogeMs = 0;
        injections.clear();
    }

    /** Mesures écrites sur la socket depuis le lancement. */
    public long mesuresEnvoyees() { return envoyees.get(); }

    @Override
    public void run() {
        thread = Thread.currentThread();
        // Décalage aléatoire au démarrage : de vrais appareils ne sont pas synchronisés à la milliseconde.
        // Sans lui, 1000 appareils enverraient tous dans la même milliseconde (pic artificiel).
        if (!attendre(Duration.ofMillis(java.util.concurrent.ThreadLocalRandom.current()
                .nextLong(Math.max(1, periode.toMillis()))))) return;
        boolean dejaSignale = false;
        while (actif) {
            if (!attendreReseau()) break;
            if (enVeille) {   // lit vide : pas de connexion
                if (!attendre(Duration.ofMillis(200))) break;
                continue;
            }
            if (echeancesPerimees) {
                echeancesPerimees = false;
                echeances = new long[voies.size()];
                java.util.Arrays.fill(echeances, System.nanoTime());   // tout de suite
            }
            boolean connecte = false;
            try (SSLSocket s = connecter()) {
                socket = s;
                connecte = true;
                this.connecte = true;
                dejaSignale = false;
                JOURNAL.info(() -> appareilId + " connecté à " + hote + ":" + port);
                envoyerEnBoucle(s);
            } catch (IOException e) {
                if (!actif) break;
                // On ne répète pas le message à chaque tentative tant que le serveur reste injoignable.
                if (connecte || !dejaSignale) {
                    String quoi = connecte ? " déconnecté" : " : serveur injoignable";
                    JOURNAL.warning(() -> appareilId + quoi + " (" + e.getMessage() + "), nouvelle tentative toutes les "
                            + delaiReconnexion.toMillis() + " ms");
                    dejaSignale = true;
                }
            } catch (InterruptedException e) {
                break;
            } finally {
                socket = null;
                this.connecte = false;
            }
            if (!actif || !attendre(delaiReconnexion)) break;
        }
        JOURNAL.info(() -> appareilId + " arrêté");
    }

    /** Arrête l'appareil : ferme la connexion et interrompt son thread. */
    public void arreter() {
        actif = false;
        fermerSocket();
        Thread t = thread;
        if (t != null) t.interrupt();
    }

    private void fermerSocket() {
        SSLSocket s = socket;
        if (s != null) {
            try { s.close(); } catch (IOException ignoree) { /* fermeture best effort */ }
        }
    }

    /** Attend la fin d'une coupure réseau commandée par la régie ; false si l'appareil est arrêté. */
    private boolean attendreReseau() {
        boolean signale = false;
        while (actif && System.currentTimeMillis() < reseauCoupeJusqua) {
            if (!signale) {
                JOURNAL.info(() -> appareilId + " : réseau coupé par la régie");
                signale = true;
            }
            if (!attendre(Duration.ofMillis(Math.min(200, Math.max(1, reseauCoupeJusqua - System.currentTimeMillis()))))) {
                return false;
            }
        }
        return actif;
    }

    private SSLSocket connecter() throws IOException {
        SSLSocket s = (SSLSocket) fabriqueSockets.createSocket(hote, port);
        try {
            s.setTcpNoDelay(true);   // une mesure = un petit paquet, envoyé tout de suite (pas d'algorithme de Nagle)
            SSLParameters parametres = s.getSSLParameters();
            parametres.setEndpointIdentificationAlgorithm("HTTPS"); // vérifie que le certificat correspond à l'hôte
            parametres.setProtocols(com.medmon.reception.ContexteTls.PROTOCOLES);
            s.setSSLParameters(parametres);
            s.startHandshake();
            return s;
        } catch (IOException e) {
            s.close();
            throw e;
        }
    }

    private void envoyerEnBoucle(SSLSocket s) throws IOException, InterruptedException {
        Writer sortie = new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8);
        numeroterMesuresManquees();
        while (actif) {
            if (System.currentTimeMillis() < reseauCoupeJusqua) return;   // coupure réseau demandée par la régie
            if (enVeille) return;   // patient parti : la connexion se ferme
            java.util.List<Voie> voies = this.voies;
            String patientId = this.patientId;
            long maintenant = System.nanoTime();
            Instant horodatage = Instant.now().plusMillis(decalageHorlogeMs);
            StringBuilder lot = new StringBuilder();
            int n = 0;
            boolean muet = silencieux;
            for (int i = 0; i < voies.size(); i++) {
                if (echeances[i] - maintenant > 0) continue;
                Voie v = voies.get(i);
                GenerateurParametre g = v.generateur();
                EtatPatient avant = g.etat();
                double valeur = g.suivante();   // le patient évolue même si rien n'est envoyé
                journaliserChangementEtat(g, avant, g.etat(), valeur);
                echeances[i] += v.periode().toNanos();
                if (muet || coupes.contains(g.type())) continue;
                lot.append(CodecMessage.encoder(new Mesure(appareilId, patientId, chambre, g.type(), valeur, horodatage), numeroSuivant()))
                   .append('\n');
                dernieres.put(g.type(), valeur);
                n++;
            }
            for (String brute; (brute = injections.poll()) != null; ) {
                lot.append(numeroter(brute)).append('\n');
                n++;
            }
            Ondes courbes = ondes;
            if (courbes != null) courbes.ajouter(lot, patientId, muet);
            if (!lot.isEmpty()) {
                derniereEmissionMs = System.currentTimeMillis();
                sortie.write(lot.toString());   // les mesures d'un même instant partent dans le même paquet
                sortie.flush();
                envoyees.addAndGet(n);
            }
            long fin = System.nanoTime();
            long attente = java.util.Arrays.stream(echeances).map(e -> e - fin).min().orElseThrow();
            if (courbes != null) attente = Math.min(attente, courbes.attenteNs());
            if (attente > 0) Thread.sleep(Duration.ofNanos(attente));
        }
    }

    private NumeroMessage numeroSuivant() {
        NumeroMessage n = numero;
        numero = n.plus(1);
        return n;
    }

    /**
     * À la connexion : les mesures dont l'heure est passée pendant la coupure prennent un numéro sans être envoyées.
     * Toutes les voies repartent ensuite tout de suite, pour que le poste réaffiche chaque paramètre sans attendre.
     */
    private void numeroterMesuresManquees() {
        long maintenant = System.nanoTime();
        java.util.List<Voie> voies = this.voies;
        long manquees = 0;
        for (int i = 0; i < voies.size(); i++) {
            long retard = maintenant - echeances[i];
            boolean mesuree = !silencieux && !coupes.contains(voies.get(i).generateur().type());
            // La dernière échéance passée est celle qui part maintenant : elle n'est pas manquée.
            if (retard > 0 && mesuree) manquees += retard / voies.get(i).periode().toNanos();
            echeances[i] = maintenant;
        }
        numero = numero.plus(manquees);
    }

    /** Numérote une mesure injectée par la régie ; une trame corrompue ou au nom d'un autre appareil part telle quelle. */
    private String numeroter(String brute) {
        try {
            Mesure m = CodecMessage.decoder(brute);
            return m.appareilId().equals(appareilId) ? CodecMessage.encoder(m, numeroSuivant()) : brute;
        } catch (com.medmon.protocole.FormatInvalideException e) {
            return brute;
        }
    }

    private void journaliserChangementEtat(GenerateurParametre g, EtatPatient avant, EtatPatient apres, double valeur) {
        GenerateurParametre generateur = g instanceof GenerateurPilote p ? p.interne() : g;
        if (avant == apres || generateur instanceof GenerateurDiastolique) return;   // la systolique le dit déjà
        // Un épisode qui démarre est détecté après la première mesure de l'épisode ; un épisode qui
        // se termine, après sa dernière mesure.
        if (avant == EtatPatient.NORMAL) {
            JOURNAL.info(() -> String.format("%s (%s, chambre %s) : début d'épisode de %s",
                    appareilId, patientId, chambre, libelle(generateur, apres)));
        } else {
            JOURNAL.info(() -> String.format("%s (%s, chambre %s) : fin d'épisode de %s (%.0f %s)",
                    appareilId, patientId, chambre, libelle(generateur, avant), valeur, generateur.type().unite()));
        }
    }

    private static String libelle(GenerateurParametre g, EtatPatient e) {
        return g instanceof GenerateurVital v ? v.libelleEpisode(e) : e.libelle();
    }

    /** Attend le délai ; renvoie false si le thread a été interrompu. */
    private static boolean attendre(Duration delai) {
        try {
            Thread.sleep(delai);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
