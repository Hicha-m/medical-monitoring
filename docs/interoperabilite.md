# Interopérabilité (HL7 FHIR R4 et HL7 v2)

Lecture seule, pour un compte **médecin** connecté (droit `EXPORTER`). Chaque appel qui contient un patient est noté au
journal d'audit. Choix et limites : [ADR 0024](adr/0024-interoperabilite-fhir-hl7.md). `interop.active=false` retire ces routes.

Le plus simple : ouvrir le détail d'un patient, section « Exporter ».

| Requête | Réponse |
| --- | --- |
| `GET /fhir/metadata` | `CapabilityStatement` : ce que le poste sait faire |
| `GET /fhir/Patient`, `/fhir/Patient/{ipp}` | patients présents, ou un patient |
| `GET /fhir/Patient/{ipp}/$everything` | patient, séjour et dernières constantes |
| `GET /fhir/Encounter?patient={ipp}` | séjour en cours |
| `GET /fhir/Observation/$lastn?patient={ipp}` | dernière valeur de chaque paramètre |
| `GET /fhir/Observation?patient={ipp}&code=8867-4&date=ge…&date=le…&_count=100` | historique : 10 min par défaut, 6 h et 1000 résultats au plus |
| `GET /hl7/oru?patient={ipp}` | dernières constantes en message HL7 v2.6 `ORU^R01` |

Les erreurs FHIR sont des `OperationOutcome` (400, 404).

## Codes

| Paramètre | LOINC | Unité UCUM |
| --- | --- | --- |
| Fréquence cardiaque | 8867-4 | `/min` |
| Saturation en oxygène | 2708-6 (profil), 59408-5 (oxymètre) | `%` |
| Pression artérielle | 85354-9, composantes 8480-6 (systolique) et 8462-4 (diastolique) | `mm[Hg]` |
| Fréquence respiratoire | 9279-1 | `/min` |
| Température | 8310-5 | `Cel` |

## Vérification de la conformité

Le projet n'embarque pas de bibliothèque HL7. La conformité a été vérifiée le 22/12/2026 **hors du projet**, sur les
réponses du poste en marche avec 12 patients :
@@RES@@
