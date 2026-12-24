package com.medmon.recette;

import com.medmon.app.PosteSurveillance;
import com.medmon.config.Configuration;
import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.modele.NiveauAlerte;
import com.medmon.modele.TypeParametre;
import com.medmon.patients.CodecAdmission;
import com.medmon.patients.GenerateurPatients;
import com.medmon.patients.Pathologie;
import com.medmon.patients.Sejour;
import com.medmon.protocole.CodecMessage;
import com.medmon.reception.ContexteTls;
import com.medmon.securite.Authentification;
import com.medmon.securite.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Recette DEV-01 à DEV-10 des consignes du projet (docs/recette.md). Le vrai poste est lancé ; les moniteurs et le SIH
 * lui parlent par de vraies connexions TLS mutuelles, et les résultats sont lus par l'API HTTPS et en base (SQLite).
 */
class RecetteDevTest {
    private static final char[] MDP = "changeit".toCharArray();
    private static final TypeParametre FC = TypeParametre.FREQUENCE_CARDIAQUE;

    @TempDir
    static Path certs;
    @TempDir
    Path dossier;

    private PosteSurveillance poste;
    private HttpClient client;
    private final List<SSLSocket> sockets = new ArrayList<>();
    private final GenerateurPatients generateur = new GenerateurPatients(2027);

    @BeforeAll
    static void genererCertificats() throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", "scripts/generer-certificat.sh", "3").redirectErrorStream(true);
        pb.environment().put("MEDMON_CERTS_DIR", certs.toString());
        pb.environment().put("PATH", Path.of(System.getProperty("java.home"), "bin") + ":" + System.getenv("PATH"));
        Process p = pb.start();
        String sortie = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(120, TimeUnit.SECONDS) && p.exitValue() == 0, sortie);
    }

    @BeforeEach
    void preparer() throws Exception {
        for (Role r : Role.values()) {
            Authentification.ajouterCompte(dossier.resolve("comptes.properties"), r.name().toLowerCase(), r, "mot-de-passe".toCharArray());
        }
        demarrerPoste();
    }

    private void demarrerPoste() throws Exception {
        Path conf = dossier.resolve("recette.properties");
        Files.writeString(conf, String.join("\n",
                "web.port=0", "reception.port=0", "db.type=sqlite", "db.url=jdbc:sqlite:" + dossier.resolve("recette.db"),
                "db.chiffrement.fichierCle=" + dossier.resolve("cle.key"), "web.comptes=" + dossier.resolve("comptes.properties"),
                "tls.keystore=" + certs.resolve("serveur.p12"), "tls.truststore=" + certs.resolve("autorite.p12"),
                "alertes.delaiConfirmationMs=2000", "alertes.delaiConfirmationCritiqueMs=1000", "alertes.delaiPerteSignalMs=2000"));
        poste = new PosteSurveillance(Configuration.charger(conf));
        poste.demarrer();
        client = HttpClient.newBuilder().sslContext(ContexteTls.client(certs.resolve("autorite.p12"), MDP))
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void arreter() throws Exception {
        for (SSLSocket s : sockets) try { s.close(); } catch (IOException ignoree) { /* déjà fermée */ }
        if (client != null) client.close();
        if (poste != null) poste.close();
    }

    // ------------------------------------------------------------------ outils

    private SSLSocket connecter(String certificat) throws IOException {
        var ctx = ContexteTls.client(certs.resolve("autorite.p12"), MDP, certs.resolve("appareils").resolve(certificat + ".p12"), MDP);
        SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket("localhost", poste.portReception());
        s.startHandshake();
        sockets.add(s);
        return s;
    }

    private static void envoyer(SSLSocket s, String ligne) throws IOException {
        s.getOutputStream().write((ligne + "\n").getBytes(StandardCharsets.UTF_8));
        s.getOutputStream().flush();
    }

    private static Mesure mesure(Sejour s, double valeur, Instant quand) {
        return new Mesure(s.appareilId(), s.patient().ipp(), s.chambre(), FC, valeur, Instant.ofEpochMilli(quand.toEpochMilli()));
    }

    private static void envoyer(SSLSocket s, Mesure m) throws IOException { envoyer(s, CodecMessage.encoder(m)); }

    private Sejour sejour(String id, String unite, String chambre, String appareil) {
        var ad = generateur.suivante(LocalDate.now());
        return new Sejour(id, ad.patient(), unite, chambre, "A", appareil, Pathologie.AUTRE.name(), ad.motif(), ad.medecin(),
                ad.modeEntree(), Instant.now().minusSeconds(3600), Instant.now().plusSeconds(86_400), null, null);
    }

    /** Admission par le SIH, comme en service ; rend la main quand le poste l'a appliquée. */
    private void admettre(SSLSocket sih, Sejour s) throws Exception {
        envoyer(sih, CodecAdmission.admission(s));
        attendre("admission de " + s.id(), () -> poste.registre().sejourDe(s.patient().ipp())
                .filter(x -> x.chambre().equals(s.chambre()) && x.unite().equals(s.unite())).isPresent());
    }

    private static void attendre(String quoi, BooleanSupplier condition) throws InterruptedException {
        long fin = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < fin, "pas arrivé à temps : " + quoi);
            Thread.sleep(20);
        }
    }

    private List<Double> historique(Sejour s) {
        return poste.repositories().mesures().historique(s.patient().ipp(), FC, Instant.now().minusSeconds(600),
                Instant.now().plusSeconds(60)).stream().map(Mesure::valeur).toList();
    }

    private void attendreEcrites(Sejour s, int nombre) throws InterruptedException {
        attendre(nombre + " mesures en base", () -> historique(s).size() >= nombre);
    }

    private List<Alerte> alertes(Sejour s, boolean technique) {
        return poste.repositories().alertes().actives().stream()
                .filter(a -> a.patientId().equals(s.patient().ipp()) && a.niveau().estTechnique() == technique).toList();
    }

    private String session(String compte) throws Exception {
        var r = client.send(HttpRequest.newBuilder(uri("/api/connexion")).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("identifiant=" + compte + "&motdepasse=mot-de-passe")).build(),
                HttpResponse.BodyHandlers.ofString());
        return r.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
    }

    private URI uri(String chemin) { return URI.create("https://localhost:" + poste.portWeb() + chemin); }

    private HttpResponse<String> lire(String chemin, String cookie) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(chemin)).header("Cookie", cookie).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Valeur « actuelle » du patient telle qu'un écran la reçoit à l'ouverture. */
    private String derniere(Sejour s) throws Exception {
        String json = lire("/api/dernieres", session("infirmier")).body();
        int i = json.indexOf("\"patientId\":\"" + s.patient().ipp() + "\"");
        return i < 0 ? "" : json.substring(json.lastIndexOf('{', i), json.indexOf('}', i) + 1);
    }

    /** Une valeur anormale tenue assez longtemps pour lever une alerte (horodatages successifs, envoyés d'un coup). */
    private void episode(SSLSocket m, Sejour s, double valeur) throws Exception {
        Instant t = Instant.now().minusSeconds(4);
        for (int i = 0; i < 4; i++) envoyer(m, mesure(s, valeur, t.plusSeconds(i)));
        attendre("alerte physiologique", () -> !alertes(s, false).isEmpty());
    }

    // ------------------------------------------------------------------ recette

    @Test
    void dev01_deuxMoniteursSimultanes() throws Exception {
        SSLSocket sih = connecter("SIH");
        Sejour a = sejour("S-A", "REA", "101", "APP-101"), b = sejour("S-B", "REA", "102", "APP-102");
        admettre(sih, a);
        admettre(sih, b);
        SSLSocket ma = connecter("APP-101"), mb = connecter("APP-102");
        Instant t = Instant.now().minusSeconds(10);
        Thread ta = Thread.ofVirtual().start(() -> emettre(ma, a, 70, t));
        Thread tb = Thread.ofVirtual().start(() -> emettre(mb, b, 90, t));
        ta.join();
        tb.join();
        attendreEcrites(a, 10);
        attendreEcrites(b, 10);
        assertEquals(java.util.Collections.nCopies(10, 70.0), historique(a));
        assertEquals(java.util.Collections.nCopies(10, 90.0), historique(b));
    }

    private static void emettre(SSLSocket m, Sejour s, double valeur, Instant t) {
        try {
            for (int i = 0; i < 10; i++) envoyer(m, mesure(s, valeur, t.plusSeconds(i)));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Test
    void dev02_appareilInconnu() throws Exception {
        SSLSocket sih = connecter("SIH");
        Sejour a = sejour("S-A", "REA", "101", "APP-101");
        admettre(sih, a);
        // APP-103 a un certificat valide, mais n'est branché à aucun patient : il ne peut pas parler pour celui du lit 101.
        SSLSocket intrus = connecter("APP-103");
        envoyer(intrus, new Mesure("APP-103", a.patient().ipp(), "101", FC, 180, Instant.now()));
        SSLSocket ma = connecter("APP-101");
        envoyer(ma, mesure(a, 75, Instant.now()));
        attendreEcrites(a, 1);
        attendre("refus compté", () -> poste.reception().incoherencesPatient() == 1);
        assertEquals(List.of(75.0), historique(a), "la mesure de l'intrus n'entre pas dans le dossier");
    }

    @Test
    void dev03_mesureTardiveEtDoublon() throws Exception {
        SSLSocket sih = connecter("SIH");
        Sejour a = sejour("S-A", "REA", "101", "APP-101");
        admettre(sih, a);
        SSLSocket ma = connecter("APP-101");
        Instant t = Instant.now();
        envoyer(ma, mesure(a, 80, t));
        envoyer(ma, mesure(a, 66, t.minusSeconds(10)));   // arrivée en retard
        envoyer(ma, mesure(a, 80, t));                    // la même, renvoyée
        envoyer(ma, mesure(a, 66, t.minusSeconds(10)));   // la tardive, renvoyée
        envoyer(ma, mesure(a, 81, t.plusSeconds(1)));
        attendre("dernière mesure écrite", () -> historique(a).contains(81.0));
        assertEquals(List.of(66.0, 80.0, 81.0), historique(a), "gardée à sa place, sans doublon");
        envoyer(ma, mesure(a, 60, t.minusSeconds(5)));
        attendre("mesure tardive écrite", () -> historique(a).contains(60.0));
        assertTrue(derniere(a).contains("\"valeur\":81"), "la valeur actuelle ne régresse pas : " + derniere(a));
    }

    @Test
    void dev04_capteurDeconnecte() throws Exception {
        SSLSocket sih = connecter("SIH");
        Sejour a = sejour("S-A", "REA", "101", "APP-101");
        admettre(sih, a);
        SSLSocket ma = connecter("APP-101");
        envoyer(ma, mesure(a, 75, Instant.now()));
        attendre("alerte technique", () -> !alertes(a, true).isEmpty());   // le moniteur reste connecté mais se tait
        assertEquals(NiveauAlerte.SIGNAL_PERDU, alertes(a, true).get(0).niveau());
        assertTrue(alertes(a, false).isEmpty(), "un capteur débranché n'est pas une alarme physiologique");
    }

    @Test
    void dev05_alarmeAcquitteeEncoreActive() throws Exception {
        SSLSocket sih = connecter("SIH");
        Sejour a = sejour("S-A", "REA", "101", "APP-101");
        admettre(sih, a);
        episode(connecter("APP-101"), a, 170);
        long id = alertes(a, false).get(0).id();
        String cookie = session("infirmier");
        var r = client.send(HttpRequest.newBuilder(uri("/api/alertes/acquitter")).header("Cookie", cookie)
                .header("Content-Type", "application/x-www-form-urlencoded").header("X-Medmon-Action", "1")
                .POST(HttpRequest.BodyPublishers.ofString("id=" + id)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(lire("/api/acquittements", cookie).body().contains("infirmier"));
        assertTrue(lire("/api/alertes/actives", cookie).body().contains("\"id\":" + id), "acquittée mais toujours active");
    }

    @Test
    void dev06_transfertPendantUneAlarme() throws Exception {
        SSLSocket sih = connecter("SIH");
        Sejour a = sejour("S-A", "REA", "101", "APP-101");
        admettre(sih, a);
        SSLSocket ancien = connecter("APP-101");
        episode(ancien, a, 170);
        int avant = historique(a).size();

        Sejour apres = a.vers("USC", "201", "A", "APP-102");
        admettre(sih, apres);
        // L'ancien moniteur parle encore pour ce patient : refusé, sinon deux appareils mélangeraient leurs mesures.
        envoyer(ancien, mesure(a, 45, Instant.now()));
        attendre("ancien moniteur refusé", () -> poste.reception().incoherencesPatient() == 1);
        envoyer(connecter("APP-102"), mesure(apres, 165, Instant.now()));
        attendreEcrites(a, avant + 1);

        assertFalse(historique(a).contains(45.0));
        assertTrue(historique(a).contains(170.0) && historique(a).contains(165.0), "l'historique suit le patient");
        assertEquals(1, alertes(a, false).size(), "l'alarme en cours survit au transfert");
        assertEquals("201", alertes(a, false).get(0).chambre(), "et s'affiche au nouveau lit");
        assertTrue(derniere(a).contains("\"chambre\":\"201\""));

        String parcours = lire("/api/sejours/mouvements?sejour=S-A", session("infirmier")).body();
        assertTrue(parcours.indexOf("\"REA\"") >= 0 && parcours.indexOf("\"USC\"") > parcours.indexOf("\"REA\""), parcours);
        assertTrue(lire("/api/audit", session("admin")).body().contains("TRANSFERT"));
    }

    @Test
    void dev07_perteReseauPuisReprise() throws Exception {
        SSLSocket sih = connecter("SIH");
        Sejour a = sejour("S-A", "REA", "101", "APP-101");
        admettre(sih, a);
        SSLSocket ma = connecter("APP-101");
        var numero = new com.medmon.protocole.NumeroMessage(Instant.now().toEpochMilli(), 41);
        envoyer(ma, CodecMessage.encoder(mesure(a, 75, Instant.now()), numero));
        attendreEcrites(a, 1);
        ma.close();
        attendre("flux marqué indisponible", () -> !alertes(a, true).isEmpty());
        envoyer(connecter("APP-101"), CodecMessage.encoder(mesure(a, 76, Instant.now()), numero.plus(8)));
        attendre("reprise", () -> alertes(a, true).isEmpty());
        attendreEcrites(a, 2);
        assertEquals(List.of(75.0, 76.0), historique(a));
        String liaison = lire("/api/liaison?patient=" + a.patient().ipp(), session("infirmier")).body();
        assertTrue(liaison.contains("\"recues\":2,\"perdues\":7"), "numéros 42 à 48 perdus pendant la coupure : " + liaison);
        assertTrue(lire("/api/moniteurs", session("infirmier")).body().contains("\"perdues\":7"));
        assertTrue(lire("/api/admin/appareils", session("admin")).body().contains("\"appareil\":\"APP-101\",\"perdues\":7"));
        assertTrue(poste.repositories().alertes().recentes(Instant.now().minusSeconds(60)).stream()
                .anyMatch(x -> x.niveau() == NiveauAlerte.SIGNAL_PERDU && x.fin() != null), "la coupure reste dans l'historique");
    }

    @Test
    void dev08_redemarrageDuServeur() throws Exception {
        SSLSocket sih = connecter("SIH");
        Sejour a = sejour("S-A", "REA", "101", "APP-101");
        admettre(sih, a);
        episode(connecter("APP-101"), a, 170);
        attendreEcrites(a, 4);
        List<Double> avant = historique(a);
        long id = alertes(a, false).get(0).id();

        client.close();
        poste.close();
        demarrerPoste();

        assertEquals(avant, historique(a));
        assertEquals(id, alertes(a, false).get(0).id());
        assertEquals("101", poste.registre().sejourDe(a.patient().ipp()).orElseThrow().chambre());
        assertEquals(a.patient(), poste.registre().sejourDe(a.patient().ipp()).orElseThrow().patient());
    }

    @Test
    void dev09_accesNonAutorise() throws Exception {
        assertEquals(403, lire("/api/audit", session("infirmier")).statusCode());
        assertEquals(403, lire("/api/sejours", session("admin")).statusCode(), "l'administrateur ne voit aucun patient");
        String audit = lire("/api/audit", session("admin")).body();
        assertTrue(audit.contains("ACCES_REFUSE") && audit.contains("infirmier"), audit);
    }

    /** Même suite de mesures sur deux patients neufs : mêmes alertes, aux mêmes instants relatifs. */
    @Test
    void dev10_rejeuIdentique() throws Exception {
        SSLSocket sih = connecter("SIH");
        double[] scenario = {72, 75, 130, 132, 135, 160, 162, 164, 90, 80, 78, 77, 76, 75, 74, 73};
        List<List<String>> passages = new ArrayList<>();
        for (int n = 1; n <= 2; n++) {
            Sejour s = sejour("S-" + n, "REA", "10" + n, "APP-10" + n);
            admettre(sih, s);
            SSLSocket m = connecter("APP-10" + n);
            Instant t = Instant.ofEpochMilli(Instant.now().minusSeconds(scenario.length).toEpochMilli());
            for (int i = 0; i < scenario.length; i++) envoyer(m, mesure(s, scenario[i], t.plusSeconds(i)));
            attendreEcrites(s, scenario.length);
            passages.add(poste.repositories().alertes().duPatient(s.patient().ipp(), t.minusSeconds(1), t.plusSeconds(60)).stream()
                    .filter(a -> !a.niveau().estTechnique())
                    .map(a -> a.niveau() + " " + a.gravite() + " +" + Duration.between(t, a.debut()).toMillis() + " ms → "
                            + (a.fin() == null ? "en cours" : "+" + Duration.between(t, a.fin()).toMillis() + " ms"))
                    .toList());
        }
        assertFalse(passages.get(0).isEmpty(), "le scénario doit lever au moins une alerte");
        assertEquals(passages.get(0), passages.get(1));
    }

    /** F-02 et F-04, de bout en bout : états d'un moniteur, lit occupé, libération par un soignant (ADR 0030, ADR 0031). */
    @Test
    void litOccupeEtEtatsDesMoniteurs() throws Exception {
        SSLSocket sih = connecter("SIH");
        Sejour a = sejour("SEJ-A", "USC", "101", "APP-101");
        admettre(sih, a);
        String infirmier = session("infirmier"), admin = session("admin");
        attendreMoniteur(infirmier, "APP-101", "ASSOCIE");
        SSLSocket m = connecter("APP-101");
        envoyer(m, mesure(a, 72, Instant.now()));
        attendreMoniteur(infirmier, "APP-101", "CONNECTE");
        attendreMoniteur(infirmier, "APP-101", "EN_PANNE");       // relié, plus de mesure depuis 2 s
        m.close();
        attendreMoniteur(infirmier, "APP-101", "DECONNECTE");

        Sejour b = sejour("SEJ-B", "USC", "101", "APP-101");
        envoyer(sih, CodecAdmission.admission(b));
        attendre("admission refusée", () -> poste.registre().enAttenteDeLit().size() == 1);
        assertTrue(poste.registre().sejourDe(a.patient().ipp()).isPresent());
        SSLSocket suivant = connecter("APP-101");
        envoyer(suivant, mesure(b, 80, Instant.now()));
        attendreMoniteur(infirmier, "APP-101", "CONNECTE");       // il marche, mais pour le patient en attente
        suivant.close();
        assertTrue(lire("/api/lits/refus", infirmier).body().contains("SEJ-B"));
        assertEquals(403, lire("/api/lits/refus", admin).statusCode());
        assertEquals(403, lire("/api/moniteurs", admin).statusCode());
        assertEquals(403, action(admin, "/api/lits/liberer", "sejour=SEJ-A").statusCode());
        assertEquals(409, action(infirmier, "/api/lits/liberer", "sejour=SEJ-B").statusCode());

        assertEquals(200, action(infirmier, "/api/lits/liberer", "sejour=SEJ-A").statusCode());
        assertEquals("[]", lire("/api/lits/refus", infirmier).body());
        assertTrue(poste.registre().sejourDe(b.patient().ipp()).isPresent());
        assertTrue(lire("/api/audit", admin).body().contains("LIT_LIBERE"));
        envoyer(sih, CodecAdmission.sortie("SEJ-B", com.medmon.patients.MotifSortie.RETOUR_DOMICILE, Instant.now()));
        attendreMoniteur(infirmier, "APP-101", "DISPONIBLE");
        assertFalse(lire("/api/moniteurs", infirmier).body().contains("\"SIH\""), "le SIH n'est pas un moniteur");
    }

    private HttpResponse<String> action(String cookie, String chemin, String champs) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(chemin)).header("Cookie", cookie).header("X-Medmon-Action", "1")
                .POST(HttpRequest.BodyPublishers.ofString(champs)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private void attendreMoniteur(String cookie, String appareil, String etat) throws Exception {
        attendre(appareil + " " + etat, () -> {
            try {
                return lire("/api/moniteurs", cookie).body().contains("\"appareil\":\"" + appareil + "\",\"etat\":\"" + etat + "\"");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }
}
