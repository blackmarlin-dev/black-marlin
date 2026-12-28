package dev.blackmarlin.openapi;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.Problem;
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

    /** {@code marlin.json.big-decimal-as-string} while a document is built: BigDecimal is then a string. */
    static final ScopedValue<Boolean> DECIMAL_STRINGS = ScopedValue.newInstance();

    static String build(MarlinApp app) {
        return ScopedValue.where(DECIMAL_STRINGS, app.config().getBoolean("marlin.json.big-decimal-as-string", false))
            .call(() -> document(app));
    }

    @SuppressWarnings("unchecked")
    private static String document(MarlinApp app) {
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
                    // Enums are sent by constant name, so a field of one refers to a string schema listing them.
                    ((Map<String, Object>) metadata.getOrDefault("enums", Map.of())).forEach((type, constants) ->
                        schemas.put(simple(type), Map.of("type", "string", "enum", constants)));
                    // A sealed interface is sent as whichever record it is, so it's one of their schemas.
                    ((Map<String, Object>) metadata.getOrDefault("unions", Map.of())).forEach((type, permitted) ->
                        schemas.put(simple(type), Map.of("oneOf", ((List<String>) permitted).stream()
                            .map(p -> Map.of("$ref", "#/components/schemas/" + simple(p))).toList())));
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read marlin-metadata.json", e);
        }

        // Security schemes come from the app's authenticators, such as bearerAuth from JwtAuthenticator.
        Map<String, Object> securitySchemes = new LinkedHashMap<>();
        app.authenticators().forEach(a -> securitySchemes.putAll(a.openApiSchemes()));
        List<Object> security = securitySchemes.keySet().stream().map(name -> (Object) Map.of(name, List.of())).toList();

        Map<String, Object> paths = new LinkedHashMap<>();
        for (Map<String, Object> route : routes) {
            String path = Route.normalize(app.globalPrefix(), (String) route.get("path"));
            String method = ((String) route.get("method")).toLowerCase();
            String handler = (String) route.get("handler");
            String controller = simple(handler.substring(0, handler.indexOf('#')));

            Map<String, Object> operation = new LinkedHashMap<>();
            operation.put("operationId", controller + "_" + handler.substring(handler.indexOf('#') + 1));
            operation.put("tags", List.of(controller.replace("Controller", "")));
            // Cache tags (ADR 0043): what a GET reads and what a change refreshes, for client generators.
            for (String kind : List.of("reads", "changes")) {
                if (route.get(kind) instanceof List<?> tags && !tags.isEmpty()) {
                    operation.put("x-marlin-" + kind, tags);
                }
            }
            List<Object> parameters = new ArrayList<>();
            for (Map<String, Object> p : (List<Map<String, Object>>) route.get("params")) {
                Map<String, Object> parameter = new LinkedHashMap<>();
                parameter.put("name", p.get("name"));
                parameter.put("in", p.get("in"));
                parameter.put("required", Boolean.TRUE.equals(p.get("required")) || "path".equals(p.get("in")));
                parameter.put("schema", withConstraints(schema((String) p.get("type")), p.get("constraints")));
                parameters.add(parameter);
            }
            Map<String, Object> idempotent = (Map<String, Object>) route.get("idempotent");
            if (idempotent != null) {
                Map<String, Object> key = new LinkedHashMap<>();
                key.put("name", "Idempotency-Key");
                key.put("in", "header");
                key.put("required", Boolean.TRUE.equals(idempotent.get("required")));
                key.put("description", "A unique value per operation, such as a UUID. Retrying with the same key returns"
                    + " the first response (with Idempotent-Replayed: true) instead of running the operation again."
                    + " Responses are kept for " + idempotent.get("ttl") + ".");
                key.put("schema", Map.of("type", "string", "maxLength", 255));
                parameters.add(key);
            }
            if (!parameters.isEmpty()) {
                operation.put("parameters", parameters);
            }
            if (route.get("body") != null) {
                String media = route.get("bodyMedia") instanceof String m ? m : "application/json";
                operation.put("requestBody", Map.of("required", true,
                    "content", Map.of(media, Map.of("schema", schema((String) route.get("body"))))));
            }
            Map<String, Object> responses = new LinkedHashMap<>();
            String status = String.valueOf(((Number) route.get("status")).intValue());
            if (Boolean.TRUE.equals(route.get("events"))) {
                // Server-sent events (ADR 0064): one event per message, kept open until either side closes it.
                responses.put(status, Map.of("description", "A stream of server-sent events. Each event has an optional"
                    + " name and id and JSON or text data; reconnect with Last-Event-ID to resume.",
                    "content", Map.of("text/event-stream", Map.of("schema", Map.of("type", "string")))));
                responses.put("503", Map.of("description", "The app is shutting down; reconnect after Retry-After"));
            } else if ("dev.blackmarlin.core.http.Download".equals(route.get("returns"))) {
                Map<String, Object> binary = Map.of("application/octet-stream",
                    Map.of("schema", Map.of("type", "string", "format", "binary")));
                responses.put(status, Map.of("description", "The file", "content", binary));
                responses.put("206", Map.of("description", "Part of the file, for a Range request", "content", binary));
                responses.put("304", Map.of("description", "Not modified since the ETag or date the request sent"));
            } else if ("dev.blackmarlin.core.http.View".equals(route.get("returns"))) {
                responses.put(status, Map.of("description", "An HTML page",
                    "content", Map.of("text/html", Map.of("schema", Map.of("type", "string")))));
            } else if (Boolean.TRUE.equals(route.get("response")) && route.get("statuses") instanceof List<?> listed) {
                // A Response<T> (ADR 0075): every status @Status lists, each with the body unless it has none.
                for (Object listedCode : listed) {
                    int code = ((Number) listedCode).intValue();
                    boolean hasBody = route.get("returns") != null && code != 204 && code != 304 && (code < 300 || code >= 400);
                    responses.put(String.valueOf(code), hasBody
                        ? Map.of("description", describe(code), "content",
                            Map.of("application/json", Map.of("schema", schema((String) route.get("returns")))))
                        : Map.of("description", describe(code)));
                }
            } else if (route.get("returns") != null) {
                responses.put(status, Map.of("description", "Success",
                    "content", Map.of("application/json", Map.of("schema", schema((String) route.get("returns"))))));
            } else {
                responses.put(status, Map.of("description", "Success"));
            }
            if (idempotent != null) {
                Map<String, Object> problemContent = Map.of("application/problem+json",
                    Map.of("schema", Map.of("$ref", "#/components/schemas/Problem")));
                responses.put("409", Map.of("description", "A request with this Idempotency-Key is still running;"
                    + " retry after Retry-After seconds", "content", problemContent));
                responses.put("422", Map.of("description", "This Idempotency-Key was already used for a different"
                    + " request", "content", problemContent));
            }
            Map<String, Object> rateLimit = (Map<String, Object>) route.get("rateLimit");
            if (rateLimit != null) {
                Map<String, Object> integer = Map.of("schema", Map.of("type", "integer"));
                Map<String, Object> headers = new LinkedHashMap<>();
                headers.put("Retry-After", withDescription(integer, "Seconds to wait before retrying"));
                headers.put("RateLimit-Limit", withDescription(integer, "Requests allowed per window"));
                headers.put("RateLimit-Remaining", withDescription(integer, "Requests left in the window"));
                headers.put("RateLimit-Reset", withDescription(integer, "Seconds until the window ends"));
                responses.put("429", Map.of("description", "Too many requests: " + rateLimit.get("requests") + " per "
                    + rateLimit.get("per") + " " + rateLimitScope(rateLimit.get("by")) + "; retry after Retry-After seconds",
                    "headers", headers,
                    "content", Map.of("application/problem+json", Map.of("schema", Map.of("$ref", "#/components/schemas/Problem")))));
                operation.put("x-marlin-rate-limit", rateLimit);
            }
            Map<String, Object> access = (Map<String, Object>) route.get("access");
            if (access != null && !Boolean.TRUE.equals(access.get("public"))) {
                Map<String, Object> problemContent = Map.of("application/problem+json",
                    Map.of("schema", Map.of("$ref", "#/components/schemas/Problem")));
                String summary = (String) access.get("summary");
                Object secondFactor = access.get("secondFactor");
                // The summary ends with the second factor; roles and permissions are what a 403 is about.
                int factorAt = summary.indexOf(", and a second factor");
                String names = factorAt < 0 ? summary : summary.substring(0, factorAt);
                responses.put("401", Map.of("description", secondFactor == null ? "Not signed in, or the credential is invalid"
                    : "Not signed in, the credential is invalid, or the sign-in lacks " + summary.substring(factorAt + 6)
                    + " (WWW-Authenticate: Bearer error=\"insufficient_user_authentication\")", "content", problemContent));
                if (!"signed in".equals(names)) {
                    responses.put("403", Map.of("description", "Signed in, but without " + names, "content", problemContent));
                }
                if (secondFactor != null) {
                    operation.put("x-second-factor", secondFactor);
                }
                if (!security.isEmpty()) {
                    operation.put("security", security);
                }
                boolean byDefault = "app default".equals(access.get("from"));
                operation.put("description", "Requires: " + summary + (byDefault ? " (the app's default)" : "") + ".");
            }
            if (access != null) {
                operation.put("x-marlin-access", access.get("summary"));
                // Routes relying on the root module's @Authenticated (ADR 0034) say so, for review.
                if ("app default".equals(access.get("from"))) {
                    operation.put("x-marlin-access-from", "app default");
                }
            }
            if (route.get("errors") instanceof List<?> errors && !errors.isEmpty()) {
                // Your own exceptions (ADR 0051): a status each; a mapper's answer is code, so only listed.
                for (Object listed : errors) {
                    Map<String, Object> error = (Map<String, Object>) listed;
                    if (!(error.get("status") instanceof Number number)) {
                        continue;
                    }
                    String exception = (String) error.get("exception");
                    String line = (error.get("title") instanceof String title ? title : Problem.reason(number.intValue()))
                        + " (" + exception.substring(exception.lastIndexOf('.') + 1) + ")";
                    String code = String.valueOf(number.intValue());
                    Map<String, Object> response = new LinkedHashMap<>((Map<String, Object>) responses.getOrDefault(code,
                        Map.of("content", Map.of("application/problem+json", Map.of("schema", Map.of("$ref", "#/components/schemas/Problem"))))));
                    response.put("description", response.get("description") instanceof String before ? before + "; " + line : line);
                    responses.put(code, response);
                }
                operation.put("x-marlin-errors", errors);
            }
            responses.put("default", Map.of("description", "Error (RFC 9457 problem)",
                "content", Map.of("application/problem+json", Map.of("schema", Map.of("$ref", "#/components/schemas/Problem")))));
            operation.put("responses", responses);
            if (!((List<?>) route.get("guards")).isEmpty()) {
                operation.put("x-marlin-guards", route.get("guards"));
            }
            if (route.get("interceptors") instanceof List<?> interceptors && !interceptors.isEmpty()) {
                operation.put("x-marlin-interceptors", interceptors);
            }
            ((Map<String, Object>) paths.computeIfAbsent(path, k -> new LinkedHashMap<>())).put(method, operation);
        }

        Map<String, Object> problem = new LinkedHashMap<>();
        problem.put("type", Map.of("type", "string"));
        problem.put("title", Map.of("type", "string"));
        problem.put("status", Map.of("type", "integer"));
        problem.put("detail", Map.of("type", "string"));
        problem.put("errors", Map.of("type", "array", "description", "Every invalid field, on validation errors",
            "items", Map.of("type", "object", "required", List.of("field", "message"), "properties", Map.of(
                "field", Map.of("type", "string", "examples", List.of("lines[0].quantity")),
                "message", Map.of("type", "string", "examples", List.of("must be greater than 0"))))));
        schemas.put("Problem", Map.of("type", "object", "properties", problem));
        if (Json.write(Map.of("paths", paths, "schemas", schemas)).contains("\"" + MONEY_REF + "\"")) {
            schemas.putIfAbsent("Money", money("minor-units".equals(app.config().getString("marlin.money.json", "decimal-string"))));
        }

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("openapi", "3.1.0");
        spec.put("info", Map.of(
            "title", app.config().getString("app.name", "Black Marlin app"),
            "version", app.config().getString("app.version", "0.1.0")));
        spec.put("paths", paths);
        Map<String, Object> components = new LinkedHashMap<>();
        components.put("schemas", schemas);
        if (!securitySchemes.isEmpty()) {
            components.put("securitySchemes", securitySchemes);
        }
        spec.put("components", components);
        return Json.write(spec);
    }

    private static final String MONEY = "dev.blackmarlin.money.Money";
    private static final String MONEY_REF = "#/components/schemas/Money";

    /** marlin-money's Money (ADR 0083): the amount a string, or whole minor units in minor-units mode. */
    static Map<String, Object> money(boolean minorUnits) {
        Map<String, Object> amount = new LinkedHashMap<>();
        if (minorUnits) {
            amount.put("type", "integer");
            amount.put("format", "int64");
            amount.put("description", "In the currency's minor units, such as kobo or cents");
            amount.put("examples", List.of(125000));
        } else {
            amount.put("type", "string");
            amount.put("pattern", "^-?[0-9]+(\\.[0-9]+)?$");
            amount.put("description", "A decimal, with at most the currency's decimals");
            amount.put("examples", List.of("1250.00"));
        }
        Map<String, Object> currency = new LinkedHashMap<>();
        currency.put("type", "string");
        currency.put("description", "An ISO 4217 code, or one the app declares");
        currency.put("examples", List.of("NGN"));
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("amount", amount);
        properties.put("currency", currency);
        Map<String, Object> money = new LinkedHashMap<>();
        money.put("type", "object");
        money.put("required", List.of("amount", "currency"));
        money.put("properties", properties);
        return money;
    }

    /** A Money field with @Currencies or @InCurrency: Money, with the currencies it takes. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> moneyField(Object constraints) {
        if (!(constraints instanceof Map<?, ?> keywords) || !(keywords.get("x-marlin-currencies") instanceof List<?> codes)) {
            return Map.of("$ref", MONEY_REF);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("allOf", List.of(Map.of("$ref", MONEY_REF),
            Map.of("properties", Map.of("currency", Map.of("enum", codes)))));
        if (keywords.get("x-marlin-in-currency") instanceof String fixed) {
            out.put("description", "In " + fixed + ". A request may send the amount alone, such as \"1250.00\".");
        }
        return out;
    }

    static Map<String, Object> objectSchema(List<Map<String, Object>> fields) {
        Map<String, Object> properties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        for (Map<String, Object> field : fields) {
            String name = (String) field.get("name");
            String type = (String) field.get("type");
            properties.put(name, MONEY.equals(type) || ("java.util.Optional<" + MONEY + ">").equals(type)
                ? moneyField(field.get("constraints"))
                : withConstraints(schema(type), field.get("constraints")));
            if (Boolean.TRUE.equals(field.get("required"))) {
                required.add(name);
            }
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        if (!required.isEmpty()) {
            schema.put("required", required);
        }
        return schema;
    }

    /** Adds the JSON Schema keywords the processor derived from constraint annotations. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> withConstraints(Map<String, Object> schema, Object constraints) {
        if (!(constraints instanceof Map<?, ?> keywords) || keywords.isEmpty() || schema.containsKey("$ref")) {
            return schema;
        }
        Map<String, Object> merged = new LinkedHashMap<>(schema);
        merged.putAll((Map<String, Object>) keywords);
        return merged;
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
            case "dev.blackmarlin.core.http.Upload" -> Map.of("type", "string", "format", "binary");
            case "java.net.URI" -> Map.of("type", "string", "format", "uri");
            case MONEY -> Map.of("$ref", MONEY_REF);
            case "dev.blackmarlin.money.Currency" -> Map.of("type", "string", "description", "An ISO 4217 code, or one the app declares",
                "examples", List.of("NGN"));
            case "int", "java.lang.Integer", "short", "java.lang.Short" -> Map.of("type", "integer", "format", "int32");
            case "long", "java.lang.Long", "java.math.BigInteger" -> Map.of("type", "integer", "format", "int64");
            case "java.math.BigDecimal" -> DECIMAL_STRINGS.orElse(false)
                ? Map.of("type", "string", "format", "decimal", "examples", List.of("1250.50")) : Map.of("type", "number");
            case "double", "java.lang.Double", "float", "java.lang.Float" -> Map.of("type", "number");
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

    static String simple(String qualified) {
        return qualified.substring(qualified.lastIndexOf('.') + 1);
    }

    private static Map<String, Object> withDescription(Map<String, Object> header, String description) {
        Map<String, Object> out = new LinkedHashMap<>(header);
        out.put("description", description);
        return out;
    }

    private static String rateLimitScope(Object by) {
        return switch (String.valueOf(by)) {
            case "IP" -> "per client address";
            case "ROUTE" -> "for all callers together";
            default -> "per caller";
        };
    }

    /** A listed status's description in OpenAPI. */
    private static String describe(int code) {
        return switch (code) {
            case 200 -> "OK";
            case 201 -> "Created; Location names the new resource";
            case 202 -> "Accepted; the work finishes later";
            case 204 -> "No content";
            case 301, 302, 303, 307, 308 -> "Redirect to Location";
            case 304 -> "Not modified";
            default -> code < 300 ? "Success" : code < 400 ? "Redirect" : "Error";
        };
    }
}
