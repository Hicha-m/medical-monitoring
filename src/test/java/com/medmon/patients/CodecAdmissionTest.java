package com.medmon.patients;

import com.medmon.protocole.FormatInvalideException;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class CodecAdmissionTest {
    private static final Instant T = Instant.parse("2027-01-07T08:00:00Z");

    private static Sejour sejour() {
        GenerateurPatients.Admission ad = new GenerateurPatients(11).suivante(LocalDate.of(2027, 1, 7));
        return new Sejour("S-1", ad.patient(), "USC", "104", "A", "APP-104", ad.pathologie().name(), ad.motif(),
                ad.medecin(), ad.modeEntree(), T, T.plusSeconds(3 * 86_400), null, null);
    }

    @Test
    void allerRetourAdmission() throws Exception {
        Sejour s = sejour();
        String ligne = CodecAdmission.admission(s);
        assertTrue(CodecAdmission.estMessageSih(ligne));
        CodecAdmission.Admission a = assertInstanceOf(CodecAdmission.Admission.class, CodecAdmission.decoder(ligne));
        assertEquals(s, a.sejour());
    }

    @Test
    void allerRetourSortieEtRecensement() throws Exception {
        var sortie = assertInstanceOf(CodecAdmission.Sortie.class,
                CodecAdmission.decoder(CodecAdmission.sortie("S-1", MotifSortie.DECES, T)));
        assertEquals(new CodecAdmission.Sortie("S-1", MotifSortie.DECES, T), sortie);
        assertEquals(new CodecAdmission.Recensement(true, "USC"),
                CodecAdmission.decoder(CodecAdmission.recensement(true, "USC")));
    }

    @Test
    void caracteresDuProtocoleEchappes() throws Exception {
        Sejour s = sejour();
        Patient p = s.patient();
        Patient bizarre = new Patient(p.ipp(), "D'Arc;=|%", p.prenom(), p.sexe(), p.dateNaissance(), p.nir(),
                p.groupeSanguin(), p.tailleCm(), p.poidsKg(), p.telephone(), p.adresse(), p.codePostal(), p.ville(),
                p.allergies(), p.antecedents(), p.traitement(), p.medecinTraitant(), p.personnePrevenir(),
                p.lienPrevenir(), p.telephonePrevenir());
        Sejour s2 = new Sejour(s.id(), bizarre, s.unite(), s.chambre(), s.lit(), s.appareilId(), s.pathologie(),
                s.motif(), s.medecin(), s.modeEntree(), s.admission(), s.sortiePrevue(), null, null);
        // « ; = | % » sont échappés ; le contrôle de contenu les refuse ensuite car ce ne sont pas des caractères
        // d'un nom : la ligne ne peut donc ni casser le découpage ni injecter un champ.
        String ligne = CodecAdmission.admission(s2);
        assertEquals(3, ligne.split("\\|", -1).length, "aucun « | » brut ajouté");
        assertFalse(ligne.contains("D'Arc;"), "le « ; » du nom est échappé");
        assertThrows(FormatInvalideException.class, () -> CodecAdmission.decoder(ligne));
    }

    @Test
    void refuseBaliseEtCaracteresDeControle() {
        String ok = CodecAdmission.admission(sejour());
        assertThrows(FormatInvalideException.class, () -> CodecAdmission.decoder(ok.replace("USC", "<script>")));
        assertThrows(FormatInvalideException.class, () -> CodecAdmission.decoder(ok.replace("USC", "U%07SC")));
        assertThrows(FormatInvalideException.class, () -> CodecAdmission.decoder("SORTIE|v1|sejour=S-1"));
        assertThrows(FormatInvalideException.class, () -> CodecAdmission.decoder("ADMISSION|v9|x=y"));
    }
}
