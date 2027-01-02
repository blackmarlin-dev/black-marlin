package dev.blackmarlin.processor;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;
import javax.tools.JavaFileObject;

/**
 * {@code @Admin} classes (ADR 0098): checks what they name against the entity, and writes each one's
 * {@code <Admin>_Screen}, which builds the screen from the entity's repository and metamodel.
 */
final class AdminClasses {

    static final String ADMIN = "dev.blackmarlin.admin.Admin";
    static final String SCREENS = "dev.blackmarlin.admin.AdminScreens";
    private static final String MASK = "dev.blackmarlin.core.json.Mask";
    private static final String FIELD = "dev.blackmarlin.admin.AdminField";
    /** Columns the list shows when the class doesn't say. */
    private static final int DEFAULT_COLUMNS = 6;
    private static final String IMPORTS = "\u0000imports\u0000";

    /** A screen the wiring adds: its path name, and the class whose {@code of(repository)} builds it. */
    record Screen(String name, String factory) {
    }

    private final ProcessingEnvironment env;
    private final Set<String> written = new LinkedHashSet<>();

    AdminClasses(ProcessingEnvironment env) {
        this.env = env;
    }

    static boolean isAdmin(Element element) {
        return ScheduledJobs.annotation(element, ADMIN) != null;
    }

    static final String SECTION = "dev.blackmarlin.admin.AdminSection";
    static final String SECTION_SCREEN = "dev.blackmarlin.admin.AdminSectionScreen";

    /** A section the wiring builds: its path name and its name for staff. */
    record Section(String name, String label) {
    }

    /** Whether {@code @Admin} leaves {@code entity} out, so the class's own code gives the rows. */
    boolean namesNoEntity(TypeElement admin) {
        Object value = value(ScheduledJobs.annotation(admin, ADMIN), "entity");
        return value == null || value instanceof TypeMirror type && type.getKind() == javax.lang.model.type.TypeKind.VOID;
    }

    /** Whether {@code admin} implements {@code AdminSection}. */
    boolean implementsSection(TypeElement admin) {
        TypeElement section = env.getElementUtils().getTypeElement(SECTION);
        return section != null && env.getTypeUtils().isAssignable(admin.asType(), env.getTypeUtils().erasure(section.asType()));
    }

    /**
     * Checks a section class: it implements {@code AdminSection}, and names no entity columns.
     *
     * @return its name and label, or null after reporting what's wrong through {@code fail}
     */
    Section section(TypeElement admin, BiConsumer<Element, String> fail) {
        String simple = admin.getSimpleName().toString();
        AnnotationMirror mirror = ScheduledJobs.annotation(admin, ADMIN);
        boolean ok = true;
        if (!implementsSection(admin)) {
            fail.accept(admin, "@Admin on " + simple + " names no entity, so " + simple + " must give the rows itself."
                + " Name the record it shows, such as @Admin(entity = Order.class), or implement AdminSection.");
            return null;
        }
        for (String key : List.of("list", "search")) {
            if (!strings(mirror, key).isEmpty()) {
                fail.accept(admin, "@Admin(" + key + " = ...) on " + simple + " names an entity's components, but " + simple
                    + " is an AdminSection, whose columns() and searchable() say what the list shows. Remove " + key + ".");
                ok = false;
            }
        }
        String base = simple.endsWith("Admin") && simple.length() > "Admin".length()
            ? simple.substring(0, simple.length() - "Admin".length()) : simple;
        String name = words(base).toLowerCase(Locale.ROOT).replace(' ', '-');
        String label = string(mirror, "label");
        if (label.isEmpty()) {
            label = humanize(words(base));
        }
        return ok ? new Section(name, label) : null;
    }

    /** The entity {@code @Admin(entity = ...)} names, or null when it isn't a record. */
    TypeElement entity(TypeElement admin) {
        AnnotationMirror mirror = ScheduledJobs.annotation(admin, ADMIN);
        Object value = value(mirror, "entity");
        if (value instanceof DeclaredType declared && declared.asElement() instanceof TypeElement type
            && type.getKind() == ElementKind.RECORD) {
            return type;
        }
        return null;
    }

    /**
     * Checks {@code admin} against its entity and writes its screen class once.
     *
     * @return the screen, or null after reporting what's wrong through {@code fail}
     */
    Screen screen(TypeElement admin, TypeElement entityType, RepositoryGenerator.AdminEntity entity,
                  BiConsumer<Element, String> fail) {
        String where = "@Admin on " + admin.getSimpleName();
        String simpleEntity = entityType.getSimpleName().toString();
        AnnotationMirror mirror = ScheduledJobs.annotation(admin, ADMIN);
        Map<String, RepositoryGenerator.AdminColumn> byName = new java.util.LinkedHashMap<>();
        entity.columns().forEach(c -> byName.put(c.name(), c));
        List<RepositoryGenerator.AdminColumn> shown = entity.columns().stream().filter(c -> !c.hidden()).toList();
        String choices = shown.stream().map(RepositoryGenerator.AdminColumn::name).collect(Collectors.joining(", "));
        RepositoryGenerator.AdminColumn id = entity.columns().stream().filter(RepositoryGenerator.AdminColumn::id)
            .findFirst().orElse(null);
        String parseId = id == null ? null : switch (boxed(id.type())) {
            case "java.util.UUID" -> "java.util.UUID::fromString";
            case "java.lang.Long" -> "java.lang.Long::valueOf";
            case "java.lang.Integer" -> "java.lang.Integer::valueOf";
            case "java.lang.String" -> "java.util.function.Function.identity()";
            default -> null;
        };
        boolean ok = true;
        if (parseId == null) {
            fail.accept(admin, where + " shows " + simpleEntity + ", whose id is a " + (id == null ? "missing" : id.type())
                + ". The admin reads ids from the path as a UUID, Long, Integer or String: give " + simpleEntity
                + " one of those, or remove " + admin.getSimpleName() + ".");
            ok = false;
        }

        List<String> list = strings(mirror, "list");
        Set<String> seen = new LinkedHashSet<>();
        for (String name : list) {
            RepositoryGenerator.AdminColumn column = byName.get(name);
            if (column == null) {
                fail.accept(admin, where + " lists " + MarlinProcessor.q(name) + ", which isn't a component of " + simpleEntity
                    + ". Use one of: " + choices + ".");
                ok = false;
            } else if (column.hidden()) {
                fail.accept(admin, where + " lists " + MarlinProcessor.q(name) + ", which is " + simpleEntity + "'s tenant or"
                    + " deleted-at column; the admin scopes by those and doesn't show them. Remove it from list.");
                ok = false;
            } else if (!seen.add(name)) {
                fail.accept(admin, where + " lists " + MarlinProcessor.q(name) + " twice. Keep one.");
                ok = false;
            }
        }
        List<String> search = strings(mirror, "search");
        for (String name : search) {
            RepositoryGenerator.AdminColumn column = byName.get(name);
            String text = shown.stream().filter(AdminClasses::searchable).map(RepositoryGenerator.AdminColumn::name)
                .collect(Collectors.joining(", "));
            String instead = text.isEmpty() ? simpleEntity + " has no text columns to search, so leave search out."
                : "Search text columns, such as " + text + ".";
            if (column == null || column.hidden()) {
                fail.accept(admin, where + " searches " + MarlinProcessor.q(name) + ", which isn't a component of "
                    + simpleEntity + ". " + instead);
                ok = false;
            } else if (column.encrypted()) {
                fail.accept(admin, where + " searches " + MarlinProcessor.q(name) + ", which is @Encrypt, so the database"
                    + " can't look inside it. Remove it from search. " + instead);
                ok = false;
            } else if (!searchable(column)) {
                fail.accept(admin, where + " searches " + MarlinProcessor.q(name) + ", but search matches text and "
                    + simpleEntity + "." + name + " is a " + MarlinProcessor.simple(column.type().toString()) + ". " + instead);
                ok = false;
            }
        }
        if (!ok) {
            return null;
        }
        if (list.isEmpty()) {
            list = shown.stream().filter(c -> !c.json() && !c.encrypted() && !c.type().toString().equals("byte[]"))
                .limit(DEFAULT_COLUMNS).map(RepositoryGenerator.AdminColumn::name).toList();
        }

        String name = entity.table();
        String label = string(mirror, "label");
        if (label.isEmpty()) {
            label = humanize(name.replace('_', ' '));
        }
        String factory = factoryName(admin);
        if (written.add(factory) && env.getElementUtils().getTypeElement(factory) == null) {
            write(admin, factory, source(admin, factory, entityType, entity, shown, id, parseId, list, Set.copyOf(search),
                name, label));
        }
        return new Screen(name, factory);
    }

    private static boolean searchable(RepositoryGenerator.AdminColumn column) {
        return column.queryable() && column.type().toString().equals("java.lang.String");
    }

    private String source(TypeElement admin, String factory, TypeElement entityType, RepositoryGenerator.AdminEntity entity,
                          List<RepositoryGenerator.AdminColumn> shown, RepositoryGenerator.AdminColumn id, String parseId,
                          List<String> list, Set<String> search, String name, String label) {
        String pkg = env.getElementUtils().getPackageOf(admin).getQualifiedName().toString();
        String screenClass = MarlinProcessor.simple(factory);
        // Imported by simple name where that's unambiguous; anything that would clash stays qualified.
        Names names = new Names(pkg, screenClass);
        String e = names.use(entityType.getQualifiedName().toString());
        String meta = names.use(entity.meta());
        String screen = names.use("dev.blackmarlin.admin.AdminScreen");
        String field = names.use(FIELD);
        String kindType = names.use(FIELD + ".Kind");
        String crud = names.use("dev.blackmarlin.data.CrudRepository");
        boolean masks = shown.stream().anyMatch(c -> !c.encrypted() && ScheduledJobs.annotation(c.element(), MASK) != null);
        String mask = masks ? names.use(MASK) : MASK;
        String idType = names.use(boxed(id.type()));
        String entityName = entityType.getQualifiedName().toString();

        StringBuilder s = new StringBuilder();
        if (!pkg.isEmpty()) {
            s.append("package ").append(pkg).append(";\n\n");
        }
        s.append(IMPORTS);
        s.append("/**\n * The admin screen {@link ").append(admin.getSimpleName()).append("} describes: ")
            .append(entityType.getSimpleName()).append(" rows, read through\n * their repository. Generated by Black"
                + " Marlin from the @Admin class and the record.\n */\n");
        s.append("@Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\n");
        s.append("public final class ").append(screenClass).append(" {\n\n");
        s.append("    private ").append(screenClass).append("() {\n    }\n\n");
        s.append("    public static ").append(screen).append('<').append(e).append(", ").append(idType).append("> of(")
            .append(crud).append('<').append(e).append(", ").append(idType).append("> repository) {\n");
        s.append("        return ").append(screen).append(".<").append(e).append(", ").append(idType).append(">builder(")
            .append(MarlinProcessor.q(name)).append(", ").append(MarlinProcessor.q(label)).append(", repository,\n")
            .append("                ").append(parseId.replace(boxed(id.type()) + "::", idType + "::")).append(", ").append(e)
            .append("::").append(id.name()).append(")\n");
        for (RepositoryGenerator.AdminColumn c : shown) {
            String kind = kind(c);
            s.append("            .field(").append(field).append(".<").append(e).append(">of(").append(MarlinProcessor.q(c.name()))
                .append(", ").append(kindType).append('.').append(kind).append(", ").append(e).append("::").append(c.name())
                .append(")\n                .label(").append(MarlinProcessor.q(humanize(words(c.name())))).append(")");
            if (c.encrypted()) {
                s.append(".encrypted()");
            } else {
                if (c.sortable()) {
                    s.append(".sortBy(").append(meta).append('.').append(c.name()).append(")");
                }
                if (search.contains(c.name())) {
                    s.append(".searchBy(").append(meta).append('.').append(c.name()).append(")");
                }
                if (c.queryable() && (kind.equals("ENUM") || kind.equals("BOOLEAN"))) {
                    s.append(".filterBy(").append(meta).append('.').append(c.name()).append(")");
                }
                if (kind.equals("ENUM")) {
                    String type = c.type().toString();
                    // An enum nested in the record reads as Order.Status.
                    String option = type.startsWith(entityName + ".") ? e + type.substring(entityName.length()) : names.use(type);
                    s.append(".options(").append(option).append(".values())");
                }
                AnnotationMirror masked = ScheduledJobs.annotation(c.element(), MASK);
                if (masked != null) {
                    s.append("\n                .masked(").append(mask).append(".Style.").append(value(masked, "style")).append(", ")
                        .append(value(masked, "keepFirst")).append(", ").append(value(masked, "keepLast")).append(", ")
                        .append(MarlinProcessor.q(String.valueOf(value(masked, "unless")))).append(")");
                }
            }
            s.append(")\n");
        }
        s.append("            .list(").append(list.stream().map(MarlinProcessor::q).collect(Collectors.joining(", "))).append(")\n");
        RepositoryGenerator.AdminColumn created = shown.stream().filter(c -> c.createdAt() && c.sortable()).findFirst()
            .orElse(null);
        s.append("            .sort(").append(MarlinProcessor.q(created != null ? created.name() : id.name())).append(", ")
            .append(created != null).append(")\n");
        s.append("            .build();\n    }\n}\n");
        // The imports are known once the body has chosen its names.
        StringBuilder imports = new StringBuilder();
        names.imports().forEach(i -> imports.append("import ").append(i).append(";\n"));
        imports.append("import javax.annotation.processing.Generated;\n\n");
        return s.toString().replace(IMPORTS, imports);
    }

    /** The simple names a generated file imports, so its code reads as code someone would write. */
    private static final class Names {
        private final String pkg;
        private final Map<String, String> bySimple = new java.util.HashMap<>();
        private final java.util.TreeSet<String> imports = new java.util.TreeSet<>();

        Names(String pkg, String own) {
            this.pkg = pkg;
            bySimple.put(own, pkg.isEmpty() ? own : pkg + "." + own);
            bySimple.put("Generated", "javax.annotation.processing.Generated");
        }

        /** The name to write for {@code qualified}: its simple name once imported, or itself. */
        String use(String qualified) {
            if (qualified.startsWith("java.lang.") && qualified.indexOf('.', "java.lang.".length()) < 0) {
                return MarlinProcessor.simple(qualified);
            }
            String simple = MarlinProcessor.simple(qualified);
            String taken = bySimple.putIfAbsent(simple, qualified);
            if (taken != null && !taken.equals(qualified)) {
                return qualified;
            }
            String owner = qualified.substring(0, Math.max(0, qualified.length() - simple.length() - 1));
            if (!owner.equals(pkg)) {
                imports.add(qualified);
            }
            return simple;
        }

        java.util.Set<String> imports() {
            return imports;
        }
    }

    private String kind(RepositoryGenerator.AdminColumn c) {
        if (c.id()) {
            return "ID";
        }
        if (c.json()) {
            return "JSON";
        }
        String type = boxed(c.type());
        if (c.type() instanceof DeclaredType declared && declared.asElement().getKind() == ElementKind.ENUM) {
            return "ENUM";
        }
        return switch (type) {
            case "byte[]" -> "BYTES";
            case "java.lang.Boolean" -> "BOOLEAN";
            case "java.lang.Integer", "java.lang.Long", "java.lang.Short", "java.lang.Byte", "java.lang.Double",
                 "java.lang.Float", "java.math.BigDecimal", "java.math.BigInteger" -> "NUMBER";
            case "java.time.LocalDate" -> "DATE";
            case "java.time.Instant", "java.time.LocalDateTime", "java.time.OffsetDateTime", "java.time.ZonedDateTime" ->
                "DATETIME";
            case "java.time.LocalTime" -> "TIME";
            default -> "TEXT";
        };
    }

    /** {@code Outer.OrderAdmin} gives {@code Outer_OrderAdmin_Screen} beside it. */
    private String factoryName(TypeElement admin) {
        String pkg = env.getElementUtils().getPackageOf(admin).getQualifiedName().toString();
        String binary = admin.getQualifiedName().toString().substring(pkg.isEmpty() ? 0 : pkg.length() + 1);
        return (pkg.isEmpty() ? "" : pkg + ".") + binary.replace('.', '_') + "_Screen";
    }

    private void write(TypeElement origin, String name, String source) {
        try {
            JavaFileObject file = env.getFiler().createSourceFile(name, origin);
            try (Writer out = file.openWriter()) {
                out.write(source);
            }
        } catch (IOException e) {
            env.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR, "Couldn't write " + name + ": " + e.getMessage()
                + ". Check the build's generated-sources folder is writable, then build again.", origin);
        }
    }

    private String boxed(TypeMirror type) {
        return type.getKind().isPrimitive() ? env.getTypeUtils().boxedClass((javax.lang.model.type.PrimitiveType) type)
            .getQualifiedName().toString() : type.toString();
    }

    /** {@code createdAt} gives {@code created at}; {@code id} gives {@code ID}. */
    static String words(String camel) {
        if (camel.equals("id")) {
            return "ID";
        }
        String spaced = camel.replaceAll("([a-z0-9])([A-Z])", "$1 $2").replaceAll("([A-Z]+)([A-Z][a-z])", "$1 $2");
        StringBuilder out = new StringBuilder();
        for (String word : spaced.split(" ")) {
            if (!out.isEmpty()) {
                out.append(' ');
            }
            // Keep acronyms such as URL; lower the rest.
            out.append(word.length() > 1 && word.equals(word.toUpperCase(Locale.ROOT)) ? word : word.toLowerCase(Locale.ROOT));
        }
        return out.toString().replaceAll("\\bid\\b", "ID");
    }

    static String humanize(String words) {
        return words.isEmpty() ? words : Character.toUpperCase(words.charAt(0)) + words.substring(1);
    }

    private Object value(AnnotationMirror mirror, String key) {
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> entry
            : env.getElementUtils().getElementValuesWithDefaults(mirror).entrySet()) {
            if (entry.getKey().getSimpleName().contentEquals(key)) {
                Object v = entry.getValue().getValue();
                return v instanceof javax.lang.model.element.VariableElement constant ? constant.getSimpleName() : v;
            }
        }
        return null;
    }

    private String string(AnnotationMirror mirror, String key) {
        Object v = value(mirror, key);
        return v == null ? "" : v.toString().strip();
    }

    @SuppressWarnings("unchecked")
    private List<String> strings(AnnotationMirror mirror, String key) {
        Object v = value(mirror, key);
        List<String> out = new ArrayList<>();
        if (v instanceof List<?> values) {
            for (AnnotationValue value : (List<? extends AnnotationValue>) values) {
                String one = String.valueOf(value.getValue()).strip();
                if (!one.isEmpty()) {
                    out.add(one);
                }
            }
        }
        return out;
    }
}
