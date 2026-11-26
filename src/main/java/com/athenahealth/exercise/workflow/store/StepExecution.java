package com.athenahealth.exercise.workflow.store;

import java.time.Instant;
import java.util.UUID;

/**
 * One attempt of a step: an entry in its execution history. The step itself ({@link Step}) holds only the current
 * state; these records keep every attempt, including those of earlier rounds before a manual retry.
 *
 * @param attempt    the step's attempt number, counted over its whole life, starting at 1
 * @param workerId   the worker that ran it
 * @param error      why it failed; {@code null} unless {@code FAILED}
 * @param retryable  for a failure, whether another attempt could have succeeded; {@code null} otherwise
 * @param startedAt  when it was claimed (database clock)
 * @param finishedAt when its outcome was reported (database clock); {@code null} while {@code RUNNING}
 */
public record StepExecution(
        UUID workflowId,
        UUID stepId,
        int attempt,
        String workerId,
        ExecutionStatus status,
        String error,
        Boolean retryable,
        Instant startedAt,
        Instant finishedAt) {}
