#!/usr/bin/env bash
# Essai de longue durée à 1000 patients avec refus de sécurité sous charge (MET-05, MET-12, docs/bancs/longue-duree.md).
#
#   e2e/longue-duree/lancer.sh demarrer [lits=1060] [duree_s=86400]   prépare, lance, puis rend la main
#   e2e/longue-duree/lancer.sh suivre                                  (interne) relève la machine et arrête à la fin
#   e2e/longue-duree/lancer.sh etat                                    où en est l'essai
#   e2e/longue-duree/lancer.sh arreter                                 arrête tout ; garde les résultats et la base
#   e2e/longue-duree/lancer.sh nettoyer                                supprime les conteneurs et la base de l'essai
#
# 1060 lits et non 1000 : des patients sortent, et un lit reste vide 1 à 3 h ; il faut 1000 patients présents tout du long.
# Résultats dans $ESSAI_RESULTATS (défaut : ./target/longue-duree). Demande Docker, 8 Go de mémoire et 60 Go de disque.
set -euo pipefail
cd "$(dirname "$0")/../.."
export ESSAI_RESULTATS=${ESSAI_RESULTATS:-$PWD/target/longue-duree}
PROJET=medmon-essai
ENV="$ESSAI_RESULTATS/essai.env"
DISQUE_MIN_GO=${DISQUE_MIN_GO:-30}
dc() { docker compose -p "$PROJET" --env-file "$ENV" -f docker-compose.yml -f e2e/longue-duree/compose.yml --profile simulateur "$@"; }
sql() { dc exec -T postgres psql -U medmon -d medmon -qtAc "$1"; }

case "${1:-}" in
  demarrer)
    LITS=${2:-1060}; DUREE=${3:-86400}
    [ ! -e "$ENV" ] || { echo "Un essai existe déjà dans $ESSAI_RESULTATS : arreter, nettoyer, puis choisir un autre dossier." >&2; exit 1; }
    mkdir -p "$ESSAI_RESULTATS"
    alea() { openssl rand -hex 16; }
    (umask 077; cat > "$ENV" <<FIN
MEDMON_TLS_MOTDEPASSE=$(alea)
MEDMON_DB_MOTDEPASSE=$(alea)
MEDMON_SAUVEGARDE_MOTDEPASSE=$(alea)
ESSAI_MOTDEPASSE=$(alea)
MEDMON_VERSION=${MEDMON_VERSION:-local}
MEDMON_SIMULATEUR_NOMBREAPPAREILS=$LITS
ESSAI_CERTIFICATS=$((LITS + 2))
ESSAI_APPAREIL_INTRUS=APP-$((LITS + 101))
ESSAI_APPAREIL_REVOQUE=APP-$((LITS + 102))
ESSAI_ATTAQUE_PERIODE_S=${ESSAI_ATTAQUE_PERIODE_S:-3600}
ESSAI_ATTAQUE_DUREE_S=${ESSAI_ATTAQUE_DUREE_S:-600}
ESSAI_RESULTATS=$ESSAI_RESULTATS
ESSAI_DUREE_S=$DUREE
FIN
    )
    [ -n "${SANS_CONSTRUIRE:-}" ] || dc build poste
    . "$ENV"
    for c in infirmier admin; do   # avant le poste, sinon il crée lui-même l'administrateur
      printf '%s\n' "$ESSAI_MOTDEPASSE" | dc run --rm --no-deps -T poste compte "$c" "$c"
    done
    dc up -d --wait --wait-timeout 600 certificats postgres poste
    dc up -d
    date +%s > "$ESSAI_RESULTATS/debut"
    { echo "version : $(git rev-parse HEAD 2>/dev/null || cat VERSION-ESSAI)"; echo "lits : $LITS, durée : $DUREE s"
      uname -srm; nproc; free -h | sed -n 2p; docker --version; } > "$ESSAI_RESULTATS/conditions.txt"
    echo "Lancé. Il reste à garder « $0 suivre » en marche (systemd-run, tmux...)." ;;
  suivre)
    . "$ENV"; fin=$(($(cat "$ESSAI_RESULTATS/debut") + ESSAI_DUREE_S)); tour=0
    while [ "$(date +%s)" -lt "$fin" ]; do
      t=$(date +%s)
      docker stats --no-stream --format "$t;{{.Name}};{{.CPUPerc}};{{.MemUsage}};{{.PIDs}}" $(dc ps -q) >> "$ESSAI_RESULTATS/conteneurs.csv" || true
      if [ $((tour % 5)) = 0 ]; then
        sql "SELECT $t, pg_database_size('medmon'), relname, pg_total_relation_size(oid), greatest(reltuples, 0)::bigint FROM pg_class WHERE relkind = 'r' AND relnamespace = 'public'::regnamespace" >> "$ESSAI_RESULTATS/base.csv" || true
      fi
      libre=$(df -BG --output=avail "$ESSAI_RESULTATS" | tail -1 | tr -dc 0-9)
      if [ "$libre" -lt "$DISQUE_MIN_GO" ]; then echo "$t arrêt : $libre Go libres seulement" >> "$ESSAI_RESULTATS/arret.txt"; break; fi
      tour=$((tour + 1)); sleep 60
    done
    "$0" arreter ;;
  etat)
    dc ps --format 'table {{.Service}}\t{{.Status}}'; tail -1 "$ESSAI_RESULTATS/releves.jsonl" | cut -c1-300 ;;
  arreter)
    # Les compteurs finaux, puis la preuve en base : aucune mesure de l'intrus (213,37) n'a levé d'alerte.
    dc stop intrus simulateur; sleep 5
    sql "SELECT 'alertes', count(*), count(*) FILTER (WHERE valeur_declenchement::numeric = 213.37) FROM alerte" > "$ESSAI_RESULTATS/bilan-base.txt" || true
    sql "SELECT 'sejours', count(*) FROM sejour" >> "$ESSAI_RESULTATS/bilan-base.txt" || true
    dc logs --no-color poste > "$ESSAI_RESULTATS/poste.log" 2>&1 || true
    docker inspect --format '{{.Name}} redémarrages={{.RestartCount}} oom={{.State.OOMKilled}}' $(dc ps -aq) > "$ESSAI_RESULTATS/redemarrages.txt" || true
    dc stop; date +%s > "$ESSAI_RESULTATS/fin" ;;
  nettoyer)
    dc down -v ;;
  *) sed -n '2,13p' "$0"; exit 2 ;;
esac
