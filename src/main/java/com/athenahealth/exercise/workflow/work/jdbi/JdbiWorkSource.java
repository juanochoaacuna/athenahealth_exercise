package com.athenahealth.exercise.workflow.work.jdbi;

import com.athenahealth.exercise.workflow.work.ClaimedStep;
import com.athenahealth.exercise.workflow.work.WorkSource;
import com.athenahealth.exercise.workflow.work.jdbi.WorkDao.ClaimKey;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.jdbi.v3.core.Jdbi;

/**
 * {@link WorkSource} backed by PostgreSQL through Jdbi: the steps table is the queue, and row locks decide who gets
 * which step. The {@link Jdbi} instance must be set up like the store's (see
 * {@link com.athenahealth.exercise.workflow.store.jdbi.JdbiSupport#configure}).
 */
public final class JdbiWorkSource implements WorkSource {

    /** At most this many expired steps are recovered per {@link #recoverExpired()} call; the rest wait for the next. */
    static final int RECOVERY_BATCH = 100;

    private final WorkDao dao;
    private final long leaseMillis;

    /**
     * @param leaseDuration how long a claim or renewal reserves a step for its worker
     */
    public JdbiWorkSource(Jdbi jdbi, Duration leaseDuration) {
        this.dao = jdbi.onDemand(WorkDao.class);
        this.leaseMillis = leaseDuration.toMillis();
        if (leaseMillis < 1) {
            throw new IllegalArgumentException("leaseDuration must be at least 1 ms, was " + leaseDuration);
        }
    }

    @Override
    public Optional<ClaimedStep> claim(String workerId) {
        return dao.claim(Objects.requireNonNull(workerId, "workerId"), leaseMillis);
    }

    @Override
    public boolean complete(ClaimedStep step, Map<String, Object> output) {
        return dao.complete(Objects.requireNonNull(step, "step"), Objects.requireNonNull(output, "output"));
    }

    @Override
    public boolean fail(ClaimedStep step, String error, boolean retryable) {
        return dao.fail(Objects.requireNonNull(step, "step"), Objects.requireNonNull(error, "error"), retryable);
    }

    @Override
    public Set<ClaimedStep> renew(Collection<ClaimedStep> claims) {
        List<ClaimedStep> list = List.copyOf(claims);
        if (list.isEmpty()) {
            return Set.of();
        }
        Set<ClaimKey> renewed = Set.copyOf(dao.renew(
                list.stream().map(ClaimedStep::workflowId).toArray(UUID[]::new),
                list.stream().map(ClaimedStep::stepId).toArray(UUID[]::new),
                list.stream().map(ClaimedStep::workerId).toArray(String[]::new),
                list.stream().mapToInt(ClaimedStep::attempt).toArray(),
                leaseMillis));
        return list.stream()
                .filter(claim -> !renewed.contains(new ClaimKey(claim.workflowId(), claim.stepId(), claim.workerId(),
                        claim.attempt())))
                .collect(Collectors.toUnmodifiableSet());
    }

    @Override
    public int recoverExpired() {
        int recovered = 0;
        for (ClaimedStep abandoned : dao.findExpiredClaims(RECOVERY_BATCH)) {
            if (dao.recover(abandoned)) {
                recovered++;
            }
        }
        return recovered;
    }
}
