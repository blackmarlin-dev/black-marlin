package dev.blackmarlin.data;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * A relation of entity {@code E} to the rows of another table, generated into the metamodel as a
 * path: {@code Order_.customer}, {@code Customer_.orders}. Join it on a {@link Select}, then filter
 * or order by its properties, which are properties of {@code E}:
 *
 * <pre>{@code
 * orders.select()
 *     .join(Order_.customer)
 *     .where(Order_.customer.country.eq("NG"))
 *     .orderBy(Order_.customer.name.asc())
 *     .list();
 * }</pre>
 *
 * <p>A to-one relation ({@link #single()}) follows a foreign key to the related row's id, so a join
 * never repeats a root row. Any other can, so {@code Select} filters through it and returns each
 * root row once. The related table's tenant and soft-delete filters are part of the join.
 *
 * @param <E> the entity the query starts from
 * @param <T> the related entity
 */
public class Relation<E, T> {

    private final String owner;
    private final String name;
    private final String table;
    private final String rootColumn;
    private final String targetColumn;
    private final boolean single;
    private final String tenantColumn;
    private final Function<String, Object> tenant;
    private final String deletedColumn;
    /** The related table's properties, as the subclass's fields create them, for {@link QueryBuilder}'s names. */
    private final List<Property<E, ?>> properties = new ArrayList<>();

    /**
     * Called by the generated metamodel.
     *
     * @param owner         the metamodel, such as {@code Order_}, for messages
     * @param name          the path, such as {@code customer}; also the join's alias
     * @param table         the related table, such as {@code customers}
     * @param rootColumn    the column on the root's table, such as {@code customer_id}, or its id
     * @param targetColumn  the column on the related table, such as {@code id}, or {@code order_id}
     * @param single        whether it follows a foreign key to the related row's id
     * @param tenantColumn  the related table's {@code @TenantId} column, or {@code null}
     * @param tenant        reads the current tenant into that column's type, or {@code null}
     * @param deletedColumn the related table's {@code @DeletedAt} column, or {@code null}
     */
    protected Relation(String owner, String name, String table, String rootColumn, String targetColumn, boolean single,
                       String tenantColumn, Function<String, Object> tenant, String deletedColumn) {
        this.owner = owner;
        this.name = name;
        this.table = table;
        this.rootColumn = rootColumn;
        this.targetColumn = targetColumn;
        this.single = single;
        this.tenantColumn = tenantColumn;
        this.tenant = tenant;
        this.deletedColumn = deletedColumn;
    }

    /** A property of the related table, as a property of {@code E}; {@code reader} reads its column. */
    protected final <V> Property<E, V> property(String propertyName, String column, String sqlType, Function<String, V> parser,
                                                Property.Reader<V> reader) {
        return add(new Property<>(this, propertyName, column, sqlType, parser, Function.identity(), reader));
    }

    /** A property of the related table whose values are sent through {@code binder}, such as a stored enum. */
    protected final <V> Property<E, V> property(String propertyName, String column, String sqlType, Function<String, V> parser,
                                                Function<? super V, ?> binder, Property.Reader<V> reader) {
        return add(new Property<>(this, propertyName, column, sqlType, parser, binder, reader));
    }

    /** A number column of the related table, with {@code sum()} and {@code avg()}. */
    protected final <V extends Number, S, A> NumberProperty<E, V, S, A> number(String propertyName, String column,
                                                                               String sqlType, Function<String, V> parser,
                                                                               Property.Reader<V> reader) {
        return add(new NumberProperty<>(this, propertyName, column, sqlType, parser, reader));
    }

    /** A text column of the related table. */
    protected final TextProperty<E> text(String propertyName, String column, String sqlType) {
        return add(new TextProperty<>(this, propertyName, column, sqlType));
    }

    private <P extends Property<E, ?>> P add(P property) {
        properties.add(property);
        return property;
    }

    /** The related table's properties, in the order the metamodel declares them. */
    List<Property<E, ?>> properties() {
        return properties;
    }

    /**
     * Whether a related row meets {@code condition}, a condition on the related entity's own
     * columns: {@code customers.select().where(Customer_.orders.exists(Order_.status.eq(PAID)))}.
     * Written as {@code exists (select 1 ...)}, so it needs no join and never repeats a row.
     */
    public final Condition<E> exists(Condition<T> condition) {
        return Condition.exists(this, condition, false);
    }

    /** Whether there's a related row at all. */
    public final Condition<E> exists() {
        return Condition.exists(this, Condition.always(), false);
    }

    /** Whether no related row meets {@code condition}. */
    public final Condition<E> notExists(Condition<T> condition) {
        return Condition.exists(this, condition, true);
    }

    /** Whether there's no related row. */
    public final Condition<E> notExists() {
        return Condition.exists(this, Condition.always(), true);
    }

    /** The path, such as {@code customer}. */
    public String name() {
        return name;
    }

    /** Whether a join never repeats a root row: a foreign key to the related row's id. */
    public boolean single() {
        return single;
    }

    String table() {
        return table;
    }

    /** The join's alias, quoted, since a path may be a reserved word such as {@code user}. */
    String alias() {
        return '"' + name + '"';
    }

    String rootColumn() {
        return rootColumn;
    }

    String targetColumn() {
        return targetColumn;
    }

    String tenantColumn() {
        return tenantColumn;
    }

    Object tenant(String scope) {
        return tenant.apply(scope);
    }

    String deletedColumn() {
        return deletedColumn;
    }

    /** {@code Order_.customer}. */
    @Override
    public String toString() {
        return owner + "." + name;
    }
}
