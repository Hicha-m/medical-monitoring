package com.medmon.protocole;

import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class CodecMessageTest {
    @Test
    void allerRetour() throws Exception {
        Mesure m = new Mesure("APP-101", "PAT-001", "101", TypeParametre.FREQUENCE_CARDIAQUE, 72.5,
                Instant.ofEpochMilli(1766080000000L));
        assertEquals(m, CodecMessage.decoder(CodecMessage.encoder(m)));
    }

    @Test
    void v2PorteUnNumeroEtV1ResteLue() throws Exception {
        Mesure m = new Mesure("APP-101", "PAT-001", "101", TypeParametre.FREQUENCE_CARDIAQUE, 72.5,
                Instant.ofEpochMilli(1766080000000L));
        NumeroMessage n = new NumeroMessage(1766070000000L, NumeroMessage.MAX);
        assertEquals("MESURE|v2|APP-101|PAT-001|101|FREQUENCE_CARDIAQUE|72.50|1766080000000|1766070000000|2147483647",
                CodecMessage.encoder(m, n));
        assertEquals(new CodecMessage.Message(m, n), CodecMessage.decoderMessage(CodecMessage.encoder(m, n)));
        assertNull(CodecMessage.decoderMessage(CodecMessage.encoder(m)).numero());
        String debut = "MESURE|v2|A|P|101|FREQUENCE_CARDIAQUE|72|1";
        for (String fin : new String[]{"", "|1", "|1|0", "|1|-3", "|1|2147483648", "|-1|1", "|1|x", "|1|1|1"}) {
            assertThrows(FormatInvalideException.class, () -> CodecMessage.decoder(debut + fin), fin);
        }
        assertThrows(FormatInvalideException.class, () -> CodecMessage.decoder("MESURE|v3" + debut.substring(9) + "|1|1"));
    }

    @Test
    void rejetteLesLignesInvalides() {
        assertThrows(FormatInvalideException.class, () -> CodecMessage.decoder(""));
        assertThrows(FormatInvalideException.class, () -> CodecMessage.decoder("MESURE|v1|A|P|101"));
        assertThrows(FormatInvalideException.class,
                () -> CodecMessage.decoder("MESURE|v1|A|P|101|INCONNU|72|1"));
        assertThrows(FormatInvalideException.class,
                () -> CodecMessage.decoder("MESURE|v1|A|P|101|FREQUENCE_CARDIAQUE|abc|1"));
        assertThrows(FormatInvalideException.class,
                () -> CodecMessage.decoder("AUTRE|v1|A|P|101|FREQUENCE_CARDIAQUE|72|1"));
    }

    @Test
    void rejetteLesIdentifiantsDangereux() {
        // HTML (affiché dans le tableau de bord), retour chariot (faux journal), identifiant démesuré
        assertThrows(FormatInvalideException.class,
                () -> CodecMessage.decoder("MESURE|v1|A|<img src=x onerror=alert(1)>|101|FREQUENCE_CARDIAQUE|72|1"));
        assertThrows(FormatInvalideException.class,
                () -> CodecMessage.decoder("MESURE|v1|A\rINFO faux|P|101|FREQUENCE_CARDIAQUE|72|1"));
        assertThrows(FormatInvalideException.class,
                () -> CodecMessage.decoder("MESURE|v1|" + "A".repeat(33) + "|P|101|FREQUENCE_CARDIAQUE|72|1"));
    }
}
