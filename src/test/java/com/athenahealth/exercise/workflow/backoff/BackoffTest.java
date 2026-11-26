package com.athenahealth.exercise.workflow.backoff;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.athenahealth.exercise.workflow.definition.RetryPolicy;
import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class BackoffTest {

    @Test
    void growsExponentiallyFromTheInitialDelayUpToTheCap() {
        assertEquals(List.of(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L),
                delays(RetryPolicy.DEFAULT, 7));
    }

    @Test
    void aMultiplierOfOneGivesAFixedDelay() {
        assertEquals(List.of(500L, 500L, 500L), delays(new RetryPolicy(3, 500, 10_000, 1.0), 3));
    }

    @Test
    void supportsFractionalMultipliers() {
        assertEquals(List.of(1_000L, 1_500L, 2_250L), delays(new RetryPolicy(3, 1_000, 10_000, 1.5), 3));
    }

    @Test
    void staysAtTheCapForVeryLateAttempts() {
        RetryPolicy policy = new RetryPolicy(20, 1_000, 60_000, 10.0);

        assertEquals(Duration.ofMinutes(1), Backoff.delay(policy, 1_000), "no overflow");
        assertEquals(Duration.ofMinutes(1), Backoff.delay(policy, Integer.MAX_VALUE));
    }

    @Test
    void rejectsAttemptNumbersBelowOne() {
        assertThrows(IllegalArgumentException.class, () -> Backoff.delay(RetryPolicy.DEFAULT, 0));
    }

    private static List<Long> delays(RetryPolicy policy, int attempts) {
        return IntStream.rangeClosed(1, attempts).mapToObj(n -> Backoff.delay(policy, n).toMillis()).toList();
    }
}
