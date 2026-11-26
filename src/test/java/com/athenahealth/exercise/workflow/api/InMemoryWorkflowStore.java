package com.athenahealth.exercise.workflow.api;

import com.athenahealth.exercise.workflow.definition.RetryPolicy;
import com.athenahealth.exercise.workflow.definition.StepDefinition;
import com.athenahealth.exercise.workflow.definition.StepType;
import com.athenahealth.exercise.workflow.definition.WorkflowDefinition;
import com.athenahealth.exercise.workflow.exception.WorkflowNotRetryableException;
import com.athenahealth.exercise.workflow.store.Step;
import com.athenahealth.exercise.workflow.store.StepExecution;
import com.athenahealth.exercise.workflow.store.StepStatus;
import com.athenahealth.exercise.workflow.store.Workflow;
import com.athenahealth.exercise.workflow.store.WorkflowStatus;
import com.athenahealth.exercise.workflow.store.WorkflowStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A {@link WorkflowStore} in memory, for API tests: just enough behaviour to exercise the resource. Tests can set a
 * workflow's status and history directly, or make every call throw.
 */
final class InMemoryWorkflowStore implements WorkflowStore {

    private final Map<UUID, Workflow> workflows = new ConcurrentHashMap<>();
    private final Map<UUID, WorkflowDefinition> definitions = new ConcurrentHashMap<>();
    private final Map<UUID, List<StepExecution>> executions = new ConcurrentHashMap<>();
    private volatile RuntimeException failure;
    private Instant clock = Instant.parse("2026-01-01T00:00:00Z");

    /** Every call from now on throws {@code failure}. */
    void failWith(RuntimeException failure) {
        this.failure = failure;
    }

    void setStatus(UUID id, WorkflowStatus status) {
        Workflow w = workflows.get(id);
        workflows.put(id, new Workflow(w.id(), w.name(), status, status == WorkflowStatus.FAILED ? "boom" : null,
                w.createdAt(), w.startedAt(), w.finishedAt()));
    }

    void setExecutions(UUID id, List<StepExecution> history) {
        executions.put(id, List.copyOf(history));
    }

    @Override
    public synchronized Workflow create(WorkflowDefinition definition) {
        check();
        clock = clock.plusSeconds(1); // so newest-first order is well defined
        Workflow workflow = new Workflow(UUID.randomUUID(), definition.name(), WorkflowStatus.PENDING, null, clock,
                null, null);
        workflows.put(workflow.id(), workflow);
        definitions.put(workflow.id(), definition);
        return workflow;
    }

    @Override
    public Optional<Workflow> findWorkflow(UUID id) {
        check();
        return Optional.ofNullable(workflows.get(id));
    }

    @Override
    public Optional<WorkflowDefinition> findDefinition(UUID id) {
        check();
        return Optional.ofNullable(definitions.get(id));
    }

    @Override
    public List<Step> findSteps(UUID workflowId) {
        check();
        WorkflowDefinition definition = definitions.get(workflowId);
        if (definition == null) {
            return List.of();
        }
        List<Step> steps = new ArrayList<>();
        for (StepDefinition step : definition.steps()) {
            steps.add(new Step(workflowId, UUID.fromString(step.id()), StepType.fromJsonName(step.type()).orElseThrow(),
                    step.input(), step.dependsOn().stream().map(UUID::fromString).distinct().toList(),
                    step.retry() == null ? RetryPolicy.DEFAULT : step.retry(), StepStatus.PENDING, 0, 0, null, null,
                    null, null, null, null));
        }
        steps.sort(Comparator.comparing(Step::stepId));
        return steps;
    }

    @Override
    public List<StepExecution> findExecutions(UUID workflowId) {
        check();
        return executions.getOrDefault(workflowId, List.of());
    }

    @Override
    public List<Workflow> listWorkflows(int limit, int offset) {
        check();
        return workflows.values().stream()
                .sorted(Comparator.comparing(Workflow::createdAt).reversed())
                .skip(offset)
                .limit(limit)
                .toList();
    }

    @Override
    public synchronized Optional<Workflow> retry(UUID workflowId) {
        check();
        Workflow workflow = workflows.get(workflowId);
        if (workflow == null) {
            return Optional.empty();
        }
        if (workflow.status() != WorkflowStatus.FAILED) {
            throw new WorkflowNotRetryableException(workflowId, workflow.status());
        }
        setStatus(workflowId, WorkflowStatus.RUNNING);
        return Optional.of(workflows.get(workflowId));
    }

    private void check() {
        if (failure != null) {
            throw failure;
        }
    }
}
