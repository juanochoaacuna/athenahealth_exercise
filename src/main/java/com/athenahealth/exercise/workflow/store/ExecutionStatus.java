package com.athenahealth.exercise.workflow.store;

/**
 * How one attempt of a step went: {@code RUNNING} until its outcome is reported, then {@code COMPLETED} or
 * {@code FAILED}; or {@code ABANDONED} if its worker stopped renewing the lease (it crashed, or lost the database) and
 * another worker recovered the step. The database enforces the same set of values with a CHECK constraint.
 */
public enum ExecutionStatus {
    RUNNING,
    COMPLETED,
    FAILED,
    ABANDONED
}
