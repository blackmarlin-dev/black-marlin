package dev.blackmarlin.admin;

import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.json.Mask;
import dev.blackmarlin.core.json.MaskSerializer;
import dev.blackmarlin.data.Condition;
import dev.blackmarlin.data.Property;
import dev.blackmarlin.data.TextProperty;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * One component of an entity on an admin screen: how it's read and shown, and whether the list
 * can sort, filter or search by it. The generated {@code <Admin>_Screen} classes build them:
 *
 * <pre>{@code
 * AdminField.of("status", AdminField.Kind.ENUM, Order::status)
 *     .label("Status").sortBy(Order_.status).filterBy(Order_.status).options(OrderStatus.values())
 * }</pre>
 *
 * @param <E> the entity
 */
public final class AdminField<E> {

    /** How a value is shown and edited. */
    public enum Kind {
        ID, TEXT, NUMBER, BOOLEAN, DATE, DATETIME, TIME, ENUM, JSON, BYTES
    }

    /** What every masked value shows, as {@code @Mask} does. */
    static final String STARS = "******";

    private record Masking(Mask.Style style, int keepFirst, int keepLast, String unless) {
    }

    private final String name;
    private final Kind kind;
    private final Function<E, ?> read;
    private final String label;
    private final Property<E, ?> sort;
    private final Property<E, ?> filter;
    private final TextProperty<E> search;
    private final List<Enum<?>> options;
    private final Masking mask;
    private final boolean encrypted;

    private AdminField(String name, Kind kind, Function<E, ?> read, String label, Property<E, ?> sort,
                       Property<E, ?> filter, TextProperty<E> search, List<Enum<?>> options, Masking mask,
                       boolean encrypted) {
        this.name = name;
        this.kind = kind;
        this.read = read;
        this.label = label;
        this.sort = sort;
        this.filter = filter;
        this.search = search;
        this.options = options;
        this.mask = mask;
        this.encrypted = encrypted;
    }

    /**
     * A field named after the record component it reads.
     *
     * @param name the component's name, which the API uses
     * @param kind how it's shown
     * @param read the component's accessor, such as {@code Order::status}
     */
    public static <E> AdminField<E> of(String name, Kind kind, Function<E, ?> read) {
        Objects.requireNonNull(name, "name");
        return new AdminField<>(name, Objects.requireNonNull(kind, "kind"), Objects.requireNonNull(read, "read"), name, null,
            null, null, List.of(), null, false);
    }

    /** The field's name for staff, such as "Created at". */
    public AdminField<E> label(String label) {
        return new AdminField<>(name, kind, read, Objects.requireNonNull(label, "label"), sort, filter, search, options, mask,
            encrypted);
    }

    /** The list can sort by it: a column that's never null, so paging can carry on after the last row. */
    public AdminField<E> sortBy(Property<E, ?> property) {
        return new AdminField<>(name, kind, read, label, Objects.requireNonNull(property, "property"), filter, search,
            options, mask, encrypted);
    }

    /** The list can filter by it, when it's an enum or a boolean. */
    public AdminField<E> filterBy(Property<E, ?> property) {
        return new AdminField<>(name, kind, read, label, sort, Objects.requireNonNull(property, "property"), search,
            options, mask, encrypted);
    }

    /** The list's search box looks in it, ignoring case. */
    public AdminField<E> searchBy(TextProperty<E> property) {
        return new AdminField<>(name, kind, read, label, sort, filter, Objects.requireNonNull(property, "property"),
            options, mask, encrypted);
    }

    /** An enum's constants: the filter's choices, by name. */
    public AdminField<E> options(Enum<?>... constants) {
        return new AdminField<>(name, kind, read, label, sort, filter, search, List.of(constants), mask, encrypted);
    }

    /**
     * Shown as {@code @Mask} shows it in responses: masked, unless the caller holds
     * {@code unless} ("" for nobody).
     */
    public AdminField<E> masked(Mask.Style style, int keepFirst, int keepLast, String unless) {
        return new AdminField<>(name, kind, read, label, sort, filter, search, options,
            new Masking(Objects.requireNonNull(style, "style"), keepFirst, keepLast, Objects.requireNonNull(unless, "unless")),
            encrypted);
    }

    /** An {@code @Encrypt} component: always shown masked. */
    public AdminField<E> encrypted() {
        return new AdminField<>(name, kind, read, label, null, null, null, options, mask, true);
    }

    public String name() {
        return name;
    }

    public String label() {
        return label;
    }

    public Kind kind() {
        return kind;
    }

    /** An enum's constants' names, or none. */
    public List<String> options() {
        return options.stream().map(Enum::name).toList();
    }

    /** Whether the list can sort by it. */
    public boolean sortable() {
        return sort != null;
    }

    /** Whether the list can filter by it: an enum or a boolean. */
    public boolean filterable() {
        return filter != null && (kind == Kind.ENUM || kind == Kind.BOOLEAN);
    }

    /** Whether the search box looks in it. */
    public boolean searchable() {
        return search != null;
    }

    Property<E, ?> sort() {
        return sort;
    }

    Condition<E> contains(String text) {
        return search.containsIgnoreCase(text);
    }

    /** Rows whose value is {@code text}, as a filter gives it; 400 naming the choices when it isn't one. */
    Condition<E> equalsText(String text) {
        return equalsText(filter, text);
    }

    @SuppressWarnings("unchecked")   // the constants are the property's own enum's, as generated
    private <T> Condition<E> equalsText(Property<E, T> property, String text) {
        Object value = switch (kind) {
            case BOOLEAN -> text.equals("true") ? Boolean.TRUE : text.equals("false") ? Boolean.FALSE : null;
            default -> options.stream().filter(c -> c.name().equals(text)).findFirst().orElse(null);
        };
        if (value == null) {
            throw HttpStatusException.badRequest("Filter '" + name + "' can't be '" + text + "'. Use one of: "
                + String.join(", ", kind == Kind.BOOLEAN ? List.of("true", "false") : options()) + ".");
        }
        return property.eq((T) value);
    }

    /** Whether {@code caller} sees this field masked. */
    boolean maskedFor(Principal caller) {
        if (encrypted) {
            return true;
        }
        if (mask == null) {
            return false;
        }
        return mask.unless().isEmpty() || caller == null || !caller.hasPermission(mask.unless());
    }

    /** The value as staff see it, or null when the row has none. */
    String show(E row, Principal caller) {
        Object value = read.apply(row);
        if (value == null) {
            return null;
        }
        if (encrypted) {
            return STARS;
        }
        String text = switch (kind) {
            case JSON -> Json.write(value);
            case BYTES -> value instanceof byte[] bytes ? bytes.length + " bytes" : String.valueOf(value);
            case ENUM -> value instanceof Enum<?> constant ? constant.name() : String.valueOf(value);
            default -> String.valueOf(value);
        };
        return maskedFor(caller) ? MaskSerializer.mask(text, mask.style(), mask.keepFirst(), mask.keepLast()) : text;
    }
}
