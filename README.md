# Athenahealth take home exercise

My solution to athenahealth's take-home exercise: a **distributed workflow engine** written in Java.

The engine runs workflows made of steps that depend on each other (a DAG). Independent steps run in parallel, across as many worker processes as you start. State lives in PostgreSQL, so it survives restarts. Failed steps retry with exponential backoff, a workflow fails when a step runs out of retries, and a failed workflow can be retried by hand. A worker that crashes or loses the database mid-step has its step taken over by another worker.

- The assignment: [`docs/Take Home Distributed Systems Exercise - athenahealth.pdf`](docs/Take%20Home%20Distributed%20Systems%20Exercise%20-%20athenahealth.pdf)
- Design, decisions and tradeoffs: [`DESIGN.md`](DESIGN.md)
- The working plan and full decision log: [`docs/PLAN.md`](docs/PLAN.md)

## Prerequisites

- **To run it:** [Docker](https://docs.docker.com/get-docker/) with Docker Compose (Docker Desktop on Windows and macOS, or Docker Engine on Linux). Nothing else: the image builds the code itself.
- **To build and run the tests outside Docker:** Java 21, Maven 3.8 or later, and Docker running (the tests start a real PostgreSQL with Testcontainers).

Everything runs in containers, so it works the same on Windows, macOS (Intel or Apple silicon) and Linux. The only exception is the optional crash demo, `scripts/crash-demo.sh`, a bash script: on Windows, run it from Git Bash or WSL.

## Quick start

```sh
docker compose up --build
```

(`docker-compose up` works too.) The first run builds the image, which takes a few minutes. Then:

- **Browser client:** http://localhost:8080/
- **API:** http://localhost:8080/api/v1/workflows
- **Health:** http://localhost:8081/healthcheck
- **Database**, to inspect directly: `localhost:15432`, database, user and password `workflow`

Stop with `Ctrl+C` or `docker compose down`. Data is kept in a Docker volume; `docker compose down -v` deletes it.

To run more workers: `docker compose up --build --scale worker=3`.

## Architecture overview

```mermaid
flowchart LR
    browser([Browser client]) -- HTTP --> api
    curl([curl / scripts]) -- HTTP --> api
    subgraph compose [docker compose]
        api["api<br/>HTTP API + browser client<br/>stateless"]
        w1["worker 1"]
        w2["worker N"]
        db[("PostgreSQL<br/>state store and work queue")]
        migrate["migrate<br/>one-shot schema setup"]
    end
    api -- "submit, read, retry" --> db
    w1 -- "claim, renew lease, report" --> db
    w2 -- "claim, renew lease, report" --> db
    migrate -. "db migrate" .-> db
```

- **One image, three roles.** The same jar runs as `server` (the API and the browser client), `worker` (runs steps) or `db migrate` (applies the schema once). Compose starts them in order: `db` healthy → `migrate` succeeds → `api` and `worker`.
- **The database is the coordinator.** There is no leader and no message broker. The API writes workflows; workers poll PostgreSQL for ready steps and claim them with row locks (`FOR UPDATE SKIP LOCKED`), so two workers never get the same step. The API and the workers never talk to each other.
- **A step's life:** a worker claims it (the step becomes `RUNNING`, leased to that worker for 10 s, its attempt counted), keeps renewing the lease while it runs, then reports the output or the error. Reporting a failure schedules a retry with backoff (`RETRYING`) or, when retries run out, fails the step and its workflow. Completing the last step completes the workflow.
- **Crashes and partitions:** a worker that stops renewing (crashed, or cut off from the database) loses its lease. Any worker then recovers the step: the attempt is recorded as `ABANDONED` and retried like any failure. Reports carry the attempt number, so a late report from the old worker is rejected. A worker that can't renew in time stops the step itself.

Details, alternatives and failure modes are in [`DESIGN.md`](DESIGN.md).

## Example usage

### In the browser

Open http://localhost:8080/. Pick a sample from **Start from** (or write your own definition), press **Submit**, and watch it run: step statuses, a timeline of every attempt (parallel steps overlap, retries appear as separate bars), and the execution history. A failed workflow has a **Retry** button.

### With curl

On Windows PowerShell, use `curl.exe` rather than `curl`.

```sh
# Submit a workflow (any file in samples/, or your own); the answer includes its id
curl -s -X POST http://localhost:8080/api/v1/workflows -H "Content-Type: application/json" -d @samples/02-parallel.json

# The workflow and the current state of each step
curl -s http://localhost:8080/api/v1/workflows/<id>

# Every attempt of every step: worker, times, outcome, error
curl -s http://localhost:8080/api/v1/workflows/<id>/executions

# All workflows, newest first, 20 per page
curl -s "http://localhost:8080/api/v1/workflows?limit=20&offset=0"

# Retry a FAILED workflow
curl -s -X POST http://localhost:8080/api/v1/workflows/<id>/retry
```

### Sample workflows

| File | Shows | Expected outcome |
|---|---|---|
| [`01-sequential.json`](samples/01-sequential.json) | Three steps in a row, each receiving the previous step's output | `COMPLETED` |
| [`02-parallel.json`](samples/02-parallel.json) | The brief's A → (B, C) → D → E; B and C run at the same time | `COMPLETED` |
| [`03-retry.json`](samples/03-retry.json) | A step fails twice, backs off (0.5 s, then 1 s), succeeds on attempt 3 | `COMPLETED` |
| [`04-fail-then-retry.json`](samples/04-fail-then-retry.json) | A step runs out of retries; a manual retry gives it a new round | `FAILED`, then `COMPLETED` after a retry |
| [`05-long-running.json`](samples/05-long-running.json) | A 30 s step, for the crash demo | `COMPLETED` |

### Writing a workflow

```json
{
  "name": "my workflow",
  "steps": [
    {"id": "00000000-0000-0000-0000-00000000000a", "type": "echo", "input": {"message": "hello"}},
    {"id": "00000000-0000-0000-0000-00000000000b", "type": "flaky", "input": {"failTimes": 1},
     "dependsOn": ["00000000-0000-0000-0000-00000000000a"],
     "retry": {"maxRetries": 3, "initialBackoffMs": 1000, "maxBackoffMs": 30000, "multiplier": 2.0}}
  ]
}
```

- `id`: a UUID, unique within the workflow. `type`: one of the step types below. `input`: any JSON object. `dependsOn`: ids of steps that must complete first (no cycles). `retry`: optional; missing fields take the defaults shown above. `maxRetries` counts retries after the first attempt.
- Every problem is reported at once, with its path (`422`). Limits: 100 steps, 64 KiB of input per step, `maxRetries` up to 20.

| Step type | Input | Output |
|---|---|---|
| `echo` | anything | its input |
| `sleep` | `millis` (required, up to 60 000) | `{"sleptMillis": n}` |
| `flaky` | `failTimes` (default 0) | fails its first `failTimes` attempts, then `{"attempt": n}` |
| `aggregate` | anything | the outputs of the steps it depends on: `{"inputs": {"<step id>": <output>}, "count": n}` |

Every step receives the outputs of the steps it depends on. Steps are built in; adding a type means adding a `StepHandler` in code.

## Testing

### Automated tests

```sh
mvn verify
```

Needs Java 21, Maven and a running Docker (Testcontainers starts `postgres:19.0`). About 190 tests, a couple of minutes. They cover:

- **Definitions:** validation of every rule, cycle detection, the samples staying valid.
- **Database layer** (real PostgreSQL): the schema and its constraints, claiming in dependency order, concurrent claimers never getting the same step, the last steps finishing at the same moment, retries and backoff, execution history, leases, recovery of expired leases (also under concurrent recovery), fencing of stale reports, manual retry (also under concurrent retries).
- **Worker:** concurrency limit, failure classification (retryable or not), report retries, lost leases, graceful and forced shutdown.
- **API:** status codes, validation errors, paging, `404`/`409`/`503`, and the browser client's files.
- **End to end:** a real server and worker on PostgreSQL running the samples to their expected outcomes (B and C overlapping), a workflow failing, retried through the API and completing, and a step whose worker died being recovered.

### Checking the running system

With `docker compose up --build` running:

1. **Samples:** submit each sample (browser or curl) and compare with the expected outcomes above. For `04`, retry it once it fails.
2. **Worker crash mid-step:** run `scripts/crash-demo.sh`. It submits the long-running sample, kills the worker with `SIGKILL` while the step runs, starts it again, and prints the history: the killed attempt `ABANDONED`, then `COMPLETED` by the new worker (about 45 s).
3. **Graceful shutdown:** `docker compose stop worker` while a step runs: the worker stops claiming and gives running steps 8 s to finish. A step still running after that is interrupted and left to lease recovery, like a crash.
4. **Restart:** `docker compose down`, then `docker compose up`: every workflow is still there.
5. **Database down:** `docker compose stop db`: the API answers `503` with `Retry-After`; workers log and keep retrying. `docker compose start db` and everything carries on.
6. **More workers:** `docker compose up --scale worker=3` and submit several samples; the history shows which worker ran each attempt.

To look at the raw state: `docker compose exec db psql -U workflow -d workflow`, then for example `SELECT * FROM step_executions ORDER BY started_at;`.

## Reference

### API

All under `/api/v1/workflows`. Errors have the body `{"code": ..., "message": ...}`.

| Request | Answer |
|---|---|
| `POST /api/v1/workflows` | `201` with `Location` and the workflow (plus `warnings`); `422` listing every problem; `400` for malformed JSON |
| `GET /api/v1/workflows?limit=&offset=` | `{items, limit, offset, hasMore}`, newest first; `limit` 1–100 (default 20) |
| `GET /api/v1/workflows/{id}` | The workflow and each step's state: status, attempts, next retry, worker, input, output, error, times |
| `GET /api/v1/workflows/{id}/executions` | Every attempt, in start order |
| `GET /api/v1/workflows/{id}/definition` | The definition as submitted |
| `POST /api/v1/workflows/{id}/retry` | `200` for a `FAILED` workflow; `409` otherwise |

Unknown ids answer `404`. When the database is unreachable, every endpoint answers `503` with `Retry-After`.

Workflow statuses: `PENDING → RUNNING → COMPLETED | FAILED`. Step statuses: `PENDING → RUNNING → COMPLETED | FAILED | RETRYING`. Attempt (history) statuses: `RUNNING`, `COMPLETED`, `FAILED`, `ABANDONED`.

### Configuration

[`config.yml`](config.yml) holds every setting, with comments. These can be set with environment variables:

| Variable | Meaning | Default |
|---|---|---|
| `DB_URL`, `DB_USER`, `DB_PASSWORD` | PostgreSQL connection | `jdbc:postgresql://localhost:5432/workflow`, `workflow`, `workflow` |
| `DB_POOL_SIZE` | Database connections per process | 10 |
| `API_PORT`, `ADMIN_PORT` | HTTP ports of the API and of admin/health | 8080, 8081 |
| `WORKER_ID` | A worker's name in claims and history | host name plus a random suffix |
| `WORKER_CONCURRENCY` | Steps one worker runs at once | 4 |

Lease duration (10 s), renewal interval (3 s), polling interval, shutdown grace period and the definition limits are in `config.yml`.

### Running without Docker

```sh
mvn verify                                                   # build and test: target/workflow-engine.jar
java -jar target/workflow-engine.jar db migrate config.yml   # apply the schema
java -jar target/workflow-engine.jar server config.yml       # API and browser client on :8080, health on :8081
java -jar target/workflow-engine.jar worker config.yml       # a worker; start as many as you like
```

These expect PostgreSQL at `localhost:5432` unless `DB_URL` says otherwise.

### Project layout

```
src/main/java/com/athenahealth/exercise/workflow/
  WorkflowApplication.java   entry point: server, worker and db migrate commands
  definition/                workflow definitions and their validation
  store/                     WorkflowStore: workflows, steps and history (Jdbi + PostgreSQL in store/jdbi)
  work/                      WorkSource: claim, renew, report, recover (Jdbi + PostgreSQL in work/jdbi)
  worker/                    the worker loop and lease keeper
  steps/                     built-in step types
  backoff/                   exponential backoff
  exception/                 retryable and non-retryable step failures, retry conflicts
  api/                       HTTP API
  cli/                       the worker command
src/main/resources/
  migrations/                database schema (Liquibase)
  assets/                    browser client (plain HTML, CSS and JavaScript)
samples/                     sample workflows
scripts/crash-demo.sh        kill a worker mid-step and watch the recovery
docker-compose.yml, Dockerfile
```

## How this was built

I used [Claude Code](https://claude.com/claude-code) as a pair programmer throughout.
