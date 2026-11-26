package com.athenahealth.exercise.workflow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.dropwizard.core.cli.Command;
import io.dropwizard.core.setup.Bootstrap;
import io.dropwizard.testing.ResourceHelpers;
import io.dropwizard.testing.junit5.DropwizardAppExtension;
import io.dropwizard.testing.junit5.DropwizardExtensionsSupport;
import jakarta.ws.rs.core.Response;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(DropwizardExtensionsSupport.class)
class WorkflowApplicationTest {

    private static final DropwizardAppExtension<WorkflowConfiguration> APP = new DropwizardAppExtension<>(
            WorkflowApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

    @Test
    void registersWorkerAndMigrationCommands() {
        WorkflowApplication application = new WorkflowApplication();
        Bootstrap<WorkflowConfiguration> bootstrap = new Bootstrap<>(application);

        application.initialize(bootstrap);

        Set<String> commands = bootstrap.getCommands().stream().map(Command::getName).collect(Collectors.toSet());
        assertTrue(commands.containsAll(Set.of("worker", "db")), "commands: " + commands);
    }

    @Test
    void buildsItsServicesWhenItRuns() {
        Services services = APP.<WorkflowApplication>getApplication().services();

        assertNotNull(services.store());
        assertNotNull(services.workSource());
        assertNotNull(services.stepHandlers());
    }

    @Test
    void servicesAreUnavailableBeforeItRuns() {
        assertThrows(IllegalStateException.class, () -> new WorkflowApplication().services());
    }

    @Test
    void serverStartsAndAnswersOnTheAdminPort() {
        try (Response ping = adminGet("/ping")) {
            assertEquals(200, ping.getStatus());
        }
    }

    @Test
    void reportsDatabaseHealthCheck() {
        // The test database is unreachable, so the overall status is unhealthy; what matters here is that the
        // database check is registered and reported.
        try (Response health = adminGet("/healthcheck")) {
            String body = health.readEntity(String.class);
            assertTrue(body.contains("\"" + WorkflowApplication.DATABASE_HEALTH_CHECK + "\""), body);
        }
    }

    private static Response adminGet(String path) {
        return APP.client().target("http://localhost:" + APP.getAdminPort() + path).request().get();
    }

    @Test
    void theApiAnswersServiceUnavailableWhileTheDatabaseIsUnreachable() {
        Response response = APP.client()
                .target("http://localhost:%d/api/v1/workflows".formatted(APP.getLocalPort()))
                .request()
                .get();

        assertEquals(503, response.getStatus());
        assertNotNull(response.getHeaderString("Retry-After"));
    }
}
