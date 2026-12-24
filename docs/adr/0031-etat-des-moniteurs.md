# 0031. État des moniteurs, déduit et non stocké

- Statut : acceptée (demandée par hicham le 2026-12-24)
- Date : 2026-12-24
- Exigences : F-04

## Contexte
F-04 demande un état explicite par moniteur : disponible, associé, connecté, déconnecté ou en panne. Le poste connaissait
déjà les affectations, les connexions et les pertes de signal, mais ne les montrait pas ensemble.

## Options étudiées
| Question | Options | Choix |
| --- | --- | --- |
| Où est l'état ? | table mise à jour à chaque événement / **calcul à chaque demande** | Un état stocké peut contredire la réalité après une panne ; le calcul, non |
| « En panne » | tout ce qui ne marche pas / **relié, mais une mesure attendue manque** | On ne cherche pas au même endroit : la prise et le réseau, ou le capteur |
| Quels moniteurs lister ? | liste saisie à la main / **ceux déjà affectés à un patient ou vus sur le réseau** | Rien à saisir |

## Décision
Un moniteur a un seul état, le premier qui s'applique :

| État | Règle |
| --- | --- |
| Déconnecté | affecté à un patient et sans liaison avec le poste, ou certificat révoqué |
| En panne | relié, mais un paramètre est en perte de signal, ou aucune mesure depuis la connexion (appareil figé) |
| Associé | affecté à un patient, première connexion ou première mesure attendue (60 s au plus pour se connecter) |
| Connecté | affecté à un patient, toutes ses mesures arrivent |
| Disponible | affecté à personne, allumé ou en veille |

- Vue « Moniteurs » du poste (`/#moniteurs`, infirmier et médecin), relue toutes les 2 s : ce qui demande une action est en haut.
- `GET /api/moniteurs`. Aucune table ajoutée ; la dernière place d'un moniteur vient de la table `mouvement`.

## Conséquences
- Juste après une coupure, une mesure lente (température, une par minute) n'est pas comptée comme une panne avant son propre délai.
- Un moniteur neuf, jamais branché ni affecté, n'apparaît pas. Un moniteur retiré du service reste « disponible, en veille ».
- « En panne » signifie « une mesure manque ». Le poste ne distingue pas un capteur débranché d'un capteur cassé.

## Tests
`MoniteursTest` (règle, cas par cas), `RecetteDevTest.litOccupeEtEtatsDesMoniteurs` (les cinq états à la suite, sur de vraies connexions). D-42.
