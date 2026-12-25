package com.medmon.traitement;

import com.medmon.modele.Alerte;
import com.medmon.modele.Gravite;
import com.medmon.modele.Mesure;
import com.medmon.modele.NiveauAlerte;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Décide de l'ouverture et de la fermeture des alertes, de façon générique pour tout
 * {@link TypeParametre} ayant un {@link Seuil} configuré, en appliquant les {@link ReglesAlerte}
 * contre les fausses alertes.
 *
 * <h2>Alertes physiologiques (BASSE, HAUTE)</h2>
 * <ul>
 *   <li>valeur hors plage : on note le début de l'épisode ; l'alerte n'est ouverte que si la valeur
 *       reste hors plage pendant le délai de confirmation (plus court si la valeur est critique).
 *       L'alerte porte comme début l'instant où l'épisode a commencé ;</li>
 *   <li>retour dans la plage avant la confirmation : l'épisode est oublié, aucune alerte ;</li>
 *   <li>alerte active, valeur critique alors que l'alerte n'était qu'un avertissement : l'alerte est
 *       aggravée (fermée puis rouverte en CRITIQUE, sans nouveau délai) ;</li>
 *   <li>alerte active, valeur hors plage de l'autre côté : l'alerte est fermée, un nouvel épisode commence ;</li>
 *   <li>alerte active : elle n'est fermée que si la valeur revient au-delà de la marge d'hystérésis
 *       et y reste pendant le délai de retour. La fin est l'instant du retour ;</li>
 *   <li>type sans seuil : jamais d'alerte (une alerte restée active est fermée).</li>
 * </ul>
 *
 * <h2>Alerte technique (SIGNAL_PERDU)</h2>
 * Suivie à part (elle ne ferme pas une alerte physiologique en cours) : ouverte par
 * {@link #signalPerdu}, fermée par {@link #signalRetabli} à la mesure suivante.
 *
 * <p>Avec {@link ReglesAlerte#AUCUNE}, le comportement est celui du MVP : alerte dès la première
 * valeur hors plage, fermeture dès la première valeur normale.</p>
 *
 * <p>Thread-safe : l'état est mis à jour de façon atomique par couple (patient, type).</p>
 */
public final class MoteurAlertes {

    /** Clé d'état : un patient, un paramètre, et la catégorie (physiologique ou technique). */
    private record Cle(String patientId, TypeParametre type, boolean technique) {}

    /** État de suivi d'un couple (patient, type) pour les alertes physiologiques. */
    private static final class Suivi {
        Alerte active;              // alerte ouverte, ou null
        NiveauAlerte niveauEpisode; // épisode hors plage en attente de confirmation (null si aucun)
        Instant debutEpisode;
        Gravite graviteEpisode;
        Instant debutRetour;        // retour dans la plage en attente de confirmation (null si aucun)

        boolean vide() { return active == null && niveauEpisode == null; }

        void oublierEpisode() {
            niveauEpisode = null;
            debutEpisode = null;
            graviteEpisode = null;
        }
    }

    /** Seuils courants (copie immuable, remplacée d'un bloc par {@link #remplacerSeuils}). */
    private volatile Map<TypeParametre, Seuil> seuils;
    private final ReglesAlerte regles;

    private final ConcurrentHashMap<Cle, Suivi> suivis = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Cle, Alerte> techniques = new ConcurrentHashMap<>();

    /** Moteur sans filtrage ({@link ReglesAlerte#AUCUNE}). */
    public MoteurAlertes(Map<TypeParametre, Seuil> seuils) {
        this(seuils, ReglesAlerte.AUCUNE);
    }

    public MoteurAlertes(Map<TypeParametre, Seuil> seuils, ReglesAlerte regles) {
        this.seuils = copier(seuils);
        this.regles = Objects.requireNonNull(regles, "regles");
    }

    /** Remplace tous les seuils sans redémarrer ; s'applique à partir de la prochaine mesure. */
    public void remplacerSeuils(Map<TypeParametre, Seuil> nouveauxSeuils) {
        this.seuils = copier(nouveauxSeuils);
    }

    public Map<TypeParametre, Seuil> seuils() {
        return seuils;
    }

    /**
     * Seuils propres à des patients (selon leur pathologie, ADR 0017). Un patient absent de la table (inconnu du SIH,
     * admission pas encore reçue) garde les seuils par défaut : il est surveillé quand même.
     */
    private final ConcurrentHashMap<String, Map<TypeParametre, Seuil>> seuilsPatients = new ConcurrentHashMap<>();

    /** Seuils d'un patient ; s'appliquent dès sa prochaine mesure, ou tout de suite avec {@link #reevaluer}. */
    public void definirSeuilsPatient(String patientId, Map<TypeParametre, Seuil> seuilsDuPatient) {
        seuilsPatients.put(Objects.requireNonNull(patientId, "patientId"), copier(seuilsDuPatient));
    }

    /** Seuils effectifs d'un patient : les siens, sinon ceux par défaut. */
    public Map<TypeParametre, Seuil> seuilsPour(String patientId) {
        Map<TypeParametre, Seuil> propres = seuilsPatients.get(patientId);
        return propres != null ? propres : seuils;
    }

    /**
     * Le patient est sorti : ses alertes actives (physiologiques et techniques) sont fermées à {@code fin}, ses épisodes
     * en attente de confirmation et ses seuils propres sont oubliés.
     *
     * @return les alertes fermées, à enregistrer et diffuser par l'appelant
     */
    public List<Alerte> oublierPatient(String patientId, Instant fin) {
        List<Alerte> fermees = new ArrayList<>();
        for (TypeParametre t : TypeParametre.values()) {
            Suivi s = suivis.remove(new Cle(patientId, t, false));
            if (s != null && s.active != null) fermees.add(s.active.fermee(fin));
            Alerte technique = techniques.remove(new Cle(patientId, t, true));
            if (technique != null) fermees.add(technique.fermee(fin));
        }
        seuilsPatients.remove(patientId);
        return fermees;
    }

    /**
     * Le patient a changé de lit : ses alertes actives déjà enregistrées (avec un id) prennent la nouvelle chambre.
     *
     * @return les alertes modifiées, à diffuser par l'appelant
     */
    public List<Alerte> deplacerPatient(String patientId, String chambre) {
        List<Alerte> deplacees = new ArrayList<>();
        for (TypeParametre t : TypeParametre.values()) {
            suivis.computeIfPresent(new Cle(patientId, t, false), (c, s) -> {
                if (s.active != null && s.active.id() != null) deplacees.add(s.active = s.active.dansChambre(chambre));
                return s;
            });
            techniques.computeIfPresent(new Cle(patientId, t, true), (c, a) -> {
                if (a.id() == null) return a;
                Alerte b = a.dansChambre(chambre);
                deplacees.add(b);
                return b;
            });
        }
        return deplacees;
    }

    public ReglesAlerte regles() {
        return regles;
    }

    /** Évalue une mesure et renvoie les alertes physiologiques ouvertes et/ou fermées par celle-ci. */
    public ResultatEvaluation evaluer(Mesure mesure) {
        Objects.requireNonNull(mesure, "mesure");
        Seuil seuil = seuilsPour(mesure.patientId()).get(mesure.type());
        Cle cle = new Cle(mesure.patientId(), mesure.type(), false);
        ResultatEvaluation[] resultat = {ResultatEvaluation.AUCUN_CHANGEMENT};

        suivis.compute(cle, (c, suivi) -> {
            Suivi s = suivi == null ? new Suivi() : suivi;
            resultat[0] = evaluer(s, seuil, mesure);
            return s.vide() ? null : s;
        });
        return resultat[0];
    }

    /**
     * Juge de nouveau la dernière mesure d'un patient dont les seuils viennent de changer. Si elle est normale avec les
     * nouveaux seuils, l'alerte en cours se ferme sans délai de retour : ce n'est pas la valeur qui a bougé, c'est la
     * règle. Si elle est anormale, elle suit les règles habituelles (ouverture, aggravation).
     *
     * @param instant fin de l'alerte si elle se ferme
     */
    public ResultatEvaluation reevaluer(Mesure derniere, Instant instant) {
        Seuil seuil = seuilsPour(derniere.patientId()).get(derniere.type());
        if (seuil == null || seuil.estHorsPlage(derniere.valeur())) return evaluer(derniere);
        Alerte[] fermee = {null};
        suivis.computeIfPresent(new Cle(derniere.patientId(), derniere.type(), false), (c, s) -> {
            if (s.active != null) fermee[0] = s.active.fermee(instant.isBefore(s.active.debut()) ? s.active.debut() : instant);
            return null;   // plus d'alerte ni d'épisode
        });
        return fermee[0] == null ? ResultatEvaluation.AUCUN_CHANGEMENT : new ResultatEvaluation(fermee[0], null);
    }

    private ResultatEvaluation evaluer(Suivi s, Seuil seuil, Mesure m) {
        double v = m.valeur();
        Instant t = m.horodatage();
        NiveauAlerte niveau = niveauPour(seuil, v);
        Gravite gravite = niveau == null ? null : seuil.gravite(v);

        if (s.active != null) {
            Alerte active = s.active;
            if (niveau == active.niveau()) {
                s.debutRetour = null;
                if (gravite == Gravite.CRITIQUE && active.gravite() != Gravite.CRITIQUE) {
                    // Aggravation : la nouvelle alerte garde le début de l'épisode.
                    Alerte critique = new Alerte(null, m.patientId(), m.chambre(), m.type(), niveau,
                            Gravite.CRITIQUE, v, active.debut(), null);
                    s.active = critique;
                    return new ResultatEvaluation(active.fermee(t), critique);
                }
                return ResultatEvaluation.AUCUN_CHANGEMENT;
            }
            if (niveau != null) {
                // De l'autre côté de la plage : l'ancienne alerte se termine, un nouvel épisode commence.
                s.active = null;
                s.debutRetour = null;
                commencerEpisode(s, niveau, gravite, t);
                Alerte ouverte = confirmerSiDelaiEcoule(s, m);
                return new ResultatEvaluation(active.fermee(t), ouverte);
            }
            // Dans la plage : fermeture seulement au-delà de la marge, et après le délai de retour.
            if (seuil != null && !auDelaDeLaMarge(seuil, active.niveau(), v)) {
                s.debutRetour = null;
                return ResultatEvaluation.AUCUN_CHANGEMENT;
            }
            if (s.debutRetour == null) s.debutRetour = t;
            if (seuil != null && Duration.between(s.debutRetour, t).compareTo(regles.delaiRetour()) < 0) {
                return ResultatEvaluation.AUCUN_CHANGEMENT;
            }
            Alerte fermee = active.fermee(s.debutRetour);
            s.active = null;
            s.debutRetour = null;
            return new ResultatEvaluation(fermee, null);
        }

        // Pas d'alerte active.
        if (niveau == null) {
            s.oublierEpisode(); // pic passager : oublié
            return ResultatEvaluation.AUCUN_CHANGEMENT;
        }
        if (s.niveauEpisode != niveau) {
            commencerEpisode(s, niveau, gravite, t);
        } else {
            s.graviteEpisode = s.graviteEpisode.max(gravite);
        }
        Alerte ouverte = confirmerSiDelaiEcoule(s, m);
        return ouverte == null ? ResultatEvaluation.AUCUN_CHANGEMENT : new ResultatEvaluation(null, ouverte);
    }

    private static void commencerEpisode(Suivi s, NiveauAlerte niveau, Gravite gravite, Instant t) {
        s.niveauEpisode = niveau;
        s.debutEpisode = t;
        s.graviteEpisode = gravite;
    }

    /** Ouvre l'alerte si l'épisode en cours dure depuis le délai de confirmation ; sinon null. */
    private Alerte confirmerSiDelaiEcoule(Suivi s, Mesure m) {
        Duration delai = s.graviteEpisode == Gravite.CRITIQUE
                ? regles.delaiConfirmationCritique(m.type()) : regles.delaiConfirmation(m.type());
        if (Duration.between(s.debutEpisode, m.horodatage()).compareTo(delai) < 0) return null;
        Alerte ouverte = new Alerte(null, m.patientId(), m.chambre(), m.type(), s.niveauEpisode,
                s.graviteEpisode, m.valeur(), s.debutEpisode, null);
        s.active = ouverte;
        s.oublierEpisode();
        return ouverte;
    }

    private boolean auDelaDeLaMarge(Seuil seuil, NiveauAlerte niveauActif, double v) {
        double marge = regles.marge(seuil.type());
        return niveauActif == NiveauAlerte.HAUTE ? v <= seuil.max() - marge : v >= seuil.min() + marge;
    }

    // ---------------------------------------------------------------- alertes techniques

    /**
     * Ouvre une alerte SIGNAL_PERDU pour ce patient et ce paramètre, sauf s'il y en a déjà une.
     *
     * @param derniereMesure instant de la dernière mesure reçue (début de l'alerte)
     * @param derniereValeur dernière valeur reçue (gardée comme valeur de déclenchement)
     */
    public Optional<Alerte> signalPerdu(String patientId, String chambre, TypeParametre type,
                                        Instant derniereMesure, double derniereValeur) {
        Alerte[] ouverte = {null};
        techniques.computeIfAbsent(new Cle(patientId, type, true), c -> {
            ouverte[0] = new Alerte(null, patientId, chambre, type, NiveauAlerte.SIGNAL_PERDU,
                    Gravite.AVERTISSEMENT, derniereValeur, derniereMesure, null);
            return ouverte[0];
        });
        return Optional.ofNullable(ouverte[0]);
    }

    public boolean signalEstPerdu(String patientId, TypeParametre type) {
        return techniques.containsKey(new Cle(patientId, type, true));
    }

    /** Ferme l'alerte SIGNAL_PERDU éventuelle (fin = instant de la mesure qui rétablit le signal). */
    public Optional<Alerte> signalRetabli(String patientId, TypeParametre type, Instant instant) {
        Alerte active = techniques.remove(new Cle(patientId, type, true));
        return Optional.ofNullable(active).map(a -> a.fermee(instant));
    }

    // ---------------------------------------------------------------- ids et reprise

    /**
     * Enregistre l'id attribué par la base à une alerte que ce moteur vient d'ouvrir,
     * pour que sa fermeture porte le bon id. Sans effet si l'alerte n'est plus active.
     *
     * @return l'alerte avec son id
     */
    public Alerte enregistrerId(Alerte ouverte, long id) {
        Alerte avecId = ouverte.avecId(id);
        if (ouverte.niveau().estTechnique()) {
            techniques.computeIfPresent(new Cle(ouverte.patientId(), ouverte.type(), true),
                    (c, active) -> active.equals(ouverte) ? avecId : active);
        } else {
            suivis.computeIfPresent(new Cle(ouverte.patientId(), ouverte.type(), false), (c, s) -> {
                if (ouverte.equals(s.active)) s.active = avecId;
                return s;
            });
        }
        return avecId;
    }

    /**
     * Recharge les alertes restées actives en base (au démarrage), pour que le moteur
     * les ferme normalement quand le paramètre revient dans la plage (ou quand le signal revient).
     * S'il y en a plusieurs pour un même patient, un même paramètre et une même catégorie,
     * seule la plus récente est gardée.
     *
     * @return les alertes en trop (doublons plus anciens), à fermer par l'appelant
     */
    public List<Alerte> restaurer(List<Alerte> activesEnBase) {
        List<Alerte> enTrop = new ArrayList<>();
        for (Alerte a : activesEnBase) {
            if (!a.estActive() || a.id() == null) continue;
            boolean technique = a.niveau().estTechnique();
            Cle cle = new Cle(a.patientId(), a.type(), technique);
            if (technique) {
                techniques.merge(cle, a, (deja, nouvelle) -> garderPlusRecente(deja, nouvelle, enTrop));
            } else {
                suivis.compute(cle, (c, s) -> {
                    Suivi suivi = s == null ? new Suivi() : s;
                    suivi.active = suivi.active == null ? a : garderPlusRecente(suivi.active, a, enTrop);
                    return suivi;
                });
            }
        }
        return enTrop;
    }

    private static Alerte garderPlusRecente(Alerte deja, Alerte nouvelle, List<Alerte> enTrop) {
        boolean nouvellePlusRecente = nouvelle.debut().isAfter(deja.debut());
        enTrop.add(nouvellePlusRecente ? deja : nouvelle);
        return nouvellePlusRecente ? nouvelle : deja;
    }

    /** Instantané des alertes actuellement actives, physiologiques et techniques (pour affichage ou tests). */
    public List<Alerte> alertesActives() {
        List<Alerte> l = new ArrayList<>();
        for (Suivi s : suivis.values()) {
            Alerte a = s.active;
            if (a != null) l.add(a);
        }
        l.addAll(techniques.values());
        return List.copyOf(l);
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
