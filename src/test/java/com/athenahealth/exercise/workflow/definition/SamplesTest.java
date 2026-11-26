package com.athenahealth.exercise.workflow.definition;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.athenahealth.exercise.workflow.LimitsConfiguration;
import com.athenahealth.exercise.workflow.steps.StepHandlerRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dropwizard.jackson.Jackson;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** The shipped sample workflows stay valid as the code changes. (How they run is in ApiEndToEndTest.) */
class SamplesTest {

    static final Path SAMPLES = Path.of("samples");

    @Test
    void everySampleIsAValidWorkflowWithoutWarnings() throws IOException {
        ObjectMapper mapper = Jackson.newObjectMapper();
        LimitsConfiguration limits = new LimitsConfiguration();
        DefinitionValidator validator = new DefinitionValidator(limits, mapper, StepHandlerRegistry.defaults(limits));

        List<Path> samples = sampleFiles();
        assertEquals(5, samples.size(), samples.toString());
        for (Path sample : samples) {
            ValidationResult result = validator.validate(mapper.readValue(sample.toFile(), WorkflowDefinition.class));
            assertEquals(new ValidationResult(List.of(), List.of()), result, sample.toString());
        }
    }

    static List<Path> sampleFiles() throws IOException {
        try (Stream<Path> files = Files.list(SAMPLES)) {
            return files.filter(file -> file.toString().endsWith(".json")).sorted().toList();
        }
    }
}
