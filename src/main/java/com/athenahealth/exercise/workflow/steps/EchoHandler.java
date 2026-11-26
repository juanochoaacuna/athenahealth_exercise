package com.athenahealth.exercise.workflow.steps;

import com.athenahealth.exercise.workflow.work.ClaimedStep;
import java.util.Map;

/** {@code echo}: outputs its input unchanged. Accepts any input. */
final class EchoHandler implements StepHandler {

    @Override
    public Map<String, Object> execute(ClaimedStep step) {
        return step.input();
    }
}
