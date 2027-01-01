package dev.blackmarlin.processor;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;

/**
 * Notification types (ADR 0101): checks each {@code @Notification} record, fails the build for two
 * records with one type, and generates {@code <Record>_Notification}, which marlin-notifications
 * finds through {@code META-INF/services}.
 */
final class NotificationTypes {

    static final String NOTIFICATION = "dev.blackmarlin.notifications.Notification";
    private static final String NOTIFIABLE = "dev.blackmarlin.notifications.Notifiable";
    private static final String TYPE = "[a-z0-9]+([._-][a-z0-9]+)*";

    /** A checked type. */
    record Info(TypeElement record, String type, String description, List<String> channels, List<String> frequencies,
                boolean required, boolean urgent, String emailTemplate, String generated) {
    }

    private final ProcessingEnvironment env;
    private final Map<String, Info> byRecord = new LinkedHashMap<>();
    private final Map<String, String> recordByType = new LinkedHashMap<>();
    private final Set<String> failed = new HashSet<>();
    private final Set<String> generated = new TreeSet<>();

    NotificationTypes(ProcessingEnvironment env) {
        this.env = env;
    }

    /** Checks a {@code @Notification} record and generates its class, once. */
    void ensure(TypeElement record, BiConsumer<Element, String> fail) {
        String name = record.getQualifiedName().toString();
        if (byRecord.containsKey(name) || failed.contains(name)) {
            return;
        }
        Info info = check(record, fail);
        if (info == null) {
            failed.add(name);
            return;
        }
        byRecord.put(name, info);
        recordByType.put(info.type(), name);
        if (env.getElementUtils().getTypeElement(info.generated()) == null) {
            write(info, fail);
        }
        generated.add(info.generated());
    }

    private Info check(TypeElement record, BiConsumer<Element, String> fail) {
        String simple = record.getSimpleName().toString();
        AnnotationMirror mirror = ScheduledJobs.annotation(record, NOTIFICATION);
        if (record.getKind() != ElementKind.RECORD) {
            fail.accept(record, "@Notification goes on a record, whose fields are the notification's data. Make " + simple
                + " a record: public record " + simple + "(...) implements Notifiable {}.");
            return null;
        }
        TypeElement notifiable = env.getElementUtils().getTypeElement(NOTIFIABLE);
        if (notifiable != null && !env.getTypeUtils().isAssignable(record.asType(), env.getTypeUtils().erasure(notifiable.asType()))) {
            fail.accept(record, "@Notification record " + simple + " doesn't say what it shows. Add implements Notifiable, with"
                + " public Content content(Locale locale) { return Content.of(\"...\"); }.");
            return null;
        }
        String type = String.valueOf(value(mirror, "type")).strip();
        if (!type.matches(TYPE) || type.length() > 100) {
            fail.accept(record, "@Notification on " + simple + ": \"" + type + "\" isn't a notification type. Use lowercase words"
                + " joined by '.', '-' or '_', up to 100 characters, such as order.shipped.");
            return null;
        }
        String other = recordByType.get(type);
        if (other != null) {
            fail.accept(record, "Two notification records have type " + type + ": " + other + " and " + record.getQualifiedName()
                + ". Accounts choose their settings by type, so give one of them another @Notification(type = ...).");
            return null;
        }
        List<String> channels = new ArrayList<>();
        Object listed = value(mirror, "channels");
        if (listed instanceof List<?> values) {
            for (Object v : values) {
                if (v instanceof AnnotationValue av && av.getValue() instanceof VariableElement constant) {
                    String channel = constant.getSimpleName().toString();
                    if (!channels.contains(channel)) {
                        channels.add(channel);
                    }
                }
            }
        }
        boolean urgent = Boolean.TRUE.equals(value(mirror, "urgent"));
        Object chosen = explicit(mirror, "frequency");
        List<String> frequencies = new ArrayList<>();
        if (chosen instanceof List<?> values) {
            for (Object v : values) {
                if (v instanceof AnnotationValue av && av.getValue() instanceof VariableElement constant
                        && !frequencies.contains(constant.getSimpleName().toString())) {
                    frequencies.add(constant.getSimpleName().toString());
                }
            }
            if (frequencies.isEmpty()) {
                fail.accept(record, "@Notification on " + simple + " offers no frequency. Give one or more, the default first,"
                    + " such as frequency = Frequency.INSTANT.");
                return null;
            }
            if (urgent && !frequencies.equals(List.of("INSTANT"))) {
                fail.accept(record, "@Notification on " + simple + " is urgent, so it goes out at once, but its frequency offers "
                    + String.join(" and ", frequencies.stream().filter(f -> !f.equals("INSTANT")).toList())
                    + ". Give frequency = Frequency.INSTANT, or remove urgent = true.");
                return null;
            }
        } else {
            frequencies.addAll(urgent ? List.of("INSTANT") : List.of("INSTANT", "DAILY"));
        }
        String template = String.valueOf(value(mirror, "emailTemplate")).strip();
        if (!template.isEmpty() && !channels.contains("EMAIL")) {
            fail.accept(record, "@Notification on " + simple + " has emailTemplate \"" + template + "\" but isn't sent by email. Add"
                + " Channel.EMAIL to its channels, or remove the template.");
            return null;
        }
        String pkg = env.getElementUtils().getPackageOf(record).getQualifiedName().toString();
        String flat = record.getQualifiedName().toString().substring(pkg.isEmpty() ? 0 : pkg.length() + 1).replace('.', '_');
        return new Info(record, type, String.valueOf(value(mirror, "description")).strip(), List.copyOf(channels),
            List.copyOf(frequencies), Boolean.TRUE.equals(value(mirror, "required")), urgent, template,
            (pkg.isEmpty() ? "" : pkg + ".") + flat + "_Notification");
    }

    private void write(Info info, BiConsumer<Element, String> fail) {
        String name = info.generated();
        int dot = name.lastIndexOf('.');
        String pkg = dot < 0 ? "" : name.substring(0, dot);
        String simple = name.substring(dot + 1);
        String record = info.record().getQualifiedName().toString();
        StringBuilder s = new StringBuilder();
        if (!pkg.isEmpty()) {
            s.append("package ").append(pkg).append(";\n\n");
        }
        s.append("import dev.blackmarlin.notifications.Channel;\n");
        s.append("import dev.blackmarlin.notifications.Frequency;\n");
        s.append("import dev.blackmarlin.notifications.NotificationType;\n");
        s.append("import java.util.List;\n");
        s.append("import javax.annotation.processing.Generated;\n\n");
        s.append("/**\n * Notification type ").append(info.type()).append(" ({@link ").append(record)
            .append("}), generated by Black Marlin.\n * Don't edit this file: change the @Notification record and rebuild.\n */\n");
        s.append("@Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\n");
        s.append("public final class ").append(simple).append(" implements dev.blackmarlin.notifications.GeneratedNotification {\n\n");
        s.append("    public static final NotificationType TYPE = new NotificationType(").append(record).append(".class,\n");
        s.append("        ").append(MarlinProcessor.q(info.type())).append(", ").append(MarlinProcessor.q(info.description())).append(",\n");
        s.append("        List.of(").append(String.join(", ", info.channels().stream().map(c -> "Channel." + c).toList())).append("),\n");
        s.append("        List.of(").append(String.join(", ", info.frequencies().stream().map(f -> "Frequency." + f).toList()))
            .append("),\n        ").append(info.required()).append(", ").append(info.urgent()).append(", ").append(MarlinProcessor.q(info.emailTemplate()))
            .append(");\n\n");
        s.append("    /** For java.util.ServiceLoader; use {@link #TYPE}. */\n");
        s.append("    public ").append(simple).append("() {\n    }\n\n");
        s.append("    @Override\n    public NotificationType type() {\n        return TYPE;\n    }\n}\n");
        try {
            var file = env.getFiler().createSourceFile(name, info.record());
            try (Writer out = file.openWriter()) {
                out.write(s.toString());
            }
        } catch (javax.annotation.processing.FilerException e) {
            // Written in an earlier round.
        } catch (IOException e) {
            fail.accept(info.record(), "Couldn't write " + name + ": " + e.getMessage());
        }
    }

    /** The generated classes, for META-INF/services/dev.blackmarlin.notifications.GeneratedNotification. */
    Set<String> generated() {
        return generated;
    }

    /** The checked types, for the schemas. */
    List<Info> infos() {
        return List.copyOf(byRecord.values());
    }

    /** {@code "notifications"} in marlin-metadata.json: each type, its record and its settings. */
    List<String> metadata() {
        List<String> out = new ArrayList<>();
        for (Info info : byRecord.values()) {
            out.add("{\"type\":" + MarlinProcessor.q(info.type()) + ",\"record\":" + MarlinProcessor.q(info.record().getQualifiedName().toString())
                + ",\"description\":" + MarlinProcessor.q(info.description()) + ",\"channels\":["
                + String.join(",", info.channels().stream().map(MarlinProcessor::q).toList()) + "],\"frequencies\":["
                + String.join(",", info.frequencies().stream().map(MarlinProcessor::q).toList()) + "],\"required\":" + info.required()
                + ",\"urgent\":" + info.urgent() + "}");
        }
        return out;
    }

    /** The value written on the annotation, or null when it's left at its default. */
    private static Object explicit(AnnotationMirror mirror, String key) {
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> entry : mirror.getElementValues().entrySet()) {
            if (entry.getKey().getSimpleName().contentEquals(key)) {
                return entry.getValue().getValue();
            }
        }
        return null;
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
