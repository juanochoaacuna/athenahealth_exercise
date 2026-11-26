package com.athenahealth.exercise.workflow.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athenahealth.exercise.workflow.LimitsConfiguration;
import com.athenahealth.exercise.workflow.WorkerConfiguration;
import com.athenahealth.exercise.workflow.definition.RetryPolicy;
import com.athenahealth.exercise.workflow.definition.StepDefinition;
import com.athenahealth.exercise.workflow.definition.WorkflowDefinition;
import com.athenahealth.exercise.workflow.steps.StepHandlerRegistry;
import com.athenahealth.exercise.workflow.store.ExecutionStatus;
import com.athenahealth.exercise.workflow.store.Step;
import com.athenahealth.exercise.workflow.store.StepExecution;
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
    /** Two retries, 20 ms apart, so retry tests take milliseconds. */
    private static final RetryPolicy FAST_RETRIES = new RetryPolicy(2, 20, 20, 1.0);

    private final WorkflowStore store = new JdbiWorkflowStore(PostgresTestDatabase.jdbi());
    private Worker worker;

    @BeforeEach
    void startWorker() {
        PostgresTestDatabase.truncateAll();
        worker = newWorker();
        worker.start();
    }

    private static Worker newWorker() {
        WorkerConfiguration config = new WorkerConfiguration();
        config.setId("e2e-worker");
        config.setConcurrency(4);
        config.setPollInterval(Duration.milliseconds(50));
        config.setLeaseDuration(Duration.seconds(2));
        config.setRenewInterval(Duration.milliseconds(100));
        LimitsConfiguration limits = new LimitsConfiguration();
        return new Worker(new JdbiWorkSource(PostgresTestDatabase.jdbi(), config.getLeaseDuration().toJavaDuration()),
                StepHandlerRegistry.defaults(limits), Jackson.newObjectMapper(), config, limits);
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
    void aFlakyStepSucceedsAfterRetries() throws Exception {
        UUID id = store.create(new WorkflowDefinition("retries", List.of(
                new StepDefinition(A, "flaky", Map.of("failTimes", 2), null, FAST_RETRIES),
                new StepDefinition(B, "echo", Map.of("after", "A"), List.of(A), null)))).id();

        Workflow workflow = awaitFinished(id);

        assertEquals(WorkflowStatus.COMPLETED, workflow.status());
        Step a = step(store.findSteps(id), A);
        assertEquals(3, a.attempts(), "two planned failures, then success");
        assertEquals(Map.of("attempt", 3), a.output());
        assertNull(a.error());
        List<StepExecution> history = store.findExecutions(id);
        assertEquals(List.of(ExecutionStatus.FAILED, ExecutionStatus.FAILED, ExecutionStatus.COMPLETED,
                        ExecutionStatus.COMPLETED),
                history.stream().map(StepExecution::status).toList(), "A three times, then B");
        assertEquals("PlannedFailureException: planned failure on attempt 1 of the first 2", history.get(0).error());
        assertTrue(history.stream().allMatch(execution -> "e2e-worker".equals(execution.workerId())));
    }

    @Test
    void aStepThatRunsOutOfRetriesFailsTheWorkflow() throws Exception {
        UUID id = store.create(new WorkflowDefinition("fails", List.of(
                new StepDefinition(A, "flaky", Map.of("failTimes", 5), null, FAST_RETRIES),
                new StepDefinition(B, "echo", null, List.of(A), null)))).id();

        Workflow workflow = awaitFinished(id);

        assertEquals(WorkflowStatus.FAILED, workflow.status());
        assertEquals("step " + A + ": PlannedFailureException: planned failure on attempt 3 of the first 5",
                workflow.error());
        assertEquals(3, step(store.findSteps(id), A).attempts(), "maxRetries 2 means 3 attempts");
        assertEquals(StepStatus.PENDING, step(store.findSteps(id), B).status(), "B never starts");
    }

    @Test
    void aNonRetryableFailureFailsTheWorkflowWithoutRetrying() throws Exception {
        // Stored without validation, so the bad input is only caught when the step runs.
        UUID id = store.create(new WorkflowDefinition("bad input", List.of(
                new StepDefinition(A, "sleep", Map.of(), null, FAST_RETRIES)))).id();

        Workflow workflow = awaitFinished(id);

        assertEquals(WorkflowStatus.FAILED, workflow.status());
        assertEquals("step " + A + ": InvalidStepInputException: invalid input: millis: is required", workflow.error());
        assertEquals(1, step(store.findSteps(id), A).attempts());
    }

    @Test
    void aStepWhoseWorkerDiedIsRecoveredAndTheWorkflowFinishes() throws Exception {
        worker.stop(); // so the dead worker below gets step A
        UUID id = store.create(new WorkflowDefinition("crash", List.of(
                new StepDefinition(A, "echo", Map.of("n", 1), null, FAST_RETRIES),
                new StepDefinition(B, "echo", null, List.of(A), null)))).id();
        // Claims A with a short lease, then "dies": never renews, never reports.
        new JdbiWorkSource(PostgresTestDatabase.jdbi(), java.time.Duration.ofMillis(300)).claim("dead-worker")
                .orElseThrow();

        worker = newWorker();
        worker.start();
        Workflow workflow = awaitFinished(id);

        assertEquals(WorkflowStatus.COMPLETED, workflow.status());
        List<StepExecution> historyOfA = store.findExecutions(id).stream()
                .filter(execution -> execution.stepId().equals(UUID.fromString(A)))
                .toList();
        assertEquals(List.of(ExecutionStatus.ABANDONED, ExecutionStatus.COMPLETED),
                historyOfA.stream().map(StepExecution::status).toList());
        assertEquals(List.of("dead-worker", "e2e-worker"), historyOfA.stream().map(StepExecution::workerId).toList());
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
