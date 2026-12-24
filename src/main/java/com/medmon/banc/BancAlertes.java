package com.medmon.banc;

import com.medmon.config.Configuration;
import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import com.medmon.protocole.CodecMessage;
import com.medmon.reception.ContexteTls;

import javax.net.ssl.SSLContext;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Délai entre l'envoi d'une mesure anormale par un moniteur et l'arrivée de l'alerte sur un écran (ADR 0033), contre un
 * poste de surveillance lancé à part, avec PostgreSQL. La température est utilisée parce qu'une seule mesure suffit à
 * lever l'alerte : le délai de confirmation (choix clinique) n'entre pas dans la mesure. Trois situations :
 * <ul>
 *   <li>{@code isolee} : une alerte à la fois ;</li>
 *   <li>{@code rafale} : tous les patients au même instant ;</li>
 *   <li>{@code base-bloquee} : la table des alertes est verrouillée 3 s par une autre session (maintenance, sauvegarde).
 *       On mesure aussi l'affichage de la mesure suivante du même patient.</li>
 * </ul>
 * Usage : {@code BancAlertes config.properties nbPatients etiquette} (voir scripts/banc-alertes.sh). Une ligne par
 * situation est ajoutée à docs/bancs/alertes.csv.
 */
public final class BancAlertes {
    private static final Pattern PATIENT = Pattern.compile("\"patientId\":\"PAT-B(\\d+)\"");
    private static final Pattern VALEUR = Pattern.compile("\"valeur\":([0-9.]+)");
    private static final int BLOCAGE_MS = 3000;

    /** Instant (nanoTime) de réception par patient, 0 tant que rien n'est arrivé. */
    private static AtomicLongArray alertesRecues, mesuresRecues;

    public static void main(String[] args) throws Exception {
        Configuration config = Configuration.charger(Path.of(args[0]));
        int nombre = Integer.parseInt(args[1]);
        String etiquette = args[2];
        SSLContext tls = ContexteTls.client(Path.of(config.texte("tls.truststore")),
                config.texte("tls.truststore.motdepasse").toCharArray());
        HttpClient http = HttpClient.newBuilder().sslContext(tls).build();
        HttpRequest flux = HttpRequest.newBuilder(URI.create("https://localhost:" + config.entier("web.port") + "/events")).build();
        alertesRecues = new AtomicLongArray(nombre);
        mesuresRecues = new AtomicLongArray(nombre);
        var lignes = http.send(flux, HttpResponse.BodyHandlers.ofLines()).body();
        Thread.ofPlatform().daemon(true).start(() -> lignes.forEach(BancAlertes::lire));

        List<Socket> moniteurs = new ArrayList<>();
        for (int i = 0; i < nombre; i++) {
            Socket s = tls.getSocketFactory().createSocket("localhost", config.entier("reception.port"));
            s.setTcpNoDelay(true);
            moniteurs.add(s);
        }
        Resultats r = new Resultats("alertes", "essai", "situation", "alertes", "manquantes",
                "alerte_p50_ms", "alerte_p95_ms", "alerte_max_ms", "mesure_suivante_max_ms");

        // Une première série, non comptée, chauffe la JVM du poste.
        for (int tour = 0; tour < 2; tour++) {
            normaliser(moniteurs);
            long[] envois = new long[nombre];
            for (int i = 0; i < Math.min(200, nombre); i++) {
                envois[i] = System.nanoTime();
                envoyer(moniteurs, i, 41);
                Thread.sleep(20);
            }
            Thread.sleep(1000);
            if (tour == 1) ajouter(r, etiquette, "isolee", envois, null, Math.min(200, nombre));
        }

        normaliser(moniteurs);
        long[] envois = new long[nombre];
        for (int i = 0; i < nombre; i++) {
            envois[i] = System.nanoTime();
            envoyer(moniteurs, i, 41);
        }
        Thread.sleep(5000);
        ajouter(r, etiquette, "rafale", envois, null, nombre);

        normaliser(moniteurs);
        int bloquees = Math.min(20, nombre);
        long[] suivantes = new long[bloquees];
        try (Connection c = DriverManager.getConnection(config.texte("db.url"), config.texte("db.utilisateur"),
                config.texte("db.motdepasse")); var st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("LOCK TABLE alerte IN EXCLUSIVE MODE");
            long debut = System.nanoTime();
            envois = new long[nombre];
            for (int i = 0; i < bloquees; i++) {
                envois[i] = System.nanoTime();
                envoyer(moniteurs, i, 41);
            }
            Thread.sleep(200);
            for (int i = 0; i < bloquees; i++) {
                suivantes[i] = System.nanoTime();
                envoyer(moniteurs, i, 41.5);
            }
            Thread.sleep(Math.max(0, BLOCAGE_MS - (System.nanoTime() - debut) / 1_000_000));
            c.rollback();
        }
        Thread.sleep(2000);
        ajouter(r, etiquette, "base-bloquee-3s", envois, suivantes, bloquees);
        r.ecrire();
        System.exit(0);
    }

    /** Ramène tous les patients à la normale et attend la fin de leurs alertes (délai de retour des ReglesAlerte). */
    private static void normaliser(List<Socket> moniteurs) throws Exception {
        for (int k = 0; k < 2; k++) {
            for (int i = 0; i < moniteurs.size(); i++) envoyer(moniteurs, i, 37);
            Thread.sleep(k == 0 ? 5200 : 1500);
        }
        for (int i = 0; i < alertesRecues.length(); i++) {
            alertesRecues.set(i, 0);
            mesuresRecues.set(i, 0);
        }
    }

    private static void envoyer(List<Socket> moniteurs, int i, double temperature) throws Exception {
        Mesure m = new Mesure("APP-B" + i, "PAT-B" + i, "B" + i, TypeParametre.TEMPERATURE, temperature, Instant.now());
        var sortie = moniteurs.get(i).getOutputStream();
        sortie.write((CodecMessage.encoder(m).strip() + "\n").getBytes(StandardCharsets.UTF_8));
        sortie.flush();
    }

    private static void lire(String ligne) {
        long maintenant = System.nanoTime();
        if (!ligne.startsWith("data: ")) return;
        Matcher p = PATIENT.matcher(ligne);
        if (!p.find()) return;
        int i = Integer.parseInt(p.group(1));
        if (ligne.contains("\"niveau\":\"HAUTE\"")) {
            if (ligne.contains("\"fin\":null")) alertesRecues.compareAndSet(i, 0, maintenant);   // la première seulement
        } else {
            Matcher v = VALEUR.matcher(ligne);
            if (v.find() && Double.parseDouble(v.group(1)) == 41.5) mesuresRecues.compareAndSet(i, 0, maintenant);
        }
    }

    private static void ajouter(Resultats r, String etiquette, String situation, long[] envois, long[] suivantes, int n) {
        double[] d = delais(envois, alertesRecues, n);
        double suivante = suivantes == null ? -1 : delais(suivantes, mesuresRecues, n)[Math.max(0, n - 1)];
        int recues = 0;
        for (int i = 0; i < n; i++) if (alertesRecues.get(i) != 0) recues++;
        r.ajouter(etiquette, situation, n, n - recues, d[n / 2], d[(int) (n * 0.95)], d[n - 1], suivante);
    }

    /** Délais triés, en millisecondes ; une réception manquante compte pour l'infini. */
    private static double[] delais(long[] envois, AtomicLongArray recues, int n) {
        double[] d = new double[n];
        for (int i = 0; i < n; i++) {
            d[i] = recues.get(i) == 0 ? Double.POSITIVE_INFINITY : (recues.get(i) - envois[i]) / 1e6;
        }
        java.util.Arrays.sort(d);
        return d;
    }
}
