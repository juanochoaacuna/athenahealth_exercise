package com.athenahealth.exercise.workflow.work.jdbi;

import com.athenahealth.exercise.workflow.work.ClaimedStep;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.json.Json;
import org.jdbi.v3.sqlobject.config.RegisterConstructorMapper;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;
import org.jdbi.v3.sqlobject.transaction.Transaction;

/** Jdbi SQL Object holding the SQL for {@link JdbiWorkSource}. */
interface WorkDao {

    /**
     * Claims the next ready step in a single statement:
     * <ol>
     *   <li>{@code next} picks a ready step and locks it. {@code SKIP LOCKED} makes concurrent claimers pass over
     *       steps another transaction is claiming, so no two claim the same step and none waits on another.</li>
     *   <li>{@code claimed} marks it {@code RUNNING}.</li>
     *   <li>{@code started} marks its workflow {@code RUNNING} if this is its first step.</li>
     *   <li>The final select adds the outputs of the steps it depends on.</li>
     * </ol>
     */
    @SqlQuery("""
            WITH next AS (
                SELECT s.workflow_id, s.step_id
                FROM steps s
                JOIN workflows w ON w.id = s.workflow_id
                WHERE s.status = 'PENDING'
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
                SET status = 'RUNNING', worker_id = :workerId, started_at = now()
                FROM next
                WHERE s.workflow_id = next.workflow_id AND s.step_id = next.step_id
                RETURNING s.workflow_id, s.step_id, s.type, s.input, s.worker_id
            ),
            started AS (
                UPDATE workflows w
                SET status = 'RUNNING', started_at = now()
                FROM claimed
                WHERE w.id = claimed.workflow_id AND w.status = 'PENDING'
            )
            SELECT c.workflow_id, c.step_id, c.type, c.input, c.worker_id,
                   1 AS attempt, -- attempts are counted once retries exist
                   COALESCE((SELECT jsonb_object_agg(d.depends_on_step_id::text, dep.output)
                             FROM step_dependencies d
                             JOIN steps dep ON dep.workflow_id = d.workflow_id AND dep.step_id = d.depends_on_step_id
                             WHERE d.workflow_id = c.workflow_id AND d.step_id = c.step_id),
                            '{}'::jsonb) AS dependency_outputs
            FROM claimed c
            """)
    @RegisterConstructorMapper(ClaimedStep.class)
    Optional<ClaimedStep> claim(@Bind("workerId") String workerId);

    @Transaction
    default boolean complete(ClaimedStep step, Map<String, Object> output) {
        lockWorkflow(step.workflowId());
        if (markStepCompleted(step.workflowId(), step.stepId(), step.workerId(), output) == 0) {
            return false;
        }
        completeWorkflowIfAllStepsCompleted(step.workflowId());
        return true;
    }

    @Transaction
    default boolean fail(ClaimedStep step, String error) {
        lockWorkflow(step.workflowId());
        if (markStepFailed(step.workflowId(), step.stepId(), step.workerId(), error) == 0) {
            return false;
        }
        failWorkflow(step.workflowId());
        return true;
    }

    /**
     * Serializes outcome reporting per workflow. Without it, the last two steps finishing at the same moment could
     * each see the other as still running, and neither would complete the workflow.
     */
    @SqlQuery("SELECT id FROM workflows WHERE id = :workflowId FOR UPDATE")
    Optional<UUID> lockWorkflow(@Bind("workflowId") UUID workflowId);

    @SqlUpdate("""
            UPDATE steps
            SET status = 'COMPLETED', output = :output, finished_at = now()
            WHERE workflow_id = :workflowId AND step_id = :stepId
              AND status = 'RUNNING' AND worker_id = :workerId
            """)
    int markStepCompleted(@Bind("workflowId") UUID workflowId,
                          @Bind("stepId") UUID stepId,
                          @Bind("workerId") String workerId,
                          @Bind("output") @Json Map<String, Object> output);

    @SqlUpdate("""
            UPDATE workflows
            SET status = 'COMPLETED', finished_at = now()
            WHERE id = :workflowId AND status = 'RUNNING'
              AND NOT EXISTS (SELECT 1 FROM steps WHERE workflow_id = :workflowId AND status <> 'COMPLETED')
            """)
    int completeWorkflowIfAllStepsCompleted(@Bind("workflowId") UUID workflowId);

    @SqlUpdate("""
            UPDATE steps
            SET status = 'FAILED', error = :error, finished_at = now()
            WHERE workflow_id = :workflowId AND step_id = :stepId
              AND status = 'RUNNING' AND worker_id = :workerId
            """)
    int markStepFailed(@Bind("workflowId") UUID workflowId,
                       @Bind("stepId") UUID stepId,
                       @Bind("workerId") String workerId,
                       @Bind("error") String error);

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
