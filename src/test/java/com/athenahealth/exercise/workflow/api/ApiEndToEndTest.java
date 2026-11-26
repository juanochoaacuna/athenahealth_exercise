package com.athenahealth.exercise.workflow.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athenahealth.exercise.workflow.Services;
import com.athenahealth.exercise.workflow.WorkerConfiguration;
import com.athenahealth.exercise.workflow.WorkflowApplication;
import com.athenahealth.exercise.workflow.WorkflowConfiguration;
import com.athenahealth.exercise.workflow.testing.PostgresTestDatabase;
import com.athenahealth.exercise.workflow.worker.Worker;
import com.fasterxml.jackson.databind.JsonNode;
import io.dropwizard.testing.ConfigOverride;
import io.dropwizard.testing.ResourceHelpers;
import io.dropwizard.testing.junit5.DropwizardAppExtension;
import io.dropwizard.testing.junit5.DropwizardExtensionsSupport;
import io.dropwizard.util.Duration;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.Response;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** The real server and a real worker on PostgreSQL, driven only through the HTTP API. */
@ExtendWith(DropwizardExtensionsSupport.class)
class ApiEndToEndTest {

    private static final String A = "00000000-0000-0000-0000-00000000000a";
    private static final String B = "00000000-0000-0000-0000-00000000000b";

    private static final DropwizardAppExtension<WorkflowConfiguration> APP = new DropwizardAppExtension<>(
            WorkflowApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"),
            ConfigOverride.config("database.url", PostgresTestDatabase::jdbcUrl),
            ConfigOverride.config("database.user", PostgresTestDatabase::username),
            ConfigOverride.config("database.password", PostgresTestDatabase::password));

    private Worker worker;

    @BeforeEach
    void startWorker() {
        PostgresTestDatabase.truncateAll();
        WorkerConfiguration config = new WorkerConfiguration();
        config.setId("api-e2e-worker");
        config.setConcurrency(8);
        config.setPollInterval(Duration.milliseconds(50));
        config.setRenewInterval(Duration.milliseconds(500));
        Services services = APP.<WorkflowApplication>getApplication().services();
        worker = new Worker(services.workSource(), services.stepHandlers(), APP.getObjectMapper(), config,
                APP.getConfiguration().getLimits());
        worker.start();
    }

    @AfterEach
    void stopWorker() throws InterruptedException {
        worker.stop();
    }

    @Test
    void aFailedWorkflowRetriedThroughTheApiCompletes() throws Exception {
        // A fails its first 3 attempts, but may only try twice per round: round 1 fails, round 2 succeeds.
        Response submitted = workflows().request().post(Entity.json("""
                {"name": "retry me", "steps": [
                  {"id": "%s", "type": "flaky", "input": {"failTimes": 3},
                   "retry": {"maxRetries": 1, "initialBackoffMs": 20, "maxBackoffMs": 20}},
                  {"id": "%s", "type": "echo", "input": {"after": "A"}, "dependsOn": ["%s"]}]}
                """.formatted(A, B, A)));
        assertEquals(201, submitted.getStatus());
        WebTarget workflow = APP.client().target(submitted.getLocation());
        submitted.close();

        JsonNode failed = awaitStatus(workflow, "FAILED");
        assertEquals("step " + A + ": PlannedFailureException: planned failure on attempt 2 of the first 3",
                failed.get("error").asText());
        assertEquals("PENDING", failed.get("steps").get(1).get("status").asText(), "B never started");

        assertEquals(200, retry(workflow));
        assertEquals(409, retry(workflow), "no longer FAILED, so not retryable again");

        JsonNode completed = awaitStatus(workflow, "COMPLETED");
        JsonNode stepA = completed.get("steps").get(0);
        assertEquals(4, stepA.get("attempts").asInt());
        assertEquals(2, stepA.get("roundAttempts").asInt());
        assertEquals(4, stepA.get("output").get("attempt").asInt());

        JsonNode history = workflow.path("executions").request().get(JsonNode.class);
        assertEquals(List.of("FAILED", "FAILED", "FAILED", "COMPLETED", "COMPLETED"),
                history.findValuesAsText("status"), "A: two failures per round, then success; then B");

        JsonNode page = workflows().request().get(JsonNode.class);
        assertEquals(List.of("retry me"), page.get("items").findValuesAsText("name"));
    }

    @Test
    void theSampleWorkflowsReachTheirExpectedOutcomes() throws Exception {
        WebTarget sequential = submitSample("01-sequential.json");
        WebTarget parallel = submitSample("02-parallel.json");
        WebTarget retry = submitSample("03-retry.json");
        WebTarget failThenRetry = submitSample("04-fail-then-retry.json");

        JsonNode first = awaitStatus(sequential, "COMPLETED");
        assertEquals(3, first.get("steps").get(0).get("output").get("records").asInt());
        assertEquals(1, first.get("steps").get(2).get("output").get("count").asInt(), "C aggregates B's output");

        JsonNode second = awaitStatus(parallel, "COMPLETED");
        JsonNode b = second.get("steps").get(1);
        JsonNode c = second.get("steps").get(2);
        assertTrue(time(b, "startedAt").isBefore(time(c, "finishedAt"))
                        && time(c, "startedAt").isBefore(time(b, "finishedAt")),
                "B and C overlap: " + b + " / " + c);
        assertEquals(2, second.get("steps").get(3).get("output").get("count").asInt());

        JsonNode third = awaitStatus(retry, "COMPLETED");
        assertEquals(3, third.get("steps").get(0).get("attempts").asInt());

        awaitStatus(failThenRetry, "FAILED");
        assertEquals(200, retry(failThenRetry));
        JsonNode fourth = awaitStatus(failThenRetry, "COMPLETED");
        assertEquals(4, fourth.get("steps").get(0).get("attempts").asInt());
    }

    private WebTarget submitSample(String file) throws Exception {
        String json = Files.readString(Path.of("samples", file));
        try (Response response = workflows().request().post(Entity.json(json))) {
            assertEquals(201, response.getStatus(), file);
            return APP.client().target(response.getLocation());
        }
    }

    /** Posts a manual retry; the response is closed, so its connection goes back to the client's pool. */
    private static int retry(WebTarget workflow) {
        try (Response response = workflow.path("retry").request().post(Entity.json(""))) {
            return response.getStatus();
        }
    }

    private static Instant time(JsonNode step, String field) {
        return Instant.parse(step.get(field).asText());
    }

    private WebTarget workflows() {
        return APP.client().target("http://localhost:%d/api/v1/workflows".formatted(APP.getLocalPort()));
    }

    private static JsonNode awaitStatus(WebTarget workflow, String status) throws InterruptedException {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(30).toNanos();
        while (true) {
            JsonNode body = workflow.request().get(JsonNode.class);
            if (status.equals(body.get("status").asText())) {
                return body;
            }
            if (System.nanoTime() > deadline) {
                throw new AssertionError("expected " + status + " but still: " + body);
            }
            Thread.sleep(50);
        }
    }
}
