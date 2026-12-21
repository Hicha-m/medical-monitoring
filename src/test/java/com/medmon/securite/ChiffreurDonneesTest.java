package com.medmon.securite;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.*;

class ChiffreurDonneesTest {
    private final ChiffreurDonnees ch = new ChiffreurDonnees(new byte[32]);

    @Test
    void allerRetourEtDeuxChiffrementsDifferents() {
        String a = ch.chiffrer("Lefèvre", "patient|1|nom"), b = ch.chiffrer("Lefèvre", "patient|1|nom");
        assertNotEquals(a, b, "deux patients du même nom ne doivent pas se reconnaître en base");
        assertEquals("Lefèvre", ch.dechiffrer(a, "patient|1|nom"));
        assertEquals("", ch.dechiffrer(ch.chiffrer("", "x"), "x"));
        assertNull(ch.chiffrer(null, "x"));
        assertEquals("en clair", ch.dechiffrer("en clair", "x"), "valeur d'avant le chiffrement");
    }

    @Test
    void valeurModifieeOuDeplaceeRefusee() {
        String c = ch.chiffrer("AB négatif", "patient|1|allergies");
        assertThrows(ChiffreurDonnees.DechiffrementImpossibleException.class, () -> ch.dechiffrer(c, "patient|2|allergies"),
                "recopiée dans le dossier d'un autre patient");
        char dernier = c.charAt(10);
        String modifiee = c.substring(0, 10) + (dernier == 'A' ? 'B' : 'A') + c.substring(11);
        assertThrows(ChiffreurDonnees.DechiffrementImpossibleException.class, () -> ch.dechiffrer(modifiee, "patient|1|allergies"));
        assertThrows(ChiffreurDonnees.DechiffrementImpossibleException.class, () -> ch.dechiffrer("c1:AA", "x"));
    }

    @Test
    void fichierDeCleCreeUneFoisEtPrive(@TempDir Path d) throws Exception {
        Path f = d.resolve("sous/cle.key");
        String c = ChiffreurDonnees.depuisFichier(f).chiffrer("x", "y");
        assertEquals("x", ChiffreurDonnees.depuisFichier(f).dechiffrer(c, "y"));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)));
        assertThrows(IllegalArgumentException.class, () -> ChiffreurDonnees.depuisBase64("trop-court"));
    }
}
