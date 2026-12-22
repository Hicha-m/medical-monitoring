# 0026. Interface du poste : gravité par le cadre, paramètre par la couleur, utilisable au téléphone

- Statut : acceptée
- Date : 2026-12-22
- Exigences : hicham : maquette validée, « je ne veux pas régresser en fonctionnalité », « compréhensible et user
  friendly », utilisable sur téléphone

## Contexte
Le rouge voulait dire « valeur haute » et l'orange « valeur basse » : une saturation à 78 %, critique, s'affichait en
orange. Le logo et le titre prenaient la place des commandes. Sur téléphone, le menu occupait le haut de l'écran.

## Décision
| Sujet | Avant | Maintenant |
| --- | --- | --- |
| Couleur d'alerte | sens de l'écart (haute, basse) | **gravité** : critique rouge `!!!`, avertissement jaune `!!`, signal perdu bleu `!` ; le sens est dit par ▲ ▼ et par le texte |
| Couleur d'un chiffre | changeait en alerte | toujours celle du paramètre ; c'est le cadre qui change |
| En-tête | logo et titre | commandes de la vue : filtres des patients, filtres du journal, recherche d'un patient sorti |
| Alerte la plus urgente | une puce parmi les autres | barre sous l'en-tête, dans toutes les vues, avec « Acquitter » |
| Navigation | colonne de 240 px | colonne de 96 px ; en bas de l'écran sous 900 px de large |
| Dossier | une colonne, seuils absents | constantes, tendance et alertes à gauche, seuils et dossier à droite ; une colonne sur téléphone |
| Journal sur téléphone | tableau coupé à droite | un bloc par alerte |

La gravité est doublée par un signe et un mot : elle reste lisible sans distinguer les couleurs. « Réduire les
animations » (réglage du système) arrête le clignotement, réservé aux alertes critiques non acquittées.

Police IBM Plex (licence OFL) servie par le poste : aucune requête vers l'extérieur, CSP inchangée. Ombres et dégradés
des courbes retirés.

## Conséquences
- Toutes les fonctions d'avant restent (`e2e/parcours.js` les vérifie) ; l'administration et la régie prennent les mêmes couleurs.
- « Acquitter » dans la barre ne vaut que pour l'alerte affichée ; dans le dossier, pour toutes celles du patient.
- Non testé avec des soignants, ni sur un vrai téléphone (largeurs de 320 à 1440 px simulées dans Chromium).
