package com.medmon.reception;

import javax.naming.InvalidNameException;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;

/**
 * Fabrique les contextes TLS à partir de fichiers PKCS12 (voir scripts/generer-certificat.sh).
 * <ul>
 *   <li>serveur : présente son certificat ; avec un truststore, peut aussi vérifier le certificat
 *       des appareils (TLS mutuel) ;</li>
 *   <li>client (appareil) : vérifie le certificat du serveur ; avec un keystore, présente aussi
 *       son propre certificat.</li>
 * </ul>
 * Seuls TLS 1.3 et 1.2 sont acceptés ({@link #PROTOCOLES}) : les versions plus anciennes ont des failles connues.
 */
public final class ContexteTls {
    /** Versions de TLS autorisées, à appliquer sur chaque socket et sur le serveur HTTPS. */
    public static final String[] PROTOCOLES = {"TLSv1.3", "TLSv1.2"};
    private static final String PROTOCOLE = "TLS";

    private ContexteTls() {}

    /** Contexte côté serveur : présente le certificat et la clé privée contenus dans le keystore. */
    public static SSLContext serveur(Path keystore, char[] motDePasse) {
        return serveur(keystore, motDePasse, null, null);
    }

    /**
     * Contexte côté serveur qui fait aussi confiance aux certificats signés par l'autorité du truststore
     * (pour vérifier les appareils). {@code truststore} null : aucune vérification des clients possible.
     */
    public static SSLContext serveur(Path keystore, char[] motDePasse, Path truststore, char[] motDePasseTrust) {
        try {
            SSLContext ctx = SSLContext.getInstance(PROTOCOLE);
            ctx.init(cles(keystore, motDePasse),
                    truststore == null ? null : confiance(truststore, motDePasseTrust), null);
            return ctx;
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("contexte TLS serveur impossible à créer depuis " + keystore, e);
        }
    }

    /** Contexte côté client : fait confiance aux certificats contenus dans le truststore. */
    public static SSLContext client(Path truststore, char[] motDePasse) {
        return client(truststore, motDePasse, null, null);
    }

    /**
     * Contexte côté client (appareil) qui présente aussi son certificat (TLS mutuel).
     * {@code keystore} null : aucun certificat client.
     */
    public static SSLContext client(Path truststore, char[] motDePasse, Path keystore, char[] motDePasseCle) {
        try {
            SSLContext ctx = SSLContext.getInstance(PROTOCOLE);
            ctx.init(keystore == null ? null : cles(keystore, motDePasseCle), confiance(truststore, motDePasse), null);
            return ctx;
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("contexte TLS client impossible à créer depuis " + truststore, e);
        }
    }

    /**
     * Nom commun (CN) du certificat présenté par l'autre partie, ou null s'il n'y en a pas.
     * Pour un appareil, c'est son identifiant (ex. APP-101).
     */
    public static String nomCommunDistant(SSLSession session) {
        try {
            Certificate[] chaine = session.getPeerCertificates();
            if (chaine.length == 0 || !(chaine[0] instanceof X509Certificate x509)) return null;
            for (Rdn rdn : new LdapName(x509.getSubjectX500Principal().getName()).getRdns()) {
                if (rdn.getType().equalsIgnoreCase("CN")) return rdn.getValue().toString();
            }
            return null;
        } catch (SSLPeerUnverifiedException | InvalidNameException e) {
            return null;
        }
    }

    /** Numéro de série (hexadécimal) du certificat présenté par l'autre partie, ou null s'il n'y en a pas. */
    public static String serieDistante(SSLSession session) {
        X509Certificate c = certificatDistant(session);
        return c == null ? null : c.getSerialNumber().toString(16);
    }

    /** Certificat présenté par l'autre partie, ou null. */
    static X509Certificate certificatDistant(SSLSession session) {
        try {
            Certificate[] chaine = session.getPeerCertificates();
            return chaine.length > 0 && chaine[0] instanceof X509Certificate x ? x : null;
        } catch (SSLPeerUnverifiedException e) {
            return null;
        }
    }

    /** Date d'expiration la plus proche parmi les certificats d'un fichier PKCS12, ou null s'il n'en contient pas. */
    public static java.time.Instant expiration(Path keystore, char[] motDePasse) {
        try {
            KeyStore ks = charger(keystore, motDePasse);
            java.time.Instant plusProche = null;
            for (String alias : java.util.Collections.list(ks.aliases())) {
                if (ks.getCertificate(alias) instanceof X509Certificate x) {
                    java.time.Instant fin = x.getNotAfter().toInstant();
                    if (plusProche == null || fin.isBefore(plusProche)) plusProche = fin;
                }
            }
            return plusProche;
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("certificats illisibles : " + keystore, e);
        }
    }

    private static KeyManager[] cles(Path keystore, char[] motDePasse) throws GeneralSecurityException, IOException {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(charger(keystore, motDePasse), motDePasse);
        return kmf.getKeyManagers();
    }

    private static TrustManager[] confiance(Path truststore, char[] motDePasse) throws GeneralSecurityException, IOException {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(charger(truststore, motDePasse));
        return tmf.getTrustManagers();
    }

    private static KeyStore charger(Path fichier, char[] motDePasse) throws GeneralSecurityException, IOException {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(fichier)) {
            ks.load(in, motDePasse);
        }
        return ks;
    }
}
