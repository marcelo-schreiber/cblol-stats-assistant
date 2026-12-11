# cblolz

[![Netlify Status](https://api.netlify.com/api/v1/badges/429a040a-2fee-4174-b945-d2a1530e2fae/deploy-status)](https://app.netlify.com/projects/cblolz/deploys)

A pocket CBLOL analyst: you ask in Portuguese, an LLM writes the SQL, the SQL runs on a read-only
DuckDB database, and the answer comes back with the assumptions made and the data.

```text
POST /api/ask  {"question": "Quem teve mais first bloods no split 2 de 2025?"}
→ {"answer": "Disamis, com 7 first bloods em 27 jogos.", "items": [], "assumptions": [...], "data": {...}}
```

The site and the answers are in Portuguese because the users are in Brazil. The code and the docs
are in English.

The repository has two parts:

- [`api/`](api/): the backend (Java 25, Spring Boot, DuckDB), with the ingestion, the
  transformation, the evals and the Docker image that runs on Render (`https://cblolz.onrender.com`);
- [`web/`](web/): the site (Vite + TypeScript, no framework), published on Netlify, which calls the
  API.

## The data

**LTA South 2025** (Split 1, Split 2, Split 2 Playoffs and Split 3): 194 games. In 2025 the
Brazilian league was part of the LTA; CBLOL returns in 2026.

The `cblolz.duckdb` database has 11 tables, with a description on every column (that is what the
LLM reads):

| Table | Contents |
| --- | --- |
| `teams`, `players`, `champions`, `items` | reference data |
| `games` | one game per row: tournament, date, patch, duration, sides, winner |
| `team_game_stats`, `player_game_stats` | end-of-game stats per team and per player |
| `picks_bans` | the full draft, in the official order |
| `game_events` | kills, objectives and structures, with the time and who was involved |
| `player_frames` | each player's gold, XP and CS minute by minute |
| `item_purchases` | item purchases, with the time |

**How the data is checked:** every game cross-checks two sources (the Leaguepedia scoreboard and
Riot's match JSON), and the timeline against the game totals; any mismatch stops the database
build. The numbers were compared with [gol.gg](https://gol.gg) for all four tournaments.

### Download

The data lives in the repository's [Releases](../../releases), not in git:

- `cblolz.duckdb.zst`: the ready database;
- `raw-lta-south-2025.tar.zst`: the raw data (Leaguepedia tables, each match's JSON and timeline,
  Data Dragon) the database is built from;
- `SHA256SUMS`.

```bash
cd api
scripts/fetch-data.sh data-lta-south-2025-v2   # downloads, checks the SHA-256, extracts into raw/ and data/
```

## Running

Requirements: Java 25 (the exact version is in `api/.tool-versions`, for asdf). For the data
scripts: `bash`, `curl` and `zstd`. Backend commands run from inside `api/`.

```bash
cd api
./mvnw verify                                                # tests and quality gates
scripts/fetch-data.sh data-lta-south-2025-v2                 # data from the Release
./mvnw spring-boot:run -Dspring-boot.run.profiles=transform  # builds data/cblolz.duckdb from raw/
```

To download everything again from Leaguepedia instead of using the Release, create a
[Bot Password](https://lol.fandom.com/wiki/Special:BotPasswords) and put it in `.env`
(`LEAGUEPEDIA_BOT_USER=User@Bot` and `LEAGUEPEDIA_BOT_PASSWORD=...`), then run
`./mvnw spring-boot:run -Dspring-boot.run.profiles=ingest` (5 to 10 minutes, respecting the API's
rate limit).

### The site

Requirements: Node 26 and pnpm (versions in `web/.tool-versions` and `package.json`).

```bash
cd web
pnpm install
pnpm dev         # localhost:5173, proxying /api to the backend on localhost:8080
pnpm run verify  # Prettier, tsc, tests and the production build (what CI and Netlify run)
```

The look follows [`web/DESIGN.md`](web/DESIGN.md) (a getdesign.md analysis), with Inter Tight, Inter
and JetBrains Mono (OFL license) served by the site itself.

## Stack

Java 25, Spring Boot 3, Spring AI (OpenAI-compatible LLM provider chosen by environment variable),
embedded DuckDB. The generated SQL must be a single `SELECT` and runs in a separate, sandboxed,
read-only process with time and memory limits. See [`docs/SECURITY.md`](docs/SECURITY.md).

## License and credits

- **Code:** [MIT](LICENSE).
- **Data:** derived from [Leaguepedia](https://lol.fandom.com), licensed under
  [CC BY-SA 3.0](https://creativecommons.org/licenses/by-sa/3.0/). The database and the raw data
  published in the Releases use the same license (CC BY-SA 3.0), with credit to Leaguepedia and its
  editors. Champion and item names come from Riot Games' Data Dragon.

cblolz isn't endorsed by Riot Games and doesn't reflect the views or opinions of Riot Games or anyone
officially involved in producing or managing Riot Games properties. Riot Games, and all associated
properties are trademarks or registered trademarks of Riot Games, Inc.
