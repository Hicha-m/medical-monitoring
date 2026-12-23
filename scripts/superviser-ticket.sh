#!/usr/bin/env bash
# Vérifie un poste et tient à jour un ticket GitHub : scripts/superviser-ticket.sh https://adresse-du-poste
# Un problème confirmé une minute plus tard ouvre un ticket (GitHub envoie un e-mail) ; le retour à la normale le ferme.
# Utilisé par supervision.yml et par le minuteur systemd de deploiement/supervision/. Exige « gh » connecté.
# GH_REPO : dépôt des tickets (propriétaire/nom), inutile dans un clone. CONFIRMATION : attente en secondes (60).
# Code de sortie : celui de superviser.sh (0 bien, 1 dégradé, 2 en panne), ou 3 si GitHub ne répond pas.
set -uo pipefail
[ $# -eq 1 ] || { echo "usage : $0 https://adresse-du-poste" >&2; exit 64; }
ici=$(cd "$(dirname "$0")" && pwd)
titre=${TITRE:-"Supervision : le poste a un problème"}

etat=0; resultat=$("$ici/superviser.sh" "$1") || etat=$?
if [ "$etat" != 0 ]; then   # un redémarrage du poste dure quelques secondes : ce n'est pas un incident
  sleep "${CONFIRMATION:-60}"
  etat=0; resultat=$("$ici/superviser.sh" "$1") || etat=$?
fi
echo "$resultat"

# Liste complète et non recherche : l'index de recherche de GitHub a du retard, d'où des doublons.
ticket=$(TITRE_CHERCHE=$titre gh issue list --state open --limit 200 --json number,title \
  --jq '[.[] | select(.title == env.TITRE_CHERCHE)][0].number // empty') || { echo "GitHub ne répond pas" >&2; exit 3; }
quand=$(date -u '+%d/%m %H:%M')
if [ "$etat" = 0 ]; then
  [ -z "$ticket" ] || gh issue close "$ticket" --comment "Retour à la normale ($quand UTC)." || exit 3
elif [ -z "$ticket" ]; then
  gh issue create --title "$titre" --body "$(printf '%s\n\nVu le %s UTC. Que faire : docs/supervision.md. Ce ticket se fermera tout seul au retour à la normale.' "$resultat" "$quand")" || exit 3
else
  echo "Ticket #$ticket déjà ouvert"
fi
exit "$etat"
