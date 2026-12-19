package dev.blackmarlin.data;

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
 */
public class Property<E, T> {

    private final String name;
    private final String column;
    private final String sqlType;
    private final Function<E, T> getter;
    private final Function<String, T> parser;
    private final Function<? super T, ?> binder;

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
        this.name = name;
        this.column = column;
        this.sqlType = sqlType;
        this.getter = getter;
        this.parser = parser;
        this.binder = binder;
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
        return getter.apply(row);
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

    public Condition<E> eq(T value) {
        return compare("=", bind(value));
    }

    public Condition<E> ne(T value) {
        return compare("<>", bind(value));
    }

    public Condition<E> gt(T value) {
        return compare(">", bind(value));
    }

    public Condition<E> ge(T value) {
        return compare(">=", bind(value));
    }

    public Condition<E> lt(T value) {
        return compare("<", bind(value));
    }

    public Condition<E> le(T value) {
        return compare("<=", bind(value));
    }

    public Condition<E> between(T low, T high) {
        return new Condition<>(column + " between ? and ?", List.of(required(bind(low)), required(bind(high))));
    }

    /** One of {@code values}; none matches no rows. */
    public Condition<E> in(Collection<? extends T> values) {
        return new Condition<>(column + " = any(?)", List.of(Sql.array(sqlType, bound(values))));
    }

    public Condition<E> notIn(Collection<? extends T> values) {
        return new Condition<>("not (" + column + " = any(?))", List.of(Sql.array(sqlType, bound(values))));
    }

    private List<Object> bound(Collection<? extends T> values) {
        return values.stream().<Object>map(v -> bind(Objects.requireNonNull(v, () -> name + ".in(...) got a null;"
            + " use isNull() for that."))).toList();
    }

    public Condition<E> isNull() {
        return new Condition<>(column + " is null", List.of());
    }

    public Condition<E> isNotNull() {
        return new Condition<>(column + " is not null", List.of());
    }

    public Ordering<E> asc() {
        return new Ordering<>(this, false);
    }

    public Ordering<E> desc() {
        return new Ordering<>(this, true);
    }

    protected Condition<E> compare(String operator, Object value) {
        return new Condition<>(column + " " + operator + " ?", List.of(required(value)));
    }

    private Object required(Object value) {
        return Objects.requireNonNull(value, () -> "Can't compare " + name + " with null: use " + name + ".isNull() or isNotNull().");
    }

    @Override
    public String toString() {
        return name;
    }
}
