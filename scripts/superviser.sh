#!/usr/bin/env bash
# Vérifie un poste de l'extérieur : scripts/superviser.sh https://adresse-du-poste
# À lancer depuis une AUTRE machine que le poste (cron, GitHub Actions) : un poste éteint ne peut pas prévenir.
# Code de sortie : 0 tout va bien, 1 dégradé (à regarder), 2 en panne ou injoignable. Voir docs/supervision.md.
# ESSAIS (3) et PAUSE (20 s) : une coupure réseau d'un instant ne donne pas de fausse alerte.
# OPTIONS_CURL : ex. « -k » pour un certificat de développement.
set -uo pipefail
[ $# -eq 1 ] || { echo "usage : $0 https://adresse-du-poste" >&2; exit 64; }
url=${1%/}/api/sante
corps=$(mktemp); trap 'rm -f "$corps"' EXIT
for i in $(seq 1 "${ESSAIS:-3}"); do
  [ "$i" = 1 ] || sleep "${PAUSE:-20}"
  # shellcheck disable=SC2086
  code=$(curl -sS ${OPTIONS_CURL:-} -m 15 -o "$corps" -w '%{http_code}' "$url" 2>/dev/null) || code=000
  [ "$code" = 200 ] && break
done
statut=$(grep -o '"statut":"[A-Z]*"' "$corps" | cut -d'"' -f4)
problemes=$(grep -o '"problemes":\[[^]]*\]' "$corps" | cut -d'[' -f2 | tr -d ']"' | sed 's/,/, /g')
case "$code/$statut" in
  200/OK) echo "OK"; exit 0 ;;
  200/DEGRADE) echo "DEGRADE : $problemes"; exit 1 ;;
  200/) echo "OK (version du poste sans diagnostic)"; exit 0 ;;
  */PANNE) echo "PANNE : $problemes"; exit 2 ;;
  *) echo "INJOIGNABLE : réponse HTTP $code"; exit 2 ;;
esac
