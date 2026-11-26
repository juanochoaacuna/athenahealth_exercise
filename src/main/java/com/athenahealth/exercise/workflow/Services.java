package com.athenahealth.exercise.workflow;

import com.athenahealth.exercise.workflow.steps.StepHandlerRegistry;
import com.athenahealth.exercise.workflow.store.WorkflowStore;
import com.athenahealth.exercise.workflow.work.WorkSource;

/**
 * The application's building blocks, created once in {@link WorkflowApplication#run} and shared by whichever command
 * is running (the API server, or the worker).
 */
public record Services(WorkflowStore store, WorkSource workSource, StepHandlerRegistry stepHandlers) {}
