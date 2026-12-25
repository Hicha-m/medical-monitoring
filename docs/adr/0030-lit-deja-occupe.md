# 0030. Refuser un deuxième patient sur un lit occupé

- Statut : acceptée (demandée par hicham le 2026-12-24)
- Date : 2026-12-24
- Exigences : F-02, règle RM-10 des consignes

## Contexte
F-02 demande d'**empêcher** deux patients sur le même lit. Jusqu'ici, une admission sur un lit occupé fermait d'office le
séjour en cours. Si le SIH se trompait de lit, un patient présent disparaissait de l'écran avec ses alertes.
Refuser pose le problème inverse : si le message de sortie s'est perdu, le nouveau patient est bloqué alors qu'il est
bien dans le lit, et son moniteur risque de ne plus être écouté.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| Clore l'ancien séjour (avant) | rien à corriger à la main | une erreur de lit fait disparaître un patient présent |
| Refuser et oublier l'admission | simple | sortie perdue : le nouveau patient n'est plus surveillé, et rien ne le débloque |
| **Refuser, garder en attente, prévenir, laisser un soignant trancher** | aucun patient perdu dans les deux cas | un bandeau et une action de plus |
| Libérer le lit après un délai | aucune action | un délai ne dit pas qui est dans le lit |

## Décision
- L'admission est refusée : rien n'est écrit en base, l'occupant garde son séjour, ses seuils et ses alertes. Un transfert vers un
  lit occupé suit la même règle : le patient garde sa place.
- Elle reste **en attente** et s'applique seule dès que le lit se libère : sortie reçue en retard, transfert, ou recensement où l'occupant
  ne figure plus.
- Tous les écrans affichent « Chambre 103, lit A : déjà occupé », dans toutes les vues. Un infirmier ou un médecin (droit
  `LIBERER_LIT`) vérifie dans la chambre puis confirme le départ. Ce n'est possible que si quelqu'un attend ce lit.
- **Le refus ne fait taire personne.** Le moniteur annoncé par le SIH peut parler pour l'occupant ou pour le patient en
  attente, que le poste surveille avec les seuils par défaut (carte « non identifié »).
- Deux patients peuvent échanger leurs lits. Le même patient avec un nouveau numéro de séjour n'est pas un deuxième patient.
- Pendant un recensement, rien n'est annoncé avant la fin : l'occupant peut encore se révéler parti.

## Conséquences
- Audit : `ADMISSION_REFUSEE` (une fois par refus) et `LIT_LIBERE` avec le nom du soignant. `/api/sante` compte `admissionsRefusees`.
- La liste d'attente est en mémoire. Après un redémarrage du poste, le recensement du SIH la reconstitue.
- Un départ confirmé par erreur ne se reprend pas à l'écran : le SIH doit envoyer un nouveau séjour.
- Une rotation de trois lits ou plus, annoncée sans lit vide, reste en attente : il faut une étape par un lit libre.

## Tests
`RegistreSejoursTest` (9 cas), `RecetteDevTest.litOccupeEtEtatsDesMoniteurs` (vrai poste, TLS mutuel, droits par rôle). À rejouer en
démonstration : régie, motif « Message de sortie perdu », « Faire sortir », puis « Admettre un patient » sur ce lit. D-41.
