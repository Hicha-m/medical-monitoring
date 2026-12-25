# Patients, séjours et cas limites

Ce que le poste sait d'un patient, d'où il le tient, comment ses seuils sont choisis, et ce qui se passe dans
chaque cas limite (panne, sortie, décès, message perdu…). Décisions : [ADR 0016](adr/0016-stockage-compact-et-budgets.md),
[ADR 0017](adr/0017-patients-sejours-sih.md), D-23 à D-25 dans [decisions.md](decisions.md).

## Identité d'un patient

Générée par `GenerateurPatients` (graine `simulateur.graine`, mêmes patients à chaque lancement avec la même graine) :
IPP (numéro patient de l'hôpital, unique), nom, prénom, sexe, date de naissance, numéro de sécurité sociale (NIR,
cohérent avec le sexe, l'année, le mois et le département de naissance, clé de contrôle valide), groupe sanguin
(fréquences françaises), taille, poids, adresse (ville réelle et son code postal), téléphone, allergies,
antécédents, traitement, médecin traitant, personne à prévenir (lien cohérent avec l'âge) et son téléphone.

Le séjour ajoute : unité, chambre, lit, appareil, pathologie et motif, médecin du service, mode d'entrée
(urgences, programmé, transfert), date d'admission, sortie prévue, puis sortie et motif de sortie.

Précautions : les téléphones sont dans les plages que l'ARCEP réserve à la fiction (06 39 98 xx xx,
01 99 00 xx xx), les listes de prénoms ne contiennent pas ceux de l'équipe, 4 % des admissions sont des
réadmissions d'un patient déjà venu (même IPP, même identité).

## Deux services

L'hôpital simulé a une USC et une réanimation adulte ([ADR 0037](adr/0037-deux-services.md)). Chaque lit appartient à un service, et chaque
maladie décide du service d'admission. Avec 20 lits : chambres 101 à 112 en USC, 113 à 120 en réanimation.

## Pathologies, durées, issues et seuils

Seuils par défaut (configuration ; origine de chaque valeur, et de celles par maladie : [seuils.md](seuils.md)) :

| Paramètre | Plage normale | Critique bas / haut |
| --- | --- | --- |
| FREQUENCE_CARDIAQUE | 60–100 | 40 / 150 |
| SATURATION_OXYGENE | 95–100 | 92 / — |
| PRESSION_SYSTOLIQUE | 100–140 | 91 / 180 |
| PRESSION_DIASTOLIQUE | 60–90 | 40 / 120 |
| FREQUENCE_RESPIRATOIRE | 12–20 | 9 / 24 |
| TEMPERATURE | 36–38 | 35,1 / 40 |

Chaque pathologie ne change que les seuils que la maladie justifie (le reste garde les seuils par défaut). Les
issues autres que le décès et la réanimation sont communes : 1 % de sortie contre avis médical, 12 % de transfert
en soins de suite (SSR), 8 % de transfert dans un autre service, le reste rentre à domicile.

Maladies admises en USC (la colonne « Service » donne la spécialité du médecin) :

| Pathologie | Service | Durée | Seuils propres | Décès / réanimation |
| --- | --- | --- | --- | --- |
| Insuffisance cardiaque décompensée | Cardiologie | 5–10 j | FC 60–110 (critique 40/150) ; SpO2 92–100 (critique 88/—) ; FR 12–22 (critique 9/24) | 1,5 % / 3,0 % |
| Syndrome coronarien aigu, angioplastie | Cardiologie | 3–6 j | FC 50–100 (critique 40/130) ; PAS 95–140 (critique 85/170) | 1,0 % / 3,0 % |
| Fibrillation atriale rapide | Cardiologie | 2–5 j | FC 55–120 (critique 40/150) | 0,3 % / 1,0 % |
| Exacerbation de BPCO | Pneumologie | 5–9 j | SpO2 88–100 (critique 85/—) ; FR 12–24 (critique 9/30) | 2,0 % / 5,0 % |
| Pneumopathie aiguë communautaire | Pneumologie | 5–8 j | SpO2 92–100 (critique 88/—) ; FR 12–24 (critique 9/30) ; T° 36–38,8 (critique 35,1/40,5) | 1,0 % / 4,0 % |
| Embolie pulmonaire | Pneumologie | 4–7 j | FC 60–110 (critique 40/140) ; SpO2 92–100 (critique 88/—) ; FR 12–24 (critique 9/30) | 1,0 % / 4,0 % |
| Sepsis d'origine urinaire | Infectiologie | 6–10 j | FC 60–115 (critique 40/140) ; PAS 105–150 (critique 95/180) ; PAD 55–90 (critique 40/120) ; FR 12–22 (critique 9/26) ; T° 36–39 (critique 35,1/40,5) | 3,0 % / 7,0 % |
| Accident vasculaire cérébral ischémique | Neurologie | 7–12 j | PAS 110–185 (critique 95/220) ; PAD 60–110 (critique 40/120) | 3,0 % / 3,0 % |
| Suites de colectomie pour cancer du côlon | Chirurgie digestive | 6–10 j | seuils par défaut | 0,5 % / 2,0 % |
| Prothèse totale de hanche | Orthopédie | 3–5 j | seuils par défaut | 0,2 % / 1,0 % |
| Hémorragie digestive haute | Gastro-entérologie | 4–7 j | FC 60–105 (critique 40/125) ; PAS 100–140 (critique 90/180) | 3,0 % / 6,0 % |
| Acidocétose diabétique | Endocrinologie | 3–5 j | FC 60–115 (critique 40/140) ; FR 12–25 (critique 9/32) | 0,2 % / 2,0 % |
| Traumatisme crânien, surveillance | Neurochirurgie | 2–3 j | FC 55–100 (critique 45/150) ; PAS 100–160 (critique 91/180) | 0,5 % / 3,0 % |
| Asthme aigu grave | Pneumologie | 3–5 j | FC 60–120 (critique 40/140) ; SpO2 94–100 (critique 90/—) ; FR 12–24 (critique 9/30) | 0,3 % / 3,0 % |
| Insuffisance rénale aiguë | Néphrologie | 5–10 j | PAS 100–165 (critique 91/190) ; PAD 60–100 (critique 40/120) | 2,0 % / 4,0 % |
| Autre motif | Médecine | 3–7 j | seuils par défaut | 0,0 % / 0,0 % |

Maladies admises en réanimation. Personne ne rentre directement chez soi : 10 % des patients partent en
soins de suite, les autres survivants dans un autre service.

| Pathologie | Durée | Seuils propres | Décès |
| --- | --- | --- | --- |
| Choc septique | 6–12 j | FC 60–120 (critique 40/140) ; PAS 90–140 (critique 80/180) ; PAD 52–90 (critique 40/120) ; FR 12–25 (critique 9/30) ; T° 36–38,8 (critique 35,1/40,5) | 25 % |
| SDRA, ventilation invasive | 8–15 j | FC 60–115 (critique 40/140) ; SpO2 88–100 (critique 85/—) ; FR 12–30 (critique 9/35) | 25 % |
| Suites d'arrêt cardiaque réanimé | 4–9 j | SpO2 94–100 (critique 92/—) ; T° 36–37,5 (critique 35,1/40) | 35 % |
| Choc cardiogénique | 5–10 j | FC 60–115 (critique 40/140) ; SpO2 92–100 (critique 88/—) ; PAS 90–140 (critique 80/180) ; PAD 52–90 (critique 40/120) ; FR 12–25 (critique 9/30) | 30 % |
| Traumatisme crânien grave | 7–14 j | FC 55–100 (critique 45/150) ; PAS 110–160 (critique 100/180) ; PAD 60–105 (critique 40/120) | 15 % |
| Décompensation de BPCO sous ventilation | 5–11 j | FC 60–110 (critique 40/140) ; SpO2 88–100 (critique 85/—) ; FR 12–25 (critique 9/30) | 12 % |
| Intoxication médicamenteuse avec coma | 2–4 j | seuils par défaut | 2 % |

Pourquoi ces écarts (exemples) : un patient BPCO vit à 88–92 % de SpO2, c'est la cible recommandée (BTS, NEWS2
échelle 2) ; le faire sonner à 94 % fabriquerait une alarme permanente. Une fibrillation atriale « contrôlée » est
à moins de 110–120/min. Après un AVC ischémique, on tolère une tension jusqu'à 185/110 (seuil de la thrombolyse).
Dans le sepsis, la cible est une PAM ≥ 65 mmHg, donc on alerte plus tôt sur une PAS qui baisse (105 au lieu de 100).

Vérifié par `PathologiesStablesTest` : 300 patients stables de chaque pathologie, une heure, au début et à la fin
du séjour, jugés avec leurs propres seuils : moins d'une alerte pour 100 patients par heure dans les 46 cas.

## Le cycle d'un séjour (hôpital simulé)

Réglages `simulateur.sejours.*` dans `config.properties` : taux d'occupation au départ (85 %), accélération des
durées (1 = temps réel ; 1440 = un jour par minute pour une démo), ménage du lit entre deux patients (1 à 3 h).

1. **Admission** : le SIH envoie `ADMISSION` (identité + lit + appareil + pathologie), puis le moniteur se réveille
   et commence à mesurer. Le poste fixe les seuils du patient et attache l'appareil à ce patient.
2. **Séjour** : les constantes partent de celles de la maladie et glissent vers celles d'un patient guéri (80 % du
   chemin à la sortie prévue) ; des épisodes passagers restent possibles, plus fréquents chez les patients instables.
3. **Issue** :
   - retour à domicile, SSR, autre service : à la sortie prévue ;
   - sortie contre avis : en cours de séjour ;
   - transfert en réanimation : 20 min de dégradation (FC ↑, SpO2 ↓, FR ↑, PAS ↓), le poste doit sonner, puis le patient change de
     lit. Le séjour continue 3 à 8 jours en réanimation, avec 15 % de décès ;
   - décès : 8 min de détresse puis 4 min d'agonie (FC et FR vers 0), puis sortie « décès ».
   Le moniteur est éteint **avant** l'envoi de la sortie : aucune mesure n'arrive après.
4. **Lit vide** pendant le ménage (le moniteur est en veille, il ne se connecte pas), puis nouvelle admission.

Depuis la régie (port 8444) : « En réanimation » ou « Vers l'USC », « Faire sortir » (avec le motif choisi) et « Admettre un patient » sur un lit libre.

## Cas limites et ce que fait le poste

| Cas | Ce que fait le poste | Vérifié par |
| --- | --- | --- |
| Capteur débranché quelques minutes (patient qui bouge) | perte de signal sur ce paramètre après le délai, fermée seule au retour des mesures | `PipelineTraitementTest`, pannes au hasard du simulateur (`simulateur.pannesParLitEtParJour`) |
| Moniteur qui redémarre (connexion coupée 45 s à 2 min) | perte de signal, reconnexion automatique, l'attache appareil→patient survit | `AppareilSimuleTest`, régie `reseau coupe` |
| Patient sorti : plus aucune mesure | ses alertes sont fermées, **pas** de perte de signal ; l'appareil est libéré | `RegistreSejoursTest.laSortieFermeLesAlertes…` |
| Nouveau patient dans un lit occupé (erreur de lit, ou message de sortie perdu) | admission refusée et en attente, bandeau sur tous les écrans ; un soignant confirme le départ, ou la sortie arrive. Les deux patients restent surveillés ([ADR 0030](adr/0030-lit-deja-occupe.md)) | `RegistreSejoursTest.unDeuxiemePatientEstRefuse…` |
| Transfert vers un lit occupé | en attente, le patient garde sa place ; deux patients peuvent échanger leurs lits | `RegistreSejoursTest.unTransfertVersUnLitOccupe…` |
| Patient de l'USC qui s'aggrave, réanimation pleine | il attend dans son lit, toujours surveillé ; il prend le premier lit prêt, ou part vers une réanimation extérieure après 40 min | `HopitalSimuleTest.reanimationPleine…` |
| Transfert entre services pendant une coupure du SIH | retrouvé par le recensement, qui ouvre tous les services avant de lister les patients | `RegistreSejoursTest.unTransfertEntreServicesPerdu…` |
| Le SIH se reconnecte / le poste redémarre | le SIH renvoie les sorties récentes puis un recensement complet ; les séjours absents du recensement sont clos | `RegistreSejoursTest.leRecensement…`, `HopitalSimuleTest.sortieDemandeeParLaRegie` |
| Fin de recensement sans début (message perdu) | on ne déduit rien, aucun séjour n'est clos | `RegistreSejoursTest.leRecensement…` |
| Message rejoué (admission ou sortie déjà traitée) | ignoré : un séjour clos n'est jamais rouvert, la première sortie fait foi | `ContratSejours`, `RegistreSejoursTest` |
| Appareil changé en cours de séjour | nouvelle admission du même séjour avec l'autre appareil : l'ancien est libéré, audit `CHANGEMENT_APPAREIL` | `ContratSejours` |
| Mesures d'un appareil pour un autre patient que celui admis | refusées (`incoherencesPatient` dans `/api/sante`) | `RegistreSejoursTest.lAppareilNeParlePlusQue…` |
| Mesures d'un appareil affecté à personne, ou de l'ancien moniteur après un transfert | refusées : seul l'appareil du séjour parle pour le patient ([ADR 0028](adr/0028-ordre-des-mesures-et-transferts.md)) | `RecetteDevTest` DEV-02, DEV-06 |
| Transfert dans une autre chambre ou un autre service | même séjour : alertes, valeurs et courbes suivent, les places successives sont gardées, audit `TRANSFERT` | `RecetteDevTest` DEV-06, `e2e/parcours.js` 14 bis |
| Mesure reçue deux fois, ou après une plus récente | doublon ignoré ; mesure en retard gardée dans la courbe, sans effet sur la valeur actuelle ni les alertes | `RecetteDevTest` DEV-03, `PipelineTraitementTest` |
| Mesures d'un patient sans admission | surveillé avec les seuils par défaut, carte « non identifié » ; à l'admission, ses dernières valeurs sont jugées de nouveau avec ses seuils | `RegistreSejoursTest.uneAlerteLeveeAvantLAdmission…` |
| Un moniteur envoie `SORTIE` ou `ADMISSION` | refusé : seul le certificat `CN=SIH` le peut (`messagesSihRefuses`) | `TlsMutuelTest.seulLeCertificatDuSih…` |
| Texte piégé dans un nom (balise, caractère de contrôle, `;`, `|`) | ligne refusée en entier | `CodecAdmissionTest` |
| Base de données en panne pendant une admission ou une sortie | le patient est surveillé quand même avec ses seuils ; le prochain recensement réécrit la base | `RegistreSejoursTest.baseEnPanne…` |
| Disque qui se remplit | budgets de place : résumés puis suppression des plus anciennes (ADR 0016) | `ConservationTest` |
| Patient parti | détail gardé 48 h puis supprimé ; bilan du séjour, alertes et mesures autour de chaque alerte gardés à vie (ADR 0018) | `LongTermeTest` |
