package dev.blackmarlin.processor;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.TypeMirror;

/**
 * What a component's {@code @Column} says beyond its name (ADR 0083, section 10): rules the build
 * checks against {@code db/schema.json}, what {@code marlin g migration} writes in a draft, and
 * whether the generated INSERT and UPDATE write the column. Nothing here creates a table.
 *
 * @param name       the column name, or null for the component's name in snake_case
 * @param nullable   {@code nullable = true}: the column allows null
 * @param unique     {@code unique = true}: a unique index on this one column
 * @param length     {@code length}, or 0 when not set
 * @param precision  {@code precision}, or 0 when not set
 * @param scale      {@code scale}, or 0 when not set
 * @param definition {@code columnDefinition}, or ""
 * @param insertable whether inserts write the column
 * @param updatable  whether updates write the column
 * @param comment    {@code comment}, or ""
 */
record ColumnRules(String name, boolean nullable, boolean unique, int length, int precision, int scale,
                   String definition, boolean insertable, boolean updatable, String comment) {

    static final String COLUMN = RepositoryGenerator.D + "Column";
    static final ColumnRules NONE = new ColumnRules(null, false, false, 0, 0, 0, "", true, true, "");

    /** The rules on {@code component}, or {@link #NONE} without {@code @Column}. */
    static ColumnRules of(ProcessingEnvironment env, Element component) {
        AnnotationMirror mirror = mirror(component);
        if (mirror == null) {
            return NONE;
        }
        Map<String, Object> v = new java.util.HashMap<>();
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> e
            : env.getElementUtils().getElementValuesWithDefaults(mirror).entrySet()) {
            v.put(e.getKey().getSimpleName().toString(), e.getValue().getValue());
        }
        String value = String.valueOf(v.getOrDefault("value", "")).strip();
        String name = String.valueOf(v.getOrDefault("name", "")).strip();
        return new ColumnRules(!name.isEmpty() ? name : value.isEmpty() ? null : value,
            Boolean.TRUE.equals(v.get("nullable")), Boolean.TRUE.equals(v.get("unique")), number(v.get("length")),
            number(v.get("precision")), number(v.get("scale")), String.valueOf(v.getOrDefault("columnDefinition", "")).strip(),
            !Boolean.FALSE.equals(v.get("insertable")), !Boolean.FALSE.equals(v.get("updatable")),
            String.valueOf(v.getOrDefault("comment", "")).strip());
    }

    private static AnnotationMirror mirror(Element component) {
        for (AnnotationMirror m : component.getAnnotationMirrors()) {
            if (((TypeElement) m.getAnnotationType().asElement()).getQualifiedName().contentEquals(COLUMN)) {
                return m;
            }
        }
        return null;
    }

    private static int number(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }

    /** The column: {@code name}, or the component's name in snake_case. */
    String column(String component) {
        return name != null ? name : RepositoryGenerator.snake(component);
    }

    /** Both {@code insertable} and {@code updatable} false: filled by a default, a trigger or a generated column. */
    boolean readOnly() {
        return !insertable && !updatable;
    }

    /**
     * Checks the attributes make sense for the component; reports through {@code fail} and returns
     * false when they don't.
     */
    static boolean check(ProcessingEnvironment env, Element component, String where, TypeMirror type,
                         BiConsumer<Element, String> fail) {
        AnnotationMirror mirror = mirror(component);
        if (mirror == null) {
            return true;
        }
        Map<String, Object> explicit = new java.util.HashMap<>();
        mirror.getElementValues().forEach((k, val) -> explicit.put(k.getSimpleName().toString(), val.getValue()));
        ColumnRules r = of(env, component);
        String shown = type.toString().replace("java.lang.", "").replace("java.math.", "").replace("dev.blackmarlin.money.", "");
        String erased = env.getTypeUtils().erasure(type).toString();
        boolean text = erased.equals("java.lang.String");
        boolean decimal = erased.equals("java.math.BigDecimal") || erased.equals(MoneyTypes.MONEY);
        if (explicit.containsKey("value") && explicit.containsKey("name")) {
            fail.accept(component, "@Column on " + where + " sets both value and name, which are the same thing. Keep one:"
                + " @Column(name = \"" + r.name() + "\").");
            return false;
        }
        if (explicit.containsKey("name") && r.name() == null || explicit.containsKey("value") && r.name() == null) {
            fail.accept(component, "@Column on " + where + " has an empty name. Name the column, or leave name out to use "
                + RepositoryGenerator.snake(component.getSimpleName().toString()) + ".");
            return false;
        }
        if (explicit.containsKey("length") && !text) {
            fail.accept(component, "@Column(length = " + r.length() + ") on " + where + " goes on a String, but it's " + shown
                + ". Remove length" + (decimal ? ", and use precision and scale for a BigDecimal." : "."));
            return false;
        }
        if ((explicit.containsKey("precision") || explicit.containsKey("scale")) && !decimal) {
            fail.accept(component, "@Column precision and scale on " + where + " go on a BigDecimal or Money, but it's " + shown
                + ". Remove them" + (text ? ", and use length for a String." : "."));
            return false;
        }
        if (explicit.containsKey("length") && r.length() < 1) {
            fail.accept(component, "@Column(length = " + r.length() + ") on " + where + " can't hold any text. Use 1 or more.");
            return false;
        }
        if (explicit.containsKey("scale") && !explicit.containsKey("precision")) {
            fail.accept(component, "@Column(scale = " + r.scale() + ") on " + where + " needs a precision too, the digits in"
                + " all, such as @Column(precision = 19, scale = " + r.scale() + ").");
            return false;
        }
        if (explicit.containsKey("precision") && (r.precision() < 1 || r.precision() > 1000 || r.scale() < 0
            || r.scale() > r.precision())) {
            fail.accept(component, "@Column(precision = " + r.precision() + ", scale = " + r.scale() + ") on " + where
                + " isn't a numeric Postgres can make. Use a precision of 1 to 1000 and a scale from 0 to the precision.");
            return false;
        }
        String code = MoneyTypes.isMoney(type) ? MoneyTypes.inCurrency(component) : null;
        int iso = code == null ? -1 : MoneyTypes.isoScale(code);
        if (explicit.containsKey("precision") && iso > r.scale()) {
            fail.accept(component, "@Column(precision = " + r.precision() + ", scale = " + r.scale() + ") on " + where
                + " drops decimals " + code + " has: it has " + iso + ". Use scale = " + iso + " or more.");
            return false;
        }
        if (r.nullable() && type.getKind().isPrimitive()) {
            fail.accept(component, "@Column(nullable = true) on " + where + " can't hold null: it's a " + type + ". Use "
                + env.getTypeUtils().boxedClass((javax.lang.model.type.PrimitiveType) type).getSimpleName() + ", or remove"
                + " nullable.");
            return false;
        }
        return true;
    }

    /** {@code @Column(precision = 19, scale = 4)}, for messages. */
    String numeric() {
        return "@Column(precision = " + precision + ", scale = " + scale + ")";
    }

    /** The type the definition starts with, as Postgres prints it: {@code numeric(19,4) default 0} → {@code numeric(19,4)}. */
    static String definedType(String definition) {
        String lower = definition.strip().toLowerCase(Locale.ROOT);
        List<String> words = new ArrayList<>();
        int depth = 0;
        StringBuilder word = new StringBuilder();
        for (char c : lower.toCharArray()) {
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            }
            if (Character.isWhitespace(c) && depth == 0) {
                if (!word.isEmpty()) {
                    words.add(word.toString());
                    word.setLength(0);
                }
            } else {
                word.append(c);
            }
        }
        if (!word.isEmpty()) {
            words.add(word.toString());
        }
        List<String> type = new ArrayList<>();
        for (String w : words) {
            if (List.of("default", "not", "null", "check", "references", "unique", "primary", "generated", "collate",
                "constraint").contains(w)) {
                break;
            }
            type.add(w);
        }
        return normalize(String.join(" ", type));
    }

    /** A type as Postgres's format_type prints it, for comparing: aliases spelled out, no spaces after commas. */
    static String normalize(String type) {
        String t = type.strip().toLowerCase(Locale.ROOT).replaceAll("\\s*,\\s*", ",").replaceAll("\\s*\\(\\s*", "(")
            .replaceAll("\\s*\\)", ")").replaceAll("\\s+", " ");
        java.util.regex.Matcher time = java.util.regex.Pattern.compile("(timestamptz|timestamp|timetz|time)(\\(\\d+\\))?").matcher(t);
        if (time.matches()) {
            String mod = time.group(2) == null ? "" : time.group(2);
            return switch (time.group(1)) {
                case "timestamptz" -> "timestamp" + mod + " with time zone";
                case "timestamp" -> "timestamp" + mod + " without time zone";
                case "timetz" -> "time" + mod + " with time zone";
                default -> "time" + mod + " without time zone";
            };
        }
        String base = t.replaceAll("[( \\[].*", "");
        String rest = t.substring(base.length());
        String full = switch (base) {
            case "varchar" -> "character varying";
            case "char", "bpchar" -> "character";
            case "int", "int4" -> "integer";
            case "int8" -> "bigint";
            case "int2" -> "smallint";
            case "bool" -> "boolean";
            case "float8", "float" -> "double precision";
            case "float4" -> "real";
            case "decimal" -> "numeric";
            default -> base;
        };
        return full + rest;
    }
}
