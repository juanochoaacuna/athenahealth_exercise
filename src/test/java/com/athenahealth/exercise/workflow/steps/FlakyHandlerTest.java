package com.athenahealth.exercise.workflow.steps;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athenahealth.exercise.workflow.definition.StepType;
import com.athenahealth.exercise.workflow.definition.ValidationIssue;
import com.athenahealth.exercise.workflow.exception.PlannedFailureException;
import com.athenahealth.exercise.workflow.work.ClaimedStep;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FlakyHandlerTest {

    private final FlakyHandler handler = new FlakyHandler();

    @Test
    void failsTheFirstAttemptsThenSucceeds() throws Exception {
        Map<String, Object> input = Map.of("failTimes", 2);

        PlannedFailureException first = assertThrows(PlannedFailureException.class, () -> handler.execute(attempt(input, 1)));
        assertEquals("planned failure on attempt 1 of the first 2", first.getMessage());
        assertTrue(first.isRetryable());
        assertThrows(PlannedFailureException.class, () -> handler.execute(attempt(input, 2)));
        assertEquals(Map.of("attempt", 3), handler.execute(attempt(input, 3)));
    }

    @Test
    void succeedsAtOnceByDefault() throws Exception {
        assertEquals(Map.of("attempt", 1), handler.execute(attempt(Map.of(), 1)));
    }

    @Test
    void validatesFailTimes() {
        assertEquals(List.of(), handler.validateInput(Map.of()));
        assertEquals(List.of(), handler.validateInput(Map.of("failTimes", 3)));
        assertEquals(List.of(new ValidationIssue("failTimes", "must be at least 0")),
                handler.validateInput(Map.of("failTimes", -1)));
        assertEquals(List.of(new ValidationIssue("failTimes", "must be at most 1000 (flaky's maximum)")),
                handler.validateInput(Map.of("failTimes", 1_001)));
        assertEquals(List.of(new ValidationIssue("failTimes", "must be a whole number, got \"two\"")),
                handler.validateInput(Map.of("failTimes", "two")));
    }

    private static ClaimedStep attempt(Map<String, Object> input, int attempt) {
        return Steps.claimed(StepType.FLAKY, input, Map.of(), attempt);
    }
}
