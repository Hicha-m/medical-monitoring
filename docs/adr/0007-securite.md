# 0007. TLS mutuel et connexion des soignants

- Statut : acceptée ; complétée par les ADR [0012](0012-durcissement.md) (audit), [0019](0019-roles.md) (rôles) et [0020](0020-revocation.md) (révocation)
- Date : 2026-12-18
- Exigences : N3, N4, N5 ; consigne : « les données étant sensibles, la sécurité est importante »

## Contexte
TLS seul chiffre les échanges mais n'authentifie que le serveur : n'importe quel programme qui connaît le port peut
envoyer de fausses mesures pour n'importe quel patient. Et le tableau de bord était lisible par tout le réseau.

## Options étudiées
| Menace | Options | Choix |
| --- | --- | --- |
| Faux appareil | jeton secret dans chaque message ; TLS mutuel (certificat client) | TLS mutuel : vérifié pendant la négociation, rien à ajouter au protocole |
| Appareil qui se fait passer pour un autre | confiance dans le message ; comparer au certificat | CN du certificat = `appareilId` de chaque mesure |
| Accès au tableau de bord | aucun ; authentification HTTP Basic ; formulaire + session | formulaire + cookie de session (Basic renvoie le mot de passe à chaque requête et ne se déconnecte pas) |
| Stockage des mots de passe | en clair ; SHA-256 ; PBKDF2 | PBKDF2-HMAC-SHA256, 210 000 itérations, sel aléatoire (inclus dans le JDK) |

## Décision
- Une autorité de certification du service signe le certificat du serveur et un certificat par appareil
  (`scripts/generer-certificat.sh`). TLS 1.3 et 1.2 seulement.
- Connexion des soignants : session aléatoire de 256 bits, cookie `HttpOnly; Secure; SameSite=Strict`, 12 h (fin de session : ADR 0039),
  blocage d'un identifiant pendant 1 min après 5 échecs, contrôle de l'en-tête `Origin`.
- En-têtes HSTS, CSP, `X-Frame-Options: DENY`, `Referrer-Policy: same-origin` (no-referrer faisait envoyer « Origin: null » par Chromium et bloquait la connexion).
- `securite.mode=production` refuse de démarrer avec un mot de passe par défaut ou une protection désactivée.

## Conséquences
- Chaque nouvel appareil doit recevoir un certificat. Pour les bancs à 1000 appareils, un certificat commun avec
  `reception.verifierIdentiteAppareil=false`.
- Les sessions sont en mémoire : un redémarrage du poste oblige à se reconnecter.
- Au moment de cette décision, pas de rôles : ils sont arrivés avec l'ADR 0019. Journal d'audit et durcissement : ADR 0012.
