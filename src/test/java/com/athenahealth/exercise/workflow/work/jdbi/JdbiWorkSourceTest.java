package com.athenahealth.exercise.workflow.work.jdbi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athenahealth.exercise.workflow.definition.StepDefinition;
import com.athenahealth.exercise.workflow.definition.StepType;
import com.athenahealth.exercise.workflow.definition.WorkflowDefinition;
import com.athenahealth.exercise.workflow.store.Step;
import com.athenahealth.exercise.workflow.store.StepStatus;
import com.athenahealth.exercise.workflow.store.Workflow;
import com.athenahealth.exercise.workflow.store.WorkflowStatus;
import com.athenahealth.exercise.workflow.store.WorkflowStore;
import com.athenahealth.exercise.workflow.store.jdbi.JdbiWorkflowStore;
import com.athenahealth.exercise.workflow.testing.PostgresTestDatabase;
import com.athenahealth.exercise.workflow.work.ClaimedStep;
import com.athenahealth.exercise.workflow.work.WorkSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** Runs against a real PostgreSQL (see {@link PostgresTestDatabase}). */
class JdbiWorkSourceTest {

    private static final String A = "00000000-0000-0000-0000-00000000000a";
    private static final String B = "00000000-0000-0000-0000-00000000000b";
    private static final String C = "00000000-0000-0000-0000-00000000000c";
    private static final String D = "00000000-0000-0000-0000-00000000000d";
    private static final String WORKER = "worker-1";

    private final WorkSource work = new JdbiWorkSource(PostgresTestDatabase.jdbi());
    private final WorkflowStore store = new JdbiWorkflowStore(PostgresTestDatabase.jdbi());
    private final ExecutorService threads = Executors.newFixedThreadPool(8);

    @BeforeEach
    void cleanDatabase() {
        PostgresTestDatabase.truncateAll();
    }

    @AfterEach
    void stopThreads() {
        threads.shutdownNow();
    }

    @Test
    void claimsNothingWhenThereIsNoWork() {
        assertEquals(Optional.empty(), work.claim(WORKER));
    }

    @Nested
    class Claiming {

        @Test
        void firstClaimStartsTheStepAndTheWorkflow() {
            UUID workflowId = store.create(diamond()).id();

            ClaimedStep claimed = work.claim(WORKER).orElseThrow();

            assertEquals(new ClaimedStep(workflowId, uuid(A), StepType.ECHO, Map.of("message", "fetch"), Map.of(), WORKER, 1),
                    claimed);
            Step step = step(workflowId, A);
            assertEquals(StepStatus.RUNNING, step.status());
            assertEquals(WORKER, step.workerId());
            assertNotNull(step.startedAt());
            Workflow workflow = store.findWorkflow(workflowId).orElseThrow();
            assertEquals(WorkflowStatus.RUNNING, workflow.status());
            assertNotNull(workflow.startedAt());
        }

        @Test
        void followsDependenciesThroughTheDiamond() {
            UUID workflowId = store.create(diamond()).id();

            ClaimedStep a = work.claim(WORKER).orElseThrow();
            assertEquals(Optional.empty(), work.claim(WORKER), "B and C wait for A");

            work.complete(a, Map.of("fetched", 3));
            ClaimedStep first = work.claim(WORKER).orElseThrow();
            ClaimedStep second = work.claim(WORKER).orElseThrow();
            assertEquals(Set.of(uuid(B), uuid(C)), Set.of(first.stepId(), second.stepId()), "B and C run in parallel");
            assertEquals(Map.of(uuid(A), Map.of("fetched", 3)), first.dependencyOutputs());
            assertEquals(Optional.empty(), work.claim(WORKER), "D waits for both B and C");

            work.complete(first, Map.of("from", first.stepId().toString()));
            assertEquals(Optional.empty(), work.claim(WORKER), "D still waits for the other one");

            work.complete(second, Map.of("from", second.stepId().toString()));
            ClaimedStep d = work.claim(WORKER).orElseThrow();
            assertEquals(uuid(D), d.stepId());
            assertEquals(Map.of(uuid(B), Map.of("from", B), uuid(C), Map.of("from", C)), d.dependencyOutputs());

            assertTrue(work.complete(d, Map.of("total", 2)));
            Workflow workflow = store.findWorkflow(workflowId).orElseThrow();
            assertEquals(WorkflowStatus.COMPLETED, workflow.status());
            assertNotNull(workflow.finishedAt());
            assertEquals(Optional.empty(), work.claim(WORKER));
        }

        @Test
        void oldestWorkflowGoesFirst() {
            UUID newer = createdMinutesAgo(1);
            UUID older = createdMinutesAgo(5);

            assertEquals(older, work.claim(WORKER).orElseThrow().workflowId());
            assertEquals(newer, work.claim(WORKER).orElseThrow().workflowId());
        }

        @Test
        void concurrentClaimersNeverGetTheSameStep() throws Exception {
            int stepCount = 40;
            store.create(independentSteps(stepCount));

            List<Future<List<UUID>>> claimers = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                claimers.add(threads.submit(claimUntilEmpty("claimer-" + i)));
            }
            List<UUID> claimed = new ArrayList<>();
            for (Future<List<UUID>> claimer : claimers) {
                claimed.addAll(claimer.get());
            }

            assertEquals(stepCount, claimed.size(), "every step claimed");
            assertEquals(stepCount, new HashSet<>(claimed).size(), "no step claimed twice");
        }
    }

    @Nested
    class Completing {

        @Test
        void storesTheOutput() {
            UUID workflowId = store.create(single()).id();
            ClaimedStep claimed = work.claim(WORKER).orElseThrow();

            assertTrue(work.complete(claimed, Map.of("answer", 42)));

            Step step = step(workflowId, A);
            assertEquals(StepStatus.COMPLETED, step.status());
            assertEquals(Map.of("answer", 42), step.output());
            assertNotNull(step.finishedAt());
        }

        @Test
        void reportingTwiceIsRejectedTheSecondTime() {
            store.create(single());
            ClaimedStep claimed = work.claim(WORKER).orElseThrow();

            assertTrue(work.complete(claimed, Map.of()));
            assertFalse(work.complete(claimed, Map.of()));
            assertFalse(work.fail(claimed, "too late"));
        }

        @Test
        void aClaimHeldByAnotherWorkerIsRejected() {
            store.create(single());
            ClaimedStep claimed = work.claim(WORKER).orElseThrow();
            ClaimedStep impostor = new ClaimedStep(claimed.workflowId(), claimed.stepId(), claimed.type(),
                    claimed.input(), claimed.dependencyOutputs(), "someone-else", claimed.attempt());

            assertFalse(work.complete(impostor, Map.of()));
            assertEquals(StepStatus.RUNNING, step(claimed.workflowId(), A).status());
        }

        @Test
        void lastStepsFinishingTogetherStillCompleteTheWorkflow() throws Exception {
            // Repeated, because a race only shows up some of the time.
            for (int round = 0; round < 10; round++) {
                UUID workflowId = store.create(independentSteps(8)).id();
                List<ClaimedStep> claimed = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    claimed.add(work.claim(WORKER).orElseThrow());
                }

                CountDownLatch go = new CountDownLatch(1);
                List<Future<Boolean>> completions = new ArrayList<>();
                for (ClaimedStep step : claimed) {
                    completions.add(threads.submit(() -> {
                        go.await();
                        return work.complete(step, Map.of());
                    }));
                }
                go.countDown();
                for (Future<Boolean> completion : completions) {
                    assertTrue(completion.get());
                }

                assertEquals(WorkflowStatus.COMPLETED, store.findWorkflow(workflowId).orElseThrow().status(),
                        "round " + round);
            }
        }
    }

    @Nested
    class Failing {

        @Test
        void failsTheStepAndTheWorkflowWithTheError() {
            UUID workflowId = store.create(single()).id();
            ClaimedStep claimed = work.claim(WORKER).orElseThrow();

            assertTrue(work.fail(claimed, "boom"));

            Step step = step(workflowId, A);
            assertEquals(StepStatus.FAILED, step.status());
            assertEquals("boom", step.error());
            assertNotNull(step.finishedAt());
            Workflow workflow = store.findWorkflow(workflowId).orElseThrow();
            assertEquals(WorkflowStatus.FAILED, workflow.status());
            assertEquals("step " + A + ": boom", workflow.error());
            assertNotNull(workflow.finishedAt());
        }

        @Test
        void stopsNewClaimsButLetsRunningStepsFinish() {
            UUID workflowId = store.create(diamond()).id();
            work.complete(work.claim(WORKER).orElseThrow(), Map.of());
            ClaimedStep first = work.claim(WORKER).orElseThrow();
            ClaimedStep second = work.claim(WORKER).orElseThrow();

            work.fail(first, "boom");

            assertEquals(Optional.empty(), work.claim(WORKER), "D is never started");
            assertTrue(work.complete(second, Map.of("late", true)), "a running sibling may still finish");
            assertEquals(StepStatus.COMPLETED, step(workflowId, second.stepId().toString()).status());
            assertEquals(WorkflowStatus.FAILED, store.findWorkflow(workflowId).orElseThrow().status());
        }

        @Test
        void workflowErrorListsEveryFailedStep() {
            UUID workflowId = store.create(diamond()).id();
            work.complete(work.claim(WORKER).orElseThrow(), Map.of());
            // Within a workflow, ready steps are claimed in step id order.
            ClaimedStep b = work.claim(WORKER).orElseThrow();
            ClaimedStep c = work.claim(WORKER).orElseThrow();
            assertEquals(List.of(uuid(B), uuid(C)), List.of(b.stepId(), c.stepId()));

            work.fail(b, "first problem");
            work.fail(c, "second problem");

            assertEquals("step " + B + ": first problem\nstep " + C + ": second problem",
                    store.findWorkflow(workflowId).orElseThrow().error());
        }
    }

    // --- helpers ---

    /** The brief's shape: A -> (B, C) -> D. */
    private static WorkflowDefinition diamond() {
        return new WorkflowDefinition("diamond", List.of(
                new StepDefinition(A, "echo", Map.of("message", "fetch"), null, null),
                new StepDefinition(B, "echo", null, List.of(A), null),
                new StepDefinition(C, "echo", null, List.of(A), null),
                new StepDefinition(D, "aggregate", null, List.of(B, C), null)));
    }

    private static WorkflowDefinition single() {
        return new WorkflowDefinition("single", List.of(new StepDefinition(A, "echo", null, null, null)));
    }

    private static WorkflowDefinition independentSteps(int count) {
        List<StepDefinition> steps = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            steps.add(new StepDefinition(UUID.randomUUID().toString(), "echo", null, null, null));
        }
        return new WorkflowDefinition("independent", steps);
    }

    private Callable<List<UUID>> claimUntilEmpty(String workerId) {
        return () -> {
            List<UUID> claimed = Collections.synchronizedList(new ArrayList<>());
            for (Optional<ClaimedStep> next = work.claim(workerId); next.isPresent(); next = work.claim(workerId)) {
                claimed.add(next.get().stepId());
            }
            return claimed;
        };
    }

    private UUID createdMinutesAgo(int minutes) {
        UUID id = store.create(single()).id();
        PostgresTestDatabase.jdbi().useHandle(handle -> handle
                .createUpdate("UPDATE workflows SET created_at = now() - make_interval(mins => :minutes) WHERE id = :id")
                .bind("minutes", minutes)
                .bind("id", id)
                .execute());
        return id;
    }

    private Step step(UUID workflowId, String stepId) {
        return store.findSteps(workflowId).stream()
                .filter(step -> step.stepId().equals(uuid(stepId)))
                .findFirst()
                .orElseThrow();
    }

    private static UUID uuid(String id) {
        return UUID.fromString(id);
    }
}
