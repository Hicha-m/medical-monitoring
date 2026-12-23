#!/usr/bin/env bash
# Chiffre le disque des données de medical-monitoring sur un serveur Linux (LUKS2, AES-256). Voir ADR 0021.
#
#   sudo scripts/chiffrer-disque.sh creer [taille, 20G par défaut]   une fois
#   sudo scripts/chiffrer-disque.sh migrer                           copie les données existantes et bascule dessus
#   sudo scripts/chiffrer-disque.sh ouvrir                           après CHAQUE redémarrage du serveur
#   sudo scripts/chiffrer-disque.sh fermer
#
# Un fichier chiffré ($IMAGE) est monté sur $MONTAGE et contient la base, les comptes, la clé des identités, les
# certificats et les sauvegardes. Le mot de passe est demandé au clavier et n'est écrit nulle part : un disque volé, un
# instantané de l'hébergeur ou un serveur redémarré par un tiers ne donnent rien. Contrepartie : après un redémarrage,
# le poste attend que quelqu'un l'ouvre (les conteneurs refusent de démarrer sans leurs dossiers).
# Pour un script : le mot de passe peut arriver sur l'entrée standard.
set -euo pipefail
IMAGE=${IMAGE:-/var/lib/medmon-chiffre.img}
MONTAGE=${MONTAGE:-/srv/medmon-chiffre}
NOM=medmon-chiffre
SURCOUCHE=deploiement/docker-compose.chiffre.yml
cd "$(dirname "$0")/.."
echouer() { echo "ERREUR : $*" >&2; exit 1; }
[ "$(id -u)" = 0 ] || echouer "à lancer avec sudo"
command -v cryptsetup >/dev/null || echouer "cryptsetup manque : apt install cryptsetup-bin"
CLE=(); [ -t 0 ] || CLE=(--key-file -)

ouvrir() {
  [ -f "$IMAGE" ] || echouer "$IMAGE n'existe pas : commencer par « creer »"
  [ -e "/dev/mapper/$NOM" ] || cryptsetup open "$IMAGE" "$NOM" "${CLE[@]}"
  mkdir -p "$MONTAGE"
  mountpoint -q "$MONTAGE" || mount "/dev/mapper/$NOM" "$MONTAGE"
  echo "Disque chiffré ouvert sur $MONTAGE"
}

case "${1:-}" in
  creer)
    [ ! -e "$IMAGE" ] || echouer "$IMAGE existe déjà : rien n'est touché"
    taille=${2:-20G}
    fallocate -l "$taille" "$IMAGE" || { rm -f "$IMAGE"; echouer "pas assez de place pour $taille"; }
    chmod 600 "$IMAGE"
    if [ -t 0 ]; then
      cryptsetup luksFormat --type luks2 --cipher aes-xts-plain64 --key-size 512 --verify-passphrase "$IMAGE"
      cryptsetup open "$IMAGE" "$NOM"
    else
      mdp=$(cat); [ ${#mdp} -ge 12 ] || { rm -f "$IMAGE"; echouer "mot de passe trop court (12 caractères minimum)"; }
      printf '%s' "$mdp" | cryptsetup luksFormat -q --type luks2 --cipher aes-xts-plain64 --key-size 512 "$IMAGE" -
      printf '%s' "$mdp" | cryptsetup open "$IMAGE" "$NOM" --key-file -
    fi
    mkfs.ext4 -q -L medmon "/dev/mapper/$NOM"
    ouvrir ;;
  ouvrir)
    ouvrir
    if grep -qs "$SURCOUCHE" .env; then   # relance ce qui existait avant l'arrêt, simulateur et tunnel compris
      # shellcheck disable=SC2046
      docker compose --profile '*' up -d --no-build $(docker compose --profile '*' ps -a --services)
    fi ;;
  migrer)
    mountpoint -q "$MONTAGE" || echouer "disque chiffré fermé : lancer « ouvrir »"
    [ -f .env ] || echouer ".env introuvable"
    ! grep -qs "$SURCOUCHE" .env || echouer "déjà migré (COMPOSE_FILE dans .env)"
    [ ! -e "$MONTAGE/pgdata" ] || echouer "$MONTAGE/pgdata existe déjà : migration interrompue ? Vérifier puis le supprimer"
    projet=$(docker compose config --format json | grep -o '"name": *"[^"]*"' | head -1 | cut -d'"' -f4)
    actifs=$(docker compose ps --services --status running)
    docker compose --profile '*' stop
    for v in pgdata comptes certs autorite appareils regie sauvegardes; do
      mkdir -p "$MONTAGE/$v"
      if docker volume inspect "${projet}_$v" >/dev/null 2>&1; then
        docker run --rm -v "${projet}_$v:/de:ro" -v "$MONTAGE/$v:/vers" postgres:16.16 bash -c \
          'cp -a /de/. /vers/ && diff <(cd /de && find . -type f | sort) <(cd /vers && find . -type f | sort)' \
          || echouer "copie de $v incomplète : l'ancien volume est intact, relancer docker compose up -d"
      fi
    done
    printf '\n# Données sur le disque chiffré (scripts/chiffrer-disque.sh)\nCOMPOSE_FILE=docker-compose.yml:%s\nMEDMON_DISQUE_CHIFFRE=%s\n' \
      "$SURCOUCHE" "$MONTAGE" >> .env
    # shellcheck disable=SC2086
    docker compose --profile '*' up -d --no-build $actifs
    echo "Données servies depuis $MONTAGE. Les anciens volumes sont intacts mais EN CLAIR : une fois tout vérifié,"
    echo "les supprimer avec : docker volume rm $(for v in pgdata comptes certs autorite appareils regie sauvegardes; do printf '%s_%s ' "$projet" "$v"; done)" ;;
  fermer)
    docker compose --profile '*' stop 2>/dev/null || true
    ! mountpoint -q "$MONTAGE" || umount "$MONTAGE"
    [ ! -e "/dev/mapper/$NOM" ] || cryptsetup close "$NOM"
    echo "Disque chiffré fermé" ;;
  *) sed -n '2,9p' "$0"; exit 64 ;;
esac
