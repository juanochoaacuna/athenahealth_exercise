package com.athenahealth.exercise.workflow.definition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athenahealth.exercise.workflow.LimitsConfiguration;
import com.athenahealth.exercise.workflow.steps.StepHandlerRegistry;
import io.dropwizard.jackson.Jackson;
import io.dropwizard.util.DataSize;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class DefinitionValidatorTest {

    // Readable fixed ids. Steps must have UUID ids.
    private static final String A = "00000000-0000-0000-0000-00000000000a";
    private static final String B = "00000000-0000-0000-0000-00000000000b";
    private static final String C = "00000000-0000-0000-0000-00000000000c";
    private static final String D = "00000000-0000-0000-0000-00000000000d";
    private static final String E = "00000000-0000-0000-0000-00000000000e";
    private static final String MISSING = "00000000-0000-0000-0000-0000000000ff";

    private static final int MAX_STEPS = 5;
    private static final int MAX_PAYLOAD_BYTES = 100;
    private static final int MAX_RETRIES = 5;

    private final DefinitionValidator validator =
            new DefinitionValidator(limits(), Jackson.newObjectMapper(), StepHandlerRegistry.defaults(limits()));

    @Nested
    class AcceptsValidShapes {

        @Test
        void singleStep() {
            assertValid(validator.validate(workflow(step(A))));
        }

        @Test
        void chain() {
            assertValid(validator.validate(workflow(step(A), step(B, A), step(C, B))));
        }

        @Test
        void diamondFromTheBrief() {
            // A -> (B, C) -> D -> E, written out of order to show dependencies may point forward in the list.
            assertValid(validator.validate(workflow(step(E, D), step(D, B, C), step(B, A), step(C, A), step(A))));
        }

        @Test
        void disconnectedGraphs() {
            assertValid(validator.validate(workflow(step(A), step(B, A), step(C), step(D, C))));
        }

        @Test
        void idsAreComparedAsUuidsIgnoringCase() {
            String upperA = A.toUpperCase();
            assertValid(validator.validate(workflow(step(upperA), step(B, A))));
        }
    }

    @Nested
    class Workflow {

        @Test
        void requiresName() {
            ValidationResult result = validator.validate(new WorkflowDefinition("  ", List.of(step(A))));
            assertHasError(result, "name", "is required");
        }

        @Test
        void rejectsEmptyWorkflow() {
            assertHasError(validator.validate(new WorkflowDefinition("empty", null)), "steps", "at least one step");
        }

        @Test
        void acceptsExactlyTheStepLimit() {
            assertValid(validator.validate(workflow(steps(MAX_STEPS))));
        }

        @Test
        void rejectsOneStepOverTheLimit() {
            ValidationResult result = validator.validate(workflow(steps(MAX_STEPS + 1)));
            assertHasError(result, "steps", "has 6 steps; the limit is 5");
        }
    }

    @Nested
    class Steps {

        @Test
        void rejectsNullStep() {
            assertHasError(validator.validate(workflow(step(A), null)), "steps[1]", "must not be null");
        }

        @Test
        void requiresId() {
            assertHasError(validator.validate(workflow(step(null))), "steps[0].id", "is required");
        }

        @Test
        void rejectsIdThatIsNotACanonicalUuid() {
            assertHasError(validator.validate(workflow(step("fetch"))), "steps[0].id", "must be a UUID, got 'fetch'");
            assertHasError(validator.validate(workflow(step("1-1-1-1-1"))), "steps[0].id", "must be a UUID");
        }

        @Test
        void rejectsDuplicateIds() {
            ValidationResult result = validator.validate(workflow(step(A), step(B), step(A.toUpperCase())));
            assertHasError(result, "steps[2].id", "duplicate step id " + A + " (also used by steps[0])");
        }

        @Test
        void requiresType() {
            StepDefinition noType = new StepDefinition(A, null, null, null, null);
            assertHasError(validator.validate(workflow(noType)), "steps[0].type", "is required");
        }

        @Test
        void rejectsUnknownTypeAndListsKnownOnes() {
            StepDefinition unknown = new StepDefinition(A, "ECHO", null, null, null);
            assertHasError(validator.validate(workflow(unknown)), "steps[0].type",
                    "unknown step type 'ECHO'; known types: echo, sleep, flaky, aggregate");
        }

        @Test
        void checksInputAgainstWhatItsTypeNeeds() {
            StepDefinition sleepWithoutMillis = new StepDefinition(A, "sleep", Map.of("ms", 5), null, null);
            assertHasError(validator.validate(workflow(sleepWithoutMillis)), "steps[0].input.millis", "is required");
        }

        @Test
        void acceptsInputItsTypeAccepts() {
            assertValid(validator.validate(workflow(new StepDefinition(A, "sleep", Map.of("millis", 5), null, null))));
        }

        @Test
        void skipsInputChecksForUnknownTypes() {
            ValidationResult result = validator.validate(workflow(new StepDefinition(A, "teleport", null, null, null)));
            assertEquals(1, result.errors().size(), result.errors().toString());
        }

        @Test
        void acceptsInputAtThePayloadLimit() {
            assertValid(validator.validate(workflow(stepWithInputOfSize(MAX_PAYLOAD_BYTES))));
        }

        @Test
        void rejectsInputOverThePayloadLimit() {
            ValidationResult result = validator.validate(workflow(stepWithInputOfSize(MAX_PAYLOAD_BYTES + 1)));
            assertHasError(result, "steps[0].input", "is 101 bytes; the limit is 100 bytes");
        }
    }

    @Nested
    class Retry {

        @Test
        void acceptsDefaultsAndTheCeiling() {
            assertValid(validator.validate(workflow(stepWithRetry(RetryPolicy.DEFAULT))));
            assertValid(validator.validate(workflow(stepWithRetry(new RetryPolicy(MAX_RETRIES, 1, 1, 1.0)))));
        }

        @Test
        void rejectsRetriesOverTheCeiling() {
            ValidationResult result = validator.validate(workflow(stepWithRetry(new RetryPolicy(MAX_RETRIES + 1, 1, 1, 1.0))));
            assertHasError(result, "steps[0].retry.maxRetries", "must be at most 5");
        }

        @Test
        void rejectsOutOfRangeValues() {
            ValidationResult result = validator.validate(workflow(stepWithRetry(new RetryPolicy(-1, 0, -1, 0.5))));
            assertHasError(result, "steps[0].retry.maxRetries", "must be at least 0");
            assertHasError(result, "steps[0].retry.initialBackoffMs", "must be at least 1");
            assertHasError(result, "steps[0].retry.maxBackoffMs", "must be at least initialBackoffMs (0)");
            assertHasError(result, "steps[0].retry.multiplier", "must be at least 1.0");
        }

        @Test
        void rejectsMaxBackoffBelowInitialBackoff() {
            ValidationResult result = validator.validate(workflow(stepWithRetry(new RetryPolicy(1, 500, 100, 2.0))));
            assertHasError(result, "steps[0].retry.maxBackoffMs", "must be at least initialBackoffMs (500)");
        }

        @Test
        void rejectsNanMultiplier() {
            ValidationResult result = validator.validate(workflow(stepWithRetry(new RetryPolicy(1, 1, 1, Double.NaN))));
            assertHasError(result, "steps[0].retry.multiplier", "must be at least 1.0");
        }
    }

    @Nested
    class Dependencies {

        @Test
        void rejectsSelfDependencyWithItsOwnMessage() {
            ValidationResult result = validator.validate(workflow(step(A, A)));
            assertHasError(result, "steps[0].dependsOn[0]", "step " + A + " depends on itself");
            assertEquals(1, result.errors().size(), "a self-dependency must not also be reported as a cycle");
        }

        @Test
        void rejectsUnknownDependency() {
            ValidationResult result = validator.validate(workflow(step(A), step(B, MISSING)));
            assertHasError(result, "steps[1].dependsOn[0]", "depends on unknown step " + MISSING);
        }

        @Test
        void rejectsDependencyThatIsNotAUuid() {
            assertHasError(validator.validate(workflow(step(A), step(B, "fetch"))),
                    "steps[1].dependsOn[0]", "must be a UUID, got 'fetch'");
        }

        @Test
        void rejectsNullDependency() {
            assertHasError(validator.validate(workflow(step(A), step(B, (String) null))),
                    "steps[1].dependsOn[0]", "must not be null");
        }

        @Test
        void duplicateDependencyIsOnlyAWarning() {
            ValidationResult result = validator.validate(workflow(step(A), step(B, A, A.toUpperCase())));
            assertValid(result);
            assertEquals(List.of(new ValidationIssue("steps[1].dependsOn[1]", "duplicate dependency " + A + " is ignored")),
                    result.warnings());
        }
    }

    @Nested
    class Cycles {

        @Test
        void namesTheStepsOfATwoStepCycle() {
            ValidationResult result = validator.validate(workflow(step(A, B), step(B, A)));
            assertEquals(List.of(new ValidationIssue("steps",
                    "dependency cycle: %s -> %s -> %s (each step depends on the next)".formatted(A, B, A))),
                    result.errors());
        }

        @Test
        void namesOnlyTheStepsInTheCycle() {
            // E -> A -> B -> C -> A: E leads into the cycle but isn't part of it.
            ValidationResult result = validator.validate(workflow(step(E, A), step(A, B), step(B, C), step(C, A)));
            assertHasError(result, "steps", "dependency cycle: %s -> %s -> %s -> %s".formatted(A, B, C, A));
            assertFalse(result.errors().toString().contains(E + " ->"), result.errors().toString());
        }

        @Test
        void reportsEveryIndependentCycle() {
            ValidationResult result = validator.validate(workflow(step(A, B), step(B, A), step(C, D), step(D, C)));
            assertEquals(2, result.errors().size(), result.errors().toString());
        }
    }

    @Test
    void reportsAllProblemsAtOnce() {
        WorkflowDefinition broken = new WorkflowDefinition(null, List.of(
                step("not-a-uuid"),
                new StepDefinition(B, "teleport", null, List.of(MISSING), null),
                step(C, C)));

        ValidationResult result = validator.validate(broken);

        assertHasError(result, "name", "is required");
        assertHasError(result, "steps[0].id", "must be a UUID");
        assertHasError(result, "steps[1].type", "unknown step type 'teleport'");
        assertHasError(result, "steps[1].dependsOn[0]", "depends on unknown step");
        assertHasError(result, "steps[2].dependsOn[0]", "depends on itself");
        assertEquals(5, result.errors().size(), result.errors().toString());
    }

    // --- helpers ---

    private static LimitsConfiguration limits() {
        LimitsConfiguration limits = new LimitsConfiguration();
        limits.setMaxStepsPerWorkflow(MAX_STEPS);
        limits.setMaxPayloadSize(DataSize.bytes(MAX_PAYLOAD_BYTES));
        limits.setMaxRetriesCeiling(MAX_RETRIES);
        return limits;
    }

    private static WorkflowDefinition workflow(StepDefinition... steps) {
        return new WorkflowDefinition("test", Arrays.asList(steps));
    }

    private static StepDefinition step(String id, String... dependsOn) {
        return new StepDefinition(id, "echo", null, Arrays.asList(dependsOn), null);
    }

    private static StepDefinition stepWithRetry(RetryPolicy retry) {
        return new StepDefinition(A, "echo", null, null, retry);
    }

    /** A step whose input serializes to exactly {@code bytes} bytes: {"p":"xxx..."} is 8 bytes plus the padding. */
    private static StepDefinition stepWithInputOfSize(int bytes) {
        return new StepDefinition(A, "echo", Map.of("p", "x".repeat(bytes - 8)), null, null);
    }

    /** A chain of {@code count} steps with generated UUID ids. */
    private static StepDefinition[] steps(int count) {
        List<StepDefinition> steps = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String id = "00000000-0000-0000-0001-%012d".formatted(i);
            steps.add(i == 0 ? step(id) : step(id, steps.get(i - 1).id()));
        }
        return steps.toArray(StepDefinition[]::new);
    }

    private static void assertValid(ValidationResult result) {
        assertTrue(result.isValid(), () -> "expected no errors, got " + result.errors());
    }

    private static void assertHasError(ValidationResult result, String path, String messageFragment) {
        assertTrue(result.errors().stream()
                        .anyMatch(e -> e.path().equals(path) && e.message().contains(messageFragment)),
                () -> "expected an error at '%s' containing '%s', got %s".formatted(path, messageFragment, result.errors()));
    }
}
