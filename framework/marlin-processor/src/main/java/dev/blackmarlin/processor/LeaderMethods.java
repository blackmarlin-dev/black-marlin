package dev.blackmarlin.processor;

import java.util.Map;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.TypeKind;

/**
 * {@code @Leader} methods: their checks, and the line of wiring that registers each with
 * marlin-locks's {@code Leaders}.
 */
final class LeaderMethods {

    static final String LEADER = "dev.blackmarlin.locks.Leader";
    private static final Pattern LEASE = Pattern.compile("([1-9][0-9]{0,8})(ms|s|m|h)");

    /** One checked leader method, with its lease in milliseconds. */
    record Method(ExecutableElement method, String name, long leaseMs) {
    }

    private final ProcessingEnvironment env;

    LeaderMethods(ProcessingEnvironment env) {
        this.env = env;
    }

    static boolean annotated(Element element) {
        return ScheduledJobs.annotation(element, LEADER) != null;
    }

    /** Checks one method; null after reporting what's wrong. */
    Method check(ExecutableElement m, TypeElement owner, BiConsumer<Element, String> fail) {
        AnnotationMirror a = ScheduledJobs.annotation(m, LEADER);
        String where = owner.getSimpleName() + "." + m.getSimpleName();
        String name = String.valueOf(value(a, "value")).strip();
        if (name.isEmpty() || name.length() > 200) {
            fail.accept(m, "@Leader on " + where + " needs a lock name of 1 to 200 characters, such as"
                + " @Leader(\"inventory:warehouse-feed\").");
            return null;
        }
        String leaseText = String.valueOf(value(a, "lease")).strip();
        Matcher lease = LEASE.matcher(leaseText);
        long leaseMs = lease.matches() ? Long.parseLong(lease.group(1)) * switch (lease.group(2)) {
            case "ms" -> 1L;
            case "s" -> 1_000L;
            case "m" -> 60_000L;
            default -> 3_600_000L;
        } : -1;
        if (leaseMs < 100) {
            fail.accept(m, "@Leader on " + where + ": lease \"" + leaseText + "\" isn't a duration of at least 100ms. Use a number"
                + " and ms, s, m or h, such as lease = \"30s\".");
            return null;
        }
        if (m.getModifiers().contains(Modifier.STATIC) || !m.getModifiers().contains(Modifier.PUBLIC)) {
            fail.accept(m, "@Leader method " + where + " must be public and not static: the leader calls it on the provider Black"
                + " Marlin creates.");
            return null;
        }
        if (!m.getParameters().isEmpty()) {
            fail.accept(m, where + " is a @Leader, so it takes nothing: " + m.getSimpleName() + "(). Inject what it needs into "
                + owner.getSimpleName() + "'s constructor.");
            return null;
        }
        if (m.getReturnType().getKind() != TypeKind.VOID) {
            fail.accept(m, "@Leader method " + where + " returns " + m.getReturnType() + ", but nothing reads it. Make it return void.");
            return null;
        }
        return new Method(m, name, leaseMs);
    }

    /** The wiring that registers {@code leader} on provider {@code var}. */
    static String line(String container, String var, TypeElement owner, Method leader) {
        return "        dev.blackmarlin.locks.Leaders.of(" + container + ").leader(" + RepositoryGenerator.q(leader.name()) + ", () -> "
            + var + "." + leader.method().getSimpleName() + "(), " + RepositoryGenerator.q(owner.getSimpleName() + "#"
            + leader.method().getSimpleName()) + ", " + leader.leaseMs() + "L);";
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
