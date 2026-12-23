package dev.blackmarlin.devices;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Devices in memory, for tests and single-instance apps without a database. */
public final class InMemoryDeviceStore implements DeviceStore {

    private final Map<String, StoredDevice> devices = new ConcurrentHashMap<>();
    private final Map<String, List<SignIn>> signIns = new ConcurrentHashMap<>();

    @Override
    public Optional<StoredDevice> find(String accountId, String keyHash) {
        return devices.values().stream().filter(d -> d.accountId().equals(accountId) && d.keyHash().equals(keyHash)).findFirst();
    }

    @Override
    public Optional<StoredDevice> findById(String id) {
        return Optional.ofNullable(devices.get(id));
    }

    @Override
    public List<StoredDevice> forAccount(String accountId) {
        return devices.values().stream().filter(d -> d.accountId().equals(accountId))
            .sorted(Comparator.comparing(StoredDevice::lastSeen).reversed()).toList();
    }

    @Override
    public List<StoredDevice> recent(int limit) {
        return devices.values().stream().sorted(Comparator.comparing(StoredDevice::lastSeen).reversed()).limit(limit).toList();
    }

    @Override
    public int count(String accountId) {
        return (int) devices.values().stream().filter(d -> d.accountId().equals(accountId)).count();
    }

    @Override
    public void insert(StoredDevice device) {
        if (devices.putIfAbsent(device.id(), device) != null) {
            throw new IllegalStateException("Device " + device.id() + " exists");
        }
    }

    @Override
    public void update(StoredDevice device) {
        devices.replace(device.id(), device);
    }

    @Override
    public synchronized void link(String deviceId, SignIn signIn, Instant at) {
        signIns.computeIfAbsent(deviceId, k -> new ArrayList<>()).add(signIn);
    }

    @Override
    public synchronized List<SignIn> signIns(String deviceId) {
        return List.copyOf(signIns.getOrDefault(deviceId, List.of()));
    }

    @Override
    public synchronized void unlinkAll(String deviceId) {
        signIns.remove(deviceId);
    }

    @Override
    public synchronized int deleteNotSeenSince(Instant cutoff) {
        List<String> old = devices.values().stream().filter(d -> d.lastSeen().isBefore(cutoff)).map(StoredDevice::id).toList();
        old.forEach(id -> {
            devices.remove(id);
            signIns.remove(id);
        });
        return old.size();
    }
}
