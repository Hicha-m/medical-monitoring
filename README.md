# medical-monitoring

Surveillance de patients en temps réel : des appareils (simulés) envoient les paramètres vitaux
par sockets TLS à un programme Java unique qui lève les alertes, enregistre l'historique
et sert le tableau de bord (HTML + JS vanilla, mises à jour par SSE).

Java 21, Maven, sans framework.

## Démarrage rapide

```bash
./scripts/generer-certificat.sh      # certificat TLS de développement
docker compose up -d postgres        # base PostgreSQL
mvn package
```

Documentation : [protocole des appareils](docs/protocole.md).
