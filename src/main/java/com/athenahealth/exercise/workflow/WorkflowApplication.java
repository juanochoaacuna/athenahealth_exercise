package com.athenahealth.exercise.workflow;

import com.athenahealth.exercise.workflow.api.DatabaseExceptionMapper;
import com.athenahealth.exercise.workflow.api.WorkflowResource;
import com.athenahealth.exercise.workflow.cli.WorkerCommand;
import com.athenahealth.exercise.workflow.definition.DefinitionValidator;
import com.athenahealth.exercise.workflow.steps.StepHandlerRegistry;
import com.athenahealth.exercise.workflow.store.jdbi.JdbiSupport;
import com.athenahealth.exercise.workflow.store.jdbi.JdbiWorkflowStore;
import com.athenahealth.exercise.workflow.work.jdbi.JdbiWorkSource;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.dropwizard.assets.AssetsBundle;
import io.dropwizard.configuration.EnvironmentVariableSubstitutor;
import io.dropwizard.configuration.SubstitutingSourceProvider;
import io.dropwizard.core.Application;
import io.dropwizard.core.setup.Bootstrap;
import io.dropwizard.core.setup.Environment;
import io.dropwizard.db.PooledDataSourceFactory;
import io.dropwizard.jdbi3.JdbiFactory;
import io.dropwizard.migrations.MigrationsBundle;
import org.jdbi.v3.core.Jdbi;

/**
 * Entry point. One artifact, several commands:
 * <ul>
 *   <li>{@code server}: the HTTP API ({@link WorkflowResource}, under {@code /api/v1}) and the browser client
 *       at {@code /};</li>
 *   <li>{@code worker}: executes workflow steps ({@link WorkerCommand});</li>
 *   <li>{@code db migrate}: applies the schema ({@link MigrationsBundle}).</li>
 * </ul>
 */
public class WorkflowApplication extends Application<WorkflowConfiguration> {

    /** Where the HTTP API is mounted. Everything else is the browser client's static files. */
    public static final String API_URL_PATTERN = "/api/*";

    /** Name of the database health check, as reported on the admin {@code /healthcheck} endpoint. */
    public static final String DATABASE_HEALTH_CHECK = "postgresql";

    /** Set by {@link #run}; read by commands that run after it, such as {@link WorkerCommand}. */
    private volatile Services services;

    public static void main(String[] args) throws Exception {
        new WorkflowApplication().run(args);
    }

    @Override
    public String getName() {
        return "workflow-engine";
    }

    @Override
    public void initialize(Bootstrap<WorkflowConfiguration> bootstrap) {
        // Times as ISO-8601 strings (2026-11-26T15:00:00Z) rather than numbers.
        bootstrap.getObjectMapper().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        // Allow ${VAR:-default} in config.yml; non-strict so the defaults apply when a variable is unset.
        bootstrap.setConfigurationSourceProvider(new SubstitutingSourceProvider(
                bootstrap.getConfigurationSourceProvider(), new EnvironmentVariableSubstitutor(false)));

        bootstrap.addBundle(new MigrationsBundle<>() {
            @Override
            public PooledDataSourceFactory getDataSourceFactory(WorkflowConfiguration configuration) {
                return configuration.getDataSourceFactory();
            }
        });
        bootstrap.addCommand(new WorkerCommand(this));
        // The browser client: src/main/resources/assets, served at /.
        bootstrap.addBundle(new AssetsBundle("/assets", "/", "index.html", "browser-client"));
    }

    @Override
    public void run(WorkflowConfiguration configuration, Environment environment) {
        // Building Jdbi registers the connection pool with the lifecycle and a database health check.
        Jdbi jdbi = new JdbiFactory().build(environment, configuration.getDataSourceFactory(), DATABASE_HEALTH_CHECK);
        JdbiSupport.configure(jdbi, environment.getObjectMapper());

        services = new Services(
                new JdbiWorkflowStore(jdbi),
                new JdbiWorkSource(jdbi, configuration.getWorker().getLeaseDuration().toJavaDuration()),
                StepHandlerRegistry.defaults(configuration.getLimits()));

        // Only served by the server command; other commands build the same environment but serve nothing.
        environment.jersey().setUrlPattern(API_URL_PATTERN); // so / is free for the browser client
        DefinitionValidator validator = new DefinitionValidator(
                configuration.getLimits(), environment.getObjectMapper(), services.stepHandlers());
        environment.jersey().register(new WorkflowResource(services.store(), validator));
        environment.jersey().register(new DatabaseExceptionMapper());
    }

    /**
     * The services built by {@link #run}.
     *
     * @throws IllegalStateException if called before {@link #run}
     */
    public Services services() {
        Services current = services;
        if (current == null) {
            throw new IllegalStateException("services are only available once the application has run");
        }
        return current;
    }
}
