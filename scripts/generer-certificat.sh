#!/usr/bin/env bash
# Génère l'infrastructure de certificats de DÉVELOPPEMENT (sockets TLS mutuel et HTTPS) :
#   certs/autorite.p12        autorité du service (certificat seul) : la confiance commune
#                             du serveur (pour vérifier les appareils) et des appareils (pour vérifier le serveur)
#   certs/autorite-privee.p12 clé de l'autorité, sert seulement à signer (à garder hors du poste en production)
#   certs/serveur.p12         certificat du poste de surveillance (CN=localhost), signé par l'autorité
#   certs/appareils/APP-1xx.p12  un certificat par appareil simulé (CN = identifiant de l'appareil)
#   certs/appareils/commun.p12   un certificat partagé (CN=SIMULATEUR) pour les bancs à 1000 appareils
#   certs/appareils/SIH.p12      le système d'information de l'hôpital simulé (admissions et sorties)
#
# Usage : scripts/generer-certificat.sh [nombre d'appareils, 6 par défaut]
# Mot de passe des fichiers : variable MEDMON_TLS_MOTDEPASSE (changeit par défaut, développement seulement).
# Dossier de sortie : variable MEDMON_CERTS_DIR (certs par défaut).
# Moniteurs supplémentaires : variable MEDMON_CERTS_NOMS (identifiants séparés par des espaces).
set -euo pipefail
cd "$(dirname "$0")/.."
NB=${1:-6}
MDP=${MEDMON_TLS_MOTDEPASSE:-changeit}
J=${MEDMON_CERTS_DIR:-certs}
rm -rf "$J"; mkdir -p "$J/appareils" "$J/tmp"
kt() { keytool -noprompt -storetype PKCS12 -storepass "$MDP" -keypass "$MDP" "$@" >/dev/null 2>&1; }

# 1) Autorité du service (CA) : signe tous les autres certificats.
kt -genkeypair -alias autorite -keyalg EC -groupname secp256r1 -validity 3650 \
   -dname "CN=Autorite MedMon, OU=Dev, O=MedMon, C=FR" -ext bc:c=ca:true -keystore "$J/autorite-privee.p12"
kt -exportcert -rfc -alias autorite -keystore "$J/autorite-privee.p12" -file "$J/autorite.crt"
kt -importcert -alias autorite -file "$J/autorite.crt" -keystore "$J/autorite.p12"

# signer <fichier.p12> <CN> <extensions keytool...>
signer() {
  local fichier=$1 cn=$2 t; shift 2
  t=$(mktemp -d "$J/tmp/XXXXXX")   # un dossier par certificat : plusieurs sont signés en même temps
  kt -genkeypair -alias cle -keyalg EC -groupname secp256r1 -validity 825 \
     -dname "CN=$cn, OU=Dev, O=MedMon, C=FR" -keystore "$fichier"
  kt -certreq -alias cle -keystore "$fichier" -file "$t/req.csr"
  kt -gencert -alias autorite -keystore "$J/autorite-privee.p12" -infile "$t/req.csr" \
     -outfile "$t/cert.crt" -validity 825 "$@"
  kt -importcert -alias autorite -file "$J/autorite.crt" -keystore "$fichier"
  kt -importcert -alias cle -file "$t/cert.crt" -keystore "$fichier"
}

# Lance signer en arrière-plan, au plus un par processeur ; fin() attend les derniers et s'arrête si l'un a échoué.
PARALLELE=$(nproc 2>/dev/null || echo 2)
en_cours=0
signer_ensuite() {
  if [ "$en_cours" -ge "$PARALLELE" ]; then wait -n; en_cours=$((en_cours - 1)); fi
  signer "$@" & en_cours=$((en_cours + 1))
}
fin() { while [ "$en_cours" -gt 0 ]; do wait -n; en_cours=$((en_cours - 1)); done; }

# 2) Le poste de surveillance (serveur de réception TLS et tableau de bord HTTPS).
signer_ensuite "$J/serveur.p12" localhost -ext "SAN=dns:localhost,ip:127.0.0.1" -ext EKU=serverAuth

# 3) Les appareils : APP-101, APP-102... comme le simulateur.
for i in $(seq 1 "$NB"); do
  signer_ensuite "$J/appareils/APP-$((100 + i)).p12" "APP-$((100 + i))" -ext EKU=clientAuth
done
# Autres moniteurs, par leur identifiant (jeu de données de référence).
for nom in ${MEDMON_CERTS_NOMS:-}; do
  signer_ensuite "$J/appareils/$nom.p12" "$nom" -ext EKU=clientAuth
done
signer_ensuite "$J/appareils/commun.p12" SIMULATEUR -ext EKU=clientAuth
# Le système d'information de l'hôpital simulé (admissions, sorties) : CN=SIH, seul autorisé à déclarer un séjour.
signer_ensuite "$J/appareils/SIH.p12" SIH -ext EKU=clientAuth

fin
rm -rf "$J/tmp"
echo "Certificats créés dans $J/ : autorité, serveur, $NB appareils, SIH (+ commun.p12)."
