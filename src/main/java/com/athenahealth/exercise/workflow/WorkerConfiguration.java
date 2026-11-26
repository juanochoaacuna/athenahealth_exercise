package com.athenahealth.exercise.workflow;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.dropwizard.util.Duration;
import io.dropwizard.validation.MinDuration;
import io.dropwizard.validation.ValidationMethod;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.concurrent.TimeUnit;

/** The {@code worker} section of the configuration: how a worker process runs steps. */
public class WorkerConfiguration {

    private String id;

    @Min(1)
    @Max(256)
    private int concurrency = 4;

    @NotNull
    @MinDuration(value = 1, unit = TimeUnit.MILLISECONDS)
    private Duration pollInterval = Duration.milliseconds(500);

    @NotNull
    @MinDuration(value = 1, unit = TimeUnit.MILLISECONDS)
    private Duration errorBackoff = Duration.seconds(5);

    @NotNull
    private Duration shutdownGracePeriod = Duration.seconds(8);

    @NotNull
    @MinDuration(value = 1, unit = TimeUnit.MILLISECONDS)
    private Duration leaseDuration = Duration.seconds(10);

    @NotNull
    @MinDuration(value = 1, unit = TimeUnit.MILLISECONDS)
    private Duration renewInterval = Duration.seconds(3);

    /** Identifies this worker in claims and logs. When absent, the host name plus a random suffix is used. */
    @JsonProperty
    public String getId() {
        return id;
    }

    @JsonProperty
    public void setId(String id) {
        this.id = id;
    }

    /** How many steps this worker runs at the same time. */
    @JsonProperty
    public int getConcurrency() {
        return concurrency;
    }

    @JsonProperty
    public void setConcurrency(int concurrency) {
        this.concurrency = concurrency;
    }

    /** How long an idle worker waits before looking for work again. */
    @JsonProperty
    public Duration getPollInterval() {
        return pollInterval;
    }

    @JsonProperty
    public void setPollInterval(Duration pollInterval) {
        this.pollInterval = pollInterval;
    }

    /** How long to wait before trying again when the work source can't be reached. */
    @JsonProperty
    public Duration getErrorBackoff() {
        return errorBackoff;
    }

    @JsonProperty
    public void setErrorBackoff(Duration errorBackoff) {
        this.errorBackoff = errorBackoff;
    }

    /** On shutdown, how long running steps may take to finish before they are interrupted. */
    @JsonProperty
    public Duration getShutdownGracePeriod() {
        return shutdownGracePeriod;
    }

    @JsonProperty
    public void setShutdownGracePeriod(Duration shutdownGracePeriod) {
        this.shutdownGracePeriod = shutdownGracePeriod;
    }

    /**
     * How long a claimed step stays reserved for this worker without being renewed. If the worker stops renewing
     * (it crashed, or lost the database), any worker may take the step over once this has passed.
     */
    @JsonProperty
    public Duration getLeaseDuration() {
        return leaseDuration;
    }

    @JsonProperty
    public void setLeaseDuration(Duration leaseDuration) {
        this.leaseDuration = leaseDuration;
    }

    /** How often the worker renews the leases of its running steps, and looks for expired leases to recover. */
    @JsonProperty
    public Duration getRenewInterval() {
        return renewInterval;
    }

    @JsonProperty
    public void setRenewInterval(Duration renewInterval) {
        this.renewInterval = renewInterval;
    }

    /** At most half the lease, so one late or failed renewal doesn't lose it. */
    @JsonIgnore
    @ValidationMethod(message = "renewInterval must be at most half of leaseDuration")
    public boolean isRenewIntervalAtMostHalfTheLease() {
        return leaseDuration == null || renewInterval == null
                || renewInterval.toNanoseconds() * 2 <= leaseDuration.toNanoseconds();
    }
}
