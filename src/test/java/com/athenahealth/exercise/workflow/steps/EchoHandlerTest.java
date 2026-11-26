package com.athenahealth.exercise.workflow.steps;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.athenahealth.exercise.workflow.definition.StepType;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EchoHandlerTest {

    private final EchoHandler handler = new EchoHandler();

    @Test
    void outputsItsInput() {
        Map<String, Object> input = Map.of("message", "hi", "nested", Map.of("n", 1));
        assertEquals(input, handler.execute(Steps.claimed(StepType.ECHO, input)));
    }

    @Test
    void acceptsAnyInput() {
        assertEquals(List.of(), handler.validateInput(Map.of("anything", List.of(1, 2))));
        assertEquals(List.of(), handler.validateInput(Map.of()));
    }
}
