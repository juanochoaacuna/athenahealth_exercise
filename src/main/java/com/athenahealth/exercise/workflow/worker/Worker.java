package com.athenahealth.exercise.workflow.worker;

import com.athenahealth.exercise.workflow.LimitsConfiguration;
import com.athenahealth.exercise.workflow.WorkerConfiguration;
import com.athenahealth.exercise.workflow.exception.StepFailureException;
import com.athenahealth.exercise.workflow.steps.StepHandlerRegistry;
import com.athenahealth.exercise.workflow.work.ClaimedStep;
import com.athenahealth.exercise.workflow.work.WorkSource;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dropwizard.lifecycle.Managed;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs workflow steps: {@code concurrency} identical loops, each claiming a ready step from the {@link WorkSource},
 * running it with its handler, and reporting the outcome. A loop with nothing to do waits {@code pollInterval} and
 * looks again; when the work source fails, it waits {@code errorBackoff} and keeps going.
 *
 * <p>Each claimed step is leased to this worker. A separate lease-keeper thread renews the leases of all running
 * steps every {@code renewInterval}, in one call, and on the same tick recovers steps whose lease expired (their
 * worker crashed or lost the work source). A step whose lease is lost is dropped: its thread is interrupted and its
 * outcome is not reported, since another worker may already be running it. The lease counts as lost when the work
 * source says so, or when renewals keep failing and the lease would expire before the next try (measured on this
 * process's clock, conservatively).
 *
 * <p>On {@link #stop()}: no new steps are claimed, running steps get {@code shutdownGracePeriod} to finish, and any
 * still running after that are interrupted and left {@code RUNNING}, not failed: being stopped isn't the step's
 * fault. Their leases are no longer renewed, so they expire and another worker recovers the steps.
 */
public final class Worker implements Managed {

    private static final Logger LOG = LoggerFactory.getLogger(Worker.class);
    /** Reporting an outcome is attempted this many times before giving up. */
    static final int REPORT_ATTEMPTS = 3;
    private static final Duration FIRST_REPORT_RETRY_DELAY = Duration.ofMillis(200);
    /** After the grace period, how long interrupted steps get to unwind. */
    private static final Duration INTERRUPT_WAIT = Duration.ofSeconds(2);

    private final WorkSource workSource;
    private final StepHandlerRegistry stepHandlers;
    private final ObjectMapper objectMapper;
    private final String id;
    private final int concurrency;
    private final Duration pollInterval;
    private final Duration errorBackoff;
    private final Duration shutdownGracePeriod;
    private final long maxOutputBytes;
    private final Duration leaseDuration;
    private final Duration renewInterval;

    private final CountDownLatch stopping = new CountDownLatch(1);
    /** The steps being run right now, with the state of their leases. */
    private final Map<ClaimedStep, Lease> running = new ConcurrentHashMap<>();
    private ExecutorService loops;
    private ScheduledExecutorService leaseKeeper;

    public Worker(WorkSource workSource, StepHandlerRegistry stepHandlers, ObjectMapper objectMapper,
                  WorkerConfiguration worker, LimitsConfiguration limits) {
        this.workSource = Objects.requireNonNull(workSource);
        this.stepHandlers = Objects.requireNonNull(stepHandlers);
        this.objectMapper = Objects.requireNonNull(objectMapper);
        this.id = worker.getId() == null || worker.getId().isBlank() ? defaultId() : worker.getId();
        this.concurrency = worker.getConcurrency();
        this.pollInterval = worker.getPollInterval().toJavaDuration();
        this.errorBackoff = worker.getErrorBackoff().toJavaDuration();
        this.shutdownGracePeriod = worker.getShutdownGracePeriod().toJavaDuration();
        this.maxOutputBytes = limits.getMaxPayloadSize().toBytes();
        this.leaseDuration = worker.getLeaseDuration().toJavaDuration();
        this.renewInterval = worker.getRenewInterval().toJavaDuration();
    }

    public String id() {
        return id;
    }

    @Override
    public synchronized void start() {
        if (loops != null) {
            throw new IllegalStateException("worker already started");
        }
        AtomicInteger threadNumber = new AtomicInteger();
        loops = Executors.newFixedThreadPool(concurrency,
                runnable -> new Thread(runnable, "worker-loop-" + threadNumber.incrementAndGet()));
        for (int i = 0; i < concurrency; i++) {
            loops.submit(this::loop);
        }
        leaseKeeper = Executors.newSingleThreadScheduledExecutor(runnable -> new Thread(runnable, "lease-keeper"));
        leaseKeeper.scheduleWithFixedDelay(this::keepLeases,
                renewInterval.toMillis(), renewInterval.toMillis(), TimeUnit.MILLISECONDS);
        LOG.info("Worker {} running {} step(s) at a time; leases of {} ms renewed every {} ms",
                id, concurrency, leaseDuration.toMillis(), renewInterval.toMillis());
    }

    @Override
    public synchronized void stop() throws InterruptedException {
        if (loops == null) {
            return;
        }
        stopping.countDown();     // idle loops wake up and exit; busy loops exit after their current step
        loops.shutdown();
        if (!loops.awaitTermination(shutdownGracePeriod.toMillis(), TimeUnit.MILLISECONDS)) {
            LOG.warn("Steps still running after the {} s grace period; interrupting them. They stay RUNNING.",
                    shutdownGracePeriod.toSeconds());
            loops.shutdownNow();
            if (!loops.awaitTermination(INTERRUPT_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                LOG.warn("Some steps ignored the interruption and are still running");
            }
        }
        leaseKeeper.shutdownNow();
        leaseKeeper.awaitTermination(INTERRUPT_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        LOG.info("Worker {} stopped", id);
    }

    private void loop() {
        while (!isStopping()) {
            Optional<ClaimedStep> claimed;
            long claiming = System.nanoTime(); // the lease starts no earlier than this
            try {
                claimed = workSource.claim(id);
            } catch (RuntimeException e) {
                LOG.warn("Could not claim work, retrying in {} ms: {}", errorBackoff.toMillis(), e.toString());
                pause(errorBackoff);
                continue;
            }
            if (claimed.isEmpty()) {
                pause(pollInterval);
            } else if (!run(claimed.get(), claiming)) {
                return; // interrupted: shutting down
            }
        }
    }

    /**
     * Runs a step and reports its outcome, unless its lease is lost meanwhile. Returns {@code false} if interrupted
     * for shutdown, meaning the worker is stopping.
     */
    private boolean run(ClaimedStep step, long leaseStartedNanos) {
        Lease lease = new Lease(Thread.currentThread(), leaseStartedNanos);
        running.put(step, lease);
        try {
            return runLeased(step, lease);
        } finally {
            running.remove(step);
        }
    }

    private boolean runLeased(ClaimedStep step, Lease lease) {
        String name = describe(step);
        LOG.info("Running {}", name);
        long started = System.nanoTime();
        Map<String, Object> output;
        try {
            output = stepHandlers.execute(step);
        } catch (InterruptedException e) {
            if (lease.finishExecuting()) {
                return dropped(name);
            }
            LOG.warn("Interrupted while running {}; it stays RUNNING", name);
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            if (lease.finishExecuting()) {
                return dropped(name);
            }
            boolean retryable = isRetryable(e);
            LOG.warn("{} failed ({})", name, retryable ? "retryable" : "not retryable", e);
            report(step, "failure", () -> workSource.fail(step, errorMessage(e), retryable));
            return true;
        }
        if (lease.finishExecuting()) {
            return dropped(name);
        }

        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        Optional<String> outputProblem = checkOutput(output);
        if (outputProblem.isPresent()) {
            LOG.warn("{} produced an unacceptable output: {}", name, outputProblem.get());
            // The same output would come back on every attempt.
            report(step, "failure", () -> workSource.fail(step, outputProblem.get(), false));
        } else {
            LOG.info("{} completed in {} ms", name, elapsedMillis);
            report(step, "completion", () -> workSource.complete(step, output));
        }
        return true;
    }

    /** A step whose lease was lost ends here: nothing is reported, and the loop carries on with other work. */
    private static boolean dropped(String name) {
        Thread.interrupted(); // clear the interruption that stopped the step, so the loop isn't mistaken for stopping
        LOG.warn("Dropped {}: its lease was lost, so its outcome is not reported", name);
        return true;
    }

    /**
     * One lease-keeper tick: renew the leases of the running steps, dropping those that are lost, then recover
     * expired leases of any worker. Never throws, so the schedule keeps going.
     */
    private void keepLeases() {
        try {
            renewLeases();
        } catch (RuntimeException e) {
            LOG.error("Unexpected error while renewing leases", e);
        }
        try {
            int recovered = workSource.recoverExpired();
            if (recovered > 0) {
                LOG.info("Recovered {} step(s) whose worker stopped renewing their lease", recovered);
            }
        } catch (RuntimeException e) {
            LOG.warn("Could not recover expired leases: {}", e.toString());
        }
    }

    private void renewLeases() {
        Map<ClaimedStep, Lease> snapshot = Map.copyOf(running);
        if (snapshot.isEmpty()) {
            return;
        }
        long renewing = System.nanoTime(); // the renewed leases last at least leaseDuration from here
        Set<ClaimedStep> lost;
        try {
            lost = workSource.renew(snapshot.keySet());
        } catch (RuntimeException e) {
            LOG.warn("Could not renew the leases of {} step(s): {}", snapshot.size(), e.toString());
            snapshot.forEach((step, lease) -> {
                // Without a successful renewal before the next tick, the lease may expire: stop before that.
                if (renewing - lease.confirmedNanos + renewInterval.toNanos() >= leaseDuration.toNanos()) {
                    LOG.warn("Could not renew the lease of {} in time; it may expire", describe(step));
                    lease.drop();
                }
            });
            return;
        }
        snapshot.forEach((step, lease) -> {
            if (lost.contains(step)) {
                LOG.warn("Lost the lease of {}: the step was recovered or claimed again", describe(step));
                lease.drop();
            } else {
                lease.confirmedNanos = renewing;
            }
        });
    }

    /** The lease of a step being run: when it was last known to hold, and whether the step was dropped. */
    private static final class Lease {

        private final Thread thread;
        /** The lease lasts at least {@code leaseDuration} from this {@link System#nanoTime()}. */
        volatile long confirmedNanos;
        private boolean executing = true;
        private boolean dropped;

        Lease(Thread thread, long confirmedNanos) {
            this.thread = thread;
            this.confirmedNanos = confirmedNanos;
        }

        /** Gives up the step: interrupts its handler if it is still executing. */
        synchronized void drop() {
            if (!dropped) {
                dropped = true;
                if (executing) {
                    thread.interrupt();
                }
            }
        }

        /** Called when the handler returns or throws; from then on dropping no longer interrupts the thread. */
        synchronized boolean finishExecuting() {
            executing = false;
            return dropped;
        }
    }

    /** The output must be serializable as JSON and fit in {@code limits.maxPayloadSize}. */
    private Optional<String> checkOutput(Map<String, Object> output) {
        try {
            long bytes = objectMapper.writeValueAsBytes(output).length;
            return bytes > maxOutputBytes
                    ? Optional.of("output is %d bytes; the limit is %d bytes".formatted(bytes, maxOutputBytes))
                    : Optional.empty();
        } catch (JsonProcessingException e) {
            return Optional.of("output is not valid JSON: " + e.getOriginalMessage());
        }
    }

    /**
     * Reports an outcome, retrying a few times if the work source fails. If every attempt fails, the step stays
     * {@code RUNNING} until it is recovered.
     */
    private void report(ClaimedStep step, String outcome, BooleanSupplier action) {
        Duration delay = FIRST_REPORT_RETRY_DELAY;
        for (int attempt = 1; attempt <= REPORT_ATTEMPTS; attempt++) {
            try {
                if (!action.getAsBoolean()) {
                    LOG.warn("{} of {} was rejected: the step is no longer running under this claim",
                            outcome, describe(step));
                }
                return;
            } catch (RuntimeException e) {
                if (attempt == REPORT_ATTEMPTS) {
                    LOG.error("Giving up reporting the {} of {} after {} attempts; it stays RUNNING",
                            outcome, describe(step), REPORT_ATTEMPTS, e);
                    return;
                }
                LOG.warn("Could not report the {} of {} (attempt {} of {}), retrying in {} ms: {}",
                        outcome, describe(step), attempt, REPORT_ATTEMPTS, delay.toMillis(), e.toString());
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    LOG.warn("Interrupted while reporting the {} of {}; it stays RUNNING", outcome, describe(step));
                    return;
                }
                delay = delay.multipliedBy(2);
            }
        }
    }

    private boolean isStopping() {
        return stopping.getCount() == 0 || Thread.currentThread().isInterrupted();
    }

    /** Waits, but wakes up as soon as the worker starts stopping. */
    private void pause(Duration duration) {
        try {
            stopping.await(duration.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Whether a handler's exception is worth another attempt: as the handler says for a {@link StepFailureException};
     * otherwise yes, since an unexpected error may well be a one-off and retries are bounded anyway.
     */
    static boolean isRetryable(Exception e) {
        return !(e instanceof StepFailureException failure) || failure.isRetryable();
    }

    /** The error stored on a failed step: exception type and message. The full stack trace goes to the log. */
    static String errorMessage(Exception e) {
        String type = e.getClass().getSimpleName();
        return e.getMessage() == null ? type : type + ": " + e.getMessage();
    }

    private static String describe(ClaimedStep step) {
        return "step %s of workflow %s (%s, attempt %d)"
                .formatted(step.stepId(), step.workflowId(), step.type().jsonName(), step.attempt());
    }

    private static String defaultId() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            host = "worker";
        }
        byte[] suffix = new byte[3];
        ThreadLocalRandom.current().nextBytes(suffix);
        return host + "-" + HexFormat.of().formatHex(suffix);
    }
}
