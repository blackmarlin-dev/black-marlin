package dev.blackmarlin.core.validation;

/**
 * One invalid field: {@code field} is a path such as {@code email} or {@code lines[2].quantity},
 * and {@code message} reads after it, as in "must not be blank".
 *
 * @param field   path to the invalid value
 * @param message what's wrong, without the field name
 */
public record Violation(String field, String message) {

    @Override
    public String toString() {
        return field + " " + message;
    }
}
