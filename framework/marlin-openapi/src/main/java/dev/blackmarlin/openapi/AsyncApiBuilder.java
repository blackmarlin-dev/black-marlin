package dev.blackmarlin.openapi;

import dev.blackmarlin.core.json.Json;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds an AsyncAPI 3.0 document from the {@code events} in {@code marlin-metadata.json}: a
 * channel per topic, with its message, and a dead-letter channel where the app consumes; a send
 * operation per topic, since {@code Events.publish} takes every event the app declares, and a
 * receive operation per {@code @Consumer} method, with its consumer group.
 */
final class AsyncApiBuilder {

    /** What the document says about the app: its name and version, brokers and default group. */
    /** What the document says about the app; {@code moneyMinorUnits} is {@code marlin.money.json: minor-units}. */
    record App(String title, String version, String bootstrapServers, String groupId, boolean moneyMinorUnits) {
    }

    private AsyncApiBuilder() {
    }

    /** The metadata files on the class path, parsed. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> metadata(ClassLoader loader) {
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            Enumeration<URL> files = loader.getResources("META-INF/marlin/marlin-metadata.json");
            while (files.hasMoreElements()) {
                try (InputStream in = files.nextElement().openStream()) {
                    out.add((Map<String, Object>) Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8)));
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read marlin-metadata.json", e);
        }
        return out;
    }

    /** Whether any metadata file lists events. */
    static boolean hasEvents(List<Map<String, Object>> metadata) {
        return metadata.stream().anyMatch(m -> m.get("events") instanceof List<?> l && !l.isEmpty());
    }

    @SuppressWarnings("unchecked")
    static String build(List<Map<String, Object>> metadata, App app) {
        List<Map<String, Object>> events = new ArrayList<>();
        Map<String, Object> schemas = new LinkedHashMap<>();
        for (Map<String, Object> m : metadata) {
            events.addAll((List<Map<String, Object>>) m.getOrDefault("events", List.of()));
            ((Map<String, Object>) m.getOrDefault("schemas", Map.of())).forEach((type, fields) ->
                schemas.put(SpecBuilder.simple(type), SpecBuilder.objectSchema((List<Map<String, Object>>) fields)));
            ((Map<String, Object>) m.getOrDefault("enums", Map.of())).forEach((type, constants) ->
                schemas.put(SpecBuilder.simple(type), Map.of("type", "string", "enum", constants)));
            ((Map<String, Object>) m.getOrDefault("unions", Map.of())).forEach((type, permitted) ->
                schemas.put(SpecBuilder.simple(type), Map.of("oneOf", ((List<String>) permitted).stream()
                    .map(p -> Map.of("$ref", "#/components/schemas/" + SpecBuilder.simple(p))).toList())));
        }

        // marlin-money's Money (ADR 0083), when an event holds one.
        if (Json.write(schemas).contains("\"#/components/schemas/Money\"")) {
            schemas.putIfAbsent("Money", SpecBuilder.money(app.moneyMinorUnits()));
        }

        Map<String, Object> channels = new LinkedHashMap<>();
        Map<String, Object> operations = new LinkedHashMap<>();
        Map<String, Object> messages = new LinkedHashMap<>();
        for (Map<String, Object> event : events) {
            String topic = (String) event.get("topic");
            String type = SpecBuilder.simple((String) event.get("type"));
            List<String> records = ((List<String>) event.getOrDefault("records", List.of())).stream().map(SpecBuilder::simple).toList();
            boolean sealed = records.size() > 1 || !records.contains(type);
            List<Map<String, Object>> consumers = (List<Map<String, Object>>) event.getOrDefault("consumers", List.of());

            messages.put(type, message(type, records, sealed, !((List<?>) event.getOrDefault("keys", List.of())).isEmpty(), false));
            String channel = id(topic);
            channels.put(channel, channel(topic, type));
            operations.put("send" + type, operation("send", channel, type,
                "Published with events.publish: sent at once, or through the outbox after the transaction commits.", null));
            for (Map<String, Object> consumer : consumers) {
                String source = (String) consumer.get("source");
                String group = consumer.get("group") instanceof String g ? g : app.groupId();
                String handler = SpecBuilder.simple(source.substring(0, source.indexOf('#'))) + "_" + source.substring(source.indexOf('#') + 1);
                Map<String, Object> op = operation("receive", channel, type, "Consumed by " + SpecBuilder.simple(source.replace('#', '.'))
                    + ": " + consumer.get("attempts") + " attempts, then " + topic + ".dlt.", group);
                op.put("x-marlin-concurrency", consumer.get("concurrency"));
                operations.put("receive" + type + "_" + handler, op);
            }
            if (!consumers.isEmpty()) {
                String dlt = topic + ".dlt";
                messages.put(type + "DeadLetter", message(type, records, sealed, true, true));
                channels.put(id(dlt), channel(dlt, type + "DeadLetter"));
                operations.put("send" + type + "DeadLetter", operation("send", id(dlt), type + "DeadLetter",
                    "Events the consumers gave up on, with why in the marlin-error header.", null));
            }
        }

        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("asyncapi", "3.0.0");
        doc.put("info", Map.of("title", app.title(), "version", app.version()));
        doc.put("defaultContentType", "application/json");
        if (app.bootstrapServers() != null && !app.bootstrapServers().isBlank()) {
            Map<String, Object> servers = new LinkedHashMap<>();
            String[] hosts = app.bootstrapServers().split(",");
            for (int i = 0; i < hosts.length; i++) {
                servers.put(i == 0 ? "kafka" : "kafka-" + (i + 1), Map.of("host", hosts[i].strip(), "protocol", "kafka"));
            }
            doc.put("servers", servers);
        }
        doc.put("channels", channels);
        doc.put("operations", operations);
        doc.put("components", Map.of("messages", messages, "schemas", schemas));
        return Json.write(doc);
    }

    /** A channel id: AsyncAPI allows letters, digits, {@code _} and {@code -}, so a topic's dots become underscores. */
    static String id(String topic) {
        return topic.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    private static Map<String, Object> channel(String topic, String message) {
        Map<String, Object> channel = new LinkedHashMap<>();
        channel.put("address", topic);
        channel.put("messages", Map.of(message, Map.of("$ref", "#/components/messages/" + message)));
        return channel;
    }

    private static Map<String, Object> operation(String action, String channel, String message, String description, String group) {
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("action", action);
        op.put("channel", Map.of("$ref", "#/channels/" + channel));
        op.put("messages", List.of(Map.of("$ref", "#/channels/" + channel + "/messages/" + message)));
        op.put("description", description);
        if (group != null) {
            op.put("bindings", Map.of("kafka", Map.of("groupId", Map.of("type", "string", "enum", List.of(group)))));
        }
        return op;
    }

    private static Map<String, Object> message(String type, List<String> records, boolean sealed, boolean keyed, boolean deadLetter) {
        Map<String, Object> headers = new LinkedHashMap<>();
        headers.put("marlin-tenant", Map.of("type", "string", "description", "The tenant the event was published for"));
        if (sealed) {
            headers.put("marlin-type", Map.of("type", "string", "enum", records, "description", "Which record the payload is"));
        }
        if (deadLetter) {
            headers.put("marlin-error", Map.of("type", "string", "description", "Why the event couldn't be handled"));
            headers.put("marlin-original-topic", Map.of("type", "string"));
            headers.put("marlin-original-partition", Map.of("type", "string"));
            headers.put("marlin-original-offset", Map.of("type", "string"));
            headers.put("marlin-attempts", Map.of("type", "string", "description", "How often it was tried"));
            headers.put("marlin-consumer", Map.of("type", "string", "description", "The consumer method that gave up"));
        }
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("name", deadLetter ? type + "DeadLetter" : type);
        message.put("headers", Map.of("type", "object", "properties", headers));
        message.put("payload", Map.of("$ref", "#/components/schemas/" + type));
        if (keyed) {
            message.put("bindings", Map.of("kafka", Map.of("key", Map.of("type", "string",
                "description", deadLetter ? "The original event's key" : "The event's @Key component, as text"))));
        }
        return message;
    }
}
