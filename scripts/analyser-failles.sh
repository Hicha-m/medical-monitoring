#!/usr/bin/env bash
# Failles connues (CVE) dans nos dépendances Java et nos images Docker : tableaux Markdown sur la sortie standard.
# Notre image contient les jar du poste : les dépendances d'exécution sont donc analysées avec elle.
# Simple rapport (docs/qualite.md) : une faille trouvée ne fait jamais échouer ; seule une analyse impossible le fait.
# Usage : scripts/analyser-failles.sh [dossier des rapports détaillés]      (exige docker et jq)
# IMAGE_POSTE=medical-monitoring:local : analyse cette image déjà construite au lieu d'en construire une.
set -euo pipefail
cd "$(dirname "$0")/.."
SORTIE=$(mkdir -p "${1:-target/failles}" && realpath "${1:-target/failles}")
# Version et empreinte fixes : une image republiée sous le même nom serait refusée.
GRYPE=ghcr.io/anchore/grype:v0.124.0@sha256:4a04a5aa499cf7b31034a7a64adc098d642ab35b76535db878503dfacf8e9a77
POSTE=${IMAGE_POSTE:-medical-monitoring:analyse}
grype() { docker run --rm -v grype-base:/base -e GRYPE_DB_CACHE_DIR=/base "$@"; }
rapport() { echo "$SORTIE/$(echo "$1" | tr '/:' '--')"; }

[ -n "${IMAGE_POSTE:-}" ] || docker build -q -t "$POSTE" . >&2
mapfile -t images < <(echo "$POSTE"; sed -nE 's/^ *image: ([a-z/]+:[0-9][^ ]*).*/\1/p' docker-compose.yml | sort -u)
grype "$GRYPE" -q db update >&2

analyser() {   # l'image passe par un fichier : l'outil n'a pas accès au démon Docker de la machine
  local r; r=$(rapport "$1")
  docker image inspect "$1" >/dev/null 2>&1 || docker pull -q "$1" >&2
  docker save "$1" -o "$r.tar"; chmod 644 "$r.tar"
  grype -e GRYPE_DB_AUTO_UPDATE=false -v "$r.tar:/image.tar:ro" "$GRYPE" -q -o json docker-archive:/image.tar > "$r.json"
  rm -f "$r.tar"
}
taches=()
for image in "${images[@]}"; do ( set -e; analyser "$image" ) & taches+=($!); done
for t in "${taches[@]}"; do wait "$t"; done   # une analyse impossible arrête tout ici

echo "## Failles connues, au $(date +%F)"
echo "| Image | Critiques | Élevées | Moyennes | Autres | Critiques ou élevées avec correctif |"
echo "| --- | --- | --- | --- | --- | --- |"
for image in "${images[@]}"; do
  jq -r --arg image "$image" '
    [.matches[] | {g: .vulnerability.severity, corrige: (.vulnerability.fix.state == "fixed")}] as $m
    | def n(g): [$m[] | select(.g == g)] | length;
    "| `\($image)` | \(n("Critical")) | \(n("High")) | \(n("Medium")) | \(($m | length) - n("Critical") - n("High") - n("Medium")) | \([$m[] | select(.corrige and (.g == "Critical" or .g == "High"))] | length) |"' "$(rapport "$image").json"
done

echo; echo "### À corriger : critiques ou élevées, avec un correctif publié"
echo "| Image | Faille | Gravité | Composant | Version | Corrigée en |"
echo "| --- | --- | --- | --- | --- | --- |"
for image in "${images[@]}"; do
  jq -r --arg image "$image" '
    [.matches[] | select(.vulnerability.fix.state == "fixed" and (.vulnerability.severity == "Critical" or .vulnerability.severity == "High"))
     | "| `\($image)` | \(.vulnerability.id) | \(if .vulnerability.severity == "Critical" then "critique" else "élevée" end) | \(.artifact.name) | \(.artifact.version) | \(.vulnerability.fix.versions | join(", ")) |"]
    | unique[]' "$(rapport "$image").json"
done
