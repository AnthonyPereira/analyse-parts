# Analyse Parts

Analyse Parts note de 0 à 100 les sociétés cotées en Europe selon quatre profils d'investisseur
(Qualité, Croissance, Dividende, Value) et explique chaque note ratio par ratio : les 7 places
d'Euronext, et les autres places dont les rapports ESEF sont publiés (pays nordiques, Espagne,
Royaume-Uni, Grèce, Autriche… pas l'Allemagne ; ADR 0020). Les chiffres viennent des rapports
annuels officiels (format ESEF, déposés à l'AMF ou publiés sur filings.xbrl.org). Un modèle
de langage (API Neogen) lit aussi les rapports pour résumer l'activité, les avantages et les risques ;
cette lecture est affichée à côté de la note et n'entre jamais dans son calcul.

En ligne : <https://analyse-parts.anthonypereira.dpdns.org/>, sur un serveur maison. Chaque push sur
`main` y est déployé en quelques minutes (`.github/workflows/deploy.yml`, ADR 0022).

- [Lancer l'application](#lancer-lapplication)
  - [Avec Docker (recommandé)](#avec-docker-recommandé)
  - [Sans Docker](#sans-docker)
  - [Remplir la base](#remplir-la-base)
- [Architecture](#architecture)
  - [Où trouver quoi](#où-trouver-quoi)
- [Tests](#tests)
- [Configuration](#configuration)
- [Documentation](#documentation)

## Lancer l'application

| Outil | Version | Sert à |
|---|---|---|
| JDK | 27 | le backend (le wrapper Maven `mvnw` est fourni, inutile d'installer Maven) |
| Node.js | 24 | le front React |
| PostgreSQL | 17 ou plus | la base ; fourni par Docker, ou installé à la main |
| Docker Desktop | récent | facultatif : la base en conteneur, l'image de production, les tests d'intégration |
| Ollama | récent | facultatif : les embeddings qui choisissent les passages à lire (voir [plus bas](#lecture-des-rapports-par-le-llm-facultatif)) |
| Clé API Neogen | aucune version | facultatif : le modèle qui lit les rapports (voir [plus bas](#lecture-des-rapports-par-le-llm-facultatif)) |

L'application tourne sur deux ports en développement : le backend Spring Boot sur
`http://localhost:8080` (API sous `/api`) et le front Vite sur `http://localhost:5173`, qui relaie
`/api` vers le backend.

### Avec Docker (recommandé)

**Option 1 : développement, la base seule dans Docker.** Spring Boot lit `backend/compose.yaml` et
démarre lui-même un PostgreSQL 17 (base, utilisateur et mot de passe `analyseparts`, port **5433**
pour ne pas gêner un PostgreSQL déjà installé sur 5432). Le conteneur reste allumé après l'arrêt de
l'application, et les données sont gardées dans le volume `pgdata`.

```bash
# terminal 1 : le backend (Docker Desktop doit être lancé)
cd backend
./mvnw spring-boot:run          # Windows : mvnw.cmd spring-boot:run

# terminal 2 : le front
cd frontend
npm install
npm run dev                     # http://localhost:5173
```

Au premier démarrage, Flyway crée les tables (`backend/src/main/resources/db/migration`).
La base est vide : voir [Remplir la base](#remplir-la-base).

**Option 2 : l'image de production, comme sur le serveur.** Un seul conteneur sert l'API et le site
compilé (ADR 0016, 0022). La construction compile le front puis le backend : comptez quelques minutes.
En ligne, `docker-compose.yml` (racine) ajoute la base et le routage Traefik.

```bash
docker build -t analyse-parts .

# avec la base de l'option 1 (déjà démarrée) :
docker run --rm -p 8080:8080 \
  -e DATABASE_URL=jdbc:postgresql://host.docker.internal:5433/analyseparts \
  -e DATABASE_USER=analyseparts -e DATABASE_PASSWORD=analyseparts \
  -e ADMIN_TOKEN="$(openssl rand -hex 32)" \
  analyse-parts
# site et API sur http://localhost:8080
```

L'image démarre avec le profil `prod` (`application-prod.properties`) : pas de Docker Compose, pas
de LLM, et chaque route `/api/admin/**` demande l'en-tête `X-Admin-Token` avec la valeur de
`ADMIN_TOKEN`. En production, ce jeton doit faire au moins 32 caractères, sinon l'application
refuse de démarrer.

### Sans Docker

Il faut un PostgreSQL 17 ou plus installé sur la machine. Créez la base une fois :

```sql
create user analyseparts password 'analyseparts';
create database analyseparts owner analyseparts;
```

Puis désactivez Docker Compose et donnez l'adresse de la base par variables d'environnement
(Spring les lit à la place de `application.properties`) :

```bash
cd backend
export SPRING_DOCKER_COMPOSE_ENABLED=false
export SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/analyseparts
export SPRING_DATASOURCE_USERNAME=analyseparts
export SPRING_DATASOURCE_PASSWORD=analyseparts
./mvnw spring-boot:run
```

Sous Windows PowerShell, remplacez `export NOM=valeur` par `$env:NOM = "valeur"`, et `./mvnw` par
`.\mvnw.cmd`. Le front se lance comme avec Docker (`npm install`, puis `npm run dev`).

Pour un seul exécutable, sans Maven au lancement :

```bash
cd frontend && npm run build && cd ..
cp -r frontend/dist/. backend/src/main/resources/static/   # le site servi par Spring à la racine
cd backend && ./mvnw -DskipTests package
java -jar target/backend-*.jar   # avec les mêmes variables d'environnement ; tout sur :8080
```

Le dossier `static/` ainsi rempli est une copie de build, ignorée par Git.

### Remplir la base

Les données viennent de sources publiques et gratuites ; chaque collecte se lance par une route
d'administration. Dans l'ordre, pour une base vide :

```bash
API=http://localhost:8080/api/admin
# En local, l'en-tête X-Admin-Token est obligatoire (n'importe quelle valeur convient, ex. « local »)
# et l'application n'écoute que sur la machine elle-même (127.0.0.1).
curl -X POST -H "X-Admin-Token: local" "$API/ingestion/euronext"      # ~1 000 sociétés des 7 places Euronext (?mic=XPAR : Paris seule) ; les LEI (GLEIF) suivent seuls
curl -X POST -H "X-Admin-Token: local" "$API/ingestion/factsheets"    # secteur ICB et nombre d'actions (fiches Euronext)
curl -X POST -H "X-Admin-Token: local" "$API/ingestion/esef-issuers?limit=5000"  # sociétés des autres places, par leurs rapports ESEF : ~1 h 30
curl -X POST -H "X-Admin-Token: local" "$API/ingestion/esef?limit=5000"          # rapports annuels ESEF (AMF, puis filings.xbrl.org) : une journée
curl -X POST -H "X-Admin-Token: local" "$API/ingestion/prices"        # derniers cours (Yahoo)
curl -X POST -H "X-Admin-Token: local" "$API/ingestion/price-history?full=true"  # 5 ans de cours
curl -X POST -H "X-Admin-Token: local" "$API/scoring/calibrate"       # barèmes par secteur, à partir des sociétés notées
```

En production, mettez `-H "X-Admin-Token: …"` avec la valeur de `ADMIN_TOKEN` (profil `prod`). Ensuite, des tâches
planifiées tiennent tout à jour : cours chaque minute en séance, historique et change le soir,
fiches Euronext la nuit, nouveaux rapports AMF chaque matin.

Plus rapide : restaurer une copie de base existante (`pg_dump -Fc`, puis `pg_restore`), comme pour
la démo en ligne.

### Lecture des rapports par le LLM (facultatif)

La lecture des rapports annuels et semestriels utilise deux services :

- le modèle qui lit est sur l'API [Neogen](https://neogen.neosoft.fr) (Open WebUI, ADR 0024) : il
  faut une clé API et le réseau ;
- le modèle d'embeddings, qui choisit les passages à lire, tourne en local avec
  [Ollama](https://ollama.com), sur `http://localhost:11434` (ADR 0017).

Sans clé Neogen ou sans Ollama, le reste de l'application fonctionne ; les lectures échouent
simplement. Pour l'activer :

Créez la clé dans Open WebUI (Paramètres → Compte → Clés API). Puis, dans PowerShell, avant de
lancer le lecteur ou l'application :

```powershell
$env:NEOGEN_API_KEY = 'votre-clé'     # ne la mettez jamais dans le dépôt ni dans un fichier suivi par Git
```

```bash
ollama pull snowflake-arctic-embed2   # le modèle d'embeddings qui choisit les passages à lire (ADR 0017)
curl -X POST -H "X-Admin-Token: local" http://localhost:8080/api/admin/analysis/FR0000120321   # lire un rapport (ici L'Oréal)
curl -X POST -H "X-Admin-Token: local" http://localhost:8080/api/admin/analysis/missing        # lire tous ceux qui manquent
curl -X POST -H "X-Admin-Token: local" http://localhost:8080/api/admin/analysis/rank           # classer par importance les lectures anciennes
```

Pour qu'un nouveau rapport ne déclenche pas de lecture automatique, mettez
`ANALYSEPARTS_ANALYSIS_AUTO=false`.

#### Lire les rapports et les publier sur le serveur (ADR 0019, 0023)

Le serveur maison collecte les rapports mais n'a pas de modèle de langage. Le lecteur local, lancé
sur le PC (Ollama pour les embeddings, clé `NEOGEN_API_KEY` pour la lecture), lit les rapports pas encore lus et enregistre les lectures dans la base
locale ; un second script les copie ensuite dans la base du serveur :

```powershell
.\scripts\lecteur.ps1            # -Build pour reconstruire l'application avant ; Ctrl+C pour arrêter
.\scripts\publier-lectures.ps1   # copie toutes les lectures locales sur le serveur (sans doublon)
```

La copie passe par une release temporaire du dépôt et le workflow « Lectures vers le serveur »,
qui tourne sur le portable : la base du serveur n'a ni port ouvert ni mot de passe à connaître.
Lancez le lecteur quand la carte graphique est libre (les embeddings tournent dessus ; un jeu en cours ralentit leur calcul).

## Architecture

Un seul backend Spring Boot découpé en modules (monolithe modulaire, ADR 0001), un front React, une
base PostgreSQL. [Spring Modulith](https://spring.io/projects/spring-modulith) vérifie à chaque build
(`ModularityTests`) qu'aucun module n'utilise ce qu'un autre garde pour lui.

```mermaid
flowchart LR
    subgraph Sources externes
        EUR[Euronext]
        GLEIF[GLEIF]
        AMF[AMF / filings.xbrl.org]
        YAHOO[Yahoo / BCE]
        OLL[Ollama local : embeddings]
        NEO[API Neogen : lecture des rapports]
    end
    subgraph Backend Spring Boot
        ING[ingestion]
        COMP[company]
        FIN[financials]
        MKT[market]
        SCO[scoring]
        ANA[analysis]
    end
    DB[(PostgreSQL)]
    FRONT[Front React]

    EUR --> ING
    GLEIF --> ING
    AMF --> ING
    YAHOO --> ING
    ING --> COMP
    ING --> FIN
    ING --> MKT
    FIN --> COMP
    SCO --> COMP
    SCO --> FIN
    SCO --> MKT
    ANA --> COMP
    ANA --> FIN
    ANA --> ING
    OLL --> ANA
    NEO --> ANA
    COMP & FIN & MKT & SCO & ANA --> DB
    FRONT -- "REST /api + SSE" --> SCO
    FRONT --> COMP
    FRONT --> MKT
    FRONT --> ANA
```

Une flèche d'un module vers un autre veut dire « utilise ». `company` ne dépend de personne ;
`ingestion` est le seul module qui parle aux sources externes, sauf la lecture par LLM.

| Module | Rôle | Dossier |
|---|---|---|
| `company` | les sociétés : ISIN, LEI, nom, secteur ICB, place de cotation | `backend/src/main/java/com/analyseparts/company` |
| `ingestion` | fait entrer les données externes, un sous-dossier par source (`euronext`, `gleif`, `esef`, `prices`) ; surveille l'état de chaque source | `…/ingestion` |
| `financials` | stocke les faits bruts des rapports ESEF et en tire les indicateurs annuels (chiffre d'affaires, résultat, dette…) | `…/financials` |
| `market` | derniers cours, historique des cours, taux de change ; pousse les cours au navigateur en direct (SSE) | `…/market` |
| `scoring` | ratios, barèmes, profils et notes ; le calcul est en Java pur dans `scoring/core` (ni Spring ni base) | `…/scoring` |
| `analysis` | lecture des rapports annuels et semestriels par le LLM local ; citations vérifiées | `…/analysis` |

Tous les modules suivent la même règle :

- **à la racine**, seulement les points d'entrée appelés par les autres modules : services
  (`FinancialsService`, `MarketDataService`) et interfaces à implémenter ailleurs (`IntradaySource`,
  `ReportDocuments`, `HalfYearDocuments`). Un module sans point d'entrée de ce genre
  (`company`, `analysis`, `scoring`) n'a que son `package-info.java` à la racine ;
- **`model` et `event`**, les données et les événements échangés, sont ouverts aux autres modules ;
- **tous les autres sous-dossiers** sont internes au module (Spring Modulith y veille).

| Sous-dossier | Contenu |
|---|---|
| `web` | les contrôleurs REST (routes de l'API) |
| `service` | les traitements : calculs, règles, enchaînement des étapes |
| `client` | la récupération : appels HTTP aux sources externes ou au modèle local |
| `parser` | la lecture des fichiers reçus (XBRL, CSV, fiches HTML) |
| `persistence` | l'écriture et la lecture en base (repositories, entités) |
| `job` | ce qui se déclenche tout seul : tâches `@Scheduled`, écouteurs d'événements, tâches de démarrage |
| `model` | les données échangées (records, enums, entités) |
| `event` | les événements publiés par le module |
| `core` (`scoring`) | le calcul des notes, en Java pur |
| `health` (`ingestion`) | l'état de chaque source |

Dans `ingestion`, ce découpage est fait dans chaque source (`ingestion/esef/client`,
`ingestion/esef/service`…).

Un sous-dossier ouvert aux autres modules est déclaré **interface nommée** (`@NamedInterface` dans
son `package-info.java`) : tous les `model` et `event`, plus `company/persistence`
(`CompanyRepository`, lu par tous les modules). Un module qui s'en sert l'autorise dans son
`package-info.java` : `allowedDependencies = {"market", "market :: *"}`. Il faut les deux :
`"market"` autorise la racine, `"market :: *"` les interfaces nommées.

Les modules se parlent aussi par événements : `CompaniesImported` lance la recherche des LEI,
`FilingRecorded` recalcule l'historique des notes et met le rapport en file de lecture.

À la racine de `com.analyseparts` : `BackendApplication` (démarrage), `AdminTokenFilter` (jeton des
routes admin) et `SpaForwardController` (renvoie les adresses du site React vers `index.html`).

### Où trouver quoi

| Vous cherchez… | Regardez |
|---|---|
| comment une note est calculée | `scoring/core/ScoreCalculator.java`, puis [ADR 0003](docs/adr/0003-methode-de-score.md) |
| la liste des ratios, leurs formules et barèmes | `scoring/core/Ratio.java`, `RatioCalculator.java`, et [docs/ratios.md](docs/ratios.md) |
| les poids de chaque profil | `scoring/core/Profile.java` |
| les barèmes adaptés au secteur | `scoring/core/SectorCalibration.java`, [ADR 0004](docs/adr/0004-baremes-par-secteur.md) |
| quel concept XBRL donne quel indicateur | `financials/model/Metric.java` (concepts candidats, dans l'ordre), `financials/service/MetricExtractor.java` |
| le téléchargement des rapports ESEF | `ingestion/esef/client/` (`AmfFilingsClient`, `FilingsXbrlClient`), `ingestion/esef/service/EsefImportService` |
| les places suivies et les sociétés hors Euronext | `ingestion/model/StockExchange`, `ingestion/esef/service/EsefIssuerImportService`, `YahooSectorMapping` (table `yahoo-icb.csv`) |
| la lecture d'un rapport XBRL | `ingestion/esef/parser/InlineXbrlParser.java` (paquet AMF), `XbrlJsonParser.java` (filings.xbrl.org) |
| les cours de bourse | `ingestion/prices/` (Yahoo, BCE) et `market/` (stockage, SSE dans `market/web/QuoteStream`) |
| la lecture d'un rapport par le LLM | `analysis/service/ReportAnalyst.java` (consignes, lots, doublons), `PassageSearch.java` (embeddings), `Quotes.java` (vérification des citations) |
| les rapports semestriels et les 12 mois glissants | `analysis/service/HalfYearReader.java`, `HalfYearChecks.java`, [ADR 0015](docs/adr/0015-rapports-semestriels-et-12-mois-glissants.md) |
| les routes de l'API | les classes `*Controller.java`, dans le sous-dossier `web` de chaque module |
| les tâches planifiées | les sous-dossiers `job` : `ingestion/*/job/` (collectes), `scoring/job/ScoreHistoryJob.java` (notes du soir) |
| le schéma de la base | `backend/src/main/resources/db/migration/V*.sql` (Flyway ; ne jamais modifier une migration déjà appliquée) |
| la configuration | `backend/src/main/resources/application.properties` (dev), `application-prod.properties` (démo) |
| les pages du site | `frontend/src/pages/` ; appels à l'API dans `frontend/src/api/`, graphiques dans `frontend/src/charts/` |
| les définitions affichées aux débutants | `frontend/src/glossary.ts` (bulles d'aide `<Term>` et page `/lexique`) |
| pourquoi une décision a été prise | [docs/adr](docs/adr/README.md) : une décision par fichier |

Les chemins Java sont relatifs à `backend/src/main/java/com/analyseparts/`. Les noms de méthodes
commencent par un verbe (`computeRoe`, `findLatestFiling`, `parseIcb`) ; seuls les accesseurs des
records Java (`isin()`, `periodEnd()`) et les fabriques `of(...)` gardent la convention du langage.

## Tests

```bash
cd backend
./mvnw verify     # tous les tests, dont ModularityTests (frontières des modules) ; environ 1 min
cd ../frontend
npm run build     # vérifie les types TypeScript
npm run lint
```

Les tests d'intégration démarrent un PostgreSQL jetable avec Testcontainers : sans Docker, ils
échouent, les tests unitaires passent quand même. Les appels aux sources externes sont simulés.

## Configuration

| Variable d'environnement | Défaut | Rôle |
|---|---|---|
| `SPRING_DOCKER_COMPOSE_ENABLED` | `true` | `false` pour utiliser une base installée à la main |
| `SPRING_DATASOURCE_URL`, `_USERNAME`, `_PASSWORD` | via Docker Compose | adresse de la base en développement |
| `DATABASE_URL`, `DATABASE_USER`, `DATABASE_PASSWORD` | aucun | adresse de la base avec le profil `prod` |
| `ADMIN_TOKEN` | vide (routes admin locales avec l'en-tête) | jeton demandé par `/api/admin/**` ; au moins 32 caractères avec le profil `prod` |
| `SPRING_PROFILES_ACTIVE` | aucun (`prod` dans l'image Docker) | profil de configuration |
| `OLLAMA_URL` | `http://localhost:11434` | adresse d'Ollama, pour les embeddings |
| `NEOGEN_URL` | `https://neogen.neosoft.fr/api` | adresse de l'API Neogen |
| `NEOGEN_API_KEY` | aucun (obligatoire pour lire) | clé API Neogen ; à définir dans l'environnement, jamais dans le dépôt |
| `ANALYSIS_MODEL` | `standard` | modèle Neogen qui lit les rapports |
| `ANALYSIS_MAX_TOKENS` | `2500` | longueur maximale d'une réponse ; un modèle qui réfléchit (`standard-high`) en demande bien plus, par exemple `16000` |
| `EMBEDDING_MODEL` | `snowflake-arctic-embed2` | modèle d'embeddings qui choisit les passages |
| `ANALYSEPARTS_ANALYSIS_QUERYPREFIX` | `query: ` | texte ajouté devant chaque recherche (vide pour bge-m3) |
| `ANALYSIS_REVIEW` | `BUSINESS,ADVANTAGES` | thèmes relus par le modèle |
| `ANALYSEPARTS_ANALYSIS_AUTO` | `true` (`false` en `prod`) | lire chaque nouveau rapport automatiquement |

## Documentation

- [docs/adr](docs/adr/README.md) : les décisions d'architecture, de 0001 (monolithe modulaire) à
  0020 (sociétés de toute l'Europe).
- [docs/ratios.md](docs/ratios.md) : chaque ratio expliqué, avec sa formule et sa lecture.
- [frontend/README.md](frontend/README.md) : l'organisation du front.
