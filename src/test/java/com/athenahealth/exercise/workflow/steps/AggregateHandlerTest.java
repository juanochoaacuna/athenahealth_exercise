package com.athenahealth.exercise.workflow.steps;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.athenahealth.exercise.workflow.definition.StepType;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AggregateHandlerTest {

    private static final UUID B = UUID.fromString("00000000-0000-0000-0000-00000000000b");
    private static final UUID C = UUID.fromString("00000000-0000-0000-0000-00000000000c");

    private final AggregateHandler handler = new AggregateHandler();

    @Test
    void collectsDependencyOutputsByStepIdWithoutMerging() {
        // Both outputs have a "value" key: merging would lose one of them.
        Map<UUID, Map<String, Object>> outputs = Map.of(C, Map.of("value", 2), B, Map.of("value", 1));

        Map<String, Object> result = handler.execute(Steps.claimed(StepType.AGGREGATE, Map.of(), outputs, 1));

        assertEquals(Map.of(
                "inputs", Map.of(B.toString(), Map.of("value", 1), C.toString(), Map.of("value", 2)),
                "count", 2), result);
        assertEquals(List.of(B.toString(), C.toString()), List.copyOf(((Map<?, ?>) result.get("inputs")).keySet()),
                "ordered by step id");
    }

    @Test
    void worksWithoutDependencies() {
        assertEquals(Map.of("inputs", Map.of(), "count", 0),
                handler.execute(Steps.claimed(StepType.AGGREGATE, Map.of())));
    }
}
