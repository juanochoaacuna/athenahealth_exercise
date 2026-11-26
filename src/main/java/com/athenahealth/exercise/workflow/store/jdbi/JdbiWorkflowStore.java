package com.athenahealth.exercise.workflow.store.jdbi;

import com.athenahealth.exercise.workflow.definition.WorkflowDefinition;
import com.athenahealth.exercise.workflow.store.Step;
import com.athenahealth.exercise.workflow.store.StepExecution;
import com.athenahealth.exercise.workflow.store.Workflow;
import com.athenahealth.exercise.workflow.store.WorkflowStore;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Jdbi;

/**
 * {@link WorkflowStore} backed by PostgreSQL through Jdbi. The {@link Jdbi} instance must have the SQL Object plugin
 * (Dropwizard's {@code JdbiFactory} installs it) and be set up with {@link JdbiSupport#configure}.
 */
public final class JdbiWorkflowStore implements WorkflowStore {

    private final WorkflowDao dao;

    public JdbiWorkflowStore(Jdbi jdbi) {
        // On-demand: each call borrows a connection from the pool and returns it when done.
        this.dao = jdbi.onDemand(WorkflowDao.class);
    }

    @Override
    public Workflow create(WorkflowDefinition definition) {
        return dao.create(Objects.requireNonNull(definition, "definition"));
    }

    @Override
    public Optional<Workflow> findWorkflow(UUID id) {
        return dao.findWorkflow(id);
    }

    @Override
    public Optional<WorkflowDefinition> findDefinition(UUID id) {
        return Optional.ofNullable(dao.findDefinition(id));
    }

    @Override
    public List<Step> findSteps(UUID workflowId) {
        return dao.findSteps(workflowId);
    }

    @Override
    public List<StepExecution> findExecutions(UUID workflowId) {
        return dao.findExecutions(workflowId);
    }

    @Override
    public Optional<Workflow> retry(UUID workflowId) {
        return dao.retry(Objects.requireNonNull(workflowId, "workflowId"));
    }

    @Override
    public List<Workflow> listWorkflows(int limit, int offset) {
        if (limit < 0 || offset < 0) {
            throw new IllegalArgumentException("limit and offset must not be negative, got %d and %d".formatted(limit, offset));
        }
        return dao.listWorkflows(limit, offset);
    }
}
