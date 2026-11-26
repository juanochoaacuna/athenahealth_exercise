package com.athenahealth.exercise.workflow.api;

import com.athenahealth.exercise.workflow.definition.RetryPolicy;
import com.athenahealth.exercise.workflow.store.Step;
import com.athenahealth.exercise.workflow.store.StepStatus;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A step's current state, as the API shows it. Every attempt is in the execution history
 * ({@link ExecutionView}); this is the latest.
 *
 * @param attempts      attempts over its whole life
 * @param roundAttempts attempts since its workflow was last started (manual retries start a new round); counted
 *                      against {@code retry.maxRetries}
 * @param nextRunAt     when a {@code RETRYING} step may run again
 * @param workerId      the worker that ran its latest attempt
 * @param error         why its latest attempt failed, while {@code RETRYING} or {@code FAILED}
 */
public record StepView(
        UUID id,
        String type,
        StepStatus status,
        List<UUID> dependsOn,
        RetryPolicy retry,
        int attempts,
        int roundAttempts,
        Instant nextRunAt,
        String workerId,
        Map<String, Object> input,
        Map<String, Object> output,
        String error,
        Instant startedAt,
        Instant finishedAt) {

    static StepView from(Step step) {
        return new StepView(step.stepId(), step.type().jsonName(), step.status(), step.dependsOn(), step.retry(),
                step.attempts(), step.roundAttempts(), step.nextRunAt(), step.workerId(), step.input(),
                step.output(), step.error(), step.startedAt(), step.finishedAt());
    }
}
