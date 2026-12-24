package com.medmon.protocole;

import com.medmon.modele.Onde;
import com.medmon.modele.TypeOnde;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class CodecOndeTest {
    private static final Onde ONDE = new Onde("APP-101", "800000001", "101", TypeOnde.ECG,
            Instant.ofEpochMilli(1766080000000L), 8, new byte[] {0, 127, (byte) 128, (byte) 255});

    @Test
    void allerRetour() throws Exception {
        String ligne = CodecOnde.encoder(ONDE);
        assertEquals("ONDE|v1|APP-101|800000001|101|ECG|8|1766080000000|AH+A/w", ligne);
        assertTrue(CodecOnde.estOnde(ligne));
        assertFalse(CodecOnde.estOnde("MESURE|v1|APP-101"));
        Onde o = CodecOnde.decoder(ligne);
        assertArrayEquals(ONDE.echantillons(), o.echantillons());
        assertEquals(ONDE.debut(), o.debut());
        assertEquals(TypeOnde.ECG, o.type());
    }

    @Test
    void uneSecondeDECGTientDansUneLigneDuProtocole() {
        String ligne = CodecOnde.encoder(new Onde("APP-10100", "800000001", "101", TypeOnde.ECG, Instant.now(), 8, new byte[125]));
        assertTrue(ligne.length() < 1024 / 4, "longueur " + ligne.length());
    }

    @Test
    void refuseCeQuiEstInvalide() {
        String trop = Base64.getEncoder().encodeToString(new byte[501]);
        for (String l : new String[] {
                "ONDE|v1|APP-101|800000001|101|ECG|8|1766080000000",
                "ONDE|v2|APP-101|800000001|101|ECG|8|1766080000000|AH+A/w",
                "ONDE|v1|APP-101|<b>|101|ECG|8|1766080000000|AH+A/w",
                "ONDE|v1|APP-101|800000001|101|EEG|8|1766080000000|AH+A/w",
                "ONDE|v1|APP-101|800000001|101|ECG|0|1766080000000|AH+A/w",
                "ONDE|v1|APP-101|800000001|101|ECG|8|hier|AH+A/w",
                "ONDE|v1|APP-101|800000001|101|ECG|8|1766080000000|",
                "ONDE|v1|APP-101|800000001|101|ECG|8|1766080000000|é\"",
                "ONDE|v1|APP-101|800000001|101|ECG|8|1766080000000|" + trop}) {
            assertThrows(FormatInvalideException.class, () -> CodecOnde.decoder(l), l);
        }
    }
}
