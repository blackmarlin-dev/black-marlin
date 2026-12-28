package dev.blackmarlin.processor;

import java.io.IOException;
import java.io.Writer;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;

/**
 * Generates {@code <Record>_Config} for each {@code @Config} record: a readable reader that converts
 * every key, applies {@code @Default}s, runs the validation annotations and reports unknown keys,
 * through core's {@code ConfigRead}. Also describes each record's keys for marlin-metadata.json.
 */
final class ConfigRecordGenerator {

    static final String CONFIG = "dev.blackmarlin.annotations.Config";
    static final String DEFAULT = "dev.blackmarlin.annotations.Default";
    static final String LIVE = "dev.blackmarlin.core.config.Live";
    private static final Pattern PREFIX = Pattern.compile("[a-z][a-z0-9]*(-[a-z0-9]+)*(\\.[a-z][a-z0-9]*(-[a-z0-9]+)*)*");
    private static final String SUPPORTED = "String, int, long, double, boolean (or their boxes), BigDecimal, an enum, Duration,"
        + " URI, Path, LocalTime, ZoneId or Secret; Optional, List or Set of those; Map<String, ...> of those; or a record of its own keys";
    private static final Map<String, String[]> SCALARS = new LinkedHashMap<>();

    static {
        // type → {converter constant, display}
        SCALARS.put("java.lang.String", new String[] {"STRING", "String"});
        SCALARS.put("int", new String[] {"INT", "int"});
        SCALARS.put("java.lang.Integer", new String[] {"INT", "int"});
        SCALARS.put("long", new String[] {"LONG", "long"});
        SCALARS.put("java.lang.Long", new String[] {"LONG", "long"});
        SCALARS.put("double", new String[] {"DOUBLE", "double"});
        SCALARS.put("java.lang.Double", new String[] {"DOUBLE", "double"});
        SCALARS.put("boolean", new String[] {"BOOLEAN", "boolean"});
        SCALARS.put("java.lang.Boolean", new String[] {"BOOLEAN", "boolean"});
        SCALARS.put("java.math.BigDecimal", new String[] {"BIG_DECIMAL", "BigDecimal"});
        SCALARS.put("java.time.Duration", new String[] {"DURATION", "Duration"});
        SCALARS.put("java.net.URI", new String[] {"URI_TYPE", "URI"});
        SCALARS.put("java.nio.file.Path", new String[] {"PATH", "Path"});
        SCALARS.put("java.time.LocalTime", new String[] {"LOCAL_TIME", "LocalTime"});
        SCALARS.put("java.time.ZoneId", new String[] {"ZONE_ID", "ZoneId"});
        SCALARS.put("dev.blackmarlin.core.config.Secret", new String[] {"SECRET", "Secret"});
    }

    /** A converter expression and how the type reads to people. */
    private record Scalar(String converter, String display, String type, List<String> choices) {
    }

    /** One key a record reads, for KEYS and the metadata. */
    private record Key(String key, String type, String shape, String defaultValue, boolean required, String description, boolean live) {
        String java() {
            return "new ConfigKey(" + MarlinProcessor.q(key) + ", " + MarlinProcessor.q(type) + ", ConfigKey.Shape." + shape + ", "
                + (defaultValue == null ? "null" : MarlinProcessor.q(defaultValue)) + ", " + required + ", "
                + MarlinProcessor.q(description) + ", " + live + ")";
        }

        String json() {
            return "{\"key\":" + MarlinProcessor.q(key) + ",\"type\":" + MarlinProcessor.q(type) + ",\"shape\":"
                + MarlinProcessor.q(shape.toLowerCase(Locale.ROOT)) + ",\"default\":"
                + (defaultValue == null ? "null" : MarlinProcessor.q(defaultValue)) + ",\"required\":" + required
                + ",\"description\":" + MarlinProcessor.q(description) + ",\"live\":" + live
                + ",\"secret\":" + (type.equals("Secret") || type.endsWith("<Secret>")) + "}";
        }
    }

    private final ProcessingEnvironment env;
    private final Validation validation;
    private final Set<String> done = new HashSet<>();
    private final Map<String, TypeElement> prefixes = new TreeMap<>();
    private final Map<String, String> metadata = new TreeMap<>();

    ConfigRecordGenerator(ProcessingEnvironment env, Validation validation) {
        this.env = env;
        this.validation = validation;
    }

    static boolean applies(TypeElement type) {
        return MarlinProcessor.annotationOn(type, CONFIG) != null;
    }

    /** {@code com.acme.Shop.PaymentsConfig} → {@code com.acme.Shop_PaymentsConfig_Config}. */
    String readerName(TypeElement record) {
        String pkg = env.getElementUtils().getPackageOf(record).getQualifiedName().toString();
        String qualified = record.getQualifiedName().toString();
        String local = pkg.isEmpty() ? qualified : qualified.substring(pkg.length() + 1);
        return (pkg.isEmpty() ? "" : pkg + ".") + local.replace('.', '_') + "_Config";
    }

    /** Record → the modules whose config lists it; the first one owns it. */
    private Map<String, List<String>> owners = Map.of();

    /** Sets where each scoped record belongs, before readers are written. */
    void owners(Map<String, List<String>> owners) {
        this.owners = owners;
    }

    /** The module that owns {@code record}, or empty when any module can ask for it. */
    private String owner(String record) {
        List<String> list = owners.get(record);
        return list == null || list.isEmpty() ? "" : list.getFirst();
    }

    /** The JSON for marlin-metadata.json's {@code config} list. */
    List<String> metadata() {
        return List.copyOf(metadata.values());
    }

    /** Checks a {@code @Config} type and writes its reader; reports errors naming the fix. */
    void ensure(TypeElement record, Validation.Reporter reporter) {
        String name = record.getQualifiedName().toString();
        if (!done.add(name)) {
            return;
        }
        if (record.getKind() != ElementKind.RECORD) {
            reporter.error(record, "@Config goes on a record: `public record " + record.getSimpleName()
                + "(URI gatewayUrl, Duration timeout) {}`. Change " + record.getSimpleName() + " to a record.");
            return;
        }
        if (record.getModifiers().contains(Modifier.PRIVATE)) {
            reporter.error(record, record.getSimpleName() + " is private, so its generated reader can't build it. Make it"
                + " package-private or public.");
            return;
        }
        String prefix = (String) annotationValue(MarlinProcessor.annotationOn(record, CONFIG), "value");
        if (prefix == null || !PREFIX.matcher(prefix).matches()) {
            reporter.error(record, "@Config(" + MarlinProcessor.q(prefix == null ? "" : prefix) + ") isn't a valid prefix. Use lowercase"
                + " words separated by dots or hyphens, such as \"payments\" or \"shop.checkout\".");
            return;
        }
        for (Map.Entry<String, TypeElement> other : prefixes.entrySet()) {
            String o = other.getKey();
            if (o.equals(prefix)) {
                reporter.error(record, other.getValue().getSimpleName() + " already reads @Config(\"" + prefix + "\"). Give "
                    + record.getSimpleName() + " another prefix, or merge the two records.");
                return;
            }
            if (prefix.startsWith(o + ".") || o.startsWith(prefix + ".")) {
                boolean inner = prefix.startsWith(o + ".");
                TypeElement outerRecord = inner ? other.getValue() : record;
                TypeElement innerRecord = inner ? record : other.getValue();
                reporter.error(record, "@Config(\"" + prefix + "\") overlaps @Config(\"" + o + "\") on " + other.getValue().getSimpleName()
                    + ", so each would report the other's keys as unknown. Make " + innerRecord.getSimpleName()
                    + " a component of " + outerRecord.getSimpleName() + " without @Config, or give it its own prefix.");
                return;
            }
        }
        prefixes.put(prefix, record);

        List<Key> keys = new ArrayList<>();
        Map<String, String> patternFields = new LinkedHashMap<>();
        List<String> methods = new ArrayList<>();
        List<String> body = new ArrayList<>();
        List<String> updates = new ArrayList<>();
        boolean ok = readRecord(record, prefix, "", keys, patternFields, methods, body, updates, reporter, new ArrayList<>(List.of(name)));
        if (!ok) {
            return;
        }
        metadata.put(prefix, "{\"record\":" + MarlinProcessor.q(name) + ",\"prefix\":" + MarlinProcessor.q(prefix)
            + (owner(name).isEmpty() ? "" : ",\"module\":" + MarlinProcessor.q(owner(name))) + ",\"keys\":["
            + String.join(",", keys.stream().map(Key::json).toList()) + "]}");
        write(record, prefix, keys, patternFields, methods, body, updates);
    }

    /**
     * Adds the lines that read {@code record}'s components into {@code body} (the top level) or a
     * {@code readX} method (nested records). Returns false after reporting a problem.
     */
    private boolean readRecord(TypeElement record, String prefix, String methodPath, List<Key> keys, Map<String, String> patternFields,
                               List<String> methods, List<String> body, List<String> updates, Validation.Reporter reporter,
                               List<String> path) {
        boolean ok = true;
        Map<String, String> docs = paramDocs(record);
        List<String> args = new ArrayList<>();
        List<String> checks = new ArrayList<>();
        Set<String> locals = new HashSet<>(Set.of("in", "out", "config"));
        for (RecordComponentElement component : record.getRecordComponents()) {
            String field = component.getSimpleName().toString();
            String key = prefix + "." + kebab(field);
            String local = locals.contains(field) ? field + "Value" : field;
            locals.add(local);
            args.add(local);
            String where = record.getSimpleName() + "." + field;
            TypeMirror type = component.asType();
            boolean live = erasedName(type).equals(LIVE);
            if (live) {
                TypeMirror held = typeArgument(type, 0);
                if (held == null || nestedRecord(held) != null) {
                    reporter.error(component, where + " is a " + display(type) + "; Live holds one value, not a record. Make the"
                        + " components of " + (held == null ? "the record" : display(held)) + " Live instead.");
                    ok = false;
                    continue;
                }
                type = held;
                args.set(args.size() - 1, "Live.of(" + local + ")");
                updates.add("        changes.set(current." + field + "(), fresh." + field + "().get());");
            }
            String defaultValue = (String) annotationValue(MarlinProcessor.annotationOn(component, DEFAULT), "value");
            String description = docs.getOrDefault(field, "");

            String container = containerOf(type);
            if (container != null) {
                TypeMirror item = typeArgument(type, container.equals("Map") ? 1 : 0);
                if (container.equals("Map") && !isString(typeArgument(type, 0))) {
                    reporter.error(component, where + " is a " + display(type) + "; config maps have String keys. Use Map<String, ...>.");
                    ok = false;
                    continue;
                }
                Scalar scalar = item == null ? null : scalar(item);
                if (scalar == null) {
                    reporter.error(component, where + " is a " + display(type) + ", which config can't read. Use " + SUPPORTED + ".");
                    ok = false;
                    continue;
                }
                if (defaultValue != null) {
                    reporter.error(component, where + " is " + (container.equals("Optional") ? "an Optional" : "a " + container)
                        + ", which already reads as " + (container.equals("Optional") ? "empty" : "empty") + " when nothing sets it."
                        + " Remove @Default, or use the plain type " + scalar.display() + " with @Default.");
                    ok = false;
                    continue;
                }
                String method = switch (container) {
                    case "Optional" -> "optional";
                    case "List" -> "list";
                    case "Set" -> "set";
                    default -> "map";
                };
                String shape = switch (container) {
                    case "List", "Set" -> "LIST";
                    case "Map" -> "MAP";
                    default -> "VALUE";
                };
                String shown = container.equals("Optional") ? scalar.display()
                    : container.equals("Map") ? "Map<String, " + scalar.display() + ">" : container + "<" + scalar.display() + ">";
                keys.add(new Key(key, shown, shape, null, false, description, live));
                body.add("        var " + local + " = in." + method + "(" + MarlinProcessor.q(key) + ", " + scalar.converter() + ");");
            } else {
                Scalar scalar = scalar(type);
                if (scalar != null) {
                    if (defaultValue != null && scalar.display().equals("Secret")) {
                        reporter.error(component, where + " is a Secret with @Default, which would put the secret in the source"
                            + " code and the build. Remove @Default and set " + key + " in a secret file, an encrypted"
                            + " secrets-<profile>.yml or the environment (" + envName(key) + "), or use Optional<Secret>.");
                        ok = false;
                        continue;
                    }
                    if (defaultValue != null) {
                        String problem = checkDefault(scalar, defaultValue);
                        if (problem != null) {
                            reporter.error(component, "@Default(" + MarlinProcessor.q(defaultValue) + ") on " + where + " " + problem);
                            ok = false;
                            continue;
                        }
                        body.add("        var " + local + " = in.value(" + MarlinProcessor.q(key) + ", " + MarlinProcessor.q(defaultValue)
                            + ", " + scalar.converter() + ");");
                    } else {
                        body.add("        var " + local + " = in.required(" + MarlinProcessor.q(key) + ", " + scalar.converter() + ");");
                    }
                    keys.add(new Key(key, scalar.display(), "VALUE", defaultValue, defaultValue == null, description, live));
                } else if (nestedRecord(type) instanceof TypeElement nested) {
                    String nestedName = nested.getQualifiedName().toString();
                    if (applies(nested)) {
                        reporter.error(component, where + " is " + nested.getSimpleName() + ", which has its own @Config. Ask for "
                            + nested.getSimpleName() + " in a constructor instead, or remove @Config from it to nest its keys under "
                            + key + ".");
                        ok = false;
                        continue;
                    }
                    if (path.contains(nestedName)) {
                        reporter.error(component, where + " is " + nested.getSimpleName() + ", which contains itself, so its keys would"
                            + " never end. Break the cycle.");
                        ok = false;
                        continue;
                    }
                    if (defaultValue != null) {
                        reporter.error(component, where + " is a nested record, read from the keys under " + key
                            + ". Remove @Default and put defaults on " + nested.getSimpleName() + "'s components.");
                        ok = false;
                        continue;
                    }
                    String nestedMethod = "read" + capitalize(methodPath) + capitalize(field);
                    List<String> nestedBody = new ArrayList<>();
                    List<String> nestedUpdates = new ArrayList<>();
                    path.add(nestedName);
                    boolean nestedOk = readRecord(nested, key, methodPath + capitalize(field), keys, patternFields, methods, nestedBody,
                        nestedUpdates, reporter, path);
                    path.remove(path.size() - 1);
                    if (!nestedOk) {
                        ok = false;
                        continue;
                    }
                    List<String> method = new ArrayList<>();
                    method.add("    private static " + nestedName + " " + nestedMethod + "(ConfigRead in, Violations out) {");
                    method.addAll(nestedBody);
                    methods.add(String.join("\n", method));
                    body.add("        var " + local + " = " + nestedMethod + "(in, out);");
                    if (!nestedUpdates.isEmpty()) {
                        String updateMethod = "update" + capitalize(methodPath) + capitalize(field);
                        List<String> update = new ArrayList<>();
                        update.add("    private static void " + updateMethod + "(" + nestedName + " current, " + nestedName + " fresh,"
                            + " LiveChanges changes) {");
                        update.addAll(nestedUpdates);
                        update.add("    }");
                        methods.add(String.join("\n", update));
                        updates.add("        " + updateMethod + "(current." + field + "(), fresh." + field + "(), changes);");
                    }
                    continue;
                } else {
                    reporter.error(component, where + " is a " + display(type) + ", which config can't read. Use " + SUPPORTED + ".");
                    ok = false;
                    continue;
                }
            }
            List<Validation.Constraint> constraints = validation.constraints(component);
            if (!constraints.isEmpty()) {
                if (!validation.check(component, where, type, constraints, reporter::error)) {
                    ok = false;
                    continue;
                }
                checks.add("        // " + field + ": " + String.join(" ", constraints.stream().map(Validation.Constraint::display).toList()));
                Validation.Patterns patterns = (hint, regexp) -> {
                    String constant = Validation.constantName(hint, patternFields.keySet());
                    patternFields.put(constant, regexp);
                    return constant;
                };
                for (String call : validation.calls("Check", "out", MarlinProcessor.q(key), local, type, constraints, patterns, field)) {
                    checks.add("        " + call);
                }
            }
        }
        body.addAll(checks);
        String construct = "new " + record.getQualifiedName() + "(" + String.join(", ", args) + ")";
        if (methodPath.isEmpty() && path.size() == 1) {
            body.add("        in.finish(out);");
            body.add("        return " + construct + ";");
        } else {
            // Nested: build only when every value is there, so primitives never unbox a null.
            body.add("        return in.ok() ? " + construct + " : null;");
            body.add("    }");
        }
        return ok;
    }

    private void write(TypeElement record, String prefix, List<Key> keys, Map<String, String> patternFields, List<String> methods,
                       List<String> body, List<String> updates) {
        String name = readerName(record);
        String pkg = env.getElementUtils().getPackageOf(record).getQualifiedName().toString();
        String simple = MarlinProcessor.simple(name);
        String type = record.getQualifiedName().toString();
        StringBuilder s = new StringBuilder();
        if (!pkg.isEmpty()) {
            s.append("package ").append(pkg).append(";\n\n");
        }
        s.append("import dev.blackmarlin.core.config.Config;\n");
        s.append("import dev.blackmarlin.core.config.ConfigKey;\n");
        s.append("import dev.blackmarlin.core.config.ConfigRead;\n");
        s.append("import dev.blackmarlin.core.config.ConfigReader;\n");
        s.append("import dev.blackmarlin.core.config.ConfigType;\n");
        if (!updates.isEmpty() || keys.stream().anyMatch(Key::live)) {
            s.append("import dev.blackmarlin.core.config.Live;\n");
            s.append("import dev.blackmarlin.core.config.LiveChanges;\n");
        }
        s.append("import dev.blackmarlin.core.validation.Check;\n");
        s.append("import dev.blackmarlin.core.validation.Violations;\n");
        s.append("import java.util.List;\n");
        s.append("import javax.annotation.processing.Generated;\n\n");
        s.append("/**\n");
        s.append(" * Reads {@link ").append(type).append("} from the config keys under {@code ").append(prefix)
            .append("}, generated by Black Marlin.\n");
        s.append(" * Don't edit this file: change the record and rebuild.\n");
        s.append(" */\n");
        s.append("@Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\n");
        s.append("public final class ").append(simple).append(" implements ConfigReader<").append(type).append("> {\n\n");
        s.append("    /** The reader; generated wiring binds it where a provider asks for the record. */\n");
        s.append("    public static final ").append(simple).append(" READER = new ").append(simple).append("();\n\n");
        s.append("    private static final String PREFIX = ").append(MarlinProcessor.q(prefix)).append(";\n");
        s.append("    private static final List<ConfigKey> KEYS = List.of(\n        ")
            .append(String.join(",\n        ", keys.stream().map(Key::java).toList())).append(");\n");
        patternFields.forEach((constant, regexp) -> s.append("    private static final java.util.regex.Pattern ").append(constant)
            .append(" = java.util.regex.Pattern.compile(").append(MarlinProcessor.q(regexp)).append(");\n"));
        s.append("\n    private ").append(simple).append("() {\n    }\n\n");
        s.append("    @Override\n    public Class<").append(type).append("> type() {\n        return ").append(type).append(".class;\n    }\n\n");
        s.append("    @Override\n    public String prefix() {\n        return PREFIX;\n    }\n\n");
        s.append("    @Override\n    public List<ConfigKey> keys() {\n        return KEYS;\n    }\n\n");
        String owner = owner(record.getQualifiedName().toString());
        if (!owner.isEmpty()) {
            s.append("    @Override\n    public String module() {\n        return ").append(MarlinProcessor.q(owner)).append(";\n    }\n\n");
        }
        s.append("    @Override\n    public ").append(type).append(" read(Config config) {\n");
        s.append("        ConfigRead in = new ConfigRead(config, ").append(MarlinProcessor.q(record.getSimpleName().toString()))
            .append(", PREFIX, KEYS);\n");
        s.append("        Violations out = new Violations();\n");
        for (String line : body) {
            s.append(line).append("\n");
        }
        s.append("    }\n");
        if (!updates.isEmpty()) {
            s.append("\n    @Override\n    public void update(").append(type).append(" current, ").append(type)
                .append(" fresh, LiveChanges changes) {\n");
            for (String line : updates) {
                s.append(line).append("\n");
            }
            s.append("    }\n");
        }
        for (String method : methods) {
            s.append("\n").append(method).append("\n");
        }
        s.append("}\n");
        try {
            var file = env.getFiler().createSourceFile(name, record);
            try (Writer w = file.openWriter()) {
                w.write(s.toString());
            }
        } catch (IOException e) {
            env.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR, "Cannot write " + name + ": " + e.getMessage(), record);
        }
    }

    // ------------------------------------------------------------------ types

    private Scalar scalar(TypeMirror type) {
        String name = type.getKind().isPrimitive() ? type.toString() : erasedName(type);
        String[] known = SCALARS.get(name);
        if (known != null) {
            return new Scalar("ConfigType." + known[0], known[1], name, List.of());
        }
        if (type instanceof DeclaredType declared && declared.asElement().getKind() == ElementKind.ENUM) {
            TypeElement e = (TypeElement) declared.asElement();
            List<String> choices = e.getEnclosedElements().stream().filter(m -> m.getKind() == ElementKind.ENUM_CONSTANT)
                .map(m -> m.getSimpleName().toString().toLowerCase(Locale.ROOT).replace('_', '-')).toList();
            return new Scalar("ConfigType.enumOf(" + e.getQualifiedName() + ".class)", String.join(" | ", choices), name, choices);
        }
        return null;
    }

    private static String containerOf(TypeMirror type) {
        if (!(type instanceof DeclaredType declared)) {
            return null;
        }
        return switch (((TypeElement) declared.asElement()).getQualifiedName().toString()) {
            case "java.util.Optional" -> "Optional";
            case "java.util.List" -> "List";
            case "java.util.Set" -> "Set";
            case "java.util.Map" -> "Map";
            default -> null;
        };
    }

    private static TypeMirror typeArgument(TypeMirror type, int index) {
        if (type instanceof DeclaredType declared && declared.getTypeArguments().size() > index) {
            return declared.getTypeArguments().get(index);
        }
        return null;
    }

    private static boolean isString(TypeMirror type) {
        return type != null && erasedName(type).equals("java.lang.String");
    }

    private static TypeElement nestedRecord(TypeMirror type) {
        if (type instanceof DeclaredType declared && declared.asElement().getKind() == ElementKind.RECORD) {
            return (TypeElement) declared.asElement();
        }
        return null;
    }

    private static String erasedName(TypeMirror type) {
        if (type instanceof DeclaredType declared) {
            return ((TypeElement) declared.asElement()).getQualifiedName().toString();
        }
        return type.toString();
    }

    private static String display(TypeMirror type) {
        return type.getKind() == TypeKind.DECLARED || type.getKind() == TypeKind.ARRAY
            ? type.toString().replaceAll("\\b(?:[a-z_][a-z0-9_]*\\.)+([A-Z])", "$1") : type.toString();
    }

    /** The environment variable that sets a key, as core's Config.variable names it. */
    private static String envName(String key) {
        return key.toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_');
    }

    /** Why a default doesn't convert, or null when it does. */
    private static String checkDefault(Scalar scalar, String text) {
        String t = text.strip();
        try {
            switch (scalar.converter()) {
                case "ConfigType.INT" -> Integer.parseInt(t);
                case "ConfigType.LONG" -> Long.parseLong(t);
                case "ConfigType.DOUBLE" -> Double.parseDouble(t);
                case "ConfigType.BIG_DECIMAL" -> new BigDecimal(t);
                case "ConfigType.BOOLEAN" -> {
                    if (!Set.of("true", "false", "yes", "no", "on", "off").contains(t.toLowerCase(Locale.ROOT))) {
                        return "must be true or false.";
                    }
                }
                case "ConfigType.DURATION" -> {
                    if (!t.toLowerCase(Locale.ROOT).matches("\\d+\\s*(ms|s|m|h)")) {
                        Duration.parse(t);
                    }
                }
                case "ConfigType.URI_TYPE" -> new URI(t);
                case "ConfigType.LOCAL_TIME" -> LocalTime.parse(t);
                case "ConfigType.ZONE_ID" -> ZoneId.of(t);
                default -> {
                    if (!scalar.choices().isEmpty() && !scalar.choices().contains(t.toLowerCase(Locale.ROOT).replace('_', '-'))) {
                        return "must be one of " + String.join(", ", scalar.choices()) + ".";
                    }
                }
            }
            return null;
        } catch (Exception e) {
            return "doesn't convert to " + scalar.display() + switch (scalar.converter()) {
                case "ConfigType.DURATION" -> ". Write it like 500ms, 10s, 2m or PT10S.";
                case "ConfigType.LOCAL_TIME" -> ". Write it like 09:30.";
                case "ConfigType.ZONE_ID" -> ". Write it like Europe/Paris or UTC.";
                default -> ".";
            };
        }
    }

    // ------------------------------------------------------------------ names and docs

    /** {@code gatewayUrl} → {@code gateway-url}; {@code maxRPS} → {@code max-rps}; {@code s3Bucket} → {@code s3-bucket}. */
    static String kebab(String name) {
        return name.replaceAll("([a-z0-9])([A-Z])", "$1-$2").replaceAll("([A-Z])([A-Z][a-z])", "$1-$2").toLowerCase(Locale.ROOT);
    }

    private static String capitalize(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /** The {@code @param name text} lines of a record's Javadoc, joined onto one line each. */
    private Map<String, String> paramDocs(TypeElement record) {
        Map<String, String> out = new LinkedHashMap<>();
        String doc = env.getElementUtils().getDocComment(record);
        if (doc == null) {
            return out;
        }
        String current = null;
        StringBuilder text = new StringBuilder();
        for (String line : doc.split("\n")) {
            String l = line.strip();
            if (l.startsWith("@")) {
                if (current != null) {
                    out.put(current, text.toString().strip());
                }
                current = null;
                text.setLength(0);
                if (l.startsWith("@param ")) {
                    String rest = l.substring("@param ".length()).strip();
                    int space = rest.indexOf(' ');
                    current = space < 0 ? rest : rest.substring(0, space);
                    text.append(space < 0 ? "" : rest.substring(space + 1));
                }
            } else if (current != null) {
                text.append(' ').append(l);
            }
        }
        if (current != null) {
            out.put(current, text.toString().strip());
        }
        return out;
    }

    private static Object annotationValue(AnnotationMirror mirror, String name) {
        if (mirror == null) {
            return null;
        }
        for (var e : mirror.getElementValues().entrySet()) {
            if (e.getKey().getSimpleName().contentEquals(name)) {
                return e.getValue().getValue();
            }
        }
        return null;
    }
}
