package com.medmon.export;

import com.medmon.modele.Alerte;
import com.medmon.modele.BilanParametre;
import com.medmon.modele.Gravite;
import com.medmon.modele.NiveauAlerte;
import com.medmon.modele.Seuil;
import com.medmon.patients.MotifSortie;
import com.medmon.patients.Patient;
import com.medmon.patients.Sejour;
import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.medmon.modele.TypeParametre.*;
import static org.junit.jupiter.api.Assertions.*;

class BilanPdfTest {
    private static final Instant T = Instant.parse("2026-12-21T10:00:00Z");
    private static final Sejour SEJOUR = new Sejour("S1-1", new Patient("800000001", "Lefèvre (dit Œil\\)", "Zoé", "F",
            LocalDate.of(1950, 3, 2), "2500375000000", "A+", 165, 60, "0199000000", "1 rue X", "75001", "Paris",
            "Pénicilline", "Diabète de type 2", "Metformine", "Dr Petit", "Paul", "fils", "0199000001"), "USC", "104", "A", "APP-104",
            "BPCO", "Exacerbation de BPCO", "Dr Roux", "Urgences", T, null, null, null);
    private static final BilanParametre FC = new BilanParametre(FREQUENCE_CARDIAQUE, T, 60, 48, 131, 82.4, 7200,
            Arrays.asList(new BilanParametre.Point(70, 90, 80), null, new BilanParametre.Point(48, 131, 85), new BilanParametre.Point(75, 88, 82)));

    private static String creer(Sejour s, List<BilanParametre> b, List<Alerte> a) {
        byte[] pdf = BilanPdf.creer(s, b, Map.of(FREQUENCE_CARDIAQUE, new Seuil(FREQUENCE_CARDIAQUE, 60, 100, 40, 150)), a,
                T.plusSeconds(7200), ZoneId.of("Europe/Paris"), "medecin");
        return new String(pdf, Charset.forName("windows-1252"));
    }

    @Test
    void contientLeSejourSansDonneeAdministrative() {
        String pdf = creer(SEJOUR, List.of(FC), List.of(new Alerte(1L, "800000001", "104", FREQUENCE_CARDIAQUE,
                NiveauAlerte.HAUTE, Gravite.CRITIQUE, 151, T.plusSeconds(600), T.plusSeconds(690))));
        for (String attendu : new String[] {"Zoé", "Née le 02/03/1950, 76 ans", "Pénicilline", "du 21/12/2026 11:00, en cours, 2 h",
                "Critique, haute", "151 bpm", "1 min 30 s", "60 à 100", "Exporté par medecin le 21/12/2026 13:00 \\(Europe/Paris\\)"}) {
            assertTrue(pdf.contains(attendu), attendu);
        }
        assertTrue(pdf.contains("LEFÈVRE \\(DIT ŒIL\\\\\\) Zoé"), "parenthèses et antislash échappés");
        for (String interdit : new String[] {"2500375000000", "0199000000", "0199000001", "1 rue X", "Paul"}) {
            assertFalse(pdf.contains(interdit), interdit);
        }
    }

    /** Un lecteur PDF refuse un fichier dont la table des positions est fausse. */
    @Test
    void laTableDesPositionsDesigneChaqueObjet() {
        String pdf = creer(SEJOUR, List.of(FC), List.of());
        int table = Integer.parseInt(pdf.substring(pdf.indexOf("startxref\n") + 10, pdf.indexOf("\n%%EOF")));
        assertTrue(pdf.startsWith("xref\n", table));
        Matcher m = Pattern.compile("(\\d{10}) 00000 n ").matcher(pdf.substring(table));
        int n = 0;
        while (m.find()) assertTrue(pdf.startsWith(++n + " 0 obj\n", Integer.parseInt(m.group(1))), "objet " + n);
        assertTrue(n >= 7);
    }

    @Test
    void uneLongueListeDAlertesPasseSurPlusieursPagesSansEnPerdre() {
        List<Alerte> l = new ArrayList<>();
        for (int i = 0; i < 150; i++) {
            l.add(new Alerte((long) i, "800000001", "104", SATURATION_OXYGENE, NiveauAlerte.BASSE, Gravite.AVERTISSEMENT, 1000 + i,
                    T.plusSeconds(60L * i), T.plusSeconds(60L * i + 20)));
        }
        String pdf = creer(SEJOUR.cloture(T.plusSeconds(86400), MotifSortie.RETOUR_DOMICILE), List.of(FC), l);
        for (int i = 0; i < 150; i++) assertTrue(pdf.contains("(" + (1000 + i) + " %)"), "alerte " + i);
        assertTrue(pdf.contains("page 5 / 5") || pdf.contains("page 4 / 4"));
    }

    @Test
    void sejourSansMesureNiAlerte() {
        String pdf = creer(SEJOUR, List.of(), List.of());
        assertTrue(pdf.contains("Aucune mesure") && pdf.contains("Aucune alerte"));
    }
}
