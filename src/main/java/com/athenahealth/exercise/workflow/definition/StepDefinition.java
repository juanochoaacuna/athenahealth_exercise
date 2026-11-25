package com.athenahealth.exercise.workflow.definition;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One step (node) of a workflow DAG, as submitted.
 *
 * <p>Fields are kept as submitted, even when invalid (for example an id that isn't a UUID), so that
 * {@link DefinitionValidator} can report every problem at once instead of failing on the first one.
 *
 * @param id        unique id within the workflow; must be a UUID
 * @param type      a {@link StepType#jsonName()}
 * @param input     parameters for the step type; any JSON object, empty when absent
 * @param dependsOn ids of the steps that must complete before this one starts; empty when absent
 * @param retry     retry policy; {@link RetryPolicy#DEFAULT} when absent
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StepDefinition(
        String id, String type, Map<String, Object> input, List<String> dependsOn, RetryPolicy retry) {

    public StepDefinition {
        // Copies (not List.copyOf / Map.copyOf) so null elements survive and can be reported by the validator.
        input = input == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(input));
        dependsOn = dependsOn == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(dependsOn));
        retry = retry == null ? RetryPolicy.DEFAULT : retry;
    }
}
