package dev.blackmarlin.data;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An update or delete from a {@link QueryBuilder}, as TypeORM writes them:
 *
 * <pre>{@code
 * long shipped = orders.createQueryBuilder("order")
 *     .update()
 *     .set(Map.of("status", SHIPPED))
 *     .where("order.status = :status", Map.of("status", PAID))
 *     .execute();
 * }</pre>
 *
 * <p>Names in its strings may go without the alias, as TypeORM's updates write them:
 * {@code where("id = :id", Map.of("id", id))}. {@link #execute()} returns how many rows changed,
 * TypeORM's {@code affected}. It needs a {@code where}: a change to every row goes through the
 * repository's {@code update()...all()}.
 */
public final class WriteQueryBuilder<E> implements WhereExpressionBuilder {

    enum Kind { UPDATE, DELETE, SOFT_DELETE, RESTORE }

    private final CrudRepository<E, ?> repository;
    private final TableModel<E> model;
    private final String alias;
    private final Kind kind;
    private final String method;
    private final Wheres wheres;
    private final Map<String, Object> parameters;
    private final Map<String, Object> values = new LinkedHashMap<>();

    WriteQueryBuilder(CrudRepository<E, ?> repository, TableModel<E> model, String alias, Kind kind, String method,
                      Wheres wheres, Map<String, Object> parameters) {
        this.repository = repository;
        this.model = model;
        this.alias = alias;
        this.kind = kind;
        this.method = method;
        this.wheres = wheres;
        this.parameters = new LinkedHashMap<>(parameters);
    }

    /** The new values by property name, replacing earlier ones: {@code set(Map.of("status", SHIPPED))}. */
    public WriteQueryBuilder<E> set(Map<String, ?> values) {
        if (kind != Kind.UPDATE) {
            throw new IllegalStateException("set(...) goes with update(), not " + method + ".");
        }
        this.values.clear();
        this.values.putAll(values);
        return this;
    }

    /** Names the entity, as TypeORM's {@code delete().from(User)} does: {@code from(User.class)}. */
    public WriteQueryBuilder<E> from(Class<?> entity) {
        if (!entity.getSimpleName().equals(model.entity())) {
            throw new IllegalArgumentException("from(" + entity.getSimpleName() + ".class) on " + model.entity() + "'s query"
                + " builder. Start from " + entity.getSimpleName() + "'s repository.");
        }
        return this;
    }

    @Override
    public WriteQueryBuilder<E> where(String condition, Map<String, ?> parameters) {
        wheres.add(null, "where", condition, parameters);
        return this;
    }

    @Override
    public WriteQueryBuilder<E> where(String condition) {
        return where(condition, null);
    }

    @Override
    public WriteQueryBuilder<E> where(Brackets brackets) {
        wheres.add(null, "where", brackets);
        return this;
    }

    @Override
    public WriteQueryBuilder<E> andWhere(String condition, Map<String, ?> parameters) {
        wheres.add("and", "andWhere", condition, parameters);
        return this;
    }

    @Override
    public WriteQueryBuilder<E> andWhere(String condition) {
        return andWhere(condition, null);
    }

    @Override
    public WriteQueryBuilder<E> andWhere(Brackets brackets) {
        wheres.add("and", "andWhere", brackets);
        return this;
    }

    @Override
    public WriteQueryBuilder<E> orWhere(String condition, Map<String, ?> parameters) {
        wheres.add("or", "orWhere", condition, parameters);
        return this;
    }

    @Override
    public WriteQueryBuilder<E> orWhere(String condition) {
        return orWhere(condition, null);
    }

    @Override
    public WriteQueryBuilder<E> orWhere(Brackets brackets) {
        wheres.add("or", "orWhere", brackets);
        return this;
    }

    public WriteQueryBuilder<E> setParameter(String name, Object value) {
        parameters.put(QueryText.name(name, "setParameter(\"" + name + "\", ...)"), value);
        return this;
    }

    public WriteQueryBuilder<E> setParameters(Map<String, ?> values) {
        for (Map.Entry<String, ?> e : values.entrySet()) {
            setParameter(e.getKey(), e.getValue());
        }
        return this;
    }

    /** Runs it and returns how many rows it changed. */
    public long execute() {
        Map<String, Object> all = new LinkedHashMap<>(wheres.params());
        all.putAll(parameters);
        QueryBuilder.Names<E> names = QueryBuilder.Names.writes(alias, model);
        if (wheres.isEmpty()) {
            throw new IllegalStateException(method + " without where(...) would " + switch (kind) {
                case UPDATE -> "change every " + model.entity() + ". Add a condition; to change every row, use the"
                    + " repository's update()...all().";
                case DELETE -> "delete every " + model.entity() + ". Add a condition; to empty the table, write the SQL"
                    + " with Db.";
                case SOFT_DELETE -> "mark every " + model.entity() + " deleted. Add a condition.";
                case RESTORE -> "restore every deleted " + model.entity() + ". Add a condition.";
            });
        }
        Condition<E> condition = Condition.ofParts(wheres.parts(names, all));
        switch (kind) {
            case UPDATE -> {
                if (values.isEmpty()) {
                    throw new IllegalStateException("update() sets nothing. Add set(Map.of(\"" + model.properties().getLast()
                        .name() + "\", ...)).");
                }
                Update<E> update = repository.update();
                for (Map.Entry<String, Object> e : values.entrySet()) {
                    String call = "set(Map.of(\"" + e.getKey() + "\", ...))";
                    Property<E, ?> property = property(e.getKey(), call);
                    if (e.getValue() == null) {
                        update.setNull(property);
                    } else {
                        update.setAny(property, e.getValue());
                    }
                }
                return update.where(condition).execute();
            }
            case DELETE -> {
                Select<E> select = repository.select();
                if (model.deletedColumn() != null) {
                    return select.withDeleted().where(condition).hardDelete();
                }
                return select.where(condition).delete();
            }
            case SOFT_DELETE -> {
                soft();
                return repository.select().where(condition).delete();
            }
            case RESTORE -> {
                Property<E, ?> deletedAt = soft();
                return repository.update().withDeleted().setNull(deletedAt)
                    .where(condition.and(Condition.ofParts(List.of(deletedAt.col(), " is not null")))).execute();
            }
            default -> throw new IllegalStateException(kind.name());
        }
    }

    /** The {@link DeletedAt} property; fails when there's none. */
    private Property<E, ?> soft() {
        if (model.deletedColumn() != null) {
            for (Property<E, ?> p : model.properties()) {
                if (p.via() == null && p.column().equals(model.deletedColumn())) {
                    return p;
                }
            }
        }
        throw new IllegalStateException(method + ": " + model.entity() + " has no @DeletedAt component, so no row is marked"
            + " deleted. Use delete(), or add an Instant component with @DeletedAt.");
    }

    private Property<E, ?> property(String name, String call) {
        for (Property<E, ?> p : model.properties()) {
            if (p.name().equals(name)) {
                return p;
            }
        }
        List<String> names = model.properties().stream().map(Property::name).toList();
        String closest = QueryText.closest(name, names, "");
        throw new IllegalArgumentException(call + ": " + model.entity() + " has no property " + name + "."
            + (closest.isEmpty() ? " Its properties: " + String.join(", ", names) + "." : closest));
    }
}
