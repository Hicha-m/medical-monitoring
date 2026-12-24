# 0035. Bilan du séjour en PDF, écrit sans bibliothèque

- Statut : acceptée (demande de hicham, 2026-12-24 : « CSV ou PDF »)
- Date : 2026-12-24
- Exigences : F18 ; F-21 des consignes

## Contexte
Le médecin doit pouvoir sortir le bilan d'un patient pour le dossier ou une transmission. FHIR et HL7
([ADR 0024](0024-interoperabilite-fhir-hl7.md)) s'adressent à des logiciels, pas à un lecteur.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| CSV | très simple | ni courbe ni mise en page ; un tableur modifie le fichier sans trace ; doublon avec FHIR pour les chiffres |
| PDF par une bibliothèque (PDFBox, iText) | complet | plusieurs Mo de dépendances à suivre pour une page de texte et de traits |
| Impression par le navigateur | rien à écrire côté serveur | rendu variable, export non tracé par le poste |
| **PDF écrit par le poste (PDF 1.4, polices standard)** | aucune dépendance, même rendu partout, export tracé | texte limité aux caractères windows-1252 |

## Décision
- `/api/export/bilan?sejour=` : identité, motif, constantes (minimum, moyenne, maximum), courbes, alertes et acquittements.
- **Mêmes règles que FHIR** : droit `EXPORTER` (médecin), chaque export au journal d'audit (`EXPORT_PDF`). Ni numéro de
  sécurité sociale, ni adresse, ni téléphone, ni personne à prévenir. Le pied de page porte le compte et l'heure de l'export.
- Séjour en cours : bilan provisoire, qui commence à la première mesure reçue. Séjour terminé : bilan déjà calculé à la sortie.

## Conséquences
- Un caractère hors windows-1252 est remplacé par « ? » : à revoir si des noms dans d'autres alphabets arrivent.
- Le fichier n'est ni signé ni chiffré : une fois téléchargé, le poste ne le protège plus.
- Les courbes ECG et pouls n'y sont pas, elles ne sont pas enregistrées ([ADR 0034](0034-courbes-en-direct.md)).

## Mesures
D-46. `BilanPdfTest`, `BilanProvisoireTest`, `RolesTest`.
