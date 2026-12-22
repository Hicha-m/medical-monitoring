#!/usr/bin/env bash
# Démonstration en local : lance le poste et le simulateur (avec sa régie) avec les réglages de
# deploiement/demo.properties, et les arrête tous les deux avec Ctrl+C.
#
# Usage : scripts/demo.sh [autre-fichier.properties]
# Prérequis : Java 21, Maven, PostgreSQL démarré (docker compose -f docker-compose.dev.yml up -d).
# Journaux : target/demo/poste.log et target/demo/simulateur.log.
set -euo pipefail
cd "$(dirname "$0")/.."
REGLAGES=${1:-deploiement/demo.properties}
LOGS=target/demo
[ -f "$REGLAGES" ] || { echo "fichier introuvable : $REGLAGES" >&2; exit 2; }
lits=$(sed -n 's/^simulateur\.nombreAppareils=\([0-9]*\).*/\1/p' "$REGLAGES" | tail -1)
lits=${lits:-6}

[ -f target/medical-monitoring.jar ] || mvn -q package -DskipTests
mkdir -p "$LOGS"
dernier=certs/appareils/APP-$(printf '%03d' $((100 + lits))).p12
if [ ! -f certs/serveur.p12 ] || [ ! -f certs/appareils/SIH.p12 ] || [ ! -f "$dernier" ]; then
  ./scripts/generer-certificat.sh "$lits"
fi

pids=()
arreter() {
  trap - EXIT INT TERM
  # Le simulateur d'abord : le poste enregistre les dernières mesures avant de s'arrêter.
  for ((i = ${#pids[@]} - 1; i >= 0; i--)); do kill "${pids[i]}" 2>/dev/null || true; wait "${pids[i]}" 2>/dev/null || true; done
}
trap arreter EXIT
trap 'exit 0' INT TERM

lancer() {   # lancer <journal> <classe> <texte attendu dans le journal>
  # set -m : chaque programme a son groupe, Ctrl+C ne les tue pas directement, arreter() les ferme dans l'ordre.
  set -m
  java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "target/medical-monitoring.jar:target/lib/*" \
    "$2" "$REGLAGES" > "$LOGS/$1.log" 2>&1 &
  local pid=$!
  set +m
  pids+=("$pid")
  for _ in $(seq 60); do
    grep -q "$3" "$LOGS/$1.log" && return
    kill -0 "$pid" 2>/dev/null || break
    sleep 0.5
  done
  echo "$1 n'a pas démarré :" >&2; tail -20 "$LOGS/$1.log" >&2; exit 1
}
lancer poste com.medmon.app.Application "Tableau de bord :"
lancer simulateur com.medmon.simulateur.Simulateur "Régie"

echo
echo "Tableau de bord : https://localhost:8443/"
echo "Régie           : https://localhost:8444/"
# Les mots de passe ne sont affichés qu'à la création des comptes ; pour en choisir un autre : voir README, « Comptes ».
grep -h -B2 "mot de passe :" "$LOGS/poste.log" "$LOGS/simulateur.log" | grep -v "^--" || true
echo
echo "Ctrl+C pour tout arrêter."
while kill -0 "${pids[0]}" 2>/dev/null && kill -0 "${pids[1]}" 2>/dev/null; do sleep 1; done
echo "Un des deux programmes s'est arrêté : voir $LOGS/." >&2
