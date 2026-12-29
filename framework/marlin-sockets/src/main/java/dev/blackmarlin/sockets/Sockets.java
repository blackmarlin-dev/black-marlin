package dev.blackmarlin.sockets;

import dev.blackmarlin.core.inject.Container;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.spi.Broadcast;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sends to connections in rooms, wherever they're connected. Sends travel between instances on
 * the app's {@link Broadcast}: within this process by default, or through Redis with marlin-redis.
 * Delivery is best effort, so work that must happen goes through the queue or Kafka, and a
 * socket only says that something changed.
 *
 * <pre>{@code
 * sockets.to("room:lobby").send("said", new Said("ada", "hello"));
 * sockets.user("ada").send("notice", new Notice("Your export is ready"));
 * }</pre>
 */
public final class Sockets implements Broadcast.Subscriber {

    static final String CHANNEL = "marlin.sockets";
    /** Each signed-in connection is in its caller's room, so {@link #user(String)} reaches them. */
    static final String USER_ROOM = "marlin:user:";

    /**
     * One account in a room of a {@link Presence} socket.
     *
     * @param subject     the account, {@code Principal.subject()}
     * @param status      its status, such as {@code online}
     * @param since       when its first connection joined the room
     * @param connections how many of its connections are in the room, on every instance
     */
    public record Member(String subject, String status, java.time.Instant since, int connections) {
    }

    /** One send, as it travels between instances. */
    record Delivery(List<String> rooms, boolean everyone, String except, String text) {
    }

    private final Map<String, Connection> open = new ConcurrentHashMap<>();
    private final Map<String, Set<Connection>> rooms = new ConcurrentHashMap<>();
    private final PresenceRooms presence = new PresenceRooms(this);
    private volatile Broadcast broadcast;

    Sockets() {
    }

    /** The app's sockets, created on first use. */
    public static Sockets of(Container container) {
        synchronized (container) {
            return container.find(Sockets.class).orElseGet(() -> {
                Sockets sockets = new Sockets();
                container.register(Sockets.class, sockets);
                return sockets;
            });
        }
    }

    /** The connections in any of these rooms. */
    public Room to(String... rooms) {
        return to(List.of(rooms));
    }

    /** The connections in any of these rooms. */
    public Room to(Collection<String> rooms) {
        return new Room(Set.copyOf(rooms), false, null);
    }

    /** Every connection of one caller, by their subject, on every device and instance. */
    public Room user(String subject) {
        return to(USER_ROOM + Objects.requireNonNull(subject));
    }

    /**
     * Every connection of each of these callers, by subject: one send for a whole group, such as a
     * chat conversation's members, instead of one per member.
     */
    public Room users(Collection<String> subjects) {
        Set<String> rooms = new java.util.LinkedHashSet<>();
        for (String subject : subjects) {
            rooms.add(USER_ROOM + Objects.requireNonNull(subject));
        }
        return new Room(Set.copyOf(rooms), false, null);
    }

    /** Every open connection, on every socket. */
    public Room everyone() {
        return new Room(Set.of(), true, null);
    }

    /** How many connections are open on this instance. */
    public int count() {
        return open.size();
    }

    /**
     * The members of a room on a {@link Presence} socket, on every instance, earliest first. A
     * member who left within the grace period is still listed. It can be a ping interval behind
     * when an instance has just crashed.
     */
    public List<Member> members(String room) {
        return presence.members(room);
    }

    /** Whether the account has a connection to a {@link Presence} socket, on any instance. */
    public boolean online(String subject) {
        return presence.online(subject);
    }

    /** The account's status on the {@link Presence} sockets, or empty when it isn't online. */
    public java.util.Optional<String> status(String subject) {
        return presence.status(subject);
    }

    /**
     * Runs {@code listener} with the account's subject when its last connection to a {@link
     * Presence} socket closes and it doesn't come back within the grace period, such as to save
     * when it was last seen. It runs on the instance the account was last connected to, on a
     * background thread, and should return quickly. Best effort: an instance that crashes runs
     * nothing.
     */
    public void onOffline(java.util.function.Consumer<String> listener) {
        presence.onOffline(Objects.requireNonNull(listener));
    }

    /** Where a send goes: rooms, or everyone, less one connection. */
    public final class Room {

        private final Set<String> names;
        private final boolean everyone;
        private final String except;

        private Room(Set<String> names, boolean everyone, String except) {
            this.names = names;
            this.everyone = everyone;
            this.except = except;
        }

        /** The same rooms, without {@code session}, such as the sender of a chat message. */
        public Room except(SocketSession session) {
            return new Room(names, everyone, session.id());
        }

        /** Sends {@code {"type": type, "data": data}} to each connection once, even if it's in several of the rooms. */
        public void send(String type, Object data) {
            publish(new Delivery(List.copyOf(names), everyone, except, Connection.envelope(type, data)));
        }

        /** Sends a text message as it is. */
        public void sendText(String text) {
            publish(new Delivery(List.copyOf(names), everyone, except, Objects.requireNonNull(text)));
        }
    }

    @Override
    public void connect(Broadcast broadcast) {
        this.broadcast = broadcast;
        broadcast.subscribe(CHANNEL, message -> deliver(Json.read(message, Delivery.class)));
        presence.connect(broadcast);
    }

    PresenceRooms presence() {
        return presence;
    }

    private void publish(Delivery delivery) {
        Broadcast b = broadcast;
        if (b == null) {
            deliver(delivery);
        } else {
            b.publish(CHANNEL, Json.write(delivery));
        }
    }

    /** Hands a send to this instance's connections. */
    private void deliver(Delivery delivery) {
        Collection<Connection> targets;
        if (delivery.everyone()) {
            targets = open.values();
        } else {
            Set<Connection> found = new LinkedHashSet<>();
            for (String room : delivery.rooms()) {
                found.addAll(rooms.getOrDefault(room, Set.of()));
            }
            targets = found;
        }
        for (Connection connection : targets) {
            if (!connection.id().equals(delivery.except())) {
                connection.queueText(delivery.text());
            }
        }
    }

    void opened(Connection connection) {
        open.put(connection.id(), connection);
    }

    void closed(Connection connection) {
        open.remove(connection.id());
        for (String room : new HashSet<>(connection.joined())) {
            left(connection, room);
        }
        if (connection.tracked()) {
            presence.closed(connection);
        }
    }

    void joined(Connection connection, String room) {
        rooms.computeIfAbsent(room, r -> ConcurrentHashMap.newKeySet()).add(connection);
        if (connection.tracked() && !room.startsWith(USER_ROOM)) {
            presence.joined(connection, room);
        }
    }

    void left(Connection connection, String room) {
        rooms.computeIfPresent(room, (r, members) -> {
            members.remove(connection);
            return members.isEmpty() ? null : members;
        });
        if (connection.tracked() && !room.startsWith(USER_ROOM)) {
            presence.left(connection, room);
        }
    }

    /** The members of each room on this instance, for the Dev UI. */
    Map<String, Integer> roomSizes() {
        Map<String, Integer> sizes = new java.util.TreeMap<>();
        rooms.forEach((room, members) -> sizes.put(room, members.size()));
        return sizes;
    }

    /** This instance's open connections. */
    Collection<Connection> connections() {
        return List.copyOf(open.values());
    }
}
