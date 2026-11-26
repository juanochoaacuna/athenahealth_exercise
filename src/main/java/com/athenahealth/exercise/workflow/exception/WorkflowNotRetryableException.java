package com.athenahealth.exercise.workflow.exception;

import com.athenahealth.exercise.workflow.store.WorkflowStatus;
import java.util.UUID;

/** A manual retry was asked for a workflow that is not {@code FAILED}. Only failed workflows can be retried. */
public class WorkflowNotRetryableException extends RuntimeException {

    private final transient UUID workflowId;
    private final WorkflowStatus status;

    public WorkflowNotRetryableException(UUID workflowId, WorkflowStatus status) {
        super("workflow %s is %s; only FAILED workflows can be retried".formatted(workflowId, status));
        this.workflowId = workflowId;
        this.status = status;
    }

    public UUID workflowId() {
        return workflowId;
    }

    public WorkflowStatus status() {
        return status;
    }
}
