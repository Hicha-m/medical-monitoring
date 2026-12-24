#!/usr/bin/env bash
# Couverture des tests par paquet, en tableau Markdown (docs/qualite.md). Avant : mvn package -Pcouverture
# Le paquet « banc » (outils de mesure, lancés à la main) est affiché mais ne compte pas dans le total.
set -euo pipefail
cd "$(dirname "$0")/.."
echo "## Couverture des tests"
echo "| Paquet | Lignes exécutées | Lignes | Branches |"
echo "| --- | --- | --- | --- |"
awk -F, '
  function pct(ok, rate) { return ok + rate ? sprintf("%d %%", 100 * ok / (ok + rate)) : "sans objet" }
  NR > 1 { p = $2; sub(/^com\.medmon\./, "", p); br[p] += $6; bo[p] += $7; lr[p] += $8; lo[p] += $9
           if (p != "banc") { BR += $6; BO += $7; LR += $8; LO += $9 } }
  END { for (p in lr) printf "| %s | %s | %d | %s |\n", p, pct(lo[p], lr[p]), lo[p] + lr[p], pct(bo[p], br[p]) | "sort"
        close("sort")
        printf "| **Total sans les bancs** | **%s** | %d | **%s** |\n", pct(LO, LR), LO + LR, pct(BO, BR) }' target/site/jacoco/jacoco.csv
