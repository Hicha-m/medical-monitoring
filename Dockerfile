# Image du poste de surveillance medical-monitoring (Java 21, sans framework).
# Construire : docker build -t medical-monitoring .
# Déployer   : voir docs/deploiement.md (docker compose).

# ---- 1. Compilation (Maven) : les tests tournent à part, sur la machine du développeur ----
FROM maven:3.9.16-eclipse-temurin-21 AS compilation
WORKDIR /src
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -q -DskipTests package

# ---- 2. Exécution : JRE seul, utilisateur sans privilège ----
FROM eclipse-temurin:21.0.13.1_2-jre
# openssl, keytool et curl sont déjà dans l'image de base.
RUN useradd --system --uid 10001 --home-dir /app medmon \
 && mkdir -p /app/donnees /certs /appareils /autorite && chown medmon /app/donnees /certs /appareils /autorite
WORKDIR /app
COPY --from=compilation /src/target/medical-monitoring.jar /app/medical-monitoring.jar
COPY --from=compilation /src/target/lib /app/lib
COPY docker/entrypoint.sh docker/certificats.sh /app/
ENV MEDMON_TLS_KEYSTORE=/certs/serveur.p12 \
    MEDMON_TLS_TRUSTSTORE=/certs/autorite.p12 \
    MEDMON_WEB_COMPTES=/app/donnees/comptes.properties \
    MEDMON_DB_CHIFFREMENT_FICHIERCLE=/app/donnees/cle-donnees.key \
    MEDMON_SIMULATEUR_DOSSIERCERTIFICATS=/appareils
HEALTHCHECK --interval=10s --timeout=3s --start-period=20s --retries=6 \
  CMD curl -fsk -o /dev/null https://127.0.0.1:8443/api/sante || exit 1
USER medmon
EXPOSE 8443 9443
ENTRYPOINT ["/app/entrypoint.sh"]
CMD ["poste"]
