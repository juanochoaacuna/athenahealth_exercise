package com.athenahealth.exercise.workflow.definition;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Optional;
import org.junit.jupiter.api.Test;

class StepTypeTest {

    @Test
    void looksUpTypesByTheirDefinitionName() {
        assertEquals(Optional.of(StepType.ECHO), StepType.fromJsonName("echo"));
        assertEquals(Optional.of(StepType.AGGREGATE), StepType.fromJsonName("aggregate"));
    }

    @Test
    void lookupIsExact() {
        assertEquals(Optional.empty(), StepType.fromJsonName("ECHO"));
        assertEquals(Optional.empty(), StepType.fromJsonName("teleport"));
        assertEquals(Optional.empty(), StepType.fromJsonName(null));
    }

    @Test
    void listsKnownNamesForErrorMessages() {
        assertEquals("echo, sleep, flaky, aggregate", StepType.knownNames());
    }
}
