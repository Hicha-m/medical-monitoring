#!/usr/bin/env bash
# Matrice de connectivité du déploiement Docker (docs/deploiement.md, section 12) : qui peut joindre qui, vérifié depuis
# chaque conteneur en marche. Lecture seule. Un refus n'est compté que si la cible répond par ailleurs : on teste son
# adresse IP, pas son nom, pour prouver que c'est la route qui manque et pas le service.
# Usage : scripts/verifier-reseau.sh        (le profil simulateur doit être démarré)
set -euo pipefail
cd "$(dirname "$0")/.."
export COMPOSE_PROFILES="${COMPOSE_PROFILES:-simulateur}"
ecarts=0
projet=$(docker compose config --format json | sed -n 's/^  "name": "\(.*\)",$/\1/p')
caddy=$(docker compose --profile domaine config --format json | sed -n 's/.*"image": "\(caddy:[^"]*\)".*/\1/p' | head -1)
conteneur() { docker compose ps -q "$1" | grep . || { echo "Le service « $1 » n'est pas démarré." >&2; exit 2; }; }
bdd=$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}} {{end}}' "$(conteneur postgres)" | cut -d' ' -f1)
conteneur simulateur >/dev/null

depuis() { docker compose exec -T "$1" timeout 4 bash -c "exec 3<>/dev/tcp/$2/$3" 2>/dev/null; }
# Caddy ne tourne pas sans nom de domaine : même image, même réseau, conteneur jetable.
depuis_caddy() { docker run --rm --network "${projet}_interne" --entrypoint nc "$caddy" -z -w 4 "$1" "$2" 2>/dev/null; }
publie() { docker compose port "$1" "$2" 2>/dev/null | grep -q ':[1-9]'; }
ligne() {   # origine, destination, attendu, commande...
  local origine=$1 cible=$2 attendu=$3 observe=refusé statut=conforme; shift 3
  if "$@"; then observe=autorisé; fi
  [ "$observe" = "$attendu" ] || { statut="**ÉCART**"; ecarts=$((ecarts + 1)); }
  echo "| $origine | $cible | $attendu | $observe | $statut |"
}

echo "| Depuis | Destination | Attendu | Observé | Statut |"
echo "| --- | --- | --- | --- | --- |"
ligne "Hôte" "Poste, tableau de bord (8443)" autorisé curl -fsk -m 5 -o /dev/null https://localhost:8443/api/sante
ligne "Hôte" "Poste, réception (9443)" autorisé publie poste 9443
ligne "Hôte" "Base (5432), port publié" refusé publie postgres 5432
ligne "Poste" "Base" autorisé depuis poste "$bdd" 5432
ligne "Sauvegarde" "Base" autorisé depuis sauvegarde "$bdd" 5432
ligne "Simulateur" "Poste, réception (9443)" autorisé depuis simulateur poste 9443
ligne "Simulateur" "Base" refusé depuis simulateur "$bdd" 5432
ligne "Caddy (proxy)" "Poste, tableau de bord (8443)" autorisé depuis_caddy poste 8443
ligne "Caddy (proxy)" "Base" refusé depuis_caddy "$bdd" 5432
ligne "Base" "Internet (1.1.1.1:443)" refusé depuis postgres 1.1.1.1 443
[ $ecarts = 0 ] || { echo "$ecarts écart(s)" >&2; exit 1; }
