package dev.blackmarlin.testing;

import dev.blackmarlin.core.json.Json;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * A route's server-sent events (ADR 0064), opened by {@link TestClient#events(String)}. Read
 * each event with {@link #next()}; close it to leave, as a browser tab closing does.
 *
 * <pre>{@code
 * try (TestEvents events = client.events("/orders/live")) {
 *     client.post("/orders", new NewOrder("Blue shoes"));
 *     TestEvents.Event placed = events.next();
 *     assertEquals("placed", placed.name());
 *     assertEquals("Blue shoes", placed.data(Order.class).name());
 * }
 * }</pre>
 */
public final class TestEvents implements AutoCloseable {

    /** One event: its name ({@code message} when the server gave none), id and data as sent. */
    public record Event(String name, String id, String data) {

        /** The data parsed as JSON into a type. */
        public <T> T data(Class<T> type) {
            return Json.read(data, type);
        }

        /** The data parsed as JSON into maps, lists and values. */
        public Object json() {
            return Json.parse(data);
        }
    }

    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final Event END = new Event("", null, "");

    private final String request;
    private final int status;
    private final String body;
    private final Map<String, List<String>> headers;
    private final InputStream in;
    private final BlockingQueue<Event> events = new LinkedBlockingQueue<>();
    private final List<Event> seen = new ArrayList<>();
    private volatile boolean ended;

    TestEvents(String request, int status, Map<String, List<String>> headers, InputStream in) throws IOException {
        this.request = request;
        this.status = status;
        this.headers = headers;
        boolean stream = status == 200 && header("Content-Type").orElse("").startsWith("text/event-stream");
        if (!stream) {
            // A refusal, such as a 400 or 401: its problem document, to assert on.
            try (in) {
                this.body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            this.in = null;
            ended = true;
            return;
        }
        this.body = "";
        this.in = in;
        Thread.ofVirtual().name("marlin-test-events").start(this::read);
    }

    /** The response status: 200 when the stream opened. */
    public int status() {
        return status;
    }

    /** The body of a response that didn't open a stream, such as a problem document; empty otherwise. */
    public String body() {
        return body;
    }

    public Optional<String> header(String name) {
        return headers.entrySet().stream()
            .filter(e -> e.getKey().equalsIgnoreCase(name))
            .flatMap(e -> e.getValue().stream())
            .findFirst();
    }

    /** The next event, waiting up to 5 seconds for it. */
    public Event next() {
        return next(WAIT);
    }

    /** The next event, waiting up to {@code timeout} for it. */
    public Event next(Duration timeout) {
        if (in == null) {
            throw new AssertionError(request + " didn't open a stream: it answered " + status + " " + body);
        }
        Event event;
        try {
            event = ended && events.isEmpty() ? END : events.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted waiting for an event on " + request, e);
        }
        if (event == null) {
            throw new AssertionError("No event on " + request + " within " + timeout.toMillis() + " ms. Events so far: " + seen);
        }
        if (event == END) {
            events.offer(END);
            throw new AssertionError("The server ended " + request + ". Events so far: " + seen);
        }
        seen.add(event);
        return event;
    }

    /** The next event, which must be named {@code name}. */
    public Event next(String name) {
        Event event = next();
        if (!event.name().equals(name)) {
            throw new AssertionError("Expected a '" + name + "' event on " + request + " but got '" + event.name() + "': " + event.data());
        }
        return event;
    }

    /** Whether the server has ended the stream (events already received can still be read). */
    public boolean ended() {
        return ended;
    }

    /**
     * Leaves the stream, as a client going away does. The server notices at its next write or
     * heartbeat ({@code marlin.server.events.heartbeat}), then runs the stream's {@code onClose} tasks.
     */
    @Override
    public void close() {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
                // Closing anyway.
            }
        }
    }

    private void read() {
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            List<String> data = new ArrayList<>();
            String name = "";
            String id = null;
            String line;
            while ((line = lines.readLine()) != null) {
                if (line.isEmpty()) {
                    if (!data.isEmpty()) {
                        events.offer(new Event(name.isEmpty() ? "message" : name, id, String.join("\n", data)));
                    }
                    data.clear();
                    name = "";
                    continue;
                }
                if (line.startsWith(":")) {
                    continue;
                }
                int colon = line.indexOf(':');
                String field = colon < 0 ? line : line.substring(0, colon);
                String value = colon < 0 ? "" : line.substring(colon + 1);
                if (value.startsWith(" ")) {
                    value = value.substring(1);
                }
                switch (field) {
                    case "data" -> data.add(value);
                    case "event" -> name = value;
                    case "id" -> id = value;
                    default -> {
                        // retry and unknown fields: nothing to keep.
                    }
                }
            }
        } catch (IOException ignored) {
            // Closed by close(), or the server went away: either way the stream has ended.
        } finally {
            ended = true;
            events.offer(END);
        }
    }
}
