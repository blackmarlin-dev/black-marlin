package dev.blackmarlin.data;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * A column of entity {@code E} holding {@code T}, for typed conditions and ordering. The processor
 * generates one per component in {@code <Entity>_}, such as {@code Order_.status}:
 *
 * <pre>{@code
 * orders.select().where(Order_.status.eq(PAID).and(Order_.total.ge(min))).orderBy(Order_.createdAt.desc()).list();
 * }</pre>
 *
 * <p>A null value is a mistake rather than "match nulls": use {@link #isNull()}.
 *
 * <p>A {@link Relation}'s properties, such as {@code Order_.customer.country}, are properties of
 * {@code E} too: they name a column of the joined table.
 *
 * <p>{@link #count()}, {@link #min()} and {@link #max()} aggregate the column, for a grouped
 * {@link Projection}; {@link NumberProperty} adds {@code sum()} and {@code avg()}.
 */
public non-sealed class Property<E, T> extends Expression<E, T> {

    /** Reads a column from a result set by its label, as generated row mappers do. */
    @FunctionalInterface
    public interface Reader<T> {
        T read(ResultSet row, String label) throws SQLException;
    }

    private final Relation<E, ?> via;
    private final String name;
    private final String column;
    private final String sqlType;
    private final Function<E, T> getter;
    private final Function<String, T> parser;
    private final Function<? super T, ?> binder;
    private final Reader<T> reader;

    /**
     * @param name    the record component, such as {@code createdAt}
     * @param column  the column, such as {@code created_at}
     * @param sqlType the column type for arrays, such as {@code uuid}
     * @param getter  reads the value from a row, such as {@code Order::createdAt}
     * @param parser  reads the value back from its text, for keyset cursors
     */
    public Property(String name, String column, String sqlType, Function<E, T> getter, Function<String, T> parser) {
        this(name, column, sqlType, getter, parser, Function.identity());
    }

    /**
     * @param name    the record component, such as {@code status}
     * @param column  the column, such as {@code status}
     * @param sqlType the column type for arrays, such as {@code text}
     * @param getter  reads the value from a row
     * @param parser  reads the value back from its text, for keyset cursors
     * @param binder  what is sent for a value, such as a {@link Stored} enum's code
     */
    public Property(String name, String column, String sqlType, Function<E, T> getter, Function<String, T> parser,
                    Function<? super T, ?> binder) {
        this(name, column, sqlType, getter, parser, binder, null);
    }

    /**
     * @param name    the record component, such as {@code createdAt}
     * @param column  the column, such as {@code created_at}
     * @param sqlType the column type for arrays, such as {@code timestamptz}
     * @param getter  reads the value from a row
     * @param parser  reads the value back from its text, for keyset cursors
     * @param reader  reads the column from a result set, for {@link #min()} and {@link #max()}
     */
    public Property(String name, String column, String sqlType, Function<E, T> getter, Function<String, T> parser,
                    Reader<T> reader) {
        this(name, column, sqlType, getter, parser, Function.identity(), reader);
    }

    /**
     * @param name    the record component, such as {@code status}
     * @param column  the column, such as {@code status}
     * @param sqlType the column type for arrays, such as {@code text}
     * @param getter  reads the value from a row
     * @param parser  reads the value back from its text, for keyset cursors
     * @param binder  what is sent for a value, such as a {@link Stored} enum's code
     * @param reader  reads the column from a result set, for {@link #min()} and {@link #max()}
     */
    public Property(String name, String column, String sqlType, Function<E, T> getter, Function<String, T> parser,
                    Function<? super T, ?> binder, Reader<T> reader) {
        this.via = null;
        this.name = name;
        this.column = column;
        this.sqlType = sqlType;
        this.getter = getter;
        this.parser = parser;
        this.binder = binder;
        this.reader = reader;
    }

    /** A joined table's property, which has no getter: {@code via} names the relation. */
    Property(Relation<E, ?> via, String name, String column, String sqlType, Function<String, T> parser,
             Function<? super T, ?> binder, Reader<T> reader) {
        this.via = via;
        this.name = name;
        this.column = column;
        this.sqlType = sqlType;
        this.getter = null;
        this.parser = parser;
        this.binder = binder;
        this.reader = reader;
    }

    /** The relation whose table holds the column, or {@code null} for the entity's own. */
    public Relation<E, ?> via() {
        return via;
    }

    /** The column as a condition names it, so a query with joins can qualify it. */
    Condition.Col col() {
        return new Condition.Col(via, column, name);
    }

    public String name() {
        return name;
    }

    public String column() {
        return column;
    }

    public String sqlType() {
        return sqlType;
    }

    /** This property's value in {@code row}. */
    public T get(E row) {
        if (getter == null) {
            throw new IllegalStateException(this + " is a joined table's column, so a row doesn't hold it.");
        }
        return getter.apply(row);
    }

    /** The column labelled {@code label} in {@code row}: as the generated reader reads it, or as JDBC gives it. */
    Object read(ResultSet row, String label) throws SQLException {
        return reader == null ? row.getObject(label) : reader.read(row, label);
    }

    /** The value whose text {@link #text} wrote. */
    public T parse(String text) {
        return parser.apply(text);
    }

    /** What is sent to the database for {@code value}: the value, or a {@link Stored} enum's code. */
    public Object bind(T value) {
        return value == null ? null : binder.apply(value);
    }

    /** The parameter for the value whose text {@link #text} wrote, for keyset cursors. */
    Object bindText(String text) {
        return bind(parse(text));
    }

    /** The value as text: enums by name. */
    public static String text(Object value) {
        return value instanceof Enum<?> e ? e.name() : value.toString();
    }

    @Override
    List<Object> parts() {
        return List.of(col());
    }

    @Override
    Object bindValue(T value) {
        return bind(value);
    }

    @Override
    boolean aggregate() {
        return false;
    }

    public Condition<E> between(T low, T high) {
        return Condition.of(List.of(col(), " between ? and ?"), List.of(required(bind(low)), required(bind(high))));
    }

    /** One of {@code values}; none matches no rows. */
    public Condition<E> in(Collection<? extends T> values) {
        return Condition.of(List.of(col(), " = any(?)"), List.of(Sql.array(sqlType, bound(values))));
    }

    /**
     * One of the values a subquery selects, such as
     * {@code Order_.customerId.in(customers.select(Customer_.id).where(Customer_.country.eq("NG")))}.
     */
    public Condition<E> in(Subquery<?, ? extends T> subquery) {
        return Condition.in(col(), subquery, false);
    }

    /** None of the values a subquery selects. A null among them matches no rows, as in SQL; select a column that's never null. */
    public Condition<E> notIn(Subquery<?, ? extends T> subquery) {
        return Condition.in(col(), subquery, true);
    }

    public Condition<E> notIn(Collection<? extends T> values) {
        return Condition.of(List.of("not (", col(), " = any(?))"), List.of(Sql.array(sqlType, bound(values))));
    }

    private List<Object> bound(Collection<? extends T> values) {
        return values.stream().<Object>map(v -> bind(Objects.requireNonNull(v, () -> name + ".in(...) got a null;"
            + " use isNull() for that."))).toList();
    }

    public Condition<E> isNull() {
        return Condition.of(List.of(col(), " is null"), List.of());
    }

    public Condition<E> isNotNull() {
        return Condition.of(List.of(col(), " is not null"), List.of());
    }

    /** How many rows have a value here (not null). */
    public Aggregate<E, Long> count() {
        return new Aggregate<>("count", false, this, Columns::longValue, v -> v);
    }

    /** How many different values there are, nulls left out. */
    public Aggregate<E, Long> countDistinct() {
        return new Aggregate<>("count", true, this, Columns::longValue, v -> v);
    }

    /** The smallest value; null over no rows. */
    public Aggregate<E, T> min() {
        return new Aggregate<>("min", false, this, reader, this::bind);
    }

    /** The largest value; null over no rows. */
    public Aggregate<E, T> max() {
        return new Aggregate<>("max", false, this, reader, this::bind);
    }

    @Override
    protected Condition<E> compare(String operator, Object value) {
        return super.compare(operator, required(value));
    }

    private Object required(Object value) {
        return Objects.requireNonNull(value, () -> "Can't compare " + name + " with null: use " + name + ".isNull() or isNotNull().");
    }

    /** {@code status}, or {@code Order_.customer.country} for a joined table's. */
    @Override
    public String toString() {
        return via == null ? name : via + "." + name;
    }
}
