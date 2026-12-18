package com.medmon.reception;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;

/**
 * Fabrique les contextes TLS à partir de fichiers PKCS12 (voir scripts/generer-certificat.sh).
 * Utilisée par le serveur de réception, le serveur web (côté serveur) et le simulateur (côté client).
 */
public final class ContexteTls {
    private static final String PROTOCOLE = "TLS";

    private ContexteTls() {}

    /** Contexte côté serveur : présente le certificat et la clé privée contenus dans le keystore. */
    public static SSLContext serveur(Path keystore, char[] motDePasse) {
        try {
            KeyStore ks = charger(keystore, motDePasse);
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, motDePasse);
            SSLContext ctx = SSLContext.getInstance(PROTOCOLE);
            ctx.init(kmf.getKeyManagers(), null, null);
            return ctx;
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("contexte TLS serveur impossible à créer depuis " + keystore, e);
        }
    }

    /** Contexte côté client : fait confiance aux certificats contenus dans le truststore. */
    public static SSLContext client(Path truststore, char[] motDePasse) {
        try {
            KeyStore ts = charger(truststore, motDePasse);
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ts);
            SSLContext ctx = SSLContext.getInstance(PROTOCOLE);
            ctx.init(null, tmf.getTrustManagers(), null);
            return ctx;
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("contexte TLS client impossible à créer depuis " + truststore, e);
        }
    }

    private static KeyStore charger(Path fichier, char[] motDePasse) throws GeneralSecurityException, IOException {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(fichier)) {
            ks.load(in, motDePasse);
        }
        return ks;
    }
}
