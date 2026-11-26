package com.athenahealth.exercise.workflow.store;

import com.athenahealth.exercise.workflow.definition.RetryPolicy;
import com.athenahealth.exercise.workflow.definition.StepType;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jdbi.v3.core.mapper.Nested;
import org.jdbi.v3.json.Json;

/**
 * A stored step: what to run and its current state.
 *
 * <p>The Jdbi annotations let the Jdbi store map rows straight into this record. They are inert for any other
 * {@link WorkflowStore} implementation.
 *
 * @param dependsOn  ids of the steps this one waits for, in no particular order, without duplicates
 * @param workerId   the worker that claimed it; {@code null} until claimed
 * @param output     its result once {@code COMPLETED}; {@code null} otherwise
 * @param error      why it failed; {@code null} unless {@code FAILED}
 * @param startedAt  when it was claimed (database clock)
 * @param finishedAt when it completed or failed (database clock)
 */
public record Step(
        UUID workflowId,
        UUID stepId,
        StepType type,
        @Json Map<String, Object> input,
        List<UUID> dependsOn,
        @Nested RetryPolicy retry,
        StepStatus status,
        String workerId,
        @Json Map<String, Object> output,
        String error,
        Instant startedAt,
        Instant finishedAt) {

    public Step {
        dependsOn = List.copyOf(dependsOn);
    }
}
