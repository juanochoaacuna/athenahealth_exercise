package com.athenahealth.exercise.workflow.store.jdbi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athenahealth.exercise.workflow.testing.PostgresTestDatabase;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.statement.UnableToExecuteStatementException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The schema as produced by {@code db migrate} (see {@link PostgresTestDatabase}), including the rules the database
 * enforces on its own, regardless of what the application does.
 */
class MigrationsTest {

    @BeforeEach
    void cleanDatabase() {
        PostgresTestDatabase.truncateAll();
    }

    @Test
    void createsTheTables() {
        List<String> tables = PostgresTestDatabase.jdbi().withHandle(handle -> handle.createQuery("""
                        SELECT table_name FROM information_schema.tables
                        WHERE table_schema = 'public'
                          AND table_name IN ('workflows', 'steps', 'step_dependencies', 'step_executions')
                        ORDER BY table_name
                        """).mapTo(String.class).list());

        assertEquals(List.of("step_dependencies", "step_executions", "steps", "workflows"), tables);
    }

    @Test
    void migratingAgainChangesNothing() {
        int applied = appliedChangesets();

        Optional<Throwable> failure = PostgresTestDatabase.runCommand("db", "migrate");

        assertTrue(failure.isEmpty(), () -> "second migrate failed: " + failure.get());
        assertEquals(applied, appliedChangesets());
    }

    @Test
    void databaseGeneratesWorkflowIdsAndTimestamps() {
        PostgresTestDatabase.jdbi().useHandle(handle -> {
            UUID id = insertWorkflow(handle, "PENDING");
            assertTrue(handle.createQuery("SELECT created_at IS NOT NULL FROM workflows WHERE id = :id")
                    .bind("id", id).mapTo(Boolean.class).one());
        });
    }

    @Test
    void rejectsUnknownWorkflowStatus() {
        assertThrows(UnableToExecuteStatementException.class,
                () -> PostgresTestDatabase.jdbi().useHandle(handle -> insertWorkflow(handle, "RUNING")));
    }

    @Test
    void rejectsUnknownStepStatus() {
        assertThrows(UnableToExecuteStatementException.class, () -> PostgresTestDatabase.jdbi().useHandle(handle -> {
            UUID workflowId = insertWorkflow(handle, "PENDING");
            insertStep(handle, workflowId, UUID.randomUUID(), "DONE");
        }));
    }

    @Test
    void dependenciesCannotCrossWorkflows() {
        assertThrows(UnableToExecuteStatementException.class, () -> PostgresTestDatabase.jdbi().useHandle(handle -> {
            UUID first = insertWorkflow(handle, "PENDING");
            UUID second = insertWorkflow(handle, "PENDING");
            UUID stepOfFirst = UUID.randomUUID();
            UUID stepOfSecond = UUID.randomUUID();
            insertStep(handle, first, stepOfFirst, "PENDING");
            insertStep(handle, second, stepOfSecond, "PENDING");

            handle.createUpdate("""
                            INSERT INTO step_dependencies (workflow_id, step_id, depends_on_step_id)
                            VALUES (:workflowId, :stepId, :dependsOn)
                            """)
                    .bind("workflowId", first).bind("stepId", stepOfFirst).bind("dependsOn", stepOfSecond)
                    .execute();
        }));
    }

    @Test
    void attemptCountersStartAtZeroAndStayConsistent() {
        PostgresTestDatabase.jdbi().useHandle(handle -> {
            UUID workflowId = insertWorkflow(handle, "PENDING");
            UUID stepId = UUID.randomUUID();
            insertStep(handle, workflowId, stepId, "PENDING");
            assertEquals(List.of(0, 0), handle.createQuery(
                            "SELECT unnest(ARRAY[attempts, round_attempts]) FROM steps WHERE step_id = :id")
                    .bind("id", stepId).mapTo(Integer.class).list());
        });
        for (String counters : List.of("attempts = 1, round_attempts = 2", "round_attempts = -1, attempts = 0")) {
            assertThrows(UnableToExecuteStatementException.class, () -> PostgresTestDatabase.jdbi().useHandle(handle -> {
                UUID workflowId = insertWorkflow(handle, "PENDING");
                UUID stepId = UUID.randomUUID();
                insertStep(handle, workflowId, stepId, "PENDING");
                handle.createUpdate("UPDATE steps SET " + counters + " WHERE step_id = :id").bind("id", stepId).execute();
            }), counters);
        }
    }

    @Test
    void executionsBelongToAnExistingStepAndHaveAKnownStatus() {
        UUID workflowId = PostgresTestDatabase.jdbi().withHandle(handle -> insertWorkflow(handle, "PENDING"));
        UUID stepId = UUID.randomUUID();
        PostgresTestDatabase.jdbi().useHandle(handle -> insertStep(handle, workflowId, stepId, "RUNNING"));

        PostgresTestDatabase.jdbi().useHandle(handle -> insertExecution(handle, workflowId, stepId, 1, "RUNNING"));
        PostgresTestDatabase.jdbi().useHandle(handle -> insertExecution(handle, workflowId, stepId, 2, "ABANDONED"));
        assertThrows(UnableToExecuteStatementException.class, () -> PostgresTestDatabase.jdbi().useHandle(
                handle -> insertExecution(handle, workflowId, UUID.randomUUID(), 1, "RUNNING")), "unknown step");
        assertThrows(UnableToExecuteStatementException.class, () -> PostgresTestDatabase.jdbi().useHandle(
                handle -> insertExecution(handle, workflowId, stepId, 3, "DONE")), "unknown status");
        assertThrows(UnableToExecuteStatementException.class, () -> PostgresTestDatabase.jdbi().useHandle(
                handle -> insertExecution(handle, workflowId, stepId, 0, "RUNNING")), "attempts start at 1");
        assertThrows(UnableToExecuteStatementException.class, () -> PostgresTestDatabase.jdbi().useHandle(
                handle -> insertExecution(handle, workflowId, stepId, 1, "FAILED")), "one row per attempt");
    }

    private static void insertExecution(Handle handle, UUID workflowId, UUID stepId, int attempt, String status) {
        handle.createUpdate("""
                        INSERT INTO step_executions (workflow_id, step_id, attempt, worker_id, status)
                        VALUES (:workflowId, :stepId, :attempt, 'w', :status)
                        """)
                .bind("workflowId", workflowId).bind("stepId", stepId).bind("attempt", attempt)
                .bind("status", status)
                .execute();
    }

    private static int appliedChangesets() {
        return PostgresTestDatabase.jdbi().withHandle(handle ->
                handle.createQuery("SELECT count(*) FROM databasechangelog").mapTo(Integer.class).one());
    }

    private static UUID insertWorkflow(Handle handle, String status) {
        return handle.createQuery("""
                        INSERT INTO workflows (name, status, definition) VALUES ('w', :status, '{}'::jsonb)
                        RETURNING id
                        """)
                .bind("status", status).mapTo(UUID.class).one();
    }

    private static void insertStep(Handle handle, UUID workflowId, UUID stepId, String status) {
        handle.createUpdate("""
                        INSERT INTO steps (workflow_id, step_id, type, input, status,
                                           max_retries, initial_backoff_ms, max_backoff_ms, backoff_multiplier)
                        VALUES (:workflowId, :stepId, 'echo', '{}'::jsonb, :status, 0, 1, 1, 1.0)
                        """)
                .bind("workflowId", workflowId).bind("stepId", stepId).bind("status", status)
                .execute();
    }
}
