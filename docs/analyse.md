# Analyse du projet

## 1. La consigne

> **Simulation d'un système de télésurveillance médicale.** Mots-clés : Java, réseau, sécurité, interface graphique,
> base de données. Plusieurs données sur les patients (fréquence cardiaque, tension artérielle, saturation en oxygène...)
> arrivent régulièrement au niveau d'un serveur qui les traite et les stocke dans une base de données. Les appareils
> sont simulés par des programmes clients. Un tableau de bord permet au personnel hospitalier de surveiller les
> patients à distance et en direct (les données reçues doivent être affichées le plus rapidement possible).
> Les données étant sensibles, l'aspect sécurité de ce projet est important.

Précisions du professeur (séance du 13/12/2026 et mail, voir le compte rendu de séance) : Java sans framework
(pas de Spring Boot), sockets SSL/TLS, interface HTML + JavaScript vanilla, serveur et tableau de bord dans un même
programme sur le poste de surveillance du service, PostgreSQL ou SQLite à départager par des tests de performance,
tout réglage modifiable sans toucher au code.

## 2. Acteurs

```mermaid
flowchart LR
    inf(["Infirmier·e / médecin<br/>au poste de surveillance"])
    adm(["Administrateur<br/>(installation, comptes, seuils)"])
    app(["Appareil de chevet<br/>(simulé)"])
    sys[["Système de surveillance"]]
    app -- "envoie les mesures" --> sys
    sys -- "affiche en direct, alerte" --> inf
    inf -- "consulte l'historique, se connecte" --> sys
    adm -- "configure, crée les comptes, certificats" --> sys
```

## 3. Exigences

Chaque exigence a un identifiant pour être citée dans les ADR, les tests et la soutenance.

### Fonctionnelles

| Id | Exigence | Source | État |
| --- | --- | --- | --- |
| F1 | Recevoir les mesures de plusieurs appareils en même temps | consigne, séance 11:53 | fait |
| F2 | Traiter plusieurs paramètres vitaux de façon générique (FC, tension, SpO2...) | consigne | fait (6 paramètres, [ADR 0013](adr/0013-parametres-vitaux.md)) |
| F3 | Afficher chaque mesure en direct sur le tableau de bord | consigne | fait (SSE) |
| F4 | Lever une alerte quand une mesure sort de sa plage de référence | séance 05:02 | fait |
| F5 | Éviter les fausses alertes (pic passager, oscillation autour du seuil) | équipe, sécurité patient | fait ([ADR 0006](adr/0006-fausses-alertes.md)) |
| F6 | Distinguer avertissement et urgence critique | équipe | fait |
| F7 | Signaler un appareil qui n'envoie plus rien (perte de signal) | équipe | fait |
| F8 | Stocker chaque mesure par patient avec son horodatage | séance 03:32 | fait |
| F9 | Consulter l'historique d'un patient | consigne | fait |
| F10 | Simuler des appareils aux valeurs réalistes, avec épisodes anormaux | séance 09:20 | fait (6 paramètres, 22 pathologies dans 2 services, [ADR 0017](adr/0017-patients-sejours-sih.md), [ADR 0037](adr/0037-deux-services.md)) |
| F11 | Acquitter une alerte (qui, quand) | équipe | fait ([ADR 0012](adr/0012-durcissement.md)) |
| F12 | Alarme sonore, et escalade si personne n'acquitte | équipe | fait ([ADR 0023](adr/0023-alarme-sonore-escalade.md)) |
| F13 | Donner les mesures à un autre logiciel (HL7, FHIR) | équipe | fait, en lecture ([ADR 0024](adr/0024-interoperabilite-fhir-hl7.md)) |
| F14 | Régler les seuils d'alerte d'un patient | hicham | fait, par le médecin ([ADR 0025](adr/0025-seuils-reglables.md)) |
| F15 | Régler les seuils d'alerte de tout le service | hicham | fait, par le médecin ([ADR 0027](adr/0027-seuils-du-service.md)) |
| F16 | Transférer un patient sans perdre alertes ni historique | consignes de l'équipe | fait dans un même poste, d'un lit ou d'un service à l'autre ([ADR 0028](adr/0028-ordre-des-mesures-et-transferts.md), [ADR 0037](adr/0037-deux-services.md)) |
| F17 | Voir l'ECG et l'onde de pouls en direct | consignes de l'équipe | fait, simulé et non enregistré ([ADR 0035](adr/0035-courbes-en-direct.md)) |
| F18 | Exporter le bilan d'un patient | consignes de l'équipe | fait, en PDF, par le médecin ([ADR 0036](adr/0036-bilan-pdf.md)) |

### Non fonctionnelles

| Id | Exigence | Mesure de réussite | État |
| --- | --- | --- | --- |
| N1 | Affichage « le plus rapidement possible » | latence réception → navigateur mesurée (voir decisions.md) | mesuré |
| N2 | Tenir au moins 1000 patients | débit et latence stables à 1000 appareils | mesuré |
| N3 | Confidentialité des données en transit | TLS 1.3/1.2 partout, aucun port en clair | fait |
| N4 | Seuls les vrais appareils envoient des mesures | TLS mutuel, CN = identifiant de l'appareil | fait |
| N5 | Seuls les soignants voient les données, chacun selon son rôle | connexion obligatoire, mots de passe hachés, droits vérifiés par le serveur (ADR 0019) | fait |
| N6 | Tout réglage hors du code | config.properties + variables MEDMON_* | fait |
| N7 | Robustesse : une panne de base ne bloque pas l'affichage ni les alertes | écran d'abord, file d'écriture bornée | fait |
| N9 | Confidentialité des données stockées | identités chiffrées en base (ADR 0021), sauvegardes chiffrées (ADR 0022) | fait |
| N10 | Repartir après un sinistre, savoir que le poste est tombé | sauvegarde quotidienne restaurée pour vérification, supervision externe (ADR 0022) | fait |
| N8 | Choix justifiés par des mesures | tableau de décision chiffré | en cours |

## 4. Contraintes imposées

| Contrainte | Conséquence |
| --- | --- |
| Java sans framework | Serveur HTTPS du JDK (`com.sun.net.httpserver`), JDBC pur, pool de connexions maison |
| Sockets SSL/TLS | `SSLServerSocket`, protocole texte maison ([protocole.md](protocole.md)) |
| HTML + JS vanilla | Une page statique servie par le programme, `EventSource` pour le direct |
| Un seul programme sur le poste de surveillance | Réception, traitement, base et tableau de bord dans le même processus |
| Échéance 7 janvier 2027, présentation de 10 minutes | Itérations courtes, documentation au fil de l'eau |

## 5. Risques

| Risque | Gravité | Parade |
| --- | --- | --- |
| Fausses alertes ignorées par les soignants (fatigue d'alarme) | patient en danger | délai de confirmation, hystérésis, gravité ([ADR 0006](adr/0006-fausses-alertes.md)) |
| Appareil débranché sans que personne le voie | patient non surveillé | alerte SIGNAL_PERDU côté serveur |
| Fausses mesures injectées sur le réseau | mauvaise décision médicale | TLS mutuel ([ADR 0007](adr/0007-securite.md)) |
| Base lente ou en panne | perte d'historique, ralentissement | écriture par lots dans une file bornée, l'écran passe avant |
| Navigateur lent | ralentit tous les appareils | file par navigateur, déconnexion au-delà d'un seuil |
| Saturation à 1000 patients | affichage en retard | bancs de charge, threads virtuels, ReentrantLock |
