# cblolz security

cblolz takes a question in Portuguese, asks an LLM for an SQL query, runs that query on a read-only
DuckDB database and returns the answer. The premise behind everything here: **the LLM is not a
defense**. Everything it returns (the SQL, the assumptions, the refusal, the answer text) may be
whatever an attacker wants, so only what the code, DuckDB and the operating system enforce counts.

## Reporting a vulnerability

Through the repository's Security tab on GitHub, under "Report a vulnerability" (private advisory).
Do not open a public issue. Test only locally (`api/scripts/render-like.sh` reproduces the
production container), never against the live site.

## The LLM is not a free-text channel

| Control | Value |
| --- | --- |
| The model answers in JSON with a fixed shape (`sql`, `assumptions`, `cannot_answer`); anything else does not count as an attempt | Strict JSON Schema, or JSON mode |
| The SQL goes through the validator (a single `SELECT`, allowed functions only, size, depth) before it runs | 10,000 characters, 64 levels |
| Text written inside the SQL (`SELECT 'phrase' AS "title"`), which would show up in cells and headers | quoted texts up to 50 characters (200 in total), column names up to 40 |
| Assumptions shown to the user | up to 3, each up to 200 characters; those that mention SQL, the database or columns are dropped |
| Refusal (`cannot_answer`) | up to 300 characters; above that, a fixed sentence |
| Written answer | JSON with a fixed shape: a text up to 280 characters, or a sentence up to 150 and a list of up to 50 items (label up to 80, value up to 40); outside the shape, a fixed sentence |
| `max_tokens` | 1,024 on the SQL call, 2,048 on the answer call |
| The generated SQL | never leaves the API (it stays in the server log) |
| Body sent to the provider | fixed list of parameters (configured model, messages, `max_tokens`, `temperature`, `seed`, `response_format`, `enable_thinking`); never tools or web search, which are billed separately. A test checks the body for each model |
| Calls per question | up to 3 SQL attempts and 4 LLM calls, 20 s per call, 60 s per question, 15 s reserved for the answer |
| Spending | global daily cap of US$ 0.11 |

On the page, everything that comes from the API goes in as text (`textContent`), never as HTML, and
the site is served with a CSP that only allows the site's own files and the API.

## API limits

| Limit | Default |
| --- | --- |
| Questions per IP | 5 per minute, 30 per hour, 1 at a time |
| Wait after a query that ran out of memory or time | 1 min, doubling with each new one, up to 1 h |
| Questions at the same time, across everyone | 2; the next one waits up to 10 s and gets `503 BUSY` with `Retry-After` |
| SQL queries at the same time | 2 |
| Request body | 4 KB |
| Question | up to 500 characters, no control characters (line breaks and tabs are fine) |
| Headers | 8 KB |
| Connections | 100 open, 20 queued, 10 s to send the request |
| CORS | only the site's origin (`API_CORS_ORIGINS`), `GET` and `POST`, no credentials |

The client IP is the last value of `X-Forwarded-For`, the one Render's proxy appends. The earlier
ones come from the client and are ignored.

## The process that runs the SQL

DuckDB never runs in the API process. It runs in a separate process, the worker, which:

- starts with an empty environment (no key reaches it) and an operating-system memory limit
  (256 MB);
- runs under its own seccomp filter: no network, no new processes, no signals to other processes;
- opens the database read-only, without access to external files or extensions, and checks those
  settings right after opening (and fails if any did not take);
- is killed and replaced when a query goes past the deadline (5 s + 2 s).

The LLM key only exists in the memory of the API process, which is protected from being read by
other processes of the same user.

## What is stored

cblolz has no writable database, user account, cookie or session. It only writes to the server
log:

- the start of each question (up to 200 characters), the outcome (answered, refused, error), the
  time, the estimated cost and the tokens;
- an 8-character code instead of the IP (HMAC-SHA256 with a random key that changes on every
  restart and is never stored): it lets one follow a client during one run, not recover the IP;
- every 15 minutes, an `API_STATS` line with the counts (answered, refused by the limit, busy,
  heavy queries, each kind of error) and the day's estimated spending, with no IP or question.

The log stays on Render for as long as the plan keeps it. The question also goes to the LLM
provider (EmpirioLabs AI) to generate the SQL and the answer. Do not put personal data in
questions.

## Image and dependencies

- Base images pinned by digest; the app and the worker run as an unprivileged user, without
  capabilities, with `no-new-privileges`.
- In CI: gitleaks over the whole history, Trivy on the image and on the front-end lockfile (fails
  on a `HIGH` or `CRITICAL` vulnerability that has a fix) and weekly Dependabot for Maven, Docker,
  pnpm and GitHub Actions.
- The LLM key only through an environment variable (on Render) or the local `.env`, outside git.

## Known risks

- Someone with many IPs can keep the worker restarting (each replacement takes ~6 s with 0.1 CPU).
  Other users wait or get `BUSY`, but the API does not stop.
- With native code running in the worker (only through a DuckDB flaw), it could still write to
  `/tmp` and read what the app's user can read (the code and the database, which are public; not
  the key).
