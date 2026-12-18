package dev.blackmarlin.client;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/** One attempt of a call, as {@link Interceptor}s see it. Headers and the URI can be changed. */
public final class OutgoingRequest {

    private final String method;
    private URI uri;
    private final Map<String, List<String>> headers;
    private final byte[] body;
    private final int attempt;

    OutgoingRequest(String method, URI uri, Map<String, List<String>> headers, byte[] body, int attempt) {
        this.method = method;
        this.uri = uri;
        this.headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.forEach((name, values) -> this.headers.put(name, new ArrayList<>(values)));
        this.body = body;
        this.attempt = attempt;
    }

    public String method() {
        return method;
    }

    public URI uri() {
        return uri;
    }

    /** Sends this attempt somewhere else. */
    public OutgoingRequest uri(URI uri) {
        this.uri = uri;
        return this;
    }

    /** The first value of a header. Names are case-insensitive. */
    public Optional<String> header(String name) {
        List<String> values = headers.get(name);
        return values == null || values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
    }

    /** Sets a header, replacing any value it had. */
    public OutgoingRequest header(String name, String value) {
        headers.put(name, new ArrayList<>(List.of(value)));
        return this;
    }

    public OutgoingRequest removeHeader(String name) {
        headers.remove(name);
        return this;
    }

    /** Every header, read-only. */
    public Map<String, List<String>> headers() {
        return Collections.unmodifiableMap(headers);
    }

    /** The body as sent, or null for none. Don't change it: it's sent again on a retry. */
    public byte[] body() {
        return body;
    }

    /** 0 for the first attempt, 1 for the first retry, and so on. */
    public int attempt() {
        return attempt;
    }
}
