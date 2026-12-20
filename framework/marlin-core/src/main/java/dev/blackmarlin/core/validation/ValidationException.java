package dev.blackmarlin.core.validation;

import dev.blackmarlin.core.http.HttpStatusException;
import java.util.List;
import java.util.stream.Collectors;

/**
 * A request failed validation. It becomes a 400 problem response whose {@code errors} member
 * lists every invalid field, or another status, such as 409 for a value that's already taken.
 */
public class ValidationException extends HttpStatusException {

    private final List<Violation> violations;

    /** @param violations what's invalid; must not be empty */
    public ValidationException(List<Violation> violations) {
        super(400, summary(violations));
        this.violations = List.copyOf(violations);
    }

    /**
     * Fields refused with another status, such as 409 when a unique value is already taken.
     *
     * @param violations what's refused; must not be empty
     * @param cause      what found it, such as the database's error, or null
     */
    public ValidationException(int status, String message, List<Violation> violations, Throwable cause) {
        super(status, message, cause);
        if (violations.isEmpty()) {
            throw new IllegalArgumentException("A ValidationException names at least one field");
        }
        this.violations = List.copyOf(violations);
    }

    /** @return every invalid field, in the order found */
    public List<Violation> violations() {
        return violations;
    }

    private static String summary(List<Violation> violations) {
        if (violations.size() == 1) {
            return violations.getFirst().toString();
        }
        return violations.size() + " fields are invalid: "
            + violations.stream().map(Violation::field).distinct().collect(Collectors.joining(", "));
    }
}
