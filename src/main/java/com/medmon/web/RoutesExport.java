package com.medmon.web;

import com.medmon.export.BilanPdf;
import com.medmon.interop.ServiceInterop;
import com.medmon.modele.BilanParametre;
import com.medmon.persistance.BilansSejours;
import com.medmon.securite.Droit;
import com.medmon.securite.PourJournal;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsServer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static com.medmon.web.Http.compresserSiUtile;
import static com.medmon.web.Http.envoyer;
import static com.medmon.web.Http.methodeLecture;
import static com.medmon.web.Http.parametres;
import static com.medmon.web.Http.repondreJson;

/**
 * Données qui sortent du poste : droit EXPORTER, et chaque export noté au journal d'audit.
 * <ul>
 *   <li>{@code GET /api/export/bilan?sejour=ID} : bilan du séjour en PDF (ADR 0036)</li>
 *   <li>{@code GET /fhir/...} et {@code GET /hl7/oru?patient=...} : formats standard (ADR 0024)</li>
 * </ul>
 */
final class RoutesExport {
    private final Acces acces;
    private final SourcesWeb sources;

    RoutesExport(Acces acces, SourcesWeb sources) {
        this.acces = acces;
        this.sources = sources;
    }

    void installer(HttpsServer serveur) {
        serveur.createContext("/api/export/bilan", acces.protege(Droit.EXPORTER, this::exporterBilan));
        serveur.createContext("/fhir", acces.protege(Droit.EXPORTER, this::fhir));
        serveur.createContext("/hl7/oru", acces.protege(Droit.EXPORTER, this::hl7));
    }

    /**
     * GET /api/export/bilan?sejour=ID&fuseau=Europe/Paris : le même bilan en PDF, pour un séjour terminé ou en cours.
     * Le document quitte le poste : droit EXPORTER et trace au journal d'audit, comme l'export FHIR.
     */
    private void exporterBilan(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        Map<String, String> p = parametres(ex.getRequestURI().getRawQuery());
        String id = p.get("sejour");
        var s = id == null || sources.depotSejours == null ? null : sources.depotSejours.parId(id).orElse(null);
        if (s == null) {
            repondreJson(ex, 404, Json.erreur("séjour inconnu"));
            return;
        }
        ZoneId fuseau;
        try {
            fuseau = ZoneId.of(p.getOrDefault("fuseau", ""));
        } catch (DateTimeException e) {
            fuseau = ZoneId.systemDefault();
        }
        ZoneId zone = fuseau;
        Instant maintenant = Instant.now();
        String qui = acces.utilisateur(ex);
        byte[] pdf = sources.lireEnBase(() -> {
            var bilan = s.enCours() ? List.<BilanParametre>of() : sources.mesures.bilan(s.id());
            // Séjour en cours, ou terminé depuis moins de quelques minutes : bilan pas encore enregistré.
            if (bilan.isEmpty()) {
                bilan = new BilansSejours(sources.mesures, sources.depotSejours, Clock.systemUTC())
                        .provisoire(s, s.enCours() ? maintenant : s.sortie());
            }
            return BilanPdf.creer(s, bilan,
                    sources.registre == null ? s.pathologieConnue().seuils(sources.seuils.get()) : sources.registre.seuilsDe(s),
                    sources.alertes.duPatient(s.patient().ipp(), s.admission(), s.enCours() ? maintenant : s.sortie()), maintenant, zone, qui);
        });
        if (pdf == null) {
            repondreJson(ex, 503, Json.erreur("base occupée, réessayer"));
            return;
        }
        acces.noterAudit(ex, qui, "EXPORT_PDF", "séjour " + PourJournal.nettoyer(s.id()) + ", patient "
                + PourJournal.nettoyer(s.patient().ipp()));
        ex.getResponseHeaders().set("Content-Type", "application/pdf");
        // Pas de nom de patient dans le nom du fichier : il reste dans l'historique du navigateur et les téléchargements.
        ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"bilan-" + s.id().replaceAll("[^A-Za-z0-9_-]", "_") + ".pdf\"");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        envoyer(ex, 200, compresserSiUtile(ex, pdf));
    }

    /** GET /fhir/... : ressources HL7 FHIR R4 en lecture seule (Patient, Encounter, Observation). */
    private void fhir(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        var service = sources.interop;
        if (service == null) {
            repondreJson(ex, 404, Json.erreur("interopérabilité désactivée (interop.active)"));
            return;
        }
        String requete = ex.getRequestURI().getRawQuery();
        Map<String, String> p = parametres(requete);
        // « date » peut être répété (ge puis le) : parametres() ne garde que le premier.
        if (requete != null) {
            for (String paire : requete.split("&")) {
                if (paire.startsWith("date=")) {
                    ServiceInterop.ajouterBorne(p, parametres(paire).getOrDefault("date", ""));
                }
            }
        }
        String hote = ex.getRequestHeaders().getFirst("Host");
        String base = "https://" + (hote == null ? "localhost:" + ex.getLocalAddress().getPort() : hote) + "/fhir";
        String chemin = ex.getRequestURI().getPath().substring("/fhir".length());
        repondreInterop(ex, sources.lireEnBase(() -> service.fhir(base, chemin, p)), "EXPORT_FHIR", chemin);
    }

    /** GET /hl7/oru?patient=IPP : dernières constantes en message HL7 v2.6 ORU^R01. */
    private void hl7(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        var service = sources.interop;
        if (service == null) {
            repondreJson(ex, 404, Json.erreur("interopérabilité désactivée (interop.active)"));
            return;
        }
        repondreInterop(ex, service.oru(parametres(ex.getRequestURI().getRawQuery())), "EXPORT_HL7", "/oru");
    }

    /** Des données de patient sortent du poste : chaque export est noté au journal d'audit (qui, quoi, quel patient). */
    private void repondreInterop(HttpExchange ex, ServiceInterop.Reponse r, String action, String chemin)
            throws IOException {
        if (r == null) {
            repondreJson(ex, 503, Json.erreur("base occupée, réessayer"));
            return;
        }
        if (r.patient() != null) {
            acces.noterAudit(ex, acces.utilisateur(ex), action,
                    PourJournal.nettoyer(chemin) + ", patient " + PourJournal.nettoyer(r.patient()));
        }
        ex.getResponseHeaders().set("Content-Type", r.type());
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        envoyer(ex, r.statut(), compresserSiUtile(ex, r.corps().getBytes(StandardCharsets.UTF_8)));
    }
}
