package com.athenahealth.exercise.workflow.api;

import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import java.sql.SQLException;
import java.util.concurrent.ThreadLocalRandom;
import org.jdbi.v3.core.ConnectionException;
import org.jdbi.v3.core.JdbiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Database errors as HTTP responses. When the database can't be reached (no connection, or the connection was lost)
 * the answer is {@code 503 Service Unavailable} with {@code Retry-After}: the request is fine and may succeed later.
 * Any other database error is a bug, and gets a {@code 500} whose id is logged with the details.
 */
public final class DatabaseExceptionMapper implements ExceptionMapper<JdbiException> {

    private static final Logger LOG = LoggerFactory.getLogger(DatabaseExceptionMapper.class);
    static final int RETRY_AFTER_SECONDS = 5;

    @Override
    public Response toResponse(JdbiException exception) {
        if (isUnavailable(exception)) {
            LOG.warn("Database unavailable: {}", exception.toString());
            return Response.fromResponse(ApiError.response(Response.Status.SERVICE_UNAVAILABLE,
                            "the database is unavailable; try again later"))
                    .header("Retry-After", RETRY_AFTER_SECONDS)
                    .build();
        }
        String errorId = Long.toHexString(ThreadLocalRandom.current().nextLong());
        LOG.error("Database error {}", errorId, exception);
        return ApiError.response(Response.Status.INTERNAL_SERVER_ERROR,
                "internal database error (id %s)".formatted(errorId));
    }

    /** No connection at all, or a SQL state of class 08 (connection exception) or 57P (server shutting down). */
    static boolean isUnavailable(Throwable exception) {
        if (exception instanceof ConnectionException) {
            return true;
        }
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null
                    && (sql.getSQLState().startsWith("08") || sql.getSQLState().startsWith("57P"))) {
                return true;
            }
        }
        return false;
    }
}
