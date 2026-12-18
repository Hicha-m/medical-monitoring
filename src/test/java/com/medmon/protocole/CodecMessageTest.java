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
}
