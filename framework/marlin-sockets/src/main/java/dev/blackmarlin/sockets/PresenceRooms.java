package dev.blackmarlin.sockets;

import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.spi.Broadcast;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Who is in each room of the {@link Presence} sockets, across instances (ADR 0096).
 *
 * <p>Each instance knows its own connections, and tells the others on the {@link Broadcast}
 * channel {@value #CHANNEL}: a change as it happens, for the rooms and accounts it touched, and
 * everything it has once per ping interval. Each instance merges what it has heard into one view,
 * and tells its own connections how that view changed. An instance that stops telling (it
 * crashed) is forgotten after two ping intervals and a second, and its members leave.
 *
 * <p>Everything here runs under this object's lock. Sends to connections only queue, so the lock
 * is never held while writing to a client.
 */
final class PresenceRooms {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.sockets");
    static final String CHANNEL = "marlin.sockets.presence";

    /** One account in one room on one instance: since when (epoch millis), with how many connections. */
    private record Entry(long since, int connections) {
    }

    /** An account's status and when it was set (epoch millis); the latest wins. */
    private record Status(String status, long at) {
    }

    /** What another instance has told us. */
    private static final class View {
        final Map<String, Map<String, Entry>> rooms = new HashMap<>();
        final Map<String, Status> statuses = new HashMap<>();
        long expiresAt;
    }

    private final String instance = UUID.randomUUID().toString();
    private final Sockets sockets;
    private volatile Broadcast broadcast;
    private long graceNanos = TimeUnit.SECONDS.toNanos(5);
    private long pingNanos = TimeUnit.SECONDS.toNanos(30);
    private long nextHeartbeat;

    // This instance's connections.
    private final Map<String, Map<String, Set<Connection>>> local = new HashMap<>();
    private final Map<String, Map<String, Long>> localSince = new HashMap<>();
    private final Map<String, Set<Connection>> accounts = new HashMap<>();
    private final Map<String, Status> localStatus = new HashMap<>();

    // The other instances.
    private final Map<String, View> remote = new HashMap<>();

    // What this instance's connections have been told, members in their grace period included.
    private final Map<String, Map<String, Sockets.Member>> told = new HashMap<>();
    private final Map<String, String> toldStatus = new HashMap<>();
    private final Map<List<String>, Long> leaving = new HashMap<>();
    private final Set<String> online = new HashSet<>();
    private final Map<String, Long> goingOffline = new HashMap<>();
    /** Accounts whose last connection closed on this instance, so this one says they went offline. */
    private final Set<String> lastHere = new HashSet<>();
    private final List<Consumer<String>> offline = new CopyOnWriteArrayList<>();
    private final java.util.Queue<String> outgoing = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.Queue<String> wentOffline = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.concurrent.atomic.AtomicBoolean flushing = new java.util.concurrent.atomic.AtomicBoolean();

    PresenceRooms(Sockets sockets) {
        this.sockets = sockets;
    }

    synchronized void configure(java.time.Duration grace, java.time.Duration ping) {
        this.graceNanos = grace.toNanos();
        this.pingNanos = ping.toNanos();
    }

    void connect(Broadcast broadcast) {
        this.broadcast = broadcast;
        broadcast.subscribe(CHANNEL, new Broadcast.Listener() {
            @Override
            public void onMessage(String message) {
                receive(message);
            }

            @Override
            public void onGap() {
                // We may have missed changes: ask every instance for all it has.
                publish(Map.of("kind", "sync", "instance", instance));
                flush();
            }
        });
        publish(Map.of("kind", "sync", "instance", instance));
        flush();
    }

    void onOffline(Consumer<String> listener) {
        offline.add(listener);
    }

    // ------------------------------------------------------------------ this instance's connections

    /** A signed-in connection to a presence socket opened. */
    void opened(Connection connection) {
        openedLocked(connection);
        flush();
    }

    private synchronized void openedLocked(Connection connection) {
        String subject = connection.user().subject();
        accounts.computeIfAbsent(subject, s -> new HashSet<>()).add(connection);
        lastHere.remove(subject);
        if (!localStatus.containsKey(subject)) {
            // A new device takes the status the account already has, so opening a tab doesn't undo "busy".
            Status current = merged(subject);
            localStatus.put(subject, current != null ? current
                : new Status(connection.endpoint().defaultStatus(), System.currentTimeMillis()));
            publishStatuses(Set.of(subject), Set.of());
        }
        statusesChanged(Set.of(subject));
    }

    /** A connection to a presence socket closed, after it left its rooms. */
    void closed(Connection connection) {
        closedLocked(connection);
        flush();
    }

    private synchronized void closedLocked(Connection connection) {
        String subject = connection.user().subject();
        Set<Connection> open = accounts.get(subject);
        if (open == null || !open.remove(connection) || !open.isEmpty()) {
            return;
        }
        accounts.remove(subject);
        localStatus.remove(subject);
        lastHere.add(subject);
        publishStatuses(Set.of(), Set.of(subject));
        statusesChanged(Set.of(subject));
    }

    void joined(Connection connection, String room) {
        joinedLocked(connection, room);
        flush();
    }

    private synchronized void joinedLocked(Connection connection, String room) {
        String subject = connection.user().subject();
        Set<Connection> here = local.computeIfAbsent(room, r -> new HashMap<>()).computeIfAbsent(subject, s -> new HashSet<>());
        if (here.isEmpty()) {
            localSince.computeIfAbsent(room, r -> new HashMap<>()).put(subject, System.currentTimeMillis());
        }
        here.add(connection);
        publishRoom(room);
        roomChanged(room, connection);
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("room", room);
        state.put("members", members(room).stream().map(PresenceRooms::shown).toList());
        connection.send("presence.state", state);
    }

    void left(Connection connection, String room) {
        leftLocked(connection, room);
        flush();
    }

    private synchronized void leftLocked(Connection connection, String room) {
        String subject = connection.user().subject();
        Map<String, Set<Connection>> members = local.get(room);
        if (members == null) {
            return;
        }
        Set<Connection> here = members.get(subject);
        if (here == null || !here.remove(connection)) {
            return;
        }
        if (here.isEmpty()) {
            members.remove(subject);
            localSince.get(room).remove(subject);
            if (members.isEmpty()) {
                local.remove(room);
                localSince.remove(room);
            }
        }
        publishRoom(room);
        roomChanged(room, null);
    }

    /** Sets the account's status, from {@code session.status(...)} or a {@code presence.status} message. */
    void status(Connection connection, String status) {
        statusLocked(connection, status);
        flush();
    }

    private synchronized void statusLocked(Connection connection, String status) {
        String subject = connection.user().subject();
        Status before = localStatus.get(subject);
        long at = Math.max(System.currentTimeMillis(), before == null ? 0 : before.at() + 1);
        localStatus.put(subject, new Status(status, at));
        publishStatuses(Set.of(subject), Set.of());
        statusesChanged(Set.of(subject));
    }

    // ------------------------------------------------------------------ reading

    synchronized List<Sockets.Member> members(String room) {
        Map<String, Sockets.Member> members = told.get(room);
        if (members == null) {
            return List.of();
        }
        return members.values().stream().sorted(Comparator.comparing(Sockets.Member::since)
            .thenComparing(Sockets.Member::subject)).toList();
    }

    synchronized boolean online(String subject) {
        return online.contains(subject);
    }

    synchronized Optional<String> status(String subject) {
        return online.contains(subject) ? Optional.ofNullable(toldStatus.get(subject)) : Optional.empty();
    }

    /** Every room with members, for the Dev UI. */
    synchronized Map<String, List<Sockets.Member>> rooms() {
        Map<String, List<Sockets.Member>> all = new LinkedHashMap<>();
        told.keySet().stream().sorted().forEach(room -> all.put(room, members(room)));
        return all;
    }

    // ------------------------------------------------------------------ time

    /** Every second: the heartbeat, forgetting silent instances, and ending grace periods. */
    void tick(long now) {
        tickLocked(now);
        flush();
    }

    private synchronized void tickLocked(long now) {
        if (now - nextHeartbeat >= 0) {
            nextHeartbeat = now + pingNanos;
            publish(snapshot());
        }
        List<String> silent = remote.entrySet().stream().filter(e -> now - e.getValue().expiresAt >= 0)
            .map(Map.Entry::getKey).toList();
        for (String gone : silent) {
            LOG.log(System.Logger.Level.INFO, "Another instance stopped sending presence, so its members left. It"
                + " crashed, or can't reach the broadcast (Redis).");
            forget(gone);
        }
        for (List<String> key : List.copyOf(leaving.keySet())) {
            if (now - leaving.get(key) >= 0) {
                leaving.remove(key);
                leave(key.get(0), key.get(1));
            }
        }
        for (String subject : List.copyOf(goingOffline.keySet())) {
            if (now - goingOffline.get(subject) >= 0) {
                goingOffline.remove(subject);
                wentOffline(subject);
            }
        }
    }

    /** As the app shuts down: the others drop this instance's members at once. */
    void shutdown() {
        publish(Map.of("kind", "bye", "instance", instance));
        flush();
    }

    // ------------------------------------------------------------------ what others say

    private void receive(String message) {
        receiveLocked(message);
        flush();
    }

    private synchronized void receiveLocked(String message) {
        Map<?, ?> m;
        try {
            m = (Map<?, ?>) Json.parse(message);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "A presence message on " + CHANNEL + " isn't Marlin's, so it was"
                + " ignored. Keep that channel for marlin-sockets.");
            return;
        }
        String from = String.valueOf(m.get("instance"));
        if (instance.equals(from)) {
            return;
        }
        switch (String.valueOf(m.get("kind"))) {
            case "sync" -> publish(snapshot());
            case "bye" -> forget(from);
            case "snapshot" -> {
                View view = remote.computeIfAbsent(from, f -> new View());
                Set<String> rooms = new HashSet<>(view.rooms.keySet());
                Set<String> subjects = new HashSet<>(view.statuses.keySet());
                view.rooms.clear();
                view.statuses.clear();
                read(m, view, rooms, subjects);
                view.expiresAt = System.nanoTime() + 2 * pingNanos + TimeUnit.SECONDS.toNanos(1);
                rooms.forEach(room -> roomChanged(room, null));
                statusesChanged(subjects);
            }
            case "update" -> {
                View view = remote.get(from);
                if (view == null) {
                    // An instance we haven't heard from: this is only part of what it has.
                    view = new View();
                    remote.put(from, view);
                    publish(Map.of("kind", "sync", "instance", instance));
                }
                Set<String> rooms = new HashSet<>();
                Set<String> subjects = new HashSet<>();
                read(m, view, rooms, subjects);
                if (m.get("gone") instanceof List<?> gone) {
                    for (Object subject : gone) {
                        view.statuses.remove(String.valueOf(subject));
                        subjects.add(String.valueOf(subject));
                    }
                }
                view.expiresAt = System.nanoTime() + 2 * pingNanos + TimeUnit.SECONDS.toNanos(1);
                rooms.forEach(room -> roomChanged(room, null));
                statusesChanged(subjects);
            }
            default -> {
                // A newer Marlin's message: ignore what we don't know.
            }
        }
    }

    /** Puts a message's rooms (each replacing what the view had) and statuses into {@code view}. */
    private static void read(Map<?, ?> m, View view, Set<String> rooms, Set<String> subjects) {
        if (m.get("rooms") instanceof Map<?, ?> sent) {
            sent.forEach((room, members) -> {
                Map<String, Entry> entries = new HashMap<>();
                if (members instanceof Map<?, ?> each) {
                    each.forEach((subject, e) -> {
                        if (e instanceof Map<?, ?> entry) {
                            entries.put(String.valueOf(subject), new Entry(number(entry.get("since")),
                                (int) number(entry.get("connections"))));
                        }
                    });
                }
                if (entries.isEmpty()) {
                    view.rooms.remove(String.valueOf(room));
                } else {
                    view.rooms.put(String.valueOf(room), entries);
                }
                rooms.add(String.valueOf(room));
            });
        }
        if (m.get("statuses") instanceof Map<?, ?> sent) {
            sent.forEach((subject, s) -> {
                if (s instanceof Map<?, ?> status && status.get("status") instanceof String value) {
                    view.statuses.put(String.valueOf(subject), new Status(value, number(status.get("at"))));
                    subjects.add(String.valueOf(subject));
                }
            });
        }
    }

    private static long number(Object value) {
        return value instanceof Number n ? n.longValue() : 0;
    }

    private void forget(String other) {
        View view = remote.remove(other);
        if (view == null) {
            return;
        }
        view.rooms.keySet().forEach(room -> roomChanged(room, null));
        statusesChanged(view.statuses.keySet());
    }

    // ------------------------------------------------------------------ what we tell

    private void publishRoom(String room) {
        Map<String, Object> rooms = new HashMap<>();
        rooms.put(room, entries(room));
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("kind", "update");
        update.put("instance", instance);
        update.put("rooms", rooms);
        publish(update);
    }

    private void publishStatuses(Set<String> set, Set<String> gone) {
        Map<String, Object> statuses = new HashMap<>();
        for (String subject : set) {
            Status status = localStatus.get(subject);
            statuses.put(subject, Map.of("status", status.status(), "at", status.at()));
        }
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("kind", "update");
        update.put("instance", instance);
        update.put("statuses", statuses);
        update.put("gone", List.copyOf(gone));
        publish(update);
    }

    private Map<String, Object> snapshot() {
        Map<String, Object> rooms = new HashMap<>();
        local.keySet().forEach(room -> rooms.put(room, entries(room)));
        Map<String, Object> statuses = new HashMap<>();
        localStatus.forEach((subject, s) -> statuses.put(subject, Map.of("status", s.status(), "at", s.at())));
        Map<String, Object> all = new LinkedHashMap<>();
        all.put("kind", "snapshot");
        all.put("instance", instance);
        all.put("rooms", rooms);
        all.put("statuses", statuses);
        return all;
    }

    private Map<String, Object> entries(String room) {
        Map<String, Object> entries = new HashMap<>();
        local.getOrDefault(room, Map.of()).forEach((subject, connections) -> entries.put(subject,
            Map.of("since", localSince.get(room).get(subject), "connections", connections.size())));
        return entries;
    }

    /** Queues a message for the other instances; {@link #flush()} sends it once the lock is free. */
    private void publish(Map<String, Object> message) {
        if (broadcast != null) {
            outgoing.add(Json.write(message));
        }
    }

    /**
     * Sends what's queued, in order, and runs the offline listeners, outside the lock: a local
     * broadcast calls the other side's listeners right away, so publishing under the lock could
     * deadlock two apps in one process. One thread drains at a time; the others leave their
     * messages for it.
     */
    private void flush() {
        while ((!outgoing.isEmpty() || !wentOffline.isEmpty()) && flushing.compareAndSet(false, true)) {
            try {
                String message;
                while ((message = outgoing.poll()) != null) {
                    try {
                        broadcast.publish(CHANNEL, message);
                    } catch (RuntimeException e) {
                        LOG.log(System.Logger.Level.WARNING, "Couldn't send presence to the other instances; they catch"
                            + " up from the next heartbeat", e);
                    }
                }
                String subject;
                while ((subject = wentOffline.poll()) != null) {
                    for (Consumer<String> listener : offline) {
                        try {
                            listener.accept(subject);
                        } catch (RuntimeException e) {
                            LOG.log(System.Logger.Level.ERROR, "A sockets.onOffline listener failed for " + subject, e);
                        }
                    }
                }
            } finally {
                flushing.set(false);
            }
        }
    }

    // ------------------------------------------------------------------ changes

    /** The room's members across instances, as they are now. */
    private Map<String, Sockets.Member> current(String room) {
        Map<String, long[]> found = new LinkedHashMap<>();
        local.getOrDefault(room, Map.of()).forEach((subject, connections) -> add(found, subject,
            localSince.get(room).get(subject), connections.size()));
        for (View view : remote.values()) {
            view.rooms.getOrDefault(room, Map.of()).forEach((subject, e) -> add(found, subject, e.since(), e.connections()));
        }
        Map<String, Sockets.Member> members = new LinkedHashMap<>();
        found.forEach((subject, sc) -> {
            Status status = merged(subject);
            members.put(subject, new Sockets.Member(subject, status == null ? "online" : status.status(),
                Instant.ofEpochMilli(sc[0]), (int) sc[1]));
        });
        return members;
    }

    private static void add(Map<String, long[]> found, String subject, long since, int connections) {
        long[] sc = found.computeIfAbsent(subject, s -> new long[] {Long.MAX_VALUE, 0});
        sc[0] = Math.min(sc[0], since);
        sc[1] += connections;
    }

    /** The account's latest status on any instance, or null when it has no connection. */
    private Status merged(String subject) {
        Status latest = localStatus.get(subject);
        for (View view : remote.values()) {
            Status s = view.statuses.get(subject);
            if (s != null && (latest == null || s.at() > latest.at())) {
                latest = s;
            }
        }
        return latest;
    }

    /**
     * Compares the room with what its connections were told, and tells them the difference.
     *
     * @param joiner the connection that just joined, which gets {@code presence.state} instead of {@code joined}
     */
    private void roomChanged(String room, Connection joiner) {
        Map<String, Sockets.Member> now = current(room);
        Map<String, Sockets.Member> before = told.computeIfAbsent(room, r -> new LinkedHashMap<>());
        for (Sockets.Member member : now.values()) {
            List<String> key = List.of(room, member.subject());
            boolean back = leaving.remove(key) != null;
            if (before.put(member.subject(), member) == null && !back) {
                tell(room, "presence.joined", shown(member, room), joiner);
            }
        }
        for (String subject : List.copyOf(before.keySet())) {
            List<String> key = List.of(room, subject);
            if (!now.containsKey(subject) && !leaving.containsKey(key)) {
                if (graceNanos <= 0) {
                    leave(room, subject);
                } else {
                    leaving.put(key, System.nanoTime() + graceNanos);
                }
            }
        }
        if (before.isEmpty()) {
            told.remove(room);
        }
    }

    /** The grace period is over and the member hasn't come back. */
    private void leave(String room, String subject) {
        Map<String, Sockets.Member> before = told.get(room);
        if (before == null || current(room).containsKey(subject) || before.remove(subject) == null) {
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("room", room);
        data.put("subject", subject);
        tell(room, "presence.left", data, null);
        if (before.isEmpty()) {
            told.remove(room);
        }
    }

    /** Statuses and who's online, for these accounts. */
    private void statusesChanged(Set<String> subjects) {
        for (String subject : subjects) {
            Status status = merged(subject);
            if (status == null) {
                if (online.contains(subject) && !goingOffline.containsKey(subject)) {
                    if (graceNanos <= 0) {
                        wentOffline(subject);
                    } else {
                        goingOffline.put(subject, System.nanoTime() + graceNanos);
                    }
                }
                continue;
            }
            goingOffline.remove(subject);
            online.add(subject);
            // Another device set a newer status: this instance's connections of the account take it.
            Status mine = localStatus.get(subject);
            if (mine != null && status.at() > mine.at()) {
                localStatus.put(subject, status);
            }
            String was = toldStatus.put(subject, status.status());
            if (was != null && !was.equals(status.status())) {
                for (Map.Entry<String, Map<String, Sockets.Member>> room : told.entrySet()) {
                    Sockets.Member member = room.getValue().get(subject);
                    if (member != null) {
                        room.getValue().put(subject, new Sockets.Member(subject, status.status(), member.since(),
                            member.connections()));
                        Map<String, Object> data = new LinkedHashMap<>();
                        data.put("room", room.getKey());
                        data.put("subject", subject);
                        data.put("status", status.status());
                        tell(room.getKey(), "presence.status", data, null);
                    }
                }
            }
        }
    }

    private void wentOffline(String subject) {
        if (merged(subject) != null || !online.remove(subject)) {
            return;
        }
        toldStatus.remove(subject);
        if (lastHere.remove(subject)) {
            wentOffline.add(subject);
        }
    }

    /** Sends to this instance's presence connections in the room. */
    private void tell(String room, String type, Object data, Connection except) {
        String text = Connection.envelope(type, data);
        local.getOrDefault(room, Map.of()).values().forEach(connections -> {
            for (Connection connection : connections) {
                if (connection != except) {
                    connection.queueText(text);
                }
            }
        });
    }

    private static Map<String, Object> shown(Sockets.Member member) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("subject", member.subject());
        data.put("status", member.status());
        data.put("since", member.since().toString());
        return data;
    }

    private static Map<String, Object> shown(Sockets.Member member, String room) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("room", room);
        data.putAll(shown(member));
        return data;
    }
}
