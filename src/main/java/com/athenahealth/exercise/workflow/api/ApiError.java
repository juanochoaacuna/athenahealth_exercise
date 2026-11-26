package com.athenahealth.exercise.workflow.api;

import com.athenahealth.exercise.workflow.definition.ValidationIssue;
import com.athenahealth.exercise.workflow.definition.ValidationResult;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;

/**
 * The body of every error response: the HTTP status code and a message, the same shape Dropwizard uses for errors it
 * produces itself (such as malformed JSON). A rejected definition also lists every problem found in it.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record ApiError(int code, String message, List<ValidationIssue> errors, List<ValidationIssue> warnings) {

    static Response response(Response.Status status, String message) {
        return Response.status(status)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .entity(new ApiError(status.getStatusCode(), message, List.of(), List.of()))
                .build();
    }

    static Response invalidDefinition(ValidationResult result) {
        int status = 422; // Unprocessable Content: well-formed JSON, but not an acceptable workflow
        return Response.status(status)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .entity(new ApiError(status, "the workflow definition is invalid", result.errors(), result.warnings()))
                .build();
    }
}
