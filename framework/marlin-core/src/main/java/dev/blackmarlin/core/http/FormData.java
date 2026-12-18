package dev.blackmarlin.core.http;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The fields and files of a submitted form, from {@link Context#form()}. {@code @Form} records
 * read it for you.
 */
public final class FormData {

    private final Map<String, List<String>> fields;
    private final Map<String, List<Upload>> files;

    FormData(Map<String, List<String>> fields, Map<String, List<Upload>> files) {
        this.fields = fields;
        this.files = files;
    }

    static FormData empty() {
        return new FormData(new LinkedHashMap<>(), new LinkedHashMap<>());
    }

    /** The names of every text field sent. */
    public Set<String> names() {
        return fields.keySet();
    }

    /** The field's first value, or empty when it wasn't sent. */
    public Optional<String> text(String name) {
        List<String> values = fields.get(name);
        return values == null || values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
    }

    /** Every value of a field that repeats, such as checkboxes with one name. */
    public List<String> texts(String name) {
        return List.copyOf(fields.getOrDefault(name, List.of()));
    }

    /**
     * The field converted to {@code type}. Forms send empty inputs as empty strings, so an empty
     * value is {@code null} for every type but {@code String}. A checkbox sends {@code on} when
     * ticked and nothing otherwise, so a missing {@code boolean} is false. Other missing
     * primitives fail with 400.
     *
     * @param <T>  the type
     * @param name the field name
     * @param type String, a number, boolean, UUID, an enum, BigDecimal, LocalDate, LocalTime or LocalDateTime
     * @return the value, or {@code null}
     */
    @SuppressWarnings("unchecked")
    public <T> T field(String name, Class<T> type) {
        return (T) convert(text(name).orElse(null), type, name);
    }

    /** Every value of a repeated field, converted; empty values are skipped. */
    @SuppressWarnings("unchecked")
    public <T> List<T> fields(String name, Class<T> type) {
        List<T> out = new ArrayList<>();
        for (String value : fields.getOrDefault(name, List.of())) {
            if (type == String.class || !value.isEmpty()) {
                out.add((T) convert(value, type, name));
            }
        }
        return out;
    }

    /** The field's file, or {@code null} when none was sent. */
    public Upload file(String name) {
        List<Upload> list = files.get(name);
        return list == null || list.isEmpty() ? null : list.getFirst();
    }

    /** Every file sent in the field. */
    public List<Upload> files(String name) {
        return List.copyOf(files.getOrDefault(name, List.of()));
    }

    /** Every file in the form. */
    public List<Upload> files() {
        return files.values().stream().flatMap(List::stream).toList();
    }

    private static Object convert(String raw, Class<?> type, String name) {
        String what = "Form field '" + name + "'";
        if (type == boolean.class || type == Boolean.class) {
            if (raw == null || raw.isEmpty()) {
                return type == boolean.class ? Boolean.FALSE : null;
            }
            return switch (raw.toLowerCase(java.util.Locale.ROOT)) {
                case "on", "true", "yes", "1" -> Boolean.TRUE;
                case "off", "false", "no", "0" -> Boolean.FALSE;
                default -> throw HttpStatusException.badRequest(what + " must be true or false, but was '" + raw + "'");
            };
        }
        if (type == String.class) {
            return raw;
        }
        if (raw == null || raw.isEmpty()) {
            if (type.isPrimitive()) {
                throw HttpStatusException.badRequest(what + " is required");
            }
            return null;
        }
        try {
            if (type == BigDecimal.class) {
                return new BigDecimal(raw.strip());
            }
            if (type == LocalDate.class) {
                return LocalDate.parse(raw.strip());
            }
            if (type == LocalTime.class) {
                return LocalTime.parse(raw.strip());
            }
            if (type == LocalDateTime.class) {
                return LocalDateTime.parse(raw.strip());
            }
        } catch (NumberFormatException | DateTimeParseException e) {
            throw HttpStatusException.badRequest(what + " must be " + (type == BigDecimal.class ? "a number"
                : type == LocalDate.class ? "a date such as 2026-12-31" : type == LocalTime.class ? "a time such as 09:30"
                : "a date and time such as 2026-12-31T09:30") + ", but was '" + raw + "'");
        }
        return Values.convert(raw.strip(), type, what);
    }
}
