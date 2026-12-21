#!/usr/bin/env bash
# Point d'entrée de l'image medical-monitoring.
#   poste               (défaut) le poste de surveillance : réception TLS + tableau de bord HTTPS
#   simulateur          les appareils simulés (MEDMON_SIMULATEUR_*)
#   compte <identifiant> [infirmier|medecin|admin]  crée un compte ou change son mot de passe (demandé au clavier)
#   certificats         crée les certificats manquants (voir certificats.sh)
set -euo pipefail
CP="/app/medical-monitoring.jar:/app/lib/*"
JAVA_OPTS=${JAVA_OPTS:-"-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"}
commande=${1:-poste}; [ $# -gt 0 ] && shift

# Un seul mot de passe pour les fichiers de certificats du déploiement.
if [ -n "${MEDMON_TLS_MOTDEPASSE:-}" ]; then
  export MEDMON_TLS_KEYSTORE_MOTDEPASSE=${MEDMON_TLS_KEYSTORE_MOTDEPASSE:-$MEDMON_TLS_MOTDEPASSE}
  export MEDMON_TLS_TRUSTSTORE_MOTDEPASSE=${MEDMON_TLS_TRUSTSTORE_MOTDEPASSE:-$MEDMON_TLS_MOTDEPASSE}
fi

case "$commande" in
  poste)
    comptes=${MEDMON_WEB_COMPTES:-/app/donnees/comptes.properties}
    # Premier lancement : compte initial depuis l'environnement, s'il est fourni (sinon : commande « compte »).
    if [ ! -f "$comptes" ] && [ -n "${MEDMON_COMPTE_INITIAL:-}" ] && [ -n "${MEDMON_COMPTE_INITIAL_MOTDEPASSE:-}" ]; then
      printf '%s\n' "$MEDMON_COMPTE_INITIAL_MOTDEPASSE" | java -cp "$CP" com.medmon.securite.OutilCompte "$MEDMON_COMPTE_INITIAL" "$comptes"
    fi
    exec java $JAVA_OPTS -cp "$CP" com.medmon.app.Application "$@" ;;
  simulateur)
    exec java $JAVA_OPTS -cp "$CP" com.medmon.simulateur.Simulateur "$@" ;;
  compte)
    [ $# -ge 1 ] || { echo "Usage : compte <identifiant> [infirmier|medecin|admin]" >&2; exit 2; }
    exec java -cp "$CP" com.medmon.securite.OutilCompte "$1" "${MEDMON_WEB_COMPTES:-/app/donnees/comptes.properties}" ${2:+"$2"} ;;
  certificats)
    exec /app/certificats.sh ;;
  *)
    exec "$commande" "$@" ;;
esac
