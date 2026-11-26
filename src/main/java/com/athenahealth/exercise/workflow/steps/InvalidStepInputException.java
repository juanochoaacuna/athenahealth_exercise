package com.athenahealth.exercise.workflow.steps;

import com.athenahealth.exercise.workflow.definition.ValidationIssue;
import java.util.List;
import java.util.stream.Collectors;

/** A step's input was rejected when it was about to run. The message lists every problem. */
public class InvalidStepInputException extends IllegalArgumentException {

    private final transient List<ValidationIssue> issues;

    public InvalidStepInputException(List<ValidationIssue> issues) {
        super("invalid input: " + issues.stream().map(ValidationIssue::toString).collect(Collectors.joining("; ")));
        this.issues = List.copyOf(issues);
    }

    public List<ValidationIssue> issues() {
        return issues;
    }
}
