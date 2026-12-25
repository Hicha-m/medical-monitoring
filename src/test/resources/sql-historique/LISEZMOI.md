Chaque version du schéma livrée avant les migrations numérotées, copiée telle quelle de l'historique Git (`rang-commit.sql`).
`MigrationsTest` crée une base avec chacune, la remplit, puis vérifie que la migration 001 la complète sans perdre de ligne.
Ne pas modifier.
