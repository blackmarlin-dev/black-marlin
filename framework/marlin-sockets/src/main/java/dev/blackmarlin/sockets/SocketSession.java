package dev.blackmarlin.sockets;

import dev.blackmarlin.core.access.Principal;
import java.util.Optional;
import java.util.Set;

/**
 * One open connection to a {@link Socket}. Sends are queued and written in order by the
 * connection's own thread, so they never wait for a slow client; a client that falls too far
 * behind is closed with 1013. Safe to use from any thread.
 */
public interface SocketSession {

    /** An id for this connection, unique across the app's instances. */
    String id();

    /** The path the client connected to, such as {@code /chat}. */
    String path();

    /** A query parameter of the request that opened the connection, such as {@code ?room=}. */
    Optional<String> query(String name);

    /** A header of the request that opened the connection. */
    Optional<String> header(String name);

    /** Who connected, or empty for nobody on a {@code @Public} socket. */
    Optional<Principal> caller();

    /**
     * Who connected, on a socket that needs a signed-in caller.
     *
     * @throws IllegalStateException on a {@code @Public} socket whose caller didn't sign in
     */
    Principal user();

    /** Sends {@code {"type": type, "data": data}}, with {@code data} written as JSON. */
    void send(String type, Object data);

    /** Sends a text message as it is, for sockets with a protocol of their own. */
    void sendText(String text);

    /** Sends a binary message. */
    void sendBinary(byte[] bytes);

    /**
     * Joins a room, so {@code sockets.to(room)} reaches this connection from any instance. The
     * connection leaves its rooms when it closes.
     */
    void join(String room);

    /** Leaves a room. */
    void leave(String room);

    /** The rooms this connection is in. */
    Set<String> rooms();

    /**
     * Sets the caller's status on a {@link Presence} socket, such as {@code busy}. It's the
     * account's status, on every connection, and the room members are told.
     *
     * @throws IllegalStateException    on a socket without {@code @Presence}, or with nobody signed in
     * @throws IllegalArgumentException for a status the socket's {@code @Presence(statuses)} doesn't list
     */
    void status(String status);

    /** A value kept with this connection, or null. */
    <T> T attribute(String name);

    /** Keeps a value with this connection, such as what the client is looking at; null removes it. */
    void attribute(String name, Object value);

    /** Whether the connection is still open. */
    boolean open();

    /** Closes the connection normally (1000). */
    void close();

    /**
     * Closes the connection.
     *
     * @param code   1000 to 4999, such as 4000 and up for the app's own reasons
     * @param reason a short reason, up to 123 bytes of UTF-8
     */
    void close(int code, String reason);
}
