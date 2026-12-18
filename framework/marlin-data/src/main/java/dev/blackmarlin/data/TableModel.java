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
 */
public record TableModel<E>(String entity, String table, String columns, RowMapper<E> mapper, Property<E, ?> id,
                            String tenantColumn, String deletedColumn, List<Property<E, ?>> properties) {

    public TableModel {
        properties = List.copyOf(properties);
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
