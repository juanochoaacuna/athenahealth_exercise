package com.athenahealth.exercise.workflow.testing;

import com.athenahealth.exercise.workflow.WorkflowApplication;
import com.athenahealth.exercise.workflow.WorkflowConfiguration;
import com.athenahealth.exercise.workflow.store.jdbi.JdbiSupport;
import io.dropwizard.core.cli.Cli;
import io.dropwizard.core.setup.Bootstrap;
import io.dropwizard.jackson.Jackson;
import io.dropwizard.util.JarLocation;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.sqlobject.SqlObjectPlugin;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * One real PostgreSQL, in Docker, shared by every test in the run. It is started on first use, migrated with the
 * application's own {@code db migrate} command, and removed by Testcontainers when the JVM exits.
 *
 * <p>Docker is required: without it, tests that use this class fail.
 */
public final class PostgresTestDatabase {

    /** Pinned image, the same version the application is deployed with. */
    public static final String IMAGE = "postgres:19.0";

    /**
     * Never closed on purpose: one container serves every test class in the run, so there is no point at which our
     * code could close it. Testcontainers' cleanup container (Ryuk) removes it when the test JVM exits, even after a
     * crash, so nothing is left running.
     */
    @SuppressWarnings("resource")
    private static final PostgreSQLContainer CONTAINER = new PostgreSQLContainer(IMAGE);
    private static final Jdbi JDBI;

    static {
        CONTAINER.start();
        Optional<Throwable> failure = runCommand("db", "migrate");
        if (failure.isPresent()) {
            throw new IllegalStateException("db migrate failed against the test database", failure.get());
        }
        JDBI = Jdbi.create(CONTAINER.getJdbcUrl(), CONTAINER.getUsername(), CONTAINER.getPassword());
        JDBI.installPlugin(new SqlObjectPlugin());
        JdbiSupport.configure(JDBI, Jackson.newObjectMapper());
    }

    private PostgresTestDatabase() {}

    /** A Jdbi instance configured like the application's. */
    public static Jdbi jdbi() {
        return JDBI;
    }

    public static String jdbcUrl() {
        return CONTAINER.getJdbcUrl();
    }

    public static String username() {
        return CONTAINER.getUsername();
    }

    public static String password() {
        return CONTAINER.getPassword();
    }

    /** Empties every application table, so each test starts from a clean database. */
    public static void truncateAll() {
        JDBI.useHandle(handle -> handle.execute("TRUNCATE step_executions, step_dependencies, steps, workflows"));
    }

    /**
     * Runs an application command (e.g. {@code db migrate}) against the test database, exactly as the jar would.
     * Returns the failure, if any.
     */
    public static Optional<Throwable> runCommand(String... command) {
        WorkflowApplication application = new WorkflowApplication();
        Bootstrap<WorkflowConfiguration> bootstrap = new Bootstrap<>(application);
        application.initialize(bootstrap);
        Cli cli = new Cli(new JarLocation(PostgresTestDatabase.class), bootstrap,
                new ByteArrayOutputStream(), new ByteArrayOutputStream());

        String[] args = new String[command.length + 1];
        System.arraycopy(command, 0, args, 0, command.length);
        args[command.length] = configFile().toString();
        return cli.run(args);
    }

    /** A minimal config file pointing at the container. */
    private static Path configFile() {
        try {
            Path file = Files.createTempFile("workflow-test-config", ".yml");
            file.toFile().deleteOnExit();
            Files.writeString(file, """
                    database:
                      driverClass: org.postgresql.Driver
                      url: %s
                      user: %s
                      password: %s
                    logging:
                      level: WARN
                    """.formatted(CONTAINER.getJdbcUrl(), CONTAINER.getUsername(), CONTAINER.getPassword()),
                    StandardCharsets.UTF_8);
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
