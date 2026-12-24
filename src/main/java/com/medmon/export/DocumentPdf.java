package com.medmon.export;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Écrit un document PDF 1.4 au format A4 : texte, traits, rectangles et courbes, rien de plus. Le format est du texte
 * lisible, une bibliothèque de plusieurs Mo n'est pas nécessaire (ADR 0031). Polices Helvetica et Helvetica gras, que tout
 * lecteur PDF possède ; caractères de Windows-1252 (tout le français), les autres deviennent « ? ».
 * <p>Coordonnées en points (1/72 pouce), origine en haut à gauche de la page.</p>
 */
public final class DocumentPdf {
    public static final double LARGEUR = 595, HAUTEUR = 842;
    private static final Charset LATIN = Charset.forName("windows-1252");
    /** Largeur des caractères 32 à 126 d'Helvetica, en millièmes du corps (métriques Adobe). */
    private static final int[] LARGEURS = {
            278, 278, 355, 556, 556, 889, 667, 191, 333, 333, 389, 584, 278, 333, 278, 278,
            556, 556, 556, 556, 556, 556, 556, 556, 556, 556, 278, 278, 584, 584, 584, 556,
            1015, 667, 667, 722, 722, 667, 611, 778, 722, 278, 500, 667, 556, 833, 722, 778,
            667, 778, 722, 667, 611, 722, 667, 944, 667, 667, 611, 278, 278, 278, 469, 556,
            333, 556, 556, 500, 556, 556, 278, 556, 556, 222, 222, 500, 222, 833, 556, 556,
            556, 556, 333, 500, 278, 556, 500, 722, 500, 500, 500, 334, 260, 334, 584};
    /** Le gras est un peu plus large ; majorant suffisant pour couper un texte trop long. */
    private static final double GRAS = 1.09;

    private final List<StringBuilder> pages = new ArrayList<>();
    private StringBuilder page;

    public DocumentPdf() { nouvellePage(); }

    public void nouvellePage() {
        page = new StringBuilder();
        pages.add(page);
    }

    public int nombrePages() { return pages.size(); }

    /** Reprend l'écriture sur une page déjà créée (pieds de page « 2 / 3 »), numérotée à partir de 1. */
    public void allerPage(int numero) { page = pages.get(numero - 1); }

    /** @param y ligne de base du texte */
    public void texte(double x, double y, double corps, boolean gras, int couleur, String texte) {
        page.append("BT ").append(rvb(couleur)).append(" rg /").append(gras ? "F2 " : "F1 ").append(n(corps)).append(" Tf ")
                .append(n(x)).append(' ').append(n(HAUTEUR - y)).append(" Td (").append(echapper(texte)).append(") Tj ET\n");
    }

    public void texteADroite(double x, double y, double corps, boolean gras, int couleur, String texte) {
        texte(x - largeur(texte, corps, gras), y, corps, gras, couleur, texte);
    }

    public void rectangle(double x, double y, double l, double h, int couleur) {
        page.append(rvb(couleur)).append(" rg ").append(n(x)).append(' ').append(n(HAUTEUR - y - h)).append(' ')
                .append(n(l)).append(' ').append(n(h)).append(" re f\n");
    }

    /** Ligne brisée ; {@code points} : x0, y0, x1, y1... */
    public void ligne(double epaisseur, int couleur, double... points) {
        if (points.length < 4) return;
        page.append(rvb(couleur)).append(" RG ").append(n(epaisseur)).append(" w ");
        chemin(points);
        page.append("S\n");
    }

    public void polygone(int couleur, double... points) {
        if (points.length < 6) return;
        page.append(rvb(couleur)).append(" rg ");
        chemin(points);
        page.append("h f\n");
    }

    private void chemin(double[] p) {
        for (int i = 0; i < p.length; i += 2) {
            page.append(n(p[i])).append(' ').append(n(HAUTEUR - p[i + 1])).append(i == 0 ? " m " : " l ");
        }
    }

    public static double largeur(String texte, double corps, boolean gras) {
        // Une lettre accentuée a la largeur de sa lettre de base.
        String base = Normalizer.normalize(texte, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        double s = 0;
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            s += c >= 32 && c < 127 ? LARGEURS[c - 32] : 600;
        }
        return s / 1000 * corps * (gras ? GRAS : 1);
    }

    /** Découpe un texte en lignes d'au plus {@code largeur} points ; un mot trop long est coupé. */
    public static List<String> lignes(String texte, double corps, double largeur) {
        List<String> r = new ArrayList<>();
        StringBuilder l = new StringBuilder();
        for (String mot : texte.strip().split("\\s+")) {
            while (largeur(mot, corps, false) > largeur) {
                int k = mot.length() - 1;
                while (k > 1 && largeur(mot.substring(0, k), corps, false) > largeur) k--;
                if (!l.isEmpty()) { r.add(l.toString()); l.setLength(0); }
                r.add(mot.substring(0, k));
                mot = mot.substring(k);
            }
            if (!l.isEmpty() && largeur(l + " " + mot, corps, false) > largeur) {
                r.add(l.toString());
                l.setLength(0);
            }
            if (!l.isEmpty()) l.append(' ');
            l.append(mot);
        }
        r.add(l.toString());
        return r;
    }

    public byte[] octets(String titre) {
        ByteArrayOutputStream s = new ByteArrayOutputStream();
        List<Integer> positions = new ArrayList<>();
        ecrire(s, "%PDF-1.4\n%\u00e2\u00e3\u00cf\u00d3\n");   // octets non ASCII : le fichier est traité comme binaire
        StringBuilder enfants = new StringBuilder();
        for (int i = 0; i < pages.size(); i++) enfants.append(6 + 2 * i).append(" 0 R ");
        objet(s, positions, "<< /Type /Catalog /Pages 2 0 R /Lang (fr-FR) >>");
        objet(s, positions, "<< /Type /Pages /Kids [ " + enfants + "] /Count " + pages.size() + " >>");
        objet(s, positions, "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>");
        objet(s, positions, "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>");
        objet(s, positions, "<< /Title (" + echapper(titre) + ") /Producer (MedMon) >>");
        for (int i = 0; i < pages.size(); i++) {
            objet(s, positions, "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 " + n(LARGEUR) + " " + n(HAUTEUR)
                    + "] /Resources << /Font << /F1 3 0 R /F2 4 0 R >> >> /Contents " + (7 + 2 * i) + " 0 R >>");
            String contenu = pages.get(i).toString();
            objet(s, positions, "<< /Length " + contenu.getBytes(LATIN).length + " >>\nstream\n" + contenu + "endstream");
        }
        int table = s.size();
        StringBuilder fin = new StringBuilder("xref\n0 " + (positions.size() + 1) + "\n0000000000 65535 f \n");
        for (int p : positions) fin.append(String.format(Locale.ROOT, "%010d 00000 n \n", p));
        fin.append("trailer\n<< /Size ").append(positions.size() + 1).append(" /Root 1 0 R /Info 5 0 R >>\nstartxref\n")
                .append(table).append("\n%%EOF\n");
        s.writeBytes(fin.toString().getBytes(StandardCharsets.US_ASCII));
        return s.toByteArray();
    }

    private static void objet(ByteArrayOutputStream s, List<Integer> positions, String corps) {
        positions.add(s.size());
        ecrire(s, positions.size() + " 0 obj\n" + corps + "\nendobj\n");
    }

    private static void ecrire(ByteArrayOutputStream s, String t) { s.writeBytes(t.getBytes(LATIN)); }

    /** Une parenthèse ou un antislash dans un nom fermerait la chaîne : échappés, avec les caractères de contrôle retirés. */
    private static String echapper(String t) {
        return t.replaceAll("\\p{Cntrl}", " ").replace("\u202f", "\u00a0")
                .replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)");
    }

    private static String rvb(int c) {
        return n(((c >> 16) & 255) / 255.0) + " " + n(((c >> 8) & 255) / 255.0) + " " + n((c & 255) / 255.0);
    }

    private static String n(double v) {
        String s = String.format(Locale.ROOT, "%.2f", v);
        return s.endsWith(".00") ? s.substring(0, s.length() - 3) : s;
    }
}
