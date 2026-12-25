#!/usr/bin/env bash
# Délai d'affichage d'une alerte (ADR 0033) : lance le vrai poste sur une base jetable, puis com.medmon.banc.BancAlertes.
# Usage : scripts/banc-alertes.sh <etiquette> [patients, défaut 500]     (environ 1 min ; ports 9543 et 8543)
#   JAR=<autre>.jar  : mesurer une autre version du poste avec la même sonde.
set -euo pipefail
cd "$(dirname "$0")/.."
ETIQUETTE=$1; N=${2:-500}; JAR=${JAR:-target/medical-monitoring.jar}
BASE=medmon_banc_alertes
export PGPASSWORD=medmon
sql() { psql -h localhost -U medmon -d postgres -qc "$1"; }
sql "DROP DATABASE IF EXISTS $BASE"; sql "CREATE DATABASE $BASE"
CONF=$(mktemp --suffix=.properties)
cat > "$CONF" <<P
db.url=jdbc:postgresql://localhost:5432/$BASE
web.connexion=desactivee
reception.certificatClient=desactive
web.port=8543
reception.port=9543
reception.delaiInactiviteMs=0
alertes.delaiPerteSignalMs=0
alertes.delaiPerteSignalMs.TEMPERATURE=0
P
java -Xmx1g -cp "$JAR:target/lib/*" com.medmon.app.Application "$CONF" > "target/banc-alertes-$ETIQUETTE.log" 2>&1 &
APP=$!
trap 'kill $APP 2>/dev/null || true; wait $APP 2>/dev/null || true; rm -f "$CONF"; sql "DROP DATABASE IF EXISTS $BASE"' EXIT
for _ in $(seq 1 30); do grep -q "Tableau de bord" "target/banc-alertes-$ETIQUETTE.log" && break; sleep 1; done
java -cp "target/medical-monitoring.jar:target/lib/*" com.medmon.banc.BancAlertes "$CONF" "$N" "$ETIQUETTE" 2>/dev/null
