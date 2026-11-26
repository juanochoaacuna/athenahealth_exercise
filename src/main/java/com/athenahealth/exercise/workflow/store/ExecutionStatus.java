package com.athenahealth.exercise.workflow.store;

/**
 * How one attempt of a step went: {@code RUNNING} until its outcome is reported, then {@code COMPLETED} or
 * {@code FAILED}. The database enforces the same set of values with a CHECK constraint.
 */
public enum ExecutionStatus {
    RUNNING,
    COMPLETED,
    FAILED
}
