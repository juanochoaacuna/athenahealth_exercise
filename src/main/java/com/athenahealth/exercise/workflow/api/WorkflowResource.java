package com.athenahealth.exercise.workflow.api;

import com.athenahealth.exercise.workflow.definition.DefinitionValidator;
import com.athenahealth.exercise.workflow.definition.ValidationResult;
import com.athenahealth.exercise.workflow.definition.WorkflowDefinition;
import com.athenahealth.exercise.workflow.exception.WorkflowNotRetryableException;
import com.athenahealth.exercise.workflow.store.Workflow;
import com.athenahealth.exercise.workflow.store.WorkflowStore;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import java.net.URI;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The workflow API, version 1, at {@code /api/v1/workflows} (the API is mounted under {@code /api}; see
 * {@link com.athenahealth.exercise.workflow.WorkflowApplication#API_URL_PATTERN}). Stateless: everything is read from and written to the {@link WorkflowStore}; workers
 * pick submitted and retried workflows up from there.
 */
@Path("/v1/workflows")
@Produces(MediaType.APPLICATION_JSON)
public final class WorkflowResource {

    static final int DEFAULT_LIMIT = 20;
    static final int MAX_LIMIT = 100;

    private final WorkflowStore store;
    private final DefinitionValidator validator;

    public WorkflowResource(WorkflowStore store, DefinitionValidator validator) {
        this.store = Objects.requireNonNull(store);
        this.validator = Objects.requireNonNull(validator);
    }

    /** Validates and stores a workflow; workers start running it right away. */
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    public Response submit(WorkflowDefinition definition, @Context UriInfo uriInfo) {
        if (definition == null) {
            return ApiError.response(Response.Status.BAD_REQUEST, "the request body must be a workflow definition");
        }
        ValidationResult result = validator.validate(definition);
        if (!result.isValid()) {
            return ApiError.invalidDefinition(result);
        }
        Workflow workflow = store.create(definition);
        URI location = uriInfo.getAbsolutePathBuilder().path(workflow.id().toString()).build();
        return Response.created(location)
                .entity(new SubmittedWorkflow(WorkflowSummary.from(workflow), result.warnings()))
                .build();
    }

    /** Workflows, newest first, one page at a time. */
    @GET
    public Response list(@QueryParam("limit") @DefaultValue("" + DEFAULT_LIMIT) int limit,
                         @QueryParam("offset") @DefaultValue("0") int offset) {
        if (limit < 1 || limit > MAX_LIMIT) {
            return ApiError.response(Response.Status.BAD_REQUEST,
                    "limit must be between 1 and %d, got %d".formatted(MAX_LIMIT, limit));
        }
        if (offset < 0) {
            return ApiError.response(Response.Status.BAD_REQUEST, "offset must be at least 0, got " + offset);
        }
        List<Workflow> rows = store.listWorkflows(limit + 1, offset); // one extra row tells whether there are more
        List<WorkflowSummary> items = rows.stream().limit(limit).map(WorkflowSummary::from).toList();
        return Response.ok(new WorkflowPage(items, limit, offset, rows.size() > limit)).build();
    }

    /** A workflow and the current state of each of its steps. */
    @GET
    @Path("{id}")
    public Response get(@PathParam("id") UUID id) {
        Optional<Workflow> workflow = store.findWorkflow(id);
        if (workflow.isEmpty()) {
            return notFound(id);
        }
        List<StepView> steps = store.findSteps(id).stream().map(StepView::from).toList();
        return Response.ok(new WorkflowDetails(WorkflowSummary.from(workflow.get()), steps)).build();
    }

    /** Every attempt of every step of a workflow, in the order they started. */
    @GET
    @Path("{id}/executions")
    public Response executions(@PathParam("id") UUID id) {
        if (store.findWorkflow(id).isEmpty()) {
            return notFound(id);
        }
        return Response.ok(store.findExecutions(id).stream().map(ExecutionView::from).toList()).build();
    }

    /** The definition the workflow was submitted with. */
    @GET
    @Path("{id}/definition")
    public Response definition(@PathParam("id") UUID id) {
        return store.findDefinition(id)
                .map(definition -> Response.ok(definition).build())
                .orElseGet(() -> notFound(id));
    }

    /** Manually retries a {@code FAILED} workflow (see {@link WorkflowStore#retry}). */
    @POST
    @Path("{id}/retry")
    public Response retry(@PathParam("id") UUID id) {
        try {
            return store.retry(id)
                    .map(workflow -> Response.ok(WorkflowSummary.from(workflow)).build())
                    .orElseGet(() -> notFound(id));
        } catch (WorkflowNotRetryableException e) {
            return ApiError.response(Response.Status.CONFLICT, e.getMessage());
        }
    }

    private static Response notFound(UUID id) {
        return ApiError.response(Response.Status.NOT_FOUND, "workflow %s not found".formatted(id));
    }
}
