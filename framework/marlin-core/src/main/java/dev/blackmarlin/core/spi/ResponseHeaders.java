package dev.blackmarlin.core.spi;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;

/**
 * The headers of a response as an engine sends them: each name once with one value, in the order
 * they were set, plus the {@code Set-Cookie} lines, one per cookie. A view over the headers Marlin
 * built, not a copy (ADR 0046): read it inside {@link Exchange#respond}, don't keep it.
 */
public final class ResponseHeaders {

    private static final String SET_COOKIE = "Set-Cookie";

    private final Map<String, String> headers;
    private final List<String> cookies;

    /**
     * @param headers every header but {@code Set-Cookie}, one value each
     * @param cookies the {@code Set-Cookie} values, one header line each
     */
    public ResponseHeaders(Map<String, String> headers, List<String> cookies) {
        this.headers = Objects.requireNonNull(headers, "headers");
        this.cookies = Objects.requireNonNull(cookies, "cookies");
    }

    /** Calls {@code header} with each name and value except {@code Set-Cookie}, in the order they were set. */
    public void forEach(BiConsumer<String, String> header) {
        headers.forEach(header);
    }

    /** The {@code Set-Cookie} values, each sent as its own header line; empty when there are none. */
    public List<String> cookies() {
        return cookies;
    }

    /**
     * The value of a header, matched case-insensitively, or null. {@code Set-Cookie} has several:
     * see {@link #cookies()}.
     */
    public String get(String name) {
        String value = headers.get(name);
        if (value != null) {
            return value;
        }
        for (Map.Entry<String, String> header : headers.entrySet()) {
            if (header.getKey().equalsIgnoreCase(name)) {
                return header.getValue();
            }
        }
        return null;
    }

    /** Every header as a name and its values, {@code Set-Cookie} last: a copy, for tests and engines that need one. */
    public Map<String, List<String>> toMap() {
        Map<String, List<String>> all = new LinkedHashMap<>();
        headers.forEach((name, value) -> all.put(name, List.of(value)));
        if (!cookies.isEmpty()) {
            all.put(SET_COOKIE, List.copyOf(cookies));
        }
        return all;
    }

    @Override
    public String toString() {
        return toMap().toString();
    }
}
