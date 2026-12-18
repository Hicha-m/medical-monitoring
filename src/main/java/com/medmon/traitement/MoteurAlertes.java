package com.medmon.traitement;

import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.modele.NiveauAlerte;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Décide de l'ouverture et de la fermeture des alertes, de façon générique pour tout
 * {@link TypeParametre} ayant un {@link Seuil} configuré.
 * <ul>
 *   <li>hors plage sans alerte active : ouvre une alerte (BASSE si &lt; min, HAUTE si &gt; max) ;</li>
 *   <li>hors plage avec une alerte active du même niveau : rien (pas de doublon) ;</li>
 *   <li>hors plage avec une alerte active d'un autre niveau : ferme l'ancienne, ouvre la nouvelle ;</li>
 *   <li>dans la plage avec une alerte active : la ferme (fin = horodatage de la mesure) ;</li>
 *   <li>type sans seuil : jamais d'alerte (une alerte restée active est fermée).</li>
 * </ul>
 * Thread-safe : l'état est mis à jour de façon atomique par couple (patient, type).
 */
public final class MoteurAlertes {

    /** Clé de l'alerte active : un patient et un paramètre. */
    private record Cle(String patientId, TypeParametre type) {}

    /** Seuils courants (copie immuable, remplacée d'un bloc par {@link #remplacerSeuils}). */
    private volatile Map<TypeParametre, Seuil> seuils;

    private final ConcurrentHashMap<Cle, Alerte> alertesActives = new ConcurrentHashMap<>();

    /** @param seuils seuils chargés une fois au démarrage (ex. {@code Configuration.seuils()}). */
    public MoteurAlertes(Map<TypeParametre, Seuil> seuils) {
        this.seuils = copier(seuils);
    }

    /** Remplace tous les seuils sans redémarrer ; s'applique à partir de la prochaine mesure. */
    public void remplacerSeuils(Map<TypeParametre, Seuil> nouveauxSeuils) {
        this.seuils = copier(nouveauxSeuils);
    }

    public Map<TypeParametre, Seuil> seuils() {
        return seuils;
    }

    /** Évalue une mesure et renvoie les alertes ouvertes et/ou fermées par celle-ci. */
    public ResultatEvaluation evaluer(Mesure mesure) {
        Objects.requireNonNull(mesure, "mesure");
        Seuil seuil = seuils.get(mesure.type());
        Cle cle = new Cle(mesure.patientId(), mesure.type());
        ResultatEvaluation[] resultat = {ResultatEvaluation.AUCUN_CHANGEMENT};

        alertesActives.compute(cle, (c, active) -> {
            NiveauAlerte niveau = niveauPour(seuil, mesure.valeur());
            if (niveau == null) {
                // Dans la plage (ou pas de seuil) : on ferme l'alerte éventuelle.
                if (active != null) {
                    resultat[0] = new ResultatEvaluation(active.fermee(mesure.horodatage()), null);
                }
                return null;
            }
            if (active != null && active.niveau() == niveau) {
                return active; // même alerte toujours en cours : pas de doublon
            }
            Alerte nouvelle = new Alerte(null, mesure.patientId(), mesure.chambre(), mesure.type(),
                    niveau, mesure.valeur(), mesure.horodatage(), null);
            Alerte fermee = active == null ? null : active.fermee(mesure.horodatage());
            resultat[0] = new ResultatEvaluation(fermee, nouvelle);
            return nouvelle;
        });
        return resultat[0];
    }

    /**
     * Enregistre l'id attribué par la base à une alerte que ce moteur vient d'ouvrir,
     * pour que sa fermeture porte le bon id. Sans effet si l'alerte n'est plus active.
     *
     * @return l'alerte avec son id
     */
    public Alerte enregistrerId(Alerte ouverte, long id) {
        Alerte avecId = ouverte.avecId(id);
        alertesActives.computeIfPresent(new Cle(ouverte.patientId(), ouverte.type()),
                (c, active) -> active.equals(ouverte) ? avecId : active);
        return avecId;
    }

    /**
     * Recharge les alertes restées actives en base (au démarrage), pour que le moteur
     * les ferme normalement quand le paramètre revient dans la plage.
     * S'il y en a plusieurs pour un même patient et un même paramètre, seule la plus récente est gardée.
     *
     * @return les alertes en trop (doublons plus anciens), à fermer par l'appelant
     */
    public List<Alerte> restaurer(List<Alerte> activesEnBase) {
        List<Alerte> enTrop = new java.util.ArrayList<>();
        for (Alerte a : activesEnBase) {
            if (!a.estActive() || a.id() == null) continue;
            alertesActives.merge(new Cle(a.patientId(), a.type()), a, (deja, nouvelle) -> {
                boolean nouvellePlusRecente = nouvelle.debut().isAfter(deja.debut());
                enTrop.add(nouvellePlusRecente ? deja : nouvelle);
                return nouvellePlusRecente ? nouvelle : deja;
            });
        }
        return enTrop;
    }

    /** Instantané des alertes actuellement actives (pour affichage ou tests). */
    public List<Alerte> alertesActives() {
        return List.copyOf(alertesActives.values());
    }

    /** Niveau d'alerte correspondant à la valeur, ou null si dans la plage ou sans seuil. */
    private static NiveauAlerte niveauPour(Seuil seuil, double valeur) {
        if (seuil == null || !seuil.estHorsPlage(valeur)) return null;
        return valeur < seuil.min() ? NiveauAlerte.BASSE : NiveauAlerte.HAUTE;
    }

    private static Map<TypeParametre, Seuil> copier(Map<TypeParametre, Seuil> source) {
        Objects.requireNonNull(source, "seuils");
        EnumMap<TypeParametre, Seuil> copie = new EnumMap<>(TypeParametre.class);
        copie.putAll(source);
        return Collections.unmodifiableMap(copie);
    }
}
