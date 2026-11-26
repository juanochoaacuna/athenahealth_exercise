# Plan: Distributed Workflow Engine

Status: **draft v3**. Each decision is marked **Decided** or **Proposed**. Decided items were agreed in review (see the decision log in section 10.2). Proposed items are still open for revision as the work progresses.

## 1. Problem statement

Build a distributed workflow engine in Java that runs multi-step workflows defined as directed acyclic graphs (DAGs).

- A workflow is a set of steps. Each step has an id, a type (the action it performs), input parameters, the steps it depends on, and a retry configuration.
- Steps run in sequence or in parallel, depending on their dependencies.
- State persists across restarts.
  - Workflows move through `PENDING → RUNNING → COMPLETED | FAILED`.
  - Steps move through `PENDING → RUNNING → COMPLETED | FAILED | RETRYING`.
  - Each step keeps its execution history: attempts, timestamps and errors.
- Several worker nodes execute steps concurrently. The system has to stay correct when:
  - workers compete for the same step;
  - a worker crashes mid-execution;
  - the network partitions.
- Failed steps retry, with a configurable maximum number of attempts and backoff. A step that exhausts its retries fails the workflow, and a failed workflow can be retried manually.
- An API lets users submit, query, list and retry workflows (cancel is optional).
- The whole system runs locally with `docker compose up`, built with Maven, and ships with sample workflows that demonstrate every capability.

Source: [`Take Home Distributed Systems Exercise - athenahealth.pdf`](./Take%20Home%20Distributed%20Systems%20Exercise%20-%20athenahealth.pdf).

## 2. Assumptions

Where the brief is ambiguous, this is how we read it. Each assumption is revisited if it proves wrong.

1. **At-least-once execution.** A step may run more than once (for example, a worker crashes after doing the work but before reporting it). Only one result is ever recorded. Step handlers are expected to be safe to repeat (idempotent).
2. **A worker that disappears counts as a failed attempt.** Lost workers use up the step's retry budget, so a step that crashes every worker that runs it cannot retry forever.
3. **"Maximum retry attempts" means retries after the first attempt.** `maxRetries = 2` means up to 3 attempts.
4. **Only `FAILED` workflows can be retried, and a retry reruns only what didn't finish.** *(Decided.)*
   - Retrying a workflow in any other state, or retrying a single step, is rejected.
   - Failed steps get a fresh retry budget. Completed steps are not rerun.
   - Steps downstream of the failure never ran, so they run normally.
   - Attempt history is kept across retries.
5. **Fail fast on step failure, but let running steps finish.** *(Decided.)* When a step exhausts its retries, the workflow is marked `FAILED` and no new steps start. Steps already running are not cancelled: they finish, and their results are recorded, but they don't change the workflow's status.
6. **"Network partition" means a worker cut off from the state store.** The state store is treated as the single source of truth. Its own high availability is out of scope: it runs as a single node locally.
7. **Workflows are submitted as full definitions.** There is no workflow registry or versioning in the first version.
8. **Step outputs flow downstream.** A step can read the outputs of the steps it depends on (needed for steps like "aggregate results").
9. **Step types are built in.** Steps are not arbitrary user code. The engine ships a fixed set of demo step types (for example: echo, sleep, deliberately flaky, aggregate), and new types are added in code.
10. **One trust domain.** No authentication or multi-tenancy.

## 3. Key decisions

### 3.1 Coordination model: how work reaches workers

| Alternative | Pros | Cons |
|---|---|---|
| **A. Database as the queue**: workers poll the state store and claim ready steps with row-level locks | One system to run and reason about. A state change and its claim happen in the same transaction, so state and queue never disagree. Easy to inspect: the queue is just a query. | Polling adds latency and idle load. The database becomes the throughput ceiling. |
| **B. Database for state plus a message broker** (e.g. RabbitMQ, SQS) to deliver work | Push delivery with low latency. A familiar pattern. The broker absorbs load spikes. | The database and the queue can disagree (state committed but message lost, or the reverse). Fixing that needs an outbox or reconciliation, which brings back coordination through the database. Another component to run and fail. |
| **C. AWS-native**: DynamoDB conditional writes for claims and leases, plus SQS, running on LocalStack | Matches the brief's recommended stack. Scales horizontally. | LocalStack adds friction to local setup. Multi-item consistency is harder than in SQL transactions. The same database/queue disagreement problem as B. |
| **D. Build on an existing engine** (Temporal, Camunda, Step Functions) | Production-grade from day one. | Hides the problems the exercise is meant to evaluate. |

**Decided: A, using PostgreSQL**, behind an abstraction.
- Correctness is easiest to show when state and coordination live in one transactional store.
- Workers obtain work only through a Java interface (working name `WorkSource`: claim, renew, complete, fail). The PostgreSQL implementation is the only one built now.
- A future implementation could deliver work through a queue or broker (B or C) without changing the worker logic.
- The scaling ceiling and the path beyond it (push notifications from the database, partitioning, or moving to B) are documented rather than built.

### 3.2 Scheduling: who decides what runs next

| Alternative | Pros | Cons |
|---|---|---|
| **A. Leaderless**: every worker looks for steps whose dependencies are all complete and claims one | No single point of failure and no leader election. Fewer components. | Every poll evaluates dependencies, so the query is heavier. Scheduling logic is spread across workers. |
| **B. Single coordinator**: one process advances the DAG and marks steps ready; workers only execute | Clear separation of roles. Workers stay simple. Matches the brief's "API/coordinator" wording. | The coordinator is a single point of failure, so it needs leader election or a failover story. Adds a hop of latency between steps. |
| **C. Coordinator with leader election** among several instances | Keeps B's clarity without the single point of failure. | Leader election is a distributed systems problem of its own, with risks like two leaders after a partition. The most code of the three. |

**Decided: A.**
- Workers pick up work independently. PostgreSQL row locks (claims that skip rows already locked by another worker) are the only coordination mechanism.
- Advancing the DAG is a by-product of finishing a step: in the same transaction that records the result, the worker updates the workflow's status.
- The API stays stateless.
- DESIGN.md will explain how this covers the brief's "API/coordinator" wording: the coordinator role is spread across the workers.

### 3.3 Delivery guarantee

| Alternative | Pros | Cons |
|---|---|---|
| **A. At-most-once**: never retry after an ambiguous failure | No duplicate side effects. | Loses work when a worker crashes, which defeats the purpose of a workflow engine. |
| **B. At-least-once execution, with a fencing token so only one result is recorded** | Achievable. Robust to crashes and partitions. Honest about what can and can't be guaranteed. | Handlers must be idempotent, or tolerate running twice. |
| **C. Exactly-once effects**: at-least-once execution plus an idempotency key passed to handlers, or transactional side effects | Strongest guarantee for the user. | Needs cooperation from every downstream system. Out of reach for generic step types. |

**Proposed: B**, and each handler gets a unique attempt id so it *can* deduplicate its own effects. That is a step toward C without promising it.

### 3.4 Detecting crashed and partitioned workers

| Alternative | Pros | Cons |
|---|---|---|
| **A. Time-based leases with heartbeats**: a claimed step carries an owner and an expiry, and the worker renews it periodically | Simple and widely understood. Works on any store. Expiry happens in the data itself. | Lease length is a trade-off: a short lease recovers faster but risks false takeovers during pauses. Relies on clocks, so expiry is measured on the store's clock. |
| **B. Session-scoped locks** that are released when the worker's connection dies | No clock involved. Fast detection of a clean disconnect. | Tied to one store's features. A half-open connection or partition can keep the lock alive. Doesn't stop a "zombie" worker from writing later. |
| **C. External membership service** (ZooKeeper or etcd sessions) | Battle-tested failure detection. | Another distributed system to run. Still needs fencing. |

**Proposed: A, plus fencing.**
- Every claim increments an attempt counter, and that counter is the fencing token. Results are accepted only from the current lease holder with the current token.
- A worker that can't renew its lease within the lease window stops the step and discards the result.
- Expired leases are reclaimed by whichever worker notices first.

**Decided: lease defaults.** The lease lasts 10 s and is renewed every ~3 s, so a crashed worker's step is recovered in about 10 s in the demo. Both values are set in the application configuration (tests use much shorter ones).

### 3.5 Retry and backoff

| Alternative | Pros | Cons |
|---|---|---|
| **A. Fixed delay** | Simplest to reason about. | Hammers a struggling dependency. |
| **B. Exponential backoff with a cap** | The recommended standard. Gives failing dependencies room to recover. | Many clients retrying in sync can still produce bursts. |
| **C. Exponential backoff with jitter** | Spreads retries apart, avoiding thundering herds. | Non-deterministic, which makes tests and demos slightly harder. |

**Decided: B**, configured per step (`maxRetries`, `initialBackoff`, `maxBackoff`, `multiplier`) with defaults. The delay after failed attempt n is `initialBackoff × multiplier^(n−1)`, capped at `maxBackoff`. Retry times are stored in the state store, on the database clock, so a pending retry survives restarts. Jitter is listed as a future improvement.

### 3.6 Workflow definition model

| Alternative | Pros | Cons |
|---|---|---|
| **A. Inline**: each submission carries the full DAG as JSON | Simplest. Each instance is self-describing. | Repeats the definition on every submission. No versioning. |
| **B. Registered definitions**: register a definition (name plus version) once, then start instances by reference | Enables versioning, a stretch goal. Smaller submissions. | Extra endpoints and lifecycle (update, deprecate). |
| **C. Code-defined workflows** (a Java DSL) | Type-safe, with full language power. | Needs a deploy to change a workflow. Harder to submit over the API. |

**Decided: A.** A snapshot of the definition is stored with each instance, which keeps B open later.

The format:
- A definition is a `name` (required, not unique) and a list of `steps`.
- Each step has a UUID `id`, a `type`, any JSON object as `input`, `dependsOn` ids, and an optional `retry` block. Fields left out of the `retry` block take their defaults.
- Unknown JSON fields are ignored.

Definitions are immutable records, checked at submit time by a `DefinitionValidator` class that reports every problem at once:
- ids are UUIDs and unique;
- types come from a hard-coded `StepType` enum;
- every dependency exists, and no step depends on itself (with its own clear error);
- there are no cycles, and each cycle is named step by step;
- the limits in 5.1 are respected.

A dependency listed twice is only a warning. Disconnected graphs are allowed. Empty workflows are rejected.

### 3.7 Data passing between steps

| Alternative | Pros | Cons |
|---|---|---|
| **A. None**: steps only signal completion | Simplest. | Can't express "aggregate results". |
| **B. Each step sees the outputs of the steps it directly depends on** | Covers the brief's example. Explicit and bounded. | Outputs are stored in the state store, so they must stay small. |
| **C. A shared workflow-level context every step reads and writes** | Flexible. | Concurrent writers can conflict. Data flow is implicit and harder to debug. |

**Proposed: B.**

### 3.8 Application framework

| Alternative | Pros | Cons |
|---|---|---|
| **A. Plain Java** (built-in HTTP server, plain DB access, a JSON library) | Minimal footprint. The distributed logic is fully visible. Fast startup. | More boilerplate for HTTP routing and wiring. Less familiar to some reviewers. |
| **B. Lightweight framework** (Javalin, Micronaut) | Clean routing with little magic. Small. | One more library to learn and keep updated. |
| **C. Spring Boot** | Industry standard, with a rich ecosystem (validation, actuator metrics, data access). Familiar to reviewers. | Heavy. Annotations and auto-configuration can hide the interesting parts. Slower startup. |
| **D. Dropwizard** (Jersey, Jackson, Jetty, Metrics; Jdbi 3 for database access) | Strong existing familiarity, which matters under the time limit. Little magic: explicit wiring keeps the distributed logic visible. Built in: YAML configuration, health checks, metrics, admin endpoints, CLI commands (e.g. a schema migration command), and test support. Jdbi gives plain SQL with clean mapping. | Smaller community than Spring Boot. Somewhat heavier than plain Java. |

**Decided: D, Dropwizard with Jdbi 3.**
- It is the stack we know best, and under the time limit that outweighs the alternatives.
- Its built-in configuration, health checks and metrics also cover operational requirements (5.1, 5.4) and part of the observability stretch goal at little cost.
- Jdbi keeps the SQL that does the locking and leasing explicit and reviewable, rather than hidden behind an ORM.

### 3.9 Deployment topology

| Alternative | Pros | Cons |
|---|---|---|
| **A. One artifact, two run modes** (`api`, `worker`), scaled independently | One build and one image. Roles stay cleanly separated. Workers scale with `--scale`. | Both roles carry the full set of dependencies. |
| **B. Separate artifacts** per role | Smaller, purpose-built images. | More build configuration for little gain at this size. |
| **C. A single process doing both** | Simplest to run. | Can't scale or kill API and workers independently, which weakens the distribution demo. |

**Proposed: A.** With Dropwizard this maps naturally to one application with three commands: one runs the API server, one runs a worker, and one runs the schema migration (see 4.6).

## 4. Architecture sketch

### 4.1 Components

```mermaid
flowchart LR
    client([Client: curl, browser client, scripts])

    subgraph engine[Workflow engine]
        api[API service<br/>stateless]
        w1[Worker 1]
        w2[Worker 2]
        wn[Worker N]
    end

    store[(PostgreSQL<br/>workflows · steps · executions)]

    client -- submit / query / retry --> api
    api -- write definitions, read state --> store
    w1 -- claim · heartbeat · report --> store
    w2 -- claim · heartbeat · report --> store
    wn -- claim · heartbeat · report --> store
```

- The API never talks to workers. Everything flows through the state store.
- Workers are interchangeable and leaderless. Any worker can:
  - claim any ready step;
  - reclaim a step whose lease has expired.

### 4.2 Data model

The target model. Tables and columns arrive with the commit that first needs them (commit 3 creates `WORKFLOW`, `STEP` without the attempt/lease/output columns, and `STEP_DEPENDENCY`).

```mermaid
erDiagram
    WORKFLOW ||--|{ STEP : contains
    STEP ||--o{ STEP_EXECUTION : "attempted as"
    STEP ||--o{ STEP_DEPENDENCY : "depends on"
    STEP ||--o{ STEP_DEPENDENCY : "is depended on by"

    WORKFLOW {
        id id
        string name
        enum status
        document definition "snapshot as submitted"
        string error
        timestamp created_at
        timestamp started_at
        timestamp completed_at
    }
    STEP {
        id workflow_id
        string step_id
        string type
        document input
        int max_retries
        long initial_backoff_ms
        long max_backoff_ms
        double backoff_multiplier
        enum status
        int attempts "lifetime count, doubles as fencing token"
        int round_attempts "reset on manual retry"
        timestamp next_run_at "when it may next run"
        string worker_id "current claim's worker, the lease owner"
        timestamp lease_expires_at
        document output
        string error "latest attempt's error"
    }
    STEP_DEPENDENCY {
        id workflow_id
        id step_id
        id depends_on_step_id
    }
    STEP_EXECUTION {
        id workflow_id
        string step_id
        int attempt
        string worker_id
        enum status
        timestamp started_at
        timestamp finished_at
        string error
        bool retryable
    }
```

### 4.3 Workflow state machine

```mermaid
stateDiagram-v2
    [*] --> PENDING: submitted
    PENDING --> RUNNING: first step claimed
    RUNNING --> COMPLETED: all steps completed
    RUNNING --> FAILED: a step exhausted its retries
    FAILED --> RUNNING: manual retry
    COMPLETED --> [*]
```

### 4.4 Step state machine

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> RUNNING: claimed (all dependencies completed)
    RUNNING --> COMPLETED: success reported by lease holder
    RUNNING --> RETRYING: failure or lease expired, budget left
    RUNNING --> FAILED: failure or lease expired, budget exhausted
    RETRYING --> RUNNING: backoff elapsed, claimed
    FAILED --> PENDING: manual workflow retry
    COMPLETED --> [*]
```

### 4.5 Claim, heartbeat and fencing (happy path and takeover)

```mermaid
sequenceDiagram
    participant W1 as Worker 1
    participant S as State store
    participant W2 as Worker 2

    W1->>S: claim ready step (attempt = 1, lease until t+L)
    loop every L/3
        W1->>S: renew lease (owner = W1, attempt = 1)
    end
    Note over W1: crash or partition, renewals stop
    Note over S: lease expires
    W2->>S: reclaim: record attempt 1 as failed, schedule retry
    W2->>S: claim step (attempt = 2)
    W2->>S: report success (owner = W2, attempt = 2) ✔
    W1-->>S: late report (owner = W1, attempt = 1) ✘ rejected by fencing
```

### 4.6 Local deployment (`docker compose up`)

**Decided.** A plain `docker compose up` starts these containers:

| Service | Containers | What it does | Lifetime |
|---|---|---|---|
| `db` | 1 | PostgreSQL, image pinned to `postgres:19.0` (never `latest`). Data lives on a named volume, so it survives `down` and `up`. Its port is published to the host as `localhost:15432`, so reviewers can inspect state with any SQL client. | Long-running, with a health check |
| `migrate` | 1 | Runs the schema migration once, then exits. Nothing else does schema setup. | One-shot |
| `api` | 1 | Stateless HTTP API on `localhost:8080/api/v1`, and the browser client at `localhost:8080/`; admin port (`/healthcheck`) on `localhost:8081`. | Long-running, with a health check |
| `worker` | 1 by default | Claims, runs and reports steps. Worker id is the container hostname plus a random suffix. | Long-running, drains gracefully on stop |

That makes 4 containers, one of which exits after the migration.

- **Startup order:** `db` healthy → `migrate` completes successfully → `api` and `worker` start.
- **Worker count:** set only by Compose. Milestone 0 runs a single worker. Multiple workers (`docker compose up --scale worker=N`) come with the later milestones.
- **One image:** a multi-stage `Dockerfile` builds the jar from source (tests skipped; they need Docker themselves) and runs it on a JRE as a non-root user. `migrate`, `api` and `worker` run that same image with different commands; `migrate` builds it.
- **Samples and demos:** sample workflows live in `samples/` and are submitted with `curl`. `scripts/crash-demo.sh` kills the worker mid-step and shows the recovery. The browser client at `localhost:8080/` (M0 commit 12) replaces the previously planned `demo` profile.
- **No automatic restarts** in M0, so the crash demo controls when the worker comes back. Workers have no health check yet (they serve no HTTP); see 5.4.

Failure scenarios map to compose commands, to be scripted as the milestones land:

| Scenario | Command | Milestone |
|---|---|---|
| Worker crash mid-step, then restart | `docker compose kill worker`, then `docker compose up worker` | M0 |
| Graceful shutdown | `docker compose stop worker` | M0 |
| Full restart | `docker compose down` then `up`, keeping the volume | M0 |
| Scale out | `docker compose up --scale worker=N` | Subsequent |
| One of several workers crashes mid-step | `docker compose kill` on one worker replica | Subsequent |
| Network partition | `docker network disconnect` on a worker container | Subsequent |

## 5. Scalability and reliability

### 5.1 Configurable limits

Every resource the system consumes has an explicit, configurable limit. Limits live in the Dropwizard YAML configuration and can be overridden by environment variables. Defaults are starting points, to be tuned once we can measure.

| Setting | What it bounds | Default |
|---|---|---|
| `DB_POOL_SIZE` (`database.maxSize`) | Database connections per process | 10 |
| `limits.maxStepsPerWorkflow` | Size of a submitted DAG | 100 |
| `limits.maxPayloadSize` | Size of a step's input (and later its output), as serialized JSON | 64 KiB |
| `limits.maxRetriesCeiling` | Upper bound on any step's `maxRetries` | 20 |
| `limits.maxSleep` | Longest a `sleep` step may wait | 1 minute |
| `worker.concurrency` | Steps one worker runs at once (env `WORKER_CONCURRENCY`). This also lets a single worker run independent branches in parallel. | 4 |
| `worker.pollInterval` / `worker.errorBackoff` | Idle wait / wait after a database error | 500 ms / 5 s |
| `worker.shutdownGracePeriod` | Time running steps get to finish on shutdown | 8 s |
| `worker.leaseDuration` / `worker.renewInterval` | How long a claim reserves a step unless renewed / how often leases are renewed and expired ones recovered (at most half the lease) | 10 s / 3 s |

### 5.2 Number of workers

**Decided: the number of workers is a deployment concern.** It is set only by Compose (`replicas`, or `docker compose up --scale worker=N`), and the system doesn't enforce a limit of its own.

The operator keeps the following in mind when scaling, since every worker costs the database resources even when idle:
- **Connections.** Total connections ≈ `(workers + API processes) × DB_POOL_SIZE`, and must stay under the database's connection limit.
- **Query load.** Claim queries grow with workers × poll rate.
- **Lock contention.** More workers competing for the same few ready steps add contention without adding throughput.

`workers × WORKER_CONCURRENCY` is the most steps that can run at once.

### 5.3 Scaling further

- **Claim cost.** The claim query is indexed on step status and next-run time, so its cost grows with the number of ready steps, not with total history.
- **Polling.** Adaptive polling keeps idle load low. The next step is push notifications from the store, so idle workers wake on new work instead of polling.
- **Data growth.** Size limits keep rows small. Execution history needs a retention or archiving policy once volume grows.
- **API.** The API is stateless and scales horizontally behind a load balancer.
- **Beyond one store.** Partition workflows across several stores by workflow id (a workflow never spans partitions), or move work delivery to a broker (3.1 B) once the store is the bottleneck.

### 5.4 Reliability

- **No single point of failure apart from the store.** Any API or worker process can be killed at any time without losing acknowledged work. A submission is acknowledged only after it is committed.
- **Store unavailable.**
  - Workers back off and retry, and their in-flight steps self-fence (section 3.4).
  - The API returns a clear "unavailable" error instead of hanging.
  - Nothing is lost, and work resumes when the store returns.
- **Graceful shutdown.** On shutdown a worker stops claiming, finishes in-flight steps within a grace period, and then interrupts the rest, leaving them `RUNNING`. Their leases are no longer renewed, so they expire and the work is retried (at-least-once), exactly as if the worker had been killed.
- **Health checks.** The API reports health on its admin port (`/healthcheck`, including the database), and Compose uses it. Workers serve no HTTP, so they have no health check yet; adding one is left for a later milestone.
- **Startup in any order.** Processes wait for the store to become available. Schema setup happens once, in the migration operation, and is idempotent.
- **Everything bounded inside a process.** Retries, backoff, payloads, DAG size, per-worker concurrency and connections all have caps. No unbounded in-memory queues. (The number of workers is bounded by deployment, see 5.2.)
- **Store high availability** is out of scope (assumption 6). The path is a replicated store with automatic failover. Leases survive a failover if the lease is longer than the failover time.

## 6. Milestones

Commits go straight to `main`. Each commit is a small, self-contained feature **with its own unit tests**, and leaves the build green. Within each milestone the list below is the expected commit sequence, which may split further.

### M0: The whole system, working with a single worker

Goal: every core capability works end to end with exactly one worker. Multiple workers are deliberately left to later milestones.

Expected commit sequence:
1. Maven project with a Dropwizard application skeleton: YAML configuration, logging, health check, and the `server` / `worker` / `db migrate` commands.
2. Workflow definition model and validation (unique ids, known types, existing dependencies, cycle detection, size limits from 5.1).
3. PostgreSQL schema delivered through the migration command (Liquibase XML changesets). A `WorkflowStore` interface with a Jdbi 3 implementation (`JdbiWorkflowStore`): create, find, list.
4. The `WorkSource` interface (3.1) and its PostgreSQL implementation (`JdbiWorkSource`): claim a ready step, complete it with an output, or fail it with an error. Adds step output, error, worker and timestamps, and workflow error and timestamps.
5. Built-in step types (echo, sleep, flaky, aggregate) behind a `StepHandler` interface, looked up in a `StepHandlerRegistry` that must cover every `StepType`. Each handler checks its own input, at submit time (through `DefinitionValidator`) and again before running.
6. The worker:
   - claims ready steps in dependency order;
   - runs up to `WORKER_CONCURRENCY` of them in parallel, so independent branches run in parallel even with one worker;
   - records results and workflow status.
7. Retries: per-step retry policy, exponential backoff, the `RETRYING` state with a persisted next-run time, and failing the workflow when retries run out.
8. Execution history: one record per attempt, with timestamps and error.
9. Restart recovery: claimed steps carry a renewed lease (3.4). If the worker dies mid-step, its steps are retried once their leases expire and the worker comes back.
10. API: submit, get (with steps), list, execution history, manual retry, health. Error mapping (validation, not found, conflict, store unavailable).
11. Packaging:
    - container image;
    - Compose file as described in 4.6 (`db` with a published port, a one-shot `migrate`, `api`, one `worker`);
    - sample workflows: sequential, parallel, retry, failure followed by a manual retry, and a long-running step;
    - `scripts/crash-demo.sh`: kill the worker mid-step, restart it, show the recovery.
12. Browser client, served by the API process at `/`: submit user-provided or sample workflows, list them, and watch one run (steps table, execution timeline, history, manual retry).
13. README and DESIGN.md brought up to date for M0.

**Done when** `docker compose up` on a fresh clone, with one worker:
- runs every sample workflow to its expected outcome, including the brief's A → B, C → D → E example with B and C in parallel;
- recovers a step when the worker is killed mid-step and restarted.

### Subsequent milestones (open, to be detailed after M0)

Placeholders only. Their scope and design will be revisited once M0 is done.

- **M1: Multiple workers and contention.** Scale with `docker compose up --scale worker=N`. Claiming that is safe under concurrency (two workers never get the same step). Worker identity in claims and history. Adaptive polling.
- **M2: Crashes and partitions across workers.**
  - Another worker takes over an expired lease.
  - Results are fenced (lease owner plus attempt token).
  - A worker that can't renew its lease stops the step itself.
  - Failure demos: kill one of several workers, disconnect one from the network.
- **M3: Documentation complete.** README and DESIGN.md cover everything the brief lists. Docs are also updated incrementally along the way.

## 7. Testing strategy

### Unit tests
These ship with each commit.
- Definition validation: valid DAGs, cycles, self-dependencies, unknown dependencies, duplicate ids, unknown types, invalid retry policies.
- Backoff calculation: growth, cap, edge cases.
- Step handlers: behaviour and parameter handling.
- State transition rules: the workflow and step state machines.
- Worker lease handling: renewal, loss detection, result discarding (store mocked or faked).
- API resources and error mapping, using Dropwizard's resource test support.

### Integration tests
These run against a real PostgreSQL (`postgres:19.0`) started by Testcontainers. One container is shared by the whole test run and migrated with the application's own `db migrate` command; tables are truncated before each test. They run in the same phase as unit tests, and **Docker is required**: without it the build fails rather than silently skipping them. The Docker image build skips tests.
For M0 (single worker):
- End-to-end DAG execution: sequential, parallel, diamond.
- Retry with backoff to success; exhaustion to `FAILED`; manual retry to `COMPLETED`.
- Restart recovery: a step whose lease expired (worker died mid-step) is retried when a worker comes back.
- Restart: state survives reconnecting to the store.
- HTTP API smoke test against the full running application (Dropwizard's app test support).
- Migration command: runs on an empty database, and is a no-op when run again.

For subsequent milestones (multiple workers):
- Contention: many workers, many steps, exactly one execution per step attempt.
- Crash recovery: a lease expires, another worker reclaims it, and the stale result is fenced out.

Tests that depend on timing use short leases and backoffs, and poll for outcomes rather than sleeping fixed amounts, to avoid flakiness.

## 8. Risks and mitigations

| Risk | Impact | Mitigation |
|---|---|---|
| Scope creep into stretch goals | Core requirements end up half-finished | Milestones are ordered by the core requirements. Stretch goals only after the core milestones (M0 to M3). |
| Concurrency bugs that only show under load | Duplicate execution or stuck workflows | Contention and crash integration tests from M1/M2 on. Fencing on every state-changing write. |
| Flaky timing-dependent tests | Low confidence, wasted time | Configurable short leases in tests. Poll-until-condition helpers. Deterministic crash simulation (claim without heartbeats) instead of real kills in tests. |
| Lease length tuned badly | Slow recovery, or false takeovers during pauses | Configurable. Renew at a third of the lease. Workers consider their lease lost slightly before the store does. |
| Clock skew between nodes | Leases expire early or late | All lease and backoff arithmetic uses the store's clock. Workers only use their own clock conservatively, to self-fence. |
| Local environment issues (containerised tests on WSL, image pulls) | Blocked verification | Database tests fail loudly when Docker is missing, so the gap is never silent. Verify `docker compose up` early (pulled forward if needed). |
| Polling load on the store | Scalability ceiling | Index the claim query. Poll interval is configurable. Push notifications documented as the next step. |

## 9. Out of scope (to be decided)

Not yet settled. Candidates to defer, roughly in the order we'd pick them up if time allows:

- Cancel running workflows (optional in the brief).
- Drawing the workflow's dependency graph in the browser client (e.g. a layered SVG layout, or Mermaid bundled into the jar).
- Step timeouts (partly follows from leases).
- Observability: metrics and structured logs.
- Retry jitter.
- Admin UI.
- Workflow versioning / registered definitions.
- Conditional execution.
- Compensation (rollback) logic.
- Cron-style scheduling.
- High availability of the state store.
- Authentication and multi-tenancy.
- Idempotent submission: an idempotency key, so a client retrying a timed-out `POST` can't create a duplicate workflow. *(Nice to have.)*
- A cap on total request size. Each step's input is already capped by `limits.maxPayloadSize`. *(Nice to have.)*

## 10. Open questions and decisions

### 10.1 Open

1. **Multiple workers:** scope and design of the multi-worker milestones (M1, M2), to be detailed once M0 is done.

### 10.2 Decision log

Decided in review on 2026-11-25.

| # | Question | Decision | Reflected in |
|---|---|---|---|
| 1 | How does work reach workers? | PostgreSQL as the queue: workers claim ready steps with row locks. Workers obtain work through an interface (`WorkSource`), so a queue or broker can replace it later. | 3.1, M0 |
| 2 | Coordinator or leaderless? | Leaderless. Workers pick up work independently, and database locks are the only coordination mechanism. | 3.2 |
| 3 | Framework and database access | Dropwizard, with Jdbi 3 for database access (chosen for familiarity under the time limit). | 3.8, 3.9, M0, section 7 |
| 4 | Lease defaults | 10 s lease, renewed every ~3 s. Both set in the application configuration. | 3.4, 5.1 |
| 5 | Manual retry scope | Only `FAILED` workflows can be retried, and only failed steps rerun. No retry of completed workflows or single steps. | Assumption 4 |
| 6 | Sibling steps when a branch fails | Let running steps finish. No new steps start. | Assumption 5 |
| 7 | Number of workers | Set only by Compose (replicas / `--scale`). | 5.2, 4.6 |
| 8 | Schema setup | A dedicated migration operation, run once by a one-shot `migrate` container. Other processes don't set up the schema. | 4.6, M0 |
| 9 | Scope of the first milestone | M0 makes the whole system work with a single worker. Multiple workers are left to subsequent milestones, to be detailed later. Compose runs one worker by default. | Section 6, 4.6 |
| 10 | Demo container | ~~Opt-in through a `demo` compose profile.~~ Superseded by 58: no demo container; a browser client instead. | 4.6 |
| 11 | Database port | Published to the host (on a non-default port) for inspection. | 4.6 |
| 12 | Definition format and validation | Steps as a list. UUID step ids. `input` is any JSON object. `retry` is optional with defaults. Unknown fields are ignored. Immutable records, plus a `DefinitionValidator` class that reports all problems at once and names each cycle. Duplicate dependencies only warn; self-dependency gets its own error; disconnected graphs allowed; empty workflows rejected; name required, not unique. | 3.6 |
| 13 | Step types | A hard-coded `StepType` enum (`echo`, `sleep`, `flaky`, `aggregate`). Adding a type means changing code. | 3.6 |
| 14 | Definition limits | A `limits` section in the YAML config: `maxStepsPerWorkflow`, `maxPayloadSize`, `maxRetriesCeiling`. | 5.1 |
| 15 | Data-layer boundary | A `WorkflowStore` interface; `JdbiWorkflowStore` (PostgreSQL via Jdbi 3, SQL Object API, `@Json` binding) is one implementation. Domain records carry Jdbi annotations for now rather than separate row classes. | M0 commit 3 |
| 16 | Schema evolution | Liquibase XML changesets (neutral format), one file per feature. PostgreSQL types where they matter (uuid, jsonb, timestamptz). Each commit adds only the tables/columns it uses. | 4.2, M0 commit 3 |
| 17 | Schema details | Workflow ids generated by the database. Step key is `(workflow_id, step_id)`. Dependencies in a join table with foreign keys. Retry policy as four columns on `steps`. Input (and later output) as `jsonb`. Timestamps from the database clock. The accepted definition is stored as `jsonb` on `workflows` (duplicated with the step rows, so reads keep the submitted step order). | 4.2 |
| 18 | Status values | Enforced twice: Java enums (`WorkflowStatus`, `StepStatus`) and `CHECK` constraints in the schema. Which transitions are allowed is enforced by the application. | 4.2 |
| 19 | Listing | Newest first, simple `limit`/`offset` paging. | M0 commit 3 |
| 20 | Database tests | Testcontainers, `postgres:19.0` (pinned), one shared container, truncate between tests, not separated from unit tests, build fails without Docker; the image build skips tests. | Section 7 |
| 21 | `WorkSource` shape | `claim(workerId)` returns one ready step or empty, immediately: the worker polls. `complete(step, output)` and `fail(step, error)` return `false` (changing nothing) when the step is no longer running under that claim. Batch claiming is a later optimisation. | M0 commit 4 |
| 22 | What a claim carries | An opaque `ClaimedStep` handle: workflow and step ids, type, input, the outputs of the steps it depends on, and the worker id. Fields can be added later without changing `WorkSource`'s methods. | M0 commit 4 |
| 23 | Claim order and locking | Oldest workflow first, then step id. One SQL statement claims with `FOR UPDATE SKIP LOCKED` and also starts the workflow on its first claim. | M0 commit 4 |
| 24 | Outcome reporting | `complete`/`fail` lock the workflow row first, so steps finishing at the same moment can't leave the workflow unfinished. Completing the last step completes the workflow. Without retries yet, a failure fails the workflow at once; running siblings may finish. | M0 commit 4 |
| 25 | Errors and timestamps | Steps store their error; the workflow's error lists every failed step's error, one per line, in failure order. Steps and workflows record `started_at` and `finished_at` from the database clock. | M0 commit 4 |
| 26 | Step handler interface | `StepHandler.execute(ClaimedStep)` returns the step's output; handlers receive the claim directly (simplicity over a separate context object). `ClaimedStep` gains `attempt`, always 1 until retries. | M0 commit 5 |
| 27 | Handler lookup | `StepHandlerRegistry`: an `EnumMap` from `StepType` to `StepHandler`. A registry missing a type can't be created, so a type without a handler fails at startup and in tests. | M0 commit 5 |
| 28 | Input checks | Each handler validates its own input. `DefinitionValidator` asks it at submit time (through a `StepInputValidator` interface, so the definition package doesn't depend on the handlers), and the registry checks again before running. | M0 commit 5 |
| 29 | Built-in behaviours | `echo` outputs its input. `sleep` waits `millis` (required, capped by `limits.maxSleep`) and stops when interrupted. `flaky` deterministically fails its first `failTimes` attempts. `aggregate` outputs its dependencies' outputs keyed by step id, plus a count, without merging. | M0 commit 5 |
| 30 | Deferred | Whether some errors should skip retries is decided with retries (commit 7, see 39). The output size limit is checked by the worker (commit 6). | M0 commits 6–7 |
| 31 | Worker wiring | `WorkflowApplication.run` builds the shared `Services` (store, work source, step handlers); the `worker` command reads them and registers a `Worker` as a managed object, so only worker processes run steps. | M0 commit 6 |
| 32 | Worker concurrency | `worker.concurrency` (default 4) identical loops, each claim → run → report. Idle loops wait a fixed `worker.pollInterval` (500 ms); adaptive polling stays in M1. | M0 commit 6 |
| 33 | Worker outcomes | Handler output → `complete`; handler exception (including invalid input) → `fail` with `Type: message` (stack trace only in the log); output over `limits.maxPayloadSize` or not JSON → `fail`; a rejected report is logged and skipped. | M0 commit 6 |
| 34 | Worker resilience | A failed claim waits `worker.errorBackoff` (5 s) and carries on. A failed report is retried 3 times (200 ms, then doubling), then given up; the step stays `RUNNING` until restart recovery (commit 9). | M0 commit 6 |
| 35 | Worker shutdown | Stop claiming, let running steps finish for `worker.shutdownGracePeriod` (8 s, inside Docker's default 10 s), then interrupt them and leave them `RUNNING` rather than failing their workflow. Logs only for now; metrics later. | M0 commit 6 |
| 36 | Backoff | Exponential with a cap, no jitter (3.5). Computed by `Backoff.delay` in its own `backoff` package; the database adds it to its own clock to set `next_run_at`. | 3.5, M0 commit 7 |
| 37 | Attempt counting | Two counters on `steps`: `attempts` (whole life; numbers each claim and is what `ClaimedStep.attempt` reports) and `round_attempts` (since the workflow was last started; counted against `maxRetries`, reset by manual retry). Both kept for now, to be cut later if one proves unnecessary. | 4.2, M0 commit 7 |
| 38 | Retry scheduling | A claim picks `PENDING` steps and `RETRYING` steps whose `next_run_at` has passed, in the same order and single statement as before. A retryable failure with budget left, in a still-running workflow, makes the step `RETRYING` and keeps its latest error; otherwise the step and workflow fail. `started_at` is the first claim; `finished_at` is set only when the step ends; success clears the error. | 4.4, M0 commit 7 |
| 39 | Errors that skip retries | Handlers throw `RetryableStepException` or `NonRetryableStepException` (both extend `StepFailureException`, in an `exception` package). Invalid input and an unacceptable output are not retryable; any other exception is treated as retryable, since retries are bounded. `WorkSource.fail` takes a `retryable` flag. | M0 commit 7 |
| 40 | Fencing by attempt | `complete` and `fail` also require the claim's attempt number, not only the worker id, so a late report from an earlier attempt can't overwrite the current one. Leases (commit 9) build on this. | 3.4, M0 commit 7 |
| 41 | Execution history | A `step_executions` table, one row per attempt, keyed by `(workflow_id, step_id, attempt)` with a foreign key to `steps`. Opened as `RUNNING` by the claim statement itself and closed (`COMPLETED`/`FAILED`, with error and `retryable`) in the reporting transaction, so in-flight and abandoned attempts are visible. No output column: the successful attempt's output is on the step, which stays the current-state summary. Rejected reports don't touch history. Read with `WorkflowStore.findExecutions`, in start order. No retention policy (out of scope). | 4.2, M0 commit 8 |
| 42 | Lease storage | One column, `steps.lease_expires_at`, set by the claim on the database clock. `worker_id` is the lease owner and `attempts` the fencing token. Cleared when the step leaves `RUNNING`. | 3.4, 4.2, M0 commit 9 |
| 43 | Lease renewal and self-fencing | One lease-keeper thread per worker renews all its running claims in a single `UPDATE` every `worker.renewInterval`; `WorkSource.renew` returns the claims no longer held. A step whose lease is lost (reported lost, or renewals failing until it would expire before the next try, on the worker's monotonic clock) is dropped: its thread is interrupted and nothing is reported. Another worker picks it up. A step whose report was given up is no longer renewed. | 3.4, M0 commit 9 |
| 44 | Recovery | `WorkSource.recoverExpired`, run by every worker's lease keeper on each tick (leaderless). Each expired step, rechecked under the workflow lock, gets an `ABANDONED` history row ("lease expired: worker X stopped renewing it") and is then treated as a retryable failure: `RETRYING` with backoff, or `FAILED` with its workflow when out of retries. Up to 100 steps per tick. | 3.4, 4.4, M0 commit 9 |
| 45 | Late reports | A report after the lease expired but before recovery is accepted (the attempt check still applies), and an expired lease can still be renewed until then. After recovery, reports and renewals of that claim are rejected. | 3.4, M0 commit 9 |
| 46 | Shutdown and leases | Nothing special: steps interrupted after the grace period stay `RUNNING`, their leases expire and recovery takes them over like any crash. | 5.4, M0 commit 9 |
| 47 | Lease settings | `worker.leaseDuration` (10 s) and `worker.renewInterval` (3 s), with validation that the interval is at most half the lease, so one late or failed renewal doesn't lose it. | 5.1, M0 commit 9 |
| 48 | API shape | Versioned under `/api/v1/workflows`: `POST` submit (`201` + `Location`, with warnings), `GET` list, `GET {id}` (with steps), `GET {id}/executions`, `GET {id}/definition`, `POST {id}/retry`. Health stays on the admin port's `/healthcheck`. Cancel is out of scope. | M0 commit 10 |
| 49 | Manual retry | `WorkflowStore.retry`, one transaction under the workflow lock, only from `FAILED` (else `409`; concurrent retries: one wins). Workflow back to `RUNNING` with error and finish time cleared. `FAILED` steps back to `PENDING` with a fresh budget; `RETRYING` steps get a fresh budget and are due at once; `COMPLETED`, `RUNNING` and `PENDING` steps untouched; attempts and history kept. | Assumption 4, 4.3, M0 commit 10 |
| 50 | Error responses | One body shape, Dropwizard's `{code, message}`, plus `errors`/`warnings` for definitions. Malformed JSON `400`; invalid definition `422` listing every problem; unknown id (or not a UUID) `404`; retry not allowed `409`; bad paging `400`; database unreachable (no connection, SQL state 08/57P) `503` with `Retry-After: 5`; other database errors `500` with a logged error id. | M0 commit 10 |
| 51 | API objects | Separate response records in an `api` package (`WorkflowSummary`, `WorkflowDetails`, `StepView`, `ExecutionView`, `WorkflowPage`, `ApiError`), so the JSON contract is independent of the store's Jdbi-annotated records. Times are ISO-8601 strings. | M0 commit 10 |
| 52 | Listing | Newest first; `limit` 1–100 (default 20), `offset` ≥ 0; `{items, limit, offset, hasMore}`, with `hasMore` from fetching one extra row. No status filter yet. | M0 commit 10 |
| 53 | Deferred API features | Idempotency keys on submit and a total request size cap: out of scope, recorded as nice to have (section 9). | Section 9 |
| 54 | Image | Multi-stage `Dockerfile`: `maven:3.9.11-eclipse-temurin-21` builds the jar (dependencies in their own cached layer, tests skipped), `eclipse-temurin:21.0.8_9-jre` runs it as a non-root user with `config.yml` baked in. A fresh clone needs only Docker. | 4.6, M0 commit 11 |
| 55 | Compose wiring | `compose.yaml`: one shared image (built by `migrate`, used by `api` and `worker`), configured by environment variables. `db` health-checked and published on 15432; `migrate` after `db` is healthy; `api` (8080, admin 8081, health-checked) and `worker` after `migrate` succeeds. Worker id from the hostname; 10 s stop timeout for the 8 s grace period. No automatic restarts. | 4.6, M0 commit 11 |
| 56 | Sample workflows | JSON files in `samples/`: sequential, the brief's parallel example, retry, fail-then-manual-retry, and a long-running step for the crash demo. A unit test keeps them valid; an end-to-end test runs 01–04 to their expected outcomes through the API. | M0 commit 11 |
| 57 | Crash demo | `scripts/crash-demo.sh` (needs only `curl` and Docker Compose): submits the long-running sample, kills the worker with SIGKILL mid-step, restarts it, and prints the history (`ABANDONED`, then `COMPLETED`). | M0 commit 11 |
| 58 | Demo client | No `demo` profile or container. A browser client that submits user-provided or sample workflows through the API becomes M0 commit 12; README/DESIGN move to commit 13. | 4.6, section 6 |
| 59 | Pool size and worker health | `database.maxSize` from `DB_POOL_SIZE` (default 10). Worker health checks are left for later. | 5.1, 5.4 |
| 60 | Browser client hosting | Served by the `api` process from `src/main/resources/assets` with Dropwizard's assets bundle, at `/`. Same origin as the API, so no CORS. The API moves to the `/api/*` mount (resource at `/v1/workflows`), so every API URL is unchanged. | 4.6, M0 commit 12 |
| 61 | Browser client technology | Plain HTML, CSS and JavaScript: no framework, no build step, no runtime downloads. | M0 commit 12 |
| 62 | Browser client features | Submit (JSON editor, sample picker, `422` errors listed by path), paged workflow list with auto-refresh, and a workflow view refreshed every second until it finishes: steps table, execution timeline (one bar per attempt on a shared time axis), history, and a Retry button for `FAILED` workflows. No dependency graph drawing (section 9). | M0 commit 12 |
| 63 | Samples in the client | Maven copies `samples/*.json` into the jar's assets at build time and generates `samples/index.json` listing them; `samples/` stays the single source. | M0 commit 12 |
| 64 | Client safety and tests | User-provided values are only inserted as text, never as HTML. No authentication. Java tests check the page, its files and the samples are served and the API still answers under `/api`; the JavaScript itself has no automated tests (browser automation is out of scope). | M0 commit 12 |
