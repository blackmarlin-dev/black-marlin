package dev.blackmarlin.core.validation;

import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The checks behind the constraint annotations, called by generated validators. Each records a
 * violation instead of throwing, so one response can list every invalid field. Except for the
 * {@code not*} checks, a {@code null} value passes, as in Jakarta Validation.
 *
 * <p>{@code message} is the annotation's {@code message()}; empty means the default wording.
 */
public final class Check {

    private static final Pattern EMAIL = Pattern.compile("[^@\\s]+@[^@\\s]+\\.[^@\\s.]+");

    private Check() {
    }

    /** {@code @NotNull} */
    public static void notNull(Violations out, String field, Object value, String message) {
        if (unwrap(value) == null) {
            out.add(field, or(message, "is required"));
        }
    }

    /** {@code @NotBlank} */
    public static void notBlank(Violations out, String field, Object value, String message) {
        Object v = unwrap(value);
        if (v == null) {
            out.add(field, or(message, "is required"));
        } else if (v.toString().isBlank()) {
            out.add(field, or(message, "must not be blank"));
        }
    }

    /** {@code @NotEmpty} */
    public static void notEmpty(Violations out, String field, Object value, String message) {
        Object v = unwrap(value);
        if (v == null) {
            out.add(field, or(message, "is required"));
        } else if (length(v) == 0) {
            out.add(field, or(message, "must not be empty"));
        }
    }

    /** {@code @Size} */
    public static void size(Violations out, String field, Object value, int min, int max, String message) {
        Object v = unwrap(value);
        if (v == null) {
            return;
        }
        int length = length(v);
        if (length >= min && length <= max) {
            return;
        }
        String unit = v instanceof CharSequence ? "characters" : "items";
        String text;
        if (max == Integer.MAX_VALUE) {
            text = "must have at least " + min + " " + unit;
        } else if (min == 0) {
            text = "must have at most " + max + " " + unit;
        } else {
            text = "must have between " + min + " and " + max + " " + unit;
        }
        out.add(field, or(message, text));
    }

    /** {@code @Min} */
    public static void min(Violations out, String field, Object value, long min, String message) {
        compare(out, field, value, message, d -> d.compareTo(BigDecimal.valueOf(min)) >= 0, "must be at least " + min);
    }

    /** {@code @Max} */
    public static void max(Violations out, String field, Object value, long max, String message) {
        compare(out, field, value, message, d -> d.compareTo(BigDecimal.valueOf(max)) <= 0, "must be at most " + max);
    }

    /** {@code @Positive} */
    public static void positive(Violations out, String field, Object value, String message) {
        compare(out, field, value, message, d -> d.signum() > 0, "must be greater than 0");
    }

    /** {@code @PositiveOrZero} */
    public static void positiveOrZero(Violations out, String field, Object value, String message) {
        compare(out, field, value, message, d -> d.signum() >= 0, "must be 0 or more");
    }

    /** {@code @Email} */
    public static void email(Violations out, String field, Object value, String message) {
        Object v = unwrap(value);
        if (v != null && !EMAIL.matcher(v.toString()).matches()) {
            out.add(field, or(message, "must be a valid email address"));
        }
    }

    /** {@code @Pattern}; the generated validator compiles the expression once. */
    public static void pattern(Violations out, String field, Object value, Pattern pattern, String message) {
        Object v = unwrap(value);
        if (v != null && !pattern.matcher(v.toString()).matches()) {
            out.add(field, or(message, "must match " + pattern.pattern()));
        }
    }

    private interface Test {
        boolean ok(BigDecimal value);
    }

    private static void compare(Violations out, String field, Object value, String message, Test test, String text) {
        Object v = unwrap(value);
        if (v == null) {
            return;
        }
        boolean ok;
        if (v instanceof Double d && (d.isNaN() || d.isInfinite()) || v instanceof Float f && (f.isNaN() || f.isInfinite())) {
            ok = false;
        } else {
            ok = test.ok(v instanceof BigDecimal b ? b : new BigDecimal(v.toString()));
        }
        if (!ok) {
            out.add(field, or(message, text));
        }
    }

    private static Object unwrap(Object value) {
        return value instanceof Optional<?> o ? o.orElse(null) : value;
    }

    private static int length(Object v) {
        return switch (v) {
            case CharSequence s -> s.length();
            case Collection<?> c -> c.size();
            case Map<?, ?> m -> m.size();
            default -> v.getClass().isArray() ? Array.getLength(v) : 1;
        };
    }

    private static String or(String message, String fallback) {
        return message == null || message.isEmpty() ? fallback : message;
    }

    /**
     * Fails when an upload, or any upload in a list, is larger than {@code max} bytes.
     *
     * @param out     where failures go
     * @param field   the field's path
     * @param value   an {@code Upload}, a list of them, or {@code null}
     * @param max     the largest size in bytes
     * @param display the limit as written, such as {@code 5MB}
     * @param message replaces the default message when not empty
     */
    public static void maxSize(Violations out, String field, Object value, long max, String display, String message) {
        for (dev.blackmarlin.core.http.Upload upload : uploads(value)) {
            if (upload.size() > max) {
                out.add(field, or(message, "must be at most " + display));
                return;
            }
        }
    }

    /**
     * Fails when an upload's detected type, or any in a list, matches none of {@code accepted}.
     *
     * @param out      where failures go
     * @param field    the field's path
     * @param value    an {@code Upload}, a list of them, or {@code null}
     * @param accepted types such as {@code image/png} or {@code image/*}
     * @param message  replaces the default message when not empty
     */
    public static void contentType(Violations out, String field, Object value, String[] accepted, String message) {
        for (dev.blackmarlin.core.http.Upload upload : uploads(value)) {
            boolean ok = false;
            for (String pattern : accepted) {
                ok |= dev.blackmarlin.core.http.MediaTypes.matches(upload.contentType(), pattern);
            }
            if (!ok) {
                out.add(field, or(message, "must be " + oneOf(accepted) + ", but '" + upload.filename()
                    + "' is " + dev.blackmarlin.core.http.MediaTypes.essence(upload.contentType())));
                return;
            }
        }
    }

    /** image/png, image/jpeg or image/webp. */
    private static String oneOf(String[] accepted) {
        if (accepted.length < 2) {
            return String.join("", accepted);
        }
        return String.join(", ", List.of(accepted).subList(0, accepted.length - 1)) + " or " + accepted[accepted.length - 1];
    }

    private static List<dev.blackmarlin.core.http.Upload> uploads(Object value) {
        Object v = unwrap(value);
        if (v instanceof dev.blackmarlin.core.http.Upload upload) {
            return List.of(upload);
        }
        if (v instanceof java.util.Collection<?> items) {
            List<dev.blackmarlin.core.http.Upload> out = new java.util.ArrayList<>();
            for (Object item : items) {
                if (item instanceof dev.blackmarlin.core.http.Upload upload) {
                    out.add(upload);
                }
            }
            return out;
        }
        return List.of();
    }
}
