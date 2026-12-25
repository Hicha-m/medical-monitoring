package com.medmon.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsServer;

import java.io.IOException;
import java.time.Instant;

import static com.medmon.web.Http.methodeLecture;
import static com.medmon.web.Http.parametres;
import static com.medmon.web.Http.repondreJson;

/**
 * Séjours : patients présents, sortis, bilan et parcours (ADR 0017, ADR 0018).
 * <ul>
 *   <li>{@code GET /api/sejours} : patients hospitalisés</li>
 *   <li>{@code GET /api/sejours/termines}, {@code /bilan?sejour=ID}, {@code /mouvements?sejour=ID}</li>
 * </ul>
 */
final class RoutesSejours {
    private final Acces acces;
    private final SourcesWeb sources;

    RoutesSejours(Acces acces, SourcesWeb sources) {
        this.acces = acces;
        this.sources = sources;
    }

    void installer(HttpsServer serveur) {
        serveur.createContext("/api/sejours", acces.protege(this::sejours));
        serveur.createContext("/api/sejours/termines", acces.protege(this::sejoursTermines));
        serveur.createContext("/api/sejours/bilan", acces.protege(this::bilanSejour));
        serveur.createContext("/api/sejours/mouvements", acces.protege(this::mouvementsSejour));
    }

    /** GET /api/sejours : patients hospitalisés (identité, motif, seuils adaptés). Données de santé : session exigée. */
    private void sejours(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        repondreJson(ex, 200, sources.sejours.get());
    }

    /** GET /api/sejours/termines?nombre=50 : dernières sorties, identité et motif de sortie. */
    private void sejoursTermines(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        if (sources.depotSejours == null) {
            repondreJson(ex, 200, "[]");
            return;
        }
        int nombre;
        try {
            nombre = Integer.parseInt(parametres(ex.getRequestURI().getRawQuery()).getOrDefault("nombre", "50"));
        } catch (NumberFormatException e) {
            repondreJson(ex, 400, Json.erreur("'nombre' doit être un entier"));
            return;
        }
        Instant maintenant = Instant.now();
        var defaut = sources.seuils.get();
        repondreJson(ex, 200, Json.tableau(sources.depotSejours.termines(Math.max(1, Math.min(nombre, 500))),
                s -> Json.sejour(s, s.pathologieConnue().seuils(defaut), maintenant)));
    }

    /** GET /api/sejours/bilan?sejour=ID : identité, bilan de chaque paramètre et alertes du séjour. */
    private void bilanSejour(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        String id = parametres(ex.getRequestURI().getRawQuery()).get("sejour");
        var s = id == null || sources.depotSejours == null ? null : sources.depotSejours.parId(id).orElse(null);
        if (s == null) {
            repondreJson(ex, 404, Json.erreur("séjour inconnu"));
            return;
        }
        Instant fin = s.sortie() == null ? Instant.now() : s.sortie();
        repondreJson(ex, 200, "{\"sejour\":" + Json.sejour(s,
                        sources.registre == null ? s.pathologieConnue().seuils(sources.seuils.get()) : sources.registre.seuilsDe(s), Instant.now())
                + ",\"parametres\":" + Json.tableau(sources.mesures.bilan(s.id()), Json::bilan)
                + ",\"alertes\":" + Json.alertes(sources.alertes.duPatient(s.patient().ipp(), s.admission(), fin)) + "}");
    }

    /** GET /api/sejours/mouvements?sejour=ID : parcours du patient (services, chambres, moniteurs), dans l'ordre. */
    private void mouvementsSejour(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        String id = parametres(ex.getRequestURI().getRawQuery()).get("sejour");
        if (id == null || sources.depotSejours == null) {
            repondreJson(ex, 404, Json.erreur("séjour inconnu"));
            return;
        }
        repondreJson(ex, 200, Json.tableau(sources.depotSejours.mouvements(id), Json::mouvement));
    }
}
