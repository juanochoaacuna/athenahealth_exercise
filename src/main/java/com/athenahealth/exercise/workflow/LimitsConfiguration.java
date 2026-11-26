package com.athenahealth.exercise.workflow;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.dropwizard.util.DataSize;
import io.dropwizard.util.Duration;
import io.dropwizard.validation.MinDataSize;
import io.dropwizard.validation.MinDuration;
import java.util.concurrent.TimeUnit;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/** The {@code limits} section of the configuration: bounds on what a submitted workflow may contain. */
public class LimitsConfiguration {

    @Min(1)
    private int maxStepsPerWorkflow = 100;

    @NotNull
    @MinDataSize(1)
    private DataSize maxPayloadSize = DataSize.kibibytes(64);

    @Min(0)
    private int maxRetriesCeiling = 20;

    @NotNull
    @MinDuration(value = 1, unit = TimeUnit.MILLISECONDS)
    private Duration maxSleep = Duration.minutes(1);

    /** Most steps a single workflow may have. */
    @JsonProperty
    public int getMaxStepsPerWorkflow() {
        return maxStepsPerWorkflow;
    }

    @JsonProperty
    public void setMaxStepsPerWorkflow(int maxStepsPerWorkflow) {
        this.maxStepsPerWorkflow = maxStepsPerWorkflow;
    }

    /** Largest a step's {@code input} may be, measured as serialized JSON. */
    @JsonProperty
    public DataSize getMaxPayloadSize() {
        return maxPayloadSize;
    }

    @JsonProperty
    public void setMaxPayloadSize(DataSize maxPayloadSize) {
        this.maxPayloadSize = maxPayloadSize;
    }

    /** Highest {@code maxRetries} any step may ask for. */
    @JsonProperty
    public int getMaxRetriesCeiling() {
        return maxRetriesCeiling;
    }

    @JsonProperty
    public void setMaxRetriesCeiling(int maxRetriesCeiling) {
        this.maxRetriesCeiling = maxRetriesCeiling;
    }

    /** Longest a {@code sleep} step may ask to wait. */
    @JsonProperty
    public Duration getMaxSleep() {
        return maxSleep;
    }

    @JsonProperty
    public void setMaxSleep(Duration maxSleep) {
        this.maxSleep = maxSleep;
    }
}
