# Sécurité : fiche des menaces

> Réponse honnête à la question « est-ce vraiment sûr ? ». Pour chaque menace : ce qui la bloque dans le code,
> le test qui le prouve, et ce qui reste ouvert. Méthode : STRIDE (usurpation, altération, répudiation,
> divulgation, déni de service, élévation de privilèges) appliquée aux deux portes d'entrée du programme.

## Surface d'attaque

| Porte | Qui s'y connecte | Protection d'entrée |
| --- | --- | --- |
| Port 9443 (sockets TLS) | appareils de mesure | TLS 1.3/1.2, **certificat client obligatoire** signé par l'autorité du service |
| Port 8443 (HTTPS + SSE) | navigateurs des soignants | TLS, **connexion obligatoire** (mot de passe PBKDF2, session 256 bits) |
| Port 8444 (HTTPS, régie) | administrateurs de la simulation | **processus du simulateur, pas du poste** ; 127.0.0.1 par défaut ; comptes admin séparés ; voir R1–R4 |
| PostgreSQL | le programme seul | même machine (programme unique, ADR 0002), mot de passe refusé s'il vaut « medmon » en production |

## Menaces côté appareils (port 9443)

| # | Menace | Parade | Preuve | Reste ouvert |
| --- | --- | --- | --- | --- |
| A1 | Faux appareil sur le réseau | TLS mutuel : sans certificat signé par l'autorité, la négociation échoue | `TlsMutuelTest.clientSansCertificatEstRefuse` | — |
| A2 | Appareil qui envoie au nom d'un autre | CN du certificat = `appareilId` de chaque ligne | `TlsMutuelTest.appareilQuiSeFaitPasserPourUnAutreEstRejete` | — |
| A3 | Appareil volé ou perdu | `reception.appareilsRevoques` : refusé dès la connexion, même avec un certificat valide | `TlsMutuelTest.appareilRevoqueEstRefuseMalgreSonCertificatValide` | Pas de CRL/OCSP : la liste est dans la configuration (redémarrage) |
| A4 | Appareil compromis qui écrit dans le dossier d'un **autre patient** | un appareil reste attaché au premier patient et à la chambre qu'il annonce | `ControlesMesuresTest.appareilResteAttacheAuPremierPatient` | Changer un appareil de patient demande un redémarrage (pas d'écran d'admission) |
| A5 | Horodatage falsifié pour **fermer ou retarder une alerte** (le moteur suit l'horodatage des mesures) | refus au-delà de 5 s d'avance ou 30 s de retard sur l'horloge du serveur | `ControlesMesuresTest.horodatageDuFuturOuTropAncienRefuse` | Les horloges doivent être synchronisées (NTP) |
| A6 | Valeur impossible (capteur en panne, injection) qui déclenche une fausse alerte | plage physiologique par paramètre (FC 0–350 bpm) | `ControlesMesuresTest.valeurImpossibleRefusee` | — |
| A7 | Inondation par un appareil fou (déni de service sur le pipeline et la base) | seau à jetons de 20 mesures/s par connexion, ligne bornée à 1024 caractères, 10 000 connexions au plus, appareil muet déconnecté après 10 s | `ControlesMesuresTest.debitLimiteParConnexion`, `ServeurReceptionTest` | Pas de limite par adresse IP sur les poignées de main TLS |
| A8 | Identifiant piégé (HTML, retour chariot) qui ressort dans la page ou forge des lignes de journal | identifiants limités à `[A-Za-z0-9_-]{1,32}` dès le décodage ; textes externes nettoyés avant le journal | `CodecMessageTest.rejetteLesIdentifiantsDangereux` | — |

## Menaces côté tableau de bord (port 8443)

| # | Menace | Parade | Preuve | Reste ouvert |
| --- | --- | --- | --- | --- |
| W1 | Lecture des données sans compte | toutes les routes de données exigent une session ; 401 sur l'API, redirection sur les pages | `ServeurWebTest` | — |
| W2 | Mot de passe deviné (force brute) | 5 échecs → identifiant bloqué 1 min ; **20 échecs depuis une adresse → adresse bloquée** (contre la pulvérisation sur plusieurs identifiants) | `AuthentificationTest.blocageApresCinqEchecs`, `…pulverisationDepuisUneAdresse…` | — |
| W3 | Flot de tentatives pour saturer le CPU (PBKDF2 ≈ 100 ms chacune) et gêner la réception des mesures | 4 vérifications simultanées au plus ; table des échecs bornée à 10 000 entrées | `AuthentificationTest.identifiantsInventesEnMasse…` | — |
| W4 | Deviner si un identifiant existe (temps de réponse) | empreinte factice **avec le même nombre d'itérations** que les vrais comptes | revue de code | — |
| W5 | Vol de session (XSS, sous-domaine, HTTP) | cookie `__Host-` `HttpOnly; Secure; SameSite=Strict` ; CSP `script-src 'self'` ; aucune donnée insérée en HTML brut | `ServeurWebTest` | Pas de rotation du jeton en cours de garde |
| W6 | Requête forgée depuis un autre site (CSRF) : acquitter une alerte à l'insu du soignant | SameSite=Strict + contrôle d'`Origin` + en-tête `X-Medmon-Action` obligatoire (déclenche un pré-vol CORS refusé) | `ServeurWebTest.acquittementPartageEtTrace` | — |
| W7 | Inclusion de la page dans une autre (clickjacking) | `X-Frame-Options: DENY`, `frame-ancestors 'none'`, COOP/CORP same-origin | `ServeurWebTest` | — |
| W8 | **Répudiation** : « ce n'est pas moi qui ai acquitté » | acquittement enregistré en base avec l'identifiant et l'heure, partagé par tous les écrans ; journal d'audit (connexions, refus, déconnexions, acquittements) en ajout seul | `SqliteRepositoriesTest.acquittementUniqueEtJournalDAudit` | Les consultations de dossiers ne sont pas encore tracées ; pas de rôles |
| W9 | Fichier hors du dossier web (traversée de répertoire) | liste blanche de caractères, refus de `..`, ressources du jar seulement | `ServeurWebTest.refuseLaTraverseeDeRepertoire` | — |
| W10 | **Sortie de données en masse** par les exports FHIR et HL7 | droit `EXPORTER` (médecins), 6 h et 1000 mesures par requête, ni numéro de sécurité sociale ni coordonnées, chaque export au journal d'audit avec le patient | `RolesTest.seulLeMedecinExporteEtChaqueExportEstTrace`, `ServiceInteropTest` | Pas de limite du nombre d'exports par heure |

## Menaces côté régie de la simulation (port 8444, ADR 0015)

| # | Menace | Parade | Preuve | Reste ouvert |
| --- | --- | --- | --- | --- |
| R1 | Un soignant (ou sa session volée) pilote les patients simulés | comptes administrateurs dans un autre fichier, sessions en mémoire d'un autre processus, cookie d'un autre nom : une session soignant ne vaut rien ici | `ServeurRegieTest.un_cookie_de_soignant_n_ouvre_pas_la_regie` | — |
| R2 | Le poste de surveillance contient une porte dérobée capable d'inventer des mesures | la régie est dans le simulateur ; le poste ne reçoit que des mesures par socket TLS mutuel, contrôlées comme les autres | revue de code (aucun changement dans `app`, `web`, `reception`) | — |
| R3 | Commande forgée depuis un autre site (CSRF) | POST seulement, `Origin` vérifiée, en-tête `X-Medmon-Action` obligatoire, cookie SameSite=Strict | `ServeurRegieTest.commande_sans_entete_ou_d_un_autre_site_refusee` | — |
| R4 | Régie joignable depuis le réseau du service | écoute sur 127.0.0.1 par défaut (`simulateur.regie.adresse`) ; `simulateur.regie=desactivee` la retire | configuration | En Docker il faut 0.0.0.0 : ne publier le port que sur un réseau de confiance |
| R5 | Régie publiée sur Internet (nom public du tunnel Cloudflare) : n'importe qui peut tenter de deviner le mot de passe admin et, s'il y parvient, simuler un arrêt cardiaque ou couper des appareils | mot de passe PBKDF2, blocage après échecs, sessions de 12 h, port publié seulement sur 127.0.0.1 du VPS (seul le tunnel y accède) | configuration (`docker-compose.yml`, service `simulateur`) | **Conseillé** : protéger le nom public par Cloudflare Access (Zero Trust > Access > Applications, règle « e-mails autorisés ») : personne n'atteint la page de connexion sans s'être identifié chez Cloudflare. À défaut, garder l'accès par tunnel SSH |
| R6 | Blocage de l'admin par un tiers : derrière le tunnel, toutes les connexions arrivent de la passerelle Docker (172.28.0.1), donc les échecs d'un attaquant bloquent aussi l'admin | Cloudflare Access (R5) empêche ces tentatives | — | La régie ne lit pas encore `X-Forwarded-For` (le poste le fait, `web.proxysDeConfiance`) |

## Disponibilité et intégrité des alertes

| # | Menace | Parade | Preuve |
| --- | --- | --- | --- |
| D1 | Base en panne : une alerte levée pendant la panne disparaît de l'historique | elle est diffusée tout de suite, gardée en mémoire et **réécrite dès que la base répond** (ouverture et fermeture) | `PipelineTraitementTest.alerteOuverteEtFermeePendantUnePanne…` |
| D2 | Navigateur figé qui bloque la diffusion | file bornée par navigateur, déconnexion du navigateur trop lent (D-07) | campagne de charge |
| D3 | Appareil qui se tait | alerte technique SIGNAL_PERDU après 10 s, enregistrée même sans écran ouvert | `PipelineTraitementTest` |

## Ce que le projet ne couvre pas (assumé, hors simulation)

- Chiffrement des données au repos (disque de la base) : à confier au système (LUKS, BitLocker) sur le vrai poste.
- Hébergement de données de santé (HDS), sauvegardes chiffrées, durée de conservation.
- Gestion du cycle de vie des certificats (renouvellement, CRL/OCSP) : ici une autorité de développement.
- Rôles (infirmier, médecin, administrateur) et double authentification.
