package com.medmon.web;

import com.medmon.persistance.memoire.MemoireRevocations;
import com.medmon.persistance.memoire.MemoireTraces;
import com.medmon.reception.ContexteTls;
import com.medmon.reception.RegistreRevocations;
import com.medmon.reception.ServeurReception;
import com.medmon.securite.Authentification;
import com.medmon.securite.Droit;
import com.medmon.securite.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Ce que chaque rôle peut faire, vérifié par de vraies requêtes HTTPS (ADR 0019). */
class RolesTest {
    private static final char[] MDP = "secret-test".toCharArray();
    private static final String[] CLINIQUE = {"/api/alertes/actives", "/api/alertes/recentes", "/api/sejours", "/api/dernieres",
            "/api/recentes", "/api/historique?patient=PAT-001", "/api/tendance?patient=PAT-001", "/api/sejours/termines",
            "/api/sejours/bilan?sejour=X", "/api/liaison?patient=X", "/api/alertes/contexte?id=1", "/api/acquittements", "/api/seuils", "/api/seuils/service", "/events"};

    @TempDir
    Path dossier;
    private ServeurWeb serveur;
    private ServeurReception reception;
    private HttpClient client;
    private MemoireTraces traces;

    @BeforeEach
    void demarrer() throws Exception {
        Path ks = dossier.resolve("test.p12");
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "test", "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "2", "-dname", "CN=localhost",
                "-ext", "SAN=dns:localhost", "-storetype", "PKCS12", "-keystore", ks.toString(), "-storepass", new String(MDP))
                .redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0);

        Path comptes = dossier.resolve("comptes.properties");
        for (Role r : Role.values()) Authentification.ajouterCompte(comptes, r.name().toLowerCase(), r, "mot-de-passe".toCharArray());
        var alertes = new DemoWeb.AlertesMemoire();
        traces = new MemoireTraces(alertes);
        serveur = new ServeurWeb(0, ContexteTls.serveur(ks, MDP), new DemoWeb.MesuresMemoire(), alertes);
        reception = new ServeurReception(0, ContexteTls.serveur(ks, MDP), m -> { });
        var revocations = new RegistreRevocations(new MemoireRevocations());
        reception.definirRevocations(revocations);
        serveur.definirTraces(traces);
        serveur.exigerConnexion(Authentification.depuisFichier(comptes, Duration.ofHours(1)));
        serveur.activerAdministration(reception, revocations);
        serveur.demarrer();
        client = HttpClient.newBuilder().sslContext(ContexteTls.client(ks, MDP)).connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void arreter() {
        if (serveur != null) serveur.close();
        if (reception != null) reception.close();
        if (client != null) client.close();
    }

    private HttpRequest.Builder requete(String chemin, String cookie) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("https://localhost:" + serveur.port() + chemin)).timeout(Duration.ofSeconds(10));
        return cookie == null ? b : b.header("Cookie", cookie);
    }

    private HttpResponse<String> get(String chemin, String cookie) throws Exception {
        if (chemin.equals("/events")) {   // flux sans fin : seul le code compte
            var r = client.send(requete(chemin, cookie).build(), HttpResponse.BodyHandlers.ofInputStream());
            r.body().close();
            return client.send(requete(chemin, cookie).HEAD().build(), HttpResponse.BodyHandlers.ofString());
        }
        return client.send(requete(chemin, cookie).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> poster(String chemin, String cookie, String champs) throws Exception {
        return client.send(requete(chemin, cookie).header("X-Medmon-Action", "1")
                .POST(HttpRequest.BodyPublishers.ofString(champs)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private String connecter(String id, String mdp) throws Exception {
        var r = poster("/api/connexion", null, "identifiant=" + id + "&motdepasse=" + mdp);
        return r.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
    }

    private String connecter(Role r) throws Exception { return connecter(r.name().toLowerCase(), "mot-de-passe"); }

    @Test
    void lesSoignantsVoientLesPatientsMaisNAdministrentPas() throws Exception {
        for (Role r : new Role[]{Role.INFIRMIER, Role.MEDECIN}) {
            String c = connecter(r);
            for (String chemin : CLINIQUE) assertNotEquals(403, get(chemin, c).statusCode(), r + " " + chemin);
            assertNotEquals(403, poster("/api/alertes/acquitter", c, "id=1").statusCode());
            for (String chemin : new String[]{"/api/audit", "/api/admin/comptes", "/api/admin/appareils"}) {
                assertEquals(403, get(chemin, c).statusCode(), r + " " + chemin);
            }
            assertEquals(403, poster("/api/admin/comptes/enregistrer", c, "identifiant=moi&role=ADMIN").statusCode());
            assertEquals(403, poster("/api/admin/appareils/revoquer", c, "appareil=APP-101").statusCode());
            assertEquals("/", get("/admin.html", c).headers().firstValue("Location").orElseThrow());
        }
        assertEquals("ACCES_REFUSE", traces.audit(1).get(0).action(), "les refus sont tracés");
    }

    /** Fin des 12 h (ici 4 s) : le flux continue, les actions demandent un mot de passe (ADR 0039). */
    @Test
    @Timeout(30)
    void laFinDeSessionNEteintPasLEcranDeSurveillance() throws Exception {
        serveur.exigerConnexion(Authentification.depuisFichier(dossier.resolve("comptes.properties"), Duration.ofSeconds(4)));
        String sansEcran = connecter(Role.MEDECIN), admin = connecter(Role.ADMIN), ecran = connecter(Role.MEDECIN);
        try (var flux = client.send(requete("/events", ecran).build(), HttpResponse.BodyHandlers.ofInputStream()).body()) {
            assertTrue(flux.read() >= 0);
            long fin = System.nanoTime() + Duration.ofMillis(4_500).toNanos();
            while (System.nanoTime() < fin) {
                serveur.verifierSessions();   // chaque seconde dans le poste
                Thread.sleep(100);
            }
            assertEquals(401, get("/api/seuils", sansEcran).statusCode(), "aucun écran ouvert : session fermée");
            assertEquals(401, get("/api/audit", admin).statusCode());

            assertEquals(200, get("/api/alertes/actives", ecran).statusCode(), "l'écran relit les alertes");
            assertTrue(get("/api/session", ecran).body().endsWith("\"droits\":[\"CONSULTER\"],\"ecranSeul\":true}"));
            for (var r : java.util.List.of(poster("/api/alertes/acquitter", ecran, "id=1"),
                    poster("/api/seuils/patient", ecran, "patient=PAT-001"), get("/api/export/bilan?sejour=X", ecran))) {
                assertEquals(401, r.statusCode());
                assertTrue(r.body().contains("\"ecranSeul\":true"), r.body());
            }
            assertEquals(403, get("/api/audit", ecran).statusCode(), "ce droit n'est pas celui d'un médecin");

            // Reconnexion depuis l'écran : nouvelle session entière, l'ancienne est fermée tout de suite.
            var r = poster("/api/connexion", ecran, "identifiant=medecin&motdepasse=mot-de-passe");
            String nouvelle = r.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
            assertTrue(get("/api/session", nouvelle).body().endsWith("\"ecranSeul\":false}"));
            assertEquals(401, get("/api/seuils", ecran).statusCode());
        }
    }

    /** Corps d'un POST refusé arrivé après les en-têtes : la requête suivante de la même connexion restait sans réponse. */
    @Test
    void unRefusNeBloquePasLaRequeteSuivante() throws Exception {
        String cookie = connecter(Role.INFIRMIER);
        String entetes = " HTTP/1.1\r\nHost: localhost:" + serveur.port() + "\r\nCookie: " + cookie + "\r\n";
        try (var s = ContexteTls.client(dossier.resolve("test.p12"), MDP).getSocketFactory().createSocket("localhost", serveur.port())) {
            var sortie = s.getOutputStream();
            var entree = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(),
                    java.nio.charset.StandardCharsets.ISO_8859_1));   // un caractère = un octet
            for (int i = 0; i < 3; i++) {
                sortie.write(("POST /api/admin/appareils/revoquer" + entetes + "Content-Length: 16\r\n\r\n").getBytes());
                sortie.flush();
                s.setSoTimeout(300);
                assertThrows(java.net.SocketTimeoutException.class, entree::read, "le refus attend la fin du corps");
                s.setSoTimeout(5000);
                sortie.write("appareil=APP-101".getBytes());
                sortie.flush();
                assertEquals("HTTP/1.1 403 Forbidden", statut(entree));
                sortie.write(("GET /api/seuils" + entetes + "\r\n").getBytes());
                sortie.flush();
                assertEquals("HTTP/1.1 200 OK", statut(entree));
            }
        }
    }

    /** Lit une réponse entière et rend sa première ligne. */
    private static String statut(java.io.BufferedReader entree) throws Exception {
        String premiere = entree.readLine();
        int taille = 0;
        for (String l; !(l = entree.readLine()).isEmpty(); ) {
            if (l.toLowerCase().startsWith("content-length:")) taille = Integer.parseInt(l.substring(15).strip());
        }
        for (int i = 0; i < taille; i++) entree.read();
        return premiere;
    }

    @Test
    void seulLeMedecinExporteEtChaqueExportEstTrace() throws Exception {
        var sejour = new com.medmon.patients.Sejour("S1-1", new com.medmon.patients.Patient("800000001", "Martin", "Anne", "F",
                java.time.LocalDate.of(1950, 3, 2), "", "A+", 165, 60, "", "", "", "", "", "", "", "", "", "", ""),
                "USC", "104", "A", "APP-104", "BPCO", "BPCO", "Dr Roux", "Urgences", java.time.Instant.now().minusSeconds(60),
                null, null, null);
        serveur.definirInterop(new com.medmon.interop.ServiceInterop(() -> java.util.List.of(sejour),
                ipp -> java.util.Optional.of(sejour).filter(s -> s.patient().ipp().equals(ipp)), s -> java.util.Map.of(),
                new DemoWeb.MesuresMemoire(), java.util.List::of, java.time.Clock.systemUTC()));
        String medecin = connecter(Role.MEDECIN);
        for (Role r : new Role[]{Role.INFIRMIER, Role.ADMIN}) {
            String c = connecter(r);
            assertEquals(403, get("/fhir/Patient/800000001", c).statusCode(), r.name());
            assertEquals(403, get("/hl7/oru?patient=800000001", c).statusCode(), r.name());
        }
        assertEquals(401, get("/fhir/Patient", null).statusCode());

        var fhir = get("/fhir/Patient/800000001", medecin);
        assertEquals(200, fhir.statusCode());
        assertTrue(fhir.headers().firstValue("Content-Type").orElseThrow().startsWith("application/fhir+json"));
        assertEquals("EXPORT_FHIR", traces.audit(1).get(0).action());
        assertEquals("medecin", traces.audit(1).get(0).utilisateur());
        assertTrue(traces.audit(1).get(0).detail().contains("800000001"));
        assertEquals(400, get("/fhir/Observation?patient=800000001&date=ge2020-01-01&date=le2020-02-01", medecin).statusCode(),
                "les deux bornes de date sont lues");
        assertEquals(200, get("/hl7/oru?patient=800000001", medecin).statusCode());
        assertEquals("EXPORT_HL7", traces.audit(1).get(0).action());
    }

    @Test
    void seulLeMedecinRegleLesSeuilsEtChaqueReglageEstTrace() throws Exception {
        var config = com.medmon.config.Configuration.charger(null);
        var base = new com.medmon.persistance.memoire.MemoireFabrique();
        var moteur = new com.medmon.traitement.MoteurAlertes(config.seuils(), config.reglesAlerte());
        var registre = new com.medmon.admissions.RegistreSejours(base.sejours(), base.reglagesSeuils(), moteur,
                new com.medmon.traitement.PipelineTraitement(moteur, base.mesures(), base.alertes(), serveur.diffuseur()),
                null, null, java.time.Clock.systemUTC());
        serveur.definirRegistre(registre);
        registre.admettre(new com.medmon.patients.Sejour("S1-1", new com.medmon.patients.Patient("800000001", "Martin", "Anne", "F",
                java.time.LocalDate.of(1950, 3, 2), "", "A+", 165, 60, "", "", "", "", "", "", "", "", "", "", ""),
                "USC", "104", "A", "APP-104", "AUTRE", "Autre", "Dr Roux", "Urgences", java.time.Instant.now().minusSeconds(60),
                null, null, null));
        String route = "/api/seuils/patient", fc = "patient=800000001&type=FREQUENCE_CARDIAQUE";
        String valable = fc + "&min=50&max=110,5&critiqueMin=40&critiqueMax=150";
        for (Role r : new Role[]{Role.INFIRMIER, Role.ADMIN}) {
            assertEquals(403, poster(route, connecter(r), valable).statusCode(), r.name());
        }
        String medecin = connecter(Role.MEDECIN);
        assertEquals(200, poster(route, medecin, valable).statusCode());
        var seuil = moteur.seuilsPour("800000001").get(com.medmon.modele.TypeParametre.FREQUENCE_CARDIAQUE);
        assertEquals(110.5, seuil.max());
        var trace = traces.audit(1).get(0);
        assertEquals("REGLAGE_SEUIL", trace.action());
        assertEquals("medecin", trace.utilisateur());
        assertEquals("séjour S1-1, Fréquence cardiaque 50 à 110,5 bpm, critique sous 40 et au-dessus de 150", trace.detail());

        for (String refuse : new String[]{fc + "&min=110&max=50", fc + "&min=50&max=110", fc + "&min=abc&max=110",
                "patient=800000001&type=POULS&min=1&max=2", "patient=X&type=FREQUENCE_CARDIAQUE&min=50&max=110&critiqueMin=40&critiqueMax=150"}) {
            var r = poster(route, medecin, refuse);
            assertEquals(400, r.statusCode(), refuse);
            assertTrue(r.body().contains("erreur"), r.body());
        }
        assertEquals(200, poster(route, medecin, fc + "&retablir=1").statusCode());
        assertEquals(100, moteur.seuilsPour("800000001").get(com.medmon.modele.TypeParametre.FREQUENCE_CARDIAQUE).max());

        // Tout le service (ADR 0027) : même droit, essai sans effet, puis réglage tracé.
        String service = "/api/seuils/service", essai = "type=FREQUENCE_CARDIAQUE&min=60&max=110&critiqueMin=40&critiqueMax=150";
        for (Role r : new Role[]{Role.INFIRMIER, Role.ADMIN}) {
            assertEquals(403, get(service + "/effet?" + essai, connecter(r)).statusCode(), r.name());
            assertEquals(403, poster(service + "/regler", connecter(r), essai).statusCode(), r.name());
        }
        assertEquals("{\"patients\":1,\"touches\":1,\"parMaladie\":0,\"parReglage\":0,\"horsPlageAvant\":0,\"horsPlageApres\":0}",
                get(service + "/effet?" + essai, medecin).body());
        assertEquals(400, get(service + "/effet?type=FREQUENCE_CARDIAQUE&min=60&max=110", medecin).statusCode());
        assertEquals(400, poster(service + "/regler", medecin, "type=POULS&min=1&max=2").statusCode());
        assertEquals(405, get(service + "/regler", medecin).statusCode());
        assertEquals(200, poster(service + "/regler", medecin, essai).statusCode());
        assertEquals(110, moteur.seuilsPour("800000001").get(com.medmon.modele.TypeParametre.FREQUENCE_CARDIAQUE).max());
        assertEquals("tout le service, Fréquence cardiaque 60 à 110 bpm, critique sous 40 et au-dessus de 150", traces.audit(1).get(0).detail());
        assertTrue(get(service, connecter(Role.INFIRMIER)).body().contains("\"par\":\"medecin\""));

        var sansEntete = client.send(requete(route, medecin).POST(HttpRequest.BodyPublishers.ofString(valable)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(403, sansEntete.statusCode(), "protection CSRF");
    }

    @Test
    void acquitterArreteLEscalade() throws Exception {
        var acquittees = new java.util.concurrent.CopyOnWriteArrayList<Long>();
        serveur.definirEscalade(() -> "[{\"niveau\":1}]", acquittees::add);
        String c = connecter(Role.INFIRMIER);
        assertEquals("[{\"niveau\":1}]", get("/api/escalades", c).body());
        assertEquals(403, get("/api/escalades", connecter(Role.ADMIN)).statusCode());
        assertEquals(409, poster("/api/alertes/acquitter", c, "id=999").statusCode());
        assertTrue(acquittees.isEmpty(), "un acquittement refusé n'arrête rien");
    }

    @Test
    void lAdministrateurNeVoitAucunPatient() throws Exception {
        String c = connecter(Role.ADMIN);
        for (String chemin : CLINIQUE) assertEquals(403, get(chemin, c).statusCode(), chemin);
        assertEquals(403, poster("/api/alertes/acquitter", c, "id=1").statusCode());
        assertEquals("/admin.html", get("/", c).headers().firstValue("Location").orElseThrow());
        assertEquals(200, get("/admin.html", c).statusCode());
        traces.noter(new com.medmon.modele.EntreeAudit(java.time.Instant.now(), "SIH", "ADMISSION", "séjour S-1, chambre 104, BPCO", null));
        String audit = get("/api/audit", c).body();
        assertTrue(audit.contains("séjour S-1") && !audit.contains("BPCO"), audit);
    }

    @Test
    void laSessionDitLeRoleEtLesDroits() throws Exception {
        assertEquals("{\"identifiant\":\"medecin\",\"role\":\"MEDECIN\",\"droits\":[\"CONSULTER\",\"ACQUITTER\",\"LIBERER_LIT\",\"REGLER_SEUILS\",\"EXPORTER\"],\"ecranSeul\":false}",
                get("/api/session", connecter(Role.MEDECIN)).body());
        assertFalse(Role.INFIRMIER.peut(Droit.EXPORTER));
        assertEquals(401, get("/api/session", null).statusCode());
    }

    @Test
    void gestionDesComptesDepuisLaPage() throws Exception {
        String admin = connecter(Role.ADMIN);
        var r = poster("/api/admin/comptes/enregistrer", admin, "identifiant=omar&role=INFIRMIER");
        assertEquals(200, r.statusCode(), r.body());
        String mdp = r.body().replaceAll(".*\"motDePasse\":\"([^\"]+)\".*", "$1");
        String omar = connecter("omar", mdp);
        assertEquals(200, get("/api/sejours", omar).statusCode());
        assertFalse(get("/api/admin/comptes", admin).body().contains("pbkdf2"), "les empreintes ne sortent pas");

        assertEquals(200, poster("/api/admin/comptes/supprimer", admin, "identifiant=omar").statusCode());
        assertEquals(401, get("/api/sejours", omar).statusCode());

        assertEquals(400, poster("/api/admin/comptes/supprimer", admin, "identifiant=admin").statusCode(), "son propre compte");
        assertEquals(400, poster("/api/admin/comptes/enregistrer", admin, "identifiant=admin&role=MEDECIN").statusCode());
        assertEquals(400, poster("/api/admin/comptes/enregistrer", admin, "identifiant=x&role=PATRON").statusCode());
        var sansEntete = client.send(requete("/api/admin/comptes/supprimer", admin)
                .POST(HttpRequest.BodyPublishers.ofString("identifiant=medecin")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, sansEntete.statusCode(), "protection CSRF");
        assertTrue(traces.audit(10).stream().noneMatch(e -> String.valueOf(e.detail()).contains(mdp)), "pas de mot de passe au journal");
    }

    @Test
    void revocationDepuisLaPage() throws Exception {
        String admin = connecter(Role.ADMIN);
        assertEquals(200, poster("/api/admin/appareils/revoquer", admin, "appareil=APP-104&motif=perdu").statusCode());
        assertEquals(400, poster("/api/admin/appareils/revoquer", admin, "appareil=APP-104").statusCode(), "déjà révoqué");
        assertEquals(400, poster("/api/admin/appareils/revoquer", admin, "appareil=%3Cb%3E").statusCode());
        assertTrue(get("/api/admin/appareils", admin).body().contains("\"motif\":\"perdu\""));
        assertEquals(200, poster("/api/admin/appareils/retablir", admin, "appareil=APP-104&serie=*").statusCode());
        assertEquals("APPAREIL_RETABLI", traces.audit(1).get(0).action());
    }

    @Test
    @Timeout(20)
    void unCompteSupprimePerdAussiSonFluxTempsReel() throws Exception {
        String medecin = connecter(Role.MEDECIN), admin = connecter(Role.ADMIN);
        var flux = client.send(requete("/events", medecin).build(), HttpResponse.BodyHandlers.ofInputStream());
        while (serveur.diffuseur().nombreClients() == 0) Thread.sleep(10);
        serveur.verifierSessions();
        assertEquals(1, serveur.diffuseur().nombreClients(), "session valable : le flux continue");
        poster("/api/admin/comptes/supprimer", admin, "identifiant=medecin");
        while (serveur.diffuseur().nombreClients() > 0) Thread.sleep(10);
        flux.body().close();
    }

    @Test
    void santeEnPanneRepond503() throws Exception {
        serveur.definirEtatSante(() -> "{\"statut\":\"PANNE\"}");
        assertEquals(503, get("/api/sante", null).statusCode());
        serveur.definirEtatSante(() -> "{\"statut\":\"DEGRADE\"}");
        assertEquals(200, get("/api/sante", null).statusCode());
    }

    @Test
    @Timeout(20)
    void lesCourbesSuiventLaSessionCommeLeFluxPrincipal() throws Exception {
        String infirmier = connecter(Role.INFIRMIER), admin = connecter(Role.ADMIN);
        assertEquals(404, get("/api/ondes?patient=800000001", infirmier).statusCode(), "aucune courbe branchée");
        FluxOndes ondes = new FluxOndes(15, 5);
        serveur.definirOndes(ondes);
        assertEquals(401, get("/api/ondes?patient=800000001", null).statusCode());
        assertEquals(403, get("/api/ondes?patient=800000001", admin).statusCode());
        assertEquals(400, get("/api/ondes?patient=%3Cb%3E", infirmier).statusCode());

        var flux = client.send(requete("/api/ondes?patient=800000001", infirmier).build(), HttpResponse.BodyHandlers.ofInputStream());
        while (ondes.ecrans() == 0) Thread.sleep(10);
        serveur.verifierSessions();
        assertEquals(1, ondes.ecrans(), "session valable : le flux continue");
        poster("/api/admin/comptes/supprimer", admin, "identifiant=infirmier");
        while (ondes.ecrans() > 0) Thread.sleep(10);
        flux.body().close();
    }

    @Test
    void leBilanPdfEstReserveAuMedecinEtTrace() throws Exception {
        var sejour = new com.medmon.patients.Sejour("S1-1", new com.medmon.patients.Patient("800000001", "Martin", "Anne", "F",
                java.time.LocalDate.of(1950, 3, 2), "", "A+", 165, 60, "", "", "", "", "", "", "", "", "", "", ""),
                "USC", "104", "A", "APP-104", "BPCO", "BPCO", "Dr Roux", "Urgences", java.time.Instant.now().minusSeconds(60),
                null, null, null);
        var depot = new com.medmon.persistance.memoire.MemoireFabrique().sejours();
        depot.enregistrer(sejour);
        serveur.definirDepotSejours(depot);
        String url = "/api/export/bilan?sejour=S1-1&fuseau=Europe%2FParis", medecin = connecter(Role.MEDECIN);
        assertEquals(401, get(url, null).statusCode());
        for (Role r : new Role[]{Role.INFIRMIER, Role.ADMIN}) assertEquals(403, get(url, connecter(r)).statusCode(), r.name());
        assertEquals(404, get("/api/export/bilan?sejour=INCONNU", medecin).statusCode());

        var pdf = get(url, medecin);
        assertEquals(200, pdf.statusCode());
        assertEquals("application/pdf", pdf.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("attachment; filename=\"bilan-S1-1.pdf\"", pdf.headers().firstValue("Content-Disposition").orElseThrow());
        assertTrue(pdf.body().startsWith("%PDF-1.4") && pdf.body().contains("MARTIN Anne"));
        assertEquals("EXPORT_PDF", traces.audit(1).get(0).action());
        assertEquals("medecin", traces.audit(1).get(0).utilisateur());
        assertTrue(traces.audit(1).get(0).detail().contains("800000001"));
        assertEquals(200, get("/api/export/bilan?sejour=S1-1&fuseau=Mars", medecin).statusCode(), "fuseau inconnu : celui du poste");
    }
}
