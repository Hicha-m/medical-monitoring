#!/usr/bin/env bash
# Certificats d'un déploiement (Docker ou serveur) : rapide (openssl), idempotent.
#   $AUTORITE/autorite.key, autorite.crt   autorité du service (la clé ne quitte pas ce dossier)
#   $CERTS/autorite.p12                    confiance commune (serveur et appareils), certificat seul
#   $CERTS/autorite.crt                    même certificat en PEM (navigateurs, mandataire inverse)
#   $CERTS/serveur.p12                     certificat du poste (noms : localhost, medmon, $MEDMON_NOM_PUBLIC)
#   $APPAREILS/APP-1xx.p12                 un certificat par appareil (CN = identifiant), si demandé
#
# Variables : MEDMON_TLS_MOTDEPASSE (obligatoire), MEDMON_NOM_PUBLIC (domaine ou IP du VPS, facultatif),
#             MEDMON_APPAREILS (nombre de certificats d'appareils à créer, 0 par défaut),
#             AUTORITE, CERTS, APPAREILS (dossiers).
# Rien n'est recréé (sauf le certificat du poste si MEDMON_NOM_PUBLIC change) si le fichier existe déjà : relancer le script ajoute seulement ce qui manque.
set -euo pipefail
MDP=${MEDMON_TLS_MOTDEPASSE:?MEDMON_TLS_MOTDEPASSE manquant}
AUTORITE=${AUTORITE:-/autorite}
CERTS=${CERTS:-/certs}
APPAREILS=${APPAREILS:-/appareils}
NB=${MEDMON_APPAREILS:-0}
mkdir -p "$AUTORITE" "$CERTS" "$APPAREILS"
umask 077
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT

if [ ! -f "$AUTORITE/autorite.key" ]; then
  openssl ecparam -name prime256v1 -genkey -noout -out "$AUTORITE/autorite.key"
  openssl req -x509 -new -key "$AUTORITE/autorite.key" -sha256 -days 3650 \
    -subj "/CN=Autorite MedMon/O=MedMon/C=FR" \
    -addext "basicConstraints=critical,CA:true" -addext "keyUsage=critical,keyCertSign,cRLSign" \
    -out "$AUTORITE/autorite.crt"
  echo "Autorité créée."
fi
cp "$AUTORITE/autorite.crt" "$CERTS/autorite.crt"
if [ ! -f "$CERTS/autorite.p12" ]; then
  # Java ne reconnaît un certificat de confiance dans un PKCS12 que s'il porte son attribut : keytool l'ajoute.
  keytool -noprompt -importcert -alias autorite -file "$AUTORITE/autorite.crt" \
    -storetype PKCS12 -keystore "$CERTS/autorite.p12" -storepass "$MDP" >/dev/null
fi

# signer <fichier.p12> <CN> <extensions openssl>
signer() {
  local fichier=$1 cn=$2 ext=$3
  [ -f "$fichier" ] && return 0
  openssl ecparam -name prime256v1 -genkey -noout -out "$tmp/cle.pem"
  openssl req -new -key "$tmp/cle.pem" -subj "/CN=$cn/O=MedMon/C=FR" -out "$tmp/req.csr"
  printf '%b' "$ext" > "$tmp/ext.cnf"
  openssl x509 -req -in "$tmp/req.csr" -CA "$AUTORITE/autorite.crt" -CAkey "$AUTORITE/autorite.key" \
    -CAcreateserial -CAserial "$tmp/serie" -days 825 -sha256 -extfile "$tmp/ext.cnf" -out "$tmp/cert.pem" 2>/dev/null
  openssl pkcs12 -export -name cle -inkey "$tmp/cle.pem" -in "$tmp/cert.pem" -certfile "$AUTORITE/autorite.crt" \
    -passout "pass:$MDP" -out "$fichier"
}

noms="DNS:localhost,DNS:medmon,DNS:poste,IP:127.0.0.1"
if [ -n "${MEDMON_NOM_PUBLIC:-}" ]; then
  if [[ $MEDMON_NOM_PUBLIC =~ ^[0-9.]+$|: ]]; then noms="$noms,IP:$MEDMON_NOM_PUBLIC"; else noms="$noms,DNS:$MEDMON_NOM_PUBLIC"; fi
fi
# Nom public changé depuis la dernière fois : le certificat du poste est refait (les appareils gardent le leur).
if [ -f "$CERTS/serveur.p12" ] && [ "$(cat "$CERTS/serveur.noms" 2>/dev/null)" != "$noms" ]; then
  rm -f "$CERTS/serveur.p12"; echo "Noms du serveur changés : certificat du poste refait."
fi
echo "$noms" > "$CERTS/serveur.noms"
signer "$CERTS/serveur.p12" "${MEDMON_NOM_PUBLIC:-localhost}" \
  "basicConstraints=CA:false\nkeyUsage=digitalSignature\nextendedKeyUsage=serverAuth\nsubjectAltName=$noms\n"

for i in $(seq 1 "$NB"); do
  signer "$APPAREILS/APP-$((100 + i)).p12" "APP-$((100 + i))" \
    "basicConstraints=CA:false\nkeyUsage=digitalSignature\nextendedKeyUsage=clientAuth\n"
done
# Le système d'information de l'hôpital simulé (admissions, sorties) : son propre certificat, CN=SIH (ADR 0017).
if [ "$NB" -gt 0 ]; then
  signer "$APPAREILS/SIH.p12" SIH "basicConstraints=CA:false\nkeyUsage=digitalSignature\nextendedKeyUsage=clientAuth\n"
fi
chmod 644 "$CERTS"/* 2>/dev/null || true
chmod 644 "$APPAREILS"/* 2>/dev/null || true
echo "Certificats prêts : serveur ($noms), $NB appareils."
