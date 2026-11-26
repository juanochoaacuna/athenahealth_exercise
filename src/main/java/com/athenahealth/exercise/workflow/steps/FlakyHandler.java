package com.athenahealth.exercise.workflow.steps;

import com.athenahealth.exercise.workflow.definition.ValidationIssue;
import com.athenahealth.exercise.workflow.exception.PlannedFailureException;
import com.athenahealth.exercise.workflow.work.ClaimedStep;
import java.util.List;
import java.util.Map;

/**
 * {@code flaky}: fails its first {@code input.failTimes} attempts (optional, default 0) with a retryable
 * {@link PlannedFailureException}, then succeeds with {@code {"attempt": n}}. Deterministic, so retry behaviour can be
 * demonstrated and tested. Attempts are counted over the step's whole life, so after a manual retry of its workflow
 * it carries on counting rather than starting over.
 */
final class FlakyHandler implements StepHandler {

    static final String FAIL_TIMES = "failTimes";
    /** Keeps a typo from asking for effectively endless failures. */
    static final long MAX_FAIL_TIMES = 1_000;

    @Override
    public List<ValidationIssue> validateInput(Map<String, Object> input) {
        return Inputs.wholeNumber(input, FAIL_TIMES, false, 0, MAX_FAIL_TIMES, "flaky's maximum");
    }

    @Override
    public Map<String, Object> execute(ClaimedStep step) throws PlannedFailureException {
        long failTimes = Inputs.longValue(step.input(), FAIL_TIMES, 0);
        if (step.attempt() <= failTimes) {
            throw new PlannedFailureException(
                    "planned failure on attempt %d of the first %d".formatted(step.attempt(), failTimes));
        }
        return Map.of("attempt", step.attempt());
    }
}
