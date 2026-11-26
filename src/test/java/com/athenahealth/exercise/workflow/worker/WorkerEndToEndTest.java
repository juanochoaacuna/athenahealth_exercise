package com.athenahealth.exercise.workflow.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athenahealth.exercise.workflow.LimitsConfiguration;
import com.athenahealth.exercise.workflow.WorkerConfiguration;
import com.athenahealth.exercise.workflow.definition.StepDefinition;
import com.athenahealth.exercise.workflow.definition.WorkflowDefinition;
import com.athenahealth.exercise.workflow.steps.StepHandlerRegistry;
import com.athenahealth.exercise.workflow.store.Step;
import com.athenahealth.exercise.workflow.store.StepStatus;
import com.athenahealth.exercise.workflow.store.Workflow;
import com.athenahealth.exercise.workflow.store.WorkflowStatus;
import com.athenahealth.exercise.workflow.store.WorkflowStore;
import com.athenahealth.exercise.workflow.store.jdbi.JdbiWorkflowStore;
import com.athenahealth.exercise.workflow.testing.PostgresTestDatabase;
import com.athenahealth.exercise.workflow.work.jdbi.JdbiWorkSource;
import io.dropwizard.jackson.Jackson;
import io.dropwizard.util.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A real worker, real handlers and a real PostgreSQL running whole workflows. */
class WorkerEndToEndTest {

    private static final String A = "00000000-0000-0000-0000-00000000000a";
    private static final String B = "00000000-0000-0000-0000-00000000000b";
    private static final String C = "00000000-0000-0000-0000-00000000000c";
    private static final String D = "00000000-0000-0000-0000-00000000000d";
    private static final String E = "00000000-0000-0000-0000-00000000000e";

    private final WorkflowStore store = new JdbiWorkflowStore(PostgresTestDatabase.jdbi());
    private Worker worker;

    @BeforeEach
    void startWorker() {
        PostgresTestDatabase.truncateAll();
        WorkerConfiguration config = new WorkerConfiguration();
        config.setId("e2e-worker");
        config.setConcurrency(4);
        config.setPollInterval(Duration.milliseconds(50));
        LimitsConfiguration limits = new LimitsConfiguration();
        worker = new Worker(new JdbiWorkSource(PostgresTestDatabase.jdbi()), StepHandlerRegistry.defaults(limits),
                Jackson.newObjectMapper(), config, limits);
        worker.start();
    }

    @AfterEach
    void stopWorker() throws InterruptedException {
        worker.stop();
    }

    @Test
    void runsTheBriefsWorkflowWithBAndCInParallel() throws Exception {
        // A (fetch) -> B (process), C (validate) -> D (aggregate) -> E (publish)
        UUID id = store.create(new WorkflowDefinition("brief", List.of(
                new StepDefinition(A, "echo", Map.of("records", 3), null, null),
                new StepDefinition(B, "sleep", Map.of("millis", 500), List.of(A), null),
                new StepDefinition(C, "sleep", Map.of("millis", 500), List.of(A), null),
                new StepDefinition(D, "aggregate", null, List.of(B, C), null),
                new StepDefinition(E, "echo", Map.of("published", true), List.of(D), null)))).id();

        Workflow workflow = awaitFinished(id);

        assertEquals(WorkflowStatus.COMPLETED, workflow.status());
        List<Step> steps = store.findSteps(id);
        assertTrue(steps.stream().allMatch(step -> step.status() == StepStatus.COMPLETED), steps.toString());
        assertTrue(steps.stream().allMatch(step -> "e2e-worker".equals(step.workerId())), steps.toString());

        Step b = step(steps, B);
        Step c = step(steps, C);
        assertTrue(b.startedAt().isBefore(c.finishedAt()) && c.startedAt().isBefore(b.finishedAt()),
                "B and C must overlap: B %s..%s, C %s..%s"
                        .formatted(b.startedAt(), b.finishedAt(), c.startedAt(), c.finishedAt()));
        assertEquals(2, step(steps, D).output().get("count"));
        assertEquals(Map.of("published", true), step(steps, E).output());
    }

    @Test
    void aFailingStepFailsTheWorkflow() throws Exception {
        UUID id = store.create(new WorkflowDefinition("fails", List.of(
                new StepDefinition(A, "flaky", Map.of("failTimes", 1), null, null),
                new StepDefinition(B, "echo", null, List.of(A), null)))).id();

        Workflow workflow = awaitFinished(id);

        assertEquals(WorkflowStatus.FAILED, workflow.status());
        assertEquals("step " + A + ": PlannedFailureException: planned failure on attempt 1 of the first 1",
                workflow.error());
        assertEquals(StepStatus.PENDING, step(store.findSteps(id), B).status(), "B never starts");
    }

    private Workflow awaitFinished(UUID id) throws InterruptedException {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(20).toNanos();
        while (true) {
            Workflow workflow = store.findWorkflow(id).orElseThrow();
            if (workflow.status() == WorkflowStatus.COMPLETED || workflow.status() == WorkflowStatus.FAILED) {
                return workflow;
            }
            if (System.nanoTime() > deadline) {
                throw new AssertionError("workflow still " + workflow.status() + ": " + store.findSteps(id));
            }
            Thread.sleep(50);
        }
    }

    private static Step step(List<Step> steps, String id) {
        return steps.stream().filter(step -> step.stepId().equals(UUID.fromString(id))).findFirst().orElseThrow();
    }
}
