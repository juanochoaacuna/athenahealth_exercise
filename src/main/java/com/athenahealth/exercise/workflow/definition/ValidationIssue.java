package com.athenahealth.exercise.workflow.definition;

/**
 * One problem found in a definition.
 *
 * @param path    where it is, e.g. {@code steps[2].dependsOn[0]}
 * @param message what is wrong
 */
public record ValidationIssue(String path, String message) {

    @Override
    public String toString() {
        return path + ": " + message;
    }
}
