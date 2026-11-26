package com.athenahealth.exercise.workflow.steps;

import com.athenahealth.exercise.workflow.definition.ValidationIssue;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Shared checks and accessors for handler inputs, which arrive as JSON-shaped maps. */
final class Inputs {

    private Inputs() {}

    /**
     * Checks that {@code field} is a whole number within {@code [min, max]}. JSON strings such as {@code "500"} and
     * fractions such as {@code 1.5} are rejected rather than converted.
     *
     * @param maxDescription how to explain the maximum in the error, e.g. {@code "limits.maxSleep"}
     */
    static List<ValidationIssue> wholeNumber(Map<String, Object> input, String field, boolean required,
                                             long min, long max, String maxDescription) {
        List<ValidationIssue> issues = new ArrayList<>();
        Object value = input.get(field);
        if (value == null) {
            if (required) {
                issues.add(new ValidationIssue(field, "is required"));
            }
            return issues;
        }
        if (!isWholeNumber(value)) {
            issues.add(new ValidationIssue(field, "must be a whole number, got " + describe(value)));
            return issues;
        }
        BigInteger number = new BigInteger(value.toString());
        if (number.compareTo(BigInteger.valueOf(min)) < 0) {
            issues.add(new ValidationIssue(field, "must be at least " + min));
        } else if (number.compareTo(BigInteger.valueOf(max)) > 0) {
            issues.add(new ValidationIssue(field, "must be at most %d (%s)".formatted(max, maxDescription)));
        }
        return issues;
    }

    /** Reads a field already checked by {@link #wholeNumber}, or {@code defaultValue} if absent. */
    static long longValue(Map<String, Object> input, String field, long defaultValue) {
        Object value = input.get(field);
        return value == null ? defaultValue : ((Number) value).longValue();
    }

    private static boolean isWholeNumber(Object value) {
        return value instanceof Integer || value instanceof Long || value instanceof Short
                || value instanceof Byte || value instanceof BigInteger;
    }

    private static String describe(Object value) {
        return value instanceof String text ? "\"" + text + "\"" : String.valueOf(value);
    }
}
