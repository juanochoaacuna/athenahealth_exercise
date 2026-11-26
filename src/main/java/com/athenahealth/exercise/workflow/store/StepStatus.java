package com.athenahealth.exercise.workflow.store;

/**
 * Lifecycle of a step: {@code PENDING -> RUNNING -> COMPLETED | FAILED | RETRYING}, with {@code RETRYING -> RUNNING}
 * once its backoff has elapsed. The database enforces the same set of values with a CHECK constraint.
 */
public enum StepStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED,
    RETRYING
}
