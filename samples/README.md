# Sample workflows

Submit one with:

```sh
curl -s -X POST localhost:8080/api/v1/workflows -H 'Content-Type: application/json' -d @samples/02-parallel.json
```

| File | Shows | Expected outcome |
|---|---|---|
| `01-sequential.json` | Three steps in a row; each `aggregate` step receives the previous step's output. | `COMPLETED` |
| `02-parallel.json` | The brief's A → (B, C) → D → E. B and C are 2 s sleeps that run at the same time. | `COMPLETED` |
| `03-retry.json` | A `flaky` step fails its first 2 attempts, waits 0.5 s then 1 s, and succeeds on attempt 3. | `COMPLETED` |
| `04-fail-then-retry.json` | A `flaky` step fails 3 times but may only try twice: `FAILED`. A manual retry (`POST /api/v1/workflows/{id}/retry`) gives it a new round, and it succeeds on attempt 4. | `FAILED`, then `COMPLETED` after a manual retry |
| `05-long-running.json` | A 30 s step, to kill the worker in the middle of (see `scripts/crash-demo.sh`). | `COMPLETED` (after recovery if the worker was killed) |

Step ids must be UUIDs; these use readable ones (`...000a`, `...000b`) that only need to be unique within a workflow.
