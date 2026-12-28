package dev.blackmarlin.data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The conditions of a {@link QueryBuilder}'s {@code where} or {@code having} calls, kept as written
 * and read when the query runs, once every parameter is set. When there are several, each is
 * bracketed, and they join with {@code and} and {@code or} in the order they were added, as
 * TypeORM joins them.
 */
final class Wheres implements WhereExpressionBuilder {

    /** One call: its text, or a {@link Brackets} group, and how it joins the ones before it. */
    private record Entry(String operator, String call, String text, Wheres group) {
    }

    private final String name;
    private final List<Entry> entries = new ArrayList<>();
    private final Map<String, Object> params = new LinkedHashMap<>();

    /** {@code name} is {@code where} or {@code having}, for the calls messages name. */
    Wheres(String name) {
        this.name = name;
    }

    /** A copy, for a builder made from another. */
    Wheres copy() {
        Wheres out = new Wheres(name);
        out.entries.addAll(entries);
        out.params.putAll(params);
        return out;
    }

    /** Adds a condition; {@code operator} is {@code and} or {@code or}, or {@code null} to replace the others. */
    void add(String operator, String method, String text, Map<String, ?> values) {
        if (operator == null) {
            entries.clear();
        }
        entries.add(new Entry(operator, method + "(\"" + text + "\")", text, null));
        if (values != null) {
            params.putAll(values);
        }
    }

    /** Adds a group of conditions in brackets, from {@code brackets}' callback. */
    void add(String operator, String method, Brackets brackets) {
        if (brackets == null) {
            throw new IllegalArgumentException(method + "(null): pass new Brackets(qb -> qb.where(...)).");
        }
        Wheres group = new Wheres("where");
        brackets.conditions().accept(group);
        if (group.entries.isEmpty()) {
            throw new IllegalArgumentException(method + "(new Brackets(...)) holds no condition. Call qb.where(...) in it.");
        }
        if (operator == null) {
            entries.clear();
        }
        entries.add(new Entry(operator, method + "(new Brackets(...))", null, group));
        params.putAll(group.params);
    }

    boolean isEmpty() {
        return entries.isEmpty();
    }

    /** The values given with the conditions, as {@code Map.of(...)}. */
    Map<String, Object> params() {
        return params;
    }

    /** The conditions as condition parts, with each name and parameter read through {@code scope}. */
    List<Object> parts(QueryText.Scope scope, Map<String, ?> values) {
        List<Object> out = new ArrayList<>();
        boolean several = entries.size() > 1;
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            if (i > 0) {
                out.add(" " + (e.operator() == null ? "and" : e.operator()) + " ");
            }
            if (several) {
                out.add("(");
            }
            out.addAll(e.group() != null ? e.group().parts(scope, values)
                : QueryText.parts(QueryText.tokens(e.text(), e.call()), scope, values, e.call()));
            if (several) {
                out.add(")");
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ for Brackets

    @Override
    public WhereExpressionBuilder where(String condition, Map<String, ?> parameters) {
        add(null, name, condition, parameters);
        return this;
    }

    @Override
    public WhereExpressionBuilder where(String condition) {
        return where(condition, null);
    }

    @Override
    public WhereExpressionBuilder where(Brackets brackets) {
        add(null, name, brackets);
        return this;
    }

    @Override
    public WhereExpressionBuilder andWhere(String condition, Map<String, ?> parameters) {
        add("and", "andWhere", condition, parameters);
        return this;
    }

    @Override
    public WhereExpressionBuilder andWhere(String condition) {
        return andWhere(condition, null);
    }

    @Override
    public WhereExpressionBuilder andWhere(Brackets brackets) {
        add("and", "andWhere", brackets);
        return this;
    }

    @Override
    public WhereExpressionBuilder orWhere(String condition, Map<String, ?> parameters) {
        add("or", "orWhere", condition, parameters);
        return this;
    }

    @Override
    public WhereExpressionBuilder orWhere(String condition) {
        return orWhere(condition, null);
    }

    @Override
    public WhereExpressionBuilder orWhere(Brackets brackets) {
        add("or", "orWhere", brackets);
        return this;
    }
}
