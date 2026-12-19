package com.medmon.simulateur.scenario;

import com.medmon.modele.TypeParametre;
import com.medmon.simulateur.AppareilSimule;
import com.medmon.simulateur.EtatPatient;
import com.medmon.simulateur.GenerateurPilote;

import java.time.Duration;
import java.util.Locale;

/**
 * Une action d'un scénario, appliquée à l'appareil d'un patient simulé. Chaque action sait se décrire en une
 * phrase pour le journal de la régie. Voir {@link LangageScenario} pour la syntaxe.
 */
public sealed interface Action {

    /** Applique l'action à l'appareil du patient. */
    void appliquer(AppareilSimule appareil);

    /** Description lisible, pour le journal. */
    String decrire();

    /** Temps pendant lequel l'action agit encore après avoir été appliquée (rampe, coupure temporaire). */
    default long dureeMs() { return 0; }

    // ------------------------------------------------------------------ physiologie

    /** Le paramètre va vers {@code valeur} (ou valeur actuelle + {@code valeur} si relative) en {@code transitionMs}. */
    record Consigne(TypeParametre type, double valeur, boolean relative, long transitionMs) implements Action {
        @Override public long dureeMs() { return transitionMs; }
        @Override public void appliquer(AppareilSimule a) {
            a.pilote(type).ifPresent(p -> {
                double base = Double.isNaN(p.derniere()) ? 0 : p.derniere();
                p.fixer(relative ? Math.max(0, base + valeur) : valeur, transitionMs);
            });
        }
        @Override public String decrire() {
            String v = relative ? (valeur >= 0 ? "+" : "") + nombre(valeur) : nombre(valeur);
            return LangageScenario.code(type) + " → " + v + " " + type.unite() + (transitionMs > 0 ? " en " + duree(transitionMs) : "");
        }
    }

    /** Rend le paramètre (null : tous) au simulateur automatique, en revenant progressivement en {@code transitionMs}. */
    record Auto(TypeParametre type, long transitionMs) implements Action {
        @Override public long dureeMs() { return transitionMs; }
        @Override public void appliquer(AppareilSimule a) {
            for (var v : a.voies()) {
                if ((type == null || v.generateur().type() == type) && v.generateur() instanceof GenerateurPilote p) {
                    p.relacher(transitionMs);
                }
            }
        }
        @Override public String decrire() {
            return (type == null ? "tous les paramètres" : LangageScenario.code(type)) + " en automatique"
                    + (transitionMs > 0 ? " (retour en " + duree(transitionMs) + ")" : "");
        }
    }

    /** Épisode aléatoire du générateur (montée puis retour, comme le simulateur en produit seul). */
    record Episode(TypeParametre type, EtatPatient sens) implements Action {
        @Override public void appliquer(AppareilSimule a) { a.pilote(type).ifPresent(p -> p.declencherEpisode(sens)); }
        @Override public String decrire() {
            return "épisode " + (sens == EtatPatient.EPISODE_HAUT ? "haut" : "bas") + " de " + LangageScenario.code(type);
        }
    }

    /** Probabilité d'épisode aléatoire à chaque mesure, pour tous les paramètres du patient (0 : aucun). */
    record Anomalies(double probabilite) implements Action {
        @Override public void appliquer(AppareilSimule a) {
            a.voies().forEach(v -> v.generateur().definirProbabiliteAnomalie(probabilite));
        }
        @Override public String decrire() { return "épisodes aléatoires : probabilité " + nombre(probabilite) + " par mesure"; }
    }

    // ------------------------------------------------------------------ capteurs et appareil

    /** Capteur débranché (plus aucune mesure de ce paramètre) ou rebranché. */
    record Capteur(TypeParametre type, boolean coupe) implements Action {
        @Override public void appliquer(AppareilSimule a) {
            if (type == null) a.voies().forEach(v -> a.couper(v.generateur().type(), coupe));
            else a.couper(type, coupe);
        }
        @Override public String decrire() {
            return "capteur " + (type == null ? "de tous les paramètres" : LangageScenario.code(type)) + (coupe ? " débranché" : " rebranché");
        }
    }

    /** Une seule mesure brute, envoyée telle quelle (capteur défectueux : valeur impossible, par exemple). */
    record Brut(TypeParametre type, double valeur) implements Action {
        @Override public void appliquer(AppareilSimule a) { a.injecter(a.ligne(a.appareilId(), a.patientId(), type, valeur)); }
        @Override public String decrire() { return "mesure brute " + LangageScenario.code(type) + " = " + nombre(valeur) + " " + type.unite(); }
    }

    /** Appareil figé : reste connecté mais n'envoie plus rien (true), ou reprend (false). */
    record Silence(boolean actif) implements Action {
        @Override public void appliquer(AppareilSimule a) { a.silence(actif); }
        @Override public String decrire() { return actif ? "appareil figé (plus aucun envoi)" : "appareil : reprise des envois"; }
    }

    /** Coupure réseau pendant {@code dureeMs} (null : jusqu'au rétablissement), ou rétablissement. */
    record Reseau(boolean coupe, Long duree) implements Action {
        @Override public long dureeMs() { return coupe && duree != null ? duree : 0; }
        @Override public void appliquer(AppareilSimule a) {
            if (coupe) a.couperReseau(duree == null ? null : Duration.ofMillis(duree));
            else a.retablirReseau();
        }
        @Override public String decrire() {
            return coupe ? "réseau coupé" + (duree == null ? " (jusqu'au rétablissement)" : " pendant " + Action.duree(duree))
                    : "réseau rétabli";
        }
    }

    /** Trame corrompue : une ligne qui ne respecte pas le protocole. */
    record LigneInvalide() implements Action {
        @Override public void appliquer(AppareilSimule a) {
            a.injecter("MESURE|v1|" + a.appareilId() + "|" + a.patientId() + "|" + a.chambre() + "|FREQUENCE_CARDIAQUE|##|0");
        }
        @Override public String decrire() { return "trame corrompue envoyée"; }
    }

    /** {@code nombre} mesures de fréquence cardiaque d'un coup (inondation). */
    record Rafale(int nombre) implements Action {
        @Override public void appliquer(AppareilSimule a) {
            double fc = a.dernieresValeurs().getOrDefault(TypeParametre.FREQUENCE_CARDIAQUE, 75.0);
            for (int i = 0; i < nombre; i++) a.injecter(a.ligne(a.appareilId(), a.patientId(), TypeParametre.FREQUENCE_CARDIAQUE, fc));
        }
        @Override public String decrire() { return "rafale de " + nombre + " mesures"; }
    }

    /** Horloge de l'appareil décalée de {@code decalageMs} (0 : remise à l'heure). */
    record Horloge(long decalageMs) implements Action {
        @Override public void appliquer(AppareilSimule a) { a.decalerHorloge(decalageMs); }
        @Override public String decrire() {
            return decalageMs == 0 ? "horloge remise à l'heure"
                    : "horloge décalée de " + (decalageMs > 0 ? "+" : "-") + duree(Math.abs(decalageMs));
        }
    }

    /** Mesure envoyée au nom d'un autre patient (l'appareil est attaché au sien : doit être refusée). */
    record UsurpePatient(String patient) implements Action {
        @Override public void appliquer(AppareilSimule a) {
            a.injecter(a.ligne(a.appareilId(), patient, TypeParametre.FREQUENCE_CARDIAQUE, 180));
        }
        @Override public String decrire() { return "usurpation : mesure (180 bpm) envoyée au nom de " + patient; }
    }

    /** Mesure envoyée sous l'identité d'un autre appareil (ne correspond pas au certificat : doit être refusée). */
    record UsurpeAppareil(String appareil) implements Action {
        @Override public void appliquer(AppareilSimule a) {
            a.injecter(a.ligne(appareil, a.patientId(), TypeParametre.FREQUENCE_CARDIAQUE, 180));
        }
        @Override public String decrire() { return "usurpation : mesure (180 bpm) envoyée sous l'identité de " + appareil; }
    }

    /** Remet le patient et son appareil à la normale : tout en automatique, capteurs, réseau et horloge rétablis. */
    record Reinitialiser(long transitionMs) implements Action {
        @Override public long dureeMs() { return transitionMs; }
        @Override public void appliquer(AppareilSimule a) {
            new Auto(null, transitionMs).appliquer(a);
            a.normaliserAppareil();
        }
        @Override public String decrire() { return "retour à la normale" + (transitionMs > 0 ? " en " + duree(transitionMs) : ""); }
    }

    /** Repère dans le journal (rien n'est envoyé). */
    record Note(String texte) implements Action {
        @Override public void appliquer(AppareilSimule a) {}
        @Override public String decrire() { return "note : " + texte; }
    }

    // ------------------------------------------------------------------ mise en forme

    static String nombre(double v) {
        return v == Math.rint(v) ? Long.toString((long) v) : String.format(Locale.ROOT, "%.2f", v).replaceAll("0+$", "");
    }

    static String duree(long ms) {
        if (ms < 1000) return ms + " ms";
        long s = ms / 1000;
        if (s < 60) return s + " s";
        long m = s / 60;
        s %= 60;
        if (m < 60) return m + " min" + (s > 0 ? " " + s + " s" : "");
        return (m / 60) + " h" + (m % 60 > 0 ? " " + (m % 60) + " min" : "");
    }
}
