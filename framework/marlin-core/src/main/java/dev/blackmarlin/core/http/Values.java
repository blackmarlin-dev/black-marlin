package dev.blackmarlin.core.http;

import java.util.UUID;

/** Converts path and query strings to parameter types, with 400 errors that name the parameter. */
final class Values {

    private Values() {
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static Object convert(String raw, Class<?> type, String what) {
        if (raw == null) {
            if (type.isPrimitive()) {
                throw HttpStatusException.badRequest(what + " is required");
            }
            return null;
        }
        try {
            if (type == String.class) {
                return raw;
            }
            if (type == UUID.class) {
                return UUID.fromString(raw);
            }
            if (type == int.class || type == Integer.class) {
                return Integer.parseInt(raw);
            }
            if (type == long.class || type == Long.class) {
                return Long.parseLong(raw);
            }
            if (type == double.class || type == Double.class) {
                return Double.parseDouble(raw);
            }
            if (type == boolean.class || type == Boolean.class) {
                if (raw.equalsIgnoreCase("true") || raw.equalsIgnoreCase("false")) {
                    return Boolean.parseBoolean(raw);
                }
                throw new IllegalArgumentException();
            }
            if (type.isEnum()) {
                return Enum.valueOf((Class) type, raw.toUpperCase());
            }
        } catch (IllegalArgumentException e) {
            throw HttpStatusException.badRequest(what + " must be " + describe(type) + ", but was '" + raw + "'");
        }
        throw new IllegalArgumentException("Unsupported parameter type " + type.getName() + " for " + what);
    }

    private static String describe(Class<?> type) {
        if (type == UUID.class) {
            return "a UUID";
        }
        if (type == int.class || type == Integer.class || type == long.class || type == Long.class) {
            return "a whole number";
        }
        if (type == double.class || type == Double.class) {
            return "a number";
        }
        if (type == boolean.class || type == Boolean.class) {
            return "true or false";
        }
        if (type.isEnum()) {
            return "one of " + java.util.Arrays.toString(type.getEnumConstants());
        }
        return "a " + type.getSimpleName();
    }
}
