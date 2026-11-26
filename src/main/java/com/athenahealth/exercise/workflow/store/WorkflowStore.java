package com.athenahealth.exercise.workflow.store;

import com.athenahealth.exercise.workflow.definition.WorkflowDefinition;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistent storage for workflows and their steps. The engine depends only on this interface; the database
 * technology is an implementation detail ({@link com.athenahealth.exercise.workflow.store.jdbi.JdbiWorkflowStore}).
 */
public interface WorkflowStore {

    /**
     * Stores a new workflow, all its steps and their dependencies atomically, everything {@code PENDING}.
     * The definition must already have passed {@link com.athenahealth.exercise.workflow.definition.DefinitionValidator}.
     *
     * @return the stored workflow, with its generated id
     */
    Workflow create(WorkflowDefinition definition);

    Optional<Workflow> findWorkflow(UUID id);

    /** The definition the workflow was created from, as accepted. */
    Optional<WorkflowDefinition> findDefinition(UUID id);

    /** The workflow's steps, ordered by step id; empty if the workflow doesn't exist. */
    List<Step> findSteps(UUID workflowId);

    /**
     * The workflow's execution history: every attempt of every step, in the order they started (then by step id and
     * attempt); empty if the workflow doesn't exist.
     */
    List<StepExecution> findExecutions(UUID workflowId);

    /** Workflows newest first, skipping {@code offset} and returning at most {@code limit}. */
    List<Workflow> listWorkflows(int limit, int offset);

    /**
     * Manually retries a {@code FAILED} workflow, atomically. Only what didn't finish runs again:
     * <ul>
     *   <li>the workflow goes back to {@code RUNNING}, its error and finish time cleared;</li>
     *   <li>{@code FAILED} steps go back to {@code PENDING} with a fresh retry budget;</li>
     *   <li>{@code RETRYING} steps (left waiting when a sibling failed the workflow) get a fresh budget and are due
     *       at once;</li>
     *   <li>{@code COMPLETED}, {@code RUNNING} and {@code PENDING} steps are left as they are, and attempt counts
     *       and execution history are kept.</li>
     * </ul>
     *
     * @return the retried workflow; empty if it doesn't exist
     * @throws com.athenahealth.exercise.workflow.exception.WorkflowNotRetryableException if it isn't {@code FAILED}
     */
    Optional<Workflow> retry(UUID workflowId);
}
