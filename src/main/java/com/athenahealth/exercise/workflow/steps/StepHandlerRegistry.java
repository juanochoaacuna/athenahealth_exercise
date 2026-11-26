package com.athenahealth.exercise.workflow.steps;

import com.athenahealth.exercise.workflow.LimitsConfiguration;
import com.athenahealth.exercise.workflow.definition.StepInputValidator;
import com.athenahealth.exercise.workflow.definition.StepType;
import com.athenahealth.exercise.workflow.definition.ValidationIssue;
import com.athenahealth.exercise.workflow.exception.InvalidStepInputException;
import com.athenahealth.exercise.workflow.work.ClaimedStep;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Which {@link StepHandler} runs each {@link StepType}. Every type must have a handler: a registry missing one
 * cannot be created, so adding a type without its handler fails at startup (and in tests), not mid-workflow.
 *
 * <p>Also the {@link StepInputValidator} used when workflows are submitted.
 */
public final class StepHandlerRegistry implements StepInputValidator {

    private final Map<StepType, StepHandler> handlers;

    public StepHandlerRegistry(Map<StepType, StepHandler> handlers) {
        EnumMap<StepType, StepHandler> copy = new EnumMap<>(StepType.class);
        copy.putAll(handlers);
        List<StepType> missing = Arrays.stream(StepType.values()).filter(type -> copy.get(type) == null).toList();
        if (!missing.isEmpty()) {
            throw new IllegalStateException("no handler registered for step types " + missing);
        }
        this.handlers = copy;
    }

    /** The built-in handlers, configured from {@code limits}. */
    public static StepHandlerRegistry defaults(LimitsConfiguration limits) {
        return new StepHandlerRegistry(Map.of(
                StepType.ECHO, new EchoHandler(),
                StepType.SLEEP, new SleepHandler(limits.getMaxSleep().toJavaDuration()),
                StepType.FLAKY, new FlakyHandler(),
                StepType.AGGREGATE, new AggregateHandler()));
    }

    public StepHandler handlerFor(StepType type) {
        return handlers.get(Objects.requireNonNull(type, "type"));
    }

    @Override
    public List<ValidationIssue> validate(StepType type, Map<String, Object> input) {
        return handlerFor(type).validateInput(input);
    }

    /**
     * Runs a claimed step with its type's handler, checking its input first.
     *
     * @throws InvalidStepInputException if the input is invalid (not retryable); the handler isn't called
     */
    public Map<String, Object> execute(ClaimedStep step) throws Exception {
        StepHandler handler = handlerFor(step.type());
        List<ValidationIssue> issues = handler.validateInput(step.input());
        if (!issues.isEmpty()) {
            throw new InvalidStepInputException(issues);
        }
        return Objects.requireNonNull(handler.execute(step), () -> step.type() + " handler returned no output");
    }
}
