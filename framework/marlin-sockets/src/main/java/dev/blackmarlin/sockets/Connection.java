package dev.blackmarlin.sockets;

import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.errors.ErrorAnswer;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.json.JsonException;
import dev.blackmarlin.core.validation.ValidationException;
import io.helidon.common.buffers.BufferData;
import io.helidon.webserver.spi.ServerConnection;
import io.helidon.websocket.WsSession;
import java.io.ByteArrayOutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One open connection. Helidon reads frames on the connection's thread and hands them here, so a
 * connection's messages are handled one at a time, in order. Sends go into a bounded queue that
 * the connection's own writer thread empties, so a slow client never holds up whoever sends to
 * it; a client that lets the queue fill is closed with 1013.
 */
final class Connection implements SocketSession {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.sockets");
    /** How long a closing connection waits for the client's close before it drops the connection. */
    private static final long CLOSE_WAIT_NANOS = TimeUnit.SECONDS.toNanos(5);

    /** What the writer thread sends. */
    private sealed interface Out {
    }

    private record Text(String text) implements Out {
    }

    private record Binary(byte[] bytes) implements Out {
    }

    private record Ping() implements Out {
    }

    private record Close(int code, String reason) implements Out {
    }

    private final String id = UUID.randomUUID().toString();
    private final SocketEndpoint endpoint;
    private final SocketsFeature.Runtime runtime;
    private final SocketExchange exchange;
    private final Principal caller;
    private final Map<String, List<String>> query;
    private final WsSession ws;
    private final ArrayBlockingQueue<Out> outbox;
    /** Released once the close frame is written, or the connection has ended without one. */
    private final java.util.concurrent.CountDownLatch closeSent = new java.util.concurrent.CountDownLatch(1);
    private final Set<String> rooms = ConcurrentHashMap.newKeySet();
    private final Map<String, Object> attributes = new ConcurrentHashMap<>();
    private final AtomicBoolean closing = new AtomicBoolean();
    private final AtomicBoolean finished = new AtomicBoolean();
    private final long expiresAt;
    private volatile CloseReason closedWith;
    private volatile long closingSince;
    private volatile long lastSeen = System.nanoTime();
    private volatile long lastActivity = System.nanoTime();
    private volatile long nextPing;
    private volatile Thread writer;
    // Read only on the connection's thread.
    private final StringBuilder text = new StringBuilder();
    private ByteArrayOutputStream binary;
    private long windowStart = System.nanoTime();
    private int windowCount;
    private final Instant openedAt = Instant.now();
    private final java.util.concurrent.atomic.AtomicLong received = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong sent = new java.util.concurrent.atomic.AtomicLong();

    Connection(SocketEndpoint endpoint, SocketsFeature.Runtime runtime, SocketExchange exchange, Principal caller, WsSession ws) {
        this.endpoint = endpoint;
        this.runtime = runtime;
        this.exchange = exchange;
        this.caller = caller;
        this.ws = ws;
        this.query = parse(exchange.rawQuery());
        this.outbox = new ArrayBlockingQueue<>(runtime.limits().sendQueue());
        this.nextPing = System.nanoTime() + runtime.limits().pingInterval().toNanos();
        this.expiresAt = expiry(caller);
    }

    // ------------------------------------------------------------------ SocketSession

    @Override
    public String id() {
        return id;
    }

    @Override
    public String path() {
        return exchange.rawPath();
    }

    @Override
    public Optional<String> query(String name) {
        List<String> values = query.get(name);
        return values == null || values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
    }

    @Override
    public Optional<String> header(String name) {
        List<String> values = exchange.header(name);
        return values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
    }

    @Override
    public Optional<Principal> caller() {
        return Optional.ofNullable(caller);
    }

    @Override
    public Principal user() {
        if (caller == null) {
            throw new IllegalStateException("Nobody signed in on this connection to " + path() + ", which " + endpoint.source()
                + " lets anyone open (@Public). Use session.caller(), which is empty then, or put @Authenticated on the socket.");
        }
        return caller;
    }

    @Override
    public void send(String type, Object data) {
        queueText(envelope(type, data));
    }

    @Override
    public void sendText(String text) {
        queueText(java.util.Objects.requireNonNull(text));
    }

    @Override
    public void sendBinary(byte[] bytes) {
        queue(new Binary(bytes.clone()));
    }

    @Override
    public void join(String room) {
        if (room.startsWith(Sockets.USER_ROOM)) {
            throw new IllegalArgumentException("Rooms starting with " + Sockets.USER_ROOM + " are Marlin's, one per caller."
                + " Reach a caller with sockets.user(subject), and name your own rooms differently.");
        }
        if (!finished.get() && rooms.add(room)) {
            runtime.sockets().joined(this, room);
        }
    }

    @Override
    public void leave(String room) {
        if (rooms.remove(room)) {
            runtime.sockets().left(this, room);
        }
    }

    @Override
    public Set<String> rooms() {
        return rooms.stream().filter(r -> !r.startsWith(Sockets.USER_ROOM)).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /** Every room, Marlin's own included, for leaving them all on close. */
    Collection<String> joined() {
        return List.copyOf(rooms);
    }

    @Override
    public void status(String status) {
        if (!endpoint.presence()) {
            throw new IllegalStateException(endpoint.source() + " doesn't track presence, so a connection has no status."
                + " Put @Presence on the socket.");
        }
        if (caller == null) {
            throw new IllegalStateException("Nobody signed in on this connection to " + path() + ", and presence tracks"
                + " accounts. Check session.caller() first.");
        }
        String problem = statusProblem(status);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        runtime.sockets().presence().status(this, status);
    }

    /** Why {@code status} isn't allowed, or null when it is. */
    private String statusProblem(String status) {
        List<String> allowed = endpoint.statuses();
        if (!allowed.isEmpty()) {
            return status != null && allowed.contains(status) ? null : "A status on " + path() + " is one of "
                + String.join(", ", allowed) + ", not " + (status == null ? "nothing" : "\"" + status + "\"") + ".";
        }
        if (status == null || status.isBlank() || status.length() > 32) {
            return "A status is 1 to 32 characters, such as \"away\".";
        }
        return null;
    }

    /** The socket this connection is to. */
    SocketEndpoint endpoint() {
        return endpoint;
    }

    /** Whether presence tracks this connection: a signed-in caller on a {@link Presence} socket. */
    boolean tracked() {
        return caller != null && endpoint.presence();
    }

    Instant openedAt() {
        return openedAt;
    }

    long received() {
        return received.get();
    }

    long sent() {
        return sent.get();
    }

    int queued() {
        return outbox.size();
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T attribute(String name) {
        return (T) attributes.get(name);
    }

    @Override
    public void attribute(String name, Object value) {
        if (value == null) {
            attributes.remove(name);
        } else {
            attributes.put(name, value);
        }
    }

    @Override
    public boolean open() {
        return !closing.get() && !finished.get();
    }

    @Override
    public void close() {
        close(CloseReason.NORMAL, "");
    }

    @Override
    public void close(int code, String reason) {
        if (!(code == 1000 || (code >= 3000 && code <= 4999) || (code >= 1001 && code <= 1014 && code != 1004 && code != 1005
            && code != 1006))) {
            throw new IllegalArgumentException("WebSocket close code " + code + " can't be sent. Use 1000 for a normal close,"
                + " or 4000 to 4999 for the app's own reasons.");
        }
        String shown = reason == null ? "" : reason;
        if (shown.getBytes(StandardCharsets.UTF_8).length > 123) {
            throw new IllegalArgumentException("A close reason can be up to 123 bytes of UTF-8, but this one is "
                + shown.getBytes(StandardCharsets.UTF_8).length + ". Shorten it, and send details in a message first.");
        }
        closeWith(code, shown);
    }

    // ------------------------------------------------------------------ the connection's life

    /** Runs once the client is connected: starts the writer, joins the caller's room, runs {@code @OnOpen}. */
    void start() {
        runtime.sockets().opened(this);
        if (tracked()) {
            runtime.sockets().presence().opened(this);
        }
        if (caller != null) {
            rooms.add(Sockets.USER_ROOM + caller.subject());
            runtime.sockets().joined(this, Sockets.USER_ROOM + caller.subject());
        }
        writer = Thread.ofVirtual().name("marlin-socket-writer " + path()).start(this::write);
        SocketEndpoint.OpenHandler onOpen = endpoint.openHandler();
        if (onOpen == null) {
            return;
        }
        try {
            run(() -> onOpen.handle(this));
        } catch (Exception e) {
            int status = status(e);
            if (status >= 500) {
                LOG.log(System.Logger.Level.ERROR, endpoint.source() + "'s @OnOpen failed, so the connection to " + path()
                    + " was closed with 1011", e);
                closeWith(CloseReason.FAILED, "Couldn't open");
            } else {
                closeWith(4000 + status, shortReason(message(e, status)));
            }
        }
    }

    /** A text frame, or part of one. */
    void receiveText(String part, boolean last) {
        seen();
        if (!fits(part.getBytes(StandardCharsets.UTF_8).length + (long) text.length())) {
            return;
        }
        text.append(part);
        if (last) {
            String message = text.toString();
            text.setLength(0);
            if (counted()) {
                handleText(message);
            }
        }
    }

    /** A binary frame, or part of one. */
    void receiveBinary(BufferData part, boolean last) {
        seen();
        if (endpoint.binaryHandler() == null) {
            closeWith(CloseReason.UNSUPPORTED, "This socket takes text messages");
            return;
        }
        if (binary == null) {
            binary = new ByteArrayOutputStream();
        }
        byte[] bytes = part.readBytes();
        if (!fits(binary.size() + (long) bytes.length)) {
            binary = null;
            return;
        }
        binary.writeBytes(bytes);
        if (last) {
            byte[] message = binary.toByteArray();
            binary = null;
            if (counted()) {
                lastActivity = System.nanoTime();
                received.incrementAndGet();
                runtime.log().binary(this, "in", message.length);
                try {
                    run(() -> endpoint.binaryHandler().handle(this, message));
                } catch (Exception e) {
                    replyError(null, e);
                }
            }
        }
    }

    /** Any frame from the client, pongs included, shows it's still there. */
    void seen() {
        lastSeen = System.nanoTime();
    }

    /**
     * Called every second: pings when one is due, and closes a connection whose client stopped
     * answering, that has been idle too long, or whose caller's token has expired.
     */
    void tick(long now) {
        if (finished.get()) {
            return;
        }
        if (closing.get()) {
            if (now - closingSince > CLOSE_WAIT_NANOS) {
                drop(closedWith == null ? new CloseReason(CloseReason.DROPPED, "") : closedWith);
            }
            return;
        }
        long ping = runtime.limits().pingInterval().toNanos();
        if (now - lastSeen > 2 * ping + TimeUnit.SECONDS.toNanos(1)) {
            drop(new CloseReason(CloseReason.DROPPED, "No answer to pings"));
            return;
        }
        if (now - expiresAt >= 0) {
            closeWith(CloseReason.TOKEN_EXPIRED, "Token expired");
            return;
        }
        if (now - lastActivity > runtime.limits().idleTimeout().toNanos()) {
            closeWith(CloseReason.NORMAL, "Idle for " + dev.blackmarlin.core.spi.Refusals.format(runtime.limits().idleTimeout()));
            return;
        }
        if (now - nextPing >= 0) {
            nextPing = now + ping;
            queue(new Ping());
        }
    }

    /** The client closed, or answered the server's close. */
    void closedByClient(int code, String reason) {
        finish(new CloseReason(code, reason));
    }

    /** The connection has ended, however it ended. */
    void ended(CloseReason reason) {
        finish(reason);
    }

    // ------------------------------------------------------------------ receiving

    private boolean fits(long size) {
        int max = runtime.limits().maxMessageSize();
        if (size <= max) {
            return true;
        }
        String limit = dev.blackmarlin.core.config.Config.formatSize(max);
        LOG.log(System.Logger.Level.INFO, "A client of " + path() + " sent a message larger than " + limit
            + ", so it was closed with 1009. Raise marlin.sockets.max-message-size if the client is right.");
        closeWith(CloseReason.TOO_LARGE, "Message over " + limit);
        return false;
    }

    /** Counts a message against the rate; false, after closing, when the client sends too many. */
    private boolean counted() {
        long now = System.nanoTime();
        if (now - windowStart >= 1_000_000_000L) {
            windowStart = now;
            windowCount = 0;
        }
        int max = runtime.limits().maxMessagesPerSecond();
        if (++windowCount > max) {
            LOG.log(System.Logger.Level.INFO, "A client of " + path() + " sent more than " + max + " messages in a second, so"
                + " it was closed with 1008. Raise marlin.sockets.max-messages-per-second if the client is right.");
            closeWith(CloseReason.POLICY, "Over " + max + " messages a second");
            return false;
        }
        return true;
    }

    private void handleText(String message) {
        lastActivity = System.nanoTime();
        received.incrementAndGet();
        runtime.log().text(this, "in", message);
        SocketEndpoint.TextHandler onText = endpoint.textHandler();
        if (onText != null) {
            try {
                run(() -> onText.handle(this, message));
            } catch (Exception e) {
                replyError(null, e);
            }
            return;
        }
        if (endpoint.messageTypes().isEmpty() && !endpoint.presence()) {
            closeWith(CloseReason.UNSUPPORTED, "This socket takes binary messages");
            return;
        }
        String example = endpoint.messageTypes().isEmpty() ? "presence.status" : endpoint.messageTypes().getFirst();
        Object parsed;
        try {
            parsed = Json.parse(message);
        } catch (JsonException e) {
            replyError(null, HttpStatusException.badRequest("A message must be JSON, such as {\"type\": \""
                + example + "\", \"data\": {...}}."));
            return;
        }
        if (!(parsed instanceof Map<?, ?> envelope) || !(envelope.get("type") instanceof String type) || type.isBlank()) {
            replyError(null, HttpStatusException.badRequest("A message needs a type, such as {\"type\": \""
                + example + "\", \"data\": {...}}."));
            return;
        }
        if (type.startsWith("presence.") && endpoint.presence()) {
            presenceMessage(type, envelope.get("data"));
            return;
        }
        SocketEndpoint.Message<?> handler = endpoint.message(type);
        if (handler == null) {
            replyError(type, new HttpStatusException(404, path() + " doesn't take " + type + " messages. It takes "
                + String.join(", ", endpoint.messageTypes()) + "."));
            return;
        }
        try {
            invoke(handler, envelope.get("data"));
        } catch (Exception e) {
            replyError(type, e);
        }
    }

    /** A {@code presence.*} message, which Marlin answers itself. */
    private void presenceMessage(String type, Object data) {
        if (!type.equals("presence.status")) {
            replyError(type, new HttpStatusException(404, "Clients send presence.status; Marlin sends the other presence"
                + " messages."));
            return;
        }
        if (caller == null) {
            replyError(type, HttpStatusException.unauthorized("Sign in to have a status: presence tracks accounts."));
            return;
        }
        Object status = data instanceof Map<?, ?> m ? m.get("status") : null;
        String problem = status instanceof String s ? statusProblem(s) : "A presence.status message is {\"type\":"
            + " \"presence.status\", \"data\": {\"status\": \"away\"}}.";
        if (problem != null) {
            replyError(type, HttpStatusException.badRequest(problem));
            return;
        }
        runtime.sockets().presence().status(this, (String) status);
    }

    private <T> void invoke(SocketEndpoint.Message<T> message, Object data) throws Exception {
        run(() -> {
            if (message.access() != null) {
                message.access().handle(Context.current(), () -> {
                });
            }
            T value = message.dataType() == null ? null : read(message, data);
            message.handler().handle(this, value);
        });
    }

    private static <T> T read(SocketEndpoint.Message<T> message, Object data) {
        if (data == null) {
            throw HttpStatusException.badRequest("A " + message.type() + " message needs data: {\"type\": \"" + message.type()
                + "\", \"data\": {...}}.");
        }
        try {
            return Json.read(Json.write(data), message.dataType());
        } catch (JsonException e) {
            throw HttpStatusException.badRequest("The " + message.type() + " message's data isn't a "
                + message.dataType().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** Work that runs as a request: the caller signed in, {@code Context.current()}, audit and SQL logging. */
    private void run(Work work) throws Exception {
        runtime.app().call(exchange, () -> {
            if (caller != null) {
                Context ctx = Context.current();
                ctx.attribute(Principal.ATTRIBUTE, caller);
                ctx.attribute(Context.SUBJECT, caller.subject());
            }
            work.run();
            return null;
        });
    }

    @FunctionalInterface
    private interface Work {
        void run() throws Exception;
    }

    /** Tells the client a message failed, as an {@code error} message; the connection stays open. */
    private void replyError(String replyTo, Exception e) {
        int status = status(e);
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("replyTo", replyTo);
        error.put("status", status);
        error.put("message", message(e, status));
        if (e instanceof ValidationException invalid) {
            List<Map<String, String>> errors = new ArrayList<>();
            invalid.violations().forEach(v -> errors.add(Map.of("field", v.field(), "message", v.message())));
            error.put("errors", errors);
        }
        if (status >= 500) {
            LOG.log(System.Logger.Level.ERROR, (replyTo == null ? "A message" : "A " + replyTo + " message") + " to " + path()
                + " failed", e);
        }
        queueText(envelope("error", error));
    }

    private int status(Exception e) {
        if (e instanceof HttpStatusException http) {
            return http.responseStatus();
        }
        return runtime.app().errors().answer(e).map(ErrorAnswer::status).orElse(500);
    }

    private String message(Exception e, int status) {
        if (e instanceof ValidationException) {
            return "The data isn't valid.";
        }
        if (e instanceof HttpStatusException http) {
            return runtime.expose() ? http.getMessage() : http.detail();
        }
        Optional<ErrorAnswer> answer = runtime.app().errors().answer(e);
        if (answer.isPresent() && answer.get().detail() != null) {
            return answer.get().detail();
        }
        return status < 500 || !runtime.expose() ? "Something went wrong." : e.toString();
    }

    private static String shortReason(String message) {
        byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= 123) {
            return message;
        }
        return new String(bytes, 0, 120, StandardCharsets.UTF_8).replaceAll("[\\uFFFD]+$", "") + "...";
    }

    // ------------------------------------------------------------------ sending

    void queueText(String text) {
        queue(new Text(text));
    }

    private void queue(Out out) {
        if (closing.get() || finished.get()) {
            return;
        }
        if (!(out instanceof Ping)) {
            lastActivity = System.nanoTime();
        }
        if (!outbox.offer(out)) {
            tooSlow();
        }
    }

    /** The writer thread: sends what's queued, in order, until the connection closes. */
    private void write() {
        try {
            while (!finished.get()) {
                Out out = outbox.take();
                switch (out) {
                    case Text(String t) -> {
                        ws.send(t, true);
                        sent.incrementAndGet();
                        runtime.log().text(this, "out", t);
                    }
                    case Binary(byte[] bytes) -> {
                        ws.send(BufferData.create(bytes), true);
                        sent.incrementAndGet();
                        runtime.log().binary(this, "out", bytes.length);
                    }
                    case Ping() -> ws.ping(BufferData.empty());
                    case Close(int code, String reason) -> {
                        try {
                            ws.close(code, reason);
                        } finally {
                            closeSent.countDown();
                        }
                        return;
                    }
                }
            }
        } catch (InterruptedException e) {
            // The connection ended.
        } catch (RuntimeException e) {
            // The client is gone: Helidon reports a failed write this way.
            drop(new CloseReason(CloseReason.DROPPED, ""));
        }
    }

    /** Starts a clean close: what's queued is sent first, then the close frame. */
    private void closeWith(int code, String reason) {
        if (finished.get() || !closing.compareAndSet(false, true)) {
            return;
        }
        closedWith = new CloseReason(code, reason);
        closingSince = System.nanoTime();
        if (!outbox.offer(new Close(code, reason))) {
            forceClose(code, reason);
        }
    }

    /** The queue is full: the client isn't reading. */
    private void tooSlow() {
        if (finished.get() || !closing.compareAndSet(false, true)) {
            return;
        }
        int queued = runtime.limits().sendQueue();
        LOG.log(System.Logger.Level.INFO, "A client of " + path() + " let " + queued + " messages wait, so it was closed with"
            + " 1013. Raise marlin.sockets.send-queue if it's only slow at times.");
        closedWith = new CloseReason(CloseReason.TOO_SLOW, "Too slow to read");
        closingSince = System.nanoTime();
        forceClose(CloseReason.TOO_SLOW, "Too slow to read");
    }

    /**
     * Closes past the queue: the writer may be stuck on a client that doesn't read, so the close
     * frame is sent from another thread, and the connection is dropped if that can't finish.
     */
    private void forceClose(int code, String reason) {
        outbox.clear();
        Thread.ofVirtual().name("marlin-socket-close " + path()).start(() -> {
            Thread send = Thread.ofVirtual().start(() -> {
                try {
                    ws.close(code, reason);
                } catch (RuntimeException ignored) {
                    // Already gone.
                } finally {
                    closeSent.countDown();
                }
            });
            try {
                if (!send.join(java.time.Duration.ofSeconds(1))) {
                    drop(closedWith);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /**
     * Waits until the close frame has been written, or the connection has ended, so a shutdown
     * doesn't stop the server before clients are told why.
     *
     * @return whether it happened within {@code nanos}
     */
    boolean awaitCloseSent(long nanos) {
        try {
            return closeSent.await(Math.max(0, nanos), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Ends the connection without a close handshake, such as for a client that's gone. */
    private void drop(CloseReason reason) {
        if (closedWith == null) {
            closedWith = reason;
        }
        if (ws instanceof ServerConnection server) {
            try {
                server.close(true);
            } catch (RuntimeException ignored) {
                // Already closed.
            }
        }
        finish(reason);
    }

    /** Once: leaves the rooms, stops the writer and runs {@code @OnClose}. */
    private void finish(CloseReason fromClient) {
        if (!finished.compareAndSet(false, true)) {
            return;
        }
        closeSent.countDown();
        CloseReason reason = closedWith != null ? closedWith : fromClient;
        runtime.sockets().closed(this);
        outbox.clear();
        Thread w = writer;
        if (w != null && w != Thread.currentThread()) {
            w.interrupt();
        }
        SocketEndpoint.CloseHandler onClose = endpoint.closeHandler();
        if (onClose != null) {
            try {
                run(() -> onClose.handle(this, reason));
            } catch (Exception e) {
                LOG.log(System.Logger.Level.ERROR, endpoint.source() + "'s @OnClose failed", e);
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    /** {@code {"type": type, "data": data}}, with the data written as a response body is. */
    static String envelope(String type, Object data) {
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("A message needs a type, such as send(\"said\", data).");
        }
        return "{\"type\":" + Json.write(type) + ",\"data\":" + (data == null ? "null" : Json.writeOutgoing(data)) + "}";
    }

    /** When the caller's token expires, from its {@code exp} claim, in {@link System#nanoTime()} terms. */
    private static long expiry(Principal caller) {
        Object exp = caller == null ? null : caller.claims().get("exp");
        Instant at = switch (exp) {
            case Number seconds -> Instant.ofEpochSecond(seconds.longValue());
            case Instant instant -> instant;
            case null, default -> null;
        };
        long now = System.nanoTime();
        if (at == null) {
            return now + Long.MAX_VALUE / 2;
        }
        long left = java.time.Duration.between(Instant.now(), at).toNanos();
        return now + Math.min(left, Long.MAX_VALUE / 2);
    }

    private static Map<String, List<String>> parse(String raw) {
        Map<String, List<String>> values = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return values;
        }
        for (String pair : raw.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String name = decode(eq < 0 ? pair : pair.substring(0, eq));
            String value = eq < 0 ? "" : decode(pair.substring(eq + 1));
            values.computeIfAbsent(name, n -> new ArrayList<>()).add(value);
        }
        return values;
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return s;
        }
    }
}
