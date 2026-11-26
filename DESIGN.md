# Design

How the workflow engine is built, why, and what it gives up. How to run and use it is in the [README](README.md). The working plan, with every decision as it was made (64 of them), is in [`docs/PLAN.md`](docs/PLAN.md); this document is the edited summary of what was built.

## Contents

1. [Assumptions](#1-assumptions)
2. [Architecture decisions](#2-architecture-decisions)
3. [Alternatives considered](#3-alternatives-considered)
4. [Tradeoffs](#4-tradeoffs)
5. [Consistency and CAP](#5-consistency-and-cap)
6. [Failure modes](#6-failure-modes)
7. [Scalability](#7-scalability)
8. [Operations](#8-operations)
9. [Scope: what is built, and what isn't yet](#9-scope-what-is-built-and-what-isnt-yet)
10. [Future improvements](#10-future-improvements)

## 1. Assumptions

Where the brief was open, I assumed:

1. **Steps run at least once.** A step can run more than once: for example, when a worker crashes after doing the work but before reporting it. Only one result is ever recorded. Step handlers should be safe to repeat; each attempt is identified by (workflow, step, attempt number), which a handler can use to deduplicate its effects.
2. **A worker that disappears counts as a failed attempt.** Its step is retried within the step's retry budget, so a step that crashes every worker that runs it can't retry forever.
3. **"Maximum retry attempts" means retries after the first attempt.** `maxRetries = 2` allows up to 3 attempts.
4. **Only `FAILED` workflows can be retried, and a retry reruns only what didn't finish.** Completed steps are kept; failed steps get a fresh retry budget. Retrying a single step, or a workflow in another state, is rejected.
5. **Fail fast, but let running steps finish.** When a step runs out of retries, the workflow fails and no new steps start. Steps already running aren't cancelled; their results are recorded.
6. **"Network partition" means a worker cut off from the database.** The database is the single source of truth. Its own high availability is out of scope: locally it is one PostgreSQL node.
7. **Workflows are submitted as full definitions** (JSON), not registered and referenced by name. There is no versioning.
8. **Steps receive the outputs of the steps they depend on.** That's what makes "aggregate results" possible.
9. **Step types are built in**, not user code: `echo`, `sleep`, `flaky` (fails on purpose) and `aggregate`. They stand in for real actions; adding one means adding a class.
10. **One trust domain:** no authentication or multi-tenancy.

## 2. Architecture decisions

```mermaid
flowchart LR
    client([Browser client / curl]) -- HTTP --> api
    api["API (any number)<br/>stateless"] -- "submit, read, retry" --> db
    w["Workers (any number)<br/>claim, renew, report, recover"] -- SQL --> db
    db[("PostgreSQL<br/>the only shared state")]
```

### 2.1 PostgreSQL is both the state store and the work queue

Workflows, steps, dependencies and execution history are tables. A step is ready when it is `PENDING` (or `RETRYING` and due) and every step it depends on is `COMPLETED`. Workers claim ready steps with a single SQL statement using `SELECT … FOR UPDATE SKIP LOCKED`: concurrent claimers skip rows another transaction is claiming, so two workers never get the same step and none waits for another.

**Why:** correctness is easiest to achieve, and to show, when state and coordination live in one transactional store. Recording a result, advancing the workflow and writing history happen in one transaction, so they can never disagree. With a separate queue, the queue and the database can disagree after a crash (a message delivered but the state not updated, or the reverse), and that has to be reconciled.

Workers only see work through the `WorkSource` interface (`claim`, `renew`, `complete`, `fail`, `recoverExpired`). PostgreSQL is its only implementation, but delivery could move to a broker later without touching the worker.

### 2.2 No coordinator: workers schedule themselves

There is no leader. Any worker claims any ready step, and finishing a step is what advances the workflow: the transaction that records a step's result also completes or fails the workflow. The API only writes definitions and reads state; it never talks to workers.

**Why:** a coordinator is a single point of failure, and making it highly available means leader election, which is a hard problem of its own (two leaders after a partition). Leaderless scheduling has no component whose loss stops the system, apart from the database. The brief's "API/coordinator" role is spread across the workers and the database.

**Serializing per workflow:** every change to a workflow's state (completing a step, failing one, recovering one, a manual retry) first locks that workflow's row. Without it, the last two steps finishing at the same moment could each see the other still running, and neither would complete the workflow.

### 2.3 Leases and fencing handle crashed and partitioned workers

A claim leases the step to its worker for 10 s (`lease_expires_at`, set on the database clock). A lease-keeper thread in each worker renews all its running steps every 3 s, in one statement, and on the same tick recovers expired leases of any worker.

- **Recovery:** a step whose lease has expired is taken over by whichever worker gets there first. The lost attempt is recorded as `ABANDONED` and treated as a retryable failure: retried after its backoff, or failing the workflow when out of retries.
- **Fencing:** every claim increments the step's attempt counter, and every report (complete, fail, renew) must match the step's current worker *and* attempt. A worker that comes back after its step was recovered can't overwrite the newer attempt; its report is rejected and changes nothing.
- **Self-fencing:** a worker that can't renew in time (it can't reach the database) stops the step itself: it interrupts the handler and drops the result, before the lease would expire. It measures this on its own monotonic clock, conservatively from before it sent the last successful renewal.
- **Late reports:** a report that arrives after the lease expired but before anyone recovered the step is accepted. Nobody else has the step, and the work isn't wasted.

**Why leases:** they work for any kind of failure (crash, freeze, partition) and need nothing beyond the database. The cost is a wait: a crashed worker's step is recovered 10 s after its last renewal, at the next 3 s recovery tick, and then retried after its backoff. Shorter leases recover faster but risk taking over from a worker that was only paused.

### 2.4 Retries: per-step policy, exponential backoff, and errors that skip retries

Each step has `maxRetries`, `initialBackoffMs`, `maxBackoffMs` and `multiplier` (defaults 3, 1 s, 30 s, ×2). The delay after failed attempt *n* is `initialBackoff × multiplier^(n−1)`, capped at `maxBackoff`: 1 s, 2 s, 4 s, … 30 s. A retry is stored as `RETRYING` with `next_run_at` on the database clock, so it survives restarts and any worker can pick it up.

Handlers say whether a failure is worth retrying, by throwing `RetryableStepException` or `NonRetryableStepException`. Invalid input and an output that is too large or not JSON fail at once: they would fail the same way every time. Any other exception is treated as retryable, since retries are bounded anyway.

Two counters per step: `attempts` over its whole life (the fencing token, and the attempt number in history) and `round_attempts` since the workflow was last started, which is what `maxRetries` limits. A manual retry resets the second, not the first.

### 2.5 Definitions, validation and data passing

A workflow is a `name` and a list of `steps`, each with a UUID `id`, a `type`, an `input` object, `dependsOn` ids and an optional `retry` block. `DefinitionValidator` checks everything at submit time and reports every problem at once, with its path: ids, known types, each type's own input rules, existing dependencies, no self-dependency, no cycles (each cycle named step by step), retry ranges and size limits. The submitted definition is stored as is, and its steps are expanded into rows.

Each step receives the outputs of the steps it depends on, and nothing else. Data flow is explicit and bounded (inputs and outputs are capped at 64 KiB).

### 2.6 Dropwizard, Jdbi and Liquibase

Dropwizard provides the HTTP server (Jersey, Jackson, Jetty), YAML configuration with environment-variable overrides, health checks, metrics, command-line commands and test support. Jdbi keeps the SQL explicit: the statements that claim, lease and fence are the heart of the system and are readable as written, not generated by an ORM. Liquibase applies the schema through a `db migrate` command, run once by a one-shot container.

**Why:** the stack I know best, which mattered under the time limit, with little hidden behaviour. The status values are enforced twice: as Java enums and as `CHECK` constraints in the database.

### 2.7 One image, three roles

The same jar runs as `server` (API and browser client), `worker` or `db migrate`. Compose starts `db` → `migrate` → `api` and `worker`, and the number of workers is set only by Compose (`--scale worker=N`). The image is built from source by a multi-stage `Dockerfile`, so a fresh clone needs only Docker.

### 2.8 The browser client

A single page of plain HTML, CSS and JavaScript, served by the API process at `/` (same origin, no CORS), with the API under `/api/v1`. It submits sample or hand-written workflows and shows them running: steps, a timeline of every attempt, history, and retry. No framework and no build step, so there is nothing to install; user-provided values are only ever inserted as text.

## 3. Alternatives considered

| Question | Chosen | Also considered | Why not |
|---|---|---|---|
| How work reaches workers | PostgreSQL rows with `SKIP LOCKED` | A message broker (RabbitMQ, SQS) next to the database | Two systems that can disagree after a crash; needs an outbox or reconciliation. Better throughput, which this scale doesn't need. |
| | | AWS-native: DynamoDB conditional writes plus SQS, on LocalStack | Multi-item consistency is harder than SQL transactions; LocalStack adds setup friction. |
| | | An existing engine (Temporal, Camunda, Step Functions) | Hides exactly the problems the exercise is about. |
| Who schedules | Leaderless workers | A single coordinator | A single point of failure. |
| | | Coordinators with leader election | Leader election is its own hard problem; most code. |
| Detecting dead workers | Leases with fencing | Session-scoped locks (released when the connection dies) | A half-open connection can keep the lock; doesn't stop a zombie worker writing later. |
| | | ZooKeeper or etcd sessions | Another distributed system to run, and still needs fencing. |
| Delivery guarantee | At least once, one recorded result | At most once | Loses work when a worker crashes. |
| | | Exactly once | Needs every downstream system to cooperate; impossible for generic steps. |
| Backoff | Exponential with a cap | Fixed delay | Hammers a struggling dependency. |
| | | Exponential with jitter | Better against synchronized retries, but non-deterministic; future work. |
| Definitions | Inline JSON per submission | Registered, versioned definitions | Extra endpoints and lifecycle; stored snapshots keep it possible later. |
| | | Workflows in code (a Java DSL) | Needs a deploy to change a workflow. |
| Data between steps | Outputs of direct dependencies | A shared workflow context | Concurrent writers conflict; implicit data flow. |
| Framework | Dropwizard + Jdbi | Spring Boot | Heavier; auto-configuration hides the interesting parts. |
| | | Plain Java, Javalin, Micronaut | More wiring by hand, or less familiar. |
| Topology | One image, three commands | One image per role | More build configuration for no gain at this size. |
| | | One process doing everything | Can't scale or kill API and workers separately. |
| Client | Plain HTML/JS served by the API | A framework (React) with a build step | A Node toolchain for one page. |

## 4. Tradeoffs

**Optimized for:**
- **Correctness under concurrency and failure.** Every state change is one transaction, serialized per workflow, fenced by attempt, and covered by tests against a real PostgreSQL, including concurrent claims, completions, recoveries and retries.
- **Few moving parts.** One database, one image, no broker, no coordinator, no extra services to keep healthy.
- **Explainability.** Plain SQL, explicit wiring, a decision log, and a history row for every attempt.

**Sacrificed:**
- **Throughput and latency.** Workers poll every 500 ms instead of being notified, so a step can wait up to that long to start, and idle workers still query the database. A broker would push work instead.
- **Database load as the ceiling.** All coordination goes through one PostgreSQL. That is the scaling limit (section 7).
- **Exactly-once.** A step can run twice (crash after doing the work, or a worker frozen past its lease); only one result is recorded. Handlers must be idempotent.
- **Recovery speed.** A crashed worker's step waits for its lease to expire (10 s).
- **Availability during a database outage.** See the next section.
- **Features**, deliberately: no cancel, no step timeouts, no idempotent submission, no versioning, no authentication (section 9).

## 5. Consistency and CAP

The system is **CP**: it gives up availability rather than consistency. There is one PostgreSQL primary, and it is the only source of truth: every claim, report and transition is a transaction against it.

- **When the database can't be reached,** nothing changes state. The API answers `503 Service Unavailable` with `Retry-After` rather than accepting work it can't record; workers stop claiming and back off. No process keeps its own copy of the state that could diverge, so there is nothing to reconcile afterwards.
- **When a worker is cut off,** it can't renew its leases, so it stops its steps before the leases expire, and the rest of the system (still connected to the database) recovers them. The side that can reach the database keeps working; the side that can't stops.
- **What is not guaranteed** is exactly-once execution: a worker frozen (for example, a long GC pause) past its lease may still be running its step when another worker starts it again. Fencing guarantees only one of them records a result.
- **Clocks:** lease expiry and backoff are measured on the database's clock, so workers' clocks don't need to agree. Workers use their own clock only to stop early, which is the safe direction.

Making the database highly available (a replica with failover, or a managed service) would keep this model: a synchronous replica keeps it CP; an asynchronous one could lose the last committed transactions on failover.

## 6. Failure modes

| Failure | What happens | Recovery |
|---|---|---|
| **Two workers want the same step** | `SKIP LOCKED`: one claims it, the other takes the next ready step. | Nothing to recover. |
| **Worker crashes mid-step** | Its step stays `RUNNING`; its lease stops being renewed. | 10 s after the last renewal any worker recovers it: `ABANDONED` attempt, then a retry after backoff (or the workflow fails, if out of retries). Shown by `scripts/crash-demo.sh`. |
| **Worker cut off from the database** | Renewals fail. About 9 s after its last successful renewal the worker interrupts the step and drops its result. Claims back off every 5 s. | Other workers recover the step once the lease expires. When the connection returns, the worker resumes claiming; any late report it still sends is rejected. |
| **Worker frozen** (GC pause, VM suspended) longer than its lease | Its step is recovered and run again elsewhere. | When it wakes, its next renewal says the lease is lost, so it stops the step; its report, if any, is rejected. The step may have run twice (assumption 1). |
| **Report fails** (database blip at the wrong moment) | The worker retries the report 3 times (200 ms, 400 ms). | If all fail, it gives up and stops renewing; the lease expires and the step is recovered. |
| **Stale or duplicate report** | Rejected: it doesn't match the step's current worker and attempt. Changes nothing, including history. | — |
| **Two last steps finish at the same moment** | Both lock the workflow row in turn; the second sees all steps complete and completes the workflow. | — |
| **Step fails** | Retryable: `RETRYING` with backoff. Not retryable, or out of retries: the step and the workflow fail. Running siblings finish. | Manual retry: `POST …/retry`. |
| **Step can never succeed** (bad input discovered at run time, output too large) | Fails at once without using its retries. | Fix and resubmit. |
| **Step crashes every worker that runs it** | Each loss counts as an attempt. | The workflow fails when the budget is used up, instead of looping forever. |
| **Graceful shutdown** (`docker compose stop worker`) | Stops claiming; running steps get 8 s to finish and report. | Steps still running are interrupted and left `RUNNING`; their leases expire and they are recovered. |
| **API process dies** | Submissions and queries fail while it's down. Workers are unaffected. | Restart it, or run several: it holds no state. |
| **Database down** | API: `503` with `Retry-After`. Workers: claims back off; running steps are dropped once renewals have failed for ~9 s. | When the database returns, expired leases are recovered and retried. Each step dropped this way used one attempt (assumption 2). |
| **Whole system restarts** | All state is in PostgreSQL on a volume. | Pending retries run when due; steps that were running are recovered through their expired leases. |
| **Two manual retries at once** | Both lock the workflow; the first moves it to `RUNNING`, the second gets `409`. | — |
| **Schema migration runs twice** | Liquibase records applied changes and takes a lock. | The second run applies nothing. |

## 7. Scalability

### Current limits

| Limit | Value | Notes |
|---|---|---|
| Steps per workflow | 100 | `limits.maxStepsPerWorkflow` |
| Input and output per step | 64 KiB | `limits.maxPayloadSize`; stored as `jsonb` |
| `maxRetries` | up to 20 | `limits.maxRetriesCeiling` |
| Steps running at once | workers × 4 | `WORKER_CONCURRENCY` per worker |
| Database connections | (workers + API processes) × 10 | `DB_POOL_SIZE`; PostgreSQL allows 100 by default |
| Idle polling | 2 queries/s per worker loop | 4 loops per worker poll independently every 500 ms |
| Lease traffic | 2 statements every 3 s per worker | one renewal (all its steps) and one recovery check |

Nothing has been benchmarked yet. What grows with load:
- **Polling:** idle workers cost queries even with nothing to do, in proportion to `workers × concurrency`.
- **The claim query:** indexed on `(status, next_run_at)`, it scans ready steps and checks their dependencies, so it grows with the backlog of ready work, not with total history.
- **History:** every attempt adds a row, forever. It needs a retention policy before long-running use.

### Going further

In the order I'd take them:
1. **Fewer, cheaper queries:** adaptive polling (back off while idle), or PostgreSQL `LISTEN/NOTIFY` to wake workers when work appears; claim several steps per query.
2. **Connections:** PgBouncer in front of PostgreSQL, so many workers share few connections.
3. **Reads off the primary:** the API's reads (status, lists, history) can go to a read replica.
4. **Retention:** archive or delete finished workflows' history after a period.
5. **Partitioning:** split workflows across several databases (or table partitions) by workflow id. All of a workflow's coordination is local to its rows, so workflows partition cleanly.
6. **A broker for delivery:** keep PostgreSQL as the source of truth, but publish ready steps to SQS or Kafka behind the `WorkSource` interface, with an outbox table to keep the two consistent.

The API is stateless and scales horizontally behind a load balancer.

## 8. Operations

- **Health:** each API process reports on its admin port (`/healthcheck`, including a database check); Compose uses it. Dropwizard also serves JVM, HTTP and connection-pool metrics on the admin port (`/metrics`). Workers have no HTTP endpoint, so no health check yet.
- **Logs:** workers log every step they run and its outcome (workflow id, step id, type, attempt), failures with their stack traces, lost leases, and how many steps they recovered. Each worker logs its id at startup, and Compose prefixes every line with the container name. Database errors behind a `500` are logged with an error id that the response also carries. The execution history is the more reliable record of which worker ran what.
- **Debugging:** the execution history (API, browser timeline, or the `step_executions` table) shows every attempt: which worker, when, how it ended and why. The database is published on `localhost:15432` for direct queries.
- **Configuration:** one `config.yml`, every deployment-specific value overridable by environment variables, validated at startup (for example, the renewal interval must be at most half the lease).
- **Deployment:** the same image everywhere. In production, PostgreSQL would be a managed service, `db migrate` a one-shot job in the release pipeline, and the API and workers separate deployments scaled independently, with credentials from a secret store.

## 9. Scope: what is built, and what isn't yet

All the brief's core requirements are implemented and tested: DAG workflows with sequential and parallel steps, persistent state, workflow and step statuses, execution history, multiple workers, crash and partition handling, retries with exponential backoff, manual retry, the API, Docker Compose and samples. The admin UI stretch goal is covered by the browser client.

Built and tested, but not yet demonstrated end to end:
- **Several worker processes at once.** Everything is designed for it, and concurrent claims, completions, recoveries and retries are tested with many threads against one database, and `--scale worker=N` works. But there is no automated test with several worker processes running whole workflows side by side.
- **Network partitions.** Self-fencing is tested with a simulated database that stops answering renewals, and recovery with a real dead worker. There is no `docker network disconnect` demo yet.

Deliberately left out, to keep the core solid: cancel (optional in the brief), step timeouts, idempotent submission, a cap on total request size, retry jitter, worker health checks, history retention, drawing the dependency graph, versioning, compensation, conditional steps, scheduling and authentication.

## 10. Future improvements

In priority order:

1. **Prove multi-worker behaviour.** Tests with several worker processes, and scripted demos: kill one of three workers, disconnect one from the network (`docker network disconnect`).
2. **Observability.** Application metrics (claims, attempts by outcome, lease losses, recoveries, queue depth, step latency), a worker health endpoint, structured logs. These are what you'd watch in production.
3. **Idempotent submission.** An idempotency key, so a client retrying a timed-out submission doesn't create a duplicate workflow; plus a cap on request size.
4. **Cancel and step timeouts.** Cancel a running workflow; fail a step that runs too long even while its worker is alive.
5. **Less polling.** Adaptive polling or `LISTEN/NOTIFY`, and retry jitter.
6. **History retention.** Archive or delete old executions.
7. **A dependency graph** in the browser client.
8. **Stretch goals:** versioned definitions, compensation steps, conditional steps, scheduled workflows, authentication.
