package dev.blackmarlin.data;

import java.util.function.Function;

/**
 * A number column: {@link Property} plus {@code sum()} and {@code avg()}, typed as Postgres returns
 * them. The processor declares each with its types, such as
 * {@code NumberProperty<Order, Integer, Long, BigDecimal>} for an {@code int}:
 *
 * <table>
 *   <caption>The type of each aggregate</caption>
 *   <tr><th>Column</th><th>{@code sum()}</th><th>{@code avg()}</th></tr>
 *   <tr><td>{@code int}, {@code short}</td><td>{@code Long}</td><td>{@code BigDecimal}</td></tr>
 *   <tr><td>{@code long}, {@code BigDecimal}</td><td>{@code BigDecimal}</td><td>{@code BigDecimal}</td></tr>
 *   <tr><td>{@code double}</td><td>{@code Double}</td><td>{@code Double}</td></tr>
 *   <tr><td>{@code float}</td><td>{@code Float}</td><td>{@code Double}</td></tr>
 * </table>
 *
 * @param <T> the column's type
 * @param <S> the type of its {@code sum()}
 * @param <A> the type of its {@code avg()}
 */
public class NumberProperty<E, T extends Number, S, A> extends Property<E, T> {

    /**
     * @param name    the record component, such as {@code total}
     * @param column  the column, such as {@code total}
     * @param sqlType the column type, such as {@code numeric}, which decides how sums are read
     * @param getter  reads the value from a row
     * @param parser  reads the value back from its text, for keyset cursors
     * @param reader  reads the column from a result set, for {@code min()} and {@code max()}
     */
    public NumberProperty(String name, String column, String sqlType, Function<E, T> getter, Function<String, T> parser,
                          Reader<T> reader) {
        super(name, column, sqlType, getter, parser, Function.identity(), reader);
    }

    /** A joined table's number column. */
    NumberProperty(Relation<E, ?> via, String name, String column, String sqlType, Function<String, T> parser,
                   Reader<T> reader) {
        super(via, name, column, sqlType, parser, Function.identity(), reader);
    }

    /** The sum; null over no rows. */
    @SuppressWarnings("unchecked")
    public Aggregate<E, S> sum() {
        Reader<?> read = switch (sqlType()) {
            case "integer", "smallint" -> Columns::longValue;
            case "double precision" -> (row, c) -> row.getObject(c, Double.class);
            case "real" -> (row, c) -> row.getObject(c, Float.class);
            default -> (row, c) -> row.getBigDecimal(c);
        };
        return new Aggregate<>("sum", false, this, (Reader<S>) read, v -> v);
    }

    /** The average; null over no rows. */
    @SuppressWarnings("unchecked")
    public Aggregate<E, A> avg() {
        Reader<?> read = switch (sqlType()) {
            case "double precision", "real" -> (row, c) -> row.getObject(c, Double.class);
            default -> (row, c) -> row.getBigDecimal(c);
        };
        return new Aggregate<>("avg", false, this, (Reader<A>) read, v -> v);
    }
}
