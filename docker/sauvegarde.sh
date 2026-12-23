#!/usr/bin/env bash
# Sauvegardes chiffrées de medical-monitoring (ADR 0022). Tourne dans l'image postgres:16 (service « sauvegarde »).
#
#   boucle                      une sauvegarde par jour, vérifiée (défaut du service)
#   sauver                      une sauvegarde maintenant, vérifiée
#   verifier [nom]              restaure une sauvegarde (la dernière par défaut) dans une base temporaire et compare
#   restaurer <nom>             remet une sauvegarde en service ; la base actuelle est renommée, jamais supprimée
#   annexes <nom> <partie> <dossier>   extrait « donnees » (comptes, clé de chiffrement) ou « certs »
#   liste
#
# Une sauvegarde = un dossier medmon-<date UTC>/ :
#   base.dump.gpg     pg_dump (format custom), chiffré à la volée : jamais en clair sur le disque
#   annexes.tar.gpg   comptes, clé de chiffrement des identités, certificats du poste
#   lignes.txt        nombre de lignes de chaque table, compté dans la même photo de la base que le dump
#   SHA256SUMS
# Chiffrement : gpg symétrique AES-256 avec contrôle d'intégrité. Le mot de passe suffit pour tout restaurer sur une
# machine neuve : le garder AILLEURS que sur le serveur.
#
# Variables : PGHOST, PGUSER, PGPASSWORD, PGDATABASE (medmon), MEDMON_SAUVEGARDE_MOTDEPASSE (obligatoire),
#   MEDMON_SAUVEGARDE_HEURE (heure UTC, 3), MEDMON_SAUVEGARDE_CONSERVER (14 dernières),
#   SAUVEGARDES (/sauvegardes), DONNEES (/donnees), CERTS (/certs).
set -euo pipefail
umask 077
BASE=${PGDATABASE:-medmon}
DOSSIER=${SAUVEGARDES:-/sauvegardes}
DONNEES=${DONNEES:-/donnees}
CERTS=${CERTS:-/certs}
HEURE=${MEDMON_SAUVEGARDE_HEURE:-3}
CONSERVER=${MEDMON_SAUVEGARDE_CONSERVER:-14}
ETAT=$DOSSIER/etat.properties
TEMPORAIRE=${BASE}_verification

export PGOPTIONS="-c client_min_messages=warning"
dire() { echo "$(date -u +%FT%TZ) $*"; }
echouer() { dire "ERREUR : $*" >&2; exit 1; }
sql() { psql -X -q -v ON_ERROR_STOP=1 -At "$@"; }

[[ $BASE =~ ^[a-z_][a-z0-9_]*$ ]] || echouer "nom de base inattendu : $BASE"
[[ $CONSERVER =~ ^[1-9][0-9]*$ ]] || echouer "MEDMON_SAUVEGARDE_CONSERVER doit être un entier d'au moins 1"
[[ $HEURE =~ ^([01]?[0-9]|2[0-3])$ ]] || echouer "MEDMON_SAUVEGARDE_HEURE doit être entre 0 et 23"

GNUPGHOME=$(mktemp -d); export GNUPGHOME
trap 'rm -rf "$GNUPGHOME"' EXIT
# Le mot de passe passe par un descripteur, jamais par une ligne de commande (visible dans « ps »).
chiffrer() {
  gpg --batch --quiet --yes --pinentry-mode loopback --passphrase-fd 3 --symmetric --cipher-algo AES256 \
    --s2k-digest-algo SHA512 --s2k-count 65011712 --compress-algo none -o "$1" 3<<<"$MEDMON_SAUVEGARDE_MOTDEPASSE"
}
dechiffrer() {
  gpg --batch --quiet --pinentry-mode loopback --passphrase-fd 3 --decrypt "$1" 3<<<"$MEDMON_SAUVEGARDE_MOTDEPASSE"
}

# Requête qui compte les lignes de chaque table : « table nombre ».
COMPTER="SELECT coalesce(string_agg(format('SELECT %L || '' '' || count(*) FROM %I', tablename, tablename), ' UNION ALL ' ORDER BY tablename), 'SELECT ''''')
         FROM pg_tables WHERE schemaname = 'public'"

noter_etat() {   # noter_etat reussi|echec [nom taille]
  local date nom taille
  date=$(sed -n 's/^date=//p' "$ETAT" 2>/dev/null || true); nom=$(sed -n 's/^nom=//p' "$ETAT" 2>/dev/null || true)
  taille=$(sed -n 's/^octets=//p' "$ETAT" 2>/dev/null || true)
  if [ "$1" = reussi ]; then date=$(date -u +%FT%TZ); nom=$2; taille=$3; fi
  { echo "# Dernière sauvegarde vérifiée, lue par le poste pour /api/sante."
    [ -z "$date" ] || printf 'date=%s\nnom=%s\noctets=%s\n' "$date" "$nom" "$taille"
    echo "dernierEssai=$1"; } > "$ETAT.neuf"
  chmod 644 "$ETAT.neuf"; mv "$ETAT.neuf" "$ETAT"
}

faire_dump() {   # faire_dump <dossier> : dump et comptage dans la même photo (transaction) de la base
  local d=$1 photo requete ligne
  coproc PSQL { sql -d "$BASE" 2>&1; }
  local lire=${PSQL[0]} ecrire=${PSQL[1]} pid=$PSQL_PID
  echo "BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY; SELECT pg_export_snapshot();" >&"$ecrire"
  read -r -t 60 photo <&"$lire" || return 1
  [[ $photo =~ ^[0-9A-F-]+$ ]] || { dire "photo de la base impossible : $photo" >&2; return 1; }
  pg_dump -Fc --no-owner --snapshot="$photo" -d "$BASE" | chiffrer "$d/base.dump.gpg" || return 1
  requete=$(sql -d "$BASE" -c "$COMPTER") || return 1
  printf '%s;\n\\echo FIN\n' "$requete" >&"$ecrire"
  : > "$d/lignes.txt"
  while read -r -t 600 ligne <&"$lire"; do
    [ "$ligne" = FIN ] && break
    echo "$ligne" >> "$d/lignes.txt"
  done
  [ "${ligne:-}" = FIN ] || return 1
  echo 'COMMIT; \q' >&"$ecrire"
  wait "$pid" || return 1
}

chemin() {   # chemin [nom] : dossier de la sauvegarde nommée, ou de la dernière
  local nom=${1:-}
  if [ -z "$nom" ]; then nom=$(ls -1 "$DOSSIER" | grep -E '^medmon-[0-9TZ]+$' | sort | tail -1) || echouer "aucune sauvegarde dans $DOSSIER"; fi
  [[ $nom =~ ^medmon-[0-9TZ]+$ ]] || echouer "nom de sauvegarde invalide : $nom"
  [ -d "$DOSSIER/$nom" ] || echouer "sauvegarde introuvable : $nom"
  echo "$DOSSIER/$nom"
}

restaurer_dans() {   # restaurer_dans <dossier> <base neuve> : restaure et compare table par table
  local d=$1 cible=$2 requete
  (cd "$d" && sha256sum --quiet -c SHA256SUMS) || { dire "fichiers abîmés dans $d" >&2; return 1; }
  sql -d postgres -c "CREATE DATABASE $cible" || return 1
  dechiffrer "$d/base.dump.gpg" | pg_restore --no-owner --exit-on-error -d "$cible" || return 1
  requete=$(sql -d "$cible" -c "$COMPTER") || return 1
  sql -d "$cible" -c "$requete" > "$GNUPGHOME/lignes" || return 1
  # Triés : sur une grosse base, PostgreSQL compte les tables en parallèle et les rend dans un ordre variable.
  diff <(sort "$d/lignes.txt") <(sort "$GNUPGHOME/lignes") >&2 || { dire "nombre de lignes différent après restauration" >&2; return 1; }
}

verifier() {
  local d=$1 ok=0 debut=$SECONDS
  sql -d postgres -c "DROP DATABASE IF EXISTS $TEMPORAIRE" || return 1
  restaurer_dans "$d" "$TEMPORAIRE" || ok=1
  sql -d postgres -c "DROP DATABASE IF EXISTS $TEMPORAIRE" || true
  [ $ok = 0 ] || return 1
  dechiffrer "$d/annexes.tar.gpg" | tar -t > /dev/null || return 1
  dire "Restauration vérifiée : $(wc -l < "$d/lignes.txt") tables, $(awk '{s+=$2} END {print s+0}' "$d/lignes.txt") lignes identiques, $((SECONDS - debut)) s"
}

sauver() {
  [ -n "${MEDMON_SAUVEGARDE_MOTDEPASSE:-}" ] || { dire "MEDMON_SAUVEGARDE_MOTDEPASSE manquant : aucune sauvegarde faite" >&2; return 1; }
  local nom d parties=() debut=$SECONDS
  nom=medmon-$(date -u +%Y%m%dT%H%M%SZ); d=$DOSSIER/.en-cours
  rm -rf "$d"; mkdir -p "$d"
  faire_dump "$d" || return 1
  # Rangés sous les noms fixes « donnees » et « certs », quel que soit leur chemin sur la machine sauvegardée.
  [ ! -d "$DONNEES" ] || parties+=("$DONNEES")
  [ ! -d "$CERTS" ] || parties+=("$CERTS")
  tar -c -P --transform "s|^$DONNEES|donnees|" --transform "s|^$CERTS|certs|" -T /dev/null "${parties[@]}" \
    | chiffrer "$d/annexes.tar.gpg" || return 1
  (cd "$d" && sha256sum base.dump.gpg annexes.tar.gpg lignes.txt > SHA256SUMS) || return 1
  verifier "$d" || return 1
  mv "$d" "$DOSSIER/$nom" || return 1   # visible seulement une fois vérifiée
  local octets; octets=$(du -sb "$DOSSIER/$nom" | cut -f1)
  noter_etat reussi "$nom" "$octets"
  dire "Sauvegarde $nom : $octets octets, $((SECONDS - debut)) s"
  # Ménage seulement après un succès : une panne qui dure n'efface jamais la dernière bonne sauvegarde.
  ls -1 "$DOSSIER" | grep -E '^medmon-[0-9TZ]+$' | sort | head -n -"$CONSERVER" | while read -r ancien; do
    rm -rf "${DOSSIER:?}/$ancien"; dire "Ancienne sauvegarde supprimée : $ancien"
  done
}

sauver_et_noter() {
  mkdir -p "$DOSSIER"
  if sauver; then return 0; fi
  noter_etat echec
  dire "ERREUR : sauvegarde en échec" >&2
  return 1
}

case "${1:-boucle}" in
  sauver) sauver_et_noter ;;
  verifier) d=$(chemin "${2:-}"); verifier "$d" ;;
  liste) ls -1 "$DOSSIER" | grep -E '^medmon-[0-9TZ]+$' | sort | while read -r n; do echo "$n  $(du -sh "$DOSSIER/$n" | cut -f1)"; done ;;
  restaurer)
    [ $# -ge 2 ] || echouer "usage : restaurer <nom> (voir « liste »)"
    d=$(chemin "$2"); neuve=${BASE}_restauree; ancienne=${BASE}_avant_$(date -u +%Y%m%d%H%M%S)
    n=$(sql -d postgres -c "SELECT count(*) FROM pg_stat_activity WHERE datname = '$BASE'")
    [ "$n" = 0 ] || echouer "$n connexions ouvertes sur $BASE : arrêter d'abord le poste (docker compose stop poste)"
    sql -d postgres -c "DROP DATABASE IF EXISTS $neuve"
    restaurer_dans "$d" "$neuve" || { sql -d postgres -c "DROP DATABASE IF EXISTS $neuve"; echouer "restauration abandonnée, la base actuelle n'a pas changé"; }
    if [ "$(sql -d postgres -c "SELECT count(*) FROM pg_database WHERE datname = '$BASE'")" = 1 ]; then
      sql -d postgres -c "ALTER DATABASE $BASE RENAME TO $ancienne"
      dire "Base précédente gardée sous le nom $ancienne (à supprimer une fois tout vérifié : DROP DATABASE $ancienne)"
    fi
    sql -d postgres -c "ALTER DATABASE $neuve RENAME TO $BASE"
    dire "$(basename "$d") est en service" ;;
  annexes)
    [ $# -eq 4 ] && [[ $3 =~ ^(donnees|certs)$ ]] && [ -d "$4" ] || echouer "usage : annexes <nom> donnees|certs <dossier existant>"
    d=$(chemin "$2"); dechiffrer "$d/annexes.tar.gpg" | tar -x --strip-components=1 -C "$4" "$3"
    dire "« $3 » de $(basename "$d") extrait dans $4" ;;
  boucle)
    dire "Sauvegarde quotidienne à $HEURE h UTC, $CONSERVER gardées"
    # Première sauvegarde tout de suite s'il n'y en a pas de moins de 24 h.
    if [ -z "$(find "$DOSSIER" -maxdepth 1 -name 'medmon-*' -mmin -1440 2>/dev/null)" ]; then sauver_et_noter || true; fi
    while true; do
      maintenant=$(date -u +%s); prochaine=$(date -u -d "today $HEURE:00" +%s)
      [ "$prochaine" -gt "$maintenant" ] || prochaine=$(date -u -d "tomorrow $HEURE:00" +%s)
      sleep $((prochaine - maintenant)) & wait $!
      # Un échec (base qui redémarre...) est retenté deux fois, à 10 minutes d'intervalle.
      sauver_et_noter || { sleep 600; sauver_et_noter; } || { sleep 600; sauver_et_noter; } || true
    done ;;
  *) echouer "commande inconnue : $1 (boucle, sauver, verifier, restaurer, annexes, liste)" ;;
esac
