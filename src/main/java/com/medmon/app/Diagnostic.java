package com.medmon.app;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Dit si le poste remplit son rôle, pour {@code /api/sante} et la supervision externe (docs/supervision.md).
 * <ul>
 *   <li>PANNE : la base ne répond plus (HTTP 503). L'affichage et les alertes continuent en mémoire, mais plus rien
 *       n'est enregistré.</li>
 *   <li>DEGRADE : le poste fonctionne, quelqu'un doit intervenir (aucun appareil, sauvegarde en retard...).</li>
 *   <li>OK.</li>
 * </ul>
 * Calculé toutes les 10 s par une tâche de fond : une rafale de requêtes sur {@code /api/sante}, qui est publique, ne
 * coûte rien à la base. Seuls des codes sont exposés, jamais de donnée de patient.
 */
final class Diagnostic {
    /** Un certificat expiré coupe tous les appareils d'un coup : prévenir un mois avant. */
    static final Duration MARGE_CERTIFICAT = Duration.ofDays(30);

    private record Resultat(String statut, List<String> problemes, long ageSauvegardeHeures) {}

    private final BooleanSupplier baseJoignable;
    private final LongSupplier appareils, alertesEnAttente, mesuresEnAttente;
    private final long mesuresEnAttenteMax;
    private final Instant expirationCertificat;
    private final Path etatSauvegarde;
    private final Duration ageMaxSauvegarde;
    private final Clock horloge;
    private volatile Resultat dernier = new Resultat("DEGRADE", List.of("DEMARRAGE"), -1);

    /** @param etatSauvegarde compte rendu de la dernière sauvegarde, ou null si elles ne sont pas surveillées */
    Diagnostic(BooleanSupplier baseJoignable, LongSupplier appareils, LongSupplier alertesEnAttente,
               LongSupplier mesuresEnAttente, long mesuresEnAttenteMax, Instant expirationCertificat,
               Path etatSauvegarde, Duration ageMaxSauvegarde, Clock horloge) {
        this.baseJoignable = baseJoignable;
        this.appareils = appareils;
        this.alertesEnAttente = alertesEnAttente;
        this.mesuresEnAttente = mesuresEnAttente;
        this.mesuresEnAttenteMax = mesuresEnAttenteMax;
        this.expirationCertificat = expirationCertificat;
        this.etatSauvegarde = etatSauvegarde;
        this.ageMaxSauvegarde = ageMaxSauvegarde;
        this.horloge = horloge;
    }

    void executer() {
        try {
            dernier = calculer();
        } catch (RuntimeException e) {   // ne jamais arrêter la tâche périodique
            System.getLogger(Diagnostic.class.getName()).log(System.Logger.Level.ERROR, "diagnostic impossible", e);
            dernier = new Resultat("PANNE", List.of("DIAGNOSTIC_IMPOSSIBLE"), -1);
        }
    }

    private Resultat calculer() {
        Instant maintenant = horloge.instant();
        List<String> p = new ArrayList<>();
        boolean base = baseJoignable.getAsBoolean();
        if (!base) p.add("BASE_INJOIGNABLE");
        if (alertesEnAttente.getAsLong() > 0) p.add("ALERTES_NON_ENREGISTREES");
        if (mesuresEnAttente.getAsLong() > mesuresEnAttenteMax) p.add("ECRITURE_EN_RETARD");
        if (appareils.getAsLong() == 0) p.add("AUCUN_APPAREIL");
        if (expirationCertificat != null && expirationCertificat.isBefore(maintenant.plus(MARGE_CERTIFICAT))) {
            p.add("CERTIFICAT_EXPIRE_BIENTOT");
        }
        long age = -1;
        if (etatSauvegarde != null) {
            Properties etat = lire(etatSauvegarde);
            Instant date = date(etat.getProperty("date"));
            if (date != null) age = Math.max(0, Duration.between(date, maintenant).toHours());
            if (date == null) p.add("SAUVEGARDE_ABSENTE");
            else if (Duration.between(date, maintenant).compareTo(ageMaxSauvegarde) > 0) p.add("SAUVEGARDE_ANCIENNE");
            if (etat.getProperty("dernierEssai", "").equals("echec")) p.add("SAUVEGARDE_EN_ECHEC");
        }
        return new Resultat(!base ? "PANNE" : p.isEmpty() ? "OK" : "DEGRADE", List.copyOf(p), age);
    }

    /** Champs JSON (sans accolades) à placer en tête de /api/sante. */
    String json() {
        Resultat r = dernier;
        StringBuilder sb = new StringBuilder("\"statut\":\"").append(r.statut()).append("\",\"problemes\":[");
        for (int i = 0; i < r.problemes().size(); i++) sb.append(i > 0 ? "," : "").append('"').append(r.problemes().get(i)).append('"');
        sb.append(']');
        if (r.ageSauvegardeHeures() >= 0) sb.append(",\"derniereSauvegardeHeures\":").append(r.ageSauvegardeHeures());
        return sb.toString();
    }

    private static Properties lire(Path fichier) {
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(fichier, StandardCharsets.UTF_8)) {
            p.load(r);
        } catch (IOException e) {
            // pas encore de sauvegarde : signalé par SAUVEGARDE_ABSENTE
        }
        return p;
    }

    private static Instant date(String texte) {
        try {
            return texte == null ? null : Instant.parse(texte.strip());
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }
}
