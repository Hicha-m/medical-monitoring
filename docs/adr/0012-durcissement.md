# 0012. Durcissement : ne pas faire confiance à un appareil authentifié

- Statut : acceptée ; liste de révocation remplacée par l'[ADR 0020](0020-revocation.md), attache à la première mesure remplacée par l'admission du SIH pour un patient admis ([ADR 0028](0028-ordre-des-mesures-et-transferts.md))
- Date : 2026-12-18
- Exigences : consigne « données sensibles, sécurité importante » ; fiche des menaces A3 à A8, W2 à W8, D1

## Contexte
L'ADR 0007 garantit **qui** parle (TLS mutuel, connexion des soignants). Mais un appareil légitime peut tomber en
panne, être volé ou compromis : il garde alors un certificat valide. Le moteur d'alertes suit l'horodatage des
mesures, donc une mesure datée du futur peut fermer une vraie alerte. Côté écran, l'acquittement n'était gardé que
dans le navigateur : l'écran voisin ne le voyait pas et personne ne savait qui avait acquitté.

## Options étudiées
| Question | Options | Choix |
| --- | --- | --- |
| Horodatage | celui du serveur / celui de l'appareil sans contrôle / celui de l'appareil borné | appareil, borné à +5 s / −30 s : on garde l'heure réelle de la mesure sans laisser l'appareil piloter les alertes |
| Appareil → patient | confiance / table d'admission en base / attache à la première mesure | attache à la première mesure (aucune saisie, suffit pour la simulation) ; table d'admission si le projet continue |
| Débit | aucun / par adresse IP / par connexion | par connexion (une connexion = un appareil authentifié), 20 mesures/s = 20 fois le débit normal |
| Révocation | CRL / OCSP / liste dans la configuration | liste dans la configuration : rien à héberger |
| Acquittement | navigateur / serveur en mémoire / serveur en base + audit | base + journal d'audit, diffusé en SSE à tous les écrans ; le premier acquittement fait foi |
| Alerte pendant une panne de base | journaliser et perdre / file de rejeu | file de rejeu dédiée aux alertes, vidée chaque seconde |

## Décision
`ControlesMesures` applique horloge, plage, débit, attache et révocation à chaque mesure, après le TLS mutuel.
Chaque refus est compté sur `/api/sante` (`mesuresInvraisemblables`, `mesuresLimitees`, `incoherencesPatient`,
`appareilsRevoquesRefuses`). Les clés sont dans `config.properties` (`reception.*`).

## Conséquences
- Coût mesuré : aucune différence visible au banc de charge à 5000 appareils (p99 27 ms avant, 29 à 35 ms après sur la
  même machine, dans le bruit de la mesure).
- Un appareil réaffecté à un autre patient exigeait un redémarrage du poste ; depuis l'ADR 0017, une admission suffit. Cela reste vrai pour un patient sans admission.
- Les horloges des appareils doivent être synchronisées (NTP) à quelques secondes près.
