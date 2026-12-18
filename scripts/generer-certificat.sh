#!/usr/bin/env bash
# Génère un certificat auto-signé pour le développement (sockets SSL et HTTPS).
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p certs
rm -f certs/serveur.p12
keytool -genkeypair -alias medmon -keyalg RSA -keysize 2048 -validity 365 \
  -dname "CN=localhost, OU=Dev, O=MedMon, C=FR" -ext "SAN=dns:localhost,ip:127.0.0.1" \
  -storetype PKCS12 -keystore certs/serveur.p12 -storepass changeit -keypass changeit
echo "Certificat créé : certs/serveur.p12"
