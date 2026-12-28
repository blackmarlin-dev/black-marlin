package dev.blackmarlin.data;

import java.util.List;

/**
 * What {@link Select} needs to know about an entity's table. Generated repositories create one;
 * applications don't.
 *
 * @param entity       the entity's name, for messages
 * @param table        the table name
 * @param columns      the selected columns, comma-separated
 * @param mapper       reads a row into the entity
 * @param id           the id property, the last tie-breaker in every order
 * @param tenantColumn the {@code @TenantId} column, or {@code null}
 * @param deletedColumn the {@code @DeletedAt} column, or {@code null}
 * @param properties   every property a query may filter or sort by
 * @param relations    the metamodel's relation paths, which {@link QueryBuilder} joins by name
 * @param auditLog     for an {@code @Audited} table, what follows {@code with marlin_changed as
 *                     (<write> returning *)} to write an entry per changed row, with
 *                     {@code {action}} for the action; {@code null} otherwise (ADR 0061)
 */
public record TableModel<E>(String entity, String table, String columns, RowMapper<E> mapper, Property<E, ?> id,
                            String tenantColumn, String deletedColumn, List<Property<E, ?>> properties,
                            List<Relation<E, ?>> relations, String auditLog) {

    public TableModel {
        properties = List.copyOf(properties);
        relations = List.copyOf(relations);
    }

    /** A table that isn't audited. */
    public TableModel(String entity, String table, String columns, RowMapper<E> mapper, Property<E, ?> id,
                      String tenantColumn, String deletedColumn, List<Property<E, ?>> properties,
                      List<Relation<E, ?>> relations) {
        this(entity, table, columns, mapper, id, tenantColumn, deletedColumn, properties, relations, null);
    }

    /**
     * Runs a delete, soft delete or update of this table and returns how many rows it changed;
     * for an audited table, in one statement with an entry per row.
     *
     * @param action insert, update, delete or restore
     */
    long change(Db db, String sql, List<Object> params, String action) {
        if (auditLog == null) {
            return db.update(sql, params.toArray());
        }
        return db.queryOne("with marlin_changed as (" + sql + " returning *)" + auditLog.replace("{action}", action),
            row -> row.getLong(1), Repositories.audited(params.toArray())).orElseThrow();
    }

    /** A table without relation paths. */
    public TableModel(String entity, String table, String columns, RowMapper<E> mapper, Property<E, ?> id,
                      String tenantColumn, String deletedColumn, List<Property<E, ?>> properties) {
        this(entity, table, columns, mapper, id, tenantColumn, deletedColumn, properties, List.of(), null);
    }

    /** The property named {@code name}, for sorting by name; 400 when there's none. */
    Property<E, ?> property(String name) {
        for (Property<E, ?> p : properties) {
            if (p.name().equals(name)) {
                return p;
            }
        }
        throw dev.blackmarlin.core.http.HttpStatusException.badRequest("Can't sort " + entity + " by '" + name
            + "'. Sort by one of: " + String.join(", ", new java.util.TreeSet<>(properties.stream().map(Property::name).toList()))
            + ".");
    }
}
