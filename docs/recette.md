# Recette DEV-01 à DEV-10

Matrice de l'étape 6 des consignes. Chaque ligne est un test de `RecetteDevTest` : le **vrai poste** est lancé, deux moniteurs et le
SIH lui parlent en TLS mutuel, les résultats sont lus par l'API HTTPS et en base (SQLite). Seuls les délais d'alerte sont raccourcis.

« Avant » : version `303424d` de `main`, le 2026-12-23. « Après » : avec l'[ADR 0028](adr/0028-ordre-des-mesures-et-transferts.md).

| ID | Scénario | Résultat attendu | Avant | Après |
| --- | --- | --- | --- | --- |
| DEV-01 | Deux moniteurs transmettent en même temps | données liées aux bons patients | conforme | conforme |
| DEV-02 | Appareil inconnu | message refusé | **défaut** : un appareil certifié mais affecté à personne écrivait dans le dossier d'un patient | conforme : refusé et compté |
| DEV-03 | Mesure tardive, doublon | historique conservé, dernière valeur non régressée | **défaut** : doublon enregistré deux fois, valeur actuelle remplacée par l'ancienne | conforme |
| DEV-04 | Capteur déconnecté | état technique distinct d'une alarme physiologique | conforme (`SIGNAL_PERDU`) | conforme |
| DEV-05 | Alarme acquittée encore active | toujours visible comme active | conforme | conforme |
| DEV-06 | Transfert pendant une alarme | nouvelle affectation historisée, pas de mélange | **défaut** : ancienne place perdue, ancien moniteur encore accepté | conforme |
| DEV-07 | Perte réseau | flux indisponible, reprise contrôlée | conforme | conforme |
| DEV-08 | Redémarrage du serveur | données retrouvées | conforme | conforme |
| DEV-09 | Accès non autorisé | refusé par le serveur et journalisé | conforme | conforme |
| DEV-10 | Rejeu identique | chronologie reproductible | conforme | conforme |

## Rejouer
```bash
mvn test -Dtest=RecetteDevTest          # cette matrice, environ 30 s
mvn package                             # tous les tests, environ 290 ; PostgreSQL doit être démarré, sinon ses tests sont sautés
node e2e/parcours.js target/parcours    # la même histoire à l’écran, 24 étapes, environ 4 min
```
Les deux premières lignes tournent sur chaque pull request (`.github/workflows/tests.yml`), avec une recherche de secrets dans tout
l'historique ; un test sauté y compte comme un échec.

## Ce que la recette ne prouve pas
- Le nombre de mesures perdues pendant un redémarrage **du poste** : il est compté pour une coupure du moniteur (DEV-07), mais
  le compte est en mémoire ([ADR 0032](adr/0032-numero-de-sequence.md)).
- Un transfert entre **deux postes** : tous les services simulés sont suivis par le même programme.
- L'heure de réception et l'heure d'écriture ne sont pas enregistrées, seule l'heure de mesure l'est.
- La matrice n'a pas été rejouée dans Docker ; l'essai d'exploitation y vérifie admissions, sauvegarde, panne et reprise.
