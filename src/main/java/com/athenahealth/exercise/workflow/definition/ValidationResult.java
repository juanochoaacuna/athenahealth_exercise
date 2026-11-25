package com.athenahealth.exercise.workflow.definition;

import java.util.List;

/**
 * Outcome of validating a definition.
 *
 * @param errors   problems that make the definition unacceptable
 * @param warnings oddities that are tolerated (e.g. a dependency listed twice)
 */
public record ValidationResult(List<ValidationIssue> errors, List<ValidationIssue> warnings) {

    public ValidationResult {
        errors = List.copyOf(errors);
        warnings = List.copyOf(warnings);
    }

    public boolean isValid() {
        return errors.isEmpty();
    }
}
