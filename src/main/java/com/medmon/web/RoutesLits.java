package com.medmon.web;

import com.medmon.admissions.RegistreSejours;
import com.medmon.moniteurs.Moniteur;
import com.medmon.moniteurs.Moniteurs;
import com.medmon.patients.Sejour;
import com.medmon.securite.Droit;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsServer;

import java.io.IOException;
import java.util.Objects;

/**
 * Lits et moniteurs (ADR 0030 et 0031).
 * <ul>
 *   <li>{@code GET /api/moniteurs} : tous les moniteurs et leur état</li>
 *   <li>{@code GET /api/lits/refus} : admissions refusées parce que le lit est occupé (aussi diffusées par l'événement
 *       SSE « lits »)</li>
 *   <li>{@code POST /api/lits/liberer} (sejour=ID) : un soignant confirme que l'occupant est parti</li>
 * </ul>
 */
final class RoutesLits {
    private final ServeurWeb web;
    private final RegistreSejours registre;
    private final Moniteurs moniteurs;

    RoutesLits(ServeurWeb web, RegistreSejours registre, Moniteurs moniteurs) {
        this.web = web;
        this.registre = Objects.requireNonNull(registre, "registre");
        this.moniteurs = Objects.requireNonNull(moniteurs, "moniteurs");
    }

    void installer(HttpsServer serveur) {
        serveur.createContext("/api/moniteurs", web.protege(Droit.CONSULTER, ex -> {
            if (ServeurWeb.methodeLecture(ex)) ServeurWeb.repondreJson(ex, 200, Json.tableau(moniteurs.liste(), RoutesLits::json));
        }));
        serveur.createContext("/api/lits/refus", web.protege(Droit.CONSULTER, ex -> {
            if (ServeurWeb.methodeLecture(ex)) ServeurWeb.repondreJson(ex, 200, registre.jsonRefusees());
        }));
        serveur.createContext("/api/lits/liberer", web.protege(Droit.LIBERER_LIT, this::liberer));
    }

    private void liberer(HttpExchange ex) throws IOException {
        if (!ServeurWeb.actionAutorisee(ex)) return;
        try {
            Sejour s = registre.libererLit(ServeurWeb.formulaire(ex).get("sejour"));
            web.noterAudit(ex, web.utilisateur(ex), "LIT_LIBERE", "séjour " + s.id() + ", chambre " + s.chambre() + " lit " + s.lit()
                    + " : départ confirmé, sortie jamais reçue du SIH");
            ServeurWeb.repondreJson(ex, 200, "{\"ok\":true}");
        } catch (IllegalArgumentException e) {
            ServeurWeb.repondreJson(ex, 409, Json.erreur(e.getMessage()));
        }
    }

    private static String json(Moniteur m) {
        return "{\"appareil\":" + Json.texte(m.appareilId()) + ",\"etat\":" + Json.texte(m.etat().name())
                + ",\"etatLibelle\":" + Json.texte(m.etat().libelle()) + ",\"detail\":" + Json.texte(m.detail())
                + ",\"unite\":" + Json.texte(m.unite()) + ",\"chambre\":" + Json.texte(m.chambre()) + ",\"lit\":" + Json.texte(m.lit())
                + ",\"patientId\":" + Json.texte(m.patientId()) + ",\"patient\":" + Json.texte(m.patient())
                + ",\"relie\":" + m.relie() + ",\"relieDepuis\":" + Json.instant(m.relieDepuis())
                + ",\"derniereMesure\":" + Json.instant(m.derniereMesure()) + ",\"perdues\":" + m.perdues() + "}";
    }
}
