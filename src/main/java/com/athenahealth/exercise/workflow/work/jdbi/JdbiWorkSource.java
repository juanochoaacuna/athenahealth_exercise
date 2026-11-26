package com.athenahealth.exercise.workflow.work.jdbi;

import com.athenahealth.exercise.workflow.work.ClaimedStep;
import com.athenahealth.exercise.workflow.work.WorkSource;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jdbi.v3.core.Jdbi;

/**
 * {@link WorkSource} backed by PostgreSQL through Jdbi: the steps table is the queue, and row locks decide who gets
 * which step. The {@link Jdbi} instance must be set up like the store's (see
 * {@link com.athenahealth.exercise.workflow.store.jdbi.JdbiSupport#configure}).
 */
public final class JdbiWorkSource implements WorkSource {

    private final WorkDao dao;

    public JdbiWorkSource(Jdbi jdbi) {
        this.dao = jdbi.onDemand(WorkDao.class);
    }

    @Override
    public Optional<ClaimedStep> claim(String workerId) {
        return dao.claim(Objects.requireNonNull(workerId, "workerId"));
    }

    @Override
    public boolean complete(ClaimedStep step, Map<String, Object> output) {
        return dao.complete(Objects.requireNonNull(step, "step"), Objects.requireNonNull(output, "output"));
    }

    @Override
    public boolean fail(ClaimedStep step, String error, boolean retryable) {
        return dao.fail(Objects.requireNonNull(step, "step"), Objects.requireNonNull(error, "error"), retryable);
    }
}
