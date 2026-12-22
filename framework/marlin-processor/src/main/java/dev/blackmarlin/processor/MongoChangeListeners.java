package dev.blackmarlin.processor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;

/**
 * {@code @OnChange} methods: their checks, and the line of wiring that registers each with
 * marlin-mongo's {@code ChangeStreams}.
 */
final class MongoChangeListeners {

    static final String ON_CHANGE = "dev.blackmarlin.mongo.OnChange";
    private static final String CHANGE = "dev.blackmarlin.mongo.DocumentChange";

    /**
     * One checked listener.
     *
     * @param name what its position is saved under
     * @param operations the DocumentChange.Operation constants it runs for
     */
    record Method(ExecutableElement method, String name, String collection, String codec, List<String> operations, int attempts) {
    }

    private final ProcessingEnvironment env;

    MongoChangeListeners(ProcessingEnvironment env) {
        this.env = env;
    }

    static boolean annotated(Element element) {
        return ScheduledJobs.annotation(element, ON_CHANGE) != null;
    }

    /** Checks one method; null after reporting what's wrong. */
    Method check(ExecutableElement m, TypeElement owner, MongoRepositoryGenerator mongo, BiConsumer<Element, String> fail) {
        AnnotationMirror a = ScheduledJobs.annotation(m, ON_CHANGE);
        String where = owner.getSimpleName() + "." + m.getSimpleName();
        if (m.getModifiers().contains(Modifier.STATIC) || !m.getModifiers().contains(Modifier.PUBLIC)) {
            fail.accept(m, "@OnChange method " + where + " must be public and not static: the listener calls it on the provider"
                + " Black Marlin creates.");
            return null;
        }
        if (m.getReturnType().getKind() != TypeKind.VOID) {
            fail.accept(m, "@OnChange method " + where + " returns " + m.getReturnType() + ", but nothing reads it. Make it return void.");
            return null;
        }
        List<? extends VariableElement> params = m.getParameters();
        String usage = m.getSimpleName() + "(DocumentChange<Order> change)";
        if (params.size() != 1 || !(params.getFirst().asType() instanceof DeclaredType type)
                || !((TypeElement) type.asElement()).getQualifiedName().contentEquals(CHANGE)) {
            fail.accept(m, where + " is an @OnChange listener, so it takes one DocumentChange of a @Document record: " + usage + ".");
            return null;
        }
        if (type.getTypeArguments().size() != 1 || !(type.getTypeArguments().getFirst() instanceof DeclaredType held)) {
            fail.accept(m, where + " takes a DocumentChange without its record. Name it: " + usage + ".");
            return null;
        }
        TypeElement document = (TypeElement) held.asElement();
        String collection = mongo.collectionOf(document);
        if (collection == null) {
            fail.accept(m, where + " listens to changes of " + document.getSimpleName() + ", which isn't a record annotated with"
                + " @Document(\"collection\"). Listen to a @Document record, or add the annotation.");
            return null;
        }
        if (!mongo.ensureDocument(document, fail)) {
            return null;
        }
        List<String> operations = new ArrayList<>();
        Object value = value(a, "value");
        if (value instanceof List<?> list) {
            for (Object item : list) {
                String constant = String.valueOf(((AnnotationValue) item).getValue());
                if (!operations.contains(constant)) {
                    operations.add(constant);
                }
            }
        }
        if (operations.isEmpty()) {
            fail.accept(m, "@OnChange on " + where + " names no operations, so it would never run. Name some, such as"
                + " @OnChange(DocumentChange.Operation.INSERT), or leave value out for all of them.");
            return null;
        }
        int attempts = (Integer) value(a, "attempts");
        if (attempts < 1) {
            fail.accept(m, "@OnChange on " + where + ": attempts is " + attempts + "; use 1 or more.");
            return null;
        }
        String name = String.valueOf(value(a, "name")).strip();
        if (name.isEmpty()) {
            name = owner.getSimpleName() + "#" + m.getSimpleName();
        }
        return new Method(m, name, collection, mongo.codecName(document), operations, attempts);
    }

    /** The wiring that registers {@code listener} on provider {@code var}. */
    static String line(String container, String var, Method listener) {
        String operations = listener.operations().size() == 4
            ? "java.util.EnumSet.allOf(dev.blackmarlin.mongo.DocumentChange.Operation.class)"
            : "java.util.EnumSet.of(" + String.join(", ", listener.operations().stream()
                .map(op -> "dev.blackmarlin.mongo.DocumentChange.Operation." + op).toList()) + ")";
        return "        dev.blackmarlin.mongo.ChangeStreams.of(" + container + ").listen(" + RepositoryGenerator.q(listener.collection())
            + ", " + listener.codec() + ".INSTANCE,\n            change -> " + var + "." + listener.method().getSimpleName() + "(change), "
            + RepositoryGenerator.q(listener.name()) + ", " + operations + ", " + listener.attempts() + ");";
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
}
