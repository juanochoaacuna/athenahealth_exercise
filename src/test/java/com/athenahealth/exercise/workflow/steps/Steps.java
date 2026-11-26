package com.athenahealth.exercise.workflow.steps;

import com.athenahealth.exercise.workflow.definition.StepType;
import com.athenahealth.exercise.workflow.work.ClaimedStep;
import java.util.Map;
import java.util.UUID;

/** Builds {@link ClaimedStep}s for handler tests. */
final class Steps {

    static final UUID WORKFLOW = UUID.fromString("00000000-0000-0000-0000-000000000001");
    static final UUID STEP = UUID.fromString("00000000-0000-0000-0000-00000000000a");

    private Steps() {}

    static ClaimedStep claimed(StepType type, Map<String, Object> input) {
        return claimed(type, input, Map.of(), 1);
    }

    static ClaimedStep claimed(StepType type, Map<String, Object> input,
                               Map<UUID, Map<String, Object>> dependencyOutputs, int attempt) {
        return new ClaimedStep(WORKFLOW, STEP, type, input, dependencyOutputs, "test-worker", attempt);
    }
}
