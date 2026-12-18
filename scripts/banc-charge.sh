#!/usr/bin/env bash
# Banc de charge de bout en bout : lance le vrai poste de surveillance (Application) avec des réglages
# donnés, puis la sonde (appareils simulés + lecteur du flux SSE). Une ligne est ajoutée à docs/bancs/charge.csv.
#
# Usage : scripts/banc-charge.sh <etiquette> <appareils> <periodeMs> [cle=valeur ...]
#   ex. : scripts/banc-charge.sh lots-1000 1000 1000 db.ecriture.mode=lots
#   Variables : DUREE (s, défaut 40), CHAUFFE (s, défaut 15), CLIENT_LENT (true/false), XMX (défaut 1g)
set -euo pipefail
cd "$(dirname "$0")/.."
ETIQUETTE=$1; N=$2; PERIODE=$3; shift 3
DUREE=${DUREE:-40}; CHAUFFE=${CHAUFFE:-15}; CLIENT_LENT=${CLIENT_LENT:-false}; XMX=${XMX:-1g}
CP="target/medical-monitoring.jar:target/lib/*"
CONF=$(mktemp --suffix=.properties)
for kv in "$@"; do echo "$kv" >> "$CONF"; done

# Base vide pour chaque essai
if grep -q "db.type=sqlite" "$CONF"; then rm -f target/charge.db*; echo "db.url=jdbc:sqlite:target/charge.db" >> "$CONF";
elif ! grep -q "db.type=memoire" "$CONF"; then PGPASSWORD=medmon psql -h localhost -U medmon -d medmon -qc 'TRUNCATE mesure, alerte' 2>/dev/null || true; fi

java -Xmx"$XMX" -cp "$CP" com.medmon.app.Application "$CONF" > "target/banc-$ETIQUETTE.log" 2>&1 &
APP=$!
trap 'kill $APP 2>/dev/null || true; rm -f "$CONF"' EXIT
for _ in $(seq 1 30); do grep -q "Tableau de bord" "target/banc-$ETIQUETTE.log" && break; sleep 1; done

java -Xmx2g -cp "$CP" com.medmon.banc.SondeCharge "$CONF" "$N" "$PERIODE" "$DUREE" "$CHAUFFE" "$CLIENT_LENT" "$ETIQUETTE" \
  2>/dev/null | grep -v '^Picked' | tail -1
