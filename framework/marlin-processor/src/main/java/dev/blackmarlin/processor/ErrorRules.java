package dev.blackmarlin.processor;

import java.io.IOException;
import java.io.Writer;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;
import javax.tools.Diagnostic;
import javax.tools.FileObject;
import javax.tools.StandardLocation;

/**
 * What your own exceptions mean (ADR 0051): for each {@code @ErrorStatus} or
 * {@code @NotRetryable} class, a small {@code <Exception>_ErrorRules} beside it that registers
 * its status and whether it's retried, listed in
 * {@code META-INF/services/dev.blackmarlin.core.errors.ErrorRules}. For each {@code ErrorMapper}
 * provider, the exception it maps, read from its declaration.
 */
final class ErrorRules {

    static final String ANNOTATION = "dev.blackmarlin.annotations.ErrorStatus";
    static final String NOT_RETRYABLE = "dev.blackmarlin.annotations.NotRetryable";
    static final String MAPPER = "dev.blackmarlin.core.errors.ErrorMapper";
    private static final String SPI = "dev.blackmarlin.core.errors.ErrorRules";

    private final ProcessingEnvironment env;
    private final Set<String> generated = new TreeSet<>();

    ErrorRules(ProcessingEnvironment env) {
        this.env = env;
    }

    /** Checks the round's {@code @ErrorStatus} and {@code @NotRetryable} classes and writes a registration for each. */
    void collect(RoundEnvironment round, BiConsumer<Element, String> error) {
        Set<Element> marked = new java.util.LinkedHashSet<>();
        for (String name : java.util.List.of(ANNOTATION, NOT_RETRYABLE)) {
            TypeElement annotation = env.getElementUtils().getTypeElement(name);
            if (annotation != null) {
                marked.addAll(round.getElementsAnnotatedWith(annotation));
            }
        }
        TypeElement throwable = env.getElementUtils().getTypeElement("java.lang.Throwable");
        for (Element element : marked) {
            AnnotationMirror mirror = ScheduledJobs.annotation(element, ANNOTATION);
            String used = mirror != null ? "@ErrorStatus" : "@NotRetryable";
            if (!(element instanceof TypeElement type) || type.getKind() != ElementKind.CLASS
                || !env.getTypeUtils().isAssignable(type.asType(), throwable.asType())) {
                error.accept(element, used + " goes on an exception class, but " + element.getSimpleName() + " isn't one."
                    + " Make it extend RuntimeException (or Exception), or remove " + used + ".");
                continue;
            }
            String simple = type.getSimpleName().toString();
            String statusCall = null;
            boolean retry = ScheduledJobs.annotation(type, NOT_RETRYABLE) == null;
            if (mirror != null) {
                int status = (Integer) value(mirror, "value");
                String title = (String) value(mirror, "title");
                String uri = (String) value(mirror, "type");
                if (status < 400 || status > 599) {
                    error.accept(type, "@ErrorStatus(" + status + ") on " + simple + " isn't an error status. Use one from 400 to"
                        + " 599: 4xx when the caller can fix it, such as 404 or 409, and 5xx when the app can't do it now.");
                    continue;
                }
                if (!uri.isEmpty() && !isUri(uri)) {
                    error.accept(type, "@ErrorStatus(type = \"" + uri + "\") on " + simple + " isn't a URI. Use one such as"
                        + " https://acme.dev/errors/order-not-found, or leave type out.");
                    continue;
                }
                statusCall = status + ", " + MarlinProcessor.q(uri) + ", " + MarlinProcessor.q(title);
                retry &= (Boolean) value(mirror, "retry");
            }
            TypeElement hidden = null;
            for (Element e = type; e instanceof TypeElement t; e = e.getEnclosingElement()) {
                if (t.getModifiers().contains(Modifier.PRIVATE)) {
                    hidden = t;
                }
            }
            if (hidden != null) {
                error.accept(type, simple + (hidden == type ? " is private" : " is inside private " + hidden.getSimpleName())
                    + ", so the generated " + simple + "_ErrorRules beside it can't name it. Make " + hidden.getSimpleName()
                    + " package-private or public.");
                continue;
            }
            write(type, statusCall, retry, error);
        }
    }

    /**
     * The exception an {@code ErrorMapper} provider maps, from {@code implements ErrorMapper<E>}
     * on it or a superclass, or a {@code @Provides} method's return type; null when it isn't a
     * mapper, or after reporting one that doesn't name the exception.
     */
    String mapped(TypeMirror provider, Element where, BiConsumer<Element, String> error) {
        TypeElement mapper = env.getElementUtils().getTypeElement(MAPPER);
        if (mapper == null
            || !env.getTypeUtils().isAssignable(env.getTypeUtils().erasure(provider), env.getTypeUtils().erasure(mapper.asType()))) {
            return null;
        }
        TypeMirror found = find(provider, mapper);
        if (found instanceof DeclaredType declared && declared.getTypeArguments().size() == 1
            && declared.getTypeArguments().getFirst() instanceof DeclaredType exception
            && exception.asElement() instanceof TypeElement exceptionType) {
            return exceptionType.getQualifiedName().toString();
        }
        error.accept(where, where.getSimpleName() + " is an ErrorMapper but doesn't say which exception it maps. Write"
            + (where instanceof TypeElement ? " `implements ErrorMapper<OrderNotFound>`" : " its return type as ErrorMapper<OrderNotFound>")
            + " with the exception class.");
        return null;
    }

    private TypeMirror find(TypeMirror type, TypeElement mapper) {
        if (type instanceof DeclaredType declared && declared.asElement().equals(mapper)) {
            return type;
        }
        for (TypeMirror parent : env.getTypeUtils().directSupertypes(type)) {
            TypeMirror found = find(parent, mapper);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** Lists the registrations for the app to load; at the end of the build. */
    void writeServices() {
        if (generated.isEmpty()) {
            return;
        }
        try {
            FileObject services = env.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "", "META-INF/services/" + SPI);
            try (Writer w = services.openWriter()) {
                for (String name : generated) {
                    w.write(name + "\n");
                }
            }
        } catch (IOException e) {
            env.getMessager().printMessage(Diagnostic.Kind.ERROR, "Couldn't register the @ErrorStatus and @NotRetryable classes: "
                + e.getMessage());
        }
    }

    private void write(TypeElement type, String statusCall, boolean retry, BiConsumer<Element, String> error) {
        String pkg = packageOf(type);
        String qualified = type.getQualifiedName().toString();
        String nested = pkg.isEmpty() ? qualified : qualified.substring(pkg.length() + 1);
        String simpleName = nested.replace('.', '_') + "_ErrorRules";
        String name = (pkg.isEmpty() ? "" : pkg + ".") + simpleName;
        if (!generated.add(name)) {
            return;
        }
        String source = (pkg.isEmpty() ? "" : "package " + pkg + ";\n\n")
            + "/** What {@link " + nested + "} means, from its " + (statusCall != null ? "{@code @ErrorStatus}" : "")
            + (statusCall != null && !retry ? " and " : "") + (!retry ? "{@code @NotRetryable}" : "") + ". */\n"
            + "@javax.annotation.processing.Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\n"
            + "public final class " + simpleName + " implements " + SPI + " {\n\n"
            + "    @Override\n"
            + "    public void register(dev.blackmarlin.core.errors.Errors errors) {\n"
            + (statusCall == null ? "" : "        errors.status(" + nested + ".class, " + statusCall + ");\n")
            + (retry ? "" : "        errors.notRetryable(" + nested + ".class);\n")
            + "    }\n"
            + "}\n";
        try {
            var file = env.getFiler().createSourceFile(name, type);
            try (Writer out = file.openWriter()) {
                out.write(source);
            }
        } catch (javax.annotation.processing.FilerException e) {
            // Written in an earlier round.
        } catch (IOException e) {
            error.accept(type, "Couldn't write " + name + ": " + e.getMessage());
        }
    }

    private static boolean isUri(String text) {
        try {
            return new URI(text).getScheme() != null || text.startsWith("/");
        } catch (URISyntaxException e) {
            return false;
        }
    }

    private Object value(AnnotationMirror mirror, String name) {
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> e
            : env.getElementUtils().getElementValuesWithDefaults(mirror).entrySet()) {
            if (e.getKey().getSimpleName().contentEquals(name)) {
                return e.getValue().getValue();
            }
        }
        throw new IllegalStateException("@ErrorStatus has no " + name);
    }

    private static String packageOf(Element element) {
        Element e = element;
        while (!(e instanceof PackageElement)) {
            e = e.getEnclosingElement();
        }
        return ((PackageElement) e).getQualifiedName().toString();
    }
}
