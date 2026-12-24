package com.medmon.moniteurs;

import com.medmon.admissions.RegistreSejours;
import com.medmon.config.Configuration;
import com.medmon.diffusion.DiffuseurEvenements;
import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import com.medmon.persistance.memoire.MemoireFabrique;
import com.medmon.reception.ServeurReception;
import com.medmon.reception.ServeurReception.EtatLiaison;
import com.medmon.traitement.MoteurAlertes;
import com.medmon.traitement.PipelineTraitement;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import java.time.Clock;
import java.time.Instant;
import java.util.Set;

import static com.medmon.moniteurs.EtatMoniteur.*;
import static org.junit.jupiter.api.Assertions.*;

/** Règle qui donne l'état d'un moniteur (ADR 0031). Le parcours complet, en TLS, est dans RecetteDevTest. */
class MoniteursTest {
    private static final Instant T = Instant.parse("2027-01-07T08:00:00Z");
    private static final Set<TypeParametre> AUCUNE = Set.of();
    private static final Set<TypeParametre> SPO2 = Set.of(TypeParametre.SATURATION_OXYGENE);
    private Moniteurs moniteurs;

    @BeforeEach
    void preparer() throws Exception {
        Configuration config = Configuration.charger(null);
        var base = new MemoireFabrique();
        var moteur = new MoteurAlertes(config.seuils(), config.reglesAlerte());
        var pipeline = new PipelineTraitement(moteur, base.mesures(), base.alertes(), new DiffuseurEvenements() {
            @Override public void publierMesure(Mesure m) { }
            @Override public void publierAlerte(Alerte a) { }
        });
        var reception = new ServeurReception(0, SSLContext.getDefault(), pipeline);
        var registre = new RegistreSejours(base.sejours(), base.reglagesSeuils(), moteur, pipeline, reception.attaches(),
                base.traces(), Clock.systemUTC());
        moniteurs = new Moniteurs(registre, reception, moteur, Clock.systemUTC());
    }

    /** Affecté il y a {@code affecte} s ; relié ou coupé depuis {@code liaison} s ; dernière mesure il y a {@code mesure} s (-1 : jamais). */
    private EtatMoniteur etat(int affecte, boolean relie, int liaison, int mesure, Set<TypeParametre> pertes) {
        var l = new EtatLiaison(relie, T.minusSeconds(liaison), mesure < 0 ? null : T.minusSeconds(mesure), "IPP");
        return moniteurs.etat("IPP", T.minusSeconds(affecte), l, pertes, false, T).etat();
    }

    @Test
    void unMoniteurSansPatientEstDisponible() {
        assertEquals(DISPONIBLE, moniteurs.etat(null, T, null, AUCUNE, false, T).etat());
        assertEquals(DISPONIBLE, moniteurs.etat(null, T, new EtatLiaison(true, T, null, null), AUCUNE, false, T).etat());
        assertEquals(DECONNECTE, moniteurs.etat(null, T, null, AUCUNE, true, T).etat(), "révoqué : il ne peut pas servir");
    }

    @Test
    void associePuisConnecte() {
        assertEquals(ASSOCIE, moniteurs.etat("IPP", T.minusSeconds(5), null, AUCUNE, false, T).etat());
        assertEquals(ASSOCIE, etat(5, false, 600, 601, AUCUNE), "coupé avant l'affectation : c'était le patient précédent");
        assertEquals(ASSOCIE, etat(5, true, 2, -1, AUCUNE));
        assertEquals(CONNECTE, etat(5, true, 2, 1, AUCUNE));
    }

    @Test
    void deconnecteNEstPasEnPanne() {
        assertEquals(DECONNECTE, etat(3600, false, 3, 4, AUCUNE), "coupé en cours de séjour : tout de suite");
        assertEquals(DECONNECTE, etat(3600, false, 300, 300, SPO2), "les pertes de signal n'en font pas une panne");
        assertEquals(DECONNECTE, moniteurs.etat("IPP", T.minusSeconds(61), null, AUCUNE, false, T).etat(), "jamais venu");
        assertEquals(EN_PANNE, etat(3600, true, 3000, 1, SPO2), "relié, un capteur ne répond plus");
    }

    @Test
    void unAppareilFigeResteEnPanneMalgreSesReconnexions() {
        assertEquals(EN_PANNE, etat(3600, true, 1, 30, SPO2));
        assertEquals(EN_PANNE, etat(3600, true, 16, -1, AUCUNE));
    }

    @Test
    void apresUneCoupureLesMesuresLentesOntLeTempsDeRevenir() {
        var temperature = Set.of(TypeParametre.TEMPERATURE);
        assertEquals(CONNECTE, etat(3600, true, 3, 1, temperature));
        assertEquals(EN_PANNE, etat(3600, true, 3000, 1, temperature));
        assertEquals("Sans signal : " + TypeParametre.TEMPERATURE.libelle(),
                moniteurs.etat("IPP", T, new EtatLiaison(true, T.minusSeconds(3000), T, "IPP"), temperature, false, T).detail());
    }
}
