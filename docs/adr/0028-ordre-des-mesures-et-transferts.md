# 0028. Ordre des mesures, un appareil par patient, transferts

- Statut : acceptée (à relire par l'équipe avec la PR)
- Date : 2026-12-23
- Exigences : F3, F4, F8, N4 ; recette DEV-02, DEV-03 et DEV-06 ([recette.md](../recette.md))

## Contexte
La recette des consignes, rejouée contre le vrai poste, a trouvé trois défauts :

1. Un appareil avec un certificat valide mais **affecté à personne** pouvait écrire dans le dossier d'un patient admis
   ailleurs. Après un transfert, l'ancien moniteur aussi.
2. Une mesure **en double** était enregistrée deux fois, et une mesure **en retard** remplaçait la valeur affichée et
   pouvait fermer une alerte.
3. Un **transfert** changeait la chambre du séjour sans garder l'ancienne, et l'alerte restait dans l'ancienne chambre.

## Options étudiées
| Question | Options | Choix |
| --- | --- | --- |
| Qui peut parler pour un patient admis ? | tout appareil certifié / **l'appareil désigné par l'admission** | Seul le SIH décide de l'association |
| Reconnaître un doublon | numéro de séquence (protocole v2) / **même patient, paramètre et horodatage** | Pas de changement de protocole ; le poste refuse déjà toute mesure de plus de 30 s, donc 40 horodatages gardés suffisent à 1 Hz |
| Mesure en retard | refusée / **gardée dans la courbe et l'historique, sans effet sur la valeur ni les alertes** | Rien n'est perdu, rien ne recule |
| Horloge d'un moniteur reculée | tout devient « en retard » / **après 5 s de mesures toutes en retard, on repart de la nouvelle heure** | Sinon le patient ne serait plus surveillé |
| Garder le parcours | colonnes « précédente chambre » / **table `mouvement`** | Une ligne par place occupée, autant de transferts que nécessaire |

## Décision
- `ControlesMesures` : pour un patient admis, seul l'appareil de son séjour est accepté. Les autres sont refusés et comptés
  dans `incoherencesPatient`. Un patient non admis garde la règle d'avant (premier appareil qui parle).
- `PipelineTraitement` : ordre tenu par série (patient, paramètre), sous le verrou de la série. Compteurs `doublonsIgnores`
  et `mesuresTardives` dans `/api/sante`.
- Transfert : le SIH renvoie l'admission du même séjour avec la nouvelle place. Le poste ajoute un `mouvement`, note
  `TRANSFERT` au journal d'audit, et déplace alertes ouvertes, dernières valeurs et courbes. Les écrans déplacent la carte.
  `GET /api/sejours/mouvements?sejour=ID` donne le parcours, visible dans le dossier dès qu'il y a eu un transfert.
- Régie : bouton « Transférer » vers le premier lit libre (`POST /api/transferer`).

## Conséquences
- Un moniteur remplacé **sans que le SIH soit prévenu** est refusé : le patient passe en « signal perdu » jusqu'au
  message du SIH. C'est voulu : mieux vaut une perte visible qu'une mesure attribuée au mauvais patient.
- Sans numéro de séquence, le poste ne sait pas **combien** de mesures ont été perdues, seulement que le signal manque.
- Une alerte déplacée garde son heure de début ; sa chambre devient la nouvelle, l'ancienne se lit dans les mouvements.
- Une mesure en retard ne lève pas d'alerte : si elle était anormale, on la voit sur la courbe seulement.

## Mesures
Avant : 4 échecs sur 10 dans `RecetteDevTest` (dont un dû au test lui-même) ; après : 10 sur 10. `PipelineTraitementTest` (3 cas
d'ordre), `ContratSejours`, `HopitalSimuleTest.transfertVersUnLitVide`, étape 14 bis de `e2e/parcours.js` (transfert
pendant un arrêt cardiaque). Coût sur le chemin rapide : [bancs/campagnes.md](../bancs/campagnes.md). D-39.
