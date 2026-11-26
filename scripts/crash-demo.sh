#!/usr/bin/env bash
# Kills the worker in the middle of a step and shows another worker process recovering it.
#
# Prerequisite: the system is running (docker compose up -d --build), with one worker.
# Usage:        scripts/crash-demo.sh
#
# What happens:
#   1. submits samples/05-long-running.json (a 30 s step, then a quick one);
#   2. once the long step is RUNNING, kills the worker with SIGKILL: no graceful shutdown, no report;
#   3. starts the worker again. The killed attempt's lease expires (10 s after its last renewal), the new worker
#      records it as ABANDONED, retries the step after its backoff, and finishes the workflow;
#   4. prints the execution history.
set -euo pipefail

cd "$(dirname "$0")/.."
API="${API:-http://localhost:8080}/api/v1/workflows"
STEP_A=00000000-0000-0000-0000-00000000000a

sql() {
  docker compose exec -T db psql -U workflow -d workflow -tA -c "$1"
}

wait_for() { # wait_for <description> <timeout seconds> <command...>
  local what=$1 timeout=$2; shift 2
  for ((i = 0; i < timeout; i++)); do
    if "$@" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  echo "Timed out after ${timeout}s waiting for: $what" >&2
  exit 1
}

step_a_status() { sql "SELECT status FROM steps WHERE workflow_id = '$ID' AND step_id = '$STEP_A'"; }
step_a_running() { [ "$(step_a_status)" = RUNNING ]; }
workflow_completed() { [ "$(sql "SELECT status FROM workflows WHERE id = '$ID'")" = COMPLETED ]; }

echo "1. Submitting samples/05-long-running.json"
ID=$(curl -fsS -X POST "$API" -H 'Content-Type: application/json' -d @samples/05-long-running.json \
  | sed -E 's/^\{"id":"([^"]+)".*/\1/')
echo "   workflow $ID"

wait_for "step A to start" 30 step_a_running
echo "   step A is RUNNING on worker $(sql "SELECT worker_id FROM steps WHERE workflow_id = '$ID' AND step_id = '$STEP_A'")"
sleep 3

echo "2. Killing the worker (SIGKILL) in the middle of step A"
docker compose kill worker >/dev/null 2>&1
sleep 1
echo "   step A is still $(step_a_status) in the database: nobody knows yet that its worker is gone"

echo "3. Starting the worker again"
docker compose up -d worker >/dev/null 2>&1
echo "   waiting for the lease to expire, the step to be retried, and the workflow to finish (about 45 s)..."
wait_for "the workflow to complete" 120 workflow_completed
echo "   workflow $ID is COMPLETED"

echo "4. Execution history"
docker compose exec -T db psql -U workflow -d workflow -c "
  SELECT right(step_id::text, 1) AS step, attempt, worker_id, status, error,
         to_char(started_at, 'HH24:MI:SS') AS started, to_char(finished_at, 'HH24:MI:SS') AS finished
  FROM step_executions WHERE workflow_id = '$ID' ORDER BY started_at, attempt"
echo "Full details: curl -s $API/$ID"
