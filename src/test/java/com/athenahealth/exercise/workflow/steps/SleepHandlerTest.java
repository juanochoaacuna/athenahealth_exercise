package com.athenahealth.exercise.workflow.steps;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athenahealth.exercise.workflow.definition.StepType;
import com.athenahealth.exercise.workflow.definition.ValidationIssue;
import java.math.BigInteger;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class SleepHandlerTest {

    private final SleepHandler handler = new SleepHandler(Duration.ofSeconds(60));
    private final ExecutorService thread = Executors.newSingleThreadExecutor();

    @AfterEach
    void stopThread() {
        thread.shutdownNow();
    }

    @Test
    void sleepsForTheRequestedTime() throws Exception {
        long started = System.nanoTime();

        Map<String, Object> output = handler.execute(Steps.claimed(StepType.SLEEP, Map.of("millis", 50)));

        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) >= 50);
        assertEquals(Map.of("sleptMillis", 50L), output);
    }

    @Test
    void stopsAtOnceWhenInterrupted() throws Exception {
        Future<Map<String, Object>> sleeping =
                thread.submit(() -> handler.execute(Steps.claimed(StepType.SLEEP, Map.of("millis", 60_000))));
        Thread.sleep(100);

        long interrupted = System.nanoTime();
        sleeping.cancel(true);
        thread.shutdown();

        assertTrue(thread.awaitTermination(2, TimeUnit.SECONDS), "the sleep must end promptly");
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - interrupted) < 2_000);
    }

    @Test
    void interruptionSurfacesAsInterruptedException() {
        Thread.currentThread().interrupt();
        try {
            assertThrows(InterruptedException.class,
                    () -> handler.execute(Steps.claimed(StepType.SLEEP, Map.of("millis", 1_000))));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void acceptsZeroAndTheMaximum() {
        assertEquals(List.of(), handler.validateInput(Map.of("millis", 0)));
        assertEquals(List.of(), handler.validateInput(Map.of("millis", 60_000)));
    }

    @Test
    void requiresMillis() {
        assertEquals(List.of(new ValidationIssue("millis", "is required")), handler.validateInput(Map.of()));
    }

    @Test
    void rejectsValuesOutOfRange() {
        assertEquals(List.of(new ValidationIssue("millis", "must be at least 0")),
                handler.validateInput(Map.of("millis", -1)));
        assertEquals(List.of(new ValidationIssue("millis", "must be at most 60000 (limits.maxSleep)")),
                handler.validateInput(Map.of("millis", 60_001)));
        assertEquals(List.of(new ValidationIssue("millis", "must be at most 60000 (limits.maxSleep)")),
                handler.validateInput(Map.of("millis", new BigInteger("99999999999999999999"))));
    }

    @Test
    void rejectsValuesThatAreNotWholeNumbers() {
        assertEquals(List.of(new ValidationIssue("millis", "must be a whole number, got \"500\"")),
                handler.validateInput(Map.of("millis", "500")));
        assertEquals(List.of(new ValidationIssue("millis", "must be a whole number, got 1.5")),
                handler.validateInput(Map.of("millis", 1.5)));
    }

}
