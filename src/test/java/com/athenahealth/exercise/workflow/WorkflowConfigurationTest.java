package com.athenahealth.exercise.workflow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.dropwizard.configuration.ConfigurationSourceProvider;
import io.dropwizard.configuration.ConfigurationValidationException;
import io.dropwizard.configuration.FileConfigurationSourceProvider;
import io.dropwizard.configuration.ResourceConfigurationSourceProvider;
import io.dropwizard.configuration.SubstitutingSourceProvider;
import io.dropwizard.configuration.YamlConfigurationFactory;
import io.dropwizard.core.server.DefaultServerFactory;
import io.dropwizard.db.DataSourceFactory;
import io.dropwizard.jackson.Jackson;
import io.dropwizard.jersey.validation.Validators;
import io.dropwizard.jetty.HttpConnectorFactory;
import io.dropwizard.util.DataSize;
import io.dropwizard.util.Duration;
import java.util.Map;
import org.apache.commons.text.StringSubstitutor;
import org.junit.jupiter.api.Test;

class WorkflowConfigurationTest {

    private final YamlConfigurationFactory<WorkflowConfiguration> factory = new YamlConfigurationFactory<>(
            WorkflowConfiguration.class, Validators.newValidator(), Jackson.newObjectMapper(), "dw");

    @Test
    void shippedConfigLoadsWithDefaultsWhenNoEnvironmentVariablesAreSet() throws Exception {
        WorkflowConfiguration config = factory.build(shippedConfigWithEnvironment(Map.of()), "config.yml");

        DataSourceFactory database = config.getDataSourceFactory();
        assertEquals("org.postgresql.Driver", database.getDriverClass());
        assertEquals("jdbc:postgresql://localhost:5432/workflow", database.getUrl());
        assertEquals("workflow", database.getUser());
        assertEquals(0, database.getInitialSize(), "connections must be opened lazily");

        DefaultServerFactory server = (DefaultServerFactory) config.getServerFactory();
        assertEquals(8080, ((HttpConnectorFactory) server.getApplicationConnectors().get(0)).getPort());
        assertEquals(8081, ((HttpConnectorFactory) server.getAdminConnectors().get(0)).getPort());

        LimitsConfiguration limits = config.getLimits();
        assertEquals(100, limits.getMaxStepsPerWorkflow());
        assertEquals(DataSize.kibibytes(64), limits.getMaxPayloadSize());
        assertEquals(20, limits.getMaxRetriesCeiling());
        assertEquals(Duration.minutes(1), limits.getMaxSleep());
        WorkerConfiguration worker = config.getWorker();
        assertEquals(null, worker.getId(), "empty WORKER_ID means: generate one");
        assertEquals(4, worker.getConcurrency());
        assertEquals(Duration.milliseconds(500), worker.getPollInterval());
        assertEquals(Duration.seconds(5), worker.getErrorBackoff());
        assertEquals(Duration.seconds(8), worker.getShutdownGracePeriod());
        assertEquals(Duration.seconds(10), worker.getLeaseDuration());
        assertEquals(Duration.seconds(3), worker.getRenewInterval());
    }

    @Test
    void limitsFallBackToDefaultsWhenTheSectionIsMissing() throws Exception {
        WorkflowConfiguration config = factory.build(new ResourceConfigurationSourceProvider(), "test-config.yml");

        assertEquals(100, config.getLimits().getMaxStepsPerWorkflow());
        assertEquals(DataSize.kibibytes(64), config.getLimits().getMaxPayloadSize());
        assertEquals(20, config.getLimits().getMaxRetriesCeiling());
    }

    @Test
    void rejectsOutOfRangeLimits() {
        ConfigurationValidationException e = assertThrows(ConfigurationValidationException.class,
                () -> factory.build(new ResourceConfigurationSourceProvider(), "config-invalid-limits.yml"));

        assertTrue(e.getMessage().contains("limits.maxStepsPerWorkflow"), e.getMessage());
        assertTrue(e.getMessage().contains("limits.maxRetriesCeiling"), e.getMessage());
    }

    @Test
    void environmentVariablesOverrideDefaults() throws Exception {
        WorkflowConfiguration config = factory.build(shippedConfigWithEnvironment(Map.of(
                "DB_URL", "jdbc:postgresql://db:5432/workflow",
                "API_PORT", "9090",
                "WORKER_ID", "worker-1",
                "WORKER_CONCURRENCY", "8")), "config.yml");

        assertEquals("jdbc:postgresql://db:5432/workflow", config.getDataSourceFactory().getUrl());
        DefaultServerFactory server = (DefaultServerFactory) config.getServerFactory();
        assertEquals(9090, ((HttpConnectorFactory) server.getApplicationConnectors().get(0)).getPort());
        assertEquals("worker-1", config.getWorker().getId());
        assertEquals(8, config.getWorker().getConcurrency());
    }

    @Test
    void rejectsARenewIntervalLongerThanHalfTheLease() {
        ConfigurationValidationException e = assertThrows(ConfigurationValidationException.class,
                () -> factory.build(new ResourceConfigurationSourceProvider(), "config-invalid-lease.yml"));

        assertTrue(e.getMessage().contains("renewInterval must be at most half of leaseDuration"), e.getMessage());
    }

    @Test
    void rejectsConfigWithoutDatabaseUrl() {
        ConfigurationValidationException e = assertThrows(ConfigurationValidationException.class,
                () -> factory.build(new ResourceConfigurationSourceProvider(), "config-missing-db-url.yml"));

        assertTrue(e.getMessage().contains("database.url"), e.getMessage());
    }

    /**
     * Reads the shipped {@code config.yml} with the same {@code ${VAR:-default}} substitution as the application,
     * but from a fixed map instead of the real environment, so results don't depend on the machine running the test.
     */
    private static ConfigurationSourceProvider shippedConfigWithEnvironment(Map<String, String> environment) {
        return new SubstitutingSourceProvider(new FileConfigurationSourceProvider(), new StringSubstitutor(environment));
    }
}
