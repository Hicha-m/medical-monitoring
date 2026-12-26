package com.medmon.web;

import com.medmon.protocole.CodecMessage;
import com.medmon.securite.Authentification;
import com.medmon.securite.Droit;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsServer;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

import static com.medmon.web.Http.methodeLecture;
import static com.medmon.web.Http.parametres;
import static com.medmon.web.Http.repondreJson;

/**
 * Flux en direct vers les écrans (Server-Sent Events, ADR 0004) : une connexion gardée ouverte par écran.
 * <ul>
 *   <li>{@code GET /events} : mesures et alertes</li>
 *   <li>{@code GET /api/ondes?patient=...} : courbes ECG et pouls d'un patient en direct (ADR 0035)</li>
 * </ul>
 */
final class RoutesFlux {
    private final Acces acces;
    private final SourcesWeb sources;

    RoutesFlux(Acces acces, SourcesWeb sources) {
        this.acces = acces;
        this.sources = sources;
    }

    void installer(HttpsServer serveur) {
        serveur.createContext("/events", acces.protege(this::evenements));
        serveur.createContext("/api/ondes", acces.protege(this::ondes));
    }

    /** Flux temps réel ouverts et la session qui les a ouverts. */
    private final Map<DiffuseurSse.Client, String> fluxOuverts = new ConcurrentHashMap<>();

    private void evenements(HttpExchange ex) throws IOException {
        tenirFlux(ex, sources.diffuseur::inscrire, sources.diffuseur::retirer);
    }

    /** GET /api/ondes?patient=IPP : courbes ECG et pouls de ce patient en direct (événements « onde », ADR 0035). */
    private void ondes(HttpExchange ex) throws IOException {
        FluxOndes flux = sources.fluxOndes;
        String patient = parametres(ex.getRequestURI().getRawQuery()).get("patient");
        if (flux == null || patient == null || !CodecMessage.IDENTIFIANT.matcher(patient).matches()) {
            repondreJson(ex, flux == null ? 404 : 400, Json.erreur(flux == null ? "courbes indisponibles" : "'patient' manquant ou invalide"));
            return;
        }
        tenirFlux(ex, sortie -> flux.inscrire(patient, sortie), client -> flux.retirer(patient, client));
    }

    /** Ouvre un flux d'événements et le garde ouvert jusqu'au départ de l'écran ou à la fin de sa session. */
    private void tenirFlux(HttpExchange ex, Function<OutputStream, DiffuseurSse.Client> inscrire,
                           Consumer<DiffuseurSse.Client> retirer) throws IOException {
        if (!methodeLecture(ex)) return;
        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.getResponseHeaders().set("X-Accel-Buffering", "no");
        if (ex.getRequestMethod().equals("HEAD")) {
            ex.sendResponseHeaders(200, -1);
            return;
        }
        ex.sendResponseHeaders(200, 0);
        OutputStream sortie = ex.getResponseBody();
        // Délai de reconnexion conseillé au navigateur, et premier octet pour déclencher "open".
        sortie.write("retry: 3000\n: connecté\n\n".getBytes(StandardCharsets.UTF_8));
        sortie.flush();
        DiffuseurSse.Client client = inscrire.apply(sortie);
        if (client == null) {   // trop de navigateurs connectés (sse.clientsMax)
            ex.close();
            return;
        }
        if (acces.authentification() != null) fluxOuverts.put(client, acces.jetonSession(ex));
        try {
            client.attendreFin();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            fluxOuverts.remove(client);
            retirer.accept(client);
            ex.close();
        }
    }

    /**
     * Relit les comptes et coupe les flux temps réel dont la session n'est plus valable (déconnexion, compte supprimé,
     * mot de passe changé, rôle retiré). Sans cela, un écran resté ouvert continuerait à recevoir les mesures.
     * La fin des 12 h ne coupe rien : une surveillance ne s'arrête pas seule (ADR 0039).
     * Appelée chaque seconde par le poste, et tout de suite après une action d'administration.
     */
    public void verifierSessions() {
        Authentification auth = acces.authentification();
        if (auth == null) return;
        auth.rechargerSiModifie();
        fluxOuverts.forEach((client, jeton) -> {
            if (auth.compte(jeton).filter(c -> c.peut(Droit.CONSULTER)).isPresent()) auth.ecranOuvert(jeton);
            else sources.diffuseur.retirer(client);
        });
    }
}
