# ADR 0024 — Lecture des rapports par l'API Neogen, embeddings toujours sur Ollama

- **Statut** : Acceptée
- **Date** : 2026-11-27
- **Remplace en partie** : [ADR 0011](0011-lecture-des-rapports-par-llm-local.md) et
  [ADR 0012](0012-lecture-des-rapports-plus-complete.md) pour le modèle de langage (qwen3:14b
  local, 10 240 tokens de contexte). Le reste de 0011 et 0012 tient toujours : citations vérifiées,
  lecture jamais prise dans le score, plusieurs lots par thème, relecture réglable.
- **Ne remplace pas** : [ADR 0017](0017-embeddings-snowflake-arctic-embed2.md). Les embeddings
  restent sur Ollama, avec snowflake-arctic-embed2.

## Contexte

Depuis l'[ADR 0012](0012-lecture-des-rapports-plus-complete.md), la lecture tournait sur le PC avec
qwen3:14b. Le modèle tenait presque entièrement en mémoire graphique (12 Go) grâce à un contexte
limité à 10 240 tokens. Une lecture de rapport prenait plusieurs minutes, et lire toute la cote
prenait plus de vingt heures.

Le serveur Neogen (API compatible OpenAI, hébergée par Open WebUI) donne accès à des modèles plus
gros, avec un contexte de 262 000 tokens. Il n'est pas limité par la mémoire graphique du PC.

Options écartées :

- garder qwen3:14b en local : trop lent pour lire toute la cote, et limité par la carte graphique ;
- un autre modèle local plus petit : moins bon pour trouver les risques ;
- un fournisseur payant de l'étranger : une clé à gérer de la même façon, sans gain sur Neogen.

## Décision

1. **Modèle de langage** : l'API Neogen (`https://neogen.neosoft.fr/api`), route
   `/chat/completions`. Le modèle par défaut est `standard` (Qwen3.8 27B FP8, 262 000 tokens de
   contexte). Les autres identifiants disponibles sont `swe-low-glm-53-flash`,
   `swe-high-glm-53-flash` et `swe-max-glm-53-flash` (GLM-5.3 Flash, orienté code et agents).
2. La réponse est imposée par un JSON Schema (`response_format: json_schema`, strict), avec une
   température de 0,1.
3. **Configuration** :
   - `NEOGEN_URL` : adresse de l'API, `https://neogen.neosoft.fr/api` par défaut ;
   - `NEOGEN_API_KEY` : clé API, obligatoire pour lire. Pas de valeur par défaut. Elle se crée dans
     Open WebUI (Paramètres → Compte → Clés API). Elle ne doit jamais être écrite dans le dépôt ;
   - `ANALYSIS_MODEL` : `standard` par défaut ;
   - `OLLAMA_URL` : reste, pour les embeddings seulement ;
   - `ANALYSIS_CONTEXT_TOKENS` : supprimée. Elle ne servait qu'à Ollama.
4. **Spring** : `spring.ai.model.chat=openai` et `spring.ai.model.embedding=ollama`. Le starter
   `spring-ai-starter-model-openai` s'ajoute à celui d'Ollama.
5. **Embeddings** : toujours snowflake-arctic-embed2 sur Ollama (ADR 0017). `qwen3:14b` n'est plus
   nécessaire.
6. **Lecture plus exhaustive** : les lots restent de 14 passages, mais le nombre de lots par thème
   double : activité 2 → 4, avantages 2 → 4, risques 3 → 6. Cela fait jusqu'à 56 passages pour
   l'activité et les avantages, et 84 pour les risques, contre 28 et 42 avant. Le nombre de points
   affichés ne change pas (8, 8 et 16 au maximum). La raison : le serveur distant n'a pas la limite
   de 12 Go, et la limite de 10 240 tokens n'existe plus.
7. Les tests n'appellent jamais le réseau : le `ChatModel` est simulé.

## Conséquences

- La lecture a besoin du réseau et de la clé `NEOGEN_API_KEY`. Sans clé, le lecteur s'arrête avec
  un message clair (`scripts/lecteur.ps1`).
- Les extraits de texte des rapports sont envoyés au serveur de Neogen. Ce sont des rapports
  annuels publics, rien de personnel.
- La lecture dépend d'un service extérieur : une panne ou un changement de modèle peut changer les
  résultats. Les lectures déjà enregistrées restent dans la base.
- Le test manuel `EmbeddingBenchmarkTest` compile, mais son juge qwen3:14b ne marche plus tel quel :
  `LocalModel` envoie maintenant les options OpenAI.
- Le lecteur n'a plus besoin de la carte graphique pour la lecture. Elle sert encore aux embeddings
  sur Ollama, et un jeu en cours les ralentit toujours.
