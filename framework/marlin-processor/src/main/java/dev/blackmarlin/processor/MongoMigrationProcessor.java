package dev.blackmarlin.processor;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.NestingKind;
import javax.lang.model.element.TypeElement;
import javax.lang.model.util.ElementFilter;
import javax.tools.FileObject;
import javax.tools.StandardLocation;

/** Generates a service registration for each Mongo migration and its compiled-class checksum call. */
final class MongoMigrationProcessor {
    static final String ANNOTATION = "dev.blackmarlin.mongo.Migration";
    private static final String MIGRATION = "dev.blackmarlin.mongo.MongoMigration";
    private static final String DEFINITION = "dev.blackmarlin.mongo.MongoMigrationDefinition";
    private static final String PROVIDER = "dev.blackmarlin.mongo.MongoMigrationProvider";
    private final ProcessingEnvironment environment;
    private final Map<Integer, String> versions = new HashMap<>();
    private final Set<String> seen = new HashSet<>();
    private final List<String> providers = new ArrayList<>();
    private boolean serviceWritten;

    MongoMigrationProcessor(ProcessingEnvironment environment) {
        this.environment = environment;
    }

    void collect(RoundEnvironment round, BiConsumer<Element, String> error) {
        TypeElement annotation = environment.getElementUtils().getTypeElement(ANNOTATION);
        if (annotation == null) {
            return;
        }
        for (Element element : round.getElementsAnnotatedWith(annotation)) {
            if (!(element instanceof TypeElement type)) {
                error.accept(element, "@Migration goes on a public class. Move it from " + element.getSimpleName()
                    + " to a top-level migration class.");
                continue;
            }
            String qualified = type.getQualifiedName().toString();
            if (!seen.add(qualified)) {
                continue;
            }
            Integer version = version(type, error);
            String description = description(type, error);
            if (!validClass(type, error)) {
                continue;
            }
            if (version == null || description == null) {
                continue;
            }
            String previous = versions.putIfAbsent(version, qualified);
            if (previous != null) {
                error.accept(type, "Mongo migration version " + version + " is already used by " + previous
                    + ". Give " + type.getSimpleName() + " the next unused version.");
                continue;
            }
            String provider = providerName(type);
            if (generateProvider(type, provider, version, description, error)) {
                String packageName = environment.getElementUtils().getPackageOf(type).getQualifiedName().toString();
                providers.add(packageName.isEmpty() ? provider : packageName + "." + provider);
            }
        }
    }

    void writeService(BiConsumer<Element, String> error) {
        if (serviceWritten || providers.isEmpty()) {
            return;
        }
        serviceWritten = true;
        try {
            FileObject services = environment.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "",
                "META-INF/services/" + PROVIDER);
            try (Writer writer = services.openWriter()) {
                for (String provider : providers) {
                    writer.write(provider);
                    writer.write("\n");
                }
            }
        } catch (IOException failure) {
            error.accept(null, "Cannot register Mongo migrations: " + failure.getMessage()
                + ". Clean and rebuild the project so the generated service file can be written.");
        }
    }

    private Integer version(TypeElement type, BiConsumer<Element, String> error) {
        Object value = annotationValues(type).get("version");
        if (!(value instanceof Number number) || number.intValue() < 1) {
            error.accept(type, "@Migration version must be a positive integer. Give " + type.getSimpleName()
                + " the next unused version, starting at 1.");
            return null;
        }
        return number.intValue();
    }

    private String description(TypeElement type, BiConsumer<Element, String> error) {
        Object value = annotationValues(type).get("description");
        if (!(value instanceof String description) || description.isBlank()) {
            error.accept(type, "@Migration description must not be blank. Describe the database change on "
                + type.getSimpleName() + ".");
            return null;
        }
        return description;
    }

    private Map<String, Object> annotationValues(TypeElement type) {
        for (AnnotationMirror mirror : type.getAnnotationMirrors()) {
            if (mirror.getAnnotationType().toString().equals(ANNOTATION)) {
                Map<String, Object> values = new HashMap<>();
                environment.getElementUtils().getElementValuesWithDefaults(mirror).forEach((method, value) ->
                    values.put(method.getSimpleName().toString(), value.getValue()));
                return values;
            }
        }
        return Map.of();
    }

    private boolean validClass(TypeElement type, BiConsumer<Element, String> error) {
        if (type.getKind() != ElementKind.CLASS || type.getNestingKind() != NestingKind.TOP_LEVEL
            || !type.getModifiers().contains(Modifier.PUBLIC) || type.getModifiers().contains(Modifier.ABSTRACT)
            || !type.getTypeParameters().isEmpty()) {
            error.accept(type, "@Migration needs a public, concrete, top-level, non-generic class. Make "
                + type.getSimpleName() + " public and give it no type parameters.");
            return false;
        }
        TypeElement migration = environment.getElementUtils().getTypeElement(MIGRATION);
        if (migration == null || !environment.getTypeUtils().isAssignable(type.asType(), migration.asType())) {
            error.accept(type, "@Migration class " + type.getSimpleName() + " must implement MongoMigration. Add `implements"
                + " MongoMigration` and its `migrate(MongoDatabase database)` method.");
            return false;
        }
        List<ExecutableElement> constructors = ElementFilter.constructorsIn(type.getEnclosedElements());
        boolean publicNoArgs = constructors.isEmpty() || constructors.stream().anyMatch(constructor ->
            constructor.getParameters().isEmpty() && constructor.getModifiers().contains(Modifier.PUBLIC));
        if (!publicNoArgs) {
            error.accept(type, "Mongo migration " + type.getSimpleName() + " needs a public no-argument constructor."
                + " Add `public " + type.getSimpleName() + "() {}`.");
            return false;
        }
        return true;
    }

    private boolean generateProvider(TypeElement migration, String providerName, int version, String description,
                                     BiConsumer<Element, String> error) {
        String packageName = environment.getElementUtils().getPackageOf(migration).getQualifiedName().toString();
        String qualifiedProvider = packageName.isEmpty() ? providerName : packageName + "." + providerName;
        String migrationName = migration.getQualifiedName().toString();
        String source = (packageName.isEmpty() ? "" : "package " + packageName + ";\n\n")
            + "public final class " + providerName + " implements " + PROVIDER + " {\n"
            + "    @Override\n"
            + "    public java.util.List<" + DEFINITION + "> migrations() {\n"
            + "        return java.util.List.of(new " + DEFINITION + "(" + version + ", " + quote(description) + ", "
            + DEFINITION + ".checksum(" + migrationName + ".class), new " + migrationName + "()));\n"
            + "    }\n"
            + "}\n";
        try {
            try (Writer writer = environment.getFiler().createSourceFile(qualifiedProvider, migration).openWriter()) {
                writer.write(source);
            }
            return true;
        } catch (IOException failure) {
            error.accept(migration, "Cannot generate the Mongo migration registration for " + migration.getSimpleName()
                + ": " + failure.getMessage() + ". Rename the migration if its generated registration name collides, then rebuild.");
            return false;
        }
    }

    private static String providerName(TypeElement type) {
        String name = type.getSimpleName() + "_MongoMigrationProvider_" + hash(type.getQualifiedName().toString()).substring(0, 8);
        return name;
    }

    private static String hash(String value) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is missing from this JDK", impossible);
        }
    }

    private static String quote(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\%03o", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }
}
