package dev.blackmarlin.processor;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;

/**
 * Enums whose constants carry {@code @Stored("P")} (ADR 0030), or that the app names in
 * {@code @StoredLowercase} (ADR 0102): what each constant stores, the build checks, and the
 * generated {@code <Enum>_Stored} mapping that repositories call.
 */
final class StoredEnums {

    static final String STORED = "dev.blackmarlin.data.Stored";
    static final String LOWERCASE = "dev.blackmarlin.data.StoredLowercase";

    /**
     * The enums each compilation stores by lowercase name, from {@code @StoredLowercase}. Keyed by
     * the compilation, since the lookups below are static and a build can compile several apps.
     */
    private static final Map<ProcessingEnvironment, Set<String>> LOWERCASE_ENUMS =
        Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * An enum with stored values.
     *
     * @param type      the enum
     * @param mapping   the generated class, such as {@code com.acme.OrderStatus_Stored}
     * @param numeric   whether every value is a whole number, stored as one
     * @param constants the constants, in order
     * @param codes     their values, in the same order
     * @param lowercase whether the values are the names in lowercase, from {@code @StoredLowercase}
     */
    record Info(TypeElement type, String mapping, boolean numeric, List<String> constants, List<String> codes,
                boolean lowercase) {

        /** The column type a migration draft gives it. */
        String sqlType() {
            return numeric ? "smallint" : "text";
        }

        /** The values as SQL literals, for a check constraint. */
        List<String> literals() {
            return codes.stream().map(c -> numeric ? c : "'" + c.replace("'", "''") + "'").toList();
        }
    }

    private final ProcessingEnvironment env;
    private final Set<String> written = new HashSet<>();
    private final Set<String> reported = new HashSet<>();

    StoredEnums(ProcessingEnvironment env) {
        this.env = env;
    }

    /**
     * The stored values of {@code type}, or empty when it isn't an enum with {@code @Stored}
     * constants or named in {@code @StoredLowercase}.
     */
    static Optional<Info> info(ProcessingEnvironment env, TypeMirror type) {
        if (!(env.getTypeUtils().asElement(type) instanceof TypeElement element) || element.getKind() != ElementKind.ENUM) {
            return Optional.empty();
        }
        return info(env, element);
    }

    static Optional<Info> info(ProcessingEnvironment env, TypeElement element) {
        boolean lowercase = LOWERCASE_ENUMS.getOrDefault(env, Set.of()).contains(element.getQualifiedName().toString());
        List<String> constants = new ArrayList<>();
        List<String> codes = new ArrayList<>();
        boolean any = false;
        for (Element e : element.getEnclosedElements()) {
            if (e.getKind() != ElementKind.ENUM_CONSTANT) {
                continue;
            }
            String name = e.getSimpleName().toString();
            String code = lowercase ? name.toLowerCase(Locale.ROOT) : value(e);
            constants.add(name);
            codes.add(code);
            any |= code != null;
        }
        if (!any) {
            return Optional.empty();
        }
        boolean numeric = codes.stream().allMatch(c -> c != null && c.matches("-?(0|[1-9][0-9]{0,8})"));
        return Optional.of(new Info(element, mappingName(element), numeric, List.copyOf(constants),
            codes.stream().map(c -> c == null ? "" : c).toList(), lowercase));
    }

    /**
     * Records the enums a {@code @StoredLowercase} class names, for this compilation.
     *
     * @return problems to report on {@code declaring}: an enum with {@code @Stored} constants too
     */
    static List<String> storeLowercase(ProcessingEnvironment env, Element declaring) {
        List<String> problems = new ArrayList<>();
        for (AnnotationMirror a : declaring.getAnnotationMirrors()) {
            if (!((TypeElement) a.getAnnotationType().asElement()).getQualifiedName().contentEquals(LOWERCASE)) {
                continue;
            }
            for (AnnotationValue v : a.getElementValues().values()) {
                if (!(v.getValue() instanceof List<?> classes)) {
                    continue;
                }
                for (Object c : classes) {
                    if (!(((AnnotationValue) c).getValue() instanceof DeclaredType type)
                        || !(type.asElement() instanceof TypeElement element)) {
                        continue;
                    }
                    boolean annotated = element.getEnclosedElements().stream()
                        .anyMatch(e -> e.getKind() == ElementKind.ENUM_CONSTANT && value(e) != null);
                    if (annotated) {
                        String simple = element.getSimpleName().toString();
                        problems.add(simple + " is named in @StoredLowercase, but its constants have @Stored values too."
                            + " An enum has one stored form: remove " + simple + ".class from @StoredLowercase, or the"
                            + " @Stored values.");
                        continue;
                    }
                    LOWERCASE_ENUMS.computeIfAbsent(env, e -> ConcurrentHashMap.newKeySet())
                        .add(element.getQualifiedName().toString());
                }
            }
        }
        return problems;
    }

    /** The enums {@code declaring}'s {@code @StoredLowercase} names that were recorded. */
    static List<TypeElement> lowercaseEnums(ProcessingEnvironment env, Element declaring) {
        Set<String> names = LOWERCASE_ENUMS.getOrDefault(env, Set.of());
        List<TypeElement> enums = new ArrayList<>();
        for (AnnotationMirror a : declaring.getAnnotationMirrors()) {
            if (!((TypeElement) a.getAnnotationType().asElement()).getQualifiedName().contentEquals(LOWERCASE)) {
                continue;
            }
            for (AnnotationValue v : a.getElementValues().values()) {
                if (v.getValue() instanceof List<?> classes) {
                    for (Object c : classes) {
                        if (((AnnotationValue) c).getValue() instanceof DeclaredType type
                            && type.asElement() instanceof TypeElement element
                            && names.contains(element.getQualifiedName().toString())) {
                            enums.add(element);
                        }
                    }
                }
            }
        }
        return enums;
    }

    /** {@code com.acme.OrderStatus_Stored}; a nested {@code Order.Status} gives {@code Order_Status_Stored}. */
    static String mappingName(TypeElement element) {
        String pkg = packageOf(element);
        String qualified = element.getQualifiedName().toString();
        String nested = pkg.isEmpty() ? qualified : qualified.substring(pkg.length() + 1);
        return (pkg.isEmpty() ? "" : pkg + ".") + nested.replace('.', '_') + "_Stored";
    }

    private static String packageOf(Element element) {
        Element e = element;
        while (e.getKind() != ElementKind.PACKAGE) {
            e = e.getEnclosingElement();
        }
        return ((javax.lang.model.element.PackageElement) e).getQualifiedName().toString();
    }

    private static String value(Element constant) {
        for (AnnotationMirror a : constant.getAnnotationMirrors()) {
            if (((TypeElement) a.getAnnotationType().asElement()).getQualifiedName().contentEquals(STORED)) {
                for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> v : a.getElementValues().entrySet()) {
                    if (v.getKey().getSimpleName().contentEquals("value")) {
                        return String.valueOf(v.getValue().getValue());
                    }
                }
            }
        }
        return null;
    }

    /**
     * Checks the values and writes the mapping once, unless it exists already (from a library, or
     * an earlier round).
     *
     * @param usedBy where to report problems: the entity component or parameter, or null for the enum
     * @return whether repositories can use it
     */
    boolean ensure(Info info, Element usedBy, BiConsumer<Element, String> fail) {
        String name = info.mapping();
        if (written.contains(name)) {
            return true;
        }
        if (reported.contains(name)) {
            return false;
        }
        List<String> problems = check(info, info.type().getSimpleName().toString());
        if (!problems.isEmpty()) {
            reported.add(name);
            problems.forEach(p -> fail.accept(usedBy == null ? info.type() : usedBy, p));
            return false;
        }
        written.add(name);
        if (env.getElementUtils().getTypeElement(name) != null) {
            return true;
        }
        try {
            var file = env.getFiler().createSourceFile(name, info.type());
            try (Writer out = file.openWriter()) {
                out.write(render(info));
            }
        } catch (javax.annotation.processing.FilerException e) {
            // Written in an earlier round.
        } catch (IOException e) {
            fail.accept(info.type(), "Couldn't write " + name + ": " + e.getMessage());
            return false;
        }
        return true;
    }

    private static List<String> check(Info info, String enumName) {
        List<String> problems = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        Map<String, List<String>> byCode = new LinkedHashMap<>();
        for (int i = 0; i < info.constants().size(); i++) {
            String constant = info.constants().get(i);
            String code = info.codes().get(i);
            if (code.isEmpty()) {
                missing.add(constant);
                continue;
            }
            if (code.isBlank() || !code.strip().equals(code)) {
                problems.add(enumName + "." + constant + " is stored as \"" + code + "\". Use a value without spaces at the"
                    + " ends, such as @Stored(\"" + constant.substring(0, 1) + "\").");
            }
            byCode.computeIfAbsent(code, c -> new ArrayList<>()).add(constant);
        }
        if (!missing.isEmpty()) {
            problems.add(enumName + "." + String.join(", " + enumName + ".", missing) + (missing.size() == 1 ? " has" : " have")
                + " no @Stored value, but the other constants do. Add @Stored(\"...\") to "
                + (missing.size() == 1 ? "it" : "each") + ": every constant needs its own stored value.");
        }
        byCode.forEach((code, constants) -> {
            if (constants.size() > 1) {
                problems.add(enumName + "." + String.join(" and " + enumName + ".", constants) + " are all stored as \""
                    + code + "\", so a row couldn't say which it is. Give each its own value.");
            }
        });
        return problems;
    }

    private static String render(Info info) {
        String enumType = info.type().getQualifiedName().toString();
        String pkg = info.mapping().contains(".") ? info.mapping().substring(0, info.mapping().lastIndexOf('.')) : "";
        String simple = info.mapping().substring(info.mapping().lastIndexOf('.') + 1);
        String code = info.numeric() ? "Integer" : "String";
        String enumSimple = info.type().getSimpleName().toString();
        StringBuilder s = new StringBuilder();
        if (!pkg.isEmpty()) {
            s.append("package ").append(pkg).append(";\n\n");
        }
        s.append("import javax.annotation.processing.Generated;\n\n");
        s.append("/**\n * What {@link ").append(enumType).append("} stores, from ")
            .append(info.lowercase() ? "{@code @StoredLowercase}: each name in lowercase" : "its {@code @Stored} values")
            .append(". Generated by Black\n")
            .append(" * Marlin; repositories use it. In a hand-written Db query, pass {@code code(value)}: Db sends enums by name.\n */\n");
        s.append("@Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\n");
        s.append("public final class ").append(simple).append(" {\n\n");
        s.append("    /** The stored values, in the order of the constants. */\n");
        s.append("    public static final java.util.List<").append(code).append("> CODES = java.util.List.of(")
            .append(String.join(", ", info.numeric() ? info.codes() : info.codes().stream().map(StoredEnums::literal).toList()))
            .append(");\n\n");
        s.append("    private ").append(simple).append("() {\n    }\n\n");

        s.append("    /** The value stored for {@code value}, or null for null. */\n");
        s.append("    public static ").append(code).append(" code(").append(enumType).append(" value) {\n");
        s.append("        if (value == null) {\n            return null;\n        }\n");
        s.append("        return switch (value) {\n");
        for (int i = 0; i < info.constants().size(); i++) {
            s.append("            case ").append(info.constants().get(i)).append(" -> ")
                .append(info.numeric() ? info.codes().get(i) : literal(info.codes().get(i))).append(";\n");
        }
        s.append("        };\n    }\n\n");

        s.append("    /** The stored values of {@code values}, for {@code = any(?)}. */\n");
        s.append("    public static java.util.List<").append(code).append("> codes(java.util.Collection<? extends ").append(enumType)
            .append("> values) {\n");
        s.append("        return values.stream().map(v -> code(java.util.Objects.requireNonNull(v, \"A list of ").append(enumSimple)
            .append(" values can't hold null.\"))).toList();\n    }\n\n");

        s.append("    /** The constant stored as {@code code}, or null for null. */\n");
        s.append("    public static ").append(enumType).append(" of(").append(code).append(" code) {\n");
        s.append("        if (code == null) {\n            return null;\n        }\n");
        s.append("        return switch (code) {\n");
        for (int i = 0; i < info.constants().size(); i++) {
            s.append("            case ").append(info.numeric() ? info.codes().get(i) : literal(info.codes().get(i))).append(" -> ")
                .append(enumType).append('.').append(info.constants().get(i)).append(";\n");
        }
        s.append("            default -> throw new IllegalArgumentException(\"").append(enumSimple)
            .append(" has no constant stored as \" + code + \". Stored values: \" + CODES + \".\");\n");
        s.append("        };\n    }\n\n");

        for (String column : List.of("String", "int")) {
            s.append("    /** A column as the constant it stores; a value the enum doesn't have fails with the column named. */\n");
            s.append("    public static ").append(enumType).append(" read(java.sql.ResultSet row, ").append(column)
                .append(" column) throws java.sql.SQLException {\n");
            if (info.numeric()) {
                s.append("        int value = row.getInt(column);\n");
                s.append("        if (row.wasNull()) {\n            return null;\n        }\n");
            } else {
                s.append("        String value = row.getString(column);\n");
                s.append("        if (value == null) {\n            return null;\n        }\n");
            }
            s.append("        try {\n            return of(value);\n        } catch (IllegalArgumentException e) {\n");
            s.append("            throw new dev.blackmarlin.data.DataException(\"Column \" + ")
                .append(column.equals("int") ? "row.getMetaData().getColumnLabel(column)" : "column")
                .append(" + \" holds \" + value + \", which no ").append(enumSimple)
                .append(" constant is stored as. Add the constant").append(info.lowercase() ? "" : " with @Stored")
                .append(", or fix the row.\", e);\n");
            s.append("        }\n    }\n\n");
        }
        s.setLength(s.length() - 1);
        s.append("}\n");
        return s.toString();
    }

    private static String literal(String text) {
        StringBuilder s = new StringBuilder("\"");
        for (char c : text.toCharArray()) {
            switch (c) {
                case '"' -> s.append("\\\"");
                case '\\' -> s.append("\\\\");
                case '\n' -> s.append("\\n");
                default -> s.append(c);
            }
        }
        return s.append('"').toString();
    }
}
