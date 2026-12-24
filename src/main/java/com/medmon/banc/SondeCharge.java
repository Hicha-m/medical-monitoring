package com.medmon.banc;

import com.medmon.config.Configuration;
import com.medmon.reception.ContexteTls;
import com.medmon.simulateur.AppareilSimule;
import com.medmon.simulateur.Simulateur;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Banc de charge de bout en bout, contre un poste de surveillance lancé à part (le vrai programme
 * {@code Application}) : simule N appareils, se connecte au flux SSE comme le tableau de bord, et mesure
 * <ul>
 *   <li>la latence appareil → écran (horodatage de la mesure → réception de l'événement SSE) ;</li>
 *   <li>les mesures perdues (envoyées et jamais affichées) ;</li>
 *   <li>CPU, mémoire, threads et retard d'écriture en base du serveur (relevés sur /api/sante).</li>
 * </ul>
 * Usage : {@code SondeCharge config.properties nbAppareils periodeMs dureeS chauffeS clientLent etiquette}
 * (voir scripts/banc-charge.sh). Une ligne par essai est ajoutée à docs/bancs/charge.csv.
 */
public final class SondeCharge {
    private static final Pattern HORODATAGE = Pattern.compile("\"horodatage\":(\\d+)");
    private static final Pattern NOMBRE = Pattern.compile("\"(\\w+)\":(-?[0-9.]+)");
    private static final int LATENCE_MAX_MS = 120_000;

    private static final AtomicLongArray HISTOGRAMME = new AtomicLongArray(LATENCE_MAX_MS + 1);
    private static final LongAdder RECUES = new LongAdder();
    private static final AtomicBoolean MESURER = new AtomicBoolean();

    public static void main(String[] args) throws Exception {
        Configuration config = Configuration.charger(Path.of(args[0]));
        int nombre = Integer.parseInt(args[1]);
        int periodeMs = Integer.parseInt(args[2]);
        int dureeS = Integer.parseInt(args[3]);
        int chauffeS = Integer.parseInt(args[4]);
        boolean clientLent = Boolean.parseBoolean(args[5]);
        String etiquette = args[6];

        SSLContext tls = ContexteTls.client(Path.of(config.texte("tls.truststore")),
                config.texte("tls.truststore.motdepasse").toCharArray());
        String hote = config.texte("simulateur.hote");
        int portWeb = config.entier("web.port");
        HttpClient http = HttpClient.newBuilder().sslContext(tls).connectTimeout(Duration.ofSeconds(5)).build();

        // 1) Le « tableau de bord » : lit le flux SSE et mesure la latence de chaque mesure.
        Thread.ofVirtual().start(() -> lireFlux(http, hote, portWeb));
        // 2) Option : un navigateur figé, qui ouvre le flux et ne lit jamais (onglet gelé, réseau saturé).
        if (clientLent) ouvrirClientFige(tls, hote, portWeb);
        Thread.sleep(1000);

        // 3) Les appareils.
        // Moniteurs multiparamètres, comme le simulateur (simulateur.parametres et leurs périodes) ;
        // periodeMs règle les paramètres sans période propre (FC, SpO2). simulateur.parametres=FREQUENCE_CARDIAQUE
        // redonne le banc d'origine, un seul paramètre.
        var periodes = Simulateur.periodes(config, Duration.ofMillis(periodeMs));
        List<AppareilSimule> appareils = Simulateur.creerAppareils(id -> tls, hote, config.entier("reception.port"), nombre, 1,
                periodes, Duration.ofMillis(500), 0.02, new Random(1));
        Simulateur.activerOndes(config, appareils);   // simulateur.ondes.periodeMs=0 : mesures seules
        for (AppareilSimule a : appareils) Thread.ofVirtual().start(a);

        Thread.sleep(chauffeS * 1000L);
        long envoyeesDebut = envoyees(appareils);
        String santeDebut = sante(http, hote, portWeb);
        MESURER.set(true);
        long debut = System.nanoTime();

        double cpuSomme = 0;
        long memMax = 0, threadsMax = 0, attenteMax = 0;
        int releves = 0;
        for (int s = 0; s < dureeS; s += 2) {
            Thread.sleep(2000);
            String e = sante(http, hote, portWeb);
            double cpu = valeur(e, "chargeCpuProcessus");
            if (cpu >= 0) { cpuSomme += cpu; releves++; }
            memMax = Math.max(memMax, (long) valeur(e, "memoireUtiliseeMo"));
            threadsMax = Math.max(threadsMax, (long) valeur(e, "threadsSysteme"));
            attenteMax = Math.max(attenteMax, (long) valeur(e, "mesuresEnAttenteEcriture"));
        }
        MESURER.set(false);
        double secondes = (System.nanoTime() - debut) / 1e9;
        long envoyees = envoyees(appareils) - envoyeesDebut;
        String santeFin = sante(http, hote, portWeb);
        appareils.forEach(AppareilSimule::arreter);

        long recues = RECUES.sum();
        double ecritesParS = (valeur(santeFin, "mesuresEcrites") - valeur(santeDebut, "mesuresEcrites")) / secondes;
        double recuesServeurParS = (valeur(santeFin, "mesuresRecues") - valeur(santeDebut, "mesuresRecues")) / secondes;

        Resultats r = new Resultats("charge", "essai", "appareils", "periode_ms", "envoyees_par_s",
                "recues_serveur_par_s", "affichees_par_s", "ecrites_base_par_s", "perte_affichage_pct",
                "latence_p50_ms", "latence_p95_ms", "latence_p99_ms", "latence_max_ms",
                "cpu_serveur_pct", "memoire_max_mo", "threads_systeme_max", "attente_ecriture_max",
                "abandonnees", "navigateurs_trop_lents");
        r.ajouter(etiquette, nombre, periodeMs, envoyees / secondes, recuesServeurParS, recues / secondes,
                ecritesParS, Math.max(0, 100.0 * (envoyees - recues) / Math.max(1, envoyees)),
                (double) centile(50), (double) centile(95), (double) centile(99), (double) centile(100),
                releves == 0 ? -1.0 : 100 * cpuSomme / releves, memMax, threadsMax, attenteMax,
                (long) valeur(santeFin, "mesuresAbandonnees"), (long) valeur(santeFin, "navigateursTropLents"));
        r.ecrire();
        System.exit(0);
    }

    private static void lireFlux(HttpClient http, String hote, int port) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://" + hote + ":" + port + "/events")).build();
            HttpResponse<java.util.stream.Stream<String>> rep = http.send(req, HttpResponse.BodyHandlers.ofLines());
            rep.body().forEach(ligne -> {
                if (!ligne.startsWith("data: ") || !MESURER.get()) return;
                Matcher m = HORODATAGE.matcher(ligne);
                if (!ligne.contains("\"appareilId\"") || !m.find()) return; // seulement les mesures
                long latence = System.currentTimeMillis() - Long.parseLong(m.group(1));
                HISTOGRAMME.incrementAndGet((int) Math.max(0, Math.min(LATENCE_MAX_MS, latence)));
                RECUES.increment();
            });
        } catch (Exception e) {
            System.err.println("flux SSE interrompu : " + e);
        }
    }

    private static void ouvrirClientFige(SSLContext tls, String hote, int port) throws Exception {
        SSLSocket s = (SSLSocket) tls.getSocketFactory().createSocket(hote, port);
        s.setReceiveBufferSize(4096);
        OutputStream out = s.getOutputStream();
        out.write(("GET /events HTTP/1.1\r\nHost: " + hote + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
        // Ne lit jamais : la socket reste ouverte jusqu'à la fin du banc.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { try { s.close(); } catch (Exception ignoree) { } }));
    }

    private static long envoyees(List<AppareilSimule> appareils) {
        long n = 0;
        for (AppareilSimule a : appareils) n += a.mesuresEnvoyees();
        return n;
    }

    private static String sante(HttpClient http, String hote, int port) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("https://" + hote + ":" + port + "/api/sante"))
                .timeout(Duration.ofSeconds(10)).build();
        return http.send(req, HttpResponse.BodyHandlers.ofString()).body();
    }

    private static double valeur(String json, String cle) {
        Matcher m = NOMBRE.matcher(json);
        while (m.find()) if (m.group(1).equals(cle)) return Double.parseDouble(m.group(2));
        return 0;
    }

    private static long centile(double c) {
        long total = 0;
        for (int i = 0; i <= LATENCE_MAX_MS; i++) total += HISTOGRAMME.get(i);
        if (total == 0) return -1;
        long cible = (long) Math.ceil(c / 100 * total);
        long cumul = 0;
        for (int i = 0; i <= LATENCE_MAX_MS; i++) {
            cumul += HISTOGRAMME.get(i);
            if (cumul >= cible) return i;
        }
        return LATENCE_MAX_MS;
    }
}
