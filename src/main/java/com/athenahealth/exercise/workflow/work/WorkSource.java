package com.athenahealth.exercise.workflow.work;

import java.util.Map;
import java.util.Optional;

/**
 * Where workers get steps to run and report their outcome. The worker depends only on this interface; how work is
 * found and handed out (today: PostgreSQL row locks) is an implementation detail, so a queue-based source could
 * replace it later.
 *
 * <p>Every method is safe to call from many threads and many processes at once.
 */
public interface WorkSource {

    /**
     * Claims one step that is ready to run, if any, and marks it {@code RUNNING}. A step is ready when it is
     * {@code PENDING}, every step it depends on is {@code COMPLETED}, and its workflow has not failed. Among ready
     * steps, those of the oldest workflow come first. Claiming a workflow's first step marks the workflow
     * {@code RUNNING}.
     *
     * <p>Returns immediately: empty means nothing is ready now, and it is up to the caller to try again later.
     */
    Optional<ClaimedStep> claim(String workerId);

    /**
     * Records that a claimed step succeeded. The workflow becomes {@code COMPLETED} when this was its last step.
     *
     * @return {@code false}, changing nothing, if the step is no longer running under this claim (e.g. it was
     *         already reported)
     */
    boolean complete(ClaimedStep step, Map<String, Object> output);

    /**
     * Records that a claimed step failed. Its workflow becomes {@code FAILED}: no further steps of it are claimed,
     * while steps already running may still finish. The workflow's error lists the errors of all its failed steps.
     *
     * @return {@code false}, changing nothing, if the step is no longer running under this claim
     */
    boolean fail(ClaimedStep step, String error);
}
