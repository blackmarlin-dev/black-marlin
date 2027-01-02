package dev.blackmarlin.admin;

import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.Middleware;
import dev.blackmarlin.data.Condition;
import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Ordering;
import dev.blackmarlin.data.PageRequest;
import dev.blackmarlin.data.Select;
import dev.blackmarlin.data.Slice;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * One entity's admin screen: its list and detail, read through the entity's repository, so staff
 * see what the app's own queries see (the current tenant's rows, without soft-deleted ones).
 * The generated {@code <Admin>_Screen} class builds it, and the generated wiring serves it:
 *
 * <pre>{@code
 * GET /admin/api/orders?q=ada&status=PAID&sort=total&dir=desc&after=<next>
 * GET /admin/api/orders/{id}
 * }</pre>
 *
 * @param <E>  the entity
 * @param <ID> its id
 */
public final class AdminScreen<E, ID> implements AdminScreens.Screen {

    /** Rows per page of a list unless the request asks for another size. */
    static final int PAGE = 50;

    /** A column of the list. */
    public record Column(String name, String label, String kind, boolean sortable) {
    }

    /**
     * A filter above the list: an enum's constants, true and false, or a section's choices.
     * {@code preset} is the option the list uses until staff choose one, or null for any.
     */
    public record Filter(String name, String label, List<String> options, String preset) {

        public Filter {
            options = List.copyOf(options);
            if (preset != null && !options.contains(preset)) {
                throw new IllegalArgumentException("Filter " + name + " presets '" + preset + "', which isn't one of its"
                    + " options: " + options + ".");
            }
        }
    }

    /** A row of the list: its id, and the listed columns' values as staff see them. */
    public record Row(String id, List<String> cells) {
    }

    /**
     * One page of the list.
     *
     * @param next the {@code after} for the next page, or null on the last
     */
    public record Listing(String name, String label, List<Column> columns, List<Filter> filters, boolean searchable,
                          String sort, String dir, List<Row> rows, String next) {
    }

    /** A value on the detail screen; {@code masked} when the caller sees it masked. */
    public record Value(String name, String label, String kind, String value, boolean masked) {
    }

    /**
     * One row, every field the screen shows. {@code title} names the row for staff: the value of
     * the list's first column, such as an order's number, as the caller may see it. {@code
     * actions} are what staff can do to it now, which an {@link AdminSection} offers.
     */
    public record Detail(String name, String label, String id, String title, List<Value> values,
                         List<AdminAction> actions) {
    }

    private final String name;
    private final String label;
    private final CrudRepository<E, ID> repository;
    private final Function<String, ID> parseId;
    private final Function<E, ID> idOf;
    private final List<AdminField<E>> fields;
    private final List<AdminField<E>> listed;
    private final AdminField<E> defaultSort;
    private final boolean defaultDescending;
    private AdminScreens screens;
    private Middleware access;

    private AdminScreen(Builder<E, ID> b) {
        this.name = b.name;
        this.label = b.label;
        this.repository = b.repository;
        this.parseId = b.parseId;
        this.idOf = b.idOf;
        this.fields = List.copyOf(b.fields.values());
        List<AdminField<E>> listed = new ArrayList<>();
        for (String column : b.list) {
            AdminField<E> field = b.fields.get(column);
            if (field == null) {
                throw new IllegalArgumentException(name + " lists '" + column + "', which isn't one of its fields: "
                    + b.fields.keySet() + ".");
            }
            listed.add(field);
        }
        this.listed = List.copyOf(listed);
        this.defaultSort = b.sort == null ? null : b.fields.get(b.sort);
        this.defaultDescending = b.descending;
    }

    /**
     * Starts a screen.
     *
     * @param name       its path under {@code /admin/api}, the table's name
     * @param label      its name for staff
     * @param repository the entity's repository, which every read goes through
     * @param parseId    reads an id from the path
     * @param id         the entity's id accessor
     */
    public static <E, ID> Builder<E, ID> builder(String name, String label, CrudRepository<E, ID> repository,
                                                 Function<String, ID> parseId, Function<E, ID> id) {
        return new Builder<>(name, label, repository, parseId, id);
    }

    /** Builds an {@link AdminScreen}. */
    public static final class Builder<E, ID> {
        private final String name;
        private final String label;
        private final CrudRepository<E, ID> repository;
        private final Function<String, ID> parseId;
        private final Function<E, ID> idOf;
        private final Map<String, AdminField<E>> fields = new LinkedHashMap<>();
        private List<String> list = List.of();
        private String sort;
        private boolean descending;

        private Builder(String name, String label, CrudRepository<E, ID> repository, Function<String, ID> parseId,
                        Function<E, ID> id) {
            this.name = Objects.requireNonNull(name, "name");
            this.label = Objects.requireNonNull(label, "label");
            this.repository = Objects.requireNonNull(repository, "repository");
            this.parseId = Objects.requireNonNull(parseId, "parseId");
            this.idOf = Objects.requireNonNull(id, "id");
        }

        /** A field the detail screen shows, in order. */
        public Builder<E, ID> field(AdminField<E> field) {
            fields.put(field.name(), field);
            return this;
        }

        /** The fields the list shows as columns, in order. */
        public Builder<E, ID> list(String... names) {
            this.list = List.of(names);
            return this;
        }

        /** The list's order until staff pick another; a sortable field. */
        public Builder<E, ID> sort(String field, boolean descending) {
            this.sort = field;
            this.descending = descending;
            return this;
        }

        public AdminScreen<E, ID> build() {
            return new AdminScreen<>(this);
        }
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String label() {
        return label;
    }

    public List<AdminField<E>> fields() {
        return fields;
    }

    /** The access check of the screen's routes, set when the screen is added. */
    @Override
    public Middleware access() {
        return access;
    }

    @Override
    public void added(AdminScreens screens, Middleware access) {
        if (this.screens != null) {
            throw new IllegalStateException("The admin screen " + name + " is added twice. Add it once.");
        }
        this.screens = screens;
        this.access = access;
    }


    /** {@code GET /admin/api/<name>}: one page of the list, searched, filtered and sorted. */
    public void list(Context ctx) {
        screens.requireEnabled();
        Principal caller = Principal.current(ctx).orElse(null);
        Select<E> select = repository.select();
        Condition<E> where = Condition.always();
        String q = ctx.query("q").map(String::strip).orElse("");
        if (!q.isEmpty()) {
            Condition<E> any = null;
            for (AdminField<E> field : fields) {
                if (field.searchable()) {
                    any = any == null ? field.contains(q) : any.or(field.contains(q));
                }
            }
            if (any == null) {
                throw HttpStatusException.badRequest(label + " has no search. List String components in"
                    + " @Admin(search = ...) to search them.");
            }
            where = where.and(any);
        }
        for (AdminField<E> field : fields) {
            if (field.filterable()) {
                String value = ctx.query(field.name()).orElse("");
                if (!value.isEmpty()) {
                    where = where.and(field.equalsText(value));
                }
            }
        }
        select.where(where);

        String sortName = ctx.query("sort").orElse(defaultSort == null ? "" : defaultSort.name());
        String dir = ctx.query("dir").orElse(defaultSort != null && sortName.equals(defaultSort.name()) && defaultDescending
            ? "desc" : "asc");
        if (!dir.equals("asc") && !dir.equals("desc")) {
            throw HttpStatusException.badRequest("dir is asc or desc, not '" + dir + "'.");
        }
        if (!sortName.isEmpty()) {
            AdminField<E> field = fields.stream().filter(f -> f.name().equals(sortName) && f.sortable()).findFirst()
                .orElseThrow(() -> HttpStatusException.badRequest(label + " can't be sorted by '" + sortName + "'. Sort by one of: "
                    + String.join(", ", fields.stream().filter(AdminField::sortable).map(AdminField::name).toList()) + "."));
            Ordering<E> order = dir.equals("desc") ? field.sort().desc() : field.sort().asc();
            select.orderBy(order);
        }
        int size = size(ctx, PageRequest.MAX_SIZE);
        Slice<E> slice = select.slice(size, ctx.query("after").filter(s -> !s.isEmpty()).orElse(null));

        List<Row> rows = new ArrayList<>();
        for (E row : slice.items()) {
            List<String> cells = new ArrayList<>();
            for (AdminField<E> field : listed) {
                cells.add(field.show(row, caller));
            }
            rows.add(new Row(String.valueOf(idOf.apply(row)), cells));
        }
        ctx.json(new Listing(name, label,
            listed.stream().map(f -> new Column(f.name(), f.label(), kind(f), f.sortable())).toList(),
            fields.stream().filter(AdminField::filterable).map(f -> new Filter(f.name(), f.label(),
                f.kind() == AdminField.Kind.BOOLEAN ? List.of("true", "false") : f.options(), null)).toList(),
            fields.stream().anyMatch(AdminField::searchable), sortName.isEmpty() ? null : sortName, dir, rows, slice.next()));
    }

    /** {@code GET /admin/api/<name>/{id}}: one row, every field; 404 when there's no such row. */
    public void detail(Context ctx) {
        screens.requireEnabled();
        Principal caller = Principal.current(ctx).orElse(null);
        String text = ctx.pathParam("id");
        ID id;
        try {
            id = parseId.apply(text);
        } catch (RuntimeException e) {
            throw HttpStatusException.notFound(label + " has no row with id " + text + ".");
        }
        E row = repository.findById(id)
            .orElseThrow(() -> HttpStatusException.notFound(label + " has no row with id " + text + "."));
        List<Value> values = new ArrayList<>();
        for (AdminField<E> field : fields) {
            values.add(new Value(field.name(), field.label(), kind(field), field.show(row, caller), field.maskedFor(caller)));
        }
        String rowId = String.valueOf(idOf.apply(row));
        String title = listed.isEmpty() ? null : listed.getFirst().show(row, caller);
        ctx.json(new Detail(name, label, rowId, title == null ? rowId : title, values, List.of()));
    }

    /** {@code ?size=}, the rows a page holds: {@link #PAGE} unless the request asks for 1 to {@code max}. */
    static int size(Context ctx, int max) {
        int size = ctx.query("size").map(text -> {
            try {
                return Integer.parseInt(text);
            } catch (NumberFormatException e) {
                return -1;
            }
        }).orElse(Math.min(PAGE, max));
        if (size < 1 || size > max) {
            throw HttpStatusException.badRequest("size is a number of rows, 1 to " + max + ", not '"
                + ctx.query("size").orElse("") + "'.");
        }
        return size;
    }

    private static String kind(AdminField<?> field) {
        return field.kind().name().toLowerCase(java.util.Locale.ROOT);
    }
}
