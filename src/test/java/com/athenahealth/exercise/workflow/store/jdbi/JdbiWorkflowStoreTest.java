package com.athenahealth.exercise.workflow.store.jdbi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.athenahealth.exercise.workflow.definition.RetryPolicy;
import com.athenahealth.exercise.workflow.definition.StepDefinition;
import com.athenahealth.exercise.workflow.definition.StepType;
import com.athenahealth.exercise.workflow.definition.WorkflowDefinition;
import com.athenahealth.exercise.workflow.store.Step;
import com.athenahealth.exercise.workflow.store.StepStatus;
import com.athenahealth.exercise.workflow.store.Workflow;
import com.athenahealth.exercise.workflow.store.WorkflowStatus;
import com.athenahealth.exercise.workflow.store.WorkflowStore;
import com.athenahealth.exercise.workflow.testing.PostgresTestDatabase;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Runs against a real PostgreSQL (see {@link PostgresTestDatabase}). */
class JdbiWorkflowStoreTest {

    // Ids sort in letter order, which is the order findSteps returns them in.
    private static final String A = "00000000-0000-0000-0000-00000000000a";
    private static final String B = "00000000-0000-0000-0000-00000000000b";
    private static final String C = "00000000-0000-0000-0000-00000000000c";
    private static final String D = "00000000-0000-0000-0000-00000000000d";
    private static final RetryPolicy CUSTOM_RETRY = new RetryPolicy(5, 200, 4_000, 3.0);

    private final WorkflowStore store = new JdbiWorkflowStore(PostgresTestDatabase.jdbi());

    @BeforeEach
    void cleanDatabase() {
        PostgresTestDatabase.truncateAll();
    }

    @Test
    void createAssignsAnIdAndStartsPending() {
        Workflow created = store.create(diamond("diamond"));

        assertNotNull(created.id());
        assertEquals("diamond", created.name());
        assertEquals(WorkflowStatus.PENDING, created.status());
        assertNotNull(created.createdAt());
        assertNull(created.startedAt());
        assertNull(created.finishedAt());
        assertNull(created.error());
        assertEquals(Optional.of(created), store.findWorkflow(created.id()));
    }

    @Test
    void storesEveryStepWithItsTypeInputRetryAndDependencies() {
        UUID workflowId = store.create(diamond("diamond")).id();

        List<Step> steps = store.findSteps(workflowId);

        assertEquals(List.of(uuid(A), uuid(B), uuid(C), uuid(D)), steps.stream().map(Step::stepId).toList());
        assertEquals(new Step(workflowId, uuid(A), StepType.ECHO, Map.of("message", "hi", "nested", Map.of("n", 1)),
                List.of(), RetryPolicy.DEFAULT, StepStatus.PENDING, 0, 0, null, null, null, null, null, null), steps.get(0));
        assertEquals(new Step(workflowId, uuid(B), StepType.SLEEP, Map.of("millis", 10),
                List.of(uuid(A)), CUSTOM_RETRY, StepStatus.PENDING, 0, 0, null, null, null, null, null, null), steps.get(1));
        assertEquals(StepType.FLAKY, steps.get(2).type());
        assertEquals(List.of(uuid(B), uuid(C)), steps.get(3).dependsOn());
    }

    @Test
    void storesARepeatedDependencyOnce() {
        WorkflowDefinition definition = new WorkflowDefinition("repeats", List.of(
                step(A, "echo"),
                new StepDefinition(B, "echo", null, List.of(A, A.toUpperCase()), null)));

        UUID workflowId = store.create(definition).id();

        assertEquals(List.of(uuid(A)), store.findSteps(workflowId).get(1).dependsOn());
    }

    @Test
    void keepsTheDefinitionAsSubmitted() {
        WorkflowDefinition definition = diamond("diamond");

        UUID workflowId = store.create(definition).id();

        assertEquals(Optional.of(definition), store.findDefinition(workflowId));
    }

    @Test
    void unknownWorkflowsAreEmptyNotErrors() {
        UUID unknown = UUID.randomUUID();

        assertEquals(Optional.empty(), store.findWorkflow(unknown));
        assertEquals(Optional.empty(), store.findDefinition(unknown));
        assertEquals(List.of(), store.findSteps(unknown));
    }

    @Test
    void aWorkflowThatHasNotRunHasNoExecutions() {
        UUID workflowId = store.create(diamond("diamond")).id();

        assertEquals(List.of(), store.findExecutions(workflowId));
        assertEquals(List.of(), store.findExecutions(UUID.randomUUID()));
    }

    @Test
    void listsNewestFirstWithLimitAndOffset() {
        Workflow oldest = createdMinutesAgo("oldest", 3);
        Workflow middle = createdMinutesAgo("middle", 2);
        Workflow newest = createdMinutesAgo("newest", 1);

        assertEquals(List.of(newest.id(), middle.id(), oldest.id()), ids(store.listWorkflows(10, 0)));
        assertEquals(List.of(newest.id(), middle.id()), ids(store.listWorkflows(2, 0)));
        assertEquals(List.of(oldest.id()), ids(store.listWorkflows(2, 2)));
        assertEquals(List.of(), store.listWorkflows(0, 0));
    }

    @Test
    void rejectsNegativePaging() {
        assertThrows(IllegalArgumentException.class, () -> store.listWorkflows(-1, 0));
        assertThrows(IllegalArgumentException.class, () -> store.listWorkflows(10, -1));
    }

    @Test
    void createIsAllOrNothing() {
        // Bypasses the validator: the dependency points at a step that doesn't exist, which the database rejects
        // only after the workflow and its steps were inserted.
        WorkflowDefinition broken = new WorkflowDefinition("broken", List.of(
                step(A, "echo"),
                new StepDefinition(B, "echo", null, List.of("00000000-0000-0000-0000-0000000000ff"), null)));

        assertThrows(RuntimeException.class, () -> store.create(broken));

        assertEquals(List.of(), store.listWorkflows(10, 0), "nothing from the failed create may remain");
    }

    // --- helpers ---

    /** The brief's shape: A -> (B, C) -> D. */
    private static WorkflowDefinition diamond(String name) {
        return new WorkflowDefinition(name, List.of(
                new StepDefinition(A, "echo", Map.of("message", "hi", "nested", Map.of("n", 1)), null, null),
                new StepDefinition(B, "sleep", Map.of("millis", 10), List.of(A), CUSTOM_RETRY),
                new StepDefinition(C, "flaky", Map.of("failTimes", 1), List.of(A), null),
                new StepDefinition(D, "aggregate", null, List.of(B, C), null)));
    }

    private static StepDefinition step(String id, String type) {
        return new StepDefinition(id, type, null, null, null);
    }

    /** Creates a workflow and backdates it, so list ordering doesn't depend on clock resolution. */
    private Workflow createdMinutesAgo(String name, int minutes) {
        Workflow workflow = store.create(new WorkflowDefinition(name, List.of(step(A, "echo"))));
        PostgresTestDatabase.jdbi().useHandle(handle -> handle
                .createUpdate("UPDATE workflows SET created_at = now() - make_interval(mins => :minutes) WHERE id = :id")
                .bind("minutes", minutes)
                .bind("id", workflow.id())
                .execute());
        return workflow;
    }

    private static List<UUID> ids(List<Workflow> workflows) {
        return workflows.stream().map(Workflow::id).toList();
    }

    private static UUID uuid(String id) {
        return UUID.fromString(id);
    }
}
