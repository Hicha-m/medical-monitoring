package com.medmon.simulateur;

import com.medmon.modele.TypeParametre;
import com.medmon.patients.Pathologie;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Constantes d'un patient simulé selon sa pathologie (ADR 0017). Chaque paramètre a deux valeurs de base : celle de
 * la maladie à l'admission (tirée dans la plage de {@link Pathologie#physiologie()}) et celle du patient guéri (tirée
 * dans la plage d'un adulte sain). Au fil du séjour, la base glisse de l'une vers l'autre : le patient septique perd sa
 * fièvre, le patient BPCO remonte un peu sa saturation, sans jamais redevenir un adulte sain (80 % du chemin).
 */
public final class PhysiologiePatient {
    /** Base d'un adulte sain pour chaque paramètre (mêmes plages que les générateurs par défaut). */
    static final Map<TypeParametre, double[]> SAIN = new EnumMap<>(Map.of(
            TypeParametre.FREQUENCE_CARDIAQUE, new double[] {68, 85},
            TypeParametre.SATURATION_OXYGENE, new double[] {GenerateurVital.SATURATION.baseMin(), GenerateurVital.SATURATION.baseMax()},
            TypeParametre.PRESSION_SYSTOLIQUE, new double[] {GenerateurVital.SYSTOLIQUE.baseMin(), GenerateurVital.SYSTOLIQUE.baseMax()},
            TypeParametre.FREQUENCE_RESPIRATOIRE, new double[] {GenerateurVital.RESPIRATION.baseMin(), GenerateurVital.RESPIRATION.baseMax()},
            TypeParametre.TEMPERATURE, new double[] {GenerateurVital.TEMPERATURE.baseMin(), GenerateurVital.TEMPERATURE.baseMax()}));
    /** Part de l'écart maladie → guérison parcourue à la sortie prévue. */
    static final double GUERISON = 0.8;

    private final Pathologie pathologie;
    private final Map<TypeParametre, double[]> bases = new EnumMap<>(TypeParametre.class);   // {malade, guéri}
    private final List<AppareilSimule.Voie> voies;

    public PhysiologiePatient(Pathologie pathologie, Map<TypeParametre, Duration> periodes, Random r,
                              double probabiliteAnomalie) {
        this.pathologie = pathologie;
        for (var e : SAIN.entrySet()) {
            double[] sain = e.getValue();
            double gueri = entre(r, sain[0], sain[1]);
            Pathologie.Base b = pathologie.physiologie().get(e.getKey());
            double malade = b == null ? gueri : entre(r, b.min(), b.max());
            bases.put(e.getKey(), new double[] {malade, gueri});
        }
        double p = Math.min(1, probabiliteAnomalie * pathologie.instabilite());
        this.voies = construire(periodes, r, p);
    }

    private List<AppareilSimule.Voie> construire(Map<TypeParametre, Duration> periodes, Random graine, double p) {
        // Générateurs créés dans l'ordre des types (la systolique avant la diastolique, qui la suit), voies rendues
        // dans l'ordre d'envoi demandé : l'ordre d'itération de la map reçue n'est pas garanti.
        Map<TypeParametre, GenerateurPilote> pilotes = new EnumMap<>(TypeParametre.class);
        for (TypeParametre t : new java.util.TreeSet<>(periodes.keySet())) {
            Random r = new Random(graine.nextLong());
            GenerateurParametre g = switch (t) {
                case FREQUENCE_CARDIAQUE -> new GenerateurFrequenceCardiaque(r, p, base(t, 0));
                case SATURATION_OXYGENE -> new GenerateurVital(GenerateurVital.SATURATION, r, p, base(t, 0));
                case PRESSION_SYSTOLIQUE -> new GenerateurVital(GenerateurVital.SYSTOLIQUE, r, p, base(t, 0));
                case PRESSION_DIASTOLIQUE -> {
                    GenerateurPilote pas = pilotes.get(TypeParametre.PRESSION_SYSTOLIQUE);
                    if (pas == null) throw new IllegalArgumentException("la diastolique demande la systolique");
                    yield new GenerateurDiastolique(pas::derniere, pas::etat, r);
                }
                case FREQUENCE_RESPIRATOIRE -> new GenerateurVital(GenerateurVital.RESPIRATION, r, p, base(t, 0));
                case TEMPERATURE -> new GenerateurVital(GenerateurVital.TEMPERATURE, r, p, base(t, 0));
            };
            pilotes.put(t, new GenerateurPilote(g, new Random(graine.nextLong())));
        }
        List<AppareilSimule.Voie> l = new ArrayList<>();
        for (var e : periodes.entrySet()) l.add(new AppareilSimule.Voie(pilotes.get(e.getKey()), e.getValue()));
        return List.copyOf(l);
    }

    public Pathologie pathologie() { return pathologie; }

    public List<AppareilSimule.Voie> voies() { return voies; }

    /** Base d'un paramètre quand le séjour est avancé de {@code progression} (0 = admission, 1 = sortie prévue). */
    public double base(TypeParametre t, double progression) {
        double[] b = bases.get(t);
        double p = Math.max(0, Math.min(1, progression));
        return b[0] + (b[1] - b[0]) * GUERISON * p;
    }

    /** Fait évoluer les bases des générateurs selon l'avancement du séjour. */
    public void evoluer(double progression) {
        for (AppareilSimule.Voie v : voies) {
            GenerateurParametre g = v.generateur() instanceof GenerateurPilote p ? p.interne() : v.generateur();
            if (g instanceof GenerateurVital gv) gv.definirBase(base(gv.type(), progression));
            else if (g instanceof GenerateurFrequenceCardiaque fc) fc.definirBase(base(TypeParametre.FREQUENCE_CARDIAQUE, progression));
        }
    }

    private static double entre(Random r, double a, double b) { return a + r.nextDouble() * (b - a); }
}
