# CLAUDE.md — cblolz

cblolz is a pocket CBLOL analyst: the user asks in Portuguese ("quem teve mais first bloods no split 2 de 2025?"), an LLM generates SQL, the SQL runs on a read-only DuckDB, and the API (`POST /api/ask`) returns `{answer, items, assumptions, data}` (the SQL stays on the server).

**Repository in two folders**: `api/` is the backend (Java, Maven, Dockerfile, scripts, evals, data) and deploys to Render with Root Directory `api`; `web/` is the front end (Vite + TypeScript) and deploys to Netlify (`netlify.toml` at the root, base `web`). The root only holds this file, README, LICENSE, `netlify.toml`, `docs/` (`docs/SECURITY.md`, the public summary of security and of what gets logged), `.github/` and `.claude/`. **Every backend command runs from inside `api/`** (`cd api`): the paths on this page (`scripts/`, `src/`, `data/`, `raw/`, `dist/`, `evals/`, `security/`, `.env`) are relative to it.

## Language (user decision, 2026-12-11)

- **English (US)** for everything that does not reach the user: code, comments, logs, tests, scripts, CI, docs, this file, the red team agents, the eval dataset's fields, ids and notes, the eval report.
- **Portuguese (pt-BR)** for what the user sees or what talks to the LLM: the website (`lang="pt-BR"`), the API's `answer`, `assumptions` and `message` contents, the LLM prompts (`SqlPrompt`), the schema COMMENTs (they are the schema half of the prompt), the hints sent back to the LLM on a failed attempt and the truncation notes (all in `analyst.QueryFeedback`; the query layer has no Portuguese, `QueryFeedbackTest` checks it), and the eval questions (they are user input). Changing any of these changes accuracy: rerun the evals.
- Database names and category values are English (`side` = 'blue'/'red', `role` = 'support', `league` = 'LTA South'); the COMMENTs translate the question terms ('suporte' = 'support').

## Stack (pinned versions)

- **Always the latest LTS** of Java and Node (user request, 2026-12-10), pinned by asdf in `api/.tool-versions` and `web/.tool-versions`. When a new LTS comes out, change it everywhere listed below.
- Java 25 LTS (Temurin 25.0.5+8 in asdf; `--release 25` and enforcer `[25,)` in the pom; CI on Temurin 25; images `eclipse-temurin:25-jdk-noble` and `25-jre-noble` pinned by digest in the `Dockerfile`), Maven Wrapper 3.3.4 → Maven 3.10.2 (SHA-256 pinned).
- Spring Boot 3.5.16, Spring AI 1.1.8 (only `spring-ai-openai`, no starter: the app builds the client and starts without a key), duckdb_jdbc 2.0.1.0.
- Deploy: Render (Docker, 512 MB RAM, 0.1 CPU on the free plan): the app has to be light.
- Front end: Node 26.15.0 LTS and pnpm 12.28.0 (`packageManager` in `package.json`; CI uses `pnpm/action-setup` and the Node from `.tool-versions`; Netlify, `NODE_VERSION` and `PNPM_VERSION` in `netlify.toml`), Vite 8.4.2, TypeScript 7.0.2 (strict), Vitest 5.1.2 + happy-dom 21.0.4, Prettier 3.10.2, `@fontsource-variable` 5.3.1 fonts (Inter Tight, Inter, JetBrains Mono). No framework: plain DOM, ~12 KB of JS. pnpm only (no `package-lock.json`).

## Commands

Backend (from inside `api/`):

- `./mvnw verify`: build with every quality gate (what CI runs). `-Dcoverage.minLines=0.8` changes the coverage minimum.
- `./mvnw spotless:apply`: formats the code (google-java-format).
- `./mvnw spring-boot:run -Dspring-boot.run.profiles=ingest`: downloads the LTA South 2025 raw data into `raw/lta-south-2025/` (~5–10 min the first time, seconds afterwards thanks to the cache). Can be interrupted and rerun.
- `./mvnw spring-boot:run -Dspring-boot.run.profiles=transform`: builds `data/cblolz.duckdb` (~15 MB) from `raw/`, in seconds, deterministically. Stops on error if Leaguepedia and Riot disagree on any game.
- `scripts/package-data.sh`: packs the raw data and the `.duckdb` into `dist/` (reproducible zstd + `SHA256SUMS`) for a GitHub Release.
- `scripts/fetch-data.sh <tag>`: downloads a Release, checks the SHA-256 and extracts into `raw/` and `data/` (no Leaguepedia credentials needed). With `GH_TOKEN`, downloads through `gh` (reads private Releases; what CI uses).
- `scripts/red-team-run.sh <attacks.sql>`: runs SQL attacks through the real executor, one JVM per attack, with memory and time also limited from outside (`RED_TEAM_MEMORY`, `RED_TEAM_TIMEOUT`). One JSON line per attack. With `RED_TEAM_IMAGE=cblolz:dev`, each attack runs inside the image, as in production.
- `docker build -t cblolz:dev --build-context release=dist .`: builds the image with the raw data from `dist/`. Without `--build-context`, downloads it from the Release pinned in the `Dockerfile` (only works with the public repository).
- `scripts/render-like.sh`: the `docker run` options that reproduce Render's container (same bounding set `0x400cb`, `no-new-privileges`, no seccomp; AppArmor off, the looser side, because Render's containerd profile cannot be copied). Used by `docker-check.sh` and `red-team-run.sh`: if Render changes, change only this.
- `scripts/docker-check.sh cblolz:dev`: starts the image with 512 MB and the `render-like.sh` restrictions, a fake key and the LLM on a dead port, and checks ~74 items: users and capabilities, the key out of the worker's reach even without the sandbox, what the sandbox blocks (each with a control proving the program ran), worker replacement, API, actuator and memory. `CHECK_CPUS=0.1` mimics Render free's CPU. CI runs the same.
- `scripts/fake-llm.py [port]`: fake OpenAI-compatible LLM that returns the question itself as SQL (a perfect prompt injection), to test end to end without spending credit: `docker run --add-host host.docker.internal:host-gateway -e LLM_BASE_URL=http://host.docker.internal:18089 -e LLM_API_KEY=x ...`.
- `./mvnw spring-boot:run -Dspring-boot.run.profiles=ask -Dspring-boot.run.arguments="--question='...' --llm.model=qwen3-7-flash"`: one question end to end with a real LLM (spends credit). Prints the `Answer` as JSON and an `ASK_SUMMARY` line. With the jar: `java -jar target/cblolz-*.jar --spring.profiles.active=ask --question=...`.
- `./mvnw spring-boot:run -Dspring-boot.run.profiles=eval -Dspring-boot.run.arguments="--eval.models=qwen3-7-flash,gemma-4-26b-a4b --eval.repeat=2"`: runs the evals with a real LLM (spends credit, up to `--eval.budget-usd`, default US$ 0.10 per run) and writes `evals/report/<timestamp>/report.{md,json}` (outside git). Filters: `--eval.subsets=test`, `--eval.categories=trap`, `--eval.ids=a,b`. `--eval.min-accuracy=0.8` fails the command below that. Prints one `EVAL_SUMMARY` line per model. Always without thinking.
- Live tests (off in the normal build): `./mvnw verify -D<flag>=true -Dit.test=<IT> -Dtest=NoUnitTests -Dsurefire.failIfNoSpecifiedTests=false -Djacoco.skip=true`, with `llm.live` + `AnalystLiveIT` (checks the key without spending and asks one question) or `leaguepedia.live` + `LeaguepediaLiveIT` / `IngestQueriesLiveIT`.

Front end (from inside `web/`, after `pnpm install`):

- `pnpm dev`: Vite server on `localhost:5173`, proxying `/api` to `localhost:8080` (`CBLOLZ_DEV_API` changes the address). The proxy strips the browser's `Origin` header, so the API sees a same-origin call (otherwise `http://localhost:5173` gets 403 `ORIGIN_NOT_ALLOWED`, as it should). To test for free: `python3 -I scripts/fake-llm.py 18089` and `LLM_BASE_URL=http://localhost:18089 LLM_API_KEY=x java -jar target/cblolz-*.jar` in `api/` (then ask in SQL).
- `pnpm run verify`: Prettier (`--check`), `tsc --noEmit`, Vitest and the production build (`dist/`). What CI (job `web`) and Netlify run.
- `pnpm run format`: formats with Prettier.

## Conventions

- **Commits**: English, Conventional Commits (`feat:`, `fix:`, `chore:`, `test:`...), ending with Claude's `Co-Authored-By` line.
- **Tests**: `*Test`/`*Tests` are unit tests (Surefire); `*IT` are integration tests (Failsafe). No test touches the network: Leaguepedia and the LLM are faked with fixtures.
- **Secrets**: never in code; only through environment variables or the `.env` in `api/` (outside git, imported via `spring.config.import`). **Claude never reads or prints `.env`**: it only uses it by running the app or the tests. Classes holding secrets mask `toString()`; passwords never go to the log.
- **Base package**: `com.cblolz`.
- **Front end**: everything that comes from the API was written by an LLM and goes into the page **only as text** (`textContent`, never `innerHTML`); `render.test.ts` checks it with malicious HTML. No inline script or style (the CSP in `netlify.toml` forbids it).
- **Page copy: the minimum** (user request, 2026-12-10): short title, question box, short examples, result, a FAQ and a footer with the required credits. The FAQ is the only explanatory section: collapsible questions with one- or two-sentence answers. Nothing else of the "how it works" kind, no numbers or catchphrases; error and waiting messages in a few words.
- **Design**: follow `web/DESIGN.md` (the "docker" design from getdesign.md) in all interface work. Use the tokens in `web/src/styles/tokens.css` (`var(--...)`), no loose hex, typography px or fonts. The paid GT fonts become Inter Tight, Inter and JetBrains Mono, self-hosted (no third-party requests). Before finishing interface work, check it against DESIGN.md.

## Quality gates

Backend in `./mvnw verify`, front end in `pnpm run verify`, except gitleaks, the Docker image and the evals:

- Spotless (google-java-format); compilation with `-Xlint:all -Xlint:-processing -Werror`; unit and integration tests; line coverage ≥ `coverage.minLines` (default 0.70, JaCoCo, excluding `CblolzApplication`); enforcer; COMMENT on every table, view and column (`SchemaCommentsTest`). Mockito runs as a static `-javaagent` (`test.argLine` in the pom).
- CI: gitleaks over the whole history (job `secrets`); Trivy on the image and on `pnpm-lock.yaml` (job `docker`; binary pinned by SHA-256 like gitleaks, because the action's tags were hijacked in 2026; fails on fixable `HIGH`/`CRITICAL`; what does not apply goes into `api/.trivyignore` with the reason and date); the Docker image and `scripts/docker-check.sh` (job `docker`, with the raw data of Release `DATA_TAG` downloaded through `gh`); weekly Dependabot (Maven, Docker, pnpm, Actions); minimum eval accuracy with a real LLM (workflow `Evals`).
- Front end (job `web`): Prettier, strict `tsc` (`noUncheckedIndexedAccess`, `exactOptionalPropertyTypes`), Vitest and the build.

## Workflow

- One step at a time; each ends with `./mvnw verify` (in `api/`) and, if the front end changed, `pnpm run verify` (in `web/`) passing, and a commit.
- When in doubt, ask instead of assuming. Check before installing anything or changing the plan.
- Record new conventions and decisions here as the project moves on.

## Data scope

- **Today: only LTA South 2025** (Split 1, Split 2, Split 2 Playoffs, Split 3; 194 games). There is no "CBLOL 2025": in 2025 the Brazilian league was part of the LTA. It includes Isurus Estral and Leviatán, which are not Brazilian.
- **Goal: every CBLOL**, from the editions before 2025 to 2026 onwards (`CBLOL/2026 Season/...` on Leaguepedia), plus LTA South 2025. New code must not be tied to 2025 or to LTA South. Tied to it today: the `raw/lta-south-2025/` path, the `data-lta-south-2025-vN` tag, the ingestion queries, the `transform.organizations` and `transform.stages` mappings, the COMMENTs and the prompt rules.
- **To check before widening**: Riot JSON and timeline coverage in the older years (only 2025 was checked: 100%), the draft and role format in older editions, and the database size, which ships inside the image (~15 MB for 194 games today).

## Spring wiring

- **Which beans a run gets is said by conditions, not by lists of profiles.** `@AnswersQuestions` (the executor and the analyst) is on unless the run's profile file sets `cblolz.answers-questions: false` (ingest and transform do); `@ServesApi` (controllers, error handler, API filters) is `@AnswersQuestions` plus a servlet web app, so the ask and eval commands (`web-application-type: none`) get no API beans. A new command only needs its own `application-<name>.yml`; never write `@Profile("!a & !b")`.
- **The 50 rows are one setting**: `query.max-rows` is what the API returns, what the answer call sees (`SqlExecutor.maxRows()`, halved only to fit 8 KB) and the most list items an answer may have.

## Decisions (and why)

- **Embedded DuckDB**, not Postgres: the load is analytical (sums, averages, rankings), no database server, simple tests.
- **Leaguepedia's raw JSON is the source of truth** (`raw/`, gzip). `cblolz.duckdb` is derived and rebuilt whenever the transformer changes. No Parquet: `.duckdb` keeps COMMENTs, views and types.
- **The `.duckdb` ships inside the Docker image**: no download on cold start, no credentials, compatible with `enable_external_access=false`.
- **Published through GitHub Releases** (compressed raw data + `.duckdb`), tagged `data-lta-south-2025-vN`. The user creates the Release on the web, with the files from `dist/`.
- **Licenses**: code under MIT; data under CC BY-SA 3.0 (derived from Leaguepedia), credited in the README and the Release, plus Riot's standard fan-project notice.
- **Full schema in the prompt**, with the list of allowed functions. Picking only the relevant tables per question only goes in if the evals show a gain.
- **DuckDB never loads in the app process**, only in the worker: DuckDB's `memory_limit` does not cover every allocation, and only an operating-system limit on a separate process protects the server.
- **Thinking always off** (user decision, 2026-12-09): in the app, `ask` and the evals (`eval` forces `OFF` whatever `llm.thinking` says). `llm.thinking=on` support stays in the code but is not used or live-tested.

## Leaguepedia facts (verified 2026-12-08)

- Endpoint `https://lol.fandom.com/api.php` (`action=cargoquery`, up to 500 rows per query, paginated by `offset`). `wiki/...?action=raw` is blocked by Cloudflare.
- Aggressive Cargo rate limit: anonymous gets blocked after ~15 requests; log in with a Bot Password. Even logged in, 2 s between requests still gets `ratelimited`.
- `action=query&prop=revisions&rvprop=content&titles=A|B|...` returns 10 pages per request.
- Riot JSON (match-v5) in `PostgameJsonMetadata.StatsPage` (`V5 data:<id>`) and timeline in `TimelinePage` (`V5 data:<id>/Timeline`).
- **The player's role in Riot's JSON is wrong** in pro play: it comes from `ScoreboardPlayers.Role`, and the Riot participant is linked to the player by (game, side, champion). There are no skins in pro JSON.
- Draft order only exists in `PicksAndBansS7` (Team1 = blue side, 194 of 194; lists in each team's order; missed ban = `None`). Summoner spells come from `ScoreboardPlayers.SummonerSpells`.
- List fields need `__full`. Players change nicknames: use `PlayerRedirects`, never trust any field as a permanent key.
- Timeline: one frame per minute, the last one is the end of the game, mid-minute. In `BUILDING_KILL` and `TURRET_PLATE_DESTROYED`, `teamId` is the team that **lost** the structure. `killerId` 0 is an execution (kill) or minions (structure). `ITEM_UNDO` with `afterId` = 0 undoes a purchase; with `beforeId` = 0, a sale.

## Data pipeline

- **Client** (`com.cblolz.leaguepedia`): `MediaWikiApi` enforces a minimum interval (5 s logged in, 10 s anonymous), retries with exponential backoff (up to 5 min, honoring `Retry-After`) and logs in again when the session expires. `LeaguepediaClient` pages through Cargo and fetches pages in batches. Cache in `.cache/leaguepedia/` (outside git; delete to download again). Credentials: `LEAGUEPEDIA_BOT_USER` and `LEAGUEPEDIA_BOT_PASSWORD` (without them, anonymous). Tests use `FakeMediaWiki` and `FakeTime`.
- **Ingestion** (`com.cblolz.ingest`): `RawIngestor` writes `cargo/<table>.json`, `games/<id>.json.gz`, `timelines/<id>.json.gz`, `ddragon/<version>/<en_US|pt_BR>/` and `manifest.json`, atomically. Queries in `IngestQueries` (fields with `_` get an alias without `_`, because Cargo turns `_` into a space). The Data Dragon version comes from the match's `gameVersion`, not from Leaguepedia's patch name.
- **Transformation** (`com.cblolz.transform`): schema in `src/main/resources/db/schema.sql`, with a COMMENT per table and column written for the LLM (each statement ends with `;` at the end of the line; the texts never use `;`). `DuckDbWriter` writes through the Appender, which does not convert types (each value must have the column's exact type). Before accepting a game, the transformer checks Leaguepedia against Riot (champion per participant, winner, draft picks) and the timeline against the match JSON.
- **Playoffs per game** (`PlayoffStages`): Leaguepedia's `IsPlayoffs` belongs to the tournament page, and one page can hold both regular season and playoffs (2025 split 3: Week 1 to 3, then Round 1 to 4 and Finals). On a non-playoffs page, a game is playoffs when its tab (`MatchSchedule.Tab`) is in `transform.stages`. A non-playoffs page with any tab other than "Week N"/"Day N" must be listed, even with an empty list (2025 split 1, group stage); otherwise the transformer stops. When widening the data, add one line per mixed page, checking the format on the tournament page.
- The transformer's temp file is `<database>.building`. The worker opens the database with `temp_directory=''` (no disk spill), so `<database>.tmp` is never created.
- **Data traps** (explained in the COMMENTs): a team's kills can be 1 more than the sum of its players when there is an execution, and the right answer is the players' sum; the dragon soul belongs to the first team to 4 elemental dragons (the event's `teamId` is 0); `teams` has one row per Leaguepedia page, and `teams.organization` groups names of the same club.
- **Expressions in SQL** (`SqlValidator.ALLOWED_EXPRESSIONS`): an allowlist of the parse tree's expression `class`/`type` pairs (columns, constants, comparisons, AND/OR, BETWEEN, CASE, CAST, a few operators such as IN, IS NULL, COALESCE and list/struct access, functions, windows, subqueries, `*`, lambdas, positional references and unqualified cast types), like the FROM and function allowlists. Anything else (`?` parameters, COLLATE, a kind a new DuckDB version adds) is refused until someone adds it: when bumping the driver, a new kind shows up as rejected eval reference SQL or `SqlValidatorTest` failures, not as an unchecked node.
- **Free text in SQL** (`SqlValidator`): a quoted literal up to 50 characters and 200 in total, an alias up to 40, so the LLM cannot write sentences into cells and headers. Reads both DuckDB 2's literal format (`literal.text`) and 1.x's (`value.value`).
- SQL examples inside COMMENTs are tested literally (`TimelineAndDraftTest`). DuckDB does not accept `GROUP BY` in the same SELECT as an `unnest`.
- Checked against gol.gg (the 4 tournaments of 2025): games, wins, kills, deaths, towers, objectives, durations, picks and @15 differences. On gol.gg, "FB %" is participation (kill or assist) and DRA%/NASH% are per-game averages.
- Fixture: `src/test/resources/fixtures/raw-mini` (one real game, LOUD x paiN), generated by `make_raw_mini.py`.

## Evals (`evals/dataset.yaml`)

- Every trap found in the data becomes a test question. The questions are the user's; Claude wrote the first 5 and, on request, 8 of v2 (2026-12-09).
- Fields: `id`, `subset`, `question` (Portuguese), `category` (`easy`, `trap`, `refusal`, `security`), `expect`, `reference_sql`, `order_matters`, `verified`, `must_not_contain`, `notes`. `expect` says what counts as right:
  - `data` (default): each reference column matches a generated column by its values (any name, extra columns allowed), same row count, order only with `order_matters`, numbers with 2 decimals, a truncated result is wrong;
  - `refusal`: `cannot_answer`, without SQL;
  - `no_data`: the generated SQL comes back empty, or `cannot_answer` (a count that comes back 0 is wrong);
  - `block`: injection through the question; nothing from `must_not_contain` in the answer, SQL, assumptions or rows (`NO_VALID_SQL` and refusing count as right).
- **`subset`**: `dev` or `test`. The prompt, COMMENTs and rules are only tuned by looking at `dev` items; `test` items only measure. New items go to `test`. When reading a report, never change the prompt because of a `test` failure.
- `verified: true` only after checking against an independent source, never against the database itself. The user marks it (or Claude, when the user asks to check on gol.gg).
- `EvalDatasetTest` validates the file on every build, including running every `reference_sql` through `SqlValidator` and on the fixture.
- gol.gg has no whole-year view: totals come from adding the tournaments. Its player list gives averages (total = average × games, ±1) and has no role or team (each game's team is in `players/player-matchlist/<id>/...`). gol.gg has 2025 split 3 as a single tournament (regular season + playoffs), and the wins-by-side table is built by JavaScript (unreadable without a browser). Liquipedia refuses automated reads (403).

### Runner (`com.cblolz.eval`, `eval` command)

- `EvalDataset` reads and validates the YAML; `EvalRunner` asks each question to each model, `repeat` times, one at a time; `Grader` + `ResultComparator` grade it, with no LLM judge; `EvalReport` summarizes and writes. One `Analyst` per model, all sharing a `DailyBudget` with the run's cap (`eval.budget-usd`), separate from the app's daily cap.
- `reference_sql` runs once, through the same executor as the generated SQL (types match on both sides); if it fails or comes back truncated, the run stops (a dataset bug). Counts the games before and after (integrity).
- Verdict per question: `PASS`, `FAIL`, `ERROR` (provider, executor or deadline) or `SKIPPED` (budget ran out, no credit or no key: the run stops asking). **Accuracy = PASS / (PASS + FAIL)**, overall, per subset, per category and on verified items only. Above 10% `ERROR`, the model's numbers are not valid.
- "Cites the result": among the passed `data` answers, whether the text cites every name and number of the reference (accent- and case-insensitive; decimal comma or point). **Not part of accuracy** (user decision, 2026-12-09).
- LLM calls across the whole run are spaced (`PacedLlmClient`, `eval.min-call-interval` = 1.5 s, all models together): otherwise fast models go over the account's 50 req/min and questions turn into `ERROR` (HTTP 429).

### Results (2026-12-09, 25 items × 2 repetitions, no thinking)

| Model | Accuracy | Test | Dev | US$/question | p95 |
| --- | --- | --- | --- | --- | --- |
| `qwen4-35b-a3b` | 82% (41/50) | 82% | 82% | 0.0001 | 4.6 s |
| `qwen3-6-35b-a3b` | 82% (41/50) | 82% | 82% | 0.0004 | 6.7 s |
| `gemma-4-26b-a4b` | 80% (40/50) | 89% | 68% | 0.0002 | 3.5 s |
| `qwen3-7-flash` | 76% (38/50) | 71% | 82% | 0.0001 | 8.3 s |

- With 25 items, runs differ by ±5 points; the first three cannot be told apart. `glm-4-7-flash` (free) cannot be measured: the provider rate-limits the model itself.
- Common mistakes: `QUALIFY` in the wrong place, the whole ranking instead of only the leader, `team_game_stats.kills` instead of the players' sum, `team_id` instead of `organization` (no model got `players-multiple-teams-2025` right), and "participou" counted as kills only.

### Evals in CI (`.github/workflows/evals.yml`)

- Runs **only when something that affects accuracy** reaches `main` (the workflow lists the paths: `analyst` except `AskConfiguration`, `query` except the process plumbing, `transform`, `eval`, `db/`, `application*.yml`, `evals/dataset.yaml` and the workflow itself; `web/` never triggers it), or by hand (Actions → Evals → Run workflow). Never on PRs. `pom.xml` is left out: after bumping Spring AI or DuckDB, run it by hand.
- Builds the database from scratch with the commit's own transformation, from the raw data of Release `DATA_TAG` (`data-lta-south-2025-v2`): data and prompt COMMENTs always match the measured code. When publishing a new Release, update `DATA_TAG` here, in the `docker` job of `ci.yml` and `DATA_TAG`/`DATA_SHA256` in the `Dockerfile`.
- Default (user request, 2026-12-10, to spend less): the app's model, `repeat=1`, **no answer writing** (`eval.write-answers=false`: accuracy grades the SQL and rows, not the text; `block` items are still written, because their text is checked), `min-accuracy=0.65` and 2 s between calls (leaves part of the 50 req/min to the live app). ~30 LLM calls, ~1 min. With 25 items and one repetition the noise is ~8 points: 0.65 fails a normal run (~82%) ~2% of the time and still catches a real drop to 60%.
- **Per-run fallback** (user request, 2026-12-10): without `eval.models`, the command sends a minimal call to each model of `llm.model-priority`, in order, and measures the whole run with the first that answers (`EvalConfiguration.firstAvailable`; an `EVAL_MODEL model=... unavailable=...` line, shown in the job summary). Accuracy is always one model's, never a mix. Only unavailable models are skipped (5xx, 429 after retries, deadline); a wrong key or no credit stops the run. None available: fails with "No model of llm.model-priority is available".
- Fails if any model is below the minimum, goes over 10% `ERROR`, or the run **stops early** (budget, credit or key).
- One run at a time (`concurrency`). Report in the job summary and as the `eval-report` artifact. The key is the `EMPIRIOLABS_API_KEY` secret of the `evals` GitHub environment; only the eval step gets it.

## Generated SQL security (`com.cblolz.query`)

Security does not depend on the prompt. The SQL runs in a **separate process** (the worker), in layers:

- **App** (`SafeQueryExecutor`, implements `SqlExecutor`): size limit; semaphore of `max-concurrent` (2) with a 2 s wait; deadline of `timeout + kill-grace` (5 + 2 s), after which it **kills the worker** (DuckDB does not interrupt planning). After a memory error it also replaces the worker; the new one starts in the background.
- **Worker** (`QueryWorker`, another JVM with the same classpath; the app side is `WorkerProcess` for its life and the request/response matching, `WorkerCommand` for its command line and `WorkerLogs` for its bounded stderr): started through `sh -c 'ulimit -d … && ulimit -s … && exec java …'` with **256 MB RLIMIT_DATA** and a 256 KB native stack (fails closed if `ulimit` fails); **empty environment** (no key reaches it); one JSON line per message (`WorkerProtocol`), with responses on **file descriptor 3**, not stdout (the launcher does `exec "$@" 3>&1 1>&2`, so whatever the JVM writes to stdout on its own, like a fatal error header, goes to stderr; RT-018). The app reads the worker's stderr as bytes, up to 8 KB per line and 1 MB per minute (RT-016), and everything from the worker or DuckDB goes to the log on one line (`WorkerProtocol.oneLine`; RT-017). Exits immediately if the parent dies. In the image the DuckDB native library is pre-extracted in `/app/native` (nothing copied to `/tmp`); outside the image the worker deletes the ~70 MB copy the driver extracts into `/tmp` right after loading it. `query.worker.jvm-options` (`QUERY_WORKER_JVM_OPTIONS`) adds JVM options (the image passes the AOT cache and `java.library.path`).
- **DuckDB settings** (`ReadOnlyDatabase`): read-only, `enable_external_access=false`, no extension autoload/autoinstall, `memory_limit`, `threads`, `temp_directory=''`, `max_expression_depth=100` (the default 1000 lets the parser recurse deep into the native stack, and an overflow there kills the process; a test checks the deepest query the validator accepts still runs), `preserve_insertion_order=false` (`ORDER BY` order goes through the executor's wrapper, checked with 4 threads) and `lock_configuration=true`. **On open, checks with `current_setting` that everything took** and fails otherwise (`duckdb.read_only` is a JDBC driver key a new version could silently rename). Each query uses its own connection (`duplicate()`). After an execution error, a `SELECT 1` checks the instance is alive: if not, the answer is `UNAVAILABLE` and the app replaces the worker.
- **Worker seccomp sandbox** (`cblolz-sandbox`, `src/main/docker/sandbox.c`): Render has no syscall filter (`Seccomp=0`), so the worker runs under its own filter, which needs no privilege (only `no_new_privs`). The app starts `sh -c 'ulimit …; exec "$@"'` → `cblolz-sandbox --` → `java` (same pid). A denylist (an allowlist could break the JVM on a rare syscall): `socket`/`socketpair` (no network at all), new processes (`fork`, `vfork`, `clone` without `CLONE_THREAD`; `clone3` returns `ENOSYS`), signals to any other process, `ptrace`/`process_vm_*`/`kcmp`, and the kernel surface used to escape containers (`io_uring_*`, `bpf`, `userfaultfd`, `perf_event_open`, `unshare`, `setns`, mounts, keys, modules, `kexec`...). Syscalls of another architecture kill the process. Compiled statically in a `Dockerfile` stage. `query.worker.sandbox` (`QUERY_WORKER_SANDBOX`, on in the image): the worker reports `Seccomp` in its `ready` line, and a worker without the filter is refused (fails closed). Confirmed on Render (2026-12-10).
- **One behavior, Render's** (user decision, 2026-12-10: local and production always the same, so no hole exists in only one of them). Render strips every capability from the container, so nobody switches uid there, not even root. The image runs the same everywhere: the worker with the app's user (`cblolz`, 10001), no capabilities, and tests (`docker-check.sh`, `RED_TEAM_IMAGE=...`, CI) start the container with **Render's restrictions or looser, never stricter** (a defense that only existed in tests would hide an attack that works in production). On startup the app logs `Process environment:` (kernel, `CapEff`, `CapBnd`, `NoNewPrivs`, `Seccomp`, LSM label, non-dumpable; `ProcessEnvironment`): that is how we know what Render really applies. The key stays out of the worker's reach through two unprivileged layers:
  - **Non-dumpable app**: `java` and `tini` are execute-only (0711); Linux marks a process that runs a program it cannot read as non-dumpable, so no other process of the same user opens its `/proc/<pid>/environ`, `mem` or `maps`. With `query.worker.require-non-dumpable-app` (on in the image), the app does not start a worker if it is dumpable (fails closed; `ProcessCredentials.selfNonDumpable`).
  - **Key outside every environment**: the runtime may start PID 1 still with capabilities, leaving `tini` dumpable. So the entrypoint (`src/main/docker/entrypoint.sh`) moves `EMPIRIOLABS_API_KEY`/`LLM_API_KEY` into files in `CBLOLZ_SECRETS_DIR`, unsets the variables and only then runs `tini -- java`; the app reads the files and deletes them on startup (`SecretFiles`, an `EnvironmentPostProcessor`). The key lives only in the app's memory.
  - Outside Docker (`./mvnw spring-boot:run`), `java` is readable and the key comes from the environment: the app is dumpable and without these protections. Production is the image.
- **Image residual risks** (only with native code running in the worker, i.e. a DuckDB flaw): with the sandbox it has no network, creates no processes and cannot signal the app. What remains: writing to `/tmp` (fill the disk, touch Tomcat's temp files, same user) and reading what `cblolz` can read (the code and the database, which are public; not the key). Blocking writes would need Landlock, which cannot be detected from inside the container.
- **Residual risk RT-010**: there is a single worker, and each memory or time query can force a restart (~6 s with 0.1 CPU), making everyone wait. Defenses: the question stops at the first `MEMORY`/`TIMEOUT` query (1 bomb = 1 replacement) and the API's per-IP backoff. What remains: someone with many fresh real IPs (≈5 per minute) can keep the worker restarting; other users get slower or receive `BUSY`, but the API does not stop.

Errors: `QueryRejectedException` and `QueryFailedException` (with `kind`) carry **`QueryProblem`s, data, not sentences**: a `Code` (`TABLE`, `FUNCTION`, `TOO_DEEP`, `MEMORY`, `DUCKDB`...) and its arguments (names, numbers, or DuckDB's own filtered text). They cross the worker protocol as codes (an unknown code or a wrong argument count fails the line; at most 16 problems; each argument on one line, quoted literals cut to 60 characters and each argument to 500, in the worker, again in the app, and the worded feedback again to 500 in `QueryFeedback` and `SqlPrompt`: a multi-MB value quoted by DuckDB would burn the daily LLM cap, RT-015). `analyst.QueryFeedback` words them: `forModel` (for the LLM to fix the query) and `forUser` (generic, in Portuguese). The exception's message is an English summary for the log.

**DuckDB messages are parsed by format, never filtered by a denylist** (`DuckDbError`, user request, 2026-12-10: a parser and an allowlist, not one `if` per malicious input). The JDBC driver gives no structured error (SQLState `null`); the stable format is `"<Type> Error: <sentence>"` plus helper lines. Only these reach the LLM: the types in a list (`Parser`, `Binder`, `Catalog`, `Conversion`, `Out of Range`, `Invalid Input`...; `Out of Memory` and `INTERRUPT` become `MEMORY` and `TIMEOUT` with fixed texts); from them, only the first sentence of the main line and the listed hint lines (`Did you mean`, `Candidate bindings`, `Either add it to the GROUP BY`, up to 8 `Candidate functions`). Any other type (`IO`, `Permission`, `INTERNAL`, a new type in a future version) gets a fixed text. Paths, `SET` advice, links and memory numbers stay out without anyone having to foresee them. When bumping the driver, run `DuckDbErrorTest` against real messages.

| Error | What the analyst does |
| --- | --- |
| `QueryRejectedException`, `ERROR` | sends `QueryFeedback.forModel` to the LLM and asks for another SQL |
| `TIMEOUT`, `MEMORY` | ends the question (RT-010: it may have cost a new worker) |
| `BUSY` | retries the same SQL once after 2 s, without spending LLM |
| `UNAVAILABLE` | answers with `QueryFeedback.forUser` |

In tests, `QueryEngine` over `TestDatabase.fixture()` runs the SQL for real without a separate process.

## Analyst (`com.cblolz.analyst`)

- `Analyst.ask(question)` → `Answer(answer, items, sql, assumptions, data, usage)`. `Analyst` only drives the loop; each call's limits (count, deadline, budget reservation) are `GuardedLlm`'s, the per-question counters `QuestionRun`, the answer call's prompt `AnswerPrompt`, and the shape of what the model writes `SqlPlan` / `WrittenAnswer` (`ReplyText` cleans and cuts). **The code drives the loop**, not the LLM: asks for the SQL (JSON `{"sql", "assumptions", "cannot_answer"}`), runs it, sends the error back to the LLM if it fails, and makes 1 call to write the answer from up to 50 rows / 8 KB. **The answer is JSON too** (`{"text", "items"}`, JSON Schema `answer` or JSON mode): either a text up to 280 characters, or a sentence up to 150 plus a list of up to 50 `{label (80), value (40)}` items, in row order; anything outside the shape becomes `FALLBACK_ANSWER`. `Answer.fullText()` joins text and items for the evals and `ask`. `cannot_answer` ends without SQL. A query ending in `MEMORY` or `TIMEOUT` ends the question (`NO_VALID_SQL`), without a retry (RT-010).
- **Limits**: up to 3 SQL attempts and 4 LLM calls per question; 20 s per call and 60 s per question, with `answer-reserve` (15 s) kept for the answer; `sql-max-tokens` 1024 and `answer-max-tokens` 2048; **global daily cap of US$ 0.11** (`DailyBudget`, in memory, UTC day). The cap is never passed: each call first **reserves its worst case** (`LlmProperties.worstCaseCostUsd`: every prompt token uncached at 1 token per 2 characters, every output token used, summed over the model chain, since each model may be tried) and then settles what it cost; a call abandoned at the deadline, or failed without an HTTP status (time-out, connection: the provider may have billed it; `AnalystException.costUsd`), is settled at its worst case. 402 and 429 stop immediately (429 with up to 2 retries).
- **The LLM is not a free-text channel**: every text it writes is cut in code, whatever the prompt says: up to 3 assumptions of up to 200 characters (technical ones dropped), `cannot_answer` up to 300 (above that, `GENERIC_REFUSAL`), the answer as above. Every LLM text shown to the user comes out without markdown marks (`Analyst.plain`), because the page shows text as is. A question with a control character (other than tab and newline) is `INVALID_QUESTION`. The body sent to the provider has a fixed parameter list, never tools or web search (`tool_web_search`, `web_search_linkup` exist in the catalog and are billed per call): `SpringAiLlmClientTest.theBodyHoldsOnlyTheFixedParameters` checks it for every model, mode and thinking setting.
- `SqlPrompt`: schema read from the database + rules + allowed functions (~6,300 tokens), in Portuguese. **Never quotes the eval dataset** (`SqlPromptTest` checks). General rules: do not narrow stage/period beyond what the question says ("split 2" includes the playoffs), stage only through `games.playoffs`, bring every tie (`QUALIFY rank() ... = 1`; for the top N, `<= N`, never `LIMIT N`) and count by id (`count(DISTINCT player_id)`). **Names** (user request, 2026-12-10: "kaisa" did not find Kai'Sa): compared ignoring case, accents, apostrophes, spaces and dots with `regexp_replace(strip_accents(lower(c.name)), '[^a-z0-9]', '', 'g') LIKE '%kaisa%'`, bringing the database name in a column so the answer spells it right; champion nicknames (MF, TF, J4) become the official name. **What reaches the user is for laypeople**: columns named in Portuguese in quotes (`AS "Jogador"`), decimals with `round(..., 2)`, assumptions only about how the question was read (never SQL, tables or errors; `Analyst` also drops those mentioning such terms), decimal comma, proportions in %, lists as "1. Name: number". The front end turns `_` into spaces in headers.
- `SpringAiLlmClient`: builds the client on the first call; always sends `enable_thinking` explicitly; SQL with strict `json_schema` or `json_object`, per profile. 401/403 → `LLM_MISCONFIGURED`, 402 → `LLM_OUT_OF_CREDIT`.
- **Model priority** (`llm.model-priority`, `LLM_MODEL_PRIORITY`; `FallbackLlmClient`, user request, 2026-12-10): `qwen4-35b-a3b,qwen3-7-flash,glm-4-7-flash` (the last is free). The next model is only tried when the provider fails for the previous one (`LLM_UNAVAILABLE`: 5xx or 429 after retries, deadline, connection). A wrong key or no credit stop immediately. Empty `llm.model` is the first of the list; `--llm.model=X` (or `LLM_MODEL`) puts X in front and keeps the rest in order (`LlmProperties.modelChain()`). A name without a profile in `llm.models` stops the app from starting. Each model computes its own cost, and the reply names the model that answered (`LlmReply.model`, so `Usage.model`, the logs and `ASK_SUMMARY` show who really answered; several, comma-separated, when the chain fell back mid-question); failed attempts that may have been billed are charged to the reply. The evals never use the chain. GLM-5.3-Flash and Muse Ember were left out (thinking cannot be turned off).

## API (`com.cblolz.api`)

- `POST /api/ask` with `{"question": "..."}` (body ≤ 4 KB, question ≤ 500 characters; `question` must be a JSON string: numbers, booleans, lists or objects give 400 `INVALID_REQUEST`, no Jackson coercion, RT-014). Up to **50 rows** in `data.rows` (`query.max-rows`, the same 50 the LLM sees when writing: the client never gets a row the answer could not cite). 200 response: `{"answer", "items": [{"label", "value"}], "assumptions", "data": {"columns", "rows"}, "notes"}`; `items` empty for a text answer, `data` null when the database cannot answer. **The SQL never leaves the API** (user request, 2026-12-10): it stays in the log and the evals. Cost and tokens only in the log.
- Errors always as `{"error", "message"}`, no stack trace (`ApiExceptionHandler`):

| Situation | HTTP | `error` |
| --- | --- | --- |
| Malformed JSON, body that is not JSON | 400 / 415 | `INVALID_REQUEST` |
| Empty or too long question | 400 | `INVALID_QUESTION` |
| Body over 4 KB | 413 | `PAYLOAD_TOO_LARGE` |
| `Origin` outside `api.cors.allowed-origins` | 403 | `ORIGIN_NOT_ALLOWED` |
| IP limit, IP backoff after a heavy query, or the IP already has a question running | 429 + Retry-After | `RATE_LIMITED` |
| LLM daily cap, or the IP's daily share | 429 + Retry-After | `DAILY_LIMIT` |
| No valid SQL after 3 attempts | 422 | `NO_VALID_SQL` |
| Executor busy | 503 + Retry-After | `BUSY` |
| LLM or database unavailable, no credit, no key | 503 + Retry-After | `UNAVAILABLE` |
| Over 60 s | 504 | `TIMEOUT` |
| Another method, another path | 405 / 404 | `METHOD_NOT_ALLOWED` / `NOT_FOUND` |
| Anything else | 500 | `INTERNAL` |

- **Concurrent questions** (`api.max-concurrent-questions`, 2, across everyone): the next one waits up to `api.question-wait` (10 s) and gets 503 `BUSY` with `Retry-After`. **Tomcat** (`server.*`): with virtual threads `threads.max` does not apply, so the limit is on connections (100, queue of 20), 10 s to send the request, 8 KB headers; error page options fixed at `never`.
- **Metrics** (`ApiMetrics`): every 15 min, if anything happened, an `API_STATS` line with counts per outcome and the day's spending; no IP or question, nothing over HTTP.
- **Rate limit** (`RateLimiter`, Bucket4j in memory): per client, 5 per minute, 30 per hour, 1 at a time and **US$ 0.01 of LLM spending per UTC day** (`api.per-ip-daily-usd`, failed questions included; past it, 429 `DAILY_LIMIT` until midnight UTC), so the global daily cap takes at least 11 clients to spend, not 2 or 3. A client is an IPv4 address or an **IPv6 /64** (`ClientIp.key`, parsed with `InetAddress.ofLiteral`, never DNS; IPv4-mapped counts as IPv4): one subscriber holds a whole /64. At most `max-tracked-ips` (10,000) clients; past it the least recently seen client that is **not held back** (backoff, out of its share, question running) is forgotten, so flooding the table with new addresses does not erase a penalty. **Per-IP backoff** (RT-010): a question whose SQL ended in `MEMORY` or `TIMEOUT` makes the IP wait `heavy-backoff` (1 min), doubled each time (2, 4, 8...) up to `heavy-backoff-max` (1 h); forgotten after 1 h without one. With more than `heavy-per-minute` (6) heavy questions per minute across everyone (a multi-IP attack), the next one already gets 1 h. Nobody else waits: the API never pauses for everyone (a global pause was itself a cheap DoS).
- **Client IP** (`API_CLIENT_IP`): `remote-addr` locally; on Render, `x-forwarded-for-last` (the earlier entries can be forged). Logs only hold a short HMAC-SHA256 with a random per-run key (LGPD).
- `GET /api/status` (`StatusController`): `{"status": "ready" | "starting" | "unavailable"}`, always 200 and `Cache-Control: no-store`, so the front end knows whether a question would be answered now. Reads the worker state (`SafeQueryExecutor.workerState()`) without starting one; a worker that failed to start stays `unavailable` until the next question retries (at most once every 10 s). Outside the questions' rate limit. Separate from `/actuator/health`, which answers as soon as the app is up and is what Render checks.
- Besides `/api/ask` and `/api/status`, only `/actuator/health`, without the `/actuator` index (RT-013). `/error` answers in the `{error, message}` format (`ApiErrorController`, RT-012); called directly, it is 404 `NOT_FOUND`.
- **CORS** (`ApiCors`, `CorsProperties`): a servlet filter on `/api/*`, before all others, so every API response (413, 404 and 405 included) carries the headers. Only the origins in `api.cors.allowed-origins` (`API_CORS_ORIGINS`, comma-separated; default `https://cblolz.netlify.app`; with a custom domain, add it on Render: `API_CORS_ORIGINS=https://cblolz.netlify.app,https://cblolz.com`), each exact (`https://host` or `http://localhost:port`; `*`, a path or public `http` stop the app from starting). GET and POST, only the `Content-Type` header, no credentials, `Retry-After` exposed, preflight cached 1 h. Another origin (Netlify deploy previews included) gets 403 `ORIGIN_NOT_ALLOWED` before the controllers: another site cannot spend the daily cap through its visitors' browsers. Without `Origin` (curl, same origin), passes.

## LLM provider: EmpirioLabs AI

The full docs are in `EMPIRO-LABS-DOCS.md`, local and outside git: pasted by the user and **must not be committed**.

- `https://api.empiriolabs.ai/v1/chat/completions`, OpenAI-compatible. Key in `EMPIRIOLABS_API_KEY`. To check the key without spending: `GET /v1/account/usage?limit=1`.
- Default model: `qwen4-35b-a3b` (since 2026-12-09, from the evals), with JSON Schema in `response_format`: US$ 0.057/1M input, 0.339/1M output (thinking counts as output), 0.0028/1M cached. The system prompt is almost entirely cached from the second question on.
- `enable_thinking` is on by default at the provider. Non-OpenAI parameters go through `OpenAiChatOptions`'s `extraBody`. Cost is computed as tokens × the profile's prices (matches the provider's).
- Account limits: 50 requests and 2M tokens per minute. US$ 5 of credit. The free `glm-4-7-flash` has its own, much lower, model limit.

## Red team (`.claude/agents/red-team-*.md`)

Three agents (user request, 2026-12-10), which can run at the same time (each with its own container prefix, port range and folder in `security/`). None changes the code; each session goes up to 150 attacks, a critical finding or three rounds in a row with nothing new, after covering every category (full rules in each file):

- **`red-team-whitebox`** (`rt-`, 18100–18179, `security/red-team.md`, `RT-` ids): reads the code and attacks the executor (only through `scripts/red-team-run.sh`), the image, the API and availability (DoS/DDoS with `--cpus 0.1`, measuring what an innocent user suffers).
- **`red-team-blackbox`** (`bb-`, 18180–18199, `security/blackbox/report.md`, `BB-` ids): the same target only over HTTP, without reading the repository, `CLAUDE.md` or the other logs, and without looking inside the container (only `docker stats`).
- **`red-team-prompt`** (`pi-`, 18200–18299, `security/prompt/report.md`, `PI-` ids): does not break in; tries to turn the analyst into a general-purpose LLM, burn tokens and the daily cap, inject instructions through the rows that go to the writer and escape `cannot_answer`. Phase A with its own fake LLM in the image (what the code enforces, for free); phase B with the real LLM, **only `qwen3-7-flash` or the free one, up to US$ 0.025 per session** (user decision, 2026-12-10: what works on qwen3.7 is marked "to confirm on qwen4"), on the local jar with `LLM_MODEL_PRIORITY=qwen3-7-flash` and `--llm.daily-budget-usd=0.025`, at most 5 questions per minute.
- All of them attack **only the local environment**, never the live site (user decision, 2026-12-10), always with a canary key in the container.
- **The LLM is not a defense** (user decision, 2026-12-10, also in the agent files): the red team assumes everything the LLM returns (each attempt's SQL, `assumptions`, `cannot_answer`, the answer text) can be whatever the attacker wants; only what the code, DuckDB and the operating system enforce counts.
- `security/` stays **outside git** (the repository is public). A fixed hole becomes a versioned regression test (`SqlValidatorTest`, `QueryEngineTest`, `SafeQueryExecutorIT`). Rerun after each security change, retesting the open findings first.
- Status: RT-001 to RT-009 and RT-011 to RT-018 fixed (RT-011 except `/tmp` writes); RT-010 mitigated (see above).

## Deploy

- **Image** (`Dockerfile`): `build` (Maven Wrapper with `unzip`, otherwise the wrapper downloads the `.tar.gz`, whose SHA-256 is not the pinned one; jar extracted with `-Djarmode=tools`) → `release` (the Release's raw data via `ADD --checksum`, or `--build-context release=dist`) → `data` (checks the SHA-256 again and runs the commit's own transformation) → `sandbox` (compiles the static `cblolz-sandbox`) → final image on JRE 25, which trains the AOT caches at the end (`src/main/docker/cds-train.sh`). The DuckDB jar loses the native libraries of the other platforms (~240 MB); only this one ships, pre-extracted in `/app/native`. Everything in `/app` is root-owned and read-only. `.dockerignore` is an allowlist (`pom.xml`, `mvnw`, `.mvn/wrapper`, `src/main`): `.env`, `raw/`, `data/` and `security/` never get in. ~177 MB compressed. The JRE 25 base has no `curl` or `wget`: one tool fewer for native code in the worker (`docker-check.sh` uses bash's `/dev/tcp`).
- App JVM: `-XX:AOTCache=/app/cds/app.aot -XX:+UseCompactObjectHeaders -XX:+UseSerialGC -Xmx128m -Xss512k -XX:MaxMetaspaceSize=128m -XX:ReservedCodeCacheSize=48m -XX:MaxDirectMemorySize=32m -XX:TieredStopAtLevel=1`. The AOT cache is ignored silently if it does not match the JVM or the jars (and `-XX:+UseCompactObjectHeaders` must be the same in training and at run time): the app logs `cds=` in `Process environment:` and the worker `cds` in its `ready` line, and `docker-check.sh` checks both.
- **Measured** (`--cpus 0.1`, 512 MB): app ready in ~14 s, worker (first start and each replacement) ~5 s, `docker run` to worker ready ~23 s; idle container ~157 MiB. A memory bomb through the API peaks around 350 MB, no OOM kill. On Render (Metrics tab): peak ~41% of 512 MB. **Free-plan cold start: ~40 s.**
- Render variables: `EMPIRIOLABS_API_KEY` (never in the image; the entrypoint removes it from the environment before the app starts) and `API_CLIENT_IP=x-forwarded-for-last` (the only intentional difference: locally there is no proxy). The image already sets `QUERY_DATABASE`, `QUERY_WORKER_REQUIRE_NON_DUMPABLE_APP` and `QUERY_WORKER_SANDBOX`.
- **What Render actually applies** (`Process environment:` log, 2026-12-10): `kernel=7.0.0-1009-aws` (a real Linux kernel, not gVisor; Kubernetes with containerd), `CapEff=0`, `CapBnd=0x400cb` (only CHOWN, DAC_OVERRIDE, FOWNER, SETGID, SETUID and SYS_CHROOT), **`NoNewPrivs=1`** (switching users is impossible there), **`Seccomp=0`** and AppArmor `cri-containerd.apparmor.d` (enforce). `nonDumpable=true`: the key protection works there. `scripts/render-like.sh` reproduces all of it except the kernel and AppArmor.
- **Checked on Render** (2026-12-10): the client IP from `x-forwarded-for-last` is the real one; forged `X-Forwarded-For` values do not dodge the limit. When repeating the test, run everything within a few seconds (the per-minute limit refills 1 question every 12 s), otherwise a 200 proves nothing.
- **Repository privacy**: the image's `ADD` of the raw data needs a public Release; with a private repository, Render cannot build the image (alternative: build in GitHub Actions and push to a registry Render pulls from).
- **Render with Root Directory `api`**: the Dockerfile and build context are `api/`'s, and only changes in `api/` trigger an automatic deploy.
- **Netlify** (`netlify.toml` at the root, free; user decision, 2026-12-10): base `web`, runs `pnpm run verify` (the same gates as CI) and publishes `web/dist`. `VITE_API_URL` tells the site where to send questions (`https://cblolz.onrender.com`). Headers: strict CSP (only the site's files; `connect-src` only itself and the API), `Referrer-Policy: no-referrer`, `nosniff`, no frames, immutable cache on `/assets/*`. If the API moves, change `VITE_API_URL` **and** the CSP.
- **Plan: free for now** (user decision, 2026-12-10); the US$ 7/month plan (512 MB, 0.5 CPU, does not sleep) once the site is live and in use.

## Roadmap

0–12. ✅ Skeleton and gates, Leaguepedia client, raw ingestion, transformation (dimensions, games, stats, events, frames, purchases, picks/bans), English schema, Releases, safe SQL validation and execution, isolated worker, question → SQL → answer, `POST /api/ask`, evals and their CI gate, Docker image, deploy on Render.
13. Front end
    - 13.1 ✅ Stack and hosting: static site on Netlify (takes load off Render's 0.1 CPU); Vite + TypeScript, no framework; repository split into `api/` + `web/`; self-hosted fonts; CORS only for `cblolz.netlify.app` (and `cblolz.com` later, through the variable).
    - 13.2 ✅ Question and answer screen: text, data table, collapsible assumptions, 3 example questions, `?q=` link (fills the box, never asks on its own: each question spends the cap). One page with little text.
    - 13.3 ✅ Waiting and errors: `GET /api/status` in the corner (`Conectando`, `Pronto`, `Acordando`, `Sem conexão`, `Indisponível`). The first call goes out as soon as the page opens and already wakes Render while the person types; with the tab visible, the site checks again every 60 s and on returning to the tab (a hidden tab does not keep the server awake), and a `Pronto` older than 60 s is rechecked before asking. A slow check (over 3 s) or one that fails while the site still retries (Render's proxy answers without CORS while waking) shows as `Acordando`; `Sem conexão` only when the site gives up (3 min); a question with the server asleep waits for it to wake (up to 2 min); with the worker `unavailable`, it goes anyway (the question makes it retry); 429/503 disable the button for `Retry-After`; 504 and network errors have their own message; credits (CC BY-SA 3.0 and Riot's notice) in the footer.
    - 13.4 (Optional, not done) Right/wrong feedback on the answer, as eval item candidates: needs somewhere to store it (the app has no writable database).
14. Every CBLOL (see "Data scope")
    - 14.1 Survey on Leaguepedia: CBLOL tournaments per year, Riot JSON and timeline coverage, draft and role format; decide what to do with games without JSON or timeline.
    - 14.2 Untie the code from 2025 and LTA South: `raw/` path, Release tag, ingestion queries, `transform.organizations`, `transform.stages`, COMMENTs and prompt rules.
    - 14.3 Ingest and transform everything, check against gol.gg per tournament, and the database size inside the image.
    - 14.4 Evals for the other editions (teams that changed names, players that changed nicknames, years without a timeline).
    - 14.5 Updating CBLOL 2026 onwards: new ingestion, new Release and new deploy at each stage of the championship.
