package com.athenahealth.exercise.workflow.exception;

/** The failure the {@code flaky} step produces on purpose. Retryable, so it exercises retries and backoff. */
public class PlannedFailureException extends RetryableStepException {

    public PlannedFailureException(String message) {
        super(message);
    }
}
