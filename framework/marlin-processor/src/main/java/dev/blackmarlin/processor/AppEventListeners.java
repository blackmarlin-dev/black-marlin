package dev.blackmarlin.processor;

import java.util.Map;
import java.util.function.BiConsumer;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;

/**
 * {@code @OnEvent} methods (ADR 0089): their checks, and the line of wiring that registers each
 * with marlin-events' {@code AppEvents}.
 */
final class AppEventListeners {

    static final String ON_EVENT = "dev.blackmarlin.events.OnEvent";
    static final String APP_EVENTS = "dev.blackmarlin.events.AppEvents";

    /**
     * One checked listener.
     *
     * @param type the event's class name
     * @param when the OnEvent.When constant
     */
    record Method(ExecutableElement method, String type, String when, boolean async, int order) {
    }

    private final ProcessingEnvironment env;

    AppEventListeners(ProcessingEnvironment env) {
        this.env = env;
    }

    static boolean annotated(Element element) {
        return ScheduledJobs.annotation(element, ON_EVENT) != null;
    }

    /** Checks one method; null after reporting what's wrong. */
    Method check(ExecutableElement m, TypeElement owner, BiConsumer<Element, String> fail) {
        AnnotationMirror a = ScheduledJobs.annotation(m, ON_EVENT);
        String where = owner.getSimpleName() + "." + m.getSimpleName();
        if (m.getModifiers().contains(Modifier.STATIC) || !m.getModifiers().contains(Modifier.PUBLIC)) {
            fail.accept(m, "@OnEvent method " + where + " must be public and not static: AppEvents calls it on the provider"
                + " Black Marlin creates.");
            return null;
        }
        if (m.getReturnType().getKind() != TypeKind.VOID) {
            fail.accept(m, "@OnEvent method " + where + " returns " + MarlinProcessor.shown(m.getReturnType().toString())
                + ", but nothing reads it. Make it return void, and emit another event if something should follow.");
            return null;
        }
        var params = m.getParameters();
        if (params.size() != 1) {
            String type = "OrderPlaced";
            String name = "event";
            if (!params.isEmpty() && params.getFirst().asType() instanceof DeclaredType first) {
                type = first.asElement().getSimpleName().toString();
                name = params.getFirst().getSimpleName().toString();
            }
            fail.accept(m, where + " is an @OnEvent listener, so it takes one parameter, the event: " + m.getSimpleName()
                + "(" + type + " " + name + "). Inject anything else it needs into the constructor of "
                + owner.getSimpleName() + ".");
            return null;
        }
        TypeMirror event = params.getFirst().asType();
        if (event.getKind() != TypeKind.DECLARED || !((DeclaredType) event).getTypeArguments().isEmpty()) {
            fail.accept(m, where + " takes " + MarlinProcessor.shown(event.toString()) + ", but events are matched by their"
                + " class, so it takes a class without type arguments: a record such as record "
                + capitalized(params.getFirst().getSimpleName().toString()) + "(...), or a sealed interface over several.");
            return null;
        }
        String type = ((TypeElement) ((DeclaredType) event).asElement()).getQualifiedName().toString();
        if (type.equals("java.lang.Object")) {
            fail.accept(m, where + " takes Object, so it would run for every event the app emits. Take the event's own"
                + " type, or a sealed interface over the events it handles.");
            return null;
        }
        String when = String.valueOf(value(a, "when"));
        boolean async = (Boolean) value(a, "async");
        int order = (Integer) value(a, "order");
        return new Method(m, type, when, async, order);
    }

    /** The wiring that registers {@code listener} on provider {@code var}. */
    static String line(String container, String var, TypeElement owner, Method listener) {
        return "        " + APP_EVENTS + ".of(" + container + ").on(" + listener.type() + ".class,\n            event -> " + var
            + "." + listener.method().getSimpleName() + "(event), dev.blackmarlin.events.OnEvent.When." + listener.when() + ", "
            + listener.async() + ", " + listener.order() + ", "
            + RepositoryGenerator.q(owner.getSimpleName() + "#" + listener.method().getSimpleName()) + ");";
    }

    /** The listener in {@code appEvents} in marlin-metadata.json: where it is and when it runs. */
    static String json(String source, Method listener) {
        return "{\"source\":" + MarlinProcessor.q(source) + ",\"when\":" + MarlinProcessor.q(listener.when()) + ",\"async\":"
            + listener.async() + ",\"order\":" + listener.order() + "}";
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

    private static String capitalized(String name) {
        return name.isEmpty() ? name : Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }
}
