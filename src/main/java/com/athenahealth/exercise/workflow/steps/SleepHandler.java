package com.athenahealth.exercise.workflow.steps;

import com.athenahealth.exercise.workflow.definition.ValidationIssue;
import com.athenahealth.exercise.workflow.work.ClaimedStep;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * {@code sleep}: waits {@code input.millis} milliseconds (required, between 0 and {@code limits.maxSleep}), then
 * outputs {@code {"sleptMillis": n}}. Stops at once if interrupted.
 */
final class SleepHandler implements StepHandler {

    static final String MILLIS = "millis";

    private final long maxMillis;

    SleepHandler(Duration maxSleep) {
        this.maxMillis = maxSleep.toMillis();
    }

    @Override
    public List<ValidationIssue> validateInput(Map<String, Object> input) {
        return Inputs.wholeNumber(input, MILLIS, true, 0, maxMillis, "limits.maxSleep");
    }

    @Override
    public Map<String, Object> execute(ClaimedStep step) throws InterruptedException {
        long millis = Inputs.longValue(step.input(), MILLIS, 0);
        Thread.sleep(millis);
        return Map.of("sleptMillis", millis);
    }
}
