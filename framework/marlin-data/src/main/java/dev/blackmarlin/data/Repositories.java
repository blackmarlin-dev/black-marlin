package dev.blackmarlin.data;

import dev.blackmarlin.core.http.HttpStatusException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.function.Function;

/**
 * What generated repositories share, so their code stays short. Not meant for application code.
 */
public final class Repositories {

    /** Postgres takes at most 65,535 parameters in one statement; batches stay well under it. */
    static final int MAX_PARAMETERS = 30_000;

    private Repositories() {
    }

    /** The 404 for a missing row. */
    public static HttpStatusException notFound(String entity, Object id) {
        return HttpStatusException.notFound("No " + entity + " with id " + id + ".");
    }

    /** The 409 for an update whose version is stale. */
    public static HttpStatusException stale(String entity, Object id, long version) {
        return HttpStatusException.conflict(entity + " " + id + " was changed by someone else after you read it (you"
            + " had version " + version + "). Load it again and reapply your change.");
    }

    /**
     * Like {@link #translate(DataException, String)}, but a duplicate in a unique index the entity
     * declares answers 409 naming its fields, as {@code errors}, so a form can show "is already
     * taken" next to the input.
     *
     * @param unique the entity's unique indexes by name, with their components
     */
    public static RuntimeException translate(DataException e, String entity, Map<String, List<String>> unique) {
        return translate(e, entity, unique, Map.of());
    }

    /**
     * Like {@link #translate(DataException, String, Map)}, with the 409 detail each index's
     * {@code @Unique(message)} gives, by index name. Without one, the detail is the entity and
     * fields in words: "Another bookmark already has this owner ID and URL."
     *
     * @param unique    the entity's unique indexes by name, with their components
     * @param conflicts the messages its @Unique annotations give, by index name
     */
    public static RuntimeException translate(DataException e, String entity, Map<String, List<String>> unique,
                                             Map<String, String> conflicts) {
        List<String> fields = "23505".equals(e.sqlState()) && e.constraint() != null ? unique.get(e.constraint()) : null;
        if (fields == null) {
            return translate(e, entity);
        }
        List<dev.blackmarlin.core.validation.Violation> taken = fields.stream()
            .map(f -> new dev.blackmarlin.core.validation.Violation(f, "is already taken")).toList();
        String detail = conflicts.getOrDefault(e.constraint(), "Another " + words(entity) + " already has this "
            + String.join(" and ", fields.stream().map(Repositories::words).toList()) + ".");
        return new dev.blackmarlin.core.validation.ValidationException(409, detail, taken, e);
    }

    /** A Java name as words for a message: {@code BookmarkList} is "bookmark list", {@code ownerId} "owner ID". */
    static String words(String name) {
        List<String> words = new java.util.ArrayList<>();
        for (String word : name.split("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|_")) {
            String lower = word.toLowerCase(java.util.Locale.ROOT);
            if (!lower.isEmpty()) {
                words.add(ACRONYMS.contains(lower) ? lower.toUpperCase(java.util.Locale.ROOT) : lower);
            }
        }
        return String.join(" ", words);
    }

    private static final java.util.Set<String> ACRONYMS = java.util.Set.of("id", "url", "uri", "ip", "sku", "iban", "isbn",
        "api", "dns", "vat", "ean", "upc");

    /** A constraint violation as 409 naming the constraint; other errors unchanged. */
    public static RuntimeException translate(DataException e, String entity) {
        String constraint = e.constraint() == null ? "" : " (" + e.constraint() + ")";
        return switch (e.sqlState() == null ? "" : e.sqlState()) {
            // The database error stays the cause, so gRPC can answer ALREADY_EXISTS instead of ABORTED.
            case "23505" -> new HttpStatusException(409, "Another " + words(entity) + " already has this ID or another unique"
                + " value" + constraint + ".", e);
            case "23503" -> HttpStatusException.conflict("This " + words(entity) + " refers to a row that doesn't exist, or other"
                + " rows still refer to it" + constraint + ".");
            case "23514" -> HttpStatusException.conflict("This " + words(entity) + " breaks a check in the database" + constraint + ".");
            default -> e;
        };
    }

    /**
     * The {@code order by} clause for a sort by property names, ending with the id so pages don't
     * overlap. An unknown property is a 400 listing the ones that work.
     *
     * @param sort     the sort, from code or a client
     * @param columns  property name to column, for every sortable property
     * @param idColumn the id column
     * @param entity   the entity's name, for the error
     * @return {@code " order by ..."}
     */
    public static String orderBy(Sort sort, Map<String, String> columns, String idColumn, String entity) {
        StringJoiner out = new StringJoiner(", ", " order by ", "");
        boolean id = false;
        for (Sort.Order order : sort == null ? List.<Sort.Order>of() : sort.orders()) {
            String column = columns.get(order.property());
            if (column == null) {
                throw HttpStatusException.badRequest("Can't sort " + entity + " by '" + order.property() + "'. Sort by one of: "
                    + String.join(", ", new java.util.TreeSet<>(columns.keySet())) + ".");
            }
            out.add(column + (order.ascending() ? "" : " desc"));
            id |= column.equals(idColumn);
        }
        if (!id) {
            out.add(idColumn);
        }
        return out.toString();
    }

    /** {@code " limit ? offset ?"} values for a page. */
    public static Object[] withPage(Object[] params, PageRequest page) {
        Object[] out = java.util.Arrays.copyOf(params, params.length + 2);
        out[params.length] = page.size();
        out[params.length + 1] = page.offset();
        return out;
    }

    /** How many rows of {@code columns} parameters fit in one insert. */
    public static int rowsPerInsert(int columns) {
        return Math.max(1, MAX_PARAMETERS / Math.max(1, columns));
    }

    /** {@code head + " values (?, ?), (?, ?) " + tail} for {@code rows} rows. */
    public static String multiRowInsert(String head, String row, int rows, String tail) {
        StringJoiner values = new StringJoiner(", ", head + " values ", " " + tail);
        for (int i = 0; i < rows; i++) {
            values.add(row);
        }
        return values.toString();
    }

    /** {@code head + " values " + rows + " " + tail}, each row with its own placeholders. */
    public static String multiRowInsert(String head, java.util.List<String> rows, String tail) {
        StringJoiner values = new StringJoiner(", ", head + " values ", " " + tail);
        rows.forEach(values::add);
        return values.toString();
    }

    /** The values of several rows in one array, in order. */
    public static Object[] flatten(List<Object[]> rows) {
        int size = 0;
        for (Object[] row : rows) {
            size += row.length;
        }
        Object[] out = new Object[size];
        int at = 0;
        for (Object[] row : rows) {
            System.arraycopy(row, 0, out, at, row.length);
            at += row.length;
        }
        return out;
    }

    /** {@code value} for a {@code like} pattern, with {@code %}, {@code _} and {@code \} matched literally. */
    public static String like(String value, boolean anyBefore, boolean anyAfter) {
        if (value == null) {
            return null;
        }
        String escaped = value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        return (anyBefore ? "%" : "") + escaped + (anyAfter ? "%" : "");
    }

    // ------------------------------------------------------------------ result shapes

    /** The distinct, non-null values of {@code key} in {@code rows}, in order: the ids a relation query asks for. */
    public static <T, K> List<K> keys(List<T> rows, Function<T, K> key) {
        LinkedHashSet<K> out = new LinkedHashSet<>();
        for (T row : rows) {
            K k = key.apply(row);
            if (k != null) {
                out.add(k);
            }
        }
        return List.copyOf(out);
    }

    /**
     * The rows by {@code key}, for a relation that holds one row.
     *
     * @param duplicate the error when two rows share a key, or null when the key is unique
     */
    public static <T, K> Map<K, T> byKey(List<T> rows, Function<T, K> key, Function<K, String> duplicate) {
        Map<K, T> out = new HashMap<>();
        for (T row : rows) {
            K k = key.apply(row);
            if (out.putIfAbsent(k, row) != null && duplicate != null) {
                throw new DataException(duplicate.apply(k), null);
            }
        }
        return out;
    }

    /** The rows grouped by {@code key}, in their order, for a relation that holds a list. */
    public static <T, K> Map<K, List<T>> grouped(List<T> rows, Function<T, K> key) {
        Map<K, List<T>> out = new HashMap<>();
        for (T row : rows) {
            out.computeIfAbsent(key.apply(row), k -> new ArrayList<>()).add(row);
        }
        return out;
    }

    /** The rows of a many-to-many relation's (root id, row) pairs, in order. */
    public static <K, T> List<T> values(List<Map.Entry<K, T>> pairs) {
        List<T> out = new ArrayList<>(pairs.size());
        for (Map.Entry<K, T> pair : pairs) {
            out.add(pair.getValue());
        }
        return out;
    }

    /**
     * A many-to-many relation's rows by root id: {@code rows} holds one row for each pair, in the
     * pairs' order (the pairs' own rows, or the shapes loaded from them).
     */
    public static <K, R> Map<K, List<R>> groupedBy(List<? extends Map.Entry<K, ?>> pairs, List<R> rows) {
        Map<K, List<R>> out = new HashMap<>();
        for (int i = 0; i < pairs.size(); i++) {
            out.computeIfAbsent(pairs.get(i).getKey(), k -> new ArrayList<>()).add(rows.get(i));
        }
        return out;
    }

    /** {@code value}, then {@code tenant} when there is one: the parameters of a relation query. */
    public static Object[] withTenant(Object value, Object tenant) {
        return tenant == null ? new Object[] {value} : new Object[] {value, tenant};
    }

    /**
     * {@code values}, then who made the change, the request id and the reason: the parameters of
     * a write to an {@code @Audited} table, whose audit entry comes last in the statement (ADR
     * 0061). The first two are null outside a request or without a signed-in caller; the reason is
     * null unless {@link dev.blackmarlin.core.audit.AuditContext} holds one (ADR 0092).
     */
    public static Object[] audited(Object... values) {
        java.util.Optional<dev.blackmarlin.core.http.Context> request = dev.blackmarlin.core.http.RequestScope.find();
        Object[] out = java.util.Arrays.copyOf(values, values.length + 3);
        out[values.length] = request.flatMap(dev.blackmarlin.core.access.Principal::current)
            .map(dev.blackmarlin.core.access.Principal::subject).orElse(null);
        out[values.length + 1] = request.map(dev.blackmarlin.core.http.Context::requestId).orElse(null);
        out[values.length + 2] = dev.blackmarlin.core.audit.AuditContext.reason().orElse(null);
        return out;
    }

    /** {@code first}, then {@code values}. */
    public static Object[] prepend(Object first, Object... values) {
        Object[] out = new Object[values.length + 1];
        out[0] = first;
        System.arraycopy(values, 0, out, 1, values.length);
        return out;
    }

    /**
     * The value of a {@code @CreatedBy} or {@code @UpdatedBy} column: the current request's
     * principal, parsed to the column's type, or {@code given} when there's no principal.
     *
     * @param component the record component, for the message when the subject doesn't parse
     */
    public static <T> T actor(T given, Function<String, T> parse, String component) {
        String subject = dev.blackmarlin.core.http.RequestScope.find()
            .flatMap(dev.blackmarlin.core.access.Principal::current)
            .map(dev.blackmarlin.core.access.Principal::subject)
            .orElse(null);
        if (subject == null) {
            return given;
        }
        try {
            return parse.apply(subject);
        } catch (RuntimeException e) {
            throw new DataException(component + " holds who made the change, but the current principal's subject '" + subject
                + "' doesn't fit its type. Make " + component + " a String, or give principals subjects of its type.", e);
        }
    }
}
