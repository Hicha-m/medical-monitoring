# D'où viennent les seuils d'alerte

Chaque valeur de `config.properties` et de `Pathologie.java`, avec sa source. Trois niveaux de preuve :

- **Source** : la valeur est celle d'une référence publiée ;
- **Adapté** : elle part d'une référence, et l'écart est expliqué ;
- **Choix** : aucune référence trouvée pour cette valeur précise. C'est un choix de l'équipe, à faire valider.

Aucun soignant n'a validé ces seuils. Ils servent à une simulation, et un médecin peut les régler à l'écran pour un
patient ([ADR 0025](adr/0025-seuils-reglables.md)) ou pour le service ([ADR 0027](adr/0027-seuils-du-service.md)).

## La méthode : deux références, deux niveaux d'alerte

- **Avertissement** : on sort de la plage normale de l'adulte, donnée par [Fiches IDE](#sources) [1], référence des
  élèves infirmiers.
- **Critique** : le paramètre vaudrait à lui seul **3 points au score NEWS2** [2], le maximum. Les hôpitaux britanniques
  l'utilisent pour repérer un patient qui se dégrade, et 3 points sur un seul paramètre y demandent un avis urgent.

Le programme alerte quand la valeur est **strictement** au-delà du seuil : « ≤ 91 % » s'écrit donc `critiqueMin=92`.

## Seuils par défaut

| Paramètre | Plage normale | Origine | Critique | Origine |
| --- | --- | --- | --- | --- |
| Fréquence cardiaque | 60–100 /min | **Source** [1] : bradycardie sous 60, tachycardie au-delà de 100 | < 40 | **Adapté** de NEWS2 [2] (≤ 40) : 40 pile reste un avertissement |
| | | | > 150 | **Adapté** : 150 est la fréquence typique d'une tachyarythmie dans l'algorithme d'urgence de l'AHA [3]. NEWS2 est plus strict (≥ 131) |
| SpO2 | ≥ 95 % | **Source** [1] : 95 à 100 % | ≤ 91 % | **Source** [2] |
| PA systolique | 100–140 mmHg | Haut : **source** [1] (hypertension dès 140). Bas : **adapté** de NEWS2, qui donne déjà 2 points de 91 à 100 ; [1] place l'hypotension sous 90 | ≤ 90 | **Source** [2] |
| | | | > 180 | **Source** [4] : crise hypertensive. NEWS2 attend 220 |
| PA diastolique | 60–90 mmHg | Haut : **source** [1]. Bas : **choix** | < 40 | **Adapté** [5] : vers 40, signe d'un tonus vasculaire très bas dans le choc septique |
| | | | > 120 | **Source** [4] |
| Fréquence respiratoire | 12–20 /min | **Source** [1] et [2] | ≤ 8 ou ≥ 25 | **Source** [2] |
| Température | 36–38 °C | Haut : **source** [1] (fièvre à partir de 38). Bas : **source** [2] (0 point de 36,1 à 38,0) | ≤ 35 °C | **Source** [2] |
| | | | > 40 °C | **Adapté** [6] : 40 °C est la limite du coup de chaleur. NEWS2 ne donne jamais 3 points à une fièvre |

NEWS2 ne note pas la pression diastolique.

## Seuils propres à une maladie

Avec les seuils d'un adulte sain, certains patients stables sonneraient en permanence (fatigue d'alarme, D-25). Les valeurs
complètes sont dans [patients.md](patients.md). Celles qui s'appuient sur une référence :

| Maladie | Seuil | Origine |
| --- | --- | --- |
| BPCO | SpO2 dès 88 % | **Source** : cible 88–92 % en cas de risque d'hypercapnie, BTS [7] et échelle 2 de NEWS2 [2] |
| | critique < 85 % | **Adapté** : l'échelle 2 donne 3 points à ≤ 83 % ; on prévient un peu plus tôt |
| AVC ischémique | PA jusqu'à 185/110 | **Source** : limite pour une thrombolyse, HAS [8] |
| | critique > 220/120 | **Source** : seuil de traitement sans thrombolyse, HAS [8] |
| Sepsis | FR > 22 | **Adapté** du qSOFA [9] (≥ 22) |
| | PAS < 105 | **Adapté** du qSOFA [9] (≤ 100), avec 5 mmHg de marge |
| Fibrillation atriale | FC jusqu'à 120 | **Adapté** : la stratégie souple de l'essai RACE II [10] vise moins de 110 au repos ; 120 laisse une marge avant de sonner |

### Réanimation

| Maladie | Seuil | Origine |
| --- | --- | --- |
| Choc septique | PA 90/52 au moins | **Adapté** : l'objectif sous noradrénaline est une pression moyenne de 65 mmHg [12]. Le poste ne la mesure pas ; (90 + 2 × 52) / 3 = 65 |
| Choc cardiogénique | PA 90/52 au moins | **Source** pour 90 : le choc se définit par une systolique sous 90 [13]. **Adapté** pour 52, même calcul |
| SDRA | SpO2 dès 88 % | **Source** : cible 88–95 % du protocole ARDSNet [14] |
| | FR jusqu'à 30, critique > 35 | **Source** pour 35, fréquence maximale du même protocole [14]. 30 est un **choix** |
| Suites d'arrêt cardiaque | T° jusqu'à 37,5 °C | **Source** : ERC et ESICM 2025 [15] |
| | SpO2 dès 94 %, PAS dès 100 | **Source** : cibles 94–98 % et plus de 100 mmHg [15] |
| Traumatisme crânien grave | PAS dès 110 | **Source** : au moins 110 mmHg de 15 à 49 ans et après 70 ans, 100 entre les deux [16]. On garde 110 pour tous |
| | critique < 100 | **Source** [16] |
| BPCO sous ventilation | SpO2 dès 88 % | **Source** : comme la BPCO [7] |

Tous les autres écarts (insuffisance cardiaque, syndrome coronarien, pneumopathie, embolie, hémorragie, acidocétose,
traumatisme crânien, asthme, insuffisance rénale, et le reste des maladies de réanimation) sont des **choix** : le sens de l'écart est expliqué dans `Pathologie.java`,
mais le chiffre exact n'a pas de source.

## Délais avant alerte

| Réglage | Valeur | Origine |
| --- | --- | --- |
| Confirmation d'un avertissement | 10 s | **Adapté** : une étude citée par l'AHRQ [11] estime qu'un délai de 14 s supprimerait la moitié des alarmes ignorées ou inutiles, et 19 s les deux tiers. 10 s est plus prudent |
| Confirmation d'une valeur critique | 3 s | **Choix** : trois mesures de suite, pour écarter un artéfact |
| Marges de fermeture (hystérésis), délai de retour 5 s | voir `config.properties` | **Choix**, vérifiés par `FaussesAlertesTest` |

## Points à faire trancher par un soignant

1. FC critique : garder 40 / 150, ou suivre NEWS2 (≤ 40 / ≥ 131) ? NEWS2 préviendrait plus tôt, avec plus d'alertes critiques.
2. PA diastolique basse à 60 : aucune référence trouvée.
3. Les seuils par maladie marqués « choix ».

## Sources

Consultées le 2026-12-24 par un moteur de recherche (extraits), les sites eux-mêmes n'étant pas joignables depuis
l'environnement de travail. **À rouvrir une fois avant la soutenance.** Les chiffres de NEWS2 viennent de reproductions de sa grille.

1. Fiches IDE, *Paramètres vitaux : valeurs normales et surveillance IDE* : <https://www.fiches-ide.fr/parametres-vitaux/>
2. Royal College of Physicians, *National Early Warning Score (NEWS) 2*, 2017. Grille reproduite par NHS Scotland :
   <https://rightdecisions.scot.nhs.uk/media/vhcccgq2/news2-guideline-no-fp.pdf>
3. American Heart Association, algorithme *Adult Tachyarrhythmia With a Pulse*, 2025 :
   <https://cpr.heart.org/-/media/CPR-Files/CPR-Guidelines-Files/2025-Accessible/Algorithm-ACLS-Tachyarrhythmia-LngDscrp-250726-Ed.pdf?sc_lang=en>
4. Crise hypertensive, 180/120 mmHg, comparaison des recommandations (> ou ≥ selon les textes) :
   <https://pmc.ncbi.nlm.nih.gov/articles/PMC10539169/table/Tab14>
5. Noradrénaline précoce et pression diastolique basse dans le choc septique, *Critical Care*, 2023 :
   <https://link.springer.com/content/pdf/10.1186/s13054-023-04593-5.pdf>
6. *Classic and exertional heatstroke*, Nature Reviews Disease Primers, 2022 : <https://pubmed.ncbi.nlm.nih.gov/35115565/>
7. British Thoracic Society, *Guideline for oxygen use in healthcare and emergency settings*, 2017 :
   <https://www.brit-thoracic.org.uk/quality-improvement/guidelines/emergency-oxygen>
8. HAS, *Prise en charge initiale des patients adultes atteints d'accident vasculaire cérébral, aspects médicaux* :
   <https://www.has-sante.fr/jcms/c_272249/>
9. *The Third International Consensus Definitions for Sepsis and Septic Shock (Sepsis-3)*, JAMA, 2016. Critères repris dans
   <https://pmc.ncbi.nlm.nih.gov/articles/PMC5385979/table/t3>
10. Essai RACE II, résumé de l'American College of Cardiology :
    <https://www.acc.org/Latest-in-Cardiology/Clinical-Trials/2011/08/16/22/02/RACE-II>
11. AHRQ PSNet, étude de Görges sur les délais d'alarme :
    <https://psnet.ahrq.gov/issue/improving-alarm-performance-medical-intensive-care-unit-using-delays-and-clinical-context>
12. *Surviving Sepsis Campaign 2021*, cible de pression moyenne à 65 mmHg, résumé :
    <https://www.emdocs.net/surviving-sepsis-campaign-2021-updates/>
13. Définitions du choc cardiogénique, tableau comparatif : <https://pmc.ncbi.nlm.nih.gov/articles/PMC8292640/table/T1>
14. Protocole de ventilation ARDSNet, résumé : <https://litfl.com/ardsnet-ventilation-strategy/>
15. *ERC and ESICM guidelines 2025: post-resuscitation care* : <https://pubmed.ncbi.nlm.nih.gov/41123621/>
16. Brain Trauma Foundation, *Guidelines for the Management of Severe TBI*, 4e édition, 2016. Chiffres vus dans des résumés
    seulement ; texte à rouvrir sur <https://braintrauma.org>.
