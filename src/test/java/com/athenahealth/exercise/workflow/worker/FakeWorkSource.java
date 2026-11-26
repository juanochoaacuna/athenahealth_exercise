package com.athenahealth.exercise.workflow.worker;

import com.athenahealth.exercise.workflow.work.ClaimedStep;
import com.athenahealth.exercise.workflow.work.WorkSource;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/** In-memory {@link WorkSource} for worker tests: hands out queued steps and records what is reported. */
final class FakeWorkSource implements WorkSource {

    /**
     * A reported outcome: {@code "complete"} with the output, or {@code "fail"} with the error and whether it is
     * retryable ({@code null} for completions).
     */
    record Report(ClaimedStep step, String kind, Object payload, Boolean retryable) {}

    private final Queue<ClaimedStep> ready = new ConcurrentLinkedQueue<>();
    private final Queue<ClaimedStep> claimed = new ConcurrentLinkedQueue<>();
    private final Queue<Report> reports = new ConcurrentLinkedQueue<>();
    private final AtomicInteger claimFailures = new AtomicInteger();
    private final AtomicInteger reportFailures = new AtomicInteger();
    private final AtomicInteger renewFailures = new AtomicInteger();
    private final Queue<Set<ClaimedStep>> renewals = new ConcurrentLinkedQueue<>();
    private final AtomicInteger recoveries = new AtomicInteger();
    private volatile boolean acceptReports = true;
    private volatile boolean leasesLost;

    void add(ClaimedStep step) {
        ready.add(step);
    }

    /** The next {@code count} claims throw, as if the database were down. */
    void failClaims(int count) {
        claimFailures.set(count);
    }

    /** The next {@code count} reports throw. */
    void failReports(int count) {
        reportFailures.set(count);
    }

    /** Reports are recorded but answered with {@code false}, as if the claim were no longer valid. */
    void rejectReports() {
        acceptReports = false;
    }

    /** From now on, every renewal answers that the leases are lost. */
    void loseLeases() {
        leasesLost = true;
    }

    /** The next {@code count} renewals throw. */
    void failRenewals(int count) {
        renewFailures.set(count);
    }

    @Override
    public Optional<ClaimedStep> claim(String workerId) {
        if (claimFailures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            throw new IllegalStateException("database unavailable");
        }
        ClaimedStep next = ready.poll();
        if (next != null) {
            claimed.add(next);
        }
        return Optional.ofNullable(next);
    }

    @Override
    public boolean complete(ClaimedStep step, Map<String, Object> output) {
        return record(new Report(step, "complete", output, null));
    }

    @Override
    public boolean fail(ClaimedStep step, String error, boolean retryable) {
        return record(new Report(step, "fail", error, retryable));
    }

    @Override
    public Set<ClaimedStep> renew(Collection<ClaimedStep> claims) {
        if (renewFailures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            throw new IllegalStateException("database unavailable");
        }
        renewals.add(Set.copyOf(claims));
        return leasesLost ? Set.copyOf(claims) : Set.of();
    }

    @Override
    public int recoverExpired() {
        recoveries.incrementAndGet();
        return 0;
    }

    private boolean record(Report report) {
        if (reportFailures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            throw new IllegalStateException("database unavailable");
        }
        reports.add(report);
        return acceptReports;
    }

    List<Report> reports() {
        return new ArrayList<>(reports);
    }

    /** The claims passed to each successful renewal, in order. */
    List<Set<ClaimedStep>> renewals() {
        return new ArrayList<>(renewals);
    }

    int recoveryCount() {
        return recoveries.get();
    }

    int claimedCount() {
        return claimed.size();
    }

    /** Waits until at least {@code count} outcomes are reported, then returns them all. */
    List<Report> awaitReports(int count, Duration timeout) throws InterruptedException {
        await(source -> source.reports.size() >= count, timeout, "%d report(s)".formatted(count));
        return reports();
    }

    /** Waits until at least {@code count} steps have been claimed. */
    void awaitClaims(int count, Duration timeout) throws InterruptedException {
        await(source -> source.claimed.size() >= count, timeout, "%d claim(s)".formatted(count));
    }

    private void await(Predicate<FakeWorkSource> condition, Duration timeout, String what) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.test(this)) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting for " + what + "; reports so far: " + reports);
            }
            Thread.sleep(10);
        }
    }
}
