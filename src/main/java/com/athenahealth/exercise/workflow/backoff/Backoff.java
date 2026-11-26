package com.athenahealth.exercise.workflow.backoff;

import com.athenahealth.exercise.workflow.definition.RetryPolicy;
import java.time.Duration;
import java.util.Objects;

/**
 * Exponential backoff with a cap: how long a step waits before its next attempt.
 *
 * <p>The delay after failed attempt {@code n} is {@code initialBackoffMs × multiplier^(n−1)}, capped at
 * {@code maxBackoffMs}. With the defaults (1 s, ×2, 30 s) that is 1 s, 2 s, 4 s, 8 s, 16 s, 30 s, 30 s, ... There is
 * no jitter, so delays are predictable in tests and demos.
 */
public final class Backoff {

    private Backoff() {}

    /**
     * @param failedAttempt which attempt just failed, counted from 1 since the workflow was (re)started
     */
    public static Duration delay(RetryPolicy policy, int failedAttempt) {
        Objects.requireNonNull(policy, "policy");
        if (failedAttempt < 1) {
            throw new IllegalArgumentException("failedAttempt must be at least 1, was " + failedAttempt);
        }
        // In floating point, so a large exponent saturates to infinity instead of overflowing; the cap then applies.
        double millis = policy.initialBackoffMs() * Math.pow(policy.multiplier(), failedAttempt - 1);
        return Duration.ofMillis((long) Math.min(millis, policy.maxBackoffMs()));
    }
}
