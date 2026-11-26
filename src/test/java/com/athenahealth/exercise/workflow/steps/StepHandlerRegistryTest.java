package com.athenahealth.exercise.workflow.steps;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athenahealth.exercise.workflow.LimitsConfiguration;
import com.athenahealth.exercise.workflow.definition.StepType;
import com.athenahealth.exercise.workflow.exception.InvalidStepInputException;
import com.athenahealth.exercise.workflow.definition.ValidationIssue;
import com.athenahealth.exercise.workflow.work.ClaimedStep;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class StepHandlerRegistryTest {

    private final StepHandlerRegistry registry = StepHandlerRegistry.defaults(new LimitsConfiguration());

    @Test
    void hasAHandlerForEveryStepType() {
        for (StepType type : StepType.values()) {
            assertNotNull(registry.handlerFor(type), type.name());
        }
    }

    @Test
    void refusesToBeCreatedWithAMissingHandler() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new StepHandlerRegistry(Map.of(StepType.ECHO, new EchoHandler())));
        assertEquals("no handler registered for step types [SLEEP, FLAKY, AGGREGATE]", e.getMessage());
    }

    @Test
    void runsTheHandlerForTheStepsType() throws Exception {
        assertEquals(Map.of("message", "hi"), registry.execute(Steps.claimed(StepType.ECHO, Map.of("message", "hi"))));
    }

    @Test
    void checksInputBeforeRunning() {
        AtomicBoolean ran = new AtomicBoolean();
        StepHandler strict = new StepHandler() {
            @Override
            public List<ValidationIssue> validateInput(Map<String, Object> input) {
                return List.of(new ValidationIssue("x", "is required"));
            }

            @Override
            public Map<String, Object> execute(ClaimedStep step) {
                ran.set(true);
                return Map.of();
            }
        };
        StepHandlerRegistry withStrictEcho = new StepHandlerRegistry(Map.of(
                StepType.ECHO, strict, StepType.SLEEP, new EchoHandler(),
                StepType.FLAKY, new EchoHandler(), StepType.AGGREGATE, new EchoHandler()));

        InvalidStepInputException e = assertThrows(InvalidStepInputException.class,
                () -> withStrictEcho.execute(Steps.claimed(StepType.ECHO, Map.of())));

        assertEquals("invalid input: x: is required", e.getMessage());
        assertFalse(e.isRetryable(), "the input is the same on every attempt");
        assertFalse(ran.get(), "the handler must not run with invalid input");
    }

    @Test
    void rejectsAHandlerThatReturnsNoOutput() {
        StepHandler silent = step -> null;
        StepHandlerRegistry withSilentEcho = new StepHandlerRegistry(Map.of(
                StepType.ECHO, silent, StepType.SLEEP, new EchoHandler(),
                StepType.FLAKY, new EchoHandler(), StepType.AGGREGATE, new EchoHandler()));

        assertThrows(NullPointerException.class, () -> withSilentEcho.execute(Steps.claimed(StepType.ECHO, Map.of())));
    }

    @Test
    void validatesInputForSubmission() {
        assertTrue(registry.validate(StepType.ECHO, Map.of()).isEmpty());
        assertEquals(List.of(new ValidationIssue("millis", "is required")), registry.validate(StepType.SLEEP, Map.of()));
    }
}
