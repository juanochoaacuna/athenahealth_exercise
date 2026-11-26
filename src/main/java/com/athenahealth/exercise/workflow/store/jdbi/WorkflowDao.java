package com.athenahealth.exercise.workflow.store.jdbi;

import com.athenahealth.exercise.workflow.definition.RetryPolicy;
import com.athenahealth.exercise.workflow.definition.StepDefinition;
import com.athenahealth.exercise.workflow.definition.WorkflowDefinition;
import com.athenahealth.exercise.workflow.exception.WorkflowNotRetryableException;
import com.athenahealth.exercise.workflow.store.Step;
import com.athenahealth.exercise.workflow.store.StepExecution;
import com.athenahealth.exercise.workflow.store.StepStatus;
import com.athenahealth.exercise.workflow.store.Workflow;
import com.athenahealth.exercise.workflow.store.WorkflowStatus;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jdbi.v3.json.Json;
import org.jdbi.v3.sqlobject.config.RegisterConstructorMapper;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.customizer.BindMethods;
import org.jdbi.v3.sqlobject.statement.GetGeneratedKeys;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;
import org.jdbi.v3.sqlobject.transaction.Transaction;

/** Jdbi SQL Object holding the SQL for {@link JdbiWorkflowStore}. */
interface WorkflowDao {

    /** Inserts the workflow, then its steps, then the dependencies between them, in one transaction. */
    @Transaction
    default Workflow create(WorkflowDefinition definition) {
        Workflow workflow = insertWorkflow(definition.name(), WorkflowStatus.PENDING, definition);
        for (StepDefinition step : definition.steps()) {
            insertStep(workflow.id(), UUID.fromString(step.id()), step.type(), step.input(), StepStatus.PENDING,
                    step.retry());
        }
        // After all steps exist, so both ends of each dependency satisfy their foreign keys.
        for (StepDefinition step : definition.steps()) {
            UUID stepId = UUID.fromString(step.id());
            for (UUID dependency : distinctUuids(step.dependsOn())) {
                insertDependency(workflow.id(), stepId, dependency);
            }
        }
        return workflow;
    }

    @SqlUpdate("INSERT INTO workflows (name, status, definition) VALUES (:name, :status, :definition)")
    @GetGeneratedKeys({"id", "name", "status", "error", "created_at", "started_at", "finished_at"})
    @RegisterConstructorMapper(Workflow.class)
    Workflow insertWorkflow(@Bind("name") String name,
                            @Bind("status") WorkflowStatus status,
                            @Bind("definition") @Json WorkflowDefinition definition);

    @SqlUpdate("""
            INSERT INTO steps (workflow_id, step_id, type, input, status,
                               max_retries, initial_backoff_ms, max_backoff_ms, backoff_multiplier)
            VALUES (:workflowId, :stepId, :type, :input, :status,
                    :retry.maxRetries, :retry.initialBackoffMs, :retry.maxBackoffMs, :retry.multiplier)
            """)
    void insertStep(@Bind("workflowId") UUID workflowId,
                    @Bind("stepId") UUID stepId,
                    @Bind("type") String type,
                    @Bind("input") @Json Map<String, Object> input,
                    @Bind("status") StepStatus status,
                    @BindMethods("retry") RetryPolicy retry);

    @SqlUpdate("""
            INSERT INTO step_dependencies (workflow_id, step_id, depends_on_step_id)
            VALUES (:workflowId, :stepId, :dependsOn)
            """)
    void insertDependency(@Bind("workflowId") UUID workflowId,
                          @Bind("stepId") UUID stepId,
                          @Bind("dependsOn") UUID dependsOn);

    @SqlQuery("SELECT id, name, status, error, created_at, started_at, finished_at FROM workflows WHERE id = :id")
    @RegisterConstructorMapper(Workflow.class)
    Optional<Workflow> findWorkflow(@Bind("id") UUID id);

    /** Returns {@code null} when the workflow doesn't exist. */
    @SqlQuery("SELECT definition FROM workflows WHERE id = :id")
    @Json
    WorkflowDefinition findDefinition(@Bind("id") UUID id);

    @SqlQuery("""
            SELECT s.workflow_id, s.step_id, s.type, s.input, s.status,
                   s.attempts, s.round_attempts, s.next_run_at, s.worker_id, s.output, s.error, s.started_at, s.finished_at,
                   s.max_retries, s.initial_backoff_ms, s.max_backoff_ms, s.backoff_multiplier AS multiplier,
                   COALESCE(ARRAY_AGG(d.depends_on_step_id ORDER BY d.depends_on_step_id)
                            FILTER (WHERE d.depends_on_step_id IS NOT NULL), '{}') AS depends_on
            FROM steps s
            LEFT JOIN step_dependencies d ON d.workflow_id = s.workflow_id AND d.step_id = s.step_id
            WHERE s.workflow_id = :workflowId
            GROUP BY s.workflow_id, s.step_id
            ORDER BY s.step_id
            """)
    @RegisterConstructorMapper(Step.class)
    List<Step> findSteps(@Bind("workflowId") UUID workflowId);

    @SqlQuery("""
            SELECT workflow_id, step_id, attempt, worker_id, status, error, retryable, started_at, finished_at
            FROM step_executions
            WHERE workflow_id = :workflowId
            ORDER BY started_at, step_id, attempt
            """)
    @RegisterConstructorMapper(StepExecution.class)
    List<StepExecution> findExecutions(@Bind("workflowId") UUID workflowId);

    @SqlQuery("""
            SELECT id, name, status, error, created_at, started_at, finished_at FROM workflows
            ORDER BY created_at DESC, id
            LIMIT :limit OFFSET :offset
            """)
    @RegisterConstructorMapper(Workflow.class)
    List<Workflow> listWorkflows(@Bind("limit") int limit, @Bind("offset") int offset);

    /** See {@link com.athenahealth.exercise.workflow.store.WorkflowStore#retry}. */
    @Transaction
    default Optional<Workflow> retry(UUID workflowId) {
        Optional<WorkflowStatus> status = lockWorkflow(workflowId);
        if (status.isEmpty()) {
            return Optional.empty();
        }
        if (status.get() != WorkflowStatus.FAILED) {
            throw new WorkflowNotRetryableException(workflowId, status.get());
        }
        resetFailedSteps(workflowId);
        resetRetryingSteps(workflowId);
        return Optional.of(restartWorkflow(workflowId));
    }

    /** Taken first by every change to a workflow's state, so they happen one at a time (see the work source). */
    @SqlQuery("SELECT status FROM workflows WHERE id = :id FOR UPDATE")
    Optional<WorkflowStatus> lockWorkflow(@Bind("id") UUID id);

    @SqlUpdate("""
            UPDATE steps
            SET status = 'PENDING', round_attempts = 0, error = NULL, finished_at = NULL, next_run_at = NULL
            WHERE workflow_id = :id AND status = 'FAILED'
            """)
    int resetFailedSteps(@Bind("id") UUID id);

    @SqlUpdate("""
            UPDATE steps
            SET round_attempts = 0, next_run_at = now()
            WHERE workflow_id = :id AND status = 'RETRYING'
            """)
    int resetRetryingSteps(@Bind("id") UUID id);

    @SqlQuery("""
            UPDATE workflows
            SET status = 'RUNNING', error = NULL, finished_at = NULL
            WHERE id = :id
            RETURNING id, name, status, error, created_at, started_at, finished_at
            """)
    @RegisterConstructorMapper(Workflow.class)
    Workflow restartWorkflow(@Bind("id") UUID id);

    /** Dependencies as UUIDs, with repeats removed (the validator only warns about them). */
    private static Set<UUID> distinctUuids(List<String> ids) {
        Set<UUID> uuids = new LinkedHashSet<>();
        ids.forEach(id -> uuids.add(UUID.fromString(id)));
        return uuids;
    }
}
