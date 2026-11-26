package com.athenahealth.exercise.workflow.exception;

/**
 * A step failed in a way its handler understands, and the handler says whether running it again could help. Handlers
 * throw one of the two subclasses:
 * <ul>
 *   <li>{@link RetryableStepException}: a temporary problem; the step is retried if its retry budget allows.</li>
 *   <li>{@link NonRetryableStepException}: it would fail every time; the step fails at once.</li>
 * </ul>
 * Any other exception from a handler is unexpected, and is treated as retryable: retries are bounded by the step's
 * {@code maxRetries}, while failing for good on a one-off problem would lose the workflow.
 */
public abstract class StepFailureException extends Exception {

    protected StepFailureException(String message) {
        super(message);
    }

    protected StepFailureException(String message, Throwable cause) {
        super(message, cause);
    }

    /** Whether running the step again could succeed. */
    public abstract boolean isRetryable();
}
