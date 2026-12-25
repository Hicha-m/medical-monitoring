package com.medmon.web;

import com.medmon.admissions.RegistreSejours;
import com.medmon.interop.ServiceInterop;
import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import com.medmon.persistance.AlerteRepository;
import com.medmon.persistance.MesureRepository;
import com.medmon.persistance.SejourRepository;
import com.medmon.reception.SuiviSequences;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

/**
 * Ce que les routes peuvent lire : dépôts de la base et fonctions branchées au démarrage par le poste
 * ({@link ServeurWeb}, méthodes {@code definir...}). Une source jamais branchée garde une valeur vide, ou {@code null}
 * quand la route doit répondre « indisponible ».
 */
final class SourcesWeb {
    SourcesWeb(MesureRepository mesures, AlerteRepository alertes, DiffuseurSse diffuseur) {
        this.mesures = Objects.requireNonNull(mesures, "mesures");
        this.alertes = Objects.requireNonNull(alertes, "alertes");
        this.diffuseur = Objects.requireNonNull(diffuseur, "diffuseur");
    }

    final MesureRepository mesures;
    final AlerteRepository alertes;
    final DiffuseurSse diffuseur;

    /** JSON de /api/sante. */
    volatile Supplier<String> etatSante = () -> "{}";
    /** Seuils courants, fournis par le moteur d'alertes. */
    volatile Supplier<Map<TypeParametre, Seuil>> seuils = Map::of;
    /** Dernière mesure de chaque patient et paramètre. */
    volatile Supplier<List<Mesure>> dernieres = List::of;
    /** Courbes récentes de tous les patients, en mémoire. */
    volatile FenetreRecente fenetre;
    /** Alertes déjà affichées, pas encore écrites en base (ADR 0033). */
    volatile Supplier<List<Alerte>> alertesNonEnregistrees = List::of;
    /** JSON des alertes restées sans réponse (ADR 0023). */
    volatile Supplier<String> escalades = () -> "[]";
    /** Prévenu de chaque acquittement accepté. */
    volatile LongConsumer surAcquittement = id -> { };
    /** Patients présents, et leurs seuils. */
    volatile RegistreSejours registre;
    /** JSON des séjours en cours. */
    volatile Supplier<String> sejours = () -> "[]";
    /** Séjours enregistrés en base, terminés compris. */
    volatile SejourRepository depotSejours;
    /** Mesures perdues par moniteur. */
    volatile SuiviSequences sequences;
    /** Export FHIR et HL7 (ADR 0024). */
    volatile ServiceInterop interop;
    /** Courbes ECG et pouls en direct (ADR 0035). */
    volatile FluxOndes fluxOndes;

    /**
     * Lectures d'historique en base simultanées (P-12). Mesuré sur le VPS : derrière Cloudflare (HTTP/2), les
     * ≈ 120 requêtes d'historique d'un chargement arrivaient en même temps, prenaient les 8 connexions du pool
     * (« aucune connexion disponible », 39 fois en une heure) et l'enregistrement des alertes, qui se fait dans le
     * fil de l'appareil, attendait : des mesures arrivaient jusqu'à 7 s en retard à l'écran. On garde toujours
     * des connexions pour l'écriture : au-delà de cette limite, une lecture attend son tour (au plus 5 s).
     */
    volatile Semaphore lecturesBase = new Semaphore(4);

    /** Exécute une lecture en base dans la limite des lectures simultanées ; null si l'attente dépasse 5 s. */
    <T> T lireEnBase(Supplier<T> lecture) {
        Semaphore s = lecturesBase;
        try {
            if (!s.tryAcquire(5, TimeUnit.SECONDS)) return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        try {
            return lecture.get();
        } finally {
            s.release();
        }
    }
}
