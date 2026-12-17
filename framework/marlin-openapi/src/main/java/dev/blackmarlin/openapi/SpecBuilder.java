package dev.blackmarlin.openapi;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.Route;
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

/** Builds an OpenAPI 3.1 document from {@code META-INF/marlin/marlin-metadata.json}. */
final class SpecBuilder {

    private SpecBuilder() {
    }

    @SuppressWarnings("unchecked")
    static String build(MarlinApp app) {
        List<Map<String, Object>> routes = new ArrayList<>();
        Map<String, Object> schemas = new LinkedHashMap<>();
        try {
            Enumeration<URL> files = SpecBuilder.class.getClassLoader().getResources("META-INF/marlin/marlin-metadata.json");
            while (files.hasMoreElements()) {
                try (InputStream in = files.nextElement().openStream()) {
                    Map<String, Object> metadata = (Map<String, Object>) Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    routes.addAll((List<Map<String, Object>>) metadata.getOrDefault("routes", List.of()));
                    ((Map<String, Object>) metadata.getOrDefault("schemas", Map.of())).forEach((type, fields) ->
                        schemas.put(simple(type), objectSchema((List<Map<String, Object>>) fields)));
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read marlin-metadata.json", e);
        }

        Map<String, Object> paths = new LinkedHashMap<>();
        for (Map<String, Object> route : routes) {
            String path = Route.normalize(app.globalPrefix(), (String) route.get("path"));
            String method = ((String) route.get("method")).toLowerCase();
            String handler = (String) route.get("handler");
            String controller = simple(handler.substring(0, handler.indexOf('#')));

            Map<String, Object> operation = new LinkedHashMap<>();
            operation.put("operationId", controller + "_" + handler.substring(handler.indexOf('#') + 1));
            operation.put("tags", List.of(controller.replace("Controller", "")));
            List<Object> parameters = new ArrayList<>();
            for (Map<String, Object> p : (List<Map<String, Object>>) route.get("params")) {
                Map<String, Object> parameter = new LinkedHashMap<>();
                parameter.put("name", p.get("name"));
                parameter.put("in", p.get("in"));
                parameter.put("required", "path".equals(p.get("in")));
                parameter.put("schema", schema((String) p.get("type")));
                parameters.add(parameter);
            }
            if (!parameters.isEmpty()) {
                operation.put("parameters", parameters);
            }
            if (route.get("body") != null) {
                operation.put("requestBody", Map.of("required", true,
                    "content", Map.of("application/json", Map.of("schema", schema((String) route.get("body"))))));
            }
            Map<String, Object> responses = new LinkedHashMap<>();
            String status = String.valueOf(((Number) route.get("status")).intValue());
            if (route.get("returns") != null) {
                responses.put(status, Map.of("description", "Success",
                    "content", Map.of("application/json", Map.of("schema", schema((String) route.get("returns"))))));
            } else {
                responses.put(status, Map.of("description", "Success"));
            }
            responses.put("default", Map.of("description", "Error (RFC 9457 problem)",
                "content", Map.of("application/problem+json", Map.of("schema", Map.of("$ref", "#/components/schemas/Problem")))));
            operation.put("responses", responses);
            if (!((List<?>) route.get("guards")).isEmpty()) {
                operation.put("x-marlin-guards", route.get("guards"));
            }
            ((Map<String, Object>) paths.computeIfAbsent(path, k -> new LinkedHashMap<>())).put(method, operation);
        }

        schemas.put("Problem", Map.of("type", "object", "properties", Map.of(
            "type", Map.of("type", "string"), "title", Map.of("type", "string"),
            "status", Map.of("type", "integer"), "detail", Map.of("type", "string"))));

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("openapi", "3.1.0");
        spec.put("info", Map.of(
            "title", app.config().getString("app.name", "Black Marlin app"),
            "version", app.config().getString("app.version", "0.1.0")));
        spec.put("paths", paths);
        spec.put("components", Map.of("schemas", schemas));
        return Json.write(spec);
    }

    private static Map<String, Object> objectSchema(List<Map<String, Object>> fields) {
        Map<String, Object> properties = new LinkedHashMap<>();
        for (Map<String, Object> field : fields) {
            properties.put((String) field.get("name"), schema((String) field.get("type")));
        }
        return Map.of("type", "object", "properties", properties);
    }

    /** Maps a Java type name, such as {@code java.util.List<com.acme.User>}, to a JSON schema. */
    static Map<String, Object> schema(String type) {
        String t = type.replaceAll("@[\\w.]+ ", "").trim();
        int lt = t.indexOf('<');
        String raw = lt < 0 ? t : t.substring(0, lt);
        String argument = lt < 0 ? null : t.substring(lt + 1, t.lastIndexOf('>'));
        return switch (raw) {
            case "java.lang.String", "char", "java.lang.Character" -> Map.of("type", "string");
            case "java.util.UUID" -> Map.of("type", "string", "format", "uuid");
            case "java.net.URI" -> Map.of("type", "string", "format", "uri");
            case "int", "java.lang.Integer", "short", "java.lang.Short" -> Map.of("type", "integer", "format", "int32");
            case "long", "java.lang.Long", "java.math.BigInteger" -> Map.of("type", "integer", "format", "int64");
            case "double", "java.lang.Double", "float", "java.lang.Float", "java.math.BigDecimal" -> Map.of("type", "number");
            case "boolean", "java.lang.Boolean" -> Map.of("type", "boolean");
            case "java.time.Instant", "java.time.OffsetDateTime", "java.time.ZonedDateTime", "java.time.LocalDateTime" ->
                Map.of("type", "string", "format", "date-time");
            case "java.time.LocalDate" -> Map.of("type", "string", "format", "date");
            case "java.util.List", "java.util.Set", "java.util.Collection" ->
                Map.of("type", "array", "items", argument == null ? Map.of() : schema(argument));
            case "java.util.Optional" -> argument == null ? Map.of() : schema(argument);
            case "java.util.Map" -> Map.of("type", "object");
            default -> raw.contains(".") && Character.isUpperCase(simple(raw).charAt(0))
                ? Map.of("$ref", "#/components/schemas/" + simple(raw))
                : Map.of("type", "object");
        };
    }

    private static String simple(String qualified) {
        return qualified.substring(qualified.lastIndexOf('.') + 1);
    }
}
