package com.medmon.web;

import com.medmon.modele.ReglageSeuil;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import com.medmon.patients.Sejour;
import com.medmon.persistance.PersistanceException;
import com.medmon.securite.Droit;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsServer;

import java.io.IOException;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

import static com.medmon.web.Http.actionAutorisee;
import static com.medmon.web.Http.formulaire;
import static com.medmon.web.Http.methodeLecture;
import static com.medmon.web.Http.parametres;
import static com.medmon.web.Http.repondreJson;

/**
 * Seuils d'alerte, réglables par un médecin.
 * <ul>
 *   <li>{@code GET /api/seuils} : seuils en vigueur</li>
 *   <li>{@code POST /api/seuils/patient} : règle les seuils d'un patient, ou revient à ceux de sa pathologie (ADR 0025)</li>
 *   <li>{@code GET /api/seuils/service} : seuils de tout le service ; {@code /effet} : patients qu'un changement
 *       toucherait ; {@code POST .../regler} : les règle (ADR 0027)</li>
 * </ul>
 */
final class RoutesSeuils {
    private static final Logger LOG = Logger.getLogger(RoutesSeuils.class.getName());

    private final Acces acces;
    private final SourcesWeb sources;

    RoutesSeuils(Acces acces, SourcesWeb sources) {
        this.acces = acces;
        this.sources = sources;
    }

    void installer(HttpsServer serveur) {
        serveur.createContext("/api/seuils", acces.protege(this::seuilsCourants));
        serveur.createContext("/api/seuils/patient", acces.protege(Droit.REGLER_SEUILS, this::reglerSeuil));
        serveur.createContext("/api/seuils/service", acces.protege(this::seuilsService));
        serveur.createContext("/api/seuils/service/effet", acces.protege(Droit.REGLER_SEUILS, this::effetSeuilService));
        serveur.createContext("/api/seuils/service/regler", acces.protege(Droit.REGLER_SEUILS, this::reglerSeuilService));
    }

    private void seuilsCourants(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        repondreJson(ex, 200, Json.seuils(sources.seuils.get()));
    }

    /**
     * POST /api/seuils/patient : {@code patient}, {@code type}, puis {@code min}, {@code max}, {@code critiqueMin} et
     * {@code critiqueMax} (vide : pas de limite critique), ou {@code retablir=1} pour revenir aux seuils de la
     * pathologie. Noté au journal d'audit ; tous les écrans reçoivent les nouveaux seuils par l'événement « sejour ».
     */
    private void reglerSeuil(HttpExchange ex) throws IOException {
        if (!actionAutorisee(ex)) return;
        var r = sources.registre;
        if (r == null) {
            repondreJson(ex, 503, Json.erreur("réglage des seuils indisponible"));
            return;
        }
        Map<String, String> p = formulaire(ex);
        String patient = p.get("patient");
        String qui = acces.utilisateur(ex);
        try {
            TypeParametre type = typeParametre(p.get("type"));
            String reglage;
            if ("1".equals(p.get("retablir"))) {
                r.retablirSeuil(patient, type);
                reglage = type.libelle() + " : retour aux seuils de la pathologie";
            } else {
                var seuil = seuilSaisi(p);
                r.reglerSeuil(patient, seuil, qui);
                reglage = ReglageSeuil.resume(seuil);
            }
            String sejour = r.sejourDe(patient).map(Sejour::id).orElse("?");
            acces.noterAudit(ex, qui, "REGLAGE_SEUIL", "séjour " + sejour + ", " + reglage);
            repondreJson(ex, 200, "{\"ok\":true}");
        } catch (IllegalArgumentException e) {
            repondreJson(ex, 400, Json.erreur(e.getMessage()));
        } catch (PersistanceException e) {
            LOG.log(Level.SEVERE, "réglage de seuil non enregistré", e);
            repondreJson(ex, 503, Json.erreur("réglage non enregistré : base de données indisponible, réessayer"));
        }
    }

    /** GET /api/seuils/service : seuils en vigueur, valeurs de la configuration et auteurs des réglages. */
    private void seuilsService(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        var r = sources.registre;
        if (r == null) repondreJson(ex, 503, Json.erreur("réglage des seuils indisponible"));
        else repondreJson(ex, 200, r.jsonSeuilsService());
    }

    /** GET /api/seuils/service/effet : combien de patients changeraient de seuil, sans rien enregistrer. */
    private void effetSeuilService(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        var r = sources.registre;
        if (r == null) {
            repondreJson(ex, 503, Json.erreur("réglage des seuils indisponible"));
            return;
        }
        try {
            repondreJson(ex, 200, Json.effetService(r.effetSeuilService(seuilSaisi(parametres(ex.getRequestURI().getRawQuery())))));
        } catch (IllegalArgumentException e) {
            repondreJson(ex, 400, Json.erreur(e.getMessage()));
        }
    }

    /**
     * POST /api/seuils/service/regler : mêmes champs que pour un patient, sans {@code patient}. Remettre la valeur de
     * la configuration efface le réglage. Tous les écrans sont prévenus par l'événement « seuils ».
     */
    private void reglerSeuilService(HttpExchange ex) throws IOException {
        if (!actionAutorisee(ex)) return;
        var r = sources.registre;
        if (r == null) {
            repondreJson(ex, 503, Json.erreur("réglage des seuils indisponible"));
            return;
        }
        String qui = acces.utilisateur(ex);
        try {
            var seuil = seuilSaisi(formulaire(ex));
            r.reglerSeuilService(seuil, qui);
            acces.noterAudit(ex, qui, "REGLAGE_SEUIL", "tout le service, " + ReglageSeuil.resume(seuil));
            repondreJson(ex, 200, "{\"ok\":true}");
        } catch (IllegalArgumentException e) {
            repondreJson(ex, 400, Json.erreur(e.getMessage()));
        } catch (PersistanceException e) {
            LOG.log(Level.SEVERE, "réglage de seuil du service non enregistré", e);
            repondreJson(ex, 503, Json.erreur("réglage non enregistré : base de données indisponible, réessayer"));
        }
    }

    private static Seuil seuilSaisi(Map<String, String> p) {
        return new Seuil(typeParametre(p.get("type")), limite(p, "min"), limite(p, "max"),
                limite(p, "critiqueMin"), limite(p, "critiqueMax"));
    }

    private static TypeParametre typeParametre(String nom) {
        try {
            return TypeParametre.valueOf(String.valueOf(nom));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("paramètre inconnu");
        }
    }

    /** Limite saisie : virgule ou point ; vide = NaN (absente). */
    private static double limite(Map<String, String> p, String champ) {
        String v = p.getOrDefault(champ, "").strip().replace(',', '.');
        if (v.isEmpty()) return Double.NaN;
        if (!v.matches("[0-9]{1,3}(\\.[0-9])?")) throw new IllegalArgumentException("saisir un nombre, avec une décimale au plus");
        return Double.parseDouble(v);
    }
}
