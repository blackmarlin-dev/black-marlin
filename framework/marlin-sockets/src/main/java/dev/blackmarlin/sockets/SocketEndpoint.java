package dev.blackmarlin.sockets;

import dev.blackmarlin.core.http.Guard;
import dev.blackmarlin.core.http.Middleware;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One {@link Socket} class as the generated wiring describes it: its path, the access check and
 * guards run when a client connects, and its message methods. Built once while the app is wired:
 *
 * <pre>{@code
 * SocketEndpoints.of(container).add(SocketEndpoint.at("/chat", "shop.ChatSocket")
 *     .access(app.access(AccessRule.authenticated()))
 *     .requireQuery("room")
 *     .onOpen(session -> chatSocket.joined(session, session.query("room").orElseThrow()))
 *     .onMessage("say", shop.Say.class, null, (session, data) -> chatSocket.say(session, data),
 *         "shop.ChatSocket#say"));
 * }</pre>
 */
public final class SocketEndpoint {

    /** Runs when a connection opens. */
    @FunctionalInterface
    public interface OpenHandler {
        void handle(SocketSession session) throws Exception;
    }

    /** Takes one message type's data. */
    @FunctionalInterface
    public interface MessageHandler<T> {
        void handle(SocketSession session, T data) throws Exception;
    }

    /** Runs when a connection has closed. */
    @FunctionalInterface
    public interface CloseHandler {
        void handle(SocketSession session, CloseReason reason) throws Exception;
    }

    /** Takes raw text messages. */
    @FunctionalInterface
    public interface TextHandler {
        void handle(SocketSession session, String text) throws Exception;
    }

    /** Takes binary messages. */
    @FunctionalInterface
    public interface BinaryHandler {
        void handle(SocketSession session, byte[] bytes) throws Exception;
    }

    /**
     * One message type: the class its data is read into (null when the method takes none), the
     * method's own access check (null when the socket's applies), and where it is.
     */
    public record Message<T>(String type, Class<T> dataType, Middleware access, MessageHandler<T> handler, String source) {
    }

    private final String path;
    private final String source;
    private Middleware access;
    private String accessSummary = "public";
    private final List<Guard> guards = new ArrayList<>();
    private final List<String> requiredQuery = new ArrayList<>();
    private final List<String> requiredHeaders = new ArrayList<>();
    private OpenHandler onOpen;
    private final Map<String, Message<?>> messages = new LinkedHashMap<>();
    private CloseHandler onClose;
    private TextHandler onText;
    private BinaryHandler onBinary;
    private List<String> statuses;
    private final List<String> sends = new ArrayList<>();

    private SocketEndpoint(String path, String source) {
        this.path = Objects.requireNonNull(path);
        this.source = Objects.requireNonNull(source);
    }

    /** A socket at {@code path}, served by the class named {@code source}. */
    public static SocketEndpoint at(String path, String source) {
        return new SocketEndpoint(path, source);
    }

    /** The check run when a client connects; null for {@code @Public}. */
    public SocketEndpoint access(Middleware access) {
        this.access = access;
        return this;
    }

    /** Who may connect, in words, such as {@code authenticated}: the wiring's comment, for the Dev UI. */
    public SocketEndpoint accessSummary(String summary) {
        this.accessSummary = Objects.requireNonNull(summary);
        return this;
    }

    /** Guards run when a client connects, after the access check, in order. */
    public SocketEndpoint guards(List<Guard> guards) {
        this.guards.addAll(guards);
        return this;
    }

    /** Query parameters {@code @OnOpen} requires: a connection without one is refused with 400. */
    public SocketEndpoint requireQuery(String... names) {
        requiredQuery.addAll(List.of(names));
        return this;
    }

    /** Headers {@code @OnOpen} requires: a connection without one is refused with 400. */
    public SocketEndpoint requireHeader(String... names) {
        requiredHeaders.addAll(List.of(names));
        return this;
    }

    public SocketEndpoint onOpen(OpenHandler handler) {
        this.onOpen = handler;
        return this;
    }

    /**
     * Adds a message type.
     *
     * @param dataType the class the data is read into, or null when the method takes no data
     * @param access   the method's own access check, or null when the socket's applies
     */
    public <T> SocketEndpoint onMessage(String type, Class<T> dataType, Middleware access, MessageHandler<T> handler,
                                        String source) {
        if (messages.putIfAbsent(type, new Message<>(type, dataType, access, handler, source)) != null) {
            throw new IllegalStateException(this.source + " takes message type " + type + " twice: in "
                + messages.get(type).source() + " and " + source + ". Keep one @OnMessage(\"" + type + "\").");
        }
        return this;
    }

    public SocketEndpoint onClose(CloseHandler handler) {
        this.onClose = handler;
        return this;
    }

    public SocketEndpoint onText(TextHandler handler) {
        this.onText = handler;
        return this;
    }

    public SocketEndpoint onBinary(BinaryHandler handler) {
        this.onBinary = handler;
        return this;
    }

    /**
     * Tracks who is in this socket's rooms ({@link Presence}).
     *
     * @param statuses the statuses a member may have, the first being where they start; none
     *                 allows any status of up to 32 characters, starting at {@code online}
     */
    public SocketEndpoint presence(String... statuses) {
        this.statuses = List.of(statuses);
        return this;
    }

    /** The message types this socket sends ({@link Sends}), for the Dev UI. */
    public SocketEndpoint sends(String... types) {
        sends.addAll(List.of(types));
        return this;
    }

    public String path() {
        return path;
    }

    public String source() {
        return source;
    }

    public Middleware access() {
        return access;
    }

    public String accessSummary() {
        return accessSummary;
    }

    public List<Guard> guards() {
        return List.copyOf(guards);
    }

    public List<String> requiredQuery() {
        return List.copyOf(requiredQuery);
    }

    public List<String> requiredHeaders() {
        return List.copyOf(requiredHeaders);
    }

    OpenHandler openHandler() {
        return onOpen;
    }

    /** The message type's method, or null when no method takes it. */
    Message<?> message(String type) {
        return messages.get(type);
    }

    /** The message types, in the order the class declares them. */
    public List<String> messageTypes() {
        return List.copyOf(messages.keySet());
    }

    /** Whether this socket tracks presence. */
    public boolean presence() {
        return statuses != null;
    }

    /** The statuses a member may have; empty for any. */
    public List<String> statuses() {
        return statuses == null ? List.of() : statuses;
    }

    /** The status a new member starts with. */
    String defaultStatus() {
        return statuses == null || statuses.isEmpty() ? "online" : statuses.getFirst();
    }

    /** The message types this socket sends, as {@link Sends} declares them. */
    public List<String> sends() {
        return List.copyOf(sends);
    }

    CloseHandler closeHandler() {
        return onClose;
    }

    TextHandler textHandler() {
        return onText;
    }

    BinaryHandler binaryHandler() {
        return onBinary;
    }
}
