package com.medmon.banc;

import com.medmon.config.Configuration;
import com.medmon.reception.ContexteTls;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.LongAdder;

/**
 * D-12 : « une ligne par mesure » contre « un message groupé par patient », avec des paramètres
 * qui n'ont pas la même fréquence (comme à l'hôpital) :
 * <pre>
 *   fréquence cardiaque     1 / s        saturation O2         1 / s
 *   fréquence respiratoire  1 / 4 s      tension (sys + dia)   1 / 5 min
 *   température             1 / 15 min
 * </pre>
 * Mode {@code ligne} : chaque mesure due part seule, au format actuel (docs/protocole.md).<br>
 * Mode {@code groupe} : chaque seconde, un seul message par patient contenant les mesures dues à cette seconde
 * ({@code MESURES|v1|app|patient|chambre|horodatage|FC=72.00;SPO2=98.00}).
 * <p>
 * 1000 patients (une connexion TLS chacun) envoient {@code secondes} secondes de données, sans attendre :
 * on mesure messages, octets et temps CPU (client + serveur, même processus) par seconde de surveillance,
 * puis on ramène à 1000 patients en temps réel. Le serveur découpe et convertit chaque valeur dans les deux modes.
 * <p>Usage : {@code java -cp ... com.medmon.banc.BancProtocole [config.properties]}
 */
public final class BancProtocole {
    private record Parametre(String nom, int periodeS, double valeur) { }

    private static final List<Parametre> PARAMETRES = List.of(
            new Parametre("FREQUENCE_CARDIAQUE", 1, 72),
            new Parametre("SATURATION_O2", 1, 98),
            new Parametre("FREQUENCE_RESPIRATOIRE", 4, 16),
            new Parametre("TENSION_SYSTOLIQUE", 300, 120),
            new Parametre("TENSION_DIASTOLIQUE", 300, 80),
            new Parametre("TEMPERATURE", 900, 37.1));

    public static void main(String[] args) throws Exception {
        Configuration config = Configuration.charger(args.length > 0 ? Path.of(args[0]) : null);
        SSLContext serveurTls = ContexteTls.serveur(Path.of(config.texte("tls.keystore")),
                config.texte("tls.keystore.motdepasse").toCharArray());
        SSLContext clientTls = ContexteTls.client(Path.of(config.texte("tls.truststore")),
                config.texte("tls.truststore.motdepasse").toCharArray());
        int patients = 1000, secondes = 900;   // 15 min simulées : tous les paramètres passent au moins une fois

        Resultats r = new Resultats("protocole", "mode", "patients", "secondes_simulees", "mesures",
                "messages_par_s_1000_patients", "octets_par_s_1000_patients", "cpu_pct_d_un_coeur_1000_patients");
        for (int essai = 0; essai < 4; essai++) {          // essai 0 = chauffe de la JVM, non retenu
            for (String mode : List.of("ligne", "groupe")) {
                long[] m = executer(serveurTls, clientTls, mode, patients, secondes);
                if (essai == 0) continue;
                // m = {mesures, messages, octets, cpuNanos}
                double facteur = 1.0 / secondes;     // ramené à une seconde réelle pour les 1000 patients
                r.ajouter(mode, patients, secondes, m[0], m[1] * facteur, m[2] * facteur,
                        100.0 * m[3] * facteur / 1e9);
            }
        }
        r.ecrire();
    }

    private static long[] executer(SSLContext serveurTls, SSLContext clientTls, String mode,
                                   int patients, int secondes) throws Exception {
        LongAdder mesures = new LongAdder();
        LongAdder messages = new LongAdder();
        LongAdder octets = new LongAdder();
        try (SSLServerSocket serveur = (SSLServerSocket) serveurTls.getServerSocketFactory().createServerSocket(0);
             ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
            int port = serveur.getLocalPort();
            Thread accepteur = Thread.ofPlatform().daemon(true).start(() -> {
                try {
                    while (!serveur.isClosed()) {
                        SSLSocket s = (SSLSocket) serveur.accept();
                        ex.submit(() -> lire(s, mesures));
                    }
                } catch (Exception fin) { /* socket fermée */ }
            });
            // Poignées de main avant de mesurer : on compare les messages, pas l'ouverture des connexions.
            List<SSLSocket> sockets = new ArrayList<>();
            for (int p = 0; p < patients; p++) {
                SSLSocket s = (SSLSocket) clientTls.getSocketFactory().createSocket("localhost", port);
                s.startHandshake();
                sockets.add(s);
            }
            long attendu = mesuresAttendues(patients, secondes);
            long cpu0 = cpu();
            List<Future<?>> fs = new ArrayList<>();
            for (int p = 0; p < patients; p++) {
                SSLSocket s = sockets.get(p);
                int patient = p;
                fs.add(ex.submit(() -> {
                    ecrire(s, mode, patient, secondes, messages, octets);
                    return null;
                }));
            }
            for (Future<?> f : fs) f.get();
            while (mesures.sum() < attendu) Thread.sleep(1);
            long cpuNanos = cpu() - cpu0;
            for (SSLSocket s : sockets) s.close();
            serveur.close();
            accepteur.join(1000);
            return new long[]{mesures.sum(), messages.sum(), octets.sum(), cpuNanos};
        }
    }

    static long mesuresAttendues(int patients, int secondes) {
        long n = 0;
        for (int t = 0; t < secondes; t++) for (Parametre p : PARAMETRES) if (t % p.periodeS() == 0) n++;
        return n * patients;
    }

    private static void ecrire(SSLSocket s, String mode, int patient, int secondes,
                               LongAdder messages, LongAdder octets) throws Exception {
        BufferedWriter w = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
        String app = "APP-" + (100 + patient), pat = String.format("PAT-%04d", patient), ch = Integer.toString(100 + patient);
        long t0 = 1_766_080_000_000L;
        StringBuilder sb = new StringBuilder(256);
        for (int t = 0; t < secondes; t++) {
            String horodatage = Long.toString(t0 + t * 1000L);
            if (mode.equals("ligne")) {
                for (Parametre p : PARAMETRES) {
                    if (t % p.periodeS() != 0) continue;
                    sb.setLength(0);
                    sb.append("MESURE|v1|").append(app).append('|').append(pat).append('|').append(ch).append('|')
                            .append(p.nom()).append('|').append(String.format(Locale.ROOT, "%.2f", p.valeur()))
                            .append('|').append(horodatage).append('\n');
                    envoyer(w, sb, messages, octets);
                }
            } else {
                sb.setLength(0);
                sb.append("MESURES|v1|").append(app).append('|').append(pat).append('|').append(ch).append('|')
                        .append(horodatage).append('|');
                boolean premier = true;
                for (Parametre p : PARAMETRES) {
                    if (t % p.periodeS() != 0) continue;
                    if (!premier) sb.append(';');
                    sb.append(p.nom()).append('=').append(String.format(Locale.ROOT, "%.2f", p.valeur()));
                    premier = false;
                }
                sb.append('\n');
                envoyer(w, sb, messages, octets);
            }
            // Un appareil réel envoie chaque message dès qu'il est prêt : on vide le tampon à chaque seconde simulée.
            w.flush();
        }
        w.flush();
    }

    private static void envoyer(BufferedWriter w, StringBuilder sb, LongAdder messages, LongAdder octets) throws Exception {
        w.append(sb);
        messages.increment();
        octets.add(sb.length());
    }

    /** Côté serveur : découpe chaque message et convertit chaque valeur, comme le ferait le décodeur. */
    private static void lire(SSLSocket s, LongAdder mesures) {
        try (s; BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))) {
            String ligne;
            while ((ligne = r.readLine()) != null) {
                String[] champs = ligne.split("\\|", -1);
                if (champs[0].equals("MESURE")) {
                    Double.parseDouble(champs[6]);
                    Long.parseLong(champs[7]);
                    mesures.increment();
                } else {
                    Long.parseLong(champs[5]);
                    for (String paire : champs[6].split(";")) {
                        Double.parseDouble(paire.substring(paire.indexOf('=') + 1));
                        mesures.increment();
                    }
                }
            }
        } catch (Exception fin) { /* connexion fermée */ }
    }

    private static long cpu() {
        return ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime();
    }
}
