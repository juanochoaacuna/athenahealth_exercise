# Plan: Distributed Workflow Engine

Status: **draft v1**. Decisions in this document are *proposed* and open for revision as the work progresses.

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
4. **A manual retry reruns only what didn't finish.** Failed steps get a fresh retry budget, and completed steps are not rerun. Steps downstream of the failure never ran, so they run normally. Attempt history is kept across retries.
5. **Fail fast on step failure.** When a step exhausts its retries, the workflow is marked `FAILED` and no new steps start. Steps already running finish, but their results don't change the workflow's status.
6. **"Network partition" means a worker cut off from the state store.** The state store is treated as the single source of truth. Its own high availability is out of scope: it runs as a single node locally.
7. **Workflows are submitted as full definitions.** There is no workflow registry or versioning in the first version.
8. **Step outputs flow downstream.** A step can read the outputs of the steps it depends on (needed for steps like "aggregate results").
9. **Step types are built in.** Steps are not arbitrary user code. The engine ships a fixed set of demo step types (for example: echo, sleep, deliberately flaky, aggregate), and new types are added in code.
10. **One trust domain.** No authentication or multi-tenancy.

## 3. Key decisions (proposed)

### 3.1 Coordination model: how work reaches workers

| Alternative | Pros | Cons |
|---|---|---|
| **A. Database as the queue**: workers poll the state store and claim ready steps with row-level locks | One system to run and reason about. A state change and its claim happen in the same transaction, so state and queue never disagree. Easy to inspect: the queue is just a query. | Polling adds latency and idle load. The database becomes the throughput ceiling. |
| **B. Database for state plus a message broker** (e.g. RabbitMQ, SQS) to deliver work | Push delivery with low latency. A familiar pattern. The broker absorbs load spikes. | The database and the queue can disagree (state committed but message lost, or the reverse). Fixing that needs an outbox or reconciliation, which brings back coordination through the database. Another component to run and fail. |
| **C. AWS-native**: DynamoDB conditional writes for claims and leases, plus SQS, running on LocalStack | Matches the brief's recommended stack. Scales horizontally. | LocalStack adds friction to local setup. Multi-item consistency is harder than in SQL transactions. The same database/queue disagreement problem as B. |
| **D. Build on an existing engine** (Temporal, Camunda, Step Functions) | Production-grade from day one. | Hides the problems the exercise is meant to evaluate. |

**Proposed: A.** Correctness is easiest to show when state and coordination live in one transactional store. The ceiling and the path beyond it (push notifications from the database, partitioning, or moving to B) are documented rather than built.

### 3.2 Scheduling: who decides what runs next

| Alternative | Pros | Cons |
|---|---|---|
| **A. Leaderless**: every worker looks for steps whose dependencies are all complete and claims one | No single point of failure and no leader election. Fewer components. | Every poll evaluates dependencies, so the query is heavier. Scheduling logic is spread across workers. |
| **B. Single coordinator**: one process advances the DAG and marks steps ready; workers only execute | Clear separation of roles. Workers stay simple. Matches the brief's "API/coordinator" wording. | The coordinator is a single point of failure, so it needs leader election or a failover story. Adds a hop of latency between steps. |
| **C. Coordinator with leader election** among several instances | Keeps B's clarity without the single point of failure. | Leader election is a distributed systems problem of its own, with risks like two leaders after a partition. The most code of the three. |

**Proposed: A.** Advancing the DAG is a by-product of finishing a step: in the same transaction that records the result, the worker updates the workflow's status. The API stays stateless.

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

### 3.5 Retry and backoff

| Alternative | Pros | Cons |
|---|---|---|
| **A. Fixed delay** | Simplest to reason about. | Hammers a struggling dependency. |
| **B. Exponential backoff with a cap** | The recommended standard. Gives failing dependencies room to recover. | Many clients retrying in sync can still produce bursts. |
| **C. Exponential backoff with jitter** | Spreads retries apart, avoiding thundering herds. | Non-deterministic, which makes tests and demos slightly harder. |

**Proposed: B**, configured per step (`maxRetries`, `initialBackoff`, `maxBackoff`, `multiplier`) with defaults. Retry times are stored in the state store, so a pending retry survives restarts. Jitter is listed as a future improvement.

### 3.6 Workflow definition model

| Alternative | Pros | Cons |
|---|---|---|
| **A. Inline**: each submission carries the full DAG as JSON | Simplest. Each instance is self-describing. | Repeats the definition on every submission. No versioning. |
| **B. Registered definitions**: register a definition (name plus version) once, then start instances by reference | Enables versioning, a stretch goal. Smaller submissions. | Extra endpoints and lifecycle (update, deprecate). |
| **C. Code-defined workflows** (a Java DSL) | Type-safe, with full language power. | Needs a deploy to change a workflow. Harder to submit over the API. |

**Proposed: A.** A snapshot of the definition is stored with each instance, which keeps B open later. Definitions are validated at submit time: unique ids, known step types, existing dependencies, no cycles.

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

**Proposed: A, or B if the routing boilerplate becomes noise.** To revisit after the first milestone.

### 3.9 Deployment topology

| Alternative | Pros | Cons |
|---|---|---|
| **A. One artifact, two run modes** (`api`, `worker`), scaled independently | One build and one image. Roles stay cleanly separated. Workers scale with `--scale`. | Both roles carry the full set of dependencies. |
| **B. Separate artifacts** per role | Smaller, purpose-built images. | More build configuration for little gain at this size. |
| **C. A single process doing both** | Simplest to run. | Can't scale or kill API and workers independently, which weakens the distribution demo. |

**Proposed: A.**

## 4. Architecture sketch

### 4.1 Components

```mermaid
flowchart LR
    client([Client / demo script])

    subgraph engine[Workflow engine]
        api[API service<br/>stateless]
        w1[Worker 1]
        w2[Worker 2]
        wn[Worker N]
    end

    store[(State store<br/>workflows · steps · executions)]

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

```mermaid
erDiagram
    WORKFLOW ||--|{ STEP : contains
    STEP ||--o{ STEP_EXECUTION : "attempted as"
    STEP }o--o{ STEP : "depends on"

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
        list depends_on
        document retry_policy
        enum status
        int attempts "lifetime count, doubles as fencing token"
        int round_attempts "reset on manual retry"
        timestamp next_run_at "when it may next run"
        string lease_owner
        timestamp lease_expires_at
        document output
        string last_error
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

## 5. Scalability and reliability

### 5.1 Configurable limits

Every resource the system consumes has an explicit, configurable limit. Defaults are starting points, to be tuned once we can measure.

| Setting | What it bounds | Proposed default |
|---|---|---|
| `MAX_WORKERS` | Workers allowed to claim steps at the same time, across the whole cluster | 10 |
| `WORKER_CONCURRENCY` | Steps a single worker runs in parallel | 4 |
| `POLL_INTERVAL_MIN` / `POLL_INTERVAL_MAX` | How often an idle worker polls (it backs off toward the max while idle, and resets when it finds work) | 200 ms / 5 s |
| `LEASE_DURATION` | How long a claimed step (or worker slot) survives without renewal. Renewed every third of the lease. | 10 s |
| `STORE_POOL_SIZE` | State store connections per process | `WORKER_CONCURRENCY + 2` for workers, 10 for the API |
| `MAX_STEPS_PER_WORKFLOW` | Size of a submitted DAG | 100 |
| `MAX_PAYLOAD_BYTES` | Size of a step's input and of its output | 64 KB |
| `MAX_RETRIES_CEILING` | Upper bound on any step's `maxRetries` | 20 |

**Why cap the number of workers.** Workers cost the state store resources whether or not there is work:
- **Connections.** Total connections ≈ `MAX_WORKERS × STORE_POOL_SIZE(worker) + API pool`, and must stay under the store's connection limit. Without a cap, scaling up workers exhausts that limit and every component starts failing, not just the new workers.
- **Query load.** Claim queries scale with workers × poll rate. Idle workers still poll.
- **Lock contention.** More workers competing for the same few ready steps add contention without adding throughput.

The limits are tied together: `MAX_WORKERS × WORKER_CONCURRENCY` is the most steps that can run at once, and the connection budget follows from it.

### 5.2 Enforcing the worker limit (proposed)

| Alternative | Pros | Cons |
|---|---|---|
| **A. Deployment-level only**: replica count in compose or the orchestrator | Nothing to build. | Not enforced by the system: a mistaken `--scale` overloads the store. Every deployment target has to get it right. |
| **B. Worker slots in the state store**: `MAX_WORKERS` slots, each held under a lease. A worker must hold a slot before claiming steps. Workers without one wait on standby and take over slots whose leases expire. | Enforced cluster-wide with no coordinator. Reuses the step lease and heartbeat machinery. Extra workers become hot spares, so a crashed worker is replaced as soon as its slot lease expires. | A heartbeat per worker. A crashed worker's slot sits unusable until its lease expires. |
| **C. Live-worker registry checked at startup**: workers register with heartbeats and refuse to start if the count is at the limit | Simple to explain. | Check-then-act race when several workers start together, unless serialised. A worker that's turned away is wasted, not a spare. |
| **D. Rely on the store's own connection limit** | Nothing to build. | The failure mode is connection errors, not graceful waiting. Hits the API too. |

**Proposed: B**, with compose defaults set within the limit (A) as the first line of defence. If `MAX_WORKERS` is lowered at runtime, workers holding a slot above the new limit finish their in-flight steps and then give the slot up.

```mermaid
stateDiagram-v2
    [*] --> STARTING
    STARTING --> STANDBY: no free slot
    STARTING --> ACTIVE: slot acquired
    STANDBY --> ACTIVE: a slot frees up or its lease expires
    ACTIVE --> STANDBY: slot lease lost (e.g. partition)
    ACTIVE --> DRAINING: shutdown requested, or slot above a lowered limit
    DRAINING --> [*]: in-flight steps done, slot released
    STANDBY --> [*]: shutdown requested
```

A worker that loses its slot lease also stops claiming new steps. Its in-flight steps are already protected by their own leases and fencing (section 3.4).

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
- **Graceful shutdown.** On shutdown a worker stops claiming, finishes in-flight steps within a grace period, and then releases its step leases and slot. If it is killed instead, its leases expire and the work is retried (at-least-once).
- **Health checks.** The API and workers both report liveness and readiness. A worker is ready when the store is reachable, and its health reports whether it is `ACTIVE` or on `STANDBY`.
- **Startup in any order.** Processes wait for the store to become available. Schema setup is idempotent and safe to run from several processes at once.
- **Everything bounded.** Retries, backoff, payloads, DAG size, concurrency and connections all have caps. No unbounded in-memory queues.
- **Store high availability** is out of scope (assumption 6). The path is a replicated store with automatic failover. Leases survive a failover if the lease is longer than the failover time.

## 6. Milestones

Commits go straight to `main`. Each commit is a small, self-contained feature **with its own unit tests**, and leaves the build green. Within each milestone the list below is the expected commit sequence, which may split further.

### M1: Walking skeleton (single worker, end-to-end)
- Maven project setup, configuration, logging.
- Workflow definition model and validation (unique ids, known types, existing dependencies, cycle detection, size limits from 5.1).
- State store schema and persistence for workflows and steps.
- Built-in step types (echo, sleep, flaky, aggregate) behind a handler interface.
- A worker that claims ready steps in dependency order and records results and workflow status.

**Done when** a submitted DAG (the brief's A → B, C → D → E example) runs to `COMPLETED` with one worker, both sequentially and in parallel.

### M2: Retries and backoff
- Per-step retry policy with defaults, and exponential backoff calculation.
- `RETRYING` state with persisted next-run time. The workflow fails on exhaustion.
- Execution history: one record per attempt, with worker, timestamps and error.

**Done when** a flaky step recovers within its budget, and a step that exhausts its retries fails the workflow with history recorded.

### M3: Multiple workers and contention
- Concurrent-safe claiming: two workers never get the same step, and neither blocks the other.
- Worker identity in claims and history.
- Per-worker concurrency (`WORKER_CONCURRENCY`) and adaptive polling.

**Done when** N workers on a wide fan-out run every step exactly once (per attempt).

### M4: Leases, heartbeats, fencing
- Lease on claim, periodic renewal, reclaiming expired leases.
- Fenced result reporting (owner plus attempt token).
- Self-fencing: a worker that can't renew stops the step and discards its result.
- Worker slots: configurable `MAX_WORKERS`, standby workers, slot takeover, draining on shutdown.

**Done when**
- a simulated crash is recovered by another worker, and a stale worker's late result is rejected;
- workers beyond `MAX_WORKERS` wait on standby and take over when an active worker dies.

### M5: API
- Submit, get (with steps), list, execution history, manual retry, health.
- Error mapping (validation, not found, conflict, store unavailable).

**Done when** the full lifecycle, including a manual retry, can be driven over HTTP.

### M6: Packaging and demo
- Container image. Compose file with the store, the API and scaled workers.
- Sample workflows: sequential, parallel, retry, failure plus manual retry.
- Demo script, including killing a worker mid-step and scaling workers past `MAX_WORKERS`.

**Done when** `docker compose up` on a fresh clone runs every sample to its expected outcome.

### M7: Documentation
- README: quick start, architecture, example usage, testing.
- DESIGN.md: decisions, alternatives, trade-offs, failure modes, scalability, future work.

**Done when** both documents cover everything the brief lists. (Docs are also updated incrementally in earlier milestones.)

## 7. Testing strategy

### Unit tests
These ship with each commit.
- Definition validation: valid DAGs, cycles, self-dependencies, unknown dependencies, duplicate ids, unknown types, invalid retry policies.
- Backoff calculation: growth, cap, edge cases.
- Step handlers: behaviour and parameter handling.
- State transition rules: the workflow and step state machines.
- Worker lease handling: renewal, loss detection, result discarding (store mocked or faked).
- API routing and error mapping.

### Integration tests
These run against a real state store in a disposable container.
- End-to-end DAG execution: sequential, parallel, diamond.
- Retry with backoff to success; exhaustion to `FAILED`; manual retry to `COMPLETED`.
- Contention: many workers, many steps, exactly one execution per step attempt.
- Crash recovery: a lease expires, another worker reclaims it, and the stale result is fenced out.
- Worker limit: with more workers than `MAX_WORKERS`, only `MAX_WORKERS` claim steps. When an active worker stops renewing, a standby worker takes its slot.
- Restart: state survives reconnecting to the store.
- HTTP API smoke test over a real socket.

Tests that depend on timing use short leases and backoffs, and poll for outcomes rather than sleeping fixed amounts, to avoid flakiness.

## 8. Risks and mitigations

| Risk | Impact | Mitigation |
|---|---|---|
| Scope creep into stretch goals | Core requirements end up half-finished | Milestones are ordered by the core requirements. Stretch goals only after M7. |
| Concurrency bugs that only show under load | Duplicate execution or stuck workflows | Contention and crash integration tests from M3/M4 on. Fencing on every state-changing write. |
| Flaky timing-dependent tests | Low confidence, wasted time | Configurable short leases in tests. Poll-until-condition helpers. Deterministic crash simulation (claim without heartbeats) instead of real kills in tests. |
| Lease length tuned badly | Slow recovery, or false takeovers during pauses | Configurable. Renew at a third of the lease. Workers consider their lease lost slightly before the store does. |
| Clock skew between nodes | Leases expire early or late | All lease and backoff arithmetic uses the store's clock. Workers only use their own clock conservatively, to self-fence. |
| Local environment issues (containerised tests on WSL, image pulls) | Blocked verification | Integration tests skip cleanly without Docker. Verify `docker compose up` early (pulled forward if needed). |
| Polling load on the store | Scalability ceiling | Index the claim query. Poll interval is configurable. Push notifications documented as the next step. |

## 9. Out of scope (to be decided)

Not yet settled. Candidates to defer, roughly in the order we'd pick them up if time allows:

- Cancel running workflows (optional in the brief).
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

## 10. Open questions

1. **Coordination model:** is database-as-queue (3.1 A) acceptable to the reviewers, or should we show a message broker or AWS stack (3.1 B/C) despite the added complexity?
2. **Scheduling:** does "API/coordinator" in the brief imply an expected coordinator role, or is a leaderless design fine if explained?
3. **Framework:** plain Java vs a lightweight framework vs Spring Boot. Decide after M1.
4. **Lease defaults:** what lease length and renewal interval make a good demo without false takeovers?
5. **Manual retry scope:** should it also be possible to rerun a `COMPLETED` workflow, or a single step?
6. **Failure policy:** should a failing branch cancel its running siblings (stop immediately) instead of letting them finish?
7. **Workers over the limit:** should a worker beyond `MAX_WORKERS` wait on standby (proposed), or exit with a clear error so the orchestrator notices the misconfiguration?
8. **Limit defaults:** are the defaults in 5.1 sensible for the demo, or should `MAX_WORKERS` be lower (e.g. 3) so the standby behaviour is visible with a small `--scale`?
