package dev.blackmarlin.processor;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.TypeParameterElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.PrimitiveType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.TypeVariable;
import javax.lang.model.type.WildcardType;

/**
 * {@code @Builder} and {@code @With} on records (ADR 0067): writes {@code OrderBuilder} and the
 * {@code OrderWith} interface next to the record, as plain Java that calls its canonical
 * constructor. Nothing here changes the record itself.
 */
final class RecordBuilders {

    static final String BUILDER = "dev.blackmarlin.annotations.Builder";
    static final String WITH = "dev.blackmarlin.annotations.With";
    private static final String NOT_NULL = "dev.blackmarlin.validation.NotNull";
    private static final String DEFAULT = "dev.blackmarlin.annotations.Default";
    private static final String CONFIG = "dev.blackmarlin.annotations.Config";
    private static final Set<String> COLLECTIONS = Set.of("java.util.List", "java.util.Set", "java.util.Map");

    private final ProcessingEnvironment env;
    /** Records handled, by qualified name. */
    private final Set<String> done = new HashSet<>();
    /** Records whose component types weren't resolved yet, retried each round. */
    private final Set<String> pending = new LinkedHashSet<>();

    RecordBuilders(ProcessingEnvironment env) {
        this.env = env;
    }

    void process(RoundEnvironment round, BiConsumer<Element, String> fail) {
        Set<TypeElement> records = new LinkedHashSet<>();
        for (String name : pending) {
            TypeElement type = env.getElementUtils().getTypeElement(name);
            if (type != null) {
                records.add(type);
            }
        }
        pending.clear();
        for (String annotation : List.of(BUILDER, WITH)) {
            TypeElement marker = env.getElementUtils().getTypeElement(annotation);
            if (marker == null) {
                continue;
            }
            for (Element element : round.getElementsAnnotatedWith(marker)) {
                if (element instanceof TypeElement type) {
                    records.add(type);
                }
            }
        }
        for (TypeElement record : records) {
            handle(record, fail, round.processingOver());
        }
    }

    private void handle(TypeElement type, BiConsumer<Element, String> fail, boolean lastRound) {
        String key = type.getQualifiedName().toString();
        if (done.contains(key)) {
            return;
        }
        boolean builder = annotation(type, BUILDER) != null;
        boolean with = annotation(type, WITH) != null;
        String used = builder && with ? "@Builder and @With" : builder ? "@Builder" : "@With";
        String name = type.getSimpleName().toString();
        if (type.getKind() != ElementKind.RECORD) {
            done.add(key);
            fail.accept(type, used + (builder && with ? " go" : " goes") + " on records, and " + name + " is " + article(type.getKind()) + ". Make " + name
                + " a record, or remove " + used + ".");
            return;
        }
        for (Element e = type; e instanceof TypeElement t; e = e.getEnclosingElement()) {
            if (t.getModifiers().contains(Modifier.PRIVATE)) {
                done.add(key);
                fail.accept(type, (t == type ? name : name + "'s enclosing class " + t.getSimpleName()) + " is private, so the"
                    + " classes " + used + " generates can't reach it. Make it package-private (drop `private`).");
                return;
            }
        }
        List<? extends RecordComponentElement> components = type.getRecordComponents();
        if (!lastRound && components.stream().anyMatch(c -> unresolved(c.asType()))) {
            // A type another processor writes later; try again next round.
            pending.add(key);
            return;
        }
        done.add(key);
        if (builder && annotation(type, CONFIG) == null) {
            for (RecordComponentElement c : components) {
                if (annotation(c, DEFAULT) != null) {
                    // A primitive left unset is 0 or false, which can't be told from a value set to it.
                    String boxed = c.asType().getKind().isPrimitive()
                        ? " Make it " + env.getTypeUtils().boxedClass((PrimitiveType) c.asType())
                            .getSimpleName() + ", so an unset value is null, and set the default"
                        : " For a @Builder record, set the default";
                    fail.accept(c, "@Default on " + name + "." + c.getSimpleName() + " is config text, for @Config records."
                        + boxed + " in its compact constructor: public " + name
                        + " { if (" + c.getSimpleName() + " == null) " + c.getSimpleName() + " = ...; }");
                    return;
                }
            }
        }
        String prefix = prefix(type);
        String builderName = prefix + "Builder";
        String withName = prefix + "With";
        if (with && !implementsInterface(type, withName)) {
            fail.accept(type, name + " has @With, so it implements " + withName + ", the generated interface its withers"
                + " come from: record " + name + typeParameterUses(type) + "(...) implements " + withName
                + typeParameterUses(type) + " { }. Or run `marlin g with " + name + "`.");
        }
        Generated g = new Generated(type, components, builderName, withName);
        if (builder) {
            write(type, builderName, builderSource(g), fail);
        }
        if (with) {
            write(type, withName, withSource(g, builder), fail);
        }
    }

    // ---------------------------------------------------------------- sources

    private record Generated(TypeElement type, List<? extends RecordComponentElement> components, String builderName,
                             String withName) {
    }

    private String builderSource(Generated g) {
        TypeElement type = g.type();
        String record = recordType(type);
        String uses = typeParameterUses(type);
        String declares = typeParameterDeclarations(type);
        String self = g.builderName() + uses;
        String name = type.getSimpleName().toString();
        StringBuilder s = header(type);
        s.append("/**\n * A builder for {@link ").append(type.getQualifiedName()).append("}, generated from @Builder (ADR 0067).\n")
            .append(" * {@code build()} calls its canonical constructor, so the record's own checks run.\n */\n");
        s.append("@javax.annotation.processing.Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\n");
        s.append(visibility(type)).append("final class ").append(g.builderName()).append(declares).append(" {\n\n");
        for (RecordComponentElement c : g.components()) {
            s.append("    private ").append(render(c.asType())).append(' ').append(c.getSimpleName()).append(";\n");
        }
        if (!g.components().isEmpty()) {
            s.append('\n');
        }
        s.append("    private ").append(g.builderName()).append("() {\n    }\n\n");
        s.append("    /** An empty builder. */\n");
        s.append("    public static ").append(declares.isEmpty() ? "" : declares + " ").append(self).append(" builder() {\n")
            .append("        return new ").append(g.builderName()).append(declares.isEmpty() ? "" : "<>").append("();\n    }\n\n");
        s.append("    /** A builder holding the components of {@code from}. */\n");
        s.append("    public static ").append(declares.isEmpty() ? "" : declares + " ").append(self).append(" from(").append(record)
            .append(" from) {\n");
        s.append("        ").append(self).append(" builder = new ").append(g.builderName()).append(declares.isEmpty() ? "" : "<>").append("();\n");
        for (RecordComponentElement c : g.components()) {
            s.append("        builder.").append(c.getSimpleName()).append(" = from.").append(c.getSimpleName()).append("();\n");
        }
        s.append("        return builder;\n    }\n\n");
        for (RecordComponentElement c : g.components()) {
            String n = c.getSimpleName().toString();
            s.append("    public ").append(self).append(' ').append(n).append('(').append(render(c.asType())).append(' ').append(n)
                .append(") {\n        this.").append(n).append(" = ").append(n).append(";\n        return this;\n    }\n\n");
        }
        s.append("    /** The record, from the components set; lists, sets and maps left unset are empty. */\n");
        s.append("    public ").append(record).append(" build() {\n");
        for (RecordComponentElement c : g.components()) {
            if (annotation(c, NOT_NULL) != null && !c.asType().getKind().isPrimitive()) {
                String n = c.getSimpleName().toString();
                s.append("        if (").append(n).append(" == null) {\n")
                    .append("            throw new IllegalStateException(").append(RepositoryGenerator.q(name + "." + n
                        + " is @NotNull: call " + n + "(...) before build()."))
                    .append(");\n        }\n");
            }
        }
        List<String> args = new ArrayList<>();
        for (RecordComponentElement c : g.components()) {
            String n = c.getSimpleName().toString();
            String collection = collection(c.asType());
            args.add(collection == null ? n : n + " == null ? " + collection + ".of() : " + n);
        }
        s.append("        return new ").append(constructorType(type)).append('(').append(String.join(", ", args)).append(");\n");
        s.append("    }\n}\n");
        return s.toString();
    }

    private String withSource(Generated g, boolean builder) {
        TypeElement type = g.type();
        String record = recordType(type);
        String uses = typeParameterUses(type);
        StringBuilder s = header(type);
        s.append("/**\n * Withers for {@link ").append(type.getQualifiedName()).append("}, generated from @With (ADR 0067): each returns\n")
            .append(" * a copy with one component changed. The record implements this interface.\n */\n");
        s.append("@javax.annotation.processing.Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\n");
        s.append(visibility(type)).append("interface ").append(g.withName()).append(typeParameterDeclarations(type)).append(" {\n");
        for (RecordComponentElement c : g.components()) {
            s.append("\n    ").append(render(c.asType())).append(' ').append(c.getSimpleName()).append("();\n");
        }
        for (RecordComponentElement changed : g.components()) {
            String n = changed.getSimpleName().toString();
            List<String> args = new ArrayList<>();
            for (RecordComponentElement c : g.components()) {
                args.add(c == changed ? n : c.getSimpleName() + "()");
            }
            s.append("\n    /** A copy with {@code ").append(n).append("} changed. */\n");
            s.append("    default ").append(record).append(" with").append(capitalized(n)).append('(').append(render(changed.asType()))
                .append(' ').append(n).append(") {\n        return new ").append(constructorType(type)).append('(')
                .append(String.join(", ", args)).append(");\n    }\n");
        }
        if (builder) {
            s.append("\n    /** A builder holding this record's components. */\n");
            s.append("    default ").append(g.builderName()).append(uses).append(" toBuilder() {\n        return ")
                .append(g.builderName()).append(".from((").append(record).append(") this);\n    }\n");
        }
        s.append("}\n");
        return s.toString();
    }

    private StringBuilder header(TypeElement type) {
        StringBuilder s = new StringBuilder();
        PackageElement pkg = env.getElementUtils().getPackageOf(type);
        if (!pkg.isUnnamed()) {
            s.append("package ").append(pkg.getQualifiedName()).append(";\n\n");
        }
        return s;
    }

    private void write(TypeElement type, String simpleName, String source, BiConsumer<Element, String> fail) {
        PackageElement pkg = env.getElementUtils().getPackageOf(type);
        String qualified = pkg.isUnnamed() ? simpleName : pkg.getQualifiedName() + "." + simpleName;
        try {
            var file = env.getFiler().createSourceFile(qualified, type);
            try (Writer out = file.openWriter()) {
                out.write(source);
            }
        } catch (javax.annotation.processing.FilerException e) {
            fail.accept(type, qualified + " already exists, so " + type.getSimpleName() + "'s generated " + simpleName
                + " can't be written. Rename that class, or remove the annotation from " + type.getSimpleName() + ".");
        } catch (IOException e) {
            fail.accept(type, "Couldn't write " + qualified + ": " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- names and types

    /** {@code Order}, or {@code ShopOrder} for a record nested in {@code Shop}. */
    private static String prefix(TypeElement type) {
        StringBuilder prefix = new StringBuilder(type.getSimpleName());
        for (Element e = type.getEnclosingElement(); e instanceof TypeElement outer; e = e.getEnclosingElement()) {
            prefix.insert(0, outer.getSimpleName());
        }
        return prefix.toString();
    }

    private static String visibility(TypeElement type) {
        for (Element e = type; e instanceof TypeElement t; e = e.getEnclosingElement()) {
            if (!t.getModifiers().contains(Modifier.PUBLIC)) {
                return "";
            }
        }
        return "public ";
    }

    private static String recordType(TypeElement type) {
        return type.getQualifiedName() + typeParameterUses(type);
    }

    private static String constructorType(TypeElement type) {
        return type.getQualifiedName() + (type.getTypeParameters().isEmpty() ? "" : "<>");
    }

    private static String typeParameterUses(TypeElement type) {
        List<? extends TypeParameterElement> params = type.getTypeParameters();
        if (params.isEmpty()) {
            return "";
        }
        return "<" + String.join(", ", params.stream().map(p -> p.getSimpleName().toString()).toList()) + ">";
    }

    private static String typeParameterDeclarations(TypeElement type) {
        List<? extends TypeParameterElement> params = type.getTypeParameters();
        if (params.isEmpty()) {
            return "";
        }
        List<String> declared = new ArrayList<>();
        for (TypeParameterElement p : params) {
            List<String> bounds = p.getBounds().stream().filter(b -> !b.toString().equals("java.lang.Object"))
                .map(RecordBuilders::render).toList();
            declared.add(p.getSimpleName() + (bounds.isEmpty() ? "" : " extends " + String.join(" & ", bounds)));
        }
        return "<" + String.join(", ", declared) + ">";
    }

    /** A type as source, without type annotations, which {@code toString()} would include. */
    static String render(TypeMirror t) {
        return switch (t.getKind()) {
            case BOOLEAN, BYTE, SHORT, INT, LONG, CHAR, FLOAT, DOUBLE -> t.getKind().name().toLowerCase(java.util.Locale.ROOT);
            case ARRAY -> render(((ArrayType) t).getComponentType()) + "[]";
            case DECLARED, ERROR -> {
                DeclaredType d = (DeclaredType) t;
                String base = d.asElement() instanceof TypeElement e ? e.getQualifiedName().toString() : d.asElement().toString();
                yield d.getTypeArguments().isEmpty() ? base
                    : base + "<" + String.join(", ", d.getTypeArguments().stream().map(RecordBuilders::render).toList()) + ">";
            }
            case TYPEVAR -> ((TypeVariable) t).asElement().getSimpleName().toString();
            case WILDCARD -> {
                WildcardType w = (WildcardType) t;
                yield w.getExtendsBound() != null ? "? extends " + render(w.getExtendsBound())
                    : w.getSuperBound() != null ? "? super " + render(w.getSuperBound()) : "?";
            }
            default -> t.toString();
        };
    }

    private static boolean unresolved(TypeMirror t) {
        if (t.getKind() == TypeKind.ERROR) {
            return true;
        }
        if (t instanceof ArrayType a) {
            return unresolved(a.getComponentType());
        }
        return t instanceof DeclaredType d && d.getTypeArguments().stream().anyMatch(RecordBuilders::unresolved);
    }

    /** {@code java.util.List} (or Set, Map) when the type is one, so an unset one can be empty; else null. */
    private static String collection(TypeMirror t) {
        if (t instanceof DeclaredType d && d.asElement() instanceof TypeElement e) {
            String name = e.getQualifiedName().toString();
            return COLLECTIONS.contains(name) ? name : null;
        }
        return null;
    }

    /** Whether the record lists {@code simpleName} among its interfaces, resolved yet or not. */
    private static boolean implementsInterface(TypeElement type, String simpleName) {
        for (TypeMirror i : type.getInterfaces()) {
            String written = i.toString();
            int generic = written.indexOf('<');
            String erased = generic < 0 ? written : written.substring(0, generic);
            String simple = erased.substring(erased.lastIndexOf('.') + 1);
            if (simple.equals(simpleName)) {
                return true;
            }
        }
        return false;
    }

    private static String capitalized(String name) {
        return Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    private static String article(ElementKind kind) {
        return switch (kind) {
            case ENUM -> "an enum";
            case INTERFACE -> "an interface";
            case ANNOTATION_TYPE -> "an annotation";
            default -> "a class";
        };
    }

    private static AnnotationMirror annotation(Element element, String name) {
        for (AnnotationMirror m : element.getAnnotationMirrors()) {
            if (((TypeElement) m.getAnnotationType().asElement()).getQualifiedName().contentEquals(name)) {
                return m;
            }
        }
        return null;
    }
}
