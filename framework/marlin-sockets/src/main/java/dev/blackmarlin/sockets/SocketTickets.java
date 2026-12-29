package dev.blackmarlin.sockets;

import dev.blackmarlin.core.access.Principal;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Single-use tickets for browsers, which can't set an {@code Authorization} header on a
 * WebSocket: a signed-in page asks {@code POST /_marlin/socket-ticket} for one and connects with
 * {@code ?ticket=}. Each is good once, for a short time, so a ticket in a log is useless. Kept by
 * the instance that issued it.
 */
final class SocketTickets {

    private record Ticket(Principal caller, long expiresAt) {
    }

    private final SecureRandom random = new SecureRandom();
    private final Map<String, Ticket> tickets = new ConcurrentHashMap<>();
    private final Duration lifetime;

    SocketTickets(Duration lifetime) {
        this.lifetime = lifetime;
    }

    Duration lifetime() {
        return lifetime;
    }

    String issue(Principal caller) {
        long now = System.nanoTime();
        if (tickets.size() > 1_000) {
            tickets.values().removeIf(t -> t.expiresAt() - now < 0);
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        tickets.put(ticket, new Ticket(caller, now + lifetime.toNanos()));
        return ticket;
    }

    /** The ticket's caller, once; empty when it's unknown, used or expired. */
    Optional<Principal> take(String ticket) {
        Ticket found = tickets.remove(ticket);
        if (found == null || found.expiresAt() - System.nanoTime() < 0) {
            return Optional.empty();
        }
        return Optional.of(found.caller());
    }
}
