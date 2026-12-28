package dev.blackmarlin.data;

/**
 * One column of an ORDER BY: {@code Order_.createdAt.desc()}, or an aggregate's in a grouped
 * select, {@code Order_.total.sum().desc()}.
 *
 * @param expression the property or aggregate
 * @param descending whether larger values come first
 */
public record Ordering<E>(Expression<E, ?> expression, boolean descending) {

    /** The property ordered by; fails for an aggregate, which only a grouped select orders by. */
    public Property<E, ?> property() {
        if (expression instanceof Property<E, ?> p) {
            return p;
        }
        throw new IllegalStateException("Can't order by " + expression + " here: an aggregate orders groups. Use"
            + " select(Record.class) with groupBy(...), or order by a property.");
    }

    /** {@code column} or {@code sum(total) desc}, with unqualified columns. */
    public String sql() {
        StringBuilder out = new StringBuilder();
        for (Object part : expression.parts()) {
            out.append(part instanceof Condition.Col c ? c.column() : (String) part);
        }
        return out.append(descending ? " desc" : "").toString();
    }
}
