package com.athenahealth.exercise.workflow.exception;

/** A step failed for a reason that may go away, such as a timeout: it is retried if its retry budget allows. */
public class RetryableStepException extends StepFailureException {

    public RetryableStepException(String message) {
        super(message);
    }

    public RetryableStepException(String message, Throwable cause) {
        super(message, cause);
    }

    @Override
    public final boolean isRetryable() {
        return true;
    }
}
