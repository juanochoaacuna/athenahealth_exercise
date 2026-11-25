package com.athenahealth.exercise.workflow.definition;

import java.util.Arrays;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The built-in step types a workflow may use. Adding a type means adding a constant here (and its handler).
 * Workflow definitions refer to a type by its {@link #jsonName()}.
 */
public enum StepType {
    /** Returns its input as its output. */
    ECHO("echo"),
    /** Waits for {@code input.millis} milliseconds. */
    SLEEP("sleep"),
    /** Fails its first {@code input.failTimes} attempts, then succeeds. Used to demonstrate retries. */
    FLAKY("flaky"),
    /** Combines the outputs of the steps it depends on. */
    AGGREGATE("aggregate");

    private final String jsonName;

    StepType(String jsonName) {
        this.jsonName = jsonName;
    }

    /** The name used for this type in workflow definitions, e.g. {@code "echo"}. */
    public String jsonName() {
        return jsonName;
    }

    /** Looks up a type by its definition name. Matching is exact (case-sensitive). */
    public static Optional<StepType> fromJsonName(String name) {
        return Arrays.stream(values()).filter(type -> type.jsonName.equals(name)).findFirst();
    }

    /** All definition names, comma-separated, for error messages. */
    public static String knownNames() {
        return Arrays.stream(values()).map(StepType::jsonName).collect(Collectors.joining(", "));
    }
}
