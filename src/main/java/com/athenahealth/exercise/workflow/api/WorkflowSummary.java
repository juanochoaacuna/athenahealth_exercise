package com.athenahealth.exercise.workflow.api;

import com.athenahealth.exercise.workflow.store.Workflow;
import com.athenahealth.exercise.workflow.store.WorkflowStatus;
import java.time.Instant;
import java.util.UUID;

/**
 * A workflow as the API shows it in lists and responses, without its steps.
 *
 * @param error      why it failed: one line per failed step; {@code null} unless {@code FAILED}
 * @param startedAt  when its first step was claimed; {@code null} until then
 * @param finishedAt when it completed or failed; {@code null} until then
 */
public record WorkflowSummary(
        UUID id,
        String name,
        WorkflowStatus status,
        String error,
        Instant createdAt,
        Instant startedAt,
        Instant finishedAt) {

    static WorkflowSummary from(Workflow workflow) {
        return new WorkflowSummary(workflow.id(), workflow.name(), workflow.status(), workflow.error(),
                workflow.createdAt(), workflow.startedAt(), workflow.finishedAt());
    }
}
