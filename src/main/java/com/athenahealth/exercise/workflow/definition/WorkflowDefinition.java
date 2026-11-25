package com.athenahealth.exercise.workflow.definition;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A workflow as submitted: a name and a list of steps forming a DAG. Unknown JSON fields are ignored.
 * Validity is checked separately by {@link DefinitionValidator}.
 *
 * @param name  human-readable label; required, not unique
 * @param steps the steps, in the order they were written; empty when absent
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record WorkflowDefinition(String name, List<StepDefinition> steps) {

    public WorkflowDefinition {
        steps = steps == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(steps));
    }
}
