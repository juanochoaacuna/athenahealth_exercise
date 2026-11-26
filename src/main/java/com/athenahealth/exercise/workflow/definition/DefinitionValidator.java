package com.athenahealth.exercise.workflow.definition;

import com.athenahealth.exercise.workflow.LimitsConfiguration;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Checks a {@link WorkflowDefinition} before it is accepted, and reports every problem it finds, not just the first.
 *
 * <p>Rules:
 * <ul>
 *   <li>the workflow has a name and between 1 and {@code limits.maxStepsPerWorkflow} steps;</li>
 *   <li>every step has a UUID id, unique within the workflow (compared as UUIDs, so case doesn't matter);</li>
 *   <li>every step has a known {@link StepType}, and an input that type accepts ({@link StepInputValidator});</li>
 *   <li>a step's input, serialized as JSON, fits in {@code limits.maxPayloadSize};</li>
 *   <li>retry settings are in range, with {@code maxRetries} at most {@code limits.maxRetriesCeiling};</li>
 *   <li>every dependency names another step of the same workflow (not the step itself);</li>
 *   <li>dependencies form no cycle. Each cycle is reported with the steps it goes through.</li>
 * </ul>
 * A dependency listed twice is only a warning: the repeat is ignored.
 */
public final class DefinitionValidator {

    private static final Logger LOG = LoggerFactory.getLogger(DefinitionValidator.class);
    /** Canonical textual UUID; stricter than {@link UUID#fromString}, which accepts forms like {@code 1-1-1-1-1}. */
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "\\p{XDigit}{8}-\\p{XDigit}{4}-\\p{XDigit}{4}-\\p{XDigit}{4}-\\p{XDigit}{12}");

    private final LimitsConfiguration limits;
    private final ObjectMapper objectMapper;
    private final StepInputValidator inputValidator;

    public DefinitionValidator(LimitsConfiguration limits, ObjectMapper objectMapper, StepInputValidator inputValidator) {
        this.limits = Objects.requireNonNull(limits);
        this.objectMapper = Objects.requireNonNull(objectMapper);
        this.inputValidator = Objects.requireNonNull(inputValidator);
    }

    public ValidationResult validate(WorkflowDefinition definition) {
        Objects.requireNonNull(definition, "definition");
        Issues issues = new Issues();

        if (definition.name() == null || definition.name().isBlank()) {
            issues.error("name", "is required");
        }

        List<StepDefinition> steps = definition.steps();
        boolean tooManySteps = steps.size() > limits.getMaxStepsPerWorkflow();
        if (steps.isEmpty()) {
            issues.error("steps", "must contain at least one step");
        } else if (tooManySteps) {
            issues.error("steps", "has %d steps; the limit is %d"
                    .formatted(steps.size(), limits.getMaxStepsPerWorkflow()));
        }

        // First pass: each step on its own. Records the index where each id is first defined.
        Map<UUID, Integer> firstIndexById = new LinkedHashMap<>();
        for (int i = 0; i < steps.size(); i++) {
            validateStep(steps.get(i), i, firstIndexById, issues);
        }

        // Second pass: dependencies, which may point at steps defined later in the list.
        Map<UUID, List<UUID>> dependencyGraph = new LinkedHashMap<>();
        for (int i = 0; i < steps.size(); i++) {
            validateDependencies(steps.get(i), i, firstIndexById, dependencyGraph, issues);
        }

        // Skipped for oversized workflows: the size is already an error, and the search is recursive.
        if (!tooManySteps) {
            new CycleFinder(dependencyGraph, issues).findAll();
        }

        ValidationResult result = issues.toResult();
        result.warnings().forEach(warning -> LOG.warn("Workflow '{}': {}", definition.name(), warning));
        return result;
    }

    private void validateStep(StepDefinition step, int index, Map<UUID, Integer> firstIndexById, Issues issues) {
        String path = "steps[" + index + "]";
        if (step == null) {
            issues.error(path, "must not be null");
            return;
        }

        if (step.id() == null) {
            issues.error(path + ".id", "is required");
        } else {
            parseUuid(step.id()).ifPresentOrElse(
                    id -> {
                        Integer first = firstIndexById.putIfAbsent(id, index);
                        if (first != null) {
                            issues.error(path + ".id", "duplicate step id %s (also used by steps[%d])".formatted(id, first));
                        }
                    },
                    () -> issues.error(path + ".id", "must be a UUID, got '%s'".formatted(step.id())));
        }

        if (step.type() == null) {
            issues.error(path + ".type", "is required");
        } else {
            StepType.fromJsonName(step.type()).ifPresentOrElse(
                    type -> inputValidator.validate(type, step.input()).forEach(issue ->
                            issues.error(path + ".input" + (issue.path().isEmpty() ? "" : "." + issue.path()),
                                    issue.message())),
                    () -> issues.error(path + ".type", "unknown step type '%s'; known types: %s"
                            .formatted(step.type(), StepType.knownNames())));
        }

        long inputBytes = serializedSize(step.input());
        long maxBytes = limits.getMaxPayloadSize().toBytes();
        if (inputBytes > maxBytes) {
            issues.error(path + ".input", "is %d bytes; the limit is %d bytes".formatted(inputBytes, maxBytes));
        }

        validateRetry(step.retry(), path + ".retry", issues);
    }

    private void validateRetry(RetryPolicy retry, String path, Issues issues) {
        if (retry.maxRetries() < 0) {
            issues.error(path + ".maxRetries", "must be at least 0");
        } else if (retry.maxRetries() > limits.getMaxRetriesCeiling()) {
            issues.error(path + ".maxRetries", "must be at most %d".formatted(limits.getMaxRetriesCeiling()));
        }
        if (retry.initialBackoffMs() < 1) {
            issues.error(path + ".initialBackoffMs", "must be at least 1");
        }
        if (retry.maxBackoffMs() < retry.initialBackoffMs()) {
            issues.error(path + ".maxBackoffMs", "must be at least initialBackoffMs (%d)".formatted(retry.initialBackoffMs()));
        }
        if (!(retry.multiplier() >= 1.0)) { // also rejects NaN
            issues.error(path + ".multiplier", "must be at least 1.0");
        }
    }

    private static void validateDependencies(StepDefinition step, int index, Map<UUID, Integer> firstIndexById,
                                             Map<UUID, List<UUID>> dependencyGraph, Issues issues) {
        if (step == null) {
            return;
        }
        // Only the first step with a given id becomes a graph node; duplicates were already reported.
        UUID ownId = step.id() == null ? null : parseUuid(step.id())
                .filter(id -> firstIndexById.get(id) == index)
                .orElse(null);
        List<UUID> edges = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();

        for (int k = 0; k < step.dependsOn().size(); k++) {
            String path = "steps[%d].dependsOn[%d]".formatted(index, k);
            String raw = step.dependsOn().get(k);
            if (raw == null) {
                issues.error(path, "must not be null");
                continue;
            }
            Optional<UUID> parsed = parseUuid(raw);
            if (parsed.isEmpty()) {
                issues.error(path, "must be a UUID, got '%s'".formatted(raw));
                continue;
            }
            UUID dependency = parsed.get();
            if (!seen.add(dependency)) {
                issues.warning(path, "duplicate dependency %s is ignored".formatted(dependency));
                continue;
            }
            if (step.id() != null && parseUuid(step.id()).filter(dependency::equals).isPresent()) {
                issues.error(path, "step %s depends on itself".formatted(dependency));
            } else if (!firstIndexById.containsKey(dependency)) {
                issues.error(path, "depends on unknown step %s".formatted(dependency));
            } else {
                edges.add(dependency);
            }
        }
        if (ownId != null) {
            dependencyGraph.put(ownId, edges);
        }
    }

    private long serializedSize(Map<String, Object> input) {
        try {
            return objectMapper.writeValueAsBytes(input).length;
        } catch (JsonProcessingException e) {
            // Input came from JSON, so this would mean a bug rather than bad user input.
            throw new IllegalStateException("cannot serialize step input", e);
        }
    }

    private static Optional<UUID> parseUuid(String value) {
        return UUID_PATTERN.matcher(value).matches() ? Optional.of(UUID.fromString(value)) : Optional.empty();
    }

    /**
     * Depth-first search over "step depends on step" edges. Reaching a step that is still on the current path means
     * a cycle, which is reported as the path from that step back to itself.
     */
    private static final class CycleFinder {
        private enum State { VISITING, DONE }

        private final Map<UUID, List<UUID>> graph;
        private final Issues issues;
        private final Map<UUID, State> states = new HashMap<>();
        private final List<UUID> path = new ArrayList<>();

        CycleFinder(Map<UUID, List<UUID>> graph, Issues issues) {
            this.graph = graph;
            this.issues = issues;
        }

        void findAll() {
            for (UUID step : graph.keySet()) {
                if (!states.containsKey(step)) {
                    visit(step);
                }
            }
        }

        private void visit(UUID step) {
            states.put(step, State.VISITING);
            path.add(step);
            for (UUID dependency : graph.getOrDefault(step, List.of())) {
                State state = states.get(dependency);
                if (state == null) {
                    visit(dependency);
                } else if (state == State.VISITING) {
                    report(dependency);
                }
            }
            path.removeLast();
            states.put(step, State.DONE);
        }

        private void report(UUID cycleStart) {
            List<UUID> cycle = new ArrayList<>(path.subList(path.indexOf(cycleStart), path.size()));
            cycle.add(cycleStart);
            issues.error("steps", "dependency cycle: %s (each step depends on the next)"
                    .formatted(cycle.stream().map(UUID::toString).collect(Collectors.joining(" -> "))));
        }
    }

    private static final class Issues {
        private final List<ValidationIssue> errors = new ArrayList<>();
        private final List<ValidationIssue> warnings = new ArrayList<>();

        void error(String path, String message) {
            errors.add(new ValidationIssue(path, message));
        }

        void warning(String path, String message) {
            warnings.add(new ValidationIssue(path, message));
        }

        ValidationResult toResult() {
            return new ValidationResult(errors, warnings);
        }
    }
}
