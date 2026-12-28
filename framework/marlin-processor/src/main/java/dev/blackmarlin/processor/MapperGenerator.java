package dev.blackmarlin.processor;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;

/**
 * {@code @Mapper} interfaces (ADR 0091): checks each method and writes {@code OrderMapper_Impl},
 * where every method is a constructor call of the record it returns, and conversions are small
 * named methods below it.
 */
final class MapperGenerator {

    static final String MAPPER = "dev.blackmarlin.annotations.Mapper";
    private static final String MAPPING = "dev.blackmarlin.annotations.Mapping";
    private static final String MAPPINGS = "dev.blackmarlin.annotations.Mapping.List";
    /** On a target's component: its value when nothing else fills it, as for builders. */
    private static final String DEFAULT = "dev.blackmarlin.annotations.Default";

    record Result(String implName) {
    }

    /** A value an expression gives: its code and type. */
    private record Value(String code, TypeMirror type) {
    }

    /** One @Mapping, read. */
    private record Rule(String target, String from, String constant, String using, boolean ignore, AnnotationMirror mirror) {
    }

    private final ProcessingEnvironment env;
    private final Map<String, Optional<Result>> done = new HashMap<>();

    MapperGenerator(ProcessingEnvironment env) {
        this.env = env;
    }

    static boolean applies(TypeElement type) {
        return ScheduledJobs.annotation(type, MAPPER) != null;
    }

    /** Checks the interface and writes its implementation once; empty after reporting errors. */
    Optional<Result> ensure(TypeElement type, BiConsumer<Element, String> fail) {
        return done.computeIfAbsent(type.getQualifiedName().toString(), k -> generate(type, fail));
    }

    /** What one generated class collects while its methods are written. */
    private final class Unit {
        final TypeElement mapper;
        final BiConsumer<Element, String> fail;
        final Map<String, String> helpers = new LinkedHashMap<>();
        final Map<String, String> names = new HashMap<>();
        /** The mappers in {@code @Mapper(uses = ...)}, and a field for each one a method calls. */
        final List<TypeElement> uses = new ArrayList<>();
        final Map<String, String> fields = new LinkedHashMap<>();
        boolean ok = true;

        Unit(TypeElement mapper, BiConsumer<Element, String> fail) {
            this.mapper = mapper;
            this.fail = fail;
        }

        void fail(Element at, String message) {
            ok = false;
            fail.accept(at, message);
        }
    }

    private Optional<Result> generate(TypeElement type, BiConsumer<Element, String> fail) {
        String simple = type.getSimpleName().toString();
        if (type.getKind() != ElementKind.INTERFACE) {
            fail.accept(type, "@Mapper goes on an interface; Black Marlin writes the class. Make " + simple + " an interface.");
            return Optional.empty();
        }
        if (!type.getTypeParameters().isEmpty()) {
            fail.accept(type, "Mapper " + simple + " can't have type parameters: each method names the records it maps.");
            return Optional.empty();
        }
        Unit unit = new Unit(type, fail);
        if (!uses(unit)) {
            return Optional.empty();
        }
        List<String> methods = new ArrayList<>();
        for (ExecutableElement m : abstractMethods(type)) {
            String code = method(unit, m);
            if (code != null) {
                methods.add(code);
            }
        }
        if (!unit.ok) {
            return Optional.empty();
        }
        String impl = implName(type);
        write(type, impl, render(type, impl, unit.fields.values(), methods, unit.helpers.values()));
        return Optional.of(new Result(impl));
    }

    /** The mappers a mapper names in {@code uses}, checked; false after reporting a mistake. */
    private boolean uses(Unit unit) {
        String simple = unit.mapper.getSimpleName().toString();
        for (TypeElement used : used(unit.mapper)) {
            if (!applies(used) || used.getKind() != ElementKind.INTERFACE) {
                unit.fail(unit.mapper, simple + " uses " + used.getSimpleName() + ", which isn't a @Mapper interface. Put @Mapper"
                    + " on it, or write the conversion as a default method in " + simple + ".");
                return false;
            }
            List<String> cycle = cycle(used, unit.mapper, new ArrayList<>(List.of(simple)));
            if (cycle != null) {
                unit.fail(unit.mapper, "Mappers use each other in a cycle: " + String.join(" uses ", cycle) + ", so each would"
                    + " build the other forever. Move the shared methods into one of them, or into a third mapper both use.");
                return false;
            }
            unit.uses.add(used);
        }
        return true;
    }

    /** The path from {@code from} back to {@code start} through {@code uses}, or null when there's none. */
    private List<String> cycle(TypeElement from, TypeElement start, List<String> path) {
        path.add(from.getSimpleName().toString());
        if (from.equals(start)) {
            return path;
        }
        if (path.size() > 16 || !applies(from)) {
            return null;
        }
        for (TypeElement next : used(from)) {
            List<String> found = cycle(next, start, new ArrayList<>(path));
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private List<TypeElement> used(TypeElement mapper) {
        List<TypeElement> out = new ArrayList<>();
        AnnotationMirror a = ScheduledJobs.annotation(mapper, MAPPER);
        if (a != null && value(a, "uses") instanceof List<?> list) {
            for (Object item : list) {
                if (((AnnotationValue) item).getValue() instanceof DeclaredType t && t.asElement() instanceof TypeElement e) {
                    out.add(e);
                }
            }
        }
        return out;
    }

    private List<ExecutableElement> abstractMethods(TypeElement type) {
        List<ExecutableElement> out = new ArrayList<>();
        for (Element member : env.getElementUtils().getAllMembers(type)) {
            if (member.getKind() == ElementKind.METHOD && member.getModifiers().contains(Modifier.ABSTRACT)
                && member.getEnclosingElement() instanceof TypeElement owner && owner.getKind() == ElementKind.INTERFACE) {
                out.add((ExecutableElement) member);
            }
        }
        return out;
    }

    private String method(Unit unit, ExecutableElement m) {
        String where = unit.mapper.getSimpleName() + "." + m.getSimpleName();
        if (!m.getTypeParameters().isEmpty()) {
            unit.fail(m, where + " has type parameters, but a mapper method names the records it maps. Remove <...>.");
            return null;
        }
        List<? extends VariableElement> params = m.getParameters();
        if (params.isEmpty()) {
            unit.fail(m, where + " takes nothing to map from. Give it the record it maps, such as "
                + m.getSimpleName() + "(Order order).");
            return null;
        }
        TypeMirror returned = m.getReturnType();
        String signature = "    @Override\n    public " + returned + " " + m.getSimpleName() + "("
            + String.join(", ", params.stream().map(p -> p.asType() + " " + p.getSimpleName()).toList()) + ") {\n";
        String body;
        if (isRecord(returned)) {
            body = isUpdate(m) ? update(unit, m, where) : create(unit, m, where);
        } else if (collection(returned) != null) {
            body = collectionMethod(unit, m, where);
        } else {
            unit.fail(m, where + " returns " + MarlinProcessor.shown(returned.toString()) + ", but a mapper method returns a"
                + " record, or a List or Set of records. Write other conversions as default methods.");
            return null;
        }
        return body == null ? null : signature + body + "    }\n";
    }

    /** A method that builds a new record from its parameters. */
    private String create(Unit unit, ExecutableElement m, String where) {
        TypeElement target = record(m.getReturnType());
        Map<String, Rule> rules = rules(unit, m, target, where);
        if (rules == null) {
            return null;
        }
        List<? extends VariableElement> params = m.getParameters();
        Map<String, Set<String>> read = new LinkedHashMap<>();
        List<String> args = new ArrayList<>();
        boolean ok = true;
        for (RecordComponentElement c : target.getRecordComponents()) {
            String name = c.getSimpleName().toString();
            TypeMirror type = c.asType();
            Rule rule = rules.get(name);
            String code;
            if (rule != null) {
                code = ruled(unit, m, where, rule, type, read);
            } else {
                Value value = byName(unit, m, where, name, read);
                AnnotationMirror fallback = ScheduledJobs.annotation(c, DEFAULT);
                if (value == null && fallback != null) {
                    code = constant(unit, m, where, new Rule(name, "", string(fallback, "value"), "", false, fallback), type);
                } else if (value == null) {
                    if (unit.ok) {
                        unit.fail(m, where + ": nothing fills " + target.getSimpleName() + "." + name + ". Add a parameter named "
                            + name + sources(params) + ", or @Mapping(target = \"" + name + "\", from = \"...\"), with constant ="
                            + " or ignore = true instead of from. Or give the component @Default(\"...\").");
                    }
                    ok = false;
                    continue;
                } else {
                    code = convert(unit, m, where, value, type, name);
                }
            }
            if (code == null) {
                ok = false;
            } else {
                args.add(code);
            }
        }
        if (!ok || !unit.ok) {
            return null;
        }
        if (unread(unit.mapper)) {
            for (VariableElement p : params) {
                TypeElement source = record(p.asType());
                if (source == null) {
                    continue;
                }
                Set<String> used = read.getOrDefault(p.getSimpleName().toString(), Set.of());
                for (RecordComponentElement c : source.getRecordComponents()) {
                    if (!used.contains(c.getSimpleName().toString())) {
                        unit.fail(m, where + " doesn't read " + source.getSimpleName() + "." + c.getSimpleName() + ", and "
                            + unit.mapper.getSimpleName() + " is @Mapper(unread = ERROR). Map it to a component, or remove"
                            + " unread = ERROR.");
                        return null;
                    }
                }
            }
        }
        StringBuilder body = new StringBuilder();
        VariableElement first = params.getFirst();
        if (!first.asType().getKind().isPrimitive()) {
            body.append("        if (").append(first.getSimpleName()).append(" == null) {\n            return null;\n        }\n");
        }
        body.append("        return new ").append(m.getReturnType()).append("(");
        body.append(args.isEmpty() ? "" : "\n            " + String.join(",\n            ", args));
        body.append(");\n");
        return body.toString();
    }

    /** {@code Order update(Order existing, OrderPatch patch)}: the patch's set components applied. */
    private String update(Unit unit, ExecutableElement m, String where) {
        TypeElement target = record(m.getReturnType());
        VariableElement existing = m.getParameters().get(0);
        VariableElement patch = m.getParameters().get(1);
        TypeElement patchType = record(patch.asType());
        Map<String, Rule> rules = rules(unit, m, target, where);
        if (rules == null) {
            return null;
        }
        Map<String, RecordComponentElement> patchComponents = new LinkedHashMap<>();
        for (RecordComponentElement c : patchType.getRecordComponents()) {
            patchComponents.put(c.getSimpleName().toString(), c);
        }
        Set<String> targetNames = new LinkedHashSet<>();
        List<String> args = new ArrayList<>();
        Map<String, Set<String>> read = new LinkedHashMap<>();
        String e = existing.getSimpleName().toString();
        String p = patch.getSimpleName().toString();
        for (RecordComponentElement c : target.getRecordComponents()) {
            String name = c.getSimpleName().toString();
            targetNames.add(name);
            String kept = e + "." + name + "()";
            Rule rule = rules.get(name);
            if (rule != null) {
                if (rule.ignore()) {
                    args.add(kept);
                    continue;
                }
                String code = ruled(unit, m, where, rule, c.asType(), read);
                if (code == null) {
                    return null;
                }
                args.add(code);
                continue;
            }
            RecordComponentElement from = patchComponents.get(name);
            if (from == null) {
                args.add(kept);
                continue;
            }
            TypeMirror type = from.asType();
            if (type.getKind().isPrimitive()) {
                unit.fail(m, where + ": " + patchType.getSimpleName() + "." + name + " is " + type + ", so a patch can't leave it"
                    + " out. Make it " + boxed(type) + " (null for unchanged) or Optional<" + boxed(type) + ">.");
                return null;
            }
            String value = p + "." + name + "()";
            Optional<TypeMirror> inner = optional(type);
            String applied;
            if (inner.isPresent()) {
                String converted = convert(unit, m, where, new Value(value + ".get()", inner.get()), c.asType(), name);
                if (converted == null) {
                    return null;
                }
                applied = value + " != null && " + value + ".isPresent() ? " + converted + " : " + kept;
            } else {
                String converted = convert(unit, m, where, new Value(value, type), c.asType(), name);
                if (converted == null) {
                    return null;
                }
                applied = value + " != null ? " + converted + " : " + kept;
            }
            args.add(applied);
        }
        for (String name : patchComponents.keySet()) {
            if (!targetNames.contains(name)) {
                unit.fail(m, where + ": " + patchType.getSimpleName() + "." + name + " matches no component of "
                    + target.getSimpleName() + ", so the patch could never apply it. Rename it to one of "
                    + String.join(", ", targetNames) + ", or remove it.");
                return null;
            }
        }
        return "        if (" + e + " == null) {\n            return null;\n        }\n"
            + "        if (" + p + " == null) {\n            return " + e + ";\n        }\n"
            + "        return new " + m.getReturnType() + "(\n            " + String.join(",\n            ", args) + ");\n";
    }

    /** {@code List<OrderDto> toDtos(List<Order> orders)}: each element through another method. */
    private String collectionMethod(Unit unit, ExecutableElement m, String where) {
        String kind = collection(m.getReturnType());
        List<? extends VariableElement> params = m.getParameters();
        TypeMirror element = ((DeclaredType) m.getReturnType()).getTypeArguments().getFirst();
        if (params.size() != 1 || iterable(params.getFirst().asType()) == null) {
            unit.fail(m, where + " returns a " + kind + ", so it takes one List, Set or other Collection to map each element"
                + " of: " + m.getSimpleName() + "(List<Order> orders).");
            return null;
        }
        TypeMirror sourceElement = iterable(params.getFirst().asType());
        String name = params.getFirst().getSimpleName().toString();
        String each = convert(unit, m, where, new Value("value", sourceElement), element, name + "'s elements");
        if (each == null) {
            return null;
        }
        String collect = kind.equals("List") ? ".toList()"
            : ".collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new))";
        return "        if (" + name + " == null) {\n            return null;\n        }\n"
            + "        return " + name + ".stream().map(value -> " + each + ")" + collect + ";\n";
    }

    /** The value a @Mapping gives for a component of {@code type}. */
    private String ruled(Unit unit, ExecutableElement m, String where, Rule rule, TypeMirror type, Map<String, Set<String>> read) {
        if (rule.ignore()) {
            return defaultValue(type);
        }
        if (!rule.constant().isEmpty()) {
            return constant(unit, m, where, rule, type);
        }
        Value value = rule.from().isEmpty() ? byName(unit, m, where, rule.target(), read) : path(unit, m, where, rule.from(), read);
        if (value == null) {
            if (unit.ok) {
                unit.fail(m, where + ": @Mapping(target = \"" + rule.target() + "\", using = \"" + rule.using() + "\") has no value"
                    + " to convert, since nothing is named " + rule.target() + ". Add from = \"...\".");
            }
            return null;
        }
        if (!rule.using().isEmpty()) {
            value = using(unit, m, where, rule, value);
            if (value == null) {
                return null;
            }
        }
        return convert(unit, m, where, value, type, rule.target());
    }

    /** A parameter named {@code name}, or the component of that name in the one record parameter that has it. */
    private Value byName(Unit unit, ExecutableElement m, String where, String name, Map<String, Set<String>> read) {
        for (VariableElement p : m.getParameters()) {
            if (p.getSimpleName().contentEquals(name)) {
                return new Value(name, p.asType());
            }
        }
        List<Value> found = new ArrayList<>();
        List<String> owners = new ArrayList<>();
        for (VariableElement p : m.getParameters()) {
            TypeElement source = record(p.asType());
            if (source == null) {
                continue;
            }
            for (RecordComponentElement c : source.getRecordComponents()) {
                if (c.getSimpleName().contentEquals(name)) {
                    found.add(new Value(p.getSimpleName() + "." + name + "()", c.asType()));
                    owners.add(p.getSimpleName() + "." + name);
                    read.computeIfAbsent(p.getSimpleName().toString(), k -> new LinkedHashSet<>()).add(name);
                }
            }
        }
        if (found.size() > 1) {
            unit.fail(m, where + ": " + String.join(" and ", owners) + " could both fill " + name + ". Say which with"
                + " @Mapping(target = \"" + name + "\", from = \"" + owners.getFirst() + "\").");
            return null;
        }
        return found.isEmpty() ? null : found.getFirst();
    }

    /** {@code from = "customer.name"}: a parameter or a component, then components, null-safe. */
    private Value path(Unit unit, ExecutableElement m, String where, String from, Map<String, Set<String>> read) {
        String[] segments = from.split("\\.", -1);
        for (String segment : segments) {
            if (!segment.matches("[A-Za-z_$][A-Za-z0-9_$]*")) {
                unit.fail(m, where + ": from = \"" + from + "\" isn't a path. Name a parameter or a component, then components"
                    + " after dots, such as customer.name.");
                return null;
            }
        }
        Value start = null;
        int next = 1;
        for (VariableElement p : m.getParameters()) {
            if (p.getSimpleName().contentEquals(segments[0])) {
                start = new Value(segments[0], p.asType());
            }
        }
        if (start == null) {
            start = byName(unit, m, where, segments[0], read);
            if (start == null) {
                if (unit.ok) {
                    unit.fail(m, where + ": from = \"" + from + "\" starts with " + segments[0] + ", which is neither a parameter"
                        + " nor a component of" + sources(m.getParameters()).replace(", or a component of that name to", "")
                        + ". Start it with one of them.");
                }
                return null;
            }
        } else if (segments.length > 1 && record(start.type()) != null) {
            read.computeIfAbsent(segments[0], k -> new LinkedHashSet<>()).add(segments[1]);
        }
        if (segments.length == next) {
            return start;
        }
        // A method per path keeps each step's null check readable.
        TypeElement current = record(start.type());
        StringBuilder steps = new StringBuilder();
        TypeMirror type = start.type();
        for (int i = next; i < segments.length; i++) {
            if (current == null) {
                unit.fail(m, where + ": from = \"" + from + "\" goes into " + segments[i - 1] + ", which is "
                    + MarlinProcessor.shown(type.toString()) + ", not a record. End the path there.");
                return null;
            }
            RecordComponentElement component = null;
            for (RecordComponentElement c : current.getRecordComponents()) {
                if (c.getSimpleName().contentEquals(segments[i])) {
                    component = c;
                }
            }
            if (component == null) {
                unit.fail(m, where + ": from = \"" + from + "\": " + current.getSimpleName() + " has no component " + segments[i]
                    + ". Its components are " + String.join(", ", current.getRecordComponents().stream()
                        .map(c -> c.getSimpleName().toString()).toList()) + ".");
                return null;
            }
            String step = "value" + (i - 1) + " == null ? null : value" + (i - 1) + "." + segments[i] + "()";
            steps.append(i < segments.length - 1 ? "        var value" + i + " = " + step + ";\n" : "        return " + step + ";\n");
            type = component.asType();
            current = record(type);
        }
        TypeMirror result = type.getKind().isPrimitive() ? boxed(type) : type;
        String key = "path:" + start.type() + ":" + String.join(".", java.util.Arrays.copyOfRange(segments, 1, segments.length));
        String name = unit.names.get(key);
        if (name == null) {
            String base = "from" + String.join("", java.util.Arrays.stream(segments).map(MapperGenerator::capitalized).toList());
            name = base;
            for (int n = 2; unit.names.containsValue(name); n++) {
                name = base + n;
            }
            unit.names.put(key, name);
            unit.helpers.put(key, "    private static " + result + " " + name + "(" + start.type() + " value0) {\n" + steps
                + "    }\n");
        }
        return new Value(name + "(" + start.code() + ")", result);
    }

    /** {@code using = "formatPhone"}: a method of the mapper that takes the value. */
    private Value using(Unit unit, ExecutableElement m, String where, Rule rule, Value value) {
        for (Element member : env.getElementUtils().getAllMembers(unit.mapper)) {
            if (member.getKind() == ElementKind.METHOD && member.getSimpleName().contentEquals(rule.using())
                && member instanceof ExecutableElement method && method.getParameters().size() == 1
                && !method.getModifiers().contains(Modifier.ABSTRACT)
                && env.getTypeUtils().isAssignable(value.type(), method.getParameters().getFirst().asType())) {
                String call = method.getModifiers().contains(Modifier.STATIC)
                    ? unit.mapper.getQualifiedName() + "." + rule.using() + "(" + value.code() + ")"
                    : rule.using() + "(" + value.code() + ")";
                return new Value(call, method.getReturnType());
            }
        }
        unit.fail(m, where + ": using = \"" + rule.using() + "\" needs a default or static method " + rule.using() + "("
            + MarlinProcessor.shown(value.type().toString()) + " value) in " + unit.mapper.getSimpleName() + ". Add it, returning"
            + " the value for " + rule.target() + ".");
        return null;
    }

    /** The code that turns {@code value} into {@code target}, or null after reporting why it can't. */
    private String convert(Unit unit, ExecutableElement m, String where, Value value, TypeMirror target, String what) {
        var types = env.getTypeUtils();
        TypeMirror from = value.type();
        if (types.isAssignable(from, target)) {
            return value.code();
        }
        if (isEnum(from) && isEnum(target)) {
            return enumToEnum(unit, m, where, value, (TypeElement) types.asElement(from), (TypeElement) types.asElement(target));
        }
        if (isEnum(from) && isString(target)) {
            unit.helpers.putIfAbsent("name", "    private static String name(Enum<?> value) {\n"
                + "        return value == null ? null : value.name();\n    }\n");
            return "name(" + value.code() + ")";
        }
        if (isString(from) && isEnum(target)) {
            TypeElement e = (TypeElement) types.asElement(target);
            String helper = "to" + e.getSimpleName();
            unit.helpers.putIfAbsent("to:" + e.getQualifiedName(), "    private static " + e.getQualifiedName() + " " + helper
                + "(String value) {\n        return value == null ? null : " + e.getQualifiedName() + ".valueOf(value);\n    }\n");
            return helper + "(" + value.code() + ")";
        }
        Optional<TypeMirror> fromInner = optional(from);
        if (fromInner.isPresent() && !target.getKind().isPrimitive() && optional(target).isEmpty()) {
            String inner = convert(unit, m, where, new Value("present", fromInner.get()), target, what);
            if (inner == null) {
                return null;
            }
            return value.code() + " == null ? null : " + value.code() + ".map(present -> " + inner + ").orElse(null)";
        }
        Optional<TypeMirror> targetInner = optional(target);
        if (targetInner.isPresent() && fromInner.isEmpty()) {
            String inner = convert(unit, m, where, value, targetInner.get(), what);
            return inner == null ? null : "java.util.Optional.ofNullable(" + inner + ")";
        }
        if (record(from) != null && record(target) != null) {
            ExecutableElement method = methodFor(unit.mapper, from, target);
            if (method != null) {
                return method.getSimpleName() + "(" + value.code() + ")";
            }
            for (TypeElement used : unit.uses) {
                ExecutableElement theirs = methodFor(used, from, target);
                if (theirs != null) {
                    String field = decapitalized(used.getSimpleName().toString());
                    unit.fields.putIfAbsent(field, "    private final " + used.getQualifiedName() + " " + field + " = new "
                        + implName(used) + "();\n");
                    return field + "." + theirs.getSimpleName() + "(" + value.code() + ")";
                }
            }
            unit.fail(m, where + ": " + what + " is " + record(from).getSimpleName() + ", and the record needs "
                + record(target).getSimpleName() + ". Add a method to " + unit.mapper.getSimpleName() + ": "
                + record(target).getSimpleName() + " to" + record(target).getSimpleName() + "(" + record(from).getSimpleName()
                + " " + decapitalized(record(from).getSimpleName().toString()) + "); or name a mapper that has one in"
                + " @Mapper(uses = ...).");
            return null;
        }
        List<? extends TypeMirror> fromMap = map(from);
        List<? extends TypeMirror> targetMap = map(target);
        if (fromMap != null && targetMap != null) {
            return mapOf(unit, m, where, value, from, target, fromMap, targetMap, what);
        }
        String fromKind = collection(from);
        String targetKind = collection(target);
        if (fromKind != null && targetKind != null) {
            TypeMirror fromElement = ((DeclaredType) from).getTypeArguments().getFirst();
            TypeMirror targetElement = ((DeclaredType) target).getTypeArguments().getFirst();
            String each = convert(unit, m, where, new Value("element", fromElement), targetElement, what + "'s elements");
            if (each == null) {
                return null;
            }
            String collect = targetKind.equals("List") ? ".toList()"
                : ".collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new))";
            return value.code() + " == null ? null : " + value.code() + ".stream().map(element -> " + each + ")" + collect;
        }
        unit.fail(m, where + ": " + what + " is " + MarlinProcessor.shown(from.toString()) + ", and the record needs "
            + MarlinProcessor.shown(target.toString()) + ". Convert it with a default method in " + unit.mapper.getSimpleName()
            + " and @Mapping(target = \"" + what.replace("'s elements", "") + "\", using = \"...\").");
        return null;
    }

    /** A Map converted key by key and value by value, through a helper method; null after reporting why it can't. */
    private String mapOf(Unit unit, ExecutableElement m, String where, Value value, TypeMirror from, TypeMirror target,
                         List<? extends TypeMirror> fromArgs, List<? extends TypeMirror> targetArgs, String what) {
        String key = "map:" + from + ">" + target;
        String name = unit.names.get(key);
        if (name == null) {
            String k = convert(unit, m, where, new Value("key", fromArgs.get(0)), targetArgs.get(0), what + "'s keys");
            String v = k == null ? null : convert(unit, m, where, new Value("entry", fromArgs.get(1)), targetArgs.get(1),
                what + "'s values");
            if (v == null) {
                return null;
            }
            TypeElement valueType = (TypeElement) env.getTypeUtils().asElement(targetArgs.get(1));
            String base = "to" + (valueType == null ? "" : valueType.getSimpleName()) + "Map";
            name = base;
            for (int n = 2; unit.names.containsValue(name); n++) {
                name = base + n;
            }
            unit.names.put(key, name);
            String result = "java.util.Map<" + targetArgs.get(0) + ", " + targetArgs.get(1) + ">";
            unit.helpers.put(key, "    private " + result + " " + name + "(" + from + " value) {\n"
                + "        if (value == null) {\n            return null;\n        }\n"
                + "        var out = new java.util.LinkedHashMap<" + targetArgs.get(0) + ", " + targetArgs.get(1) + ">();\n"
                + "        value.forEach((key, entry) -> out.put(" + k + ", " + v + "));\n"
                + "        return out;\n    }\n");
        }
        return name + "(" + value.code() + ")";
    }

    /** The key and value types of {@code java.util.Map<K, V>}; otherwise null. */
    private List<? extends TypeMirror> map(TypeMirror type) {
        if (type.getKind() == TypeKind.DECLARED && ((DeclaredType) type).getTypeArguments().size() == 2
            && ((TypeElement) ((DeclaredType) type).asElement()).getQualifiedName().contentEquals("java.util.Map")) {
            return ((DeclaredType) type).getTypeArguments();
        }
        return null;
    }

    private String enumToEnum(Unit unit, ExecutableElement m, String where, Value value, TypeElement from, TypeElement to) {
        List<String> fromConstants = constants(from);
        List<String> toConstants = constants(to);
        List<String> missing = fromConstants.stream().filter(c -> !toConstants.contains(c)).toList();
        if (!missing.isEmpty()) {
            unit.fail(m, where + ": " + from.getSimpleName() + "." + String.join(", " + from.getSimpleName() + ".", missing)
                + (missing.size() == 1 ? " has" : " have") + " no constant of the same name in " + to.getSimpleName()
                + ". Add " + (missing.size() == 1 ? "it" : "them") + " to " + to.getSimpleName() + ", or convert with a default"
                + " method and using = \"...\".");
            return null;
        }
        String helper = "to" + to.getSimpleName();
        String key = "enum:" + from.getQualifiedName() + ">" + to.getQualifiedName();
        if (!unit.helpers.containsKey(key)) {
            StringBuilder cases = new StringBuilder();
            for (String c : fromConstants) {
                cases.append("            case ").append(c).append(" -> ").append(to.getQualifiedName()).append(".").append(c).append(";\n");
            }
            unit.helpers.put(key, "    private static " + to.getQualifiedName() + " " + helper + "(" + from.getQualifiedName()
                + " value) {\n        if (value == null) {\n            return null;\n        }\n        return switch (value) {\n"
                + cases + "        };\n    }\n");
        }
        return helper + "(" + value.code() + ")";
    }

    private String constant(Unit unit, ExecutableElement m, String where, Rule rule, TypeMirror type) {
        String text = rule.constant();
        // A @Default on the component, or constant = in a @Mapping, as the developer wrote it.
        String said = rule.mirror() != null && rule.mirror().getAnnotationType().toString().equals(DEFAULT)
            ? "@Default(\"" + text + "\") on " + rule.target() : "constant = \"" + text + "\"";
        String kind = type.getKind().isPrimitive() ? type.toString() : type.toString();
        try {
            switch (kind) {
                case "java.lang.String":
                    return RepositoryGenerator.q(text);
                case "boolean", "java.lang.Boolean":
                    if (text.equals("true") || text.equals("false")) {
                        return text;
                    }
                    break;
                case "int", "java.lang.Integer":
                    return String.valueOf(Integer.parseInt(text));
                case "long", "java.lang.Long":
                    return Long.parseLong(text) + "L";
                case "short", "java.lang.Short":
                    return "(short) " + Short.parseShort(text);
                case "byte", "java.lang.Byte":
                    return "(byte) " + Byte.parseByte(text);
                case "double", "java.lang.Double":
                    return Double.parseDouble(text) + "d";
                case "float", "java.lang.Float":
                    return Float.parseFloat(text) + "f";
                case "java.math.BigDecimal":
                    return "new java.math.BigDecimal(" + RepositoryGenerator.q(new java.math.BigDecimal(text).toPlainString()) + ")";
                default:
                    if (isEnum(type)) {
                        TypeElement e = (TypeElement) env.getTypeUtils().asElement(type);
                        if (constants(e).contains(text)) {
                            return e.getQualifiedName() + "." + text;
                        }
                        unit.fail(m, where + ": " + said + " isn't a constant of " + e.getSimpleName() + ". Use one of "
                            + String.join(", ", constants(e)) + ".");
                        return null;
                    }
                    unit.fail(m, where + ": " + said + " can't be a " + MarlinProcessor.shown(type.toString())
                        + "; constants are text, numbers, true or false and enum constants. Use a default method and"
                        + " @Mapping(target = \"" + rule.target() + "\", using = \"...\") instead.");
                    return null;
            }
        } catch (NumberFormatException e) {
            // reported below
        }
        boolean fallback = said.startsWith("@Default");
        unit.fail(m, where + ": " + said + " isn't a " + MarlinProcessor.shown(type.toString())
            + (fallback ? "" : ", the type of " + rule.target()) + ". Write it as one, such as "
            + (fallback ? "@Default(\"" + example(kind) + "\")" : "constant = \"" + example(kind) + "\"") + ".");
        return null;
    }

    /** The method's @Mapping rules by target, after checking them; null after reporting errors. */
    private Map<String, Rule> rules(Unit unit, ExecutableElement m, TypeElement target, String where) {
        Map<String, Rule> rules = new LinkedHashMap<>();
        List<String> names = target.getRecordComponents().stream().map(c -> c.getSimpleName().toString()).toList();
        for (AnnotationMirror mirror : mappings(m)) {
            Rule rule = new Rule(string(mirror, "target"), string(mirror, "from"), string(mirror, "constant"),
                string(mirror, "using"), Boolean.TRUE.equals(value(mirror, "ignore")), mirror);
            if (!names.contains(rule.target())) {
                unit.fail(m, where + ": @Mapping(target = \"" + rule.target() + "\") names no component of " + target.getSimpleName()
                    + ". Its components are " + String.join(", ", names) + ".");
                return null;
            }
            if (rules.containsKey(rule.target())) {
                unit.fail(m, where + " has two @Mapping(target = \"" + rule.target() + "\"). Keep one.");
                return null;
            }
            int given = (rule.from().isEmpty() ? 0 : 1) + (rule.constant().isEmpty() ? 0 : 1) + (rule.ignore() ? 1 : 0);
            if (given > 1 || given == 0 && rule.using().isEmpty() || !rule.using().isEmpty() && (rule.ignore()
                || !rule.constant().isEmpty())) {
                unit.fail(m, where + ": @Mapping(target = \"" + rule.target() + "\") says how to fill it with one of from,"
                    + " constant and ignore = true; using goes with from, or alone. Keep one way.");
                return null;
            }
            rules.put(rule.target(), rule);
        }
        return rules;
    }

    private List<AnnotationMirror> mappings(ExecutableElement m) {
        List<AnnotationMirror> out = new ArrayList<>();
        for (AnnotationMirror a : m.getAnnotationMirrors()) {
            String name = ((TypeElement) a.getAnnotationType().asElement()).getQualifiedName().toString();
            if (name.equals(MAPPING)) {
                out.add(a);
            } else if (name.equals(MAPPINGS)) {
                Object v = value(a, "value");
                if (v instanceof List<?> list) {
                    for (Object item : list) {
                        out.add((AnnotationMirror) ((AnnotationValue) item).getValue());
                    }
                }
            }
        }
        return out;
    }

    /** Two records, the first the same type as the result: {@code Order update(Order existing, OrderPatch patch)}. */
    private boolean isUpdate(ExecutableElement m) {
        var params = m.getParameters();
        return params.size() == 2 && record(params.get(0).asType()) != null && record(params.get(1).asType()) != null
            && env.getTypeUtils().isSameType(params.get(0).asType(), m.getReturnType());
    }

    private ExecutableElement methodFor(TypeElement mapper, TypeMirror from, TypeMirror to) {
        var types = env.getTypeUtils();
        for (Element member : env.getElementUtils().getAllMembers(mapper)) {
            if (member.getKind() == ElementKind.METHOD && member instanceof ExecutableElement method
                && !method.getModifiers().contains(Modifier.STATIC) && method.getParameters().size() == 1
                && method.getEnclosingElement() instanceof TypeElement owner && owner.getKind() == ElementKind.INTERFACE
                && types.isAssignable(from, method.getParameters().getFirst().asType())
                && types.isAssignable(method.getReturnType(), to)) {
                return method;
            }
        }
        return null;
    }

    private String sources(List<? extends VariableElement> params) {
        List<String> records = params.stream().map(p -> record(p.asType())).filter(java.util.Objects::nonNull)
            .map(t -> t.getSimpleName().toString()).distinct().toList();
        return records.isEmpty() ? "" : ", or a component of that name to " + String.join(" or ", records);
    }

    private boolean unread(TypeElement mapper) {
        AnnotationMirror a = ScheduledJobs.annotation(mapper, MAPPER);
        Object v = value(a, "unread");
        return v != null && String.valueOf(v).equals("ERROR");
    }

    private TypeElement record(TypeMirror type) {
        if (type.getKind() == TypeKind.DECLARED && ((DeclaredType) type).asElement() instanceof TypeElement t
            && t.getKind() == ElementKind.RECORD && ((DeclaredType) type).getTypeArguments().isEmpty()) {
            return t;
        }
        return null;
    }

    private boolean isRecord(TypeMirror type) {
        return record(type) != null;
    }

    private boolean isEnum(TypeMirror type) {
        return type.getKind() == TypeKind.DECLARED && ((DeclaredType) type).asElement().getKind() == ElementKind.ENUM;
    }

    private boolean isString(TypeMirror type) {
        return type.getKind() == TypeKind.DECLARED && type.toString().equals("java.lang.String");
    }

    /** "List" or "Set" for {@code java.util.List<X>} or {@code java.util.Set<X>}; otherwise null. */
    private String collection(TypeMirror type) {
        if (type.getKind() != TypeKind.DECLARED || ((DeclaredType) type).getTypeArguments().size() != 1) {
            return null;
        }
        String name = ((TypeElement) ((DeclaredType) type).asElement()).getQualifiedName().toString();
        return name.equals("java.util.List") ? "List" : name.equals("java.util.Set") ? "Set" : null;
    }

    /** The element type of a Collection or Iterable parameter; otherwise null. */
    private TypeMirror iterable(TypeMirror type) {
        if (type.getKind() != TypeKind.DECLARED || ((DeclaredType) type).getTypeArguments().size() != 1) {
            return null;
        }
        String name = ((TypeElement) ((DeclaredType) type).asElement()).getQualifiedName().toString();
        return Set.of("java.util.List", "java.util.Set", "java.util.Collection").contains(name)
            ? ((DeclaredType) type).getTypeArguments().getFirst() : null;
    }

    private Optional<TypeMirror> optional(TypeMirror type) {
        if (type.getKind() == TypeKind.DECLARED && ((DeclaredType) type).getTypeArguments().size() == 1
            && ((TypeElement) ((DeclaredType) type).asElement()).getQualifiedName().contentEquals("java.util.Optional")) {
            return Optional.of(((DeclaredType) type).getTypeArguments().getFirst());
        }
        return Optional.empty();
    }

    private TypeMirror boxed(TypeMirror type) {
        return type.getKind().isPrimitive()
            ? env.getTypeUtils().boxedClass((javax.lang.model.type.PrimitiveType) type).asType() : type;
    }

    private static String defaultValue(TypeMirror type) {
        return switch (type.getKind()) {
            case BOOLEAN -> "false";
            case LONG -> "0L";
            case DOUBLE -> "0d";
            case FLOAT -> "0f";
            case CHAR -> "'\\0'";
            case BYTE -> "(byte) 0";
            case SHORT -> "(short) 0";
            case INT -> "0";
            default -> "null";
        };
    }

    private static List<String> constants(TypeElement e) {
        return e.getEnclosedElements().stream().filter(x -> x.getKind() == ElementKind.ENUM_CONSTANT)
            .map(x -> x.getSimpleName().toString()).toList();
    }

    private static String example(String kind) {
        return switch (kind) {
            case "boolean", "java.lang.Boolean" -> "true";
            case "double", "java.lang.Double", "float", "java.lang.Float", "java.math.BigDecimal" -> "1.5";
            default -> "1";
        };
    }

    private Object value(AnnotationMirror mirror, String key) {
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> entry
            : env.getElementUtils().getElementValuesWithDefaults(mirror).entrySet()) {
            if (entry.getKey().getSimpleName().contentEquals(key)) {
                return entry.getValue().getValue();
            }
        }
        return null;
    }

    private String string(AnnotationMirror mirror, String key) {
        Object v = value(mirror, key);
        return v == null ? "" : String.valueOf(v).strip();
    }

    private static String capitalized(String name) {
        return name.isEmpty() ? name : Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    private static String decapitalized(String name) {
        return name.isEmpty() ? name : Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }

    /** {@code Outer.Inner} becomes {@code Outer_Inner_Impl}. */
    private String implName(TypeElement type) {
        String pkg = env.getElementUtils().getPackageOf(type).getQualifiedName().toString();
        String binary = type.getQualifiedName().toString().substring(pkg.isEmpty() ? 0 : pkg.length() + 1);
        return (pkg.isEmpty() ? "" : pkg + ".") + binary.replace('.', '_') + "_Impl";
    }

    private String render(TypeElement type, String impl, java.util.Collection<String> fields, List<String> methods,
                          java.util.Collection<String> helpers) {
        String pkg = env.getElementUtils().getPackageOf(type).getQualifiedName().toString();
        String simple = impl.substring(impl.lastIndexOf('.') + 1);
        StringBuilder s = new StringBuilder();
        if (!pkg.isEmpty()) {
            s.append("package ").append(pkg).append(";\n\n");
        }
        s.append("/** Generated by Black Marlin from ").append(type.getSimpleName())
            .append(" (ADR 0091): each method is a constructor call. Don't edit. */\n");
        s.append("@javax.annotation.processing.Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\n");
        s.append("public final class ").append(simple).append(" implements ").append(type.getQualifiedName()).append(" {\n");
        if (!fields.isEmpty()) {
            s.append("\n");
            fields.forEach(s::append);
        }
        for (String method : methods) {
            s.append("\n").append(method);
        }
        for (String helper : helpers) {
            s.append("\n").append(helper);
        }
        s.append("}\n");
        return s.toString();
    }

    private void write(TypeElement type, String impl, String source) {
        try {
            var file = env.getFiler().createSourceFile(impl, type);
            try (java.io.Writer writer = file.openWriter()) {
                writer.write(source);
            }
        } catch (IOException e) {
            env.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR, "Cannot write " + impl + ": " + e.getMessage(), type);
        }
    }
}
