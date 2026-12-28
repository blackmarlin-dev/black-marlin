package dev.blackmarlin.processor;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.PatternSyntaxException;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Types;

/**
 * Compile-time validation: reads the constraint annotations in {@code dev.blackmarlin.validation},
 * checks each fits its field's type, generates a readable {@code <Record>_Validator} per request
 * record, and describes constraints as JSON Schema keywords for OpenAPI.
 */
final class Validation {

    static final String PACKAGE = "dev.blackmarlin.validation.";
    /** marlin-money's constraints and type (ADR 0083), recognised by name when the module is used. */
    static final String MONEY_PACKAGE = "dev.blackmarlin.money.";
    static final String MONEY = MONEY_PACKAGE + "Money";
    private static final String MONEY_CHECK = MONEY_PACKAGE + "MoneyCheck";
    private static final Set<String> MONEY_KINDS = Set.of("MinMoney", "MaxMoney", "Currencies", "InCurrency");
    private static final String CHECK = "dev.blackmarlin.core.validation.Check";
    private static final String VIOLATIONS = "dev.blackmarlin.core.validation.Violations";
    private static final List<String> ORDER = List.of(
        "NotNull", "NotBlank", "NotEmpty", "Size", "Min", "Max", "Positive", "PositiveOrZero", "Email", "Pattern",
        "MaxSize", "ContentType", "InCurrency", "Currencies", "MinMoney", "MaxMoney");
    private static final Set<String> REQUIRING = Set.of("NotNull", "NotBlank", "NotEmpty");

    /** Reports a build error on an element. */
    interface Reporter {
        void error(Element element, String message);
    }

    /** Receives a regular expression and returns the name of a static Pattern constant for it. */
    interface Patterns {
        String constant(String hint, String regexp);
    }

    record Constraint(String kind, Map<String, Object> values) {
        String message() {
            return (String) values.getOrDefault("message", "");
        }

        long number(String key) {
            return ((Number) values.get(key)).longValue();
        }

        String text(String key) {
            return (String) values.get(key);
        }

        /** A {@code String[]} member, which the annotation API gives as a list of values. */
        List<String> texts(String key) {
            Object v = values.get(key);
            List<String> out = new ArrayList<>();
            if (v instanceof List<?> list) {
                for (Object item : list) {
                    out.add(String.valueOf(item instanceof javax.lang.model.element.AnnotationValue a ? a.getValue() : item));
                }
            }
            return out;
        }

        String display() {
            return switch (kind) {
                case "Size" -> {
                    List<String> parts = new ArrayList<>();
                    if (number("min") != 0) {
                        parts.add("min = " + number("min"));
                    }
                    if (number("max") != Integer.MAX_VALUE) {
                        parts.add("max = " + number("max"));
                    }
                    yield "@Size(" + String.join(", ", parts) + ")";
                }
                case "Min", "Max" -> "@" + kind + "(" + number("value") + ")";
                case "Pattern" -> "@Pattern(" + MarlinProcessor.q(text("regexp")) + ")";
                case "MaxSize", "MinMoney", "MaxMoney", "InCurrency" -> "@" + kind + "(" + MarlinProcessor.q(text("value")) + ")";
                case "ContentType", "Currencies" -> {
                    String types = String.join(", ", texts("value").stream().map(MarlinProcessor::q).toList());
                    yield "@" + kind + "(" + (texts("value").size() == 1 ? types : "{" + types + "}") + ")";
                }
                default -> "@" + kind;
            };
        }
    }

    private enum Shape { STRING, COLLECTION, MAP, ARRAY, NUMBER, MONEY, OTHER }

    private final ProcessingEnvironment env;
    private final Map<String, Boolean> needs = new HashMap<>();
    private final Set<String> generated = new HashSet<>();

    Validation(ProcessingEnvironment env) {
        this.env = env;
    }

    // ------------------------------------------------------------------ reading constraints

    List<Constraint> constraints(Element element) {
        List<Constraint> out = new ArrayList<>();
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            String name = ((TypeElement) mirror.getAnnotationType().asElement()).getQualifiedName().toString();
            String kind = name.substring(name.lastIndexOf('.') + 1);
            boolean known = name.startsWith(MONEY_PACKAGE) ? MONEY_KINDS.contains(kind) : name.equals(PACKAGE + kind) && ORDER.contains(kind);
            if (!known) {
                continue;
            }
            Map<String, Object> values = new LinkedHashMap<>();
            for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> e
                : env.getElementUtils().getElementValuesWithDefaults(mirror).entrySet()) {
                values.put(e.getKey().getSimpleName().toString(), e.getValue().getValue());
            }
            out.add(new Constraint(kind, values));
        }
        out.sort((a, b) -> Integer.compare(ORDER.indexOf(a.kind()), ORDER.indexOf(b.kind())));
        return out;
    }

    static boolean requires(List<Constraint> constraints) {
        return constraints.stream().anyMatch(c -> REQUIRING.contains(c.kind()));
    }

    // ------------------------------------------------------------------ compile-time checks

    /** Checks each constraint fits {@code type}; reports errors naming the fix. */
    boolean check(Element on, String field, TypeMirror type, List<Constraint> constraints, Reporter reporter) {
        boolean ok = true;
        TypeMirror target = unwrapOptional(type);
        Shape shape = shape(target);
        String typeName = display(type);
        Long min = null;
        Long max = null;
        for (Constraint c : constraints) {
            String problem = switch (c.kind()) {
                case "NotNull" -> type.getKind().isPrimitive()
                    ? "@NotNull on " + field + " never fails: a missing " + typeName + " becomes " + zero(type)
                        + ". Use " + boxed(type) + " to require a value, or remove @NotNull."
                    : null;
                case "NotBlank", "Email", "Pattern" -> shape == Shape.STRING ? null
                    : "@" + c.kind() + " goes on a String, but " + field + " is " + typeName + "."
                        + (c.kind().equals("NotBlank") ? " Use @NotNull or @NotEmpty instead, or change the type." : " Change the type or remove @" + c.kind() + ".");
                case "NotEmpty", "Size" -> shape == Shape.STRING || shape == Shape.COLLECTION || shape == Shape.MAP || shape == Shape.ARRAY
                    ? null
                    : "@" + c.kind() + " goes on a String, collection, map or array, but " + field + " is " + typeName
                        + "." + (shape == Shape.NUMBER ? " For numbers use @Min and @Max." : " Remove it or change the type.");
                case "MaxSize", "ContentType" -> isUploads(type) ? null
                    : "@" + c.kind() + " goes on an Upload or a List<Upload> in a @Form record, but " + field + " is "
                        + typeName + "." + (c.kind().equals("MaxSize") ? " For text length use @Size." : " Remove it or change the type.");
                case "Positive", "PositiveOrZero" -> shape == Shape.NUMBER || shape == Shape.MONEY ? null
                    : "@" + c.kind() + " goes on a number or Money, but " + field + " is " + typeName + "."
                        + (shape == Shape.STRING ? " For text length use @Size." : " Remove it or change the type.");
                case "Min", "Max" -> shape == Shape.NUMBER ? null
                    : "@" + c.kind() + " goes on a number, but " + field + " is " + typeName + "."
                        + (shape == Shape.STRING ? " For text length use @Size."
                            : shape == Shape.MONEY ? " For an amount use @" + c.kind() + "Money(\"0.01\")."
                            : " Remove it or change the type.");
                case "MinMoney", "MaxMoney", "Currencies", "InCurrency" -> shape == Shape.MONEY ? null
                    : "@" + c.kind() + " goes on a Money field, but " + field + " is " + typeName + "."
                        + (shape == Shape.NUMBER && c.kind().endsWith("Money") ? " For a number use @" + c.kind().replace("Money", "") + "."
                            : " Remove it, or make the field dev.blackmarlin.money.Money.");
                default -> null;
            };
            if (problem == null && c.kind().equals("Size")) {
                long lo = c.number("min");
                long hi = c.number("max");
                if (lo < 0) {
                    problem = "@Size(min = " + lo + ") on " + field + " is negative. Use 0 or more.";
                } else if (hi < lo) {
                    problem = c.display() + " on " + field + " can never pass. Make max at least min.";
                }
            }
            if (problem == null && c.kind().equals("Pattern")) {
                try {
                    java.util.regex.Pattern.compile(c.text("regexp"));
                } catch (PatternSyntaxException e) {
                    problem = "@Pattern on " + field + " isn't a valid regular expression: " + e.getDescription()
                        + " near index " + e.getIndex() + ". Fix the expression.";
                }
            }
            if (problem == null && c.kind().equals("MaxSize") && Forms.parseSize(c.text("value")) < 0) {
                problem = "@MaxSize(" + MarlinProcessor.q(c.text("value")) + ") on " + field + " isn't a size. Write it like 512KB, 5MB or 2GB.";
            }
            if (problem == null && c.kind().equals("ContentType")) {
                List<String> accepted = c.texts("value");
                if (accepted.isEmpty()) {
                    problem = "@ContentType on " + field + " accepts nothing. List the types, such as @ContentType(\"image/*\").";
                }
                for (String pattern : accepted) {
                    if (problem == null && !pattern.matches("\\*/\\*|[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*/([A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*|\\*)")) {
                        problem = "@ContentType(" + MarlinProcessor.q(pattern) + ") on " + field
                            + " isn't a content type. Write it like image/png or image/*.";
                    }
                }
            }
            if (problem == null && (c.kind().equals("MinMoney") || c.kind().equals("MaxMoney")) && amount(c.text("value")) == null) {
                problem = c.display() + " on " + field + " isn't an amount. Write it with digits and a point, such as \"0.01\".";
            }
            if (problem == null && (c.kind().equals("Currencies") || c.kind().equals("InCurrency"))) {
                List<String> codes = c.kind().equals("InCurrency") ? List.of(c.text("value")) : c.texts("value");
                if (codes.isEmpty()) {
                    problem = "@Currencies on " + field + " accepts nothing. List the codes, such as @Currencies({\"NGN\", \"USD\"}).";
                }
                for (String code : codes) {
                    if (problem == null && !code.matches("[A-Z][A-Z0-9]{1,11}")) {
                        problem = c.display() + " on " + field + ": " + MarlinProcessor.q(code)
                            + " isn't a currency code. Write it in capitals, such as \"NGN\".";
                    }
                }
            }
            if (c.kind().equals("Min")) {
                min = c.number("value");
            }
            if (c.kind().equals("Max")) {
                max = c.number("value");
            }
            if (problem != null) {
                reporter.error(on, problem);
                ok = false;
            }
        }
        if (min != null && max != null && min > max) {
            reporter.error(on, "@Min(" + min + ") and @Max(" + max + ") on " + field + " can never both pass. Make @Max at least @Min.");
            ok = false;
        }
        if (ok) {
            ok = checkMoney(on, field, constraints, reporter);
        }
        return ok;
    }

    /** Money constraints that can't all pass together. */
    private static boolean checkMoney(Element on, String field, List<Constraint> constraints, Reporter reporter) {
        Constraint low = find(constraints, "MinMoney");
        Constraint high = find(constraints, "MaxMoney");
        if (low != null && high != null && amount(low.text("value")).compareTo(amount(high.text("value"))) > 0) {
            reporter.error(on, low.display() + " and " + high.display() + " on " + field
                + " can never both pass. Make @MaxMoney at least @MinMoney.");
            return false;
        }
        Constraint in = find(constraints, "InCurrency");
        Constraint listed = find(constraints, "Currencies");
        if (in != null && listed != null && !listed.texts("value").contains(in.text("value"))) {
            reporter.error(on, in.display() + " and " + listed.display() + " on " + field + " can never both pass. Add "
                + in.text("value") + " to @Currencies, or remove one of them.");
            return false;
        }
        return true;
    }

    private static Constraint find(List<Constraint> constraints, String kind) {
        return constraints.stream().filter(c -> c.kind().equals(kind)).findFirst().orElse(null);
    }

    private static java.math.BigDecimal amount(String text) {
        try {
            return new java.math.BigDecimal(text.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ generated checks

    /**
     * One {@code Check.x(...)} statement per constraint; {@code MoneyCheck.x(...)} for a Money field.
     * {@code @InCurrency} has none: reading the JSON enforces it.
     */
    List<String> calls(String check, String out, String field, String value, TypeMirror type, List<Constraint> constraints,
                       Patterns patterns, String hint) {
        List<String> lines = new ArrayList<>();
        boolean money = shape(unwrapOptional(type)) == Shape.MONEY;
        for (Constraint c : constraints) {
            if (c.kind().equals("InCurrency")) {
                continue;
            }
            String message = MarlinProcessor.q(c.message());
            String owner = money && !c.kind().equals("NotNull") ? MONEY_CHECK : check;
            String head = owner + "." + method(c.kind()) + "(" + out + ", " + field + ", " + value;
            lines.add(switch (c.kind()) {
                case "Size" -> head + ", " + c.number("min") + ", " + sizeMax(c.number("max")) + ", " + message + ");";
                case "Min", "Max" -> head + ", " + c.number("value") + "L, " + message + ");";
                case "Pattern" -> head + ", " + patterns.constant(hint, c.text("regexp")) + ", " + message + ");";
                case "MaxSize" -> head + ", " + Forms.parseSize(c.text("value")) + "L, " + MarlinProcessor.q(c.text("value").strip())
                    + ", " + message + ");";
                case "ContentType", "Currencies" -> head + ", new String[] {"
                    + String.join(", ", c.texts("value").stream().map(MarlinProcessor::q).toList()) + "}, " + message + ");";
                case "MinMoney", "MaxMoney" -> head + ", " + MarlinProcessor.q(c.text("value").strip()) + ", " + message + ");";
                default -> head + ", " + message + ");";
            });
        }
        return lines;
    }

    private static String sizeMax(long max) {
        return max == Integer.MAX_VALUE ? "Integer.MAX_VALUE" : String.valueOf(max);
    }

    private static String method(String kind) {
        return Character.toLowerCase(kind.charAt(0)) + kind.substring(1);
    }

    // ------------------------------------------------------------------ JSON Schema for OpenAPI

    /** JSON Schema keywords for the constraints, as a JSON object, or {@code null} if there are none. */
    String schemaJson(TypeMirror type, List<Constraint> constraints) {
        Shape shape = shape(unwrapOptional(type));
        if (shape == Shape.MONEY) {
            return moneySchemaJson(constraints);
        }
        boolean items = shape == Shape.COLLECTION || shape == Shape.ARRAY;
        Map<String, String> keywords = new LinkedHashMap<>();
        for (Constraint c : constraints) {
            switch (c.kind()) {
                case "NotBlank" -> keywords.put("minLength", "1");
                case "NotEmpty" -> keywords.put(items ? "minItems" : shape == Shape.MAP ? "minProperties" : "minLength", "1");
                case "Size" -> {
                    String prefix = items ? "Items" : shape == Shape.MAP ? "Properties" : "Length";
                    if (c.number("min") > 0) {
                        keywords.put("min" + prefix, String.valueOf(c.number("min")));
                    }
                    if (c.number("max") != Integer.MAX_VALUE) {
                        keywords.put("max" + prefix, String.valueOf(c.number("max")));
                    }
                }
                case "Min" -> keywords.put("minimum", String.valueOf(c.number("value")));
                case "Max" -> keywords.put("maximum", String.valueOf(c.number("value")));
                case "Positive" -> keywords.put("exclusiveMinimum", "0");
                case "PositiveOrZero" -> keywords.put("minimum", "0");
                case "Email" -> keywords.put("format", "\"email\"");
                case "Pattern" -> keywords.put("pattern", MarlinProcessor.q(c.text("regexp")));
                default -> {
                }
            }
        }
        if (keywords.isEmpty()) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        keywords.forEach((k, v) -> parts.add(MarlinProcessor.q(k) + ":" + v));
        return "{" + String.join(",", parts) + "}";
    }

    /**
     * A Money field's currency rules, for OpenAPI: {@code {"x-marlin-currencies":["NGN"],"x-marlin-in-currency":"NGN"}}.
     * Number keywords don't apply to the object.
     */
    private static String moneySchemaJson(List<Constraint> constraints) {
        Constraint in = find(constraints, "InCurrency");
        Constraint listed = find(constraints, "Currencies");
        List<String> codes = in != null ? List.of(in.text("value")) : listed != null ? listed.texts("value") : List.of();
        if (codes.isEmpty()) {
            return null;
        }
        return "{\"x-marlin-currencies\":[" + String.join(",", codes.stream().map(MarlinProcessor::q).toList()) + "]"
            + (in == null ? "" : ",\"x-marlin-in-currency\":" + MarlinProcessor.q(in.text("value"))) + "}";
    }

    // ------------------------------------------------------------------ checks for generated clients

    /**
     * The constraints as written, for clients that check values the way the generated validator
     * does, with its messages: {@code [{"check":"Size","max":254},{"check":"Email","message":"..."}]}.
     * Null when there are none. Upload checks (MaxSize, ContentType) stay on the server.
     */
    String checksJson(List<Constraint> constraints) {
        List<String> out = new ArrayList<>();
        for (Constraint c : constraints) {
            List<String> parts = new ArrayList<>();
            parts.add("\"check\":" + MarlinProcessor.q(c.kind()));
            switch (c.kind()) {
                case "NotNull", "NotBlank", "NotEmpty", "Email", "Positive", "PositiveOrZero" -> {
                }
                case "Size" -> {
                    if (c.number("min") > 0) {
                        parts.add("\"min\":" + c.number("min"));
                    }
                    if (c.number("max") != Integer.MAX_VALUE) {
                        parts.add("\"max\":" + c.number("max"));
                    }
                }
                case "Min", "Max" -> parts.add("\"value\":" + c.number("value"));
                case "Pattern" -> parts.add("\"regexp\":" + MarlinProcessor.q(c.text("regexp")));
                default -> {
                    continue;
                }
            }
            if (!c.message().isEmpty()) {
                parts.add("\"message\":" + MarlinProcessor.q(c.message()));
            }
            out.add("{" + String.join(",", parts) + "}");
        }
        return out.isEmpty() ? null : "[" + String.join(",", out) + "]";
    }

    // ------------------------------------------------------------------ which types need a validator

    /** The record a value of {@code type} holds: itself, or inside Optional, a collection or an array. */
    TypeElement heldRecord(TypeMirror type) {
        TypeMirror t = unwrapOptional(type);
        if (t instanceof ArrayType array) {
            t = array.getComponentType();
        } else if (shape(t) == Shape.COLLECTION && t instanceof DeclaredType declared && declared.getTypeArguments().size() == 1) {
            t = declared.getTypeArguments().getFirst();
        }
        if (t instanceof DeclaredType declared && declared.asElement().getKind() == ElementKind.RECORD) {
            return (TypeElement) declared.asElement();
        }
        return null;
    }

    /** Whether the record, or any record reachable from its components, has constraints. */
    boolean needsValidator(TypeElement record) {
        String name = record.getQualifiedName().toString();
        Boolean known = needs.get(name);
        if (known != null) {
            return known;
        }
        boolean result = reachesConstraint(record, new HashSet<>());
        needs.put(name, result);
        return result;
    }

    private boolean reachesConstraint(TypeElement record, Set<String> seen) {
        if (!seen.add(record.getQualifiedName().toString())) {
            return false;
        }
        for (RecordComponentElement component : record.getRecordComponents()) {
            if (!constraints(component).isEmpty()) {
                return true;
            }
            TypeElement held = heldRecord(component.asType());
            if (held != null && reachesConstraint(held, seen)) {
                return true;
            }
        }
        return false;
    }

    /** {@code com.acme.Order.Line} → {@code com.acme.Order_Line_Validator}. */
    String validatorName(TypeElement record) {
        String pkg = env.getElementUtils().getPackageOf(record).getQualifiedName().toString();
        String qualified = record.getQualifiedName().toString();
        String local = pkg.isEmpty() ? qualified : qualified.substring(pkg.length() + 1);
        return (pkg.isEmpty() ? "" : pkg + ".") + local.replace('.', '_') + "_Validator";
    }

    /**
     * Generates the validator for {@code record} and every record it holds, unless one already
     * exists (in this build or on the classpath). Returns false if a constraint doesn't fit.
     */
    boolean ensureValidator(TypeElement record, Element origin, Reporter reporter) {
        String name = validatorName(record);
        if (generated.contains(name)) {
            return true;
        }
        generated.add(name);
        if (env.getElementUtils().getTypeElement(name) != null) {
            return true;
        }
        boolean ok = true;
        Map<RecordComponentElement, List<Constraint>> all = new LinkedHashMap<>();
        Set<String> roots = new HashSet<>(List.of("java", "javax", "dev"));
        addRoot(roots, record);
        for (RecordComponentElement component : record.getRecordComponents()) {
            List<Constraint> cs = constraints(component);
            String field = record.getSimpleName() + "." + component.getSimpleName();
            if (!check(component, field, component.asType(), cs, reporter)) {
                ok = false;
            }
            all.put(component, cs);
            TypeElement held = heldRecord(component.asType());
            if (held != null && needsValidator(held)) {
                addRoot(roots, held);
                ok &= ensureValidator(held, origin, reporter);
            }
        }
        if (!ok) {
            return false;
        }
        write(record, name, all, roots);
        return true;
    }

    private void write(TypeElement record, String name, Map<RecordComponentElement, List<Constraint>> all, Set<String> roots) {
        String pkg = env.getElementUtils().getPackageOf(record).getQualifiedName().toString();
        String simple = MarlinProcessor.simple(name);
        String type = record.getQualifiedName().toString();
        String value = free("value", "target", roots);
        String path = free("path", "prefix", roots);
        String out = free("out", "violations", roots);
        String item = free("item", "element", roots);
        String index = free("i", "index", roots);

        Map<String, String> patternFields = new LinkedHashMap<>();
        List<String> body = new ArrayList<>();
        for (Map.Entry<RecordComponentElement, List<Constraint>> e : all.entrySet()) {
            RecordComponentElement component = e.getKey();
            String field = component.getSimpleName().toString();
            String accessor = value + "." + field + "()";
            String fieldPath = "Violations.at(" + path + ", " + MarlinProcessor.q(field) + ")";
            List<Constraint> cs = e.getValue();
            TypeElement held = heldRecord(component.asType());
            boolean cascade = held != null && needsValidator(held);
            if (cs.isEmpty() && !cascade) {
                continue;
            }
            List<String> notes = new ArrayList<>();
            cs.forEach(c -> notes.add(c.display()));
            TypeMirror held0 = unwrapOptional(component.asType());
            String each = held0 instanceof ArrayType || shape(held0) == Shape.COLLECTION ? "each " : "";
            String summary = String.join(" ", notes);
            if (cascade) {
                summary += (summary.isEmpty() ? "" : "; ") + each + held.getSimpleName() + " checked";
            }
            body.add("        // " + field + ": " + summary);
            Patterns patterns = (hint, regexp) -> {
                String constant = constantName(hint, patternFields.keySet());
                patternFields.put(constant, regexp);
                return constant;
            };
            for (String call : calls("Check", out, fieldPath, accessor, component.asType(), cs, patterns, field)) {
                body.add("        " + call);
            }
            if (cascade) {
                String nested = validatorName(held);
                TypeMirror t = unwrapOptional(component.asType());
                boolean optional = !env.getTypeUtils().isSameType(t, component.asType());
                if (t instanceof ArrayType || shape(t) == Shape.COLLECTION) {
                    body.add("        if (" + accessor + " != null) {");
                    body.add("            int " + index + " = 0;");
                    body.add("            for (var " + item + " : " + accessor + ") {");
                    body.add("                " + nested + ".validate(" + item + ", Violations.at(" + fieldPath + ", " + index + "++), " + out + ");");
                    body.add("            }");
                    body.add("        }");
                } else if (optional) {
                    body.add("        if (" + accessor + " != null) {");
                    body.add("            " + accessor + ".ifPresent(" + item + " -> " + nested + ".validate(" + item + ", " + fieldPath + ", " + out + "));");
                    body.add("        }");
                } else {
                    body.add("        " + nested + ".validate(" + accessor + ", " + fieldPath + ", " + out + ");");
                }
            }
        }

        StringBuilder s = new StringBuilder();
        if (!pkg.isEmpty()) {
            s.append("package ").append(pkg).append(";\n\n");
        }
        s.append("import ").append(CHECK).append(";\n");
        s.append("import ").append(VIOLATIONS).append(";\n");
        s.append("import javax.annotation.processing.Generated;\n\n");
        s.append("/**\n");
        s.append(" * Checks {@link ").append(type).append("} against its constraint annotations, generated by Black Marlin.\n");
        s.append(" * Don't edit this file: change the annotations and rebuild.\n");
        s.append(" */\n");
        s.append("@Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\n");
        s.append("public final class ").append(simple).append(" {\n\n");
        patternFields.forEach((constant, regexp) -> s.append("    private static final java.util.regex.Pattern ").append(constant)
            .append(" = java.util.regex.Pattern.compile(").append(MarlinProcessor.q(regexp)).append(");\n"));
        if (!patternFields.isEmpty()) {
            s.append("\n");
        }
        s.append("    private ").append(simple).append("() {\n    }\n\n");
        s.append("    /** Validates {@code ").append(value).append("} and throws a 400 ValidationException listing every invalid field. */\n");
        s.append("    public static ").append(type).append(" checked(").append(type).append(" ").append(value).append(") {\n");
        s.append("        Violations ").append(out).append(" = new Violations();\n");
        s.append("        validate(").append(value).append(", \"\", ").append(out).append(");\n");
        s.append("        ").append(out).append(".throwIfAny();\n");
        s.append("        return ").append(value).append(";\n");
        s.append("    }\n\n");
        s.append("    /** Adds a violation to {@code ").append(out).append("} for each invalid field, with paths under {@code ").append(path).append("}. */\n");
        s.append("    public static void validate(").append(type).append(" ").append(value).append(", String ").append(path)
            .append(", Violations ").append(out).append(") {\n");
        s.append("        if (").append(value).append(" == null) {\n            return;\n        }\n");
        for (String line : body) {
            s.append(line).append("\n");
        }
        s.append("    }\n}\n");

        try {
            var file = env.getFiler().createSourceFile(name, record);
            try (Writer writer = file.openWriter()) {
                writer.write(s.toString());
            }
        } catch (IOException e) {
            env.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR, "Cannot write " + name + ": " + e.getMessage(), record);
        }
    }

    static String constantName(String hint, Set<String> taken) {
        return constantName(hint, "_PATTERN", taken);
    }

    /** {@code lineItems} + {@code _PATTERN} → {@code LINE_ITEMS_PATTERN}, unique among {@code taken}. */
    static String constantName(String hint, String suffix, Set<String> taken) {
        String base = hint.replaceAll("([a-z0-9])([A-Z])", "$1_$2").replaceAll("[^A-Za-z0-9]", "_").toUpperCase() + suffix;
        String candidate = base;
        int i = 2;
        while (taken.contains(candidate)) {
            candidate = base + "_" + i++;
        }
        return candidate;
    }

    // ------------------------------------------------------------------ type helpers

    private void addRoot(Set<String> roots, TypeElement type) {
        String pkg = env.getElementUtils().getPackageOf(type).getQualifiedName().toString();
        if (!pkg.isEmpty()) {
            int dot = pkg.indexOf('.');
            roots.add(dot < 0 ? pkg : pkg.substring(0, dot));
        }
    }

    private static String free(String preferred, String fallback, Set<String> taken) {
        if (!taken.contains(preferred)) {
            return preferred;
        }
        String candidate = fallback;
        int i = 2;
        while (taken.contains(candidate)) {
            candidate = fallback + i++;
        }
        return candidate;
    }

    TypeMirror unwrapOptional(TypeMirror type) {
        if (type instanceof DeclaredType declared
            && ((TypeElement) declared.asElement()).getQualifiedName().contentEquals("java.util.Optional")
            && declared.getTypeArguments().size() == 1) {
            return declared.getTypeArguments().getFirst();
        }
        return type;
    }

    /** Whether the type is an {@code Upload} or a collection of them. */
    boolean isUploads(TypeMirror type) {
        TypeMirror t = unwrapOptional(type);
        if (shape(t) == Shape.COLLECTION && t instanceof DeclaredType declared && declared.getTypeArguments().size() == 1) {
            t = declared.getTypeArguments().getFirst();
        }
        return t.getKind() == TypeKind.DECLARED && env.getTypeUtils().erasure(t).toString().equals(Forms.UPLOAD);
    }

    private Shape shape(TypeMirror type) {
        Types types = env.getTypeUtils();
        if (type.getKind().isPrimitive()) {
            return type.getKind() == TypeKind.BOOLEAN || type.getKind() == TypeKind.CHAR ? Shape.OTHER : Shape.NUMBER;
        }
        if (type instanceof ArrayType) {
            return Shape.ARRAY;
        }
        if (!(type instanceof DeclaredType)) {
            return Shape.OTHER;
        }
        TypeMirror erased = types.erasure(type);
        if (erased.toString().equals(MONEY)) {
            return Shape.MONEY;
        }
        if (assignable(erased, "java.lang.CharSequence")) {
            return Shape.STRING;
        }
        if (assignable(erased, "java.util.Collection")) {
            return Shape.COLLECTION;
        }
        if (assignable(erased, "java.util.Map")) {
            return Shape.MAP;
        }
        if (assignable(erased, "java.lang.Number")) {
            return Shape.NUMBER;
        }
        return Shape.OTHER;
    }

    private boolean assignable(TypeMirror erased, String target) {
        TypeElement element = env.getElementUtils().getTypeElement(target);
        return element != null && env.getTypeUtils().isAssignable(erased, env.getTypeUtils().erasure(element.asType()));
    }

    private static String display(TypeMirror type) {
        return type.toString().replace("java.lang.", "").replace("java.util.", "");
    }

    private static String zero(TypeMirror type) {
        return type.getKind() == TypeKind.BOOLEAN ? "false" : "0";
    }

    private String boxed(TypeMirror type) {
        return type.getKind().isPrimitive()
            ? env.getTypeUtils().boxedClass((javax.lang.model.type.PrimitiveType) type).getSimpleName().toString()
            : display(type);
    }
}
