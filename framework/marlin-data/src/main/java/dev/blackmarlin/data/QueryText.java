package dev.blackmarlin.data;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Turns the tokens of a {@link QueryBuilder} string into condition parts when the query runs:
 * each {@code alias.property} becomes the column a typed condition holds, and each parameter a
 * bound value, sent as the property it's compared with sends it.
 */
final class QueryText {

    /** What the text's names mean: aliases and their properties, and names a select gave its values. */
    interface Scope {
        /** The aliases, the query's first; for messages. */
        Set<String> aliases();

        /** {@code alias.name}; throws, naming the fix, when there's no such property. */
        Property<?, ?> property(String alias, String name, String call);

        /**
         * The SQL for {@code word} when it names a selected value, as {@code orderBy("photoCount")}
         * does; otherwise {@code null}.
         */
        String selected(String word);

        /** The root's property named {@code word} where names may go without the alias, as in an update; or {@code null}. */
        Property<?, ?> bare(String word);
    }

    private QueryText() {
    }

    /** The parts of {@code text}, as {@link Condition#ofParts} takes them; {@code call} names the method for messages. */
    static List<Object> parts(String text, Scope scope, Map<String, ?> params, String call) {
        return parts(QueryTokens.tokens(text, call), scope, params, call);
    }

    /**
     * The tokens as condition parts: SQL text, {@link Condition.Col}s and bound values. A value
     * compared with a property is bound as that property binds it, such as a stored enum's code.
     */
    static List<Object> parts(List<QueryTokens.Token> tokens, Scope scope, Map<String, ?> params, String call) {
        List<Object> out = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        QueryTokens.walk(tokens, new QueryTokens.Visitor<Property<?, ?>>() {
            @Override
            public void text(String sql) {
                text.append(sql);
            }

            @Override
            public Property<?, ?> column(String alias, String name) {
                return add(scope.property(alias, name, call));
            }

            @Override
            public Property<?, ?> word(String word) {
                Property<?, ?> bare = scope.bare(word);
                if (bare != null) {
                    return add(bare);
                }
                String selected = scope.selected(word);
                if (selected != null) {
                    text.append(selected);
                    return null;
                }
                List<String> aliases = List.copyOf(scope.aliases());
                throw new IllegalArgumentException(aliases.contains(word) ? QueryTokens.alone(call, word)
                    : QueryTokens.unqualified(call, word, aliases));
            }

            @Override
            public void param(String name, boolean list, Property<?, ?> compared) {
                Object value = params.get(name);
                if (!list) {
                    if (!params.containsKey(name)) {
                        throw new IllegalArgumentException(QueryTokens.missing(call, name));
                    }
                    if (value instanceof Collection<?>) {
                        throw new IllegalArgumentException(QueryTokens.collection(call, name));
                    }
                    flush();
                    out.add(Condition.param(bind(compared, value, name, call)));
                    return;
                }
                if (!(value instanceof Collection<?> values)) {
                    throw new IllegalArgumentException(QueryTokens.needsCollection(call, name));
                }
                if (values.isEmpty()) {
                    throw new IllegalArgumentException(call + " got an empty collection for :..." + name + ", and in ()"
                        + " isn't SQL. Leave the condition out when there are no values.");
                }
                flush();
                boolean first = true;
                for (Object item : values) {
                    if (!first) {
                        out.add(", ");
                    }
                    out.add(Condition.param(bind(compared, item, name, call)));
                    first = false;
                }
            }

            private Property<?, ?> add(Property<?, ?> property) {
                flush();
                out.add(property.col());
                return property;
            }

            private void flush() {
                if (!text.isEmpty()) {
                    out.add(text.toString());
                    text.setLength(0);
                }
            }
        });
        if (!text.isEmpty()) {
            out.add(text.toString());
        }
        return out;
    }

    /** The value as the compared property sends it; as given when there's none. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object bind(Property compared, Object value, String name, String call) {
        if (value == null) {
            throw new IllegalArgumentException(call + " gets null for :" + name + ", and = null is never true in SQL. Write"
                + " is null instead, as in user.deletedAt is null.");
        }
        if (compared == null) {
            return value;
        }
        try {
            return compared.bind(value);
        } catch (ClassCastException e) {
            return value;
        }
    }
}
