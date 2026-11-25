package com.athenahealth.exercise.workflow.definition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.dropwizard.jackson.Jackson;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Reading definitions from JSON with the same ObjectMapper configuration Dropwizard uses. */
class WorkflowDefinitionJsonTest {

    private final ObjectMapper mapper = Jackson.newObjectMapper();

    @Test
    void readsAFullDefinition() throws Exception {
        WorkflowDefinition definition = mapper.readValue("""
                {
                  "name": "order-pipeline",
                  "steps": [
                    { "id": "00000000-0000-0000-0000-00000000000a", "type": "echo",
                      "input": { "message": "hi", "nested": { "n": 1 } } },
                    { "id": "00000000-0000-0000-0000-00000000000b", "type": "sleep",
                      "input": { "millis": 500 },
                      "dependsOn": ["00000000-0000-0000-0000-00000000000a"],
                      "retry": { "maxRetries": 5, "initialBackoffMs": 200, "maxBackoffMs": 4000, "multiplier": 3.0 } }
                  ]
                }
                """, WorkflowDefinition.class);

        assertEquals("order-pipeline", definition.name());
        assertEquals(2, definition.steps().size());

        StepDefinition first = definition.steps().get(0);
        assertEquals("00000000-0000-0000-0000-00000000000a", first.id());
        assertEquals("echo", first.type());
        assertEquals(Map.of("message", "hi", "nested", Map.of("n", 1)), first.input());

        StepDefinition second = definition.steps().get(1);
        assertEquals(List.of("00000000-0000-0000-0000-00000000000a"), second.dependsOn());
        assertEquals(new RetryPolicy(5, 200, 4000, 3.0), second.retry());
    }

    @Test
    void appliesDefaultsWhenOptionalFieldsAreMissing() throws Exception {
        StepDefinition step = mapper.readValue("""
                { "id": "00000000-0000-0000-0000-00000000000a", "type": "echo" }
                """, StepDefinition.class);

        assertEquals(Map.of(), step.input());
        assertEquals(List.of(), step.dependsOn());
        assertEquals(RetryPolicy.DEFAULT, step.retry());
    }

    @Test
    void fillsMissingRetryFieldsFromDefaults() throws Exception {
        RetryPolicy retry = mapper.readValue("{ \"maxRetries\": 7 }", RetryPolicy.class);

        assertEquals(new RetryPolicy(7, RetryPolicy.DEFAULT.initialBackoffMs(), RetryPolicy.DEFAULT.maxBackoffMs(),
                RetryPolicy.DEFAULT.multiplier()), retry);
    }

    @Test
    void ignoresUnknownFields() throws Exception {
        WorkflowDefinition definition = mapper.readValue("""
                { "name": "w", "owner": "someone",
                  "steps": [ { "id": "00000000-0000-0000-0000-00000000000a", "type": "echo", "dependson": ["typo"],
                               "retry": { "maxRetries": 1, "jitter": true } } ] }
                """, WorkflowDefinition.class);

        StepDefinition step = definition.steps().get(0);
        assertEquals(List.of(), step.dependsOn(), "misspelled field is ignored, not treated as dependsOn");
        assertEquals(1, step.retry().maxRetries());
    }

    @Test
    void keepsInvalidValuesSoTheValidatorCanReportThem() throws Exception {
        WorkflowDefinition definition = mapper.readValue("""
                { "steps": [ { "id": "not-a-uuid", "type": "teleport", "dependsOn": [null] } ] }
                """, WorkflowDefinition.class);

        StepDefinition step = definition.steps().get(0);
        assertEquals(null, definition.name());
        assertEquals("not-a-uuid", step.id());
        assertEquals("teleport", step.type());
        assertEquals(1, step.dependsOn().size());
        assertEquals(null, step.dependsOn().get(0));
    }

    @Test
    void definitionsAreImmutable() throws Exception {
        WorkflowDefinition definition = mapper.readValue("""
                { "name": "w", "steps": [ { "id": "00000000-0000-0000-0000-00000000000a", "type": "echo",
                                            "input": { "k": "v" }, "dependsOn": [] } ] }
                """, WorkflowDefinition.class);
        StepDefinition step = definition.steps().get(0);

        assertThrows(UnsupportedOperationException.class, () -> definition.steps().clear());
        assertThrows(UnsupportedOperationException.class, () -> step.input().put("k", "changed"));
        assertThrows(UnsupportedOperationException.class, () -> step.dependsOn().add("x"));
    }

    @Test
    void inputMustBeAJsonObject() {
        Exception e = assertThrows(Exception.class, () -> mapper.readValue("""
                { "id": "00000000-0000-0000-0000-00000000000a", "type": "echo", "input": [1, 2] }
                """, StepDefinition.class));
        assertTrue(e.getMessage().contains("input"), e.getMessage());
    }
}
