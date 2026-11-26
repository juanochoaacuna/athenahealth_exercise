package com.athenahealth.exercise.workflow.work.jdbi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athenahealth.exercise.workflow.definition.RetryPolicy;
import com.athenahealth.exercise.workflow.definition.StepDefinition;
import com.athenahealth.exercise.workflow.definition.StepType;
import com.athenahealth.exercise.workflow.definition.WorkflowDefinition;
import com.athenahealth.exercise.workflow.exception.WorkflowNotRetryableException;
import com.athenahealth.exercise.workflow.store.ExecutionStatus;
import com.athenahealth.exercise.workflow.store.Step;
import com.athenahealth.exercise.workflow.store.StepExecution;
import com.athenahealth.exercise.workflow.store.StepStatus;
import com.athenahealth.exercise.workflow.store.Workflow;
import com.athenahealth.exercise.workflow.store.WorkflowStatus;
import com.athenahealth.exercise.workflow.store.WorkflowStore;
import com.athenahealth.exercise.workflow.store.jdbi.JdbiWorkflowStore;
import com.athenahealth.exercise.workflow.testing.PostgresTestDatabase;
import com.athenahealth.exercise.workflow.work.ClaimedStep;
import com.athenahealth.exercise.workflow.work.WorkSource;
import java.util.ArrayList;
import java.util.Arrays;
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

    private final WorkSource work = new JdbiWorkSource(PostgresTestDatabase.jdbi(), java.time.Duration.ofMinutes(1));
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
            assertEquals(1, step.attempts());
            assertEquals(1, step.roundAttempts());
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
            assertFalse(work.fail(claimed, "too late", false));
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
        void aNonRetryableFailureFailsTheStepAndTheWorkflowWithTheError() {
            UUID workflowId = store.create(single()).id();
            ClaimedStep claimed = work.claim(WORKER).orElseThrow();

            assertTrue(work.fail(claimed, "boom", false));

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

            work.fail(first, "boom", false);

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

            work.fail(b, "first problem", false);
            work.fail(c, "second problem", false);

            assertEquals("step " + B + ": first problem\nstep " + C + ": second problem",
                    store.findWorkflow(workflowId).orElseThrow().error());
        }
    }

    @Nested
    class Retrying {

        /** Long enough that a scheduled retry is never due by itself during a test. */
        private static final long MINUTE = 60_000;

        @Test
        void aRetryableFailureSchedulesTheNextAttemptAfterTheBackoff() {
            UUID workflowId = store.create(single(new RetryPolicy(2, MINUTE, MINUTE, 2.0))).id();
            ClaimedStep claimed = work.claim(WORKER).orElseThrow();

            assertTrue(work.fail(claimed, "boom", true));

            Step step = step(workflowId, A);
            assertEquals(StepStatus.RETRYING, step.status());
            assertEquals("boom", step.error());
            assertNull(step.finishedAt());
            assertEquals(60.0, secondsUntilNextRun(workflowId, A), 1.0);
            Workflow workflow = store.findWorkflow(workflowId).orElseThrow();
            assertEquals(WorkflowStatus.RUNNING, workflow.status());
            assertNull(workflow.error());
            assertEquals(Optional.empty(), work.claim(WORKER), "not before the backoff has passed");
        }

        @Test
        void aDueRetryIsClaimedAsTheNextAttempt() {
            UUID workflowId = store.create(single(new RetryPolicy(2, MINUTE, MINUTE, 2.0))).id();
            ClaimedStep first = work.claim(WORKER).orElseThrow();
            work.fail(first, "boom", true);
            Step failedOnce = step(workflowId, A);
            makeDue(workflowId);

            ClaimedStep second = work.claim("worker-2").orElseThrow();

            assertEquals(2, second.attempt());
            Step step = step(workflowId, A);
            assertEquals(StepStatus.RUNNING, step.status());
            assertEquals(2, step.attempts());
            assertEquals(2, step.roundAttempts());
            assertEquals("worker-2", step.workerId());
            assertNull(step.nextRunAt());
            assertEquals(failedOnce.startedAt(), step.startedAt(), "started_at is the first claim");
        }

        @Test
        void theBackoffGrowsWithEachFailedAttemptUpToItsCap() {
            UUID workflowId = store.create(single(new RetryPolicy(3, 10_000, 15_000, 2.0))).id();

            work.fail(work.claim(WORKER).orElseThrow(), "first", true);
            assertEquals(10.0, secondsUntilNextRun(workflowId, A), 1.0);
            makeDue(workflowId);

            work.fail(work.claim(WORKER).orElseThrow(), "second", true);
            assertEquals(15.0, secondsUntilNextRun(workflowId, A), 1.0, "20 s, capped at 15 s");
        }

        @Test
        void runningOutOfRetriesFailsTheStepAndTheWorkflow() {
            UUID workflowId = store.create(single(new RetryPolicy(1, MINUTE, MINUTE, 2.0))).id();
            work.fail(work.claim(WORKER).orElseThrow(), "first", true);
            makeDue(workflowId);

            assertTrue(work.fail(work.claim(WORKER).orElseThrow(), "second", true));

            Step step = step(workflowId, A);
            assertEquals(StepStatus.FAILED, step.status());
            assertEquals("second", step.error());
            assertEquals(2, step.attempts(), "maxRetries 1 means 2 attempts");
            Workflow workflow = store.findWorkflow(workflowId).orElseThrow();
            assertEquals(WorkflowStatus.FAILED, workflow.status());
            assertEquals("step " + A + ": second", workflow.error());
        }

        @Test
        void withNoRetriesTheFirstFailureIsFinal() {
            UUID workflowId = store.create(single(new RetryPolicy(0, MINUTE, MINUTE, 2.0))).id();

            work.fail(work.claim(WORKER).orElseThrow(), "boom", true);

            assertEquals(StepStatus.FAILED, step(workflowId, A).status());
            assertEquals(WorkflowStatus.FAILED, store.findWorkflow(workflowId).orElseThrow().status());
        }

        @Test
        void aNonRetryableFailureIsFinalEvenWithRetriesLeft() {
            UUID workflowId = store.create(single(new RetryPolicy(5, MINUTE, MINUTE, 2.0))).id();

            work.fail(work.claim(WORKER).orElseThrow(), "bad input", false);

            Step step = step(workflowId, A);
            assertEquals(StepStatus.FAILED, step.status());
            assertEquals(1, step.attempts());
            assertEquals(WorkflowStatus.FAILED, store.findWorkflow(workflowId).orElseThrow().status());
        }

        @Test
        void aStepOfAnAlreadyFailedWorkflowIsNotRetried() {
            UUID workflowId = store.create(diamond()).id();
            work.complete(work.claim(WORKER).orElseThrow(), Map.of());
            ClaimedStep b = work.claim(WORKER).orElseThrow();
            ClaimedStep c = work.claim(WORKER).orElseThrow();
            work.fail(b, "fatal", false);

            assertTrue(work.fail(c, "transient", true));

            assertEquals(StepStatus.FAILED, step(workflowId, C).status(), "its workflow will never run it again");
            assertEquals("step " + B + ": fatal\nstep " + C + ": transient",
                    store.findWorkflow(workflowId).orElseThrow().error());
        }

        @Test
        void succeedingOnALaterAttemptClearsTheError() {
            UUID workflowId = store.create(single(new RetryPolicy(2, MINUTE, MINUTE, 2.0))).id();
            work.fail(work.claim(WORKER).orElseThrow(), "boom", true);
            makeDue(workflowId);

            assertTrue(work.complete(work.claim(WORKER).orElseThrow(), Map.of("ok", true)));

            Step step = step(workflowId, A);
            assertEquals(StepStatus.COMPLETED, step.status());
            assertNull(step.error());
            assertEquals(WorkflowStatus.COMPLETED, store.findWorkflow(workflowId).orElseThrow().status());
        }

        @Test
        void aReportFromAnEarlierAttemptIsRejected() {
            UUID workflowId = store.create(single(new RetryPolicy(2, MINUTE, MINUTE, 2.0))).id();
            ClaimedStep first = work.claim(WORKER).orElseThrow();
            work.fail(first, "boom", true);
            makeDue(workflowId);
            ClaimedStep second = work.claim(WORKER).orElseThrow(); // same worker, later attempt

            assertFalse(work.complete(first, Map.of("stale", true)));
            assertFalse(work.fail(first, "stale", true));
            assertEquals(StepStatus.RUNNING, step(workflowId, A).status());

            assertTrue(work.complete(second, Map.of("fresh", true)));
            assertEquals(Map.of("fresh", true), step(workflowId, A).output());
        }
    }

    @Nested
    class History {

        private static final RetryPolicy TWO_RETRIES = new RetryPolicy(2, 60_000, 60_000, 2.0);

        @Test
        void aClaimOpensAnExecution() {
            UUID workflowId = store.create(single()).id();

            work.claim(WORKER).orElseThrow();

            StepExecution execution = store.findExecutions(workflowId).get(0);
            assertEquals(uuid(A), execution.stepId());
            assertEquals(1, execution.attempt());
            assertEquals(WORKER, execution.workerId());
            assertEquals(ExecutionStatus.RUNNING, execution.status());
            assertNotNull(execution.startedAt());
            assertNull(execution.finishedAt());
            assertEquals(step(workflowId, A).startedAt(), execution.startedAt());
        }

        @Test
        void completingClosesTheExecution() {
            UUID workflowId = store.create(single()).id();

            work.complete(work.claim(WORKER).orElseThrow(), Map.of("answer", 42));

            StepExecution execution = only(store.findExecutions(workflowId));
            assertEquals(ExecutionStatus.COMPLETED, execution.status());
            assertNull(execution.error());
            assertNull(execution.retryable());
            assertNotNull(execution.finishedAt());
        }

        @Test
        void everyAttemptIsRecordedWithItsWorkerAndError() {
            UUID workflowId = store.create(single(TWO_RETRIES)).id();
            work.fail(work.claim(WORKER).orElseThrow(), "first", true);
            makeDue(workflowId);
            work.fail(work.claim("worker-2").orElseThrow(), "second", true);
            makeDue(workflowId);
            work.complete(work.claim("worker-3").orElseThrow(), Map.of());

            List<StepExecution> history = store.findExecutions(workflowId);

            assertEquals(List.of(1, 2, 3), history.stream().map(StepExecution::attempt).toList());
            assertEquals(List.of(WORKER, "worker-2", "worker-3"), history.stream().map(StepExecution::workerId).toList());
            assertEquals(List.of(ExecutionStatus.FAILED, ExecutionStatus.FAILED, ExecutionStatus.COMPLETED),
                    history.stream().map(StepExecution::status).toList());
            assertEquals(Arrays.asList("first", "second", null), history.stream().map(StepExecution::error).toList());
            assertEquals(Arrays.asList(true, true, null), history.stream().map(StepExecution::retryable).toList());
            assertTrue(history.stream().allMatch(execution -> execution.finishedAt() != null));
        }

        @Test
        void aFinalFailureRecordsWhetherItWasRetryable() {
            UUID workflowId = store.create(single(TWO_RETRIES)).id();

            work.fail(work.claim(WORKER).orElseThrow(), "bad input", false);

            StepExecution execution = only(store.findExecutions(workflowId));
            assertEquals(ExecutionStatus.FAILED, execution.status());
            assertEquals("bad input", execution.error());
            assertEquals(false, execution.retryable());
        }

        @Test
        void rejectedReportsLeaveTheHistoryUnchanged() {
            UUID workflowId = store.create(single(TWO_RETRIES)).id();
            ClaimedStep first = work.claim(WORKER).orElseThrow();
            work.fail(first, "boom", true);
            makeDue(workflowId);
            work.claim(WORKER).orElseThrow();
            List<StepExecution> before = store.findExecutions(workflowId);

            assertFalse(work.complete(first, Map.of()));
            assertFalse(work.fail(first, "again", false));

            assertEquals(before, store.findExecutions(workflowId));
            assertEquals(List.of(ExecutionStatus.FAILED, ExecutionStatus.RUNNING),
                    before.stream().map(StepExecution::status).toList());
        }

        @Test
        void listsExecutionsInTheOrderTheyStarted() {
            UUID workflowId = store.create(diamond()).id();
            work.complete(work.claim(WORKER).orElseThrow(), Map.of());
            work.claim(WORKER).orElseThrow();
            work.claim(WORKER).orElseThrow();

            assertEquals(List.of(uuid(A), uuid(B), uuid(C)),
                    store.findExecutions(workflowId).stream().map(StepExecution::stepId).toList());
        }

        private static StepExecution only(List<StepExecution> executions) {
            assertEquals(1, executions.size(), executions.toString());
            return executions.get(0);
        }
    }

    @Nested
    class Leases {

        private static final RetryPolicy TWO_RETRIES = new RetryPolicy(2, 60_000, 60_000, 2.0);

        @Test
        void aClaimLeasesTheStepToItsWorker() {
            UUID workflowId = store.create(single()).id();

            work.claim(WORKER).orElseThrow();

            assertEquals(60.0, leaseSecondsLeft(workflowId, A), 1.0);
        }

        @Test
        void renewingExtendsTheLease() {
            UUID workflowId = store.create(single()).id();
            ClaimedStep claimed = work.claim(WORKER).orElseThrow();
            setLease(workflowId, "5 seconds");

            assertEquals(Set.of(), work.renew(List.of(claimed)));

            assertEquals(60.0, leaseSecondsLeft(workflowId, A), 1.0);
        }

        @Test
        void renewingReportsTheClaimsNoLongerHeld() {
            UUID workflowId = store.create(single(TWO_RETRIES)).id();
            ClaimedStep first = work.claim(WORKER).orElseThrow();
            work.fail(first, "boom", true);
            makeDue(workflowId);
            ClaimedStep second = work.claim(WORKER).orElseThrow();
            ClaimedStep impostor = new ClaimedStep(second.workflowId(), second.stepId(), second.type(),
                    second.input(), second.dependencyOutputs(), "someone-else", second.attempt());

            assertEquals(Set.of(first, impostor), work.renew(List.of(first, second, impostor)));
            assertEquals(Set.of(), work.renew(List.of()));
        }

        @Test
        void recoveryLeavesLiveLeasesAlone() {
            UUID workflowId = store.create(single()).id();
            work.claim(WORKER).orElseThrow();

            assertEquals(0, work.recoverExpired());

            assertEquals(StepStatus.RUNNING, step(workflowId, A).status());
        }

        @Test
        void anExpiredLeaseCanStillBeRenewedUntilItIsRecovered() {
            UUID workflowId = store.create(single()).id();
            ClaimedStep claimed = work.claim(WORKER).orElseThrow();
            setLease(workflowId, "-1 second");

            assertEquals(Set.of(), work.renew(List.of(claimed)));

            assertEquals(0, work.recoverExpired());
        }

        @Test
        void recoveryRecordsTheAttemptAsAbandonedAndSchedulesARetry() {
            UUID workflowId = store.create(single(TWO_RETRIES)).id();
            work.claim(WORKER).orElseThrow();
            setLease(workflowId, "-1 second");

            assertEquals(1, work.recoverExpired());

            Step step = step(workflowId, A);
            assertEquals(StepStatus.RETRYING, step.status());
            assertEquals("lease expired: worker " + WORKER + " stopped renewing it", step.error());
            assertEquals(60.0, secondsUntilNextRun(workflowId, A), 1.0, "the usual backoff");
            assertNull(leaseExpiresAt(workflowId, A));
            StepExecution execution = store.findExecutions(workflowId).get(0);
            assertEquals(ExecutionStatus.ABANDONED, execution.status());
            assertEquals(step.error(), execution.error());
            assertEquals(true, execution.retryable());
            assertNotNull(execution.finishedAt());
            assertEquals(WorkflowStatus.RUNNING, store.findWorkflow(workflowId).orElseThrow().status());

            makeDue(workflowId);
            assertEquals(2, work.claim("worker-2").orElseThrow().attempt(), "an abandoned attempt counts");
        }

        @Test
        void recoveryFailsTheWorkflowWhenNoRetriesAreLeft() {
            UUID workflowId = store.create(single(new RetryPolicy(0, 1_000, 1_000, 1.0))).id();
            work.claim(WORKER).orElseThrow();
            setLease(workflowId, "-1 second");

            assertEquals(1, work.recoverExpired());

            assertEquals(StepStatus.FAILED, step(workflowId, A).status());
            Workflow workflow = store.findWorkflow(workflowId).orElseThrow();
            assertEquals(WorkflowStatus.FAILED, workflow.status());
            assertEquals("step " + A + ": lease expired: worker " + WORKER + " stopped renewing it", workflow.error());
        }

        @Test
        void aLateReportIsAcceptedUntilTheStepIsRecovered() {
            UUID workflowId = store.create(single()).id();
            ClaimedStep claimed = work.claim(WORKER).orElseThrow();
            setLease(workflowId, "-1 second");

            assertTrue(work.complete(claimed, Map.of("late", true)));

            assertEquals(StepStatus.COMPLETED, step(workflowId, A).status());
            assertNull(leaseExpiresAt(workflowId, A), "a finished step holds no lease");
            assertEquals(0, work.recoverExpired());
        }

        @Test
        void aReportAfterRecoveryIsRejected() {
            UUID workflowId = store.create(single(TWO_RETRIES)).id();
            ClaimedStep claimed = work.claim(WORKER).orElseThrow();
            setLease(workflowId, "-1 second");
            work.recoverExpired();

            assertFalse(work.complete(claimed, Map.of()));
            assertFalse(work.fail(claimed, "too late", true));
            assertEquals(Set.of(claimed), work.renew(List.of(claimed)));
            assertEquals(StepStatus.RETRYING, step(workflowId, A).status());
        }

        @Test
        void concurrentRecoveryRecoversEachStepOnce() throws Exception {
            int stepCount = 20;
            UUID workflowId = store.create(independentSteps(stepCount)).id();
            for (int i = 0; i < stepCount; i++) {
                work.claim(WORKER).orElseThrow();
            }
            setLease(workflowId, "-1 second");

            CountDownLatch go = new CountDownLatch(1);
            List<Future<Integer>> recoverers = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                recoverers.add(threads.submit(() -> {
                    go.await();
                    return work.recoverExpired();
                }));
            }
            go.countDown();
            int recovered = 0;
            for (Future<Integer> recoverer : recoverers) {
                recovered += recoverer.get();
            }

            assertEquals(stepCount, recovered);
            List<StepExecution> history = store.findExecutions(workflowId);
            assertEquals(stepCount, history.size(), "one abandoned attempt per step, no more");
            assertTrue(history.stream().allMatch(execution -> execution.status() == ExecutionStatus.ABANDONED));
        }

        private void setLease(UUID workflowId, String fromNow) {
            PostgresTestDatabase.jdbi().useHandle(handle -> handle
                    .createUpdate("""
                            UPDATE steps SET lease_expires_at = now() + CAST(:fromNow AS interval)
                            WHERE workflow_id = :id AND status = 'RUNNING'
                            """)
                    .bind("fromNow", fromNow)
                    .bind("id", workflowId)
                    .execute());
        }

        private double leaseSecondsLeft(UUID workflowId, String stepId) {
            return PostgresTestDatabase.jdbi().withHandle(handle -> handle
                    .createQuery("""
                            SELECT EXTRACT(EPOCH FROM lease_expires_at - now())::float8
                            FROM steps WHERE workflow_id = :workflowId AND step_id = :stepId
                            """)
                    .bind("workflowId", workflowId)
                    .bind("stepId", uuid(stepId))
                    .mapTo(Double.class)
                    .one());
        }

        private java.time.Instant leaseExpiresAt(UUID workflowId, String stepId) {
            return PostgresTestDatabase.jdbi().withHandle(handle -> handle
                    .createQuery("SELECT lease_expires_at FROM steps WHERE workflow_id = :workflowId AND step_id = :stepId")
                    .bind("workflowId", workflowId)
                    .bind("stepId", uuid(stepId))
                    .mapTo(java.time.Instant.class)
                    .findOne()
                    .orElse(null));
        }
    }

    /** {@link WorkflowStore#retry}, driven through real claims and reports. */
    @Nested
    class ManualRetry {

        @Test
        void unknownWorkflowsAreEmpty() {
            assertEquals(Optional.empty(), store.retry(UUID.randomUUID()));
        }

        @Test
        void onlyFailedWorkflowsCanBeRetried() {
            UUID pending = store.create(single()).id();
            assertEquals(WorkflowStatus.PENDING, assertThrows(WorkflowNotRetryableException.class,
                    () -> store.retry(pending)).status());

            ClaimedStep claimed = work.claim(WORKER).orElseThrow();
            assertEquals(WorkflowStatus.RUNNING, assertThrows(WorkflowNotRetryableException.class,
                    () -> store.retry(pending)).status());

            work.complete(claimed, Map.of());
            assertEquals(WorkflowStatus.COMPLETED, assertThrows(WorkflowNotRetryableException.class,
                    () -> store.retry(pending)).status());
        }

        @Test
        void rerunsOnlyWhatDidNotFinish() {
            UUID workflowId = store.create(diamond()).id();
            work.complete(work.claim(WORKER).orElseThrow(), Map.of("a", 1));
            ClaimedStep b = work.claim(WORKER).orElseThrow();
            ClaimedStep c = work.claim(WORKER).orElseThrow();
            work.fail(b, "fatal", false);
            work.complete(c, Map.of("c", 1)); // a running sibling finishes after the failure

            Workflow retried = store.retry(workflowId).orElseThrow();

            assertEquals(WorkflowStatus.RUNNING, retried.status());
            assertNull(retried.error());
            assertNull(retried.finishedAt());
            Step stepB = step(workflowId, B);
            assertEquals(StepStatus.PENDING, stepB.status());
            assertEquals(1, stepB.attempts(), "attempts over its whole life are kept");
            assertEquals(0, stepB.roundAttempts(), "a fresh retry budget");
            assertNull(stepB.error());
            assertNull(stepB.finishedAt());
            assertEquals(StepStatus.COMPLETED, step(workflowId, A).status());
            assertEquals(StepStatus.COMPLETED, step(workflowId, C).status());
            assertEquals(StepStatus.PENDING, step(workflowId, D).status());

            ClaimedStep again = work.claim(WORKER).orElseThrow();
            assertEquals(uuid(B), again.stepId(), "only B runs again");
            assertEquals(2, again.attempt());
            work.complete(again, Map.of("b", 2));
            ClaimedStep d = work.claim(WORKER).orElseThrow();
            assertEquals(Map.of(uuid(B), Map.of("b", 2), uuid(C), Map.of("c", 1)), d.dependencyOutputs());
            work.complete(d, Map.of());

            assertEquals(WorkflowStatus.COMPLETED, store.findWorkflow(workflowId).orElseThrow().status());
            assertEquals(List.of(ExecutionStatus.FAILED, ExecutionStatus.COMPLETED),
                    store.findExecutions(workflowId).stream()
                            .filter(execution -> execution.stepId().equals(uuid(B)))
                            .map(StepExecution::status)
                            .toList(),
                    "history spans both rounds");
        }

        @Test
        void givesAStepLeftWaitingToRetryAFreshBudgetAndRunsItAtOnce() {
            UUID workflowId = store.create(diamond()).id();
            work.complete(work.claim(WORKER).orElseThrow(), Map.of());
            ClaimedStep b = work.claim(WORKER).orElseThrow();
            ClaimedStep c = work.claim(WORKER).orElseThrow();
            work.fail(c, "transient", true); // C waits to retry...
            work.fail(b, "fatal", false);    // ...when B fails the workflow
            assertEquals(StepStatus.RETRYING, step(workflowId, C).status());

            store.retry(workflowId).orElseThrow();

            Step stepC = step(workflowId, C);
            assertEquals(StepStatus.RETRYING, stepC.status());
            assertEquals(0, stepC.roundAttempts());
            List<UUID> claimed = List.of(work.claim(WORKER).orElseThrow().stepId(),
                    work.claim(WORKER).orElseThrow().stepId());
            assertEquals(List.of(uuid(B), uuid(C)), claimed, "both run again, without waiting for C's backoff");
        }

        @Test
        void aStepStillRunningCarriesOnAcrossTheRetry() {
            UUID workflowId = store.create(diamond()).id();
            work.complete(work.claim(WORKER).orElseThrow(), Map.of());
            ClaimedStep b = work.claim(WORKER).orElseThrow();
            ClaimedStep c = work.claim(WORKER).orElseThrow();
            work.fail(b, "fatal", false);

            store.retry(workflowId).orElseThrow();

            assertEquals(StepStatus.RUNNING, step(workflowId, C).status());
            assertTrue(work.complete(c, Map.of()), "its claim is still valid");
        }

        @Test
        void concurrentRetriesRetryOnce() throws Exception {
            UUID workflowId = store.create(single()).id();
            work.fail(work.claim(WORKER).orElseThrow(), "fatal", false);

            CountDownLatch go = new CountDownLatch(1);
            List<Future<Boolean>> retries = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                retries.add(threads.submit(() -> {
                    go.await();
                    try {
                        return store.retry(workflowId).isPresent();
                    } catch (WorkflowNotRetryableException e) {
                        return false;
                    }
                }));
            }
            go.countDown();
            int succeeded = 0;
            for (Future<Boolean> retry : retries) {
                succeeded += retry.get() ? 1 : 0;
            }

            assertEquals(1, succeeded);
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
        return single(null);
    }

    private static WorkflowDefinition single(RetryPolicy retry) {
        return new WorkflowDefinition("single", List.of(new StepDefinition(A, "echo", null, null, retry)));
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

    /** Makes every scheduled retry of the workflow due now, instead of waiting for its backoff. */
    private static void makeDue(UUID workflowId) {
        PostgresTestDatabase.jdbi().useHandle(handle -> handle
                .createUpdate("UPDATE steps SET next_run_at = now() WHERE workflow_id = :id AND status = 'RETRYING'")
                .bind("id", workflowId)
                .execute());
    }

    /** How far away a step's next run is, measured on the database clock. */
    private static double secondsUntilNextRun(UUID workflowId, String stepId) {
        return PostgresTestDatabase.jdbi().withHandle(handle -> handle
                .createQuery("""
                        SELECT EXTRACT(EPOCH FROM next_run_at - now())::float8
                        FROM steps WHERE workflow_id = :workflowId AND step_id = :stepId
                        """)
                .bind("workflowId", workflowId)
                .bind("stepId", uuid(stepId))
                .mapTo(Double.class)
                .one());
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
