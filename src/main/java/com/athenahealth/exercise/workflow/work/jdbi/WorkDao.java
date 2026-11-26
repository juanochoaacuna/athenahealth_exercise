package com.athenahealth.exercise.workflow.work.jdbi;

import com.athenahealth.exercise.workflow.backoff.Backoff;
import com.athenahealth.exercise.workflow.definition.RetryPolicy;
import com.athenahealth.exercise.workflow.store.ExecutionStatus;
import com.athenahealth.exercise.workflow.store.WorkflowStatus;
import com.athenahealth.exercise.workflow.work.ClaimedStep;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.mapper.Nested;
import org.jdbi.v3.json.Json;
import org.jdbi.v3.sqlobject.config.RegisterConstructorMapper;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.customizer.BindMethods;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;
import org.jdbi.v3.sqlobject.transaction.Transaction;

/** Jdbi SQL Object holding the SQL for {@link JdbiWorkSource}. */
interface WorkDao {

    /**
     * Claims the next ready step in a single statement:
     * <ol>
     *   <li>{@code next} picks a ready step ({@code PENDING}, or {@code RETRYING} and due) and locks it.
     *       {@code SKIP LOCKED} makes concurrent claimers pass over steps another transaction is claiming, so no two
     *       claim the same step and none waits on another.</li>
     *   <li>{@code claimed} marks it {@code RUNNING}, counts the attempt and leases it to the worker for
     *       {@code leaseMillis}. The new attempt number identifies this claim: reports must carry it (see
     *       {@link #complete} and {@link #fail}).</li>
     *   <li>{@code opened} starts the attempt's entry in the execution history.</li>
     *   <li>{@code started} marks its workflow {@code RUNNING} if this is its first step.</li>
     *   <li>The final select adds the outputs of the steps it depends on.</li>
     * </ol>
     */
    @SqlQuery("""
            WITH next AS (
                SELECT s.workflow_id, s.step_id
                FROM steps s
                JOIN workflows w ON w.id = s.workflow_id
                WHERE (s.status = 'PENDING' OR (s.status = 'RETRYING' AND s.next_run_at <= now()))
                  AND w.status IN ('PENDING', 'RUNNING')
                  AND NOT EXISTS (
                      SELECT 1
                      FROM step_dependencies d
                      JOIN steps dep ON dep.workflow_id = d.workflow_id AND dep.step_id = d.depends_on_step_id
                      WHERE d.workflow_id = s.workflow_id AND d.step_id = s.step_id
                        AND dep.status <> 'COMPLETED')
                ORDER BY w.created_at, w.id, s.step_id
                LIMIT 1
                FOR UPDATE OF s SKIP LOCKED
            ),
            claimed AS (
                UPDATE steps s
                SET status = 'RUNNING', worker_id = :workerId,
                    attempts = s.attempts + 1, round_attempts = s.round_attempts + 1, next_run_at = NULL,
                    started_at = COALESCE(s.started_at, now()),
                    lease_expires_at = now() + :leaseMillis * interval '1 millisecond'
                FROM next
                WHERE s.workflow_id = next.workflow_id AND s.step_id = next.step_id
                RETURNING s.workflow_id, s.step_id, s.type, s.input, s.worker_id, s.attempts
            ),
            opened AS (
                INSERT INTO step_executions (workflow_id, step_id, attempt, worker_id, status, started_at)
                SELECT workflow_id, step_id, attempts, worker_id, 'RUNNING', now()
                FROM claimed
            ),
            started AS (
                UPDATE workflows w
                SET status = 'RUNNING', started_at = now()
                FROM claimed
                WHERE w.id = claimed.workflow_id AND w.status = 'PENDING'
            )
            SELECT c.workflow_id, c.step_id, c.type, c.input, c.worker_id, c.attempts AS attempt,
                   COALESCE((SELECT jsonb_object_agg(d.depends_on_step_id::text, dep.output)
                             FROM step_dependencies d
                             JOIN steps dep ON dep.workflow_id = d.workflow_id AND dep.step_id = d.depends_on_step_id
                             WHERE d.workflow_id = c.workflow_id AND d.step_id = c.step_id),
                            '{}'::jsonb) AS dependency_outputs
            FROM claimed c
            """)
    @RegisterConstructorMapper(ClaimedStep.class)
    Optional<ClaimedStep> claim(@Bind("workerId") String workerId, @Bind("leaseMillis") long leaseMillis);

    /**
     * Pushes the leases of the given claims {@code leaseMillis} into the future, for those still running under that
     * claim (same worker and attempt), even if their lease has already expired but nobody has recovered them yet.
     * The arrays describe one claim per index.
     *
     * @return the claims that were renewed
     */
    @SqlQuery("""
            UPDATE steps s
            SET lease_expires_at = now() + :leaseMillis * interval '1 millisecond'
            FROM unnest(:workflowIds, :stepIds, :workerIds, :attempts) AS c(workflow_id, step_id, worker_id, attempt)
            WHERE s.workflow_id = c.workflow_id AND s.step_id = c.step_id
              AND s.status = 'RUNNING' AND s.worker_id = c.worker_id AND s.attempts = c.attempt
            RETURNING s.workflow_id, s.step_id, s.worker_id, s.attempts AS attempt
            """)
    @RegisterConstructorMapper(ClaimKey.class)
    List<ClaimKey> renew(@Bind("workflowIds") UUID[] workflowIds,
                         @Bind("stepIds") UUID[] stepIds,
                         @Bind("workerIds") String[] workerIds,
                         @Bind("attempts") int[] attempts,
                         @Bind("leaseMillis") long leaseMillis);

    /** Identifies one claim of a step: the step, the worker holding it, and the attempt number. */
    record ClaimKey(UUID workflowId, UUID stepId, String workerId, int attempt) {}

    /**
     * Running steps whose lease has expired, oldest expiry first, as the claims their workers held. Not locked:
     * {@link #recover} checks each again under lock.
     */
    @SqlQuery("""
            SELECT workflow_id, step_id, type, input, worker_id, attempts AS attempt, '{}'::jsonb AS dependency_outputs
            FROM steps
            WHERE status = 'RUNNING' AND lease_expires_at <= now()
            ORDER BY lease_expires_at, workflow_id, step_id
            LIMIT :limit
            """)
    @RegisterConstructorMapper(ClaimedStep.class)
    List<ClaimedStep> findExpiredClaims(@Bind("limit") int limit);

    /**
     * Completes the step if {@code step} is still its current claim, and the workflow if this was its last step.
     * Closes the attempt's history entry.
     */
    @Transaction
    default boolean complete(ClaimedStep step, Map<String, Object> output) {
        lockWorkflow(step.workflowId());
        if (markStepCompleted(step, output) == 0) {
            return false;
        }
        closeExecution(step, ExecutionStatus.COMPLETED, null, null);
        completeWorkflowIfAllStepsCompleted(step.workflowId());
        return true;
    }

    /**
     * Records a failed attempt, if {@code step} is still the step's current claim. The step is scheduled for
     * another attempt when all of these hold: the error is retryable, the step has retries left in this round, and
     * its workflow is still running (it isn't, if a sibling already failed it). Otherwise the step fails, and with it
     * the workflow. Either way, the attempt's history entry is closed as failed.
     */
    @Transaction
    default boolean fail(ClaimedStep step, String error, boolean retryable) {
        WorkflowStatus workflowStatus = lockWorkflow(step.workflowId()).orElse(null);
        Optional<RunningStep> running = findRunningStep(step, false);
        if (running.isEmpty()) {
            return false;
        }
        closeExecution(step, ExecutionStatus.FAILED, error, retryable);
        applyFailure(step, workflowStatus, running.get(), error, retryable);
        return true;
    }

    /**
     * Takes over a step whose worker stopped renewing its lease, if {@code abandoned} is still its claim and the lease
     * is still expired (another worker may have recovered it first, or the owner renewed it just in time). The
     * attempt is recorded as {@code ABANDONED} and counts as a retryable failure: the step is retried after its
     * backoff if it has retries left, otherwise it fails, and with it the workflow.
     */
    @Transaction
    default boolean recover(ClaimedStep abandoned) {
        WorkflowStatus workflowStatus = lockWorkflow(abandoned.workflowId()).orElse(null);
        Optional<RunningStep> running = findRunningStep(abandoned, true);
        if (running.isEmpty()) {
            return false;
        }
        String error = "lease expired: worker %s stopped renewing it".formatted(abandoned.workerId());
        closeExecution(abandoned, ExecutionStatus.ABANDONED, error, true);
        applyFailure(abandoned, workflowStatus, running.get(), error, true);
        return true;
    }

    /** Retries the step after its backoff, or fails it and its workflow (see {@link #fail}). */
    default void applyFailure(ClaimedStep step, WorkflowStatus workflowStatus, RunningStep running, String error,
                              boolean retryable) {
        int roundAttempts = running.roundAttempts();
        RetryPolicy retry = running.retry();
        if (retryable && workflowStatus == WorkflowStatus.RUNNING && roundAttempts <= retry.maxRetries()) {
            scheduleRetry(step, error, Backoff.delay(retry, roundAttempts).toMillis());
        } else {
            markStepFailed(step, error);
            failWorkflow(step.workflowId());
        }
    }

    /** What {@link #fail} and {@link #recover} need to know about a step still running under the given claim. */
    record RunningStep(int roundAttempts, @Nested RetryPolicy retry) {}

    /**
     * Serializes outcome reporting per workflow. Without it, the last two steps finishing at the same moment could
     * each see the other as still running, and neither would complete the workflow.
     */
    @SqlQuery("SELECT status FROM workflows WHERE id = :workflowId FOR UPDATE")
    Optional<WorkflowStatus> lockWorkflow(@Bind("workflowId") UUID workflowId);

    /** The step, if it is still running under this claim (same worker, same attempt) and, if asked, its lease expired. */
    @SqlQuery("""
            SELECT round_attempts,
                   max_retries, initial_backoff_ms, max_backoff_ms, backoff_multiplier AS multiplier
            FROM steps
            WHERE workflow_id = :step.workflowId AND step_id = :step.stepId
              AND status = 'RUNNING' AND worker_id = :step.workerId AND attempts = :step.attempt
              AND (NOT :leaseExpired OR lease_expires_at <= now())
            """)
    @RegisterConstructorMapper(RunningStep.class)
    Optional<RunningStep> findRunningStep(@BindMethods("step") ClaimedStep step,
                                          @Bind("leaseExpired") boolean leaseExpired);

    @SqlUpdate("""
            UPDATE steps
            SET status = 'COMPLETED', output = :output, error = NULL, finished_at = now(), lease_expires_at = NULL
            WHERE workflow_id = :step.workflowId AND step_id = :step.stepId
              AND status = 'RUNNING' AND worker_id = :step.workerId AND attempts = :step.attempt
            """)
    int markStepCompleted(@BindMethods("step") ClaimedStep step, @Bind("output") @Json Map<String, Object> output);

    /** Records how the claim's attempt ended. Only called once the step row has accepted the claim's report. */
    @SqlUpdate("""
            UPDATE step_executions
            SET status = :status, error = :error, retryable = :retryable, finished_at = now()
            WHERE workflow_id = :step.workflowId AND step_id = :step.stepId AND attempt = :step.attempt
              AND status = 'RUNNING'
            """)
    int closeExecution(@BindMethods("step") ClaimedStep step,
                       @Bind("status") ExecutionStatus status,
                       @Bind("error") String error,
                       @Bind("retryable") Boolean retryable);

    @SqlUpdate("""
            UPDATE workflows
            SET status = 'COMPLETED', finished_at = now()
            WHERE id = :workflowId AND status = 'RUNNING'
              AND NOT EXISTS (SELECT 1 FROM steps WHERE workflow_id = :workflowId AND status <> 'COMPLETED')
            """)
    int completeWorkflowIfAllStepsCompleted(@Bind("workflowId") UUID workflowId);

    @SqlUpdate("""
            UPDATE steps
            SET status = 'FAILED', error = :error, finished_at = now(), lease_expires_at = NULL
            WHERE workflow_id = :step.workflowId AND step_id = :step.stepId
              AND status = 'RUNNING' AND worker_id = :step.workerId AND attempts = :step.attempt
            """)
    int markStepFailed(@BindMethods("step") ClaimedStep step, @Bind("error") String error);

    /** Waits {@code delayMillis} on the database clock, then the step can be claimed again. Keeps the error. */
    @SqlUpdate("""
            UPDATE steps
            SET status = 'RETRYING', error = :error, lease_expires_at = NULL,
                next_run_at = now() + :delayMillis * interval '1 millisecond'
            WHERE workflow_id = :step.workflowId AND step_id = :step.stepId
              AND status = 'RUNNING' AND worker_id = :step.workerId AND attempts = :step.attempt
            """)
    int scheduleRetry(@BindMethods("step") ClaimedStep step,
                      @Bind("error") String error,
                      @Bind("delayMillis") long delayMillis);

    /** Fails the workflow (once) and rebuilds its error from all its failed steps, in the order they failed. */
    @SqlUpdate("""
            UPDATE workflows
            SET status = 'FAILED',
                finished_at = COALESCE(finished_at, now()),
                error = (SELECT string_agg('step ' || step_id || ': ' || error, E'\\n' ORDER BY finished_at, step_id)
                         FROM steps
                         WHERE workflow_id = :workflowId AND status = 'FAILED')
            WHERE id = :workflowId
            """)
    int failWorkflow(@Bind("workflowId") UUID workflowId);
}
