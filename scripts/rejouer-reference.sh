#!/usr/bin/env bash
# Rejoue le jeu de données de référence des consignes (reference-v1/) devant un écran : lance un poste à part (base SQLite
# neuve, certificats propres dans target/rejeu), puis les scénarios demandés, et garde le poste ouvert jusqu'à Ctrl+C.
#
# Usage : scripts/rejouer-reference.sh [vitesse : 1, 2 ou 4] [scénario...]   (tous, à la vitesse 1, par défaut)
#         scénarios : REF-REA-6 LOAD-16 MAP-01 TECH-01, une minute chacun à la vitesse 1
# Prérequis : Java 21, Maven, ports 8443 et 9443 libres. La vérification automatique est dans RejeuReferenceTest.
set -euo pipefail
cd "$(dirname "$0")/.."
VITESSE=${1:-1}; [ $# -eq 0 ] || shift
[ $# -gt 0 ] || set -- REF-REA-6 LOAD-16 MAP-01 TECH-01
D=target/rejeu
mvn -q package -DskipTests
mkdir -p "$D"
if [ ! -f "$D/certs/appareils/SIH.p12" ]; then
  MEDMON_CERTS_DIR=$D/certs MEDMON_CERTS_NOMS="$(printf 'SYN-REA-MON-%03d ' $(seq 6)) $(printf 'LOAD-MON-%03d ' $(seq 16))" scripts/generer-certificat.sh 0
fi
rm -f "$D"/rejeu.db*
cat > "$D/rejeu.properties" <<FIN
db.type=sqlite
db.url=jdbc:sqlite:$D/rejeu.db
db.chiffrement.fichierCle=$D/cle.key
web.comptes=$D/comptes.properties
tls.keystore=$D/certs/serveur.p12
tls.truststore=$D/certs/autorite.p12
simulateur.dossierCertificats=$D/certs/appareils
FIN
CP="target/medical-monitoring.jar:target/lib/*"
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "$CP" com.medmon.app.Application "$D/rejeu.properties" > "$D/poste.log" 2>&1 &
poste=$!
trap 'kill $poste 2>/dev/null; wait $poste 2>/dev/null || true' EXIT
trap 'exit 0' INT TERM
for _ in $(seq 60); do
  grep -q "Tableau de bord :" "$D/poste.log" && break
  kill -0 $poste 2>/dev/null || { tail -20 "$D/poste.log" >&2; exit 1; }
  sleep 0.5
done
echo "Tableau de bord : https://localhost:8443/"
[ -s "$D/acces.txt" ] || grep -B2 "mot de passe :" "$D/poste.log" | grep -v "^--" > "$D/acces.txt" || true
cat "$D/acces.txt"
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "$CP" com.medmon.simulateur.RejeuReference "$D/rejeu.properties" "$VITESSE" "$@"
echo "Rejeu terminé. Ctrl+C pour arrêter le poste."
wait $poste
