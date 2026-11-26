package com.athenahealth.exercise.workflow.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athenahealth.exercise.workflow.LimitsConfiguration;
import com.athenahealth.exercise.workflow.WorkerConfiguration;
import com.athenahealth.exercise.workflow.definition.StepType;
import com.athenahealth.exercise.workflow.exception.NonRetryableStepException;
import com.athenahealth.exercise.workflow.exception.RetryableStepException;
import com.athenahealth.exercise.workflow.steps.StepHandler;
import com.athenahealth.exercise.workflow.steps.StepHandlerRegistry;
import com.athenahealth.exercise.workflow.work.ClaimedStep;
import com.athenahealth.exercise.workflow.worker.FakeWorkSource.Report;
import io.dropwizard.jackson.Jackson;
import io.dropwizard.util.DataSize;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The worker loop against an in-memory work source: no database. */
class WorkerTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final UUID WORKFLOW = UUID.fromString("00000000-0000-0000-0000-000000000001");

    private final FakeWorkSource source = new FakeWorkSource();
    private final List<Worker> started = new ArrayList<>();

    @AfterEach
    void stopWorkers() throws InterruptedException {
        for (Worker worker : started) {
            worker.stop();
        }
    }

    @Test
    void completesAStepWithItsHandlersOutput() throws Exception {
        source.add(step(StepType.ECHO, Map.of("message", "hi")));

        start(config(1));

        Report report = source.awaitReports(1, WAIT).get(0);
        assertEquals("complete", report.kind());
        assertEquals(Map.of("message", "hi"), report.payload());
    }

    @Test
    void failsAStepWhoseHandlerThrows() throws Exception {
        source.add(step(StepType.FLAKY, Map.of("failTimes", 1)));

        start(config(1));

        Report report = source.awaitReports(1, WAIT).get(0);
        assertEquals("fail", report.kind());
        assertEquals("PlannedFailureException: planned failure on attempt 1 of the first 1", report.payload());
        assertTrue(report.retryable(), "flaky's planned failure is retryable");
    }

    @Test
    void reportsWhetherAFailureIsRetryable() throws Exception {
        StepHandler throwsByInput = step -> {
            switch ((String) step.input().get("throw")) {
                case "retryable" -> throw new RetryableStepException("try again");
                case "non-retryable" -> throw new NonRetryableStepException("never works");
                default -> throw new IllegalStateException("unexpected");
            }
        };
        source.add(step(StepType.ECHO, Map.of("throw", "retryable")));
        source.add(step(StepType.ECHO, Map.of("throw", "non-retryable")));
        source.add(step(StepType.ECHO, Map.of("throw", "other")));

        start(new Worker(source, everyTypeHandledBy(throwsByInput), Jackson.newObjectMapper(), config(1),
                new LimitsConfiguration()));

        List<Report> reports = source.awaitReports(3, WAIT);
        assertEquals(List.of("RetryableStepException: try again", "NonRetryableStepException: never works",
                "IllegalStateException: unexpected"), reports.stream().map(Report::payload).toList());
        assertEquals(List.of(true, false, true), reports.stream().map(Report::retryable).toList(),
                "unexpected exceptions are retryable");
    }

    @Test
    void failsAStepWithInvalidInput() throws Exception {
        source.add(step(StepType.SLEEP, Map.of()));

        start(config(1));

        Report report = source.awaitReports(1, WAIT).get(0);
        assertEquals("fail", report.kind());
        assertEquals("InvalidStepInputException: invalid input: millis: is required", report.payload());
        assertFalse(report.retryable());
    }

    @Test
    void failsAStepWhoseOutputIsTooLarge() throws Exception {
        LimitsConfiguration limits = new LimitsConfiguration();
        limits.setMaxPayloadSize(DataSize.bytes(20));
        source.add(step(StepType.ECHO, Map.of("message", "x".repeat(100))));

        start(new Worker(source, StepHandlerRegistry.defaults(limits), Jackson.newObjectMapper(), config(1), limits));

        Report report = source.awaitReports(1, WAIT).get(0);
        assertEquals("fail", report.kind());
        assertEquals("output is 114 bytes; the limit is 20 bytes", report.payload());
        assertFalse(report.retryable(), "the same output would come back every time");
    }

    @Test
    void neverRunsMoreStepsAtOnceThanItsConcurrency() throws Exception {
        AtomicInteger running = new AtomicInteger();
        AtomicInteger mostAtOnce = new AtomicInteger();
        StepHandler slow = step -> {
            mostAtOnce.accumulateAndGet(running.incrementAndGet(), Math::max);
            try {
                Thread.sleep(50);
            } finally {
                running.decrementAndGet();
            }
            return Map.of();
        };
        for (int i = 0; i < 12; i++) {
            source.add(step(StepType.ECHO, Map.of()));
        }

        start(new Worker(source, everyTypeHandledBy(slow), Jackson.newObjectMapper(), config(3), new LimitsConfiguration()));

        assertEquals(12, source.awaitReports(12, WAIT).size());
        assertEquals(3, mostAtOnce.get(), "runs up to, and never more than, 3 steps at once");
    }

    @Test
    void keepsGoingWhenClaimingFails() throws Exception {
        source.failClaims(3);
        source.add(step(StepType.ECHO, Map.of()));

        start(config(1));

        assertEquals("complete", source.awaitReports(1, WAIT).get(0).kind());
    }

    @Test
    void retriesAReportThatFails() throws Exception {
        source.failReports(Worker.REPORT_ATTEMPTS - 1);
        source.add(step(StepType.ECHO, Map.of()));

        start(config(1));

        assertEquals(List.of("complete"), source.awaitReports(1, WAIT).stream().map(Report::kind).toList());
    }

    @Test
    void givesUpReportingAfterTheLastAttemptAndCarriesOn() throws Exception {
        source.failReports(Worker.REPORT_ATTEMPTS);
        ClaimedStep lost = step(StepType.ECHO, Map.of());
        ClaimedStep next = step(StepType.ECHO, Map.of());
        source.add(lost);
        source.add(next);

        start(config(1));

        List<Report> reports = source.awaitReports(1, WAIT);
        assertEquals(List.of(next), reports.stream().map(Report::step).toList(), "only the second step is reported");
    }

    @Test
    void carriesOnWhenAReportIsRejected() throws Exception {
        source.rejectReports();
        source.add(step(StepType.ECHO, Map.of()));
        source.add(step(StepType.ECHO, Map.of()));

        start(config(1));

        assertEquals(2, source.awaitReports(2, WAIT).size());
    }

    @Test
    void stoppingLetsRunningStepsFinish() throws Exception {
        source.add(step(StepType.SLEEP, Map.of("millis", 300)));
        WorkerConfiguration config = config(1);
        config.setShutdownGracePeriod(io.dropwizard.util.Duration.seconds(5));
        Worker worker = start(config);
        source.awaitClaims(1, WAIT);

        worker.stop();

        assertEquals(List.of("complete"), source.reports().stream().map(Report::kind).toList());
    }

    @Test
    void stoppingInterruptsStepsStillRunningAfterTheGracePeriodAndLeavesThemUnreported() throws Exception {
        source.add(step(StepType.SLEEP, Map.of("millis", 60_000)));
        WorkerConfiguration config = config(1);
        config.setShutdownGracePeriod(io.dropwizard.util.Duration.milliseconds(200));
        Worker worker = start(config);
        source.awaitClaims(1, WAIT);

        long stopping = System.nanoTime();
        worker.stop();

        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - stopping) < 3, "stop must not wait for the step");
        assertEquals(List.of(), source.reports(), "an interrupted step is neither completed nor failed");
    }

    @Test
    void stopsPromptlyWhenIdle() throws Exception {
        WorkerConfiguration config = config(2);
        config.setPollInterval(io.dropwizard.util.Duration.seconds(30));
        Worker worker = start(config);
        Thread.sleep(100);

        long stopping = System.nanoTime();
        worker.stop();

        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopping) < 1_000,
                "idle loops must wake up instead of finishing their poll wait");
    }

    @Test
    void renewsTheLeasesOfRunningStepsAndRecoversExpiredOnes() throws Exception {
        ClaimedStep slow = step(StepType.SLEEP, Map.of("millis", 300));
        source.add(slow);

        start(config(1));

        assertEquals("complete", source.awaitReports(1, WAIT).get(0).kind());
        List<Set<ClaimedStep>> renewals = source.renewals();
        assertTrue(renewals.size() >= 3, "renewed every 20 ms during a 300 ms step: " + renewals.size());
        assertTrue(renewals.stream().allMatch(claims -> claims.equals(Set.of(slow))), renewals.toString());
        assertTrue(source.recoveryCount() >= 3, "recovery runs on every tick: " + source.recoveryCount());
    }

    @Test
    void stopsRenewingAStepOnceItIsReported() throws Exception {
        source.add(step(StepType.ECHO, Map.of()));
        start(config(1));
        source.awaitReports(1, WAIT);
        int renewalsSoFar = source.renewals().size();

        Thread.sleep(100);

        assertEquals(renewalsSoFar, source.renewals().size(), "nothing is running, so nothing is renewed");
    }

    @Test
    void dropsAStepWhoseLeaseIsLostAndCarriesOn() throws Exception {
        source.loseLeases();
        ClaimedStep next = step(StepType.ECHO, Map.of());
        source.add(step(StepType.SLEEP, Map.of("millis", 60_000)));
        source.add(next);

        start(config(1));

        List<Report> reports = source.awaitReports(1, WAIT);
        assertEquals(List.of(next), reports.stream().map(Report::step).toList(),
                "the sleep step is interrupted and not reported; the loop goes on to the next step");
    }

    @Test
    void dropsAStepWhenRenewalsFailForTooLong() throws Exception {
        source.failRenewals(Integer.MAX_VALUE);
        WorkerConfiguration config = config(1);
        config.setLeaseDuration(io.dropwizard.util.Duration.milliseconds(200));
        config.setRenewInterval(io.dropwizard.util.Duration.milliseconds(50));
        ClaimedStep next = step(StepType.ECHO, Map.of());
        source.add(step(StepType.SLEEP, Map.of("millis", 60_000)));
        source.add(next);

        start(config);

        List<Report> reports = source.awaitReports(1, WAIT);
        assertEquals(List.of(next), reports.stream().map(Report::step).toList());
    }

    @Test
    void keepsAStepWhenARenewalFailsOnlyBriefly() throws Exception {
        source.failRenewals(2);
        source.add(step(StepType.SLEEP, Map.of("millis", 300)));

        start(config(1)); // 2 s lease, renewed every 20 ms: two failures are far from losing it

        assertEquals(List.of("complete"), source.awaitReports(1, WAIT).stream().map(Report::kind).toList());
    }

    @Test
    void usesTheConfiguredIdOrGeneratesOne() {
        WorkerConfiguration named = config(1);
        named.setId("worker-7");
        assertEquals("worker-7", worker(named).id());

        WorkerConfiguration unnamed = config(1);
        unnamed.setId(" ");
        assertTrue(worker(unnamed).id().matches(".+-[0-9a-f]{6}"), worker(unnamed).id());
    }

    // --- helpers ---

    private static WorkerConfiguration config(int concurrency) {
        WorkerConfiguration config = new WorkerConfiguration();
        config.setConcurrency(concurrency);
        config.setPollInterval(io.dropwizard.util.Duration.milliseconds(10));
        config.setErrorBackoff(io.dropwizard.util.Duration.milliseconds(10));
        config.setLeaseDuration(io.dropwizard.util.Duration.seconds(2));
        config.setRenewInterval(io.dropwizard.util.Duration.milliseconds(20));
        return config;
    }

    private Worker worker(WorkerConfiguration config) {
        LimitsConfiguration limits = new LimitsConfiguration();
        return new Worker(source, StepHandlerRegistry.defaults(limits), Jackson.newObjectMapper(), config, limits);
    }

    private Worker start(WorkerConfiguration config) {
        return start(worker(config));
    }

    private Worker start(Worker worker) {
        started.add(worker);
        worker.start();
        return worker;
    }

    private static ClaimedStep step(StepType type, Map<String, Object> input) {
        return new ClaimedStep(WORKFLOW, UUID.randomUUID(), type, input, Map.of(), "test-worker", 1);
    }

    private static StepHandlerRegistry everyTypeHandledBy(StepHandler handler) {
        Map<StepType, StepHandler> handlers = new EnumMap<>(StepType.class);
        for (StepType type : StepType.values()) {
            handlers.put(type, handler);
        }
        return new StepHandlerRegistry(handlers);
    }
}
