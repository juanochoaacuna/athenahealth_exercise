package com.athenahealth.exercise.workflow;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.dropwizard.core.Configuration;
import io.dropwizard.db.DataSourceFactory;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

/** Configuration shared by every command (API server, worker, migrations). */
public class WorkflowConfiguration extends Configuration {

    @Valid
    @NotNull
    private DataSourceFactory database = new DataSourceFactory();

    @JsonProperty("database")
    public DataSourceFactory getDataSourceFactory() {
        return database;
    }

    @JsonProperty("database")
    public void setDataSourceFactory(DataSourceFactory database) {
        this.database = database;
    }

    @Valid
    @NotNull
    private LimitsConfiguration limits = new LimitsConfiguration();

    @JsonProperty("limits")
    public LimitsConfiguration getLimits() {
        return limits;
    }

    @JsonProperty("limits")
    public void setLimits(LimitsConfiguration limits) {
        this.limits = limits;
    }

    @Valid
    @NotNull
    private WorkerConfiguration worker = new WorkerConfiguration();

    @JsonProperty("worker")
    public WorkerConfiguration getWorker() {
        return worker;
    }

    @JsonProperty("worker")
    public void setWorker(WorkerConfiguration worker) {
        this.worker = worker;
    }
}
