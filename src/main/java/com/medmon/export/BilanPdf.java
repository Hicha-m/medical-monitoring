package com.medmon.export;

import com.medmon.modele.Alerte;
import com.medmon.modele.BilanParametre;
import com.medmon.modele.Gravite;
import com.medmon.modele.NiveauAlerte;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import com.medmon.patients.Patient;
import com.medmon.patients.Sejour;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Bilan d'un séjour en PDF (F-21) : identité, constantes, courbes et alertes. Ni NIR, ni adresse, ni téléphone, ni
 * personne à prévenir : le lecteur d'un bilan n'en a pas besoin, et ce document quitte le poste.
 */
public final class BilanPdf {
    private static final double GAUCHE = 40, DROITE = DocumentPdf.LARGEUR - 40, BAS = DocumentPdf.HAUTEUR - 50;
    private static final int ENCRE = 0x1a2229, GRIS = 0x5d6a75, FILET = 0xc9d1d8, FOND = 0xf1f4f6,
            BANDE = 0xbfd3ea, COURBE = 0x1f5fa8, NORMAL = 0xe4f3ea, CRITIQUE = 0xb3141b;
    private static final double LARGEUR_GRAPHE = (DROITE - GAUCHE - 15) / 2, HAUTEUR_GRAPHE = 92;

    private final DocumentPdf doc = new DocumentPdf();
    private final Sejour sejour;
    private final Instant fin;
    private final ZoneId fuseau;
    private final DateTimeFormatter dateHeure;
    private double y = 48;

    private BilanPdf(Sejour sejour, Instant maintenant, ZoneId fuseau) {
        this.sejour = sejour;
        this.fin = sejour.sortie() == null ? maintenant : sejour.sortie();
        this.fuseau = fuseau;
        this.dateHeure = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm", Locale.FRANCE).withZone(fuseau);
    }

    /**
     * @param seuils  seuils du patient, dessinés sous les courbes
     * @param alertes alertes du séjour
     * @param par     compte qui exporte, écrit en bas de chaque page
     */
    public static byte[] creer(Sejour sejour, List<BilanParametre> parametres, Map<TypeParametre, Seuil> seuils,
                               List<Alerte> alertes, Instant maintenant, ZoneId fuseau, String par) {
        BilanPdf b = new BilanPdf(sejour, maintenant, fuseau);
        b.identite(maintenant);
        b.constantes(parametres, seuils);
        b.courbes(parametres, seuils);
        b.alertes(alertes);
        b.pieds(maintenant, par);
        return b.doc.octets("Bilan du séjour " + sejour.id());
    }

    private void identite(Instant maintenant) {
        Patient p = sejour.patient();
        doc.texte(GAUCHE, y, 10, false, GRIS, sejour.sortie() == null ? "Bilan provisoire, séjour en cours" : "Bilan de séjour");
        y += 22;
        doc.texte(GAUCHE, y, 18, true, ENCRE, p.nomAffiche());
        y += 16;
        doc.texte(GAUCHE, y, 10, false, ENCRE, ("F".equals(p.sexe()) ? "Née le " : "Né le ")
                + p.dateNaissance().format(DateTimeFormatter.ofPattern("dd/MM/yyyy")) + ", " + p.age(maintenant.atZone(fuseau).toLocalDate())
                + " ans  ·  IPP " + p.ipp() + "  ·  séjour " + sejour.id());
        y += 20;
        champ("Séjour", "du " + dateHeure.format(sejour.admission())
                + (sejour.sortie() == null ? ", en cours" : " au " + dateHeure.format(sejour.sortie())
                + (sejour.motifSortie() == null ? "" : " (" + sejour.motifSortie().libelle() + ")"))
                + ", " + duree(Duration.between(sejour.admission(), fin)));
        champ("Service", com.medmon.patients.UniteSoins.libelle(sejour.unite()) + ", chambre " + sejour.chambre() + (sejour.lit() == null ? "" : ", lit " + sejour.lit()));
        champ("Motif", sejour.motif());
        champ("Médecin", sejour.medecin());
        champ("Antécédents", p.antecedents());
        champ("Allergies", p.allergies());
        champ("Traitement", p.traitement());
    }

    private void champ(String nom, String valeur) {
        List<String> lignes = DocumentPdf.lignes(valeur == null || valeur.isBlank() ? "non renseigné" : valeur, 9.5, DROITE - GAUCHE - 80);
        place(13 * lignes.size());
        doc.texte(GAUCHE, y, 9.5, false, GRIS, nom);
        for (String l : lignes) {
            doc.texte(GAUCHE + 80, y, 9.5, false, ENCRE, l);
            y += 13;
        }
    }

    private void constantes(List<BilanParametre> parametres, Map<TypeParametre, Seuil> seuils) {
        titre("Constantes", 40);
        if (parametres.isEmpty()) {
            doc.texte(GAUCHE, y, 9.5, false, GRIS, "Aucune mesure enregistrée pour ce séjour.");
            y += 14;
            return;
        }
        double[] x = {GAUCHE + 6, 300, 350, 400, 470, DROITE - 6};
        String[] entetes = {"Paramètre", "Moyenne", "Minimum", "Maximum", "Seuils", "Mesures"};
        ligneTableau(x, 1, true, GRIS, entetes);
        for (BilanParametre b : parametres) {
            Seuil s = seuils.get(b.type());
            ligneTableau(x, 1, false, ENCRE, b.type().libelle() + " (" + b.type().unite() + ")", nombre(b.type(), b.moyenne()),
                    nombre(b.type(), b.minimum()), nombre(b.type(), b.maximum()),
                    s == null ? "" : nombre(b.type(), s.min()) + " à " + nombre(b.type(), s.max()),
                    String.format(Locale.FRANCE, "%,d", b.nombre()));
        }
    }

    /** @param gauche nombre de colonnes alignées à gauche ; les suivantes le sont à droite */
    private void ligneTableau(double[] x, int gauche, boolean entete, int couleur, String... cellules) {
        place(16);
        if (entete) doc.rectangle(GAUCHE, y - 11, DROITE - GAUCHE, 16, FOND);
        for (int i = 0; i < cellules.length; i++) {
            if (i < gauche) doc.texte(x[i], y, 9, false, couleur, cellules[i]);
            else doc.texteADroite(x[i], y, 9, false, couleur, cellules[i]);
        }
        doc.ligne(0.5, FILET, GAUCHE, y + 5, DROITE, y + 5);
        y += 16;
    }

    private void courbes(List<BilanParametre> parametres, Map<TypeParametre, Seuil> seuils) {
        if (parametres.isEmpty()) return;
        titre("Évolution", HAUTEUR_GRAPHE + 30);
        doc.texte(GAUCHE, y - 4, 8.5, false, GRIS, "Trait : moyenne. Bande bleue : minimum et maximum. Fond vert : entre les seuils d'alerte. Un point toutes les "
                + duree(Duration.ofSeconds(parametres.getFirst().pasSecondes())) + ".");
        y += 8;
        for (int i = 0; i < parametres.size(); i++) {
            if (i % 2 == 0) place(HAUTEUR_GRAPHE + 12);
            graphe(GAUCHE + (i % 2) * (LARGEUR_GRAPHE + 15), y, parametres.get(i), seuils.get(parametres.get(i).type()));
            if (i % 2 == 1 || i == parametres.size() - 1) y += HAUTEUR_GRAPHE + 12;
        }
        y += 4;
    }

    private void graphe(double x, double haut, BilanParametre b, Seuil s) {
        doc.texte(x, haut + 8, 9, true, ENCRE, b.type().libelle() + " (" + b.type().unite() + ")");
        double x0 = x + 26, l = LARGEUR_GRAPHE - 26, y0 = haut + 14, h = HAUTEUR_GRAPHE - 28;
        double bas = b.minimum(), sommet = b.maximum();
        if (s != null) {
            bas = Math.min(bas, s.min());
            sommet = Math.max(sommet, s.max());
        }
        double marge = Math.max(0.5, (sommet - bas) * 0.08);
        double bas1 = bas - marge, etendue = sommet + marge - bas1;
        java.util.function.DoubleUnaryOperator ordonnee = v -> y0 + h - (v - bas1) / etendue * h;
        doc.rectangle(x0, y0, l, h, FOND);
        if (s != null) {
            double ys = ordonnee.applyAsDouble(s.max());
            doc.rectangle(x0, ys, l, ordonnee.applyAsDouble(s.min()) - ys, NORMAL);
        }
        doc.texteADroite(x0 - 4, ordonnee.applyAsDouble(sommet) + 3, 7.5, false, GRIS, nombre(b.type(), sommet));
        doc.texteADroite(x0 - 4, ordonnee.applyAsDouble(bas) + 3, 7.5, false, GRIS, nombre(b.type(), bas));
        doc.texte(x0, haut + HAUTEUR_GRAPHE - 5, 7.5, false, GRIS, dateHeure.format(b.debut()));
        doc.texteADroite(x0 + l, haut + HAUTEUR_GRAPHE - 5, 7.5, false, GRIS, dateHeure.format(fin));

        // Un point par pas, au milieu ; un pas sans mesure coupe la courbe.
        double pas = l / b.points().size();
        for (int i = 0; i < b.points().size(); ) {
            if (b.points().get(i) == null) { i++; continue; }
            int j = i;
            while (j < b.points().size() && b.points().get(j) != null) j++;
            int n = j - i;
            // Un pas isolé reste visible : dessiné sur toute sa largeur.
            boolean isole = n == 1;
            int k = isole ? 2 : n;
            double[] bande = new double[4 * k], ligne = new double[2 * k];
            for (int q = 0; q < k; q++) {
                var p = b.points().get(isole ? i : i + q);
                double px = x0 + (isole ? i + q : i + q + 0.5) * pas;
                bande[2 * q] = px;
                bande[2 * q + 1] = ordonnee.applyAsDouble(p.maximum());
                bande[4 * k - 2 * q - 2] = px;
                bande[4 * k - 2 * q - 1] = ordonnee.applyAsDouble(p.minimum());
                ligne[2 * q] = px;
                ligne[2 * q + 1] = ordonnee.applyAsDouble(p.moyenne());
            }
            doc.polygone(BANDE, bande);
            doc.ligne(1, COURBE, ligne);
            i = j;
        }
    }

    private void alertes(List<Alerte> alertes) {
        titre(alertes.isEmpty() ? "Alertes" : "Alertes (" + alertes.size() + ")", 40);
        if (alertes.isEmpty()) {
            doc.texte(GAUCHE, y, 9.5, false, GRIS, "Aucune alerte pendant le séjour.");
            y += 14;
            return;
        }
        double[] x = {GAUCHE + 6, 140, 310, 455, DROITE - 6};
        String[] entetes = {"Début", "Paramètre", "Niveau", "Valeur", "Durée"};
        ligneTableau(x, 3, true, GRIS, entetes);
        for (Alerte a : alertes.stream().sorted(java.util.Comparator.comparing(Alerte::debut)).toList()) {
            if (y + 16 > BAS) {
                page();
                ligneTableau(x, 3, true, GRIS, entetes);
            }
            boolean signal = a.niveau() == NiveauAlerte.SIGNAL_PERDU;
            boolean critique = !signal && a.gravite() == Gravite.CRITIQUE;
            ligneTableau(x, 3, false, critique ? CRITIQUE : ENCRE, dateHeure.format(a.debut()), a.type().libelle(),
                    signal ? "Signal perdu" : (critique ? "Critique, " : "Avertissement, ") + (a.niveau() == NiveauAlerte.HAUTE ? "haute" : "basse"),
                    signal ? "" : nombre(a.type(), a.valeurDeclenchement()) + " " + a.type().unite(),
                    a.fin() == null ? "en cours" : duree(Duration.between(a.debut(), a.fin())));
        }
    }

    private void pieds(Instant maintenant, String par) {
        int n = doc.nombrePages();
        for (int i = 1; i <= n; i++) {
            doc.allerPage(i);
            double yp = DocumentPdf.HAUTEUR - 28;
            doc.ligne(0.5, FILET, GAUCHE, yp - 11, DROITE, yp - 11);
            doc.texte(GAUCHE, yp, 8, false, GRIS, "Données de santé confidentielles. Exporté par " + par + " le " + dateHeure.format(maintenant)
                    + " (" + fuseau.getId() + ").");
            doc.texteADroite(DROITE, yp, 8, false, GRIS, "Séjour " + sejour.id() + ", page " + i + " / " + n);
        }
    }

    /** @param suite place à garder sous le titre : un titre ne reste jamais seul en bas de page */
    private void titre(String texte, double suite) {
        y += 12;
        place(18 + suite);
        doc.texte(GAUCHE, y, 12, true, ENCRE, texte);
        y += 18;
    }

    private void place(double hauteur) { if (y + hauteur > BAS) page(); }

    private void page() {
        doc.nouvellePage();
        y = 48;
    }

    private static String nombre(TypeParametre t, double v) {
        return String.format(Locale.FRANCE, t == TypeParametre.TEMPERATURE ? "%.1f" : "%.0f", v);
    }

    private static String duree(Duration d) {
        long s = Math.max(0, d.toSeconds());
        if (s < 60) return s + " s";
        if (s < 3600) return s / 60 + " min" + (s < 600 && s % 60 != 0 ? " " + s % 60 + " s" : "");
        if (s < 48 * 3600) return s / 3600 + " h" + (s % 3600 >= 60 ? " " + s % 3600 / 60 + " min" : "");
        return s / 86400 + " jours" + (s % 86400 >= 3600 ? " " + s % 86400 / 3600 + " h" : "");
    }
}
