# 0025. Seuils d'alerte réglables patient par patient

- Statut : acceptée, complétée par l'[ADR 0027](0027-seuils-du-service.md) (seuils de tout le service)
- Date : 2026-12-22
- Exigences : hicham : « je ne vois pas les seuils pour pouvoir régler les alertes selon tel critère » ; ne pas créer
  de fatigue d'alarme (ADR 0006)

## Contexte
Les seuils venaient de la configuration, puis de la pathologie (ADR 0017). Aucun écran ne permettait de les changer : un
patient stable juste au-delà de sa limite sonnait tout son séjour, et la seule issue était d'acquitter sans arrêt.

## Options étudiées
| Question | Options | Choix |
| --- | --- | --- |
| Portée du réglage | tout le service / la pathologie / **le séjour du patient** | Un réglage ne touche que ce patient, et ne le suit pas dans un séjour suivant |
| Qui règle ? | tous les soignants / **le médecin** | Changer un seuil change ce qui sonne : droit `REGLER_SEUILS`. L'infirmier voit les seuils et qui les a changés |
| Base en panne | appliquer quand même / **refuser** | Un réglage perdu au redémarrage serait pire qu'un refus affiché |
| Que peut-on saisir ? | tout / **des bornes contrôlées** | Voir ci-dessous |

## Décision
Table `reglage_seuil`, une ligne par séjour et paramètre. Ordre : configuration, puis pathologie, puis réglage. Une
nouvelle admission ou un recensement du SIH recalcule les seuils sans effacer le réglage.

`POST /api/seuils/patient` enregistre, applique tout de suite (la dernière mesure est jugée de nouveau), note
`REGLAGE_SEUIL` au journal d'audit et renvoie le séjour à tous les écrans (événement SSE `sejour`). `retablir=1` revient aux seuils de la pathologie.

Contrôles, faits par la page puis refaits par le serveur (`ReglageSeuil.verifier`) :
- limite basse sous la limite haute, limites critiques à l'extérieur de la plage ;
- valeurs que le capteur sait mesurer ;
- une limite critique peut être déplacée, **pas supprimée**.

La page montre l'échelle (critique, alerte, normal) et ce que donnerait la valeur actuelle du patient avec la saisie.

## Conséquences
- On peut encore élargir une plage au point qu'une alerte n'arrive plus que tard : c'est une décision médicale, tracée et
  visible (« réglé » sur la carte), pas empêchée.
- Deux médecins qui règlent en même temps le même paramètre : le dernier enregistré gagne, les deux sont au journal.
- Le bilan d'un séjour terminé montre les derniers seuils réglés, pas leur historique (il est au journal d'audit).
- La régie est un programme séparé : elle continue d'afficher les seuils de la pathologie, pas le réglage du médecin.

## Mesures
`RegistreSejoursTest` (priorité, redémarrage, recensement, refus, base en panne), `RolesTest` (droits, audit, CSRF),
`ContratChiffrement` (PostgreSQL et SQLite), étape 11 bis de `e2e/parcours.js`. D-36.
