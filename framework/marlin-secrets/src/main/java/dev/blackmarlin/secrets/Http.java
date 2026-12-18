package dev.blackmarlin.secrets;

import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.config.SecretSource;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The HTTP calls secret stores make while config loads: short timeouts, and errors that name the fix. */
final class Http {

    static final JsonMapper JSON = JsonMapper.builder().build();

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    record Response(int status, String body) {
    }

    private final HttpClient client;

    private Http(HttpClient client) {
        this.client = client;
    }

    static Http standard() {
        return new Http(HttpClient.newBuilder().connectTimeout(TIMEOUT).build());
    }

    /** Trusts the JVM's CAs, or only the PEM certificates in the file a setting names. */
    static Http withCa(SecretSource.Context context, String setting) {
        Optional<String> file = context.setting().apply(setting).filter(f -> !f.isBlank());
        if (file.isEmpty()) {
            return standard();
        }
        Path path = context.workingDir().resolve(file.get().strip());
        try (InputStream in = Files.newInputStream(path)) {
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            int i = 0;
            for (Certificate certificate : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                store.setCertificateEntry("ca-" + i++, certificate);
            }
            if (i == 0) {
                throw new ConfigException(setting + " is " + path + ", which holds no certificate. Point it at the PEM file of"
                    + " the CA that signed the server's certificate.");
            }
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(null, trust.getTrustManagers(), null);
            return new Http(HttpClient.newBuilder().connectTimeout(TIMEOUT).sslContext(ssl).build());
        } catch (ConfigException e) {
            throw e;
        } catch (Exception e) {
            throw new ConfigException("Cannot read the CA certificates in " + path + " (" + setting + "): " + e.getMessage()
                + ". Point it at a PEM file.", e);
        }
    }

    Response get(String url, Map<String, String> headers) {
        return send(HttpRequest.newBuilder(URI.create(url)).GET(), url, headers);
    }

    Response post(String url, Map<String, String> headers, String contentType, String body) {
        return send(HttpRequest.newBuilder(URI.create(url)).POST(HttpRequest.BodyPublishers.ofString(body))
            .header("Content-Type", contentType), url, headers);
    }

    private Response send(HttpRequest.Builder request, String url, Map<String, String> headers) {
        request.timeout(TIMEOUT);
        headers.forEach(request::header);
        try {
            HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.body());
        } catch (IOException e) {
            String host = URI.create(url).getHost();
            throw new ConfigException("Cannot reach " + host + " to read secrets: " + (e.getMessage() == null
                ? e.getClass().getSimpleName() : e.getMessage()) + ". Check the address, and that the app can reach it.", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConfigException("Interrupted while reading secrets from " + URI.create(url).getHost(), e);
        }
    }

    static JsonNode json(Response response) {
        try {
            return JSON.readTree(response.body());
        } catch (RuntimeException e) {
            throw new ConfigException("A secret store answered with something that isn't JSON: " + abbreviate(response.body())
                + ". Check that the address points at the store's API.", e);
        }
    }

    /** The store's own error message, shortened; never a secret, since error bodies don't hold values. */
    static String error(Response response) {
        try {
            JsonNode body = JSON.readTree(response.body());
            if (body.path("errors").isArray() && !body.path("errors").isEmpty()) {
                return abbreviate(body.path("errors").get(0).asString());
            }
            for (String field : new String[] {"message", "Message"}) {
                if (body.path(field).isString()) {
                    return abbreviate(body.path(field).asString());
                }
            }
            if (body.path("error").isObject() && body.path("error").path("message").isString()) {
                return abbreviate(body.path("error").path("message").asString());
            }
        } catch (RuntimeException e) {
            // Not JSON; show the start of the text.
        }
        return abbreviate(response.body());
    }

    private static String abbreviate(String text) {
        String line = text == null ? "" : text.strip().replaceAll("\\s+", " ").replaceAll("\\.$", "");
        return line.isEmpty() ? "no details" : line.length() > 200 ? line.substring(0, 200) + "..." : line;
    }
}
