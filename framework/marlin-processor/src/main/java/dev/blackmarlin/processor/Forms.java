package dev.blackmarlin.processor;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;

/**
 * Generates a {@code <Record>_Form} class for each {@code @Form} record: the record's
 * {@code FormSpec} (which fields take files, and how large) and a {@code read(Context)} that
 * builds the record from the submitted form.
 */
final class Forms {

    static final String UPLOAD = "dev.blackmarlin.core.http.Upload";
    private static final Set<String> SIMPLE = Set.of("java.lang.String", "java.lang.Integer", "java.lang.Long",
        "java.lang.Double", "java.lang.Boolean", "java.util.UUID", "java.math.BigDecimal", "java.time.LocalDate",
        "java.time.LocalTime", "java.time.LocalDateTime");

    private final ProcessingEnvironment env;
    private final Map<String, Boolean> written = new HashMap<>();

    Forms(ProcessingEnvironment env) {
        this.env = env;
    }

    /** {@code app.Outer.SignupForm} becomes {@code app.Outer_SignupForm_Form}. */
    String readerName(TypeElement record) {
        String pkg = env.getElementUtils().getPackageOf(record).getQualifiedName().toString();
        String qualified = record.getQualifiedName().toString();
        String local = pkg.isEmpty() ? qualified : qualified.substring(pkg.length() + 1);
        return (pkg.isEmpty() ? "" : pkg + ".") + local.replace('.', '_') + "_Form";
    }

    /** Whether any component takes files, so the form must be multipart. */
    boolean hasFiles(TypeElement record) {
        for (RecordComponentElement component : record.getRecordComponents()) {
            if (uploads(component.asType()) != null) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks the record's components and writes its reader once.
     *
     * @return the reader's qualified name, or {@code null} after reporting errors
     */
    String ensureReader(TypeElement record, Element origin, Validation.Reporter reporter) {
        String name = readerName(record);
        Boolean done = written.get(name);
        if (done != null) {
            return done ? name : null;
        }
        boolean ok = true;
        List<String> spec = new ArrayList<>();
        List<String> args = new ArrayList<>();
        for (RecordComponentElement component : record.getRecordComponents()) {
            String field = component.getSimpleName().toString();
            TypeMirror type = component.asType();
            Boolean many = uploads(type);
            if (many != null) {
                long maxSize = maxSize(component);
                if (many) {
                    int maxCount = maxCount(component);
                    spec.add(".files(" + MarlinProcessor.q(field) + ", " + maxSize + "L, " + maxCount + ")");
                    args.add("form.files(" + MarlinProcessor.q(field) + ")");
                } else {
                    spec.add(".file(" + MarlinProcessor.q(field) + ", " + maxSize + "L)");
                    args.add("form.file(" + MarlinProcessor.q(field) + ")");
                }
                continue;
            }
            String element = listElement(type);
            if (element != null && simple(element, null)) {
                args.add("form.fields(" + MarlinProcessor.q(field) + ", " + element + ".class)");
                continue;
            }
            if (simple(type.toString(), type)) {
                args.add("form.field(" + MarlinProcessor.q(field) + ", " + literal(type) + ")");
                continue;
            }
            // Without packages: Address, AvatarForm.Crop or List<Address>.
            String shown = type.toString().replaceAll("\\b[a-z]\\w*\\.", "");
            reporter.error(component, "Form field '" + field + "' of " + record.getSimpleName() + " can't be " + shown + "."
                + " Use String, a number, boolean, UUID, an enum, BigDecimal, LocalDate, LocalTime, LocalDateTime, Upload,"
                + " or a List of one of these. Nested objects need a JSON @Body instead.");
            ok = false;
        }
        written.put(name, ok);
        if (ok) {
            write(record, name, spec, args);
        }
        return ok ? name : null;
    }

    /**
     * Upload components in a JSON record, which can't carry files.
     *
     * @return the first such component, or {@code null}
     */
    RecordComponentElement uploadIn(TypeElement record) {
        for (RecordComponentElement component : record.getRecordComponents()) {
            if (uploads(component.asType()) != null) {
                return component;
            }
        }
        return null;
    }

    /** {@code false} for {@code Upload}, {@code true} for {@code List<Upload>}, {@code null} otherwise. */
    private Boolean uploads(TypeMirror type) {
        if (type.getKind() != TypeKind.DECLARED) {
            return null;
        }
        String erased = env.getTypeUtils().erasure(type).toString();
        if (erased.equals(UPLOAD)) {
            return false;
        }
        String element = listElement(type);
        return element != null && element.equals(UPLOAD) ? true : null;
    }

    /** The element type of a {@code List<X>}, or {@code null}. */
    private String listElement(TypeMirror type) {
        if (type instanceof DeclaredType declared && env.getTypeUtils().erasure(type).toString().equals("java.util.List")
            && declared.getTypeArguments().size() == 1) {
            TypeMirror argument = declared.getTypeArguments().getFirst();
            if (argument instanceof DeclaredType d && ((TypeElement) d.asElement()).getKind() == ElementKind.ENUM) {
                return ((TypeElement) d.asElement()).getQualifiedName().toString();
            }
            return argument.getKind() == TypeKind.DECLARED ? env.getTypeUtils().erasure(argument).toString() : null;
        }
        return null;
    }

    private boolean simple(String name, TypeMirror type) {
        if (type != null && type.getKind().isPrimitive()) {
            return switch (type.getKind()) {
                case INT, LONG, DOUBLE, BOOLEAN -> true;
                default -> false;
            };
        }
        if (SIMPLE.contains(name)) {
            return true;
        }
        TypeElement element = env.getElementUtils().getTypeElement(name);
        return element != null && element.getKind() == ElementKind.ENUM;
    }

    private String literal(TypeMirror type) {
        if (type.getKind().isPrimitive()) {
            return type + ".class";
        }
        return ((TypeElement) ((DeclaredType) type).asElement()).getQualifiedName() + ".class";
    }

    private long maxSize(RecordComponentElement component) {
        AnnotationMirror mirror = annotation(component, Validation.PACKAGE + "MaxSize");
        return mirror == null ? -1 : Math.max(-1, parseSize(String.valueOf(member(mirror, "value"))));
    }

    /** The {@code @Size(max)} of a {@code List<Upload>}, or -1. */
    private int maxCount(RecordComponentElement component) {
        AnnotationMirror mirror = annotation(component, Validation.PACKAGE + "Size");
        if (mirror == null) {
            return -1;
        }
        int max = ((Number) member(mirror, "max")).intValue();
        return max == Integer.MAX_VALUE ? -1 : max;
    }

    private static AnnotationMirror annotation(Element element, String name) {
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            if (((TypeElement) mirror.getAnnotationType().asElement()).getQualifiedName().contentEquals(name)) {
                return mirror;
            }
        }
        return null;
    }

    private Object member(AnnotationMirror mirror, String key) {
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> e
            : env.getElementUtils().getElementValuesWithDefaults(mirror).entrySet()) {
            if (e.getKey().getSimpleName().contentEquals(key)) {
                return e.getValue().getValue();
            }
        }
        return null;
    }

    /**
     * A size such as {@code 5MB}, the way {@code Config.getSize} reads it.
     *
     * @return the bytes, or -1 when the text isn't a size
     */
    static long parseSize(String text) {
        Matcher m = java.util.regex.Pattern.compile("(\\d+)\\s*(b|kb|mb|gb|tb)?").matcher(text.trim().toLowerCase(Locale.ROOT));
        if (!m.matches()) {
            return -1;
        }
        try {
            long n = Long.parseLong(m.group(1));
            int shift = m.group(2) == null ? 0 : switch (m.group(2)) {
                case "kb" -> 10;
                case "mb" -> 20;
                case "gb" -> 30;
                case "tb" -> 40;
                default -> 0;
            };
            return n > (Long.MAX_VALUE >> shift) ? -1 : n << shift;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void write(TypeElement record, String name, List<String> spec, List<String> args) {
        int dot = name.lastIndexOf('.');
        String pkg = dot < 0 ? "" : name.substring(0, dot);
        String simple = name.substring(dot + 1);
        String type = record.getQualifiedName().toString();
        StringBuilder s = new StringBuilder();
        if (!pkg.isEmpty()) {
            s.append("package ").append(pkg).append(";\n\n");
        }
        s.append("import dev.blackmarlin.core.http.Context;\n");
        s.append("import dev.blackmarlin.core.http.FormData;\n");
        s.append("import dev.blackmarlin.core.http.FormSpec;\n");
        s.append("import javax.annotation.processing.Generated;\n\n");
        s.append("/**\n");
        s.append(" * Reads {@link ").append(type).append("} from a submitted form, generated by Black Marlin.\n");
        s.append(" * Don't edit this file: change the record and rebuild.\n");
        s.append(" */\n");
        s.append("@Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\n");
        s.append("public final class ").append(simple).append(" {\n\n");
        s.append("    /** The fields that take files, and how large each may be (-1: marlin.uploads.max-file-size). */\n");
        s.append("    public static final FormSpec SPEC = FormSpec.of()");
        for (String line : spec) {
            s.append("\n        ").append(line);
        }
        s.append(";\n\n");
        s.append("    private ").append(simple).append("() {\n    }\n\n");
        s.append("    /** Reads the form. A value that doesn't convert fails with 400 naming its field. */\n");
        s.append("    public static ").append(type).append(" read(Context ctx) {\n");
        s.append("        FormData form = ctx.form(SPEC);\n");
        s.append("        return new ").append(type).append("(");
        for (int i = 0; i < args.size(); i++) {
            s.append(i == 0 ? "\n" : ",\n").append("            ").append(args.get(i));
        }
        s.append(");\n    }\n}\n");
        try {
            var file = env.getFiler().createSourceFile(name, record);
            try (Writer writer = file.openWriter()) {
                writer.write(s.toString());
            }
        } catch (IOException e) {
            env.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR, "Cannot write " + name + ": " + e.getMessage(), record);
        }
    }
}
