package com.athenahealth.exercise.workflow.work;

import com.athenahealth.exercise.workflow.definition.StepType;
import java.util.Map;
import java.util.UUID;
import org.jdbi.v3.json.Json;

/**
 * A step a worker has claimed: everything needed to run it, and the handle to report back with
 * ({@link WorkSource#complete}, {@link WorkSource#fail}). Workers pass it back unchanged; fields may be added later
 * (e.g. an attempt number or lease) without changing {@link WorkSource}'s methods.
 *
 * <p>The Jdbi annotations let the Jdbi work source map rows straight into this record.
 *
 * @param input              the step's parameters
 * @param dependencyOutputs  outputs of the steps it depends on, keyed by step id; empty if it has none
 * @param workerId           the worker that claimed it
 * @param attempt            which attempt this is, starting at 1 (always 1 until retries exist)
 */
public record ClaimedStep(
        UUID workflowId,
        UUID stepId,
        StepType type,
        @Json Map<String, Object> input,
        @Json Map<UUID, Map<String, Object>> dependencyOutputs,
        String workerId,
        int attempt) {}
