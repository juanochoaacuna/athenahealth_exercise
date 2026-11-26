package com.athenahealth.exercise.workflow.steps;

import com.athenahealth.exercise.workflow.definition.ValidationIssue;
import com.athenahealth.exercise.workflow.work.ClaimedStep;
import java.util.List;
import java.util.Map;

/** Runs one {@link com.athenahealth.exercise.workflow.definition.StepType}. Implementations are stateless and thread-safe. */
public interface StepHandler {

    /**
     * Checks the input this type needs. Used when a workflow is submitted, and again before each run
     * ({@link StepHandlerRegistry#execute}), so {@link #execute} may assume a valid input.
     *
     * @return problems, each with a path relative to the input (e.g. {@code millis}); empty if valid
     */
    default List<ValidationIssue> validateInput(Map<String, Object> input) {
        return List.of();
    }

    /**
     * Runs the step.
     *
     * @return the step's output; never {@code null}
     * @throws InterruptedException if the worker is interrupted (e.g. shutting down); handlers that wait must stop
     *                              promptly when interrupted
     * @throws Exception            any other failure, which fails the step
     */
    Map<String, Object> execute(ClaimedStep step) throws Exception;
}
