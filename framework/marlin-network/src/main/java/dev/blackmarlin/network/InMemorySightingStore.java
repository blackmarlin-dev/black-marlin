package dev.blackmarlin.network;

import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Sightings in memory, for tests and single-instance apps without a database. */
public final class InMemorySightingStore implements SightingStore {

    private final Map<String, Sighting> rows = new LinkedHashMap<>();

    private static String key(String accountId, String deviceId, String ip) {
        return accountId + "\n" + deviceId + "\n" + ip;
    }

    @Override
    public synchronized void seen(Sighting s) {
        rows.merge(key(s.accountId(), s.deviceId(), s.ip()), s, (old, now) -> new Sighting(old.id(), old.accountId(), old.deviceId(),
            old.ip(), old.version(), now.details(), now.tor(), now.vpn(), now.proxy(), now.hosting(), old.firstSeen(), now.lastSeen(),
            old.count() + 1));
    }

    @Override
    public synchronized Optional<Instant> firstSeen(String accountId, String ip) {
        return rows.values().stream().filter(s -> s.accountId().equals(accountId) && s.ip().equals(ip)).map(Sighting::firstSeen)
            .min(Comparator.naturalOrder());
    }

    @Override
    public synchronized boolean any(String accountId) {
        return rows.values().stream().anyMatch(s -> s.accountId().equals(accountId));
    }

    @Override
    public synchronized List<Sighting> forAccount(String accountId) {
        return rows.values().stream().filter(s -> s.accountId().equals(accountId))
            .sorted(Comparator.comparing(Sighting::lastSeen).reversed()).toList();
    }

    @Override
    public synchronized List<Sighting> recent(int limit) {
        return rows.values().stream().sorted(Comparator.comparing(Sighting::lastSeen).reversed()).limit(limit).toList();
    }

    @Override
    public synchronized int forget(String accountId) {
        int before = rows.size();
        rows.values().removeIf(s -> s.accountId().equals(accountId));
        return before - rows.size();
    }

    @Override
    public synchronized int deleteNotSeenSince(Instant cutoff) {
        int before = rows.size();
        rows.values().removeIf(s -> s.lastSeen().isBefore(cutoff));
        return before - rows.size();
    }
}
