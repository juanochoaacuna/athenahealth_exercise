package com.athenahealth.exercise.workflow.store;

/**
 * Lifecycle of a workflow: {@code PENDING -> RUNNING -> COMPLETED | FAILED}, and {@code FAILED -> RUNNING} on a
 * manual retry. The database enforces the same set of values with a CHECK constraint.
 */
public enum WorkflowStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED
}
