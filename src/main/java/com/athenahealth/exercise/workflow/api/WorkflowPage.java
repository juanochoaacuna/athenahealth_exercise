package com.athenahealth.exercise.workflow.api;

import java.util.List;

/**
 * One page of the workflow list, newest first.
 *
 * @param hasMore whether there are more workflows after this page (ask again with {@code offset + limit})
 */
public record WorkflowPage(List<WorkflowSummary> items, int limit, int offset, boolean hasMore) {}
