# Jeu de données de référence V1 (copie)

Copie exacte de `data/reference-v1` du dépôt des consignes (`simulation-remote-medical-monitoring`, commit `aaca894`), dont le README
décrit chaque colonne. Ne pas modifier ici : `SHA256SUMS` est vérifié par les tests. Rejeu : [docs/jeu-de-reference.md](../docs/jeu-de-reference.md).

- `synthetic/` : valeurs inventées pour tester le transport et l'affichage. Elles ne servent **jamais** à fixer un seuil.
- `mimic/map01_movements.csv` : 4 lignes de [MIMIC-IV Demo 2.2](https://doi.org/10.13026/dp1f-ex47) (Johnson et al., PhysioNet), base
  dé-identifiée, licence ODbL 1.0. Les lits cibles sont fictifs.
- L'enregistrement Barcelona SICU n'est pas copié : le jeu d'origine n'en contient que la référence.
