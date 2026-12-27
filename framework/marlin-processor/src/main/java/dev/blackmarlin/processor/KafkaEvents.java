package dev.blackmarlin.processor;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;

/**
 * Kafka events (ADR 0036): checks {@code @Event} types and {@code @Consumer} methods, generates
 * {@code <Type>_Event} for each event type, and writes the line of wiring that registers each
 * consumer with marlin-kafka's {@code Consumers}.
 */
final class KafkaEvents {

    static final String EVENT = "dev.blackmarlin.kafka.Event";
    static final String KEY = "dev.blackmarlin.kafka.Key";
    static final String CONSUMER = "dev.blackmarlin.kafka.Consumer";
    private static final String CONTEXT = "dev.blackmarlin.kafka.EventContext";
    private static final String TOPIC = "[A-Za-z0-9._-]{1,249}";

    /** A checked event type: its topic, the generated class, and its records. */
    record Info(TypeElement type, String topic, String generated, List<TypeElement> records, Map<TypeElement, RecordComponentElement> keys) {
    }

    /** A checked consumer method. */
    record Method(ExecutableElement method, Info event, String group, boolean context, int concurrency, int attempts) {
    }

    private final ProcessingEnvironment env;
    private final Validation validation;
    private final Map<String, Info> infos = new LinkedHashMap<>();
    private final Set<String> failed = new HashSet<>();
    private final Map<String, String> topics = new HashMap<>();
    /** The generated classes, for META-INF/services. */
    private final Set<String> generated = new java.util.TreeSet<>();
    /**
     * Consumers wired so far, for the metadata: topic → JSON objects. A set, since a provider
     * listed in two modules is wired in both.
     */
    private final Map<String, Set<String>> consumersByTopic = new LinkedHashMap<>();

    KafkaEvents(ProcessingEnvironment env, Validation validation) {
        this.env = env;
        this.validation = validation;
    }

    static boolean isConsumer(Element element) {
        return ScheduledJobs.annotation(element, CONSUMER) != null;
    }

    static boolean isEvent(Element element) {
        return ScheduledJobs.annotation(element, EVENT) != null;
    }

    /**
     * Checks an {@code @Event} type and generates its {@code _Event} class, unless that exists on the
     * class path already. Returns null after reporting what's wrong.
     */
    Info ensure(TypeElement type, BiConsumer<Element, String> fail) {
        String name = type.getQualifiedName().toString();
        if (infos.containsKey(name)) {
            return infos.get(name);
        }
        if (failed.contains(name)) {
            return null;
        }
        Info info = check(type, fail);
        if (info == null) {
            failed.add(name);
            return null;
        }
        infos.put(name, info);
        if (env.getElementUtils().getTypeElement(info.generated()) == null) {
            write(info, fail);
        }
        generated.add(info.generated());
        return info;
    }

    private Info check(TypeElement type, BiConsumer<Element, String> fail) {
        String simple = type.getSimpleName().toString();
        String topic = String.valueOf(value(ScheduledJobs.annotation(type, EVENT), "value")).strip();
        boolean sealed = type.getKind() == ElementKind.INTERFACE && type.getModifiers().contains(Modifier.SEALED);
        if (type.getKind() != ElementKind.RECORD && !sealed) {
            fail.accept(type, "@Event goes on a record, or on a sealed interface whose records share the topic. Make " + simple
                + " a record: public record " + simple + "(...) {}.");
            return null;
        }
        if (!topic.matches(TOPIC) || topic.equals(".") || topic.equals("..")) {
            fail.accept(type, "@Event on " + simple + ": \"" + topic + "\" isn't a Kafka topic name. Use letters, digits, '.', '_'"
                + " and '-', up to 249 characters, such as orders.placed.");
            return null;
        }
        if (!type.getTypeParameters().isEmpty()) {
            fail.accept(type, "@Event " + simple + " has type parameters, but events are read back from JSON by their type. Use a"
                + " record without type parameters.");
            return null;
        }
        List<TypeElement> records = new ArrayList<>();
        if (sealed) {
            for (TypeMirror permitted : type.getPermittedSubclasses()) {
                TypeElement p = (TypeElement) ((DeclaredType) permitted).asElement();
                if (p.getKind() != ElementKind.RECORD) {
                    fail.accept(type, "@Event " + simple + " permits " + p.getSimpleName() + ", which isn't a record. Each type on a"
                        + " topic is a record: make " + p.getSimpleName() + " a record that implements " + simple + ".");
                    return null;
                }
                records.add(p);
            }
        } else {
            records.add(type);
        }
        Map<TypeElement, RecordComponentElement> keys = new LinkedHashMap<>();
        for (TypeElement record : records) {
            RecordComponentElement key = null;
            for (RecordComponentElement component : record.getRecordComponents()) {
                if (ScheduledJobs.annotation(component, KEY) == null) {
                    continue;
                }
                if (key != null) {
                    fail.accept(component, record.getSimpleName() + " has two @Key components, " + key.getSimpleName() + " and "
                        + component.getSimpleName() + ". An event has one key; keep @Key on the one that orders it.");
                    return null;
                }
                if (keyText(component, "e") == null) {
                    fail.accept(component, "@Key " + record.getSimpleName() + "." + component.getSimpleName() + " is a "
                        + component.asType() + ". Use a String, UUID, number or enum, such as the id of what the event is about.");
                    return null;
                }
                key = component;
            }
            if (key != null) {
                keys.put(record, key);
            }
        }
        String other = topics.putIfAbsent(topic, type.getQualifiedName().toString());
        if (other != null && !other.equals(type.getQualifiedName().toString())) {
            fail.accept(type, "Topic " + topic + " has two event types, " + other + " and " + type.getQualifiedName() + ". A topic"
                + " carries one type; for several, make them records of one sealed interface with @Event(\"" + topic + "\").");
            return null;
        }
        for (TypeElement record : records) {
            if (validation.needsValidator(record) && !validation.ensureValidator(record, type, fail::accept)) {
                return null;
            }
        }
        return new Info(type, topic, generatedName(type), List.copyOf(records), keys);
    }

    /** The key as text from {@code var}'s component, or null when the type can't be a key. */
    private String keyText(RecordComponentElement component, String var) {
        TypeMirror t = component.asType();
        String access = var + "." + component.getSimpleName() + "()";
        if (t.getKind() == TypeKind.LONG || t.getKind() == TypeKind.INT || t.getKind() == TypeKind.SHORT) {
            return "String.valueOf(" + access + ")";
        }
        if (t.getKind() != TypeKind.DECLARED) {
            return null;
        }
        Element element = ((DeclaredType) t).asElement();
        String name = ((TypeElement) element).getQualifiedName().toString();
        if (element.getKind() == ElementKind.ENUM) {
            return access + " == null ? null : " + access + ".name()";
        }
        if (Set.of("java.lang.String", "java.util.UUID", "java.lang.Long", "java.lang.Integer", "java.lang.Short",
            "java.math.BigInteger").contains(name)) {
            return name.equals("java.lang.String") ? access : access + " == null ? null : " + access + ".toString()";
        }
        return null;
    }

    /** {@code com.acme.Order.Placed} → {@code com.acme.Order_Placed_Event}. */
    private String generatedName(TypeElement type) {
        String pkg = env.getElementUtils().getPackageOf(type).getQualifiedName().toString();
        String qualified = type.getQualifiedName().toString();
        String local = pkg.isEmpty() ? qualified : qualified.substring(pkg.length() + 1);
        return (pkg.isEmpty() ? "" : pkg + ".") + local.replace('.', '_') + "_Event";
    }

    private void write(Info info, BiConsumer<Element, String> fail) {
        String name = info.generated();
        String pkg = env.getElementUtils().getPackageOf(info.type()).getQualifiedName().toString();
        String simple = name.substring(name.lastIndexOf('.') + 1);
        String type = info.type().getQualifiedName().toString();
        boolean sealed = info.type().getKind() == ElementKind.INTERFACE;
        StringBuilder s = new StringBuilder();
        if (!pkg.isEmpty()) {
            s.append("package ").append(pkg).append(";\n\n");
        }
        s.append("import javax.annotation.processing.Generated;\n\n");
        s.append("/**\n * How {@link ").append(type).append("} is sent to and read from topic ").append(info.topic())
            .append(", generated by Black Marlin.\n * Don't edit this file: change the @Event type and rebuild.\n */\n");
        s.append("@Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\n");
        s.append("public final class ").append(simple).append(" implements dev.blackmarlin.kafka.EventType<").append(type).append("> {\n\n");
        s.append("    /** The one instance generated wiring uses. */\n");
        s.append("    public static final ").append(simple).append(" TYPE = new ").append(simple).append("();\n\n");
        s.append("    /** For java.util.ServiceLoader; use {@link #TYPE}. */\n");
        s.append("    public ").append(simple).append("() {\n    }\n\n");
        s.append("    @Override\n    public String topic() {\n        return ").append(RepositoryGenerator.q(info.topic())).append(";\n    }\n\n");
        s.append("    @Override\n    public Class<").append(type).append("> type() {\n        return ").append(type).append(".class;\n    }\n\n");
        s.append("    @Override\n    public java.util.List<Class<? extends ").append(type).append(">> classes() {\n        return java.util.List.of(")
            .append(String.join(", ", info.records().stream().map(r -> r.getQualifiedName() + ".class").toList())).append(");\n    }\n\n");
        // key
        s.append("    @Override\n    public String key(").append(type).append(" event) {\n");
        if (!sealed) {
            RecordComponentElement key = info.keys().get(info.type());
            s.append("        return ").append(key == null ? "null" : keyText(key, "event")).append(";\n");
        } else {
            s.append("        return switch (event) {\n");
            for (TypeElement r : info.records()) {
                RecordComponentElement key = info.keys().get(r);
                s.append("            case ").append(r.getQualifiedName()).append(" e -> ").append(key == null ? "null" : keyText(key, "e")).append(";\n");
            }
            s.append("        };\n");
        }
        s.append("    }\n\n");
        // name
        s.append("    @Override\n    public String name(").append(type).append(" event) {\n");
        if (!sealed) {
            s.append("        return null;\n");
        } else {
            s.append("        return switch (event) {\n");
            for (TypeElement r : info.records()) {
                s.append("            case ").append(r.getQualifiedName()).append(" e -> ").append(RepositoryGenerator.q(r.getSimpleName().toString())).append(";\n");
            }
            s.append("        };\n");
        }
        s.append("    }\n\n");
        // read
        s.append("    @Override\n    public ").append(type).append(" read(byte[] json, String name) {\n");
        if (!sealed) {
            s.append("        return dev.blackmarlin.core.json.Json.read(json, ").append(type).append(".class);\n");
        } else {
            List<String> names = info.records().stream().map(r -> r.getSimpleName().toString()).toList();
            s.append("        return switch (name == null ? \"\" : name) {\n");
            for (TypeElement r : info.records()) {
                s.append("            case ").append(RepositoryGenerator.q(r.getSimpleName().toString())).append(" -> dev.blackmarlin.core.json.Json.read(json, ")
                    .append(r.getQualifiedName()).append(".class);\n");
            }
            s.append("            default -> throw new IllegalArgumentException(\"the marlin-type header is \" + (name == null ? \"missing\" : \"'\" + name + \"'\")\n")
                .append("                + \", but ").append(info.type().getSimpleName()).append(" events are one of ").append(String.join(", ", names)).append(".\");\n");
            s.append("        };\n");
        }
        s.append("    }\n\n");
        // validate
        s.append("    @Override\n    public void validate(").append(type).append(" event) {\n");
        if (!sealed) {
            if (validation.needsValidator(info.type())) {
                s.append("        ").append(validation.validatorName(info.type())).append(".checked(event);\n");
            }
        } else {
            s.append("        switch (event) {\n");
            for (TypeElement r : info.records()) {
                s.append("            case ").append(r.getQualifiedName()).append(" e -> ");
                s.append(validation.needsValidator(r) ? validation.validatorName(r) + ".checked(e);\n" : "{\n            }\n");
            }
            s.append("        }\n");
        }
        s.append("    }\n}\n");
        try {
            var file = env.getFiler().createSourceFile(name, info.type());
            try (Writer out = file.openWriter()) {
                out.write(s.toString());
            }
        } catch (javax.annotation.processing.FilerException e) {
            // Written in an earlier round.
        } catch (IOException e) {
            fail.accept(info.type(), "Couldn't write " + name + ": " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- consumers

    /** Checks one consumer method; null after reporting what's wrong. */
    Method check(ExecutableElement m, TypeElement owner, BiConsumer<Element, String> fail) {
        AnnotationMirror a = ScheduledJobs.annotation(m, CONSUMER);
        String where = owner.getSimpleName() + "." + m.getSimpleName();
        String group = String.valueOf(value(a, "group")).strip();
        int concurrency = (Integer) value(a, "concurrency");
        int attempts = (Integer) value(a, "attempts");
        if (!group.isEmpty() && !group.matches("[A-Za-z0-9._-]+")) {
            fail.accept(m, "@Consumer on " + where + ": group \"" + group + "\" isn't a consumer group name. Use letters, digits,"
                + " '.', '_' and '-', such as billing-audit.");
            return null;
        }
        if (concurrency < 0) {
            fail.accept(m, "@Consumer on " + where + ": concurrency is " + concurrency + "; use 1 or more, or 0 to run none on this"
                + " instance.");
            return null;
        }
        if (attempts < 1) {
            fail.accept(m, "@Consumer on " + where + ": attempts is " + attempts + "; use 1 to send a failing event to the"
                + " dead-letter topic at once, or more to retry it first.");
            return null;
        }
        if (m.getModifiers().contains(Modifier.STATIC) || !m.getModifiers().contains(Modifier.PUBLIC)) {
            fail.accept(m, "@Consumer method " + where + " must be public and not static: consumers call it on the provider Black"
                + " Marlin creates.");
            return null;
        }
        var params = m.getParameters();
        boolean context = params.size() == 2 && params.get(1).asType().toString().equals(CONTEXT);
        if (params.isEmpty() || params.size() > 2 || params.size() == 2 && !context) {
            fail.accept(m, where + " is a @Consumer, so it takes the event, and optionally an EventContext: "
                + m.getSimpleName() + "(OrderPlaced event) or " + m.getSimpleName() + "(OrderPlaced event, EventContext context).");
            return null;
        }
        TypeMirror payload = params.getFirst().asType();
        if (payload.toString().equals(CONTEXT)) {
            fail.accept(m, where + " takes the EventContext first; the event comes first: " + m.getSimpleName()
                + "(OrderPlaced event, EventContext context).");
            return null;
        }
        if (payload.getKind() != TypeKind.DECLARED) {
            fail.accept(m, where + " takes a " + payload + ". A @Consumer takes an event: a record with @Event(\"topic\").");
            return null;
        }
        TypeElement event = (TypeElement) ((DeclaredType) payload).asElement();
        if (!isEvent(event)) {
            for (TypeMirror parent : event.getInterfaces()) {
                Element p = ((DeclaredType) parent).asElement();
                if (isEvent(p)) {
                    fail.accept(m, where + " takes " + event.getSimpleName() + ", one of the types on " + p.getSimpleName()
                        + "'s topic. Consume " + p.getSimpleName() + " and switch on it: " + m.getSimpleName() + "("
                        + p.getSimpleName() + " event).");
                    return null;
                }
            }
            String name = event.getQualifiedName().toString();
            boolean yours = event.getKind() == ElementKind.RECORD && !name.startsWith("java.") && !name.startsWith("javax.");
            fail.accept(m, where + " takes " + event.getSimpleName() + ", which has no @Event, so there's no topic to read."
                + (yours ? " Add @Event(\"topic\") to " + event.getSimpleName() + "."
                    : " A consumer takes a record with @Event(\"topic\"): write one with `marlin g event <name>`,"
                        + " and take it instead of " + event.getSimpleName() + "."));
            return null;
        }
        Info info = ensure(event, fail);
        if (info == null) {
            return null;
        }
        return new Method(m, info, group, context, concurrency, attempts);
    }

    /** The wiring that registers {@code consumer} on provider {@code var}. */
    String line(String container, String var, TypeElement owner, Method consumer, List<String> interceptors) {
        String source = owner.getSimpleName() + "#" + consumer.method().getSimpleName();
        String call = var + "." + consumer.method().getSimpleName() + (consumer.context() ? "(kafkaEvent, kafkaContext)" : "(kafkaEvent)");
        consumersByTopic.computeIfAbsent(consumer.event().topic(), t -> new java.util.LinkedHashSet<>()).add("{\"source\":"
            + MarlinProcessor.q(owner.getQualifiedName() + "#" + consumer.method().getSimpleName()) + ",\"group\":"
            + (consumer.group().isEmpty() ? "null" : MarlinProcessor.q(consumer.group())) + ",\"concurrency\":" + consumer.concurrency()
            + ",\"attempts\":" + consumer.attempts() + "}");
        return "        dev.blackmarlin.kafka.Consumers.of(" + container + ").consumer(" + consumer.event().generated() + ".TYPE, "
            + RepositoryGenerator.q(consumer.group()) + ",\n            (kafkaEvent, kafkaContext) -> " + call + ", "
            + RepositoryGenerator.q(source) + ", " + consumer.concurrency() + ", " + consumer.attempts()
            + (interceptors.isEmpty() ? "" : ", List.of(" + String.join(", ", interceptors) + ")") + ");";
    }

    /** The event types checked in this build. */
    List<Info> infos() {
        return List.copyOf(infos.values());
    }

    /** The generated {@code _Event} classes, for META-INF/services/dev.blackmarlin.kafka.EventType. */
    Set<String> generated() {
        return generated;
    }

    /** {@code "events"} in marlin-metadata.json: each topic with its type, key and consumers. */
    List<String> metadata() {
        List<String> out = new ArrayList<>();
        for (Info info : infos.values()) {
            List<String> keys = new ArrayList<>();
            info.keys().forEach((record, key) -> keys.add(MarlinProcessor.q(record.getQualifiedName() + "." + key.getSimpleName())));
            out.add("{\"topic\":" + MarlinProcessor.q(info.topic()) + ",\"type\":" + MarlinProcessor.q(info.type().getQualifiedName().toString())
                + ",\"records\":[" + String.join(",", info.records().stream().map(r -> MarlinProcessor.q(r.getQualifiedName().toString())).toList())
                + "],\"keys\":[" + String.join(",", keys) + "],\"consumers\":["
                + String.join(",", consumersByTopic.getOrDefault(info.topic(), Set.of())) + "]}");
        }
        return out;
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
