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

/** A small HTTP client bound to a running test app. Sends and reads JSON. */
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
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(30));
        headers.forEach(request::header);
        if (body == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            String json = body instanceof String s ? s : Json.write(body);
            if (headers.keySet().stream().noneMatch("Content-Type"::equalsIgnoreCase)) {
                request.header("Content-Type", "application/json");
            }
            request.method(method, HttpRequest.BodyPublishers.ofString(json));
        }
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
