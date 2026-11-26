package com.athenahealth.exercise.workflow.api;

import com.athenahealth.exercise.workflow.store.ExecutionStatus;
import com.athenahealth.exercise.workflow.store.StepExecution;
import java.time.Instant;
import java.util.UUID;

/**
 * One attempt of a step, from the execution history.
 *
 * @param attempt   the step's attempt number, counted over its whole life
 * @param retryable for a failure, whether another attempt could have succeeded
 */
public record ExecutionView(
        UUID stepId,
        int attempt,
        String workerId,
        ExecutionStatus status,
        String error,
        Boolean retryable,
        Instant startedAt,
        Instant finishedAt) {

    static ExecutionView from(StepExecution execution) {
        return new ExecutionView(execution.stepId(), execution.attempt(), execution.workerId(), execution.status(),
                execution.error(), execution.retryable(), execution.startedAt(), execution.finishedAt());
    }
}
