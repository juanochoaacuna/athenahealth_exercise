package com.athenahealth.exercise.workflow.api;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.util.List;

/** A workflow with the current state of each of its steps: the workflow's fields, plus {@code steps}. */
public record WorkflowDetails(@JsonUnwrapped WorkflowSummary workflow, List<StepView> steps) {}
