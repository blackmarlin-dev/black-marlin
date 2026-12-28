package dev.blackmarlin.data;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reads the strings of a {@link QueryBuilder} call, such as {@code "user.name = :name"}: each
 * {@code alias.property} becomes a column, each {@code :name} a bound value and each
 * {@code :...names} one per item, and the rest stays SQL. What can't be one expression, such as
 * {@code ;}, a comment or a {@code ?}, fails, so no value can change the SQL.
 */
final class QueryText {

    enum Kind { WORD, DOT, PARAM, LIST, STRING, NUMBER, SYMBOL, OPEN, CLOSE, COMMA }

    record Token(Kind kind, String text) {
    }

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

    /** Functions that total rows, so a select with one is grouped. */
    private static final Set<String> AGGREGATES = Set.of("count", "sum", "avg", "min", "max", "array_agg", "string_agg",
        "bool_and", "bool_or", "every", "json_agg", "jsonb_agg", "json_object_agg", "jsonb_object_agg");

    /** SQL words that pass through: operators, literals and the parts of {@code case}. */
    private static final Set<String> KEYWORDS = Set.of("and", "or", "not", "in", "is", "null", "like", "ilike", "between",
        "true", "false", "case", "when", "then", "else", "end", "distinct", "as", "asc", "desc", "any", "all", "some",
        "similar", "to", "escape", "nulls", "first", "last", "interval", "from", "for", "at", "time", "zone", "filter",
        "where", "over", "partition", "by", "order", "within", "group", "unknown", "isnull", "notnull", "collate");

    private QueryText() {
    }

    /** The tokens of {@code text}; {@code call} names the method for messages, such as {@code where("...")}. */
    static List<Token> tokens(String text, String call) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException(call + " is empty. Give it an expression, such as \"user.name = :name\".");
        }
        List<Token> out = new ArrayList<>();
        int depth = 0;
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (Character.isLetter(c) || c == '_') {
                int start = i;
                while (i < text.length() && (Character.isLetterOrDigit(text.charAt(i)) || text.charAt(i) == '_')) {
                    i++;
                }
                out.add(new Token(Kind.WORD, text.substring(start, i)));
            } else if (Character.isDigit(c)) {
                int start = i;
                while (i < text.length() && (Character.isDigit(text.charAt(i)) || text.charAt(i) == '.')) {
                    i++;
                }
                out.add(new Token(Kind.NUMBER, text.substring(start, i)));
            } else if (c == '\'') {
                int start = i++;
                while (true) {
                    if (i >= text.length()) {
                        throw new IllegalArgumentException(call + " has a string that doesn't end. Close it with ', or pass"
                            + " the value as a parameter.");
                    }
                    if (text.charAt(i) == '\'') {
                        if (i + 1 < text.length() && text.charAt(i + 1) == '\'') {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                out.add(new Token(Kind.STRING, text.substring(start, i)));
            } else if (c == ':' && text.startsWith("::", i)) {
                out.add(new Token(Kind.SYMBOL, "::"));
                i += 2;
            } else if (c == ':') {
                boolean list = text.startsWith(":...", i);
                int start = i + (list ? 4 : 1);
                i = start;
                while (i < text.length() && (Character.isLetterOrDigit(text.charAt(i)) || text.charAt(i) == '_')) {
                    i++;
                }
                if (i == start) {
                    throw new IllegalArgumentException(call + " has a : without a name. Name the parameter, as in :name.");
                }
                out.add(new Token(list ? Kind.LIST : Kind.PARAM, text.substring(start, i)));
            } else if (c == '.') {
                out.add(new Token(Kind.DOT, "."));
                i++;
            } else if (c == '(') {
                depth++;
                out.add(new Token(Kind.OPEN, "("));
                i++;
            } else if (c == ')') {
                if (--depth < 0) {
                    throw new IllegalArgumentException(call + " closes a bracket it didn't open. Remove the extra ).");
                }
                out.add(new Token(Kind.CLOSE, ")"));
                i++;
            } else if (c == ',') {
                out.add(new Token(Kind.COMMA, ","));
                i++;
            } else if (c == ';' || text.startsWith("--", i) || text.startsWith("/*", i)) {
                throw new IllegalArgumentException(call + " can't hold ; or a comment: it's one expression, with values in"
                    + " parameters.");
            } else if (c == '?' || c == '$') {
                throw new IllegalArgumentException(call + " has a " + c + ". Name each value instead, as in"
                    + " \"user.name = :name\", and pass Map.of(\"name\", name).");
            } else if (c == '"' || c == '`') {
                throw new IllegalArgumentException(call + " quotes a name. Write it as alias.property, such as user.name,"
                    + " without quotes.");
            } else if ("=<>!+-*/%|&^~".indexOf(c) >= 0) {
                int start = i;
                while (i < text.length() && "=<>!|&".indexOf(text.charAt(i)) >= 0 && i - start < 2) {
                    i++;
                }
                if (i == start) {
                    i++;
                }
                out.add(new Token(Kind.SYMBOL, text.substring(start, i)));
            } else {
                throw new IllegalArgumentException(call + " has a " + c + " that isn't SQL an expression takes. Remove it, or"
                    + " pass the value as a parameter.");
            }
        }
        if (depth > 0) {
            throw new IllegalArgumentException(call + " opens a bracket it doesn't close. Add the ).");
        }
        return out;
    }

    /**
     * The tokens as condition parts: SQL text, {@link Condition.Col}s and bound values. A value
     * compared with a property is bound as that property binds it, such as a stored enum's code.
     */
    static List<Object> parts(List<Token> tokens, Scope scope, Map<String, ?> params, String call) {
        List<Object> out = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        Property<?, ?> compared = null;
        boolean between = false;
        Token previous = null;
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            space(text, out, previous, t);
            switch (t.kind()) {
                case WORD -> {
                    String lower = t.text().toLowerCase(Locale.ROOT);
                    boolean dotted = i + 2 < tokens.size() && tokens.get(i + 1).kind() == Kind.DOT
                        && tokens.get(i + 2).kind() == Kind.WORD;
                    if (dotted) {
                        Property<?, ?> p = scope.property(t.text(), tokens.get(i + 2).text(), call);
                        flush(text, out);
                        out.add(p.col());
                        compared = p;
                        i += 2;
                        t = tokens.get(i);
                    } else if (i + 1 < tokens.size() && tokens.get(i + 1).kind() == Kind.OPEN) {
                        text.append(t.text());   // a function, such as lower(...)
                    } else if (KEYWORDS.contains(lower)) {
                        if (lower.equals("between")) {
                            between = true;
                        } else if (lower.equals("and") && between) {
                            between = false;
                        } else if (lower.equals("and") || lower.equals("or")) {
                            compared = null;
                        }
                        text.append(t.text());
                    } else if (scope.bare(t.text()) != null) {
                        Property<?, ?> p = scope.bare(t.text());
                        flush(text, out);
                        out.add(p.col());
                        compared = p;
                    } else if (scope.selected(t.text()) != null) {
                        text.append(scope.selected(t.text()));
                    } else if (scope.aliases().contains(t.text())) {
                        throw new IllegalArgumentException(call + " names " + t.text() + " alone. Name one of its properties,"
                            + " as in " + t.text() + ".id.");
                    } else {
                        throw new IllegalArgumentException(call + ": " + t.text() + " isn't alias.property. Write it with its"
                            + " alias, such as " + scope.aliases().iterator().next() + "." + t.text() + " (aliases: "
                            + String.join(", ", scope.aliases()) + ").");
                    }
                }
                case PARAM -> {
                    if (!params.containsKey(t.text())) {
                        throw new IllegalArgumentException(call + " uses :" + t.text() + ", but it has no value. Pass"
                            + " Map.of(\"" + t.text() + "\", ...) or setParameter(\"" + t.text() + "\", ...).");
                    }
                    Object value = params.get(t.text());
                    if (value instanceof Collection<?>) {
                        throw new IllegalArgumentException(call + " gives :" + t.text() + " a collection. Write :..."
                            + t.text() + " to send one value per item, as in user.id in (:..." + t.text() + ").");
                    }
                    flush(text, out);
                    out.add(Condition.param(bind(compared, value, t.text(), call)));
                }
                case LIST -> {
                    if (!(params.get(t.text()) instanceof Collection<?> values)) {
                        throw new IllegalArgumentException(call + " uses :..." + t.text() + ", which needs a collection. Pass"
                            + " Map.of(\"" + t.text() + "\", List.of(...)).");
                    }
                    if (values.isEmpty()) {
                        throw new IllegalArgumentException(call + " got an empty collection for :..." + t.text() + ", and in ()"
                            + " isn't SQL. Leave the condition out when there are no values.");
                    }
                    flush(text, out);
                    boolean first = true;
                    for (Object value : values) {
                        if (!first) {
                            out.add(", ");
                        }
                        out.add(Condition.param(bind(compared, value, t.text(), call)));
                        first = false;
                    }
                }
                default -> text.append(t.text());
            }
            previous = t;
        }
        flush(text, out);
        return out;
    }

    /** Whether the tokens call an aggregate function, such as {@code count(photo.id)}. */
    static boolean aggregates(List<Token> tokens) {
        for (int i = 0; i + 1 < tokens.size(); i++) {
            if (tokens.get(i).kind() == Kind.WORD && tokens.get(i + 1).kind() == Kind.OPEN
                && AGGREGATES.contains(tokens.get(i).text().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /** {@code alias.name} alone, as {@code orderBy("user.id")} is: the two names, or {@code null}. */
    static String[] path(List<Token> tokens) {
        if (tokens.size() == 3 && tokens.get(0).kind() == Kind.WORD && tokens.get(1).kind() == Kind.DOT
            && tokens.get(2).kind() == Kind.WORD) {
            return new String[] {tokens.get(0).text(), tokens.get(2).text()};
        }
        return null;
    }

    /** {@code " Did you mean name?"} for the candidate closest to {@code name}, or {@code ""} when none is close. */
    static String closest(String name, Iterable<String> candidates, String prefix) {
        String best = null;
        int bestDistance = Integer.MAX_VALUE;
        for (String c : candidates) {
            int d = c.equalsIgnoreCase(name) ? 0 : distance(name.toLowerCase(Locale.ROOT), c.toLowerCase(Locale.ROOT));
            if (d < bestDistance) {
                bestDistance = d;
                best = c;
            }
        }
        return best != null && bestDistance <= Math.max(2, best.length() / 4) ? " Did you mean " + prefix + best + "?" : "";
    }

    private static int distance(String a, String b) {
        int[] previous = new int[b.length() + 1];
        int[] current = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                current[j] = Math.min(Math.min(current[j - 1] + 1, previous[j] + 1), previous[j - 1] + cost);
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[b.length()];
    }

    /** {@code name} if it's a SQL name: a letter or _, then letters, digits and _. */
    static String name(String name, String call) {
        if (name == null || !name.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new IllegalArgumentException(call + " needs a name of letters, digits and _, such as photoCount, not "
                + (name == null ? "null" : "\"" + name + "\"") + ".");
        }
        return name;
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

    /** A space between tokens, as SQL is usually written: none around a dot, inside brackets or before a comma. */
    private static void space(StringBuilder text, List<Object> out, Token previous, Token t) {
        if (previous == null || t.kind() == Kind.CLOSE || t.kind() == Kind.COMMA || t.kind() == Kind.DOT
            || previous.kind() == Kind.OPEN || previous.kind() == Kind.DOT
            || (t.kind() == Kind.OPEN && previous.kind() == Kind.WORD && !KEYWORDS.contains(previous.text()
                .toLowerCase(Locale.ROOT)))
            || (t.kind() == Kind.SYMBOL && t.text().equals("::")) || (previous.kind() == Kind.SYMBOL
                && previous.text().equals("::"))) {
            return;
        }
        text.append(' ');
    }

    private static void flush(StringBuilder text, List<Object> out) {
        if (!text.isEmpty()) {
            out.add(text.toString());
            text.setLength(0);
        }
    }
}
