# Décisions d'architecture (ADR)

Un ADR (Architecture Decision Record) note **une** décision : le contexte, les options étudiées, le choix et ses
conséquences. On n'efface pas un ADR : si une décision change, on en écrit un nouveau qui remplace l'ancien.
Les chiffres viennent du [tableau de décision](../decisions.md) ; les ADR y renvoient au lieu de les recopier.

| N° | Décision | Statut |
| --- | --- | --- |
| [0001](0001-java-sans-framework.md) | Java 21 sans framework | Acceptée (imposée) |
| [0002](0002-programme-unique.md) | Un seul programme sur le poste de surveillance | Acceptée (imposée) |
| [0003](0003-sockets-tls-protocole-texte.md) | Sockets TLS et protocole texte d'une ligne par mesure | Acceptée |
| [0004](0004-sse.md) | Server-Sent Events pour le direct | Acceptée |
| [0005](0005-persistance-abstraite.md) | Persistance derrière des interfaces, PostgreSQL et SQLite comparés | Acceptée |
| [0006](0006-fausses-alertes.md) | Règles contre les fausses alertes | Acceptée |
| [0007](0007-securite.md) | TLS mutuel et connexion des soignants | Acceptée |
| [0008](0008-interface-html-js.md) | Interface HTML, CSS et JavaScript vanilla | Acceptée (imposée) |
| [0009](0009-concurrence.md) | Threads virtuels et verrous par patient | Acceptée |
| [0010](0010-ecriture-par-lots.md) | Écriture des mesures par lots | Acceptée |
| [0011](0011-appareils-simules.md) | Appareils 100 % simulés | Acceptée (imposée) |
| [0012](0012-durcissement.md) | Durcissement : contrôles des mesures, acquittement tracé, alertes rejouées après panne | Acceptée |
| [0013](0013-parametres-vitaux.md) | Six paramètres vitaux, chacun à sa fréquence | Acceptée |
| [0014](0014-conservation.md) | Conservation : mesures brutes 24 h, puis résumé par minute | Remplacée en partie par 0016 et 0018 |
| [0015](0015-regie-simulation.md) | Régie de la simulation servie par le simulateur, avec un langage de scénario | Acceptée |
| [0016](0016-stockage-compact-et-budgets.md) | Stockage compact (52 o/mesure) et budgets de place : brutes 1 Go, total 2 Go | Acceptée ; format remplacé par 0018 |
| [0017](0017-patients-sejours-sih.md) | Patients réalistes, séjours, messages d'admission du SIH, seuils par pathologie | Acceptée |
| [0018](0018-donnees-long-terme.md) | Données long terme : blocs d'une minute, contexte des alertes, bilans de séjour | Acceptée |
| [0019](0019-roles.md) | Trois rôles (infirmier, médecin, administrateur), vérifiés par le serveur | Acceptée |
| [0020](0020-revocation.md) | Révocation des certificats sans redémarrage | Acceptée |
| [0021](0021-chiffrement-au-repos.md) | Chiffrement au repos : identités dans l'application, disque avec LUKS | Acceptée |
| [0022](0022-sauvegardes-supervision.md) | Sauvegardes chiffrées et vérifiées, supervision externe | Acceptée |
| [0023](0023-alarme-sonore-escalade.md) | Alarme sonore, et escalade vers le médecin quand personne n'acquitte | Acceptée |
| [0024](0024-interoperabilite-fhir-hl7.md) | Lecture en HL7 FHIR R4 et message HL7 v2 | Acceptée |
| [0025](0025-seuils-reglables.md) | Seuils d'alerte réglables patient par patient, par le médecin | Acceptée |
| [0026](0026-interface-lisible.md) | Interface : gravité par le cadre, paramètre par la couleur, téléphone | Acceptée |
| [0027](0027-seuils-du-service.md) | Seuils d'alerte de tout le service, réglables à l'écran | Acceptée |
| [0028](0028-ordre-des-mesures-et-transferts.md) | Doublons, mesures en retard, un appareil par patient, transferts | Acceptée |
| [0029](0029-reseaux-docker.md) | Deux réseaux Docker, images à version fixe | Acceptée |
| [0030](0030-lit-deja-occupe.md) | Deuxième patient sur un lit occupé : refusé et mis en attente | Acceptée |
| [0031](0031-etat-des-moniteurs.md) | État des moniteurs, déduit et non stocké | Acceptée |
| [0032](0032-numero-de-sequence.md) | Numéro de séquence dans chaque message, pour compter les mesures perdues | Acceptée |
| [0033](0033-alerte-affichee-avant-la-base.md) | Une alerte s'affiche avant d'être écrite en base | Acceptée |
| [0034](0034-migrations-numerotees.md) | Migrations numérotées du schéma, sans dépendance | Acceptée |
| [0035](0035-courbes-en-direct.md) | Courbes ECG et pouls en direct, à la demande, jamais enregistrées | Acceptée |
| [0036](0036-bilan-pdf.md) | Bilan du séjour en PDF, écrit sans bibliothèque | Acceptée |
| [0037](0037-deux-services.md) | Deux services, réanimation adulte et USC, et transfert de l'un à l'autre | Acceptée |
| [0038](0038-decoupage-serveur-web-et-page.md) | Serveur web et page découpés en un fichier par sujet, modules JavaScript natifs | Acceptée |
| [0039](0039-ecran-apres-la-session.md) | À la fin de la session, l'écran affiche et sonne encore, sans pouvoir agir | Acceptée |

Modèle d'un nouvel ADR : [modele.md](modele.md).
