package dev.blackmarlin.processor;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;

/**
 * Elements kept from an earlier round lose their source positions in later ones, so a message
 * printed on them in the last round has no file or line. Checks that report once every round is
 * in look the element up again first.
 */
final class RoundElements {

    private RoundElements() {
    }

    /** {@code element} as the current round sees it: a type, or a method of one; else unchanged. */
    static Element current(ProcessingEnvironment env, Element element) {
        if (element instanceof TypeElement type) {
            TypeElement now = env.getElementUtils().getTypeElement(type.getQualifiedName());
            return now == null ? element : now;
        }
        if (!(element instanceof ExecutableElement method) || !(method.getEnclosingElement() instanceof TypeElement owner)) {
            return element;
        }
        TypeElement now = env.getElementUtils().getTypeElement(owner.getQualifiedName());
        if (now == null) {
            return element;
        }
        String signature = signature(method);
        for (Element candidate : now.getEnclosedElements()) {
            if (candidate instanceof ExecutableElement m && m.getSimpleName().contentEquals(method.getSimpleName())
                && signature(m).equals(signature)) {
                return m;
            }
        }
        return element;
    }

    private static String signature(ExecutableElement method) {
        return method.getParameters().stream().map(p -> p.asType().toString()).toList().toString();
    }
}
