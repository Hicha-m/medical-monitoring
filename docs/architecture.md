# Architecture

Un seul programme Java, le **poste de surveillance**, reçoit les mesures des appareils par sockets TLS, décide des
alertes, enregistre l'historique et sert le tableau de bord en HTTPS. Le navigateur reçoit les mesures en direct
par SSE. Les appareils sont des programmes clients (le simulateur).

## 1. Vue d'ensemble

```mermaid
flowchart LR
    subgraph Chambres["Chambres (simulateur)"]
        A1["Appareil APP-101"]
        A2["Appareil APP-102"]
        An["... 1000 appareils"]
    end
    subgraph Poste["Poste de surveillance : un seul processus Java"]
        R["Réception<br/>SSLServerSocket :9443<br/>TLS mutuel"]
        P["Pipeline de traitement"]
        M["Moteur d'alertes<br/>seuils + règles anti-fausses alertes"]
        E["Écrivain par lots"]
        W["Serveur web<br/>HttpsServer :8443"]
        S["Diffuseur SSE"]
        V["Veille des signaux<br/>chaque seconde"]
    end
    DB[("PostgreSQL<br/>ou SQLite")]
    N["Navigateur<br/>HTML + JS vanilla"]

    A1 & A2 & An -- "une ligne par mesure (TLS 1.3)" --> R
    R --> P
    P -- "1. tout de suite" --> S
    P -- "2." --> M
    M -- "alertes" --> DB
    P -- "3. file bornée" --> E --> DB
    V --> P
    S -- "SSE /events" --> N
    W -- "pages, /api/historique" --> N
    W --> DB
```

Règle centrale : **l'écran d'abord**. Une mesure ou une alerte part vers les navigateurs avant toute écriture en
base, et les alertes ont leur propre file d'écriture ([ADR 0033](adr/0033-alerte-affichee-avant-la-base.md)).

## 2. Paquets Java

```mermaid
flowchart TB
    app["app<br/>Application, PosteSurveillance : assemblage"]
    config["config<br/>Configuration validée au démarrage"]
    reception["reception<br/>ServeurReception, ContexteTls"]
    protocole["protocole<br/>CodecMessage, CodecOnde"]
    traitement["traitement<br/>PipelineTraitement, MoteurAlertes, ReglesAlerte"]
    persistance["persistance<br/>interfaces + jdbc, postgres, sqlite, memoire, EcrivainParLots"]
    web["web<br/>ServeurWeb, DiffuseurSse, FluxOndes, Json"]
    securite["securite<br/>Authentification, MotsDePasse"]
    modele["modele<br/>Mesure, Alerte, Seuil, Gravite..."]
    admissions["admissions<br/>RegistreSejours : séjours en cours, seuils du patient"]
    patients["patients<br/>Patient, Sejour, Pathologie, CodecAdmission"]
    interop["interop<br/>export FHIR R4 et HL7 v2"]
    export["export<br/>bilan du séjour en PDF"]
    diffusion["diffusion<br/>DiffuseurEvenements (interface)"]
    simulateur["simulateur<br/>appareils, SIH et régie<br/>(programme client séparé)"]

    app --> config & reception & traitement & persistance & web & securite & admissions
    admissions --> patients & persistance & traitement
    web --> diffusion
    web --> export
    export --> modele & patients
    interop --> web & persistance & patients
    traitement --> diffusion
    simulateur --> patients
    reception --> protocole & traitement
    traitement --> persistance & modele
    web --> securite & persistance
    simulateur --> protocole & reception
    persistance --> modele
```

Le traitement ne dépend que d'interfaces (`MesureRepository`, `AlerteRepository`, `DiffuseurEvenements`) :
on change de base ou de mode de diffusion sans toucher au moteur d'alertes, et les tests utilisent des faux en mémoire.

## 3. Parcours d'une mesure

```mermaid
sequenceDiagram
    autonumber
    participant A as Appareil
    participant R as Réception (thread virtuel)
    participant P as Pipeline
    participant S as Diffuseur SSE
    participant M as Moteur d'alertes
    participant BA as Base (alertes)
    participant E as Écrivain par lots
    participant N as Navigateur

    A->>R: ligne MESURE v2 APP-101 PAT-001 FC 72.00 n° 4217
    R->>R: décode, vérifie que APP-101 = CN du certificat
    R->>P: consommer(mesure)
    P->>S: publierMesure (file du navigateur)
    S-->>N: event: mesure (quelques ms)
    P->>M: evaluer(mesure), sous verrou (patient, type)
    alt alerte ouverte ou fermée
        M-->>P: ResultatEvaluation
        P->>S: publierAlerte (sans numéro)
        S-->>N: event: alerte
        P-)BA: file des alertes, thread ecrivain-alertes
        BA-->>S: numéro de l'alerte
        S-->>N: event: alerte (avec son numéro)
    end
    P->>E: enregistrer (file bornée)
    E->>E: paquet de 500 mesures ou 200 ms
    E-)BA: INSERT par lots
```

## 4. Cycle de vie d'une alerte

Détail des règles dans l'[ADR 0006](adr/0006-fausses-alertes.md).

```mermaid
stateDiagram-v2
    [*] --> Normal
    Normal --> Episode: valeur hors plage
    Episode --> Normal: retour avant la confirmation (pic passager, aucune alerte)
    Episode --> Alerte: hors plage depuis 10 s (3 s si critique)
    Alerte --> Alerte: aggravation en CRITIQUE (sans délai)
    Alerte --> Retour: valeur revenue au-delà de la marge d'hystérésis
    Retour --> Alerte: repasse dans la marge ou hors plage
    Retour --> Normal: revenue depuis 5 s, alerte fermée
    Normal --> SignalPerdu: aucune mesure depuis 10 s
    Alerte --> SignalPerdu: aucune mesure depuis 10 s
    SignalPerdu --> Normal: mesure reçue
```

`SIGNAL_PERDU` est suivie à part : elle ne ferme pas une alerte physiologique en cours.

Une fois l'alerte annoncée, quelqu'un doit l'acquitter ([ADR 0023](adr/0023-alarme-sonore-escalade.md)). Délais pour une
alerte critique, puis pour un avertissement :

```mermaid
stateDiagram-v2
    [*] --> Annoncee: alarme sonore
    Annoncee --> Rappel: sans réponse après 60 s / 300 s
    Rappel --> MedecinAppele: sans réponse après 180 s / 900 s
    Annoncee --> [*]: acquittée ou terminée
    Rappel --> [*]: acquittée ou terminée
    MedecinAppele --> [*]: acquittée ou terminée
```

## 5. Sécurité

```mermaid
flowchart LR
    CA["Autorité du service<br/>autorite.p12"]
    CA -- signe --> SC["Certificat serveur<br/>CN=localhost"]
    CA -- signe --> DC["Certificats appareils et SIH<br/>CN=APP-101, APP-102..., CN=SIH"]
    subgraph Appareil
        DC
    end
    subgraph Poste["Poste de surveillance"]
        SC
        AU["Comptes et rôles<br/>infirmier, médecin, administrateur<br/>PBKDF2"]
    end
    Appareil -- "TLS mutuel : chacun vérifie l'autre" --> Poste
    Nav["Navigateur"] -- "HTTPS + cookie de session<br/>HttpOnly, Secure, SameSite=Strict" --> Poste
```

| Canal | Protection |
| --- | --- |
| Appareil → poste | TLS 1.3/1.2, le serveur exige un certificat d'appareil signé par l'autorité, CN comparé à l'`appareilId` de chaque mesure ; certificat révocable sans redémarrage (ADR 0020) |
| SIH → poste | même liaison, seul le certificat `CN=SIH` peut annoncer une admission ou une sortie (ADR 0017) |
| Navigateur → poste | HTTPS, connexion obligatoire, session de 12 h, blocage après 5 échecs, en-têtes HSTS, CSP, X-Frame-Options ; droits du rôle vérifiés à chaque requête (ADR 0019) |
| Poste → base | même machine ; mot de passe hors du code en production (`MEDMON_DB_MOTDEPASSE`) ; en Docker, réseau à part (ADR 0029) |
| Données stockées | identités chiffrées en AES-256-GCM (ADR 0021), sauvegardes chiffrées et vérifiées (ADR 0022) |
| Démarrage | `securite.mode=production` refuse les mots de passe par défaut et toute sécurité désactivée |

## 6. Concurrence

| Activité | Threads | Pourquoi |
| --- | --- | --- |
| Une connexion d'appareil | un thread virtuel chacune | 1000 connexions bloquantes sans 1000 threads système (voir decisions.md) |
| Évaluation des alertes | verrou `ReentrantLock` par (patient, type) | ordre garanti par patient, pas de blocage du thread porteur |
| Écriture des mesures | un écrivain dédié, file bornée | requêtes par paquets, la base ne freine pas la réception |
| Diffusion SSE | une file et un thread d'envoi par navigateur | un navigateur lent ne ralentit pas les appareils |
| Veille des signaux | un minuteur, chaque seconde | détecter les appareils muets même sans navigateur ouvert |

## 7. Déploiement

```mermaid
flowchart LR
    subgraph Service["Service hospitalier"]
        subgraph PC["Poste de surveillance"]
            J["java ... Application<br/>:9443 TLS, :8443 HTTPS"]
            PG[("PostgreSQL :5432<br/>(local)")]
            B["Navigateur plein écran"]
        end
        CH["Appareils des chambres"]
        T["Autres écrans (optionnel)"]
    end
    CH -- "réseau du service" --> J
    J --> PG
    B --> J
    T -- HTTPS --> J
```

Tout tourne sur le poste de surveillance (demande du professeur) : pas de saut réseau entre la réception et l'écran.
D'autres écrans du service peuvent ouvrir le tableau de bord à distance, après connexion.
