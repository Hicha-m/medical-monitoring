# Protocole appareil → serveur

Transport : socket TCP chiffrée en TLS (`SSLSocket`), port `reception.port` (9443 par défaut).
Chaque appareil ouvre **une connexion persistante** et envoie une ligne UTF-8 par mesure, terminée par `\n`.

```
MESURE|v2|<appareilId>|<patientId>|<chambre>|<TYPE>|<valeur>|<horodatageEpochMillis>|<demarrageEpochMillis>|<sequence>
```

| Champ | Exemple | Règle |
| --- | --- | --- |
| entête | `MESURE` | fixe |
| version | `v2` | permet de faire évoluer le format ; la `v1`, sans les deux derniers champs, reste acceptée |
| appareilId | `APP-101` | non vide, sans `\|` |
| patientId | `PAT-001` | non vide, sans `\|` |
| chambre | `101` | non vide, sans `\|` |
| TYPE | `FREQUENCE_CARDIAQUE` | une constante de `TypeParametre` : FREQUENCE_CARDIAQUE, SATURATION_OXYGENE, PRESSION_SYSTOLIQUE, PRESSION_DIASTOLIQUE, FREQUENCE_RESPIRATOIRE, TEMPERATURE. Valeur refusée hors de la plage plausible du type (ADR 0012) |
| valeur | `72.00` | décimal, point comme séparateur |
| horodatage | `1766080000000` | millisecondes depuis 1970 (UTC), heure de l'appareil |
| démarrage | `1766070000000` | heure d'allumage du moniteur, en millisecondes depuis 1970 ; ne change pas à une reconnexion |
| séquence | `4217` | de 1 à 2 147 483 647, puis de nouveau 1 ; +1 à chaque mesure, tous paramètres confondus |

Le serveur ne répond pas. Une ligne invalide est journalisée et ignorée, la connexion reste ouverte.
Deux lignes de même patient, type et horodatage sont un doublon : la seconde est ignorée. Une ligne plus ancienne que la
dernière reçue est gardée dans l'historique sans changer la valeur actuelle ([ADR 0028](adr/0028-ordre-des-mesures-et-transferts.md)).
Un trou dans les numéros = autant de mesures perdues. Un nouveau démarrage veut dire que le moniteur repart de 1
([ADR 0032](adr/0032-numero-de-sequence.md)).
Encodage et décodage : `com.medmon.protocole.CodecMessage`.

## Courbes ECG et pouls

Même connexion, mêmes contrôles qu'une mesure, mais un entête à part ([ADR 0035](adr/0035-courbes-en-direct.md)) :

```
ONDE|v1|<appareilId>|<patientId>|<chambre>|<ECG ou POULS>|<pasMs>|<horodatageEpochMillis>|<échantillons en base64>
```

- `pasMs` : durée entre deux points, de 2 à 40 ms (8 pour l'ECG, 16 pour le pouls). L'horodatage est celui du premier point.
- Un octet par point, 500 points au plus, base64 sans `=`. ECG : 128 vaut 0 mV, un pas vaut 0,02 mV. Pouls : 0 à 255, sans unité.
- 40 morceaux par seconde et par connexion au plus. Affichés en direct, jamais enregistrés, sans effet sur les alertes.

Encodage et décodage : `com.medmon.protocole.CodecOnde`.

## Pourquoi ce format plutôt que JSON ou HTTP

- Une ligne texte se lit avec un `BufferedReader` : aucun parseur ni dépendance.
- Plus compact que JSON pour un message envoyé chaque seconde par chaque appareil.
- La version dans chaque ligne permet d'ajouter des champs sans casser les anciens appareils.
- Une connexion persistante évite de refaire la négociation TLS à chaque mesure, contrairement à une requête HTTP par mesure.

## Messages du SIH (admissions, sorties)

Sur la même connexion TLS mutuelle, et **seulement avec le certificat `CN=SIH`** (`reception.sourcesAdmission`),
trois messages d'une ligne (ADR 0017), dates en millisecondes depuis 1970 (UTC). Champs `clé=valeur` séparés par `;`, valeurs où `% ; = |` et les caractères
de contrôle sont échappés en `%XX`, puis vérifiées (lettres, chiffres, ponctuation simple, 160 caractères au plus).

```
ADMISSION|v1|sejour=SB2K9Q1-17;unite=USC;chambre=104;lit=A;appareil=APP-104;pathologie=COLECTOMIE;motif=Suites de colectomie pour cancer du côlon;medecin=...;entree=Urgences;admission=1766160660000;sortiePrevue=1766510040000;ipp=416196626;nom=Brunet;prenom=Simon;sexe=M;naissance=1966-02-02;nir=166026924932588;groupe=A+;taille=177;poids=60.1;tel=06 39 98 71 57;adresse=...;cp=69003;ville=Lyon;allergies=...;atcd=...;traitement=...;medecinTraitant=...;prevenir=...;lien=Sœur;telPrevenir=...
SORTIE|v1|sejour=SB2K9Q1-17;motif=RETOUR_DOMICILE;date=1766510040000
RECENSEMENT|v1|etape=debut;unite=USC      (puis une ADMISSION par séjour en cours, puis etape=fin)
```

Une admission d'un séjour déjà connu le met à jour (changement d'appareil ; transfert, noté dans la table `mouvement`) ; un séjour clos n'est
jamais rouvert. Une admission dans un lit occupé par un autre patient est refusée et mise en attente ([ADR 0030](adr/0030-lit-deja-occupe.md)). À chaque connexion, le SIH renvoie les sorties récentes puis un recensement : les séjours en
cours absents du recensement sont clos (« sortie non transmise »). Un SIH qui couvre plusieurs services envoie **tous** les `etape=debut`, puis les
admissions, puis tous les `etape=fin` : un patient transféré pendant la coupure n'est ainsi pas pris pour un patient parti ([ADR 0037](adr/0037-deux-services.md)).
