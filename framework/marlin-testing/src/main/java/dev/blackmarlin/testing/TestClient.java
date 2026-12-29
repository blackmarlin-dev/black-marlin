package dev.blackmarlin.testing;

import dev.blackmarlin.core.json.Json;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** A small HTTP client bound to a running test app. Sends and reads JSON, and posts forms with files. */
public final class TestClient {

    private final String baseUrl;
    private final Map<String, String> headers;
    private final TestAuthenticator users;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    TestClient(String baseUrl, TestAuthenticator users) {
        this(baseUrl, Map.of(), users);
    }

    private TestClient(String baseUrl, Map<String, String> headers, TestAuthenticator users) {
        this.baseUrl = baseUrl;
        this.headers = headers;
        this.users = users;
    }

    /** A copy of this client that sends an extra header with every request. */
    public TestClient withHeader(String name, String value) {
        Map<String, String> copy = new LinkedHashMap<>(headers);
        copy.put(name, value);
        return new TestClient(baseUrl, copy, users);
    }

    /** A copy of this client whose requests come from {@code user}, signed in without a real token. */
    public TestClient as(TestUser user) {
        return withHeader(TestAuthenticator.HEADER, users.header(user));
    }

    /** A copy of this client that isn't signed in. */
    public TestClient anonymous() {
        Map<String, String> copy = new LinkedHashMap<>(headers);
        copy.remove(TestAuthenticator.HEADER);
        return new TestClient(baseUrl, copy, users);
    }

    public TestResponse get(String path) {
        return send("GET", path, null);
    }

    public TestResponse delete(String path) {
        return send("DELETE", path, null);
    }

    public TestResponse post(String path, Object body) {
        return send("POST", path, body);
    }

    public TestResponse put(String path, Object body) {
        return send("PUT", path, body);
    }

    public TestResponse send(String method, String path, Object body) {
        if (body == null) {
            return exchange(method, path, HttpRequest.BodyPublishers.noBody(), null);
        }
        String json = body instanceof String s ? s : Json.write(body);
        return exchange(method, path, HttpRequest.BodyPublishers.ofString(json), "application/json");
    }

    /**
     * Opens a route's server-sent events (ADR 0064). Send {@code Last-Event-ID} with
     * {@link #withHeader(String, String)} to test resuming.
     *
     * @param path the path, with any query
     * @return the stream; close it to leave
     */
    public TestEvents events(String path) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path)).header("Accept", "text/event-stream");
        headers.forEach(request::header);
        try {
            HttpResponse<java.io.InputStream> response = http.send(request.GET().build(), HttpResponse.BodyHandlers.ofInputStream());
            return new TestEvents("GET " + path, response.statusCode(), response.headers().map(), response.body());
        } catch (IOException e) {
            throw new IllegalStateException("GET " + path + " failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        }
    }

    /**
     * Connects to a {@code @Socket} (ADR 0069) as this client: its user and headers go with the
     * upgrade request.
     *
     * @param path the socket's path, with any query, such as {@code /chat?room=lobby}
     * @return the open connection; close it when done
     * @throws TestSocket.Rejected when the server refuses, with the HTTP status it answered
     */
    public TestSocket socket(String path) {
        return TestSocket.connect(http, baseUrl, path, headers);
    }

    /** A file for {@link #postForm(String, Map)}. */
    public record FilePart(String filename, String contentType, byte[] content) {
    }

    /** A file part named {@code filename}, of {@code contentType}, holding {@code content}. */
    public static FilePart file(String filename, String contentType, byte[] content) {
        return new FilePart(filename, contentType, content);
    }

    /**
     * Posts a {@code multipart/form-data} body, as a browser form with files does: the body an
     * {@code @Form} record reads.
     *
     * <pre>{@code
     * client.postForm("/avatars", Map.of("caption", "Me", "image", TestClient.file("me.png", "image/png", bytes)));
     * }</pre>
     *
     * @param path   the path
     * @param fields text values, {@link #file file} parts, or lists of either for a repeated name
     * @return the response
     */
    public TestResponse postForm(String path, Map<String, ?> fields) {
        String boundary = "marlin-test-" + java.util.UUID.randomUUID();
        java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
        fields.forEach((name, value) -> {
            for (Object part : value instanceof java.util.Collection<?> values ? values : java.util.List.of(value)) {
                StringBuilder head = new StringBuilder("--").append(boundary).append("\r\n")
                    .append("Content-Disposition: form-data; name=\"").append(quoted(name)).append('"');
                byte[] content;
                if (part instanceof FilePart file) {
                    head.append("; filename=\"").append(quoted(file.filename())).append("\"\r\nContent-Type: ")
                        .append(file.contentType() == null ? "application/octet-stream" : file.contentType());
                    content = file.content();
                } else {
                    content = String.valueOf(part).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                }
                body.writeBytes(head.append("\r\n\r\n").toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                body.writeBytes(content);
                body.writeBytes("\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            }
        });
        body.writeBytes(("--" + boundary + "--\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        return exchange("POST", path, HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()),
            "multipart/form-data; boundary=" + boundary);
    }

    /** Escapes a name the way browsers do in form-data headers. */
    private static String quoted(String name) {
        return name.replace("\"", "%22").replace("\r", "%0D").replace("\n", "%0A");
    }

    private TestResponse exchange(String method, String path, HttpRequest.BodyPublisher body, String contentType) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(30));
        headers.forEach(request::header);
        if (contentType != null && headers.keySet().stream().noneMatch("Content-Type"::equalsIgnoreCase)) {
            request.header("Content-Type", contentType);
        }
        request.method(method, body);
        try {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new TestResponse(response.statusCode(), response.body(), response.headers().map());
        } catch (IOException e) {
            throw new IllegalStateException(method + " " + path + " failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        }
    }
}
