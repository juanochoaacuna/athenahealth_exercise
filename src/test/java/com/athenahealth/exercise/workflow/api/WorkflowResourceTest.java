package com.athenahealth.exercise.workflow.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athenahealth.exercise.workflow.LimitsConfiguration;
import com.athenahealth.exercise.workflow.definition.DefinitionValidator;
import com.athenahealth.exercise.workflow.steps.StepHandlerRegistry;
import com.athenahealth.exercise.workflow.store.ExecutionStatus;
import com.athenahealth.exercise.workflow.store.StepExecution;
import com.athenahealth.exercise.workflow.store.WorkflowStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.dropwizard.jackson.Jackson;
import io.dropwizard.testing.junit5.DropwizardExtensionsSupport;
import io.dropwizard.testing.junit5.ResourceExtension;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jdbi.v3.core.ConnectionException;
import org.jdbi.v3.core.statement.UnableToExecuteStatementException;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * The HTTP API over an in-memory store: status codes, body shapes and validation. The resource is tested on its own,
 * so its paths lack the {@code /api} prefix the application mounts it under.
 */
@ExtendWith(DropwizardExtensionsSupport.class)
class WorkflowResourceTest {

    private static final String A = "00000000-0000-0000-0000-00000000000a";
    private static final String B = "00000000-0000-0000-0000-00000000000b";
    private static final ObjectMapper MAPPER = Jackson.newObjectMapper()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private final InMemoryWorkflowStore store = new InMemoryWorkflowStore();
    private final ResourceExtension resources = ResourceExtension.builder()
            .setMapper(MAPPER)
            .addResource(new WorkflowResource(store, new DefinitionValidator(new LimitsConfiguration(), MAPPER,
                    StepHandlerRegistry.defaults(new LimitsConfiguration()))))
            .addProvider(new DatabaseExceptionMapper())
            .build();

    @Nested
    class Submitting {

        @Test
        void storesAValidWorkflowAndPointsToIt() {
            Response response = submit(twoSteps(""));

            assertEquals(201, response.getStatus());
            JsonNode body = response.readEntity(JsonNode.class);
            String id = body.get("id").asText();
            assertTrue(response.getLocation().getPath().endsWith("/v1/workflows/" + id), response.getLocation().toString());
            assertEquals("two steps", body.get("name").asText());
            assertEquals("PENDING", body.get("status").asText());
            assertTrue(body.get("createdAt").isTextual(), "times are ISO-8601 strings: " + body.get("createdAt"));
            assertEquals(0, body.get("warnings").size());
        }

        @Test
        void returnsWarningsAlongsideTheWorkflow() {
            Response response = submit(twoSteps("\"" + A + "\""));

            assertEquals(201, response.getStatus());
            JsonNode warning = response.readEntity(JsonNode.class).get("warnings").get(0);
            assertEquals("steps[1].dependsOn[1]", warning.get("path").asText());
        }

        @Test
        void rejectsAnInvalidDefinitionListingEveryProblem() {
            Response response = submit("""
                    {"name": "bad", "steps": [
                      {"id": "%s", "type": "teleport"},
                      {"id": "%s", "type": "echo", "dependsOn": ["%s"]}]}
                    """.formatted(A, B, B));

            assertEquals(422, response.getStatus());
            JsonNode body = response.readEntity(JsonNode.class);
            assertEquals(422, body.get("code").asInt());
            assertEquals("the workflow definition is invalid", body.get("message").asText());
            List<String> paths = body.get("errors").findValuesAsText("path");
            assertEquals(List.of("steps[0].type", "steps[1].dependsOn[0]"), paths);
            assertEquals(0, store.listWorkflows(10, 0).size(), "nothing is stored");
        }

        @Test
        void rejectsMalformedJson() {
            Response response = submit("{\"name\": ");

            assertEquals(400, response.getStatus());
            assertEquals(400, response.readEntity(JsonNode.class).get("code").asInt());
        }

        @Test
        void rejectsAnEmptyBody() {
            Response response = workflows().request().post(Entity.entity("", MediaType.APPLICATION_JSON_TYPE));

            assertEquals(400, response.getStatus());
        }
    }

    @Nested
    class Reading {

        @Test
        void returnsAWorkflowWithItsSteps() {
            String id = submitted();

            Response response = workflows().path(id).request().get();

            assertEquals(200, response.getStatus());
            JsonNode body = response.readEntity(JsonNode.class);
            assertEquals(id, body.get("id").asText());
            assertEquals("PENDING", body.get("status").asText());
            JsonNode second = body.get("steps").get(1);
            assertEquals(B, second.get("id").asText());
            assertEquals("echo", second.get("type").asText());
            assertEquals(A, second.get("dependsOn").get(0).asText());
            assertEquals(3, second.get("retry").get("maxRetries").asInt());
            assertEquals(0, second.get("attempts").asInt());
            assertEquals("PENDING", second.get("status").asText());
        }

        @Test
        void returnsTheDefinitionAsSubmitted() {
            String id = submitted();

            JsonNode definition = workflows().path(id).path("definition").request().get(JsonNode.class);

            assertEquals("two steps", definition.get("name").asText());
            assertEquals(2, definition.get("steps").size());
        }

        @Test
        void returnsTheExecutionHistory() {
            String id = submitted();
            Instant start = Instant.parse("2026-01-01T00:00:00Z");
            store.setExecutions(UUID.fromString(id), List.of(
                    new StepExecution(UUID.fromString(id), UUID.fromString(A), 1, "w1", ExecutionStatus.FAILED,
                            "boom", true, start, start.plusSeconds(1)),
                    new StepExecution(UUID.fromString(id), UUID.fromString(A), 2, "w2", ExecutionStatus.COMPLETED,
                            null, null, start.plusSeconds(2), start.plusSeconds(3))));

            JsonNode history = workflows().path(id).path("executions").request().get(JsonNode.class);

            assertEquals(2, history.size());
            assertEquals("FAILED", history.get(0).get("status").asText());
            assertEquals("boom", history.get(0).get("error").asText());
            assertTrue(history.get(0).get("retryable").asBoolean());
            assertEquals("w2", history.get(1).get("workerId").asText());
            assertEquals("2026-01-01T00:00:02Z", history.get(1).get("startedAt").asText());
        }

        @Test
        void unknownWorkflowsAreNotFound() {
            String unknown = UUID.randomUUID().toString();

            for (String path : List.of("", "/executions", "/definition")) {
                Response response = workflows().path(unknown + path).request().get();
                assertEquals(404, response.getStatus(), path);
                assertEquals("workflow " + unknown + " not found", response.readEntity(JsonNode.class).get("message").asText());
            }
            assertEquals(404, workflows().path("not-a-uuid").request().get().getStatus());
        }
    }

    @Nested
    class Listing {

        @Test
        void listsNewestFirstAPageAtATime() {
            String first = submitted();
            String second = submitted();
            String third = submitted();

            JsonNode page = workflows().queryParam("limit", 2).request().get(JsonNode.class);
            assertEquals(List.of(third, second), page.get("items").findValuesAsText("id"));
            assertEquals(2, page.get("limit").asInt());
            assertEquals(0, page.get("offset").asInt());
            assertTrue(page.get("hasMore").asBoolean());

            JsonNode last = workflows().queryParam("limit", 2).queryParam("offset", 2).request().get(JsonNode.class);
            assertEquals(List.of(first), last.get("items").findValuesAsText("id"));
            assertFalse(last.get("hasMore").asBoolean());
        }

        @Test
        void usesADefaultLimit() {
            JsonNode page = workflows().request().get(JsonNode.class);

            assertEquals(WorkflowResource.DEFAULT_LIMIT, page.get("limit").asInt());
            assertEquals(0, page.get("items").size());
        }

        @Test
        void rejectsOutOfRangePaging() {
            assertEquals(400, workflows().queryParam("limit", 0).request().get().getStatus());
            assertEquals(400, workflows().queryParam("limit", WorkflowResource.MAX_LIMIT + 1).request().get().getStatus());
            Response negative = workflows().queryParam("offset", -1).request().get();
            assertEquals(400, negative.getStatus());
            assertEquals("offset must be at least 0, got -1", negative.readEntity(JsonNode.class).get("message").asText());
        }
    }

    @Nested
    class Retrying {

        @Test
        void retriesAFailedWorkflow() {
            String id = submitted();
            store.setStatus(UUID.fromString(id), WorkflowStatus.FAILED);

            Response response = retry(id);

            assertEquals(200, response.getStatus());
            assertEquals("RUNNING", response.readEntity(JsonNode.class).get("status").asText());
        }

        @Test
        void refusesToRetryAWorkflowThatHasNotFailed() {
            String id = submitted();

            Response response = retry(id);

            assertEquals(409, response.getStatus());
            assertEquals("workflow " + id + " is PENDING; only FAILED workflows can be retried",
                    response.readEntity(JsonNode.class).get("message").asText());
        }

        @Test
        void unknownWorkflowsAreNotFound() {
            assertEquals(404, retry(UUID.randomUUID().toString()).getStatus());
        }

        private Response retry(String id) {
            return workflows().path(id).path("retry").request().post(Entity.json(""));
        }
    }

    @Nested
    class DatabaseErrors {

        @Test
        void anUnreachableDatabaseIsServiceUnavailable() {
            store.failWith(new ConnectionException(new SQLException("Connection refused", "08001")));

            Response response = workflows().request().get();

            assertEquals(503, response.getStatus());
            assertEquals(String.valueOf(DatabaseExceptionMapper.RETRY_AFTER_SECONDS), response.getHeaderString("Retry-After"));
            assertEquals("the database is unavailable; try again later",
                    response.readEntity(JsonNode.class).get("message").asText());
        }

        @Test
        void aConnectionLostMidStatementIsServiceUnavailable() {
            store.failWith(new UnableToExecuteStatementException(
                    new SQLException("An I/O error occurred", "08006"), null));

            assertEquals(503, workflows().request().get().getStatus());
        }

        @Test
        void otherDatabaseErrorsAreInternalErrors() {
            store.failWith(new UnableToExecuteStatementException(
                    new SQLException("duplicate key", "23505"), null));

            Response response = workflows().request().get();

            assertEquals(500, response.getStatus());
            assertTrue(response.readEntity(JsonNode.class).get("message").asText().startsWith("internal database error (id "));
        }
    }

    // --- helpers ---

    private WebTarget workflows() {
        return resources.target("/v1/workflows");
    }

    private Response submit(String json) {
        return workflows().request().post(Entity.entity(json, MediaType.APPLICATION_JSON_TYPE));
    }

    private String submitted() {
        return submit(twoSteps("")).readEntity(JsonNode.class).get("id").asText();
    }

    /** A then B; {@code extraDependency} adds to B's dependsOn (e.g. a repeat of A). */
    private static String twoSteps(String extraDependency) {
        return """
                {"name": "two steps", "steps": [
                  {"id": "%s", "type": "echo", "input": {"message": "hi"}},
                  {"id": "%s", "type": "echo", "dependsOn": ["%s"%s]}]}
                """.formatted(A, B, A, extraDependency.isEmpty() ? "" : ", " + extraDependency);
    }
}
