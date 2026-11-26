package com.athenahealth.exercise.workflow;

import com.athenahealth.exercise.workflow.cli.WorkerCommand;
import com.athenahealth.exercise.workflow.steps.StepHandlerRegistry;
import com.athenahealth.exercise.workflow.store.jdbi.JdbiSupport;
import com.athenahealth.exercise.workflow.store.jdbi.JdbiWorkflowStore;
import com.athenahealth.exercise.workflow.work.jdbi.JdbiWorkSource;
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
 *   <li>{@code server}: the HTTP API (built into Dropwizard);</li>
 *   <li>{@code worker}: executes workflow steps ({@link WorkerCommand});</li>
 *   <li>{@code db migrate}: applies the schema ({@link MigrationsBundle}).</li>
 * </ul>
 */
public class WorkflowApplication extends Application<WorkflowConfiguration> {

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
        // API resources are registered here in a later commit.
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
