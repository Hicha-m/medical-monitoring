# 0017. Patients réalistes, séjours, et messages d'admission du SIH

- Statut : acceptée
- Date : 2026-12-19
- Exigences : demande de hicham : patients avec toutes les informations d'une personne, générés de façon
  pseudo-aléatoire ; patients qui arrivent et repartent (traitement fini, décès, transfert) ; pannes d'appareil et
  tous les cas limites ; seuils qui dépendent de la maladie ou de la blessure. Pas de bandeau « données fictives ».

## Contexte
Jusqu'ici, `PAT-001` était branché sur `APP-101` pour toujours, avec les seuils de tout le monde. Dans un vrai
service, l'identité vient du **SIH** (système d'information hospitalier) par des messages d'admission, de transfert
et de sortie (HL7 ADT A01/A02/A03). Le moniteur ne connaît que son lit.

## Décision
1. **Le simulateur joue aussi le SIH.** Il se connecte au poste sur le même port TLS (9443) avec son propre
   certificat (`CN=SIH`, créé par `scripts/generer-certificat.sh`) et envoie trois messages texte, une ligne chacun :
   `ADMISSION|v1|sejour=…;ipp=…;nom=…` (identité complète + lit + appareil + pathologie),
   `SORTIE|v1|sejour=…;motif=DECES;date=…`, `RECENSEMENT|v1|etape=debut|fin;unite=USC`.
   Le poste refuse ces messages venant de tout autre certificat (`reception.sourcesAdmission=SIH`) : un moniteur
   ne peut pas déclarer un décès.
2. **Le poste garde les séjours** (tables `patient` et `sejour`, `RegistreSejours`) et en déduit : les seuils du
   patient, quel appareil a le droit de parler pour quel patient, quand cesser d'attendre ses mesures.
3. **Seuils par pathologie** (`Pathologie`, 15 cas + `AUTRE`) : on part des seuils de la configuration et on ne
   change que ce que la maladie justifie (BPCO : SpO2 88 %, fibrillation atriale : FC 120…). Détail et sources dans
   [patients.md](../patients.md).
4. **Générateur de patients** (`GenerateurPatients`) : graine fixe = mêmes patients à chaque lancement ; listes de
   prénoms par sexe, ~230 noms, villes réelles avec code postal ; NIR avec sa clé de contrôle, IPP unique, téléphones
   dans les plages que l'ARCEP réserve à la fiction (06 39 98, 01 99 00) : aucun numéro d'une vraie personne.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| Identité dans chaque mesure | Rien à ajouter | Données sensibles répétées 2300 fois/s, et le moniteur n'a pas à les connaître |
| Fichier de patients lu au démarrage | Simple | Pas d'arrivée ni de départ en direct |
| API HTTP d'admission sur le poste | Familière | Deuxième porte d'entrée à sécuriser ; rien ne garantit l'ordre avec les mesures |
| **Messages SIH sur la liaison TLS mutuelle existante** | Même sécurité (certificat), même code, ordre « admission puis mesures » garanti | Un format de plus à valider |

## Conséquences
- Les seuils d'un patient sont ceux de sa pathologie dès l'admission ; sans admission, les seuils par défaut.
  Une mesure peut arriver avant l'admission (deux connexions, 80 ms observés) : elle est jugée tout de suite avec les seuils
  par défaut, puis de nouveau dès que ceux du patient arrivent. Une fausse alerte se ferme alors aussitôt, et rien n'est
  retenu en attendant : une vraie alerte n'est jamais retardée (corrigé le 2026-12-25).
- Une sortie ferme ses alertes et n'est jamais suivie d'une perte de signal (le moniteur est éteint, c'est normal).
- Le simulateur rejoue tout l'état (sorties récentes puis recensement) à chaque reconnexion : le poste se remet
  d'aplomb seul après une coupure ou un redémarrage.
- Tests : `RegistreSejoursTest`, `HopitalSimuleTest`, `CodecAdmissionTest`, `GenerateurPatientsTest`,
  `PathologiesStablesTest`, `TlsMutuelTest.seulLeCertificatDuSihPeutAdmettreOuFaireSortir`, `ContratSejours`.
