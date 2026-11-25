package com.athenahealth.exercise.workflow.definition;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * How a step is retried after a failed attempt.
 *
 * @param maxRetries       retries after the first attempt; {@code 2} means up to 3 attempts in total
 * @param initialBackoffMs delay before the first retry
 * @param maxBackoffMs     upper bound on any delay
 * @param multiplier       growth factor between consecutive delays (exponential backoff)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RetryPolicy(int maxRetries, long initialBackoffMs, long maxBackoffMs, double multiplier) {

    /** Used when a step has no {@code retry} block, and for any field a {@code retry} block leaves out. */
    public static final RetryPolicy DEFAULT = new RetryPolicy(3, 1_000, 30_000, 2.0);

    /** Builds a policy from JSON, filling fields that are absent with {@link #DEFAULT}'s values. */
    @JsonCreator
    public static RetryPolicy fromJson(
            @JsonProperty("maxRetries") Integer maxRetries,
            @JsonProperty("initialBackoffMs") Long initialBackoffMs,
            @JsonProperty("maxBackoffMs") Long maxBackoffMs,
            @JsonProperty("multiplier") Double multiplier) {
        return new RetryPolicy(
                maxRetries != null ? maxRetries : DEFAULT.maxRetries,
                initialBackoffMs != null ? initialBackoffMs : DEFAULT.initialBackoffMs,
                maxBackoffMs != null ? maxBackoffMs : DEFAULT.maxBackoffMs,
                multiplier != null ? multiplier : DEFAULT.multiplier);
    }
}
