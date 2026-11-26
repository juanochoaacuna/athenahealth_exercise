package com.athenahealth.exercise.workflow.exception;

/**
 * A step failed for a reason that would recur on every attempt, such as invalid input: it fails at once, without
 * using up its retries.
 */
public class NonRetryableStepException extends StepFailureException {

    public NonRetryableStepException(String message) {
        super(message);
    }

    public NonRetryableStepException(String message, Throwable cause) {
        super(message, cause);
    }

    @Override
    public final boolean isRetryable() {
        return false;
    }
}
