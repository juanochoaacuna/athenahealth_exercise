package com.athenahealth.exercise.workflow.store.jdbi;

import com.athenahealth.exercise.workflow.definition.StepType;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.jackson2.Jackson2Config;
import org.jdbi.v3.jackson2.Jackson2Plugin;
import org.jdbi.v3.postgres.PostgresPlugin;

/** Configures a {@link Jdbi} instance for {@link JdbiWorkflowStore}: PostgreSQL types, JSON columns, step types. */
public final class JdbiSupport {

    private JdbiSupport() {}

    /**
     * @param objectMapper used for {@code @Json} columns; pass the application's mapper so JSON is handled the same
     *                     way as in the API
     */
    public static Jdbi configure(Jdbi jdbi, ObjectMapper objectMapper) {
        jdbi.installPlugin(new PostgresPlugin());     // uuid, jsonb, arrays
        jdbi.installPlugin(new Jackson2Plugin());     // @Json <-> Java objects
        jdbi.getConfig(Jackson2Config.class).setMapper(objectMapper);
        // Step types are stored by their definition name ("echo"), not the enum constant name ("ECHO").
        jdbi.registerColumnMapper(StepType.class, (rs, column, ctx) -> {
            String name = rs.getString(column);
            return name == null ? null : StepType.fromJsonName(name)
                    .orElseThrow(() -> new IllegalStateException("unknown step type in database: " + name));
        });
        return jdbi;
    }
}
