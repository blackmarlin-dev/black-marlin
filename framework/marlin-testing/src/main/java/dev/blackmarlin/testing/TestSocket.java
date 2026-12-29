package dev.blackmarlin.testing;

import dev.blackmarlin.core.json.Json;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * A WebSocket connection to a test app's {@code @Socket} (ADR 0069), from
 * {@link TestClient#socket(String)}. Messages are kept as they arrive; {@link #next()} waits for
 * the next one, up to five seconds.
 *
 * <pre>{@code
 * try (TestSocket chat = client.as(ada).socket("/chat?room=lobby")) {
 *     chat.send("say", Map.of("text", "hello"));
 *     assertEquals("hello", chat.next("said").data(Said.class).text());
 * }
 * }</pre>
 */
public final class TestSocket implements AutoCloseable {

    private static final Duration WAIT = Duration.ofSeconds(5);

    /**
     * A text message: its type and data when it's an envelope ({@code {"type": ..., "data": ...}}),
     * and the text as sent.
     */
    public record Message(String type, Object data, String text) {

        /** The data read into a class, such as a record. */
        public <T> T data(Class<T> type) {
            return Json.read(Json.write(data), type);
        }
    }

    /** How the connection closed. */
    public record Closed(int code, String reason) {
    }

    /** The server refused the connection; it answered over HTTP instead. */
    public static final class Rejected extends RuntimeException {

        private final int status;

        Rejected(String path, int status) {
            super("Connecting to " + path + " was refused with " + status + ".");
            this.status = status;
        }

        /** The HTTP status the server answered with, such as 401. */
        public int status() {
            return status;
        }
    }

    private final String path;
    private final WebSocket socket;
    private final LinkedBlockingQueue<Object> received;

    private TestSocket(String path, WebSocket socket, LinkedBlockingQueue<Object> received) {
        this.path = path;
        this.socket = socket;
        this.received = received;
    }

    static TestSocket connect(HttpClient http, String baseUrl, String path, Map<String, String> headers) {
        LinkedBlockingQueue<Object> received = new LinkedBlockingQueue<>();
        WebSocket.Builder builder = http.newWebSocketBuilder().connectTimeout(WAIT);
        headers.forEach(builder::header);
        URI uri = URI.create(baseUrl.replaceFirst("^http", "ws") + path);
        try {
            WebSocket socket = builder.buildAsync(uri, new Listener(received)).join();
            return new TestSocket(path, socket, received);
        } catch (CompletionException e) {
            if (e.getCause() instanceof WebSocketHandshakeException refused) {
                throw new Rejected(path, refused.getResponse().statusCode());
            }
            throw new IllegalStateException("Connecting to " + path + " failed: " + e.getCause(), e.getCause());
        }
    }

    /** Sends {@code {"type": type, "data": data}}. */
    public TestSocket send(String type, Object data) {
        return sendText("{\"type\":" + Json.write(type) + ",\"data\":" + Json.write(data) + "}");
    }

    /** Sends a text message as it is. */
    public TestSocket sendText(String text) {
        socket.sendText(text, true).join();
        return this;
    }

    /** Sends a binary message. */
    public TestSocket sendBinary(byte[] bytes) {
        socket.sendBinary(ByteBuffer.wrap(bytes), true).join();
        return this;
    }

    /** The next text message, waiting up to five seconds. */
    public Message next() {
        Object item = take("a message");
        if (item instanceof Message message) {
            return message;
        }
        throw new AssertionError("Expected a message from " + path + ", but " + describe(item) + ".");
    }

    /** The next text message, which must be of {@code type}. */
    public Message next(String type) {
        Message message = next();
        if (!type.equals(message.type())) {
            throw new AssertionError("Expected a " + type + " message from " + path + ", but got " + message.text());
        }
        return message;
    }

    /**
     * The next text message of {@code type}, skipping others, waiting up to five seconds: for a
     * socket that sends things the test isn't about, such as presence messages (ADR 0096).
     */
    public Message waitFor(String type) {
        long deadline = System.nanoTime() + WAIT.toNanos();
        List<String> skipped = new ArrayList<>();
        while (true) {
            Object item = poll(deadline);
            if (item instanceof Message message) {
                if (type.equals(message.type())) {
                    return message;
                }
                skipped.add(message.type());
            } else if (item instanceof byte[]) {
                skipped.add("binary");
            } else {
                throw new AssertionError("Expected a " + type + " message from " + path + ", but "
                    + (item == null ? "none came within " + WAIT.toSeconds() + "s" : describe(item))
                    + (skipped.isEmpty() ? "" : " (skipped " + String.join(", ", skipped) + ")") + ".");
            }
        }
    }

    /** The next binary message, waiting up to five seconds. */
    public byte[] nextBinary() {
        Object item = take("a binary message");
        if (item instanceof byte[] bytes) {
            return bytes;
        }
        throw new AssertionError("Expected a binary message from " + path + ", but " + describe(item) + ".");
    }

    /** How the server closed the connection, waiting up to five seconds; messages before it are skipped. */
    public Closed closed() {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (true) {
            Object item = poll(deadline);
            if (item == null) {
                throw new AssertionError("Expected " + path + " to close within " + WAIT.toSeconds() + "s, but it stayed open.");
            }
            if (item instanceof Closed closed) {
                return closed;
            }
        }
    }

    /** Closes the connection normally. */
    @Override
    public void close() {
        if (!socket.isOutputClosed()) {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "").exceptionally(e -> null).join();
        }
        socket.abort();
    }

    private Object take(String what) {
        Object item = poll(System.nanoTime() + WAIT.toNanos());
        if (item == null) {
            throw new AssertionError("Expected " + what + " from " + path + " within " + WAIT.toSeconds() + "s, but none came.");
        }
        return item;
    }

    private Object poll(long deadline) {
        try {
            return received.poll(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        }
    }

    private static String describe(Object item) {
        return switch (item) {
            case Closed(int code, String reason) -> "it closed with " + code + (reason.isEmpty() ? "" : " (" + reason + ")");
            case byte[] bytes -> "got " + bytes.length + " bytes of binary";
            case Message message -> "got " + message.text();
            default -> "got " + item;
        };
    }

    /** Collects what arrives, joining frames into messages. */
    private static final class Listener implements WebSocket.Listener {

        private final LinkedBlockingQueue<Object> received;
        private final StringBuilder text = new StringBuilder();
        private final ByteArrayOutputStream binary = new ByteArrayOutputStream();

        Listener(LinkedBlockingQueue<Object> received) {
            this.received = received;
        }

        @Override
        public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            text.append(data);
            if (last) {
                String message = text.toString();
                text.setLength(0);
                received.add(parse(message));
            }
            socket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket socket, ByteBuffer data, boolean last) {
            byte[] bytes = new byte[data.remaining()];
            data.get(bytes);
            binary.writeBytes(bytes);
            if (last) {
                received.add(binary.toByteArray());
                binary.reset();
            }
            socket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
            received.add(new Closed(code, reason));
            return null;
        }

        @Override
        public void onError(WebSocket socket, Throwable error) {
            received.add(new Closed(1006, String.valueOf(error.getMessage())));
        }

        private static Message parse(String text) {
            try {
                if (Json.parse(text) instanceof Map<?, ?> envelope && envelope.get("type") instanceof String type) {
                    return new Message(type, envelope.get("data"), text);
                }
            } catch (RuntimeException notJson) {
                // A raw text message.
            }
            return new Message(null, null, text);
        }
    }
}
