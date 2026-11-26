package com.athenahealth.exercise.workflow.api;

import com.athenahealth.exercise.workflow.definition.ValidationIssue;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.util.List;

/** The answer to a submission: the new workflow's fields, plus any warnings about its definition. */
public record SubmittedWorkflow(@JsonUnwrapped WorkflowSummary workflow, List<ValidationIssue> warnings) {}
