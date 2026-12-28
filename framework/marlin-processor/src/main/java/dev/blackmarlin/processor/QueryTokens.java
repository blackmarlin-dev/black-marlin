package dev.blackmarlin.processor;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Reads the strings of a {@code createQueryBuilder} call, such as {@code "user.name = :name"},
 * into tokens, and walks them: each {@code alias.property} is a column, each {@code :name} a value
 * and each {@code :...names} one per item, and the rest stays SQL. What can't be one expression,
 * such as {@code ;}, a comment or a {@code ?}, fails, so no value can change the SQL.
 *
 * <p>marlin-data reads the strings with it when a query runs, and marlin-processor's build checks
 * with a copy, so both give the same messages. The copy differs only in its package line; a
 * processor test fails when they drift apart. It uses nothing but {@code java.base}.
 */
final class QueryTokens {

    enum Kind { WORD, DOT, PARAM, LIST, STRING, NUMBER, SYMBOL, OPEN, CLOSE, COMMA }

    record Token(Kind kind, String text) {
    }

    /** What a {@link #walk} finds, in order; {@code C} is how the caller holds a column. */
    interface Visitor<C> {
        /** SQL kept as written, spaces included. */
        void text(String sql);

        /** {@code alias.name}: the column, which a value after it is compared with. */
        C column(String alias, String name);

        /**
         * A word that's neither a keyword nor a function: a column, returned; or written with
         * {@link #text}, returning {@code null}; or a mistake, thrown.
         */
        C word(String word);

        /** {@code :name}, or {@code :...name} when {@code list}; {@code compared} is the column before it, or null. */
        void param(String name, boolean list, C compared);
    }

    /** SQL words that pass through: operators, literals and the parts of {@code case}. */
    static final Set<String> KEYWORDS = Set.of("and", "or", "not", "in", "is", "null", "like", "ilike", "between",
        "true", "false", "case", "when", "then", "else", "end", "distinct", "as", "asc", "desc", "any", "all", "some",
        "similar", "to", "escape", "nulls", "first", "last", "interval", "from", "for", "at", "time", "zone", "filter",
        "where", "over", "partition", "by", "order", "within", "group", "unknown", "isnull", "notnull", "collate");

    /** Functions that total rows, so a select with one is grouped. */
    static final Set<String> AGGREGATES = Set.of("count", "sum", "avg", "min", "max", "array_agg", "string_agg",
        "bool_and", "bool_or", "every", "json_agg", "jsonb_agg", "json_object_agg", "jsonb_object_agg");

    private QueryTokens() {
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
     * Walks the tokens in order. A value is compared with the last column before it, which
     * {@code and} and {@code or} reset, except the {@code and} of a {@code between}; a column
     * inside an aggregate, as in {@code count(user.id) > :n}, isn't compared with anything.
     */
    static <C> void walk(List<Token> tokens, Visitor<C> visitor) {
        C compared = null;
        boolean between = false;
        Token previous = null;
        ArrayDeque<Boolean> brackets = new ArrayDeque<>();
        int aggregated = 0;
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (spaced(previous, t)) {
                visitor.text(" ");
            }
            switch (t.kind()) {
                case WORD -> {
                    String lower = t.text().toLowerCase(Locale.ROOT);
                    if (i + 2 < tokens.size() && tokens.get(i + 1).kind() == Kind.DOT
                        && tokens.get(i + 2).kind() == Kind.WORD) {
                        C column = visitor.column(t.text(), tokens.get(i + 2).text());
                        compared = aggregated > 0 ? null : column;
                        i += 2;
                        t = tokens.get(i);
                    } else if (i + 1 < tokens.size() && tokens.get(i + 1).kind() == Kind.OPEN) {
                        visitor.text(t.text());   // a function, such as lower(...)
                    } else if (KEYWORDS.contains(lower)) {
                        if (lower.equals("between")) {
                            between = true;
                        } else if (lower.equals("and") && between) {
                            between = false;
                        } else if (lower.equals("and") || lower.equals("or")) {
                            compared = null;
                        }
                        visitor.text(t.text());
                    } else {
                        C column = visitor.word(t.text());
                        if (column != null) {
                            compared = column;
                        }
                    }
                }
                case PARAM -> visitor.param(t.text(), false, compared);
                case LIST -> visitor.param(t.text(), true, compared);
                case OPEN -> {
                    boolean aggregate = previous != null && previous.kind() == Kind.WORD
                        && AGGREGATES.contains(previous.text().toLowerCase(Locale.ROOT));
                    brackets.push(aggregate);
                    if (aggregate) {
                        aggregated++;
                        compared = null;
                    }
                    visitor.text(t.text());
                }
                case CLOSE -> {
                    if (!brackets.isEmpty() && brackets.pop()) {
                        aggregated--;
                    }
                    visitor.text(t.text());
                }
                default -> visitor.text(t.text());
            }
            previous = t;
        }
    }

    /** A space between tokens, as SQL is usually written: none around a dot, inside brackets or before a comma. */
    private static boolean spaced(Token previous, Token t) {
        return !(previous == null || t.kind() == Kind.CLOSE || t.kind() == Kind.COMMA || t.kind() == Kind.DOT
            || previous.kind() == Kind.OPEN || previous.kind() == Kind.DOT
            || (t.kind() == Kind.OPEN && previous.kind() == Kind.WORD && !KEYWORDS.contains(previous.text()
                .toLowerCase(Locale.ROOT)))
            || (t.kind() == Kind.SYMBOL && t.text().equals("::")) || (previous.kind() == Kind.SYMBOL
                && previous.text().equals("::")));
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

    /** {@code name} if it's a SQL name: a letter or _, then letters, digits and _. */
    static String name(String name, String call) {
        if (name == null || !name.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new IllegalArgumentException(call + " needs a name of letters, digits and _, such as photoCount, not "
                + (name == null ? "null" : "\"" + name + "\"") + ".");
        }
        return name;
    }

    // ------------------------------------------------------------------ messages both sides give

    /** An alias where a property goes. */
    static String alone(String call, String alias) {
        return call + " names " + alias + " alone. Name one of its properties, as in " + alias + ".id.";
    }

    /** A name without its alias. */
    static String unqualified(String call, String word, List<String> aliases) {
        return call + ": " + word + " isn't alias.property. Write it with its alias, such as " + aliases.getFirst() + "."
            + word + " (aliases: " + String.join(", ", aliases) + ").";
    }

    /** {@code x.name} where {@code x} isn't an alias. */
    static String unknownAlias(String call, String name, List<String> aliases) {
        return call + " uses " + name + ", which isn't an alias here (" + String.join(", ", aliases) + ")."
            + (aliases.size() == 1 ? " Join it first, as in leftJoin(\"" + aliases.getFirst() + ".<relation>\", \"" + name
            + "\")." : closest(name, aliases, ""));
    }

    /** {@code alias.name} where the alias's table has no such property; {@code owner} is its entity or path. */
    static String unknownProperty(String call, String alias, String name, String owner, List<String> names) {
        String closest = closest(name, names, alias + ".");
        return call + ": " + alias + "." + name + " isn't a property of " + owner + "."
            + (closest.isEmpty() ? " Its properties: " + String.join(", ", names) + "." : closest);
    }

    /** A join to a relation the entity doesn't have. */
    static String unknownRelation(String call, String entity, String alias, String name, List<String> names) {
        return call + ": " + entity + " has no relation " + name + "."
            + (names.isEmpty() ? " Relations come from foreign keys to or from its table, and it has none."
            : closest(name, names, alias + ".") + " Its relations, from foreign keys: " + String.join(", ", names) + ".");
    }

    /** A {@code :name} no value is given for. */
    static String missing(String call, String name) {
        return call + " uses :" + name + ", but it has no value. Pass Map.of(\"" + name + "\", ...) or setParameter(\"" + name
            + "\", ...).";
    }

    /** A collection given for {@code :name}. */
    static String collection(String call, String name) {
        return call + " gives :" + name + " a collection. Write :..." + name + " to send one value per item, as in user.id"
            + " in (:..." + name + ").";
    }

    /** Something else given for {@code :...name}. */
    static String needsCollection(String call, String name) {
        return call + " uses :..." + name + ", which needs a collection. Pass Map.of(\"" + name + "\", List.of(...)).";
    }

    /** {@code getMany()} after an {@code ...AndSelect}. */
    static String nowhereToLoad(String join, String path, String method, String entity, String component, boolean left) {
        return join + " loads " + path + ", but " + method + " returns " + entity + ", which has nowhere to put them. Name a"
            + " record: getMany(" + entity + "With" + Character.toUpperCase(component.charAt(0)) + component.substring(1)
            + ".class), with a component named " + component + "; or use " + (left ? "leftJoin" : "innerJoin") + " to"
            + " filter without loading.";
    }

    /** Whole rows asked for after a select of values. */
    static String picksValues(String method, String entity, String selection) {
        return method + " returns whole " + entity + " rows, but " + selection + " picks values. Read them with"
            + " getRawMany(), or getMany(Record.class) with a record of them.";
    }

    /** Rows asked for after {@code groupBy} or {@code having}. */
    static String grouped(String method) {
        return method + " reads rows, but groupBy(...) and having(...) make groups. Read the groups with getRawMany(), or"
            + " getMany(Record.class) with a record of the selected values.";
    }

    /** A {@code getMany()}-style order that isn't {@code alias.property}. */
    static String orderWhole(String call) {
        return call + " orders whole rows, which order by alias.property. Order by an expression with getRawMany(), or"
            + " getMany(Record.class) and the values selected.";
    }

    /** A selected expression without a name. */
    static String needsName(String call, String text) {
        return call + " needs a name for its value: addSelect(\"" + text + "\", \"total\").";
    }

    /** A selected property in a grouped select that isn't grouped. */
    static String ungrouped(String call, String path) {
        return call + " reads " + path + ", which isn't grouped or aggregated. Add addGroupBy(\"" + path + "\"), or"
            + " aggregate it, as in MAX(" + path + ").";
    }

    /** A record component no selected value is named after. */
    static String noValueFor(String shape, String component, String alias) {
        return shape + "." + component + " has no selected value. Add addSelect(\"" + alias + "." + component + "\"), or"
            + " name a value after it: addSelect(\"...\", \"" + component + "\").";
    }

    /** A selected value that isn't a component of the record read into. */
    static String notAComponent(String call, String shape, List<String> components) {
        return call + " isn't a component of " + shape + ". Remove it, or name it after one of "
            + String.join(", ", components) + ".";
    }

    /** {@code getCount()} or {@code getExists()} with a lock. */
    static String unlocked(String method, String lockCall) {
        return method + " can't lock rows: Postgres locks the rows a select returns. Remove " + lockCall + ", or lock the"
            + " rows with getMany() first.";
    }

    /** The clause of {@code setLock(mode)}, such as {@code for update}; throws for one Postgres hasn't. */
    static String lockClause(String mode, String call) {
        return switch (mode == null ? "" : mode) {
            case "pessimistic_read" -> "for share";
            case "pessimistic_write", "pessimistic_partial_write", "pessimistic_write_or_fail" -> "for update";
            case "for_no_key_update" -> "for no key update";
            case "for_key_share" -> "for key share";
            case "optimistic" -> throw new IllegalArgumentException(call + ": marlin-data checks a @Version on every"
                + " update(entity) and answers 409 when the row changed. Remove setLock, or lock the rows with"
                + " \"pessimistic_write\".");
            case "dirty_read" -> throw new IllegalArgumentException(call + ": Postgres never reads uncommitted rows."
                + " Remove setLock.");
            default -> throw new IllegalArgumentException(call + " isn't a lock. Use \"pessimistic_write\","
                + " \"pessimistic_read\", \"for_no_key_update\" or \"for_key_share\".");
        };
    }

    /** The clause of {@code setOnLocked(behaviour)}, such as {@code skip locked}. */
    static String onLocked(String behaviour, String call) {
        return switch (behaviour == null ? "" : behaviour) {
            case "skip_locked" -> " skip locked";
            case "nowait" -> " nowait";
            default -> throw new IllegalArgumentException(call + " takes \"skip_locked\" or \"nowait\".");
        };
    }

    /** Whether {@code order} is {@code "DESC"}; throws unless it's that or {@code "ASC"}, in any case. */
    static boolean descending(String order, String call) {
        String direction = order == null ? "" : order.toUpperCase(Locale.ROOT);
        if (!direction.equals("ASC") && !direction.equals("DESC")) {
            throw new IllegalArgumentException(call + " takes \"ASC\" or \"DESC\".");
        }
        return direction.equals("DESC");
    }

    /** A join path's mistakes: {@code null} when {@code path} is {@code alias.relation} from the root. */
    static String joinPath(String call, String path, String root, List<String> joined, String example) {
        int dot = path == null ? -1 : path.indexOf('.');
        if (dot < 0) {
            return call + " needs a path, alias.relation, such as \"" + root + "." + example + "\".";
        }
        String from = path.substring(0, dot);
        if (from.equals(root)) {
            return null;
        }
        return call + (joined.contains(from) ? " joins from " + from + ", a joined table. Joins start from " + root
            + "; write a query that goes further with @Query." : ": " + from + " isn't an alias here. Start the path from "
            + root + ", as in \"" + root + "." + path.substring(dot + 1) + "\".");
    }

    /** An alias given twice. */
    static String aliasTwice(String call, String alias) {
        return call + " uses the alias " + alias + " twice. Give each join its own.";
    }

    /** A relation joined twice. */
    static String relationTwice(String call, String path, String alias) {
        return call + " joins " + path + " again, as " + alias + ". Join it once.";
    }

    /** {@code update(Other.class)} or {@code from(Other.class)} on this entity's builder. */
    static String otherEntity(String method, String given, String entity) {
        return method + "(" + given + ".class) on " + entity + "'s query builder. Start from " + given + "'s repository.";
    }

    /** {@code withDeleted()} on an entity without {@code @DeletedAt}. */
    static String nothingDeleted(String entity) {
        return entity + " has no @DeletedAt component, so there are no deleted rows to include. Remove withDeleted().";
    }

    /** {@code softDelete()} or {@code restore()} on an entity without {@code @DeletedAt}. */
    static String notSoft(String method, String entity) {
        return method + ": " + entity + " has no @DeletedAt component, so no row is marked deleted. Use delete(), or add an"
            + " Instant component with @DeletedAt.";
    }

    /** A write without {@code where}; {@code method} is {@code update()}, {@code delete()} and so on. */
    static String unconditional(String method, String entity) {
        return method + " without where(...) would " + switch (method) {
            case "update()" -> "change every " + entity + ". Add a condition; to change every row, use the repository's"
                + " update()...all().";
            case "delete()" -> "delete every " + entity + ". Add a condition; to empty the table, write the SQL with Db.";
            case "softDelete()" -> "mark every " + entity + " deleted. Add a condition.";
            default -> "restore every deleted " + entity + ". Add a condition.";
        };
    }

    /** An update with no {@code set}. */
    static String setsNothing(String example) {
        return "update() sets nothing. Add set(Map.of(\"" + example + "\", ...)).";
    }

    /** A {@code set} key that isn't a property. */
    static String unknownSet(String call, String entity, String name, List<String> names) {
        String closest = closest(name, names, "");
        return call + ": " + entity + " has no property " + name + "."
            + (closest.isEmpty() ? " Its properties: " + String.join(", ", names) + "." : closest);
    }

    /** An update or delete from a builder with joins. */
    static String writeWithJoins(String method, String entity, String join, String root) {
        return method + " changes " + entity + "'s own rows, but this builder joins " + join + ". Start from"
            + " createQueryBuilder(\"" + root + "\") without joins, or use the typed update().join(...).";
    }

    /** A lock on grouped or distinct values. */
    static String lockGrouped(String lockCall) {
        return lockCall + " can't lock grouped or distinct values: Postgres locks rows one by one. Remove it, or lock the"
            + " rows with getMany().";
    }

    /** {@code getMany(Record.class)} without a select, when a component isn't a column. */
    static String notColumns(String shape, String entity, String component) {
        return shape + "'s components aren't all columns of " + entity + ". Select each by its name, as in"
            + " addSelect(\"COUNT(photo.id)\", \"" + component + "\").";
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
}
