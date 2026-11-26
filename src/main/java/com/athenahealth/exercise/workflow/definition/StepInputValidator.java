package com.athenahealth.exercise.workflow.definition;

import java.util.List;
import java.util.Map;

/**
 * Checks a step's {@code input} against what its type needs, e.g. {@code sleep} requires {@code millis}.
 * Implemented by the step handlers' registry, so each type's rules live next to the code that runs it, while this
 * package doesn't depend on that code.
 */
@FunctionalInterface
public interface StepInputValidator {

    /** Accepts any input. */
    StepInputValidator ACCEPT_ALL = (type, input) -> List.of();

    /**
     * @return problems found, each with a path relative to the input (e.g. {@code millis}); empty if valid
     */
    List<ValidationIssue> validate(StepType type, Map<String, Object> input);
}
