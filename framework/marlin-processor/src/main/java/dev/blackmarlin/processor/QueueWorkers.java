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
 * {@code @Worker} methods: their checks, and the line of wiring that registers each with
 * marlin-queue's {@code Workers}.
 */
final class QueueWorkers {

    static final String WORKER = "dev.blackmarlin.queue.Worker";
    private static final String QUEUE_JOB = "dev.blackmarlin.queue.QueueJob";

    /** One checked worker method; {@code type} is the payload's class name. */
    record Method(ExecutableElement method, String queue, String type, boolean job, int concurrency) {
    }

    private final ProcessingEnvironment env;

    QueueWorkers(ProcessingEnvironment env) {
        this.env = env;
    }

    static boolean annotated(Element element) {
        return ScheduledJobs.annotation(element, WORKER) != null;
    }

    /** Checks one method; null after reporting what's wrong. */
    Method check(ExecutableElement m, TypeElement owner, BiConsumer<Element, String> fail) {
        AnnotationMirror a = ScheduledJobs.annotation(m, WORKER);
        String where = owner.getSimpleName() + "." + m.getSimpleName();
        String queue = String.valueOf(value(a, "value")).strip();
        int concurrency = (Integer) value(a, "concurrency");
        if (!queue.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            fail.accept(m, "@Worker on " + where + ": \"" + queue + "\" isn't a queue name. Use letters, digits, '.', '_' and '-',"
                + " such as emails or billing.invoices.");
            return null;
        }
        if (concurrency < 0) {
            fail.accept(m, "@Worker on " + where + ": concurrency is " + concurrency + "; use 1 or more, or 0 to run none on this"
                + " instance.");
            return null;
        }
        if (m.getModifiers().contains(Modifier.STATIC) || !m.getModifiers().contains(Modifier.PUBLIC)) {
            fail.accept(m, "@Worker method " + where + " must be public and not static: workers call it on the provider Black"
                + " Marlin creates.");
            return null;
        }
        var params = m.getParameters();
        boolean job = params.size() == 2 && params.get(1).asType().toString().equals(QUEUE_JOB);
        if (params.isEmpty() || params.size() > 2 || params.size() == 2 && !job) {
            // The payload the method already takes, when its first parameter looks like one.
            String type = "Email";
            String name = "email";
            if (!params.isEmpty() && params.getFirst().asType() instanceof DeclaredType first
                && first.getTypeArguments().isEmpty() && !first.toString().equals(QUEUE_JOB)) {
                type = first.asElement().getSimpleName().toString();
                name = params.getFirst().getSimpleName().toString();
            }
            String payload = type + " " + name;
            String queueJob = name.equals("job") ? "QueueJob queued" : "QueueJob job";
            fail.accept(m, where + " is a @Worker, so it takes the job's payload, and optionally a QueueJob: "
                + m.getSimpleName() + "(" + payload + ") or " + m.getSimpleName() + "(" + payload + ", " + queueJob + ").");
            return null;
        }
        TypeMirror payload = params.getFirst().asType();
        if (payload.toString().equals(QUEUE_JOB)) {
            fail.accept(m, where + " takes the QueueJob first; the payload comes first: " + m.getSimpleName()
                + "(Email email, QueueJob job).");
            return null;
        }
        if (payload.getKind() != TypeKind.DECLARED || !((DeclaredType) payload).getTypeArguments().isEmpty()) {
            String shown = MarlinProcessor.shown(payload.toString());
            fail.accept(m, where + " takes " + ("aeiou".indexOf(shown.charAt(0)) >= 0 ? "an " : "a ") + shown
                + " payload. Payloads are read back from JSON by their class, so use a"
                + " class without type arguments, such as a record: record " + capitalized(params.getFirst().getSimpleName().toString())
                + "Job(...) wrapping it.");
            return null;
        }
        String type = ((TypeElement) ((DeclaredType) payload).asElement()).getQualifiedName().toString();
        return new Method(m, queue, type, job, concurrency);
    }

    /** The wiring that registers {@code worker} on provider {@code var}. */
    static String line(String container, String var, TypeElement owner, Method worker) {
        String call = var + "." + worker.method().getSimpleName() + (worker.job() ? "(queuePayload, queueJob)" : "(queuePayload)");
        return "        dev.blackmarlin.queue.Workers.of(" + container + ").worker(" + RepositoryGenerator.q(worker.queue()) + ", "
            + worker.type() + ".class,\n            (queuePayload, queueJob) -> " + call + ", "
            + RepositoryGenerator.q(owner.getSimpleName() + "#" + worker.method().getSimpleName()) + ", " + worker.concurrency() + ");";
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
