#!/usr/bin/env bash
# Campagne complète du banc de charge (≈ 20 min). Résultats : docs/bancs/charge.csv
set -uo pipefail
cd "$(dirname "$0")/.."
B=scripts/banc-charge.sh
# Montée en charge, configuration par défaut (PostgreSQL, lots, threads virtuels), 1 mesure/s par appareil
for n in 100 500 1000 2000 5000; do $B "defaut-${n}" "$n" 1000; done
# 4 mesures/s par appareil (affichage plus fluide)
$B defaut-1000-4Hz 1000 250
$B defaut-2000-4Hz 2000 250
# D-04 écriture directe contre lots
$B directe-1000 1000 1000 db.ecriture.mode=directe
$B directe-5000 5000 1000 db.ecriture.mode=directe
# D-03 threads système contre virtuels
$B systeme-1000 1000 1000 reception.threads=systeme
$B systeme-5000 5000 1000 reception.threads=systeme
# D-01 SQLite
$B sqlite-1000 1000 1000 db.type=sqlite
$B sqlite-5000 5000 1000 db.type=sqlite
# D-07 un navigateur figé : diffusion synchrone (ancienne) contre file par navigateur
CLIENT_LENT=true $B sse-synchrone-navigateur-fige-1000 1000 1000 sse.capaciteFileClient=0
CLIENT_LENT=true $B sse-file-navigateur-fige-1000 1000 1000
