package com.athenahealth.exercise.workflow.steps;

import com.athenahealth.exercise.workflow.work.ClaimedStep;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code aggregate}: combines the outputs of the steps it depends on, without merging them (merging would lose
 * data when keys collide). Outputs {@code {"inputs": {"<step id>": <output>, ...}, "count": n}}. Accepts any input.
 */
final class AggregateHandler implements StepHandler {

    @Override
    public Map<String, Object> execute(ClaimedStep step) {
        Map<String, Object> inputs = new LinkedHashMap<>();
        step.dependencyOutputs().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> inputs.put(entry.getKey().toString(), entry.getValue()));
        return Map.of("inputs", inputs, "count", inputs.size());
    }
}
