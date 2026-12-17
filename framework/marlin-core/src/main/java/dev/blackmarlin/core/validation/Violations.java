package dev.blackmarlin.core.validation;

import java.util.ArrayList;
import java.util.List;

/** Collects violations while a request is checked. Generated validators add to it. */
public final class Violations {

    private final List<Violation> list = new ArrayList<>();

    /** Creates an empty collector. */
    public Violations() {
    }

    /**
     * Records a violation.
     *
     * @param field   path to the invalid value
     * @param message what's wrong, without the field name
     */
    public void add(String field, String message) {
        list.add(new Violation(field, message));
    }

    /** @return whether any violation was recorded */
    public boolean isEmpty() {
        return list.isEmpty();
    }

    /** @return the violations in the order they were found */
    public List<Violation> list() {
        return List.copyOf(list);
    }

    /** Throws {@link ValidationException} (a 400 response) if anything was recorded. */
    public void throwIfAny() {
        if (!list.isEmpty()) {
            throw new ValidationException(list);
        }
    }

    /**
     * Joins a path and a field name: {@code at("", "email")} is {@code email} and
     * {@code at("lines[2]", "sku")} is {@code lines[2].sku}.
     *
     * @param path  the enclosing path, empty at the top
     * @param field the field name
     * @return the joined path
     */
    public static String at(String path, String field) {
        return path.isEmpty() ? field : path + "." + field;
    }

    /**
     * Appends a list index: {@code at("lines", 2)} is {@code lines[2]}.
     *
     * @param path  the list's path
     * @param index the item's index
     * @return the joined path
     */
    public static String at(String path, int index) {
        return path + "[" + index + "]";
    }
}
