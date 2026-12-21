# 0024. Interopérabilité : lecture en HL7 FHIR R4 et message HL7 v2

- Statut : acceptée
- Date : 2026-12-22
- Exigences : hicham : « interopérabilité HL7/FHIR »

## Contexte
Un dossier patient informatisé doit pouvoir lire nos mesures sans connaître notre API. Le vocabulaire commun existe :
FHIR R4 (REST, JSON) pour les logiciels récents, HL7 v2 pour la plupart des échanges déjà en place à l'hôpital.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| Bibliothèque HAPI FHIR dans le poste | tout le standard | des dizaines de dépendances, contraire à « Java sans framework » |
| Serveur FHIR complet (écriture, recherche, abonnements) | échange dans les deux sens | un projet à lui seul |
| **Lecture seule écrite à la main, vérifiée par le validateur HAPI hors du projet** | petite, sans dépendance, conformité prouvée | périmètre limité |

## Décision
Paquet `interop`, lecture seule, trois ressources : `Patient`, `Encounter` (le séjour), `Observation` (les mesures, profil
*vital signs*, codes LOINC, unités UCUM), et un message HL7 v2.6 `ORU^R01`. Détail : [interoperabilite.md](../interoperabilite.md).

- **Seuils du patient** : `referenceRange` et `interpretation` (N, L, H, LL, HH) utilisent les seuils de sa pathologie.
- **Droit `EXPORTER`** : médecins seulement (ADR 0019) ; chaque export est noté au journal d'audit avec le patient.
- **Minimisation** : numéro de sécurité sociale, adresse, téléphone et proches ne sortent pas : un résultat de mesure
  n'en a pas besoin.
- **Bornes** : 6 h et 1000 observations par requête, et la limite de lectures simultanées de l'historique (P-12).

## Conséquences
- Pas d'écriture, pas d'abonnement, pas d'OAuth2 (SMART on FHIR) : la session du poste protège l'accès.
- L'ORU se télécharge ; il n'est pas envoyé (MLLP) à un vrai système d'information.
- Les admissions gardent notre format (ADR 0017), pas ADT.
- Les données sont fictives, mais un vrai branchement demanderait un cadre légal (RGPD, HDS) et un profil national.

## Mesures
D-34. Réponses réelles du poste passées dans le validateur HAPI FHIR et l'analyseur HAPI HL7 v2 ; il a trouvé un vrai
défaut (`device.display` vide dans l'historique), corrigé. Tests permanents : `ServiceInteropTest`, `RolesTest`.
