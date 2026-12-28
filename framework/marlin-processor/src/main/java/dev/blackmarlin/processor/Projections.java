package dev.blackmarlin.processor;

import java.util.List;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Types;

/**
 * What the processor and the build checks ({@link QueryChecks}) agree on about the records a
 * repository's {@code select(Record.class)} reads into (ADR 0085), so both report a mistake in the
 * same words.
 */
final class Projections {

    private static final String ENCRYPT = "dev.blackmarlin.data.Encrypt";

    private Projections() {
    }

    /**
     * Why {@code record}'s components don't each read {@code entity}'s component of the same name
     * and type, as a select without {@code columns(...)} needs; null when they do.
     */
    static String unmatched(TypeElement record, TypeElement entity, Types types) {
        List<? extends RecordComponentElement> own = entity.getRecordComponents();
        List<String> names = own.stream().map(c -> c.getSimpleName().toString()).toList();
        String r = record.getSimpleName().toString();
        String en = entity.getSimpleName().toString();
        for (RecordComponentElement c : record.getRecordComponents()) {
            String name = c.getSimpleName().toString();
            RecordComponentElement match = own.stream().filter(o -> o.getSimpleName().contentEquals(name)).findFirst().orElse(null);
            if (match == null) {
                return r + "." + name + " isn't a component of " + en + RepositoryGenerator.closest(name, names) + ". Rename it"
                    + " after one of " + en + "'s components, or give each component's value with columns(...).";
            }
            if (!types.isSameType(match.asType(), c.asType())) {
                return r + "." + name + " is " + display(c.asType()) + ", but " + en + "." + name + " is "
                    + display(match.asType()) + ". Make it " + display(match.asType()) + ", or give each component's value"
                    + " with columns(...).";
            }
            if (match.getAnnotationMirrors().stream()
                .anyMatch(a -> a.getAnnotationType().toString().equals(ENCRYPT))) {
                return r + "." + name + " is @Encrypt in " + en + ", and a projection reads columns as they're stored."
                    + " Leave it out of " + r + ", or select the " + en + ".";
            }
        }
        return null;
    }

    /** A result shape's message: a record built around the entity is loaded with into(...). */
    static String shape(String record, String repository) {
        return record + " is a result shape of " + repository + ": load it with select().into(" + record + ".class).";
    }

    /** The message for a record the repository doesn't declare. */
    static String undeclared(String record, String repository) {
        return record + " isn't declared in " + repository + ". Declare the record in " + repository + ", so Black Marlin"
            + " writes its row mapper.";
    }

    /** {@code int}, {@code BigDecimal}, {@code List<String>}: a type as a message shows it. */
    static String display(TypeMirror type) {
        if (type instanceof DeclaredType d) {
            String simple = d.asElement().getSimpleName().toString();
            if (d.getTypeArguments().isEmpty()) {
                return simple;
            }
            return simple + "<" + String.join(", ", d.getTypeArguments().stream().map(Projections::display).toList()) + ">";
        }
        return type.toString();
    }
}
