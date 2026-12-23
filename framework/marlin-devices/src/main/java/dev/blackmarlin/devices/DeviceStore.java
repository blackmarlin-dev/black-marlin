package dev.blackmarlin.devices;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Where devices and the sign-ins they started are kept: {@link DatabaseDeviceStore}, or {@link InMemoryDeviceStore} in tests. */
public interface DeviceStore {

    /** A sign-in a device started: a refresh-token family, or a session's id hash. */
    record SignIn(String family, String sessionHash) {
    }

    Optional<StoredDevice> find(String accountId, String keyHash);

    Optional<StoredDevice> findById(String id);

    /** The account's devices, most recently seen first. */
    List<StoredDevice> forAccount(String accountId);

    /** The most recently seen devices of every account, for the Dev UI. */
    List<StoredDevice> recent(int limit);

    /** How many devices the account has, signed out or not. */
    int count(String accountId);

    void insert(StoredDevice device);

    void update(StoredDevice device);

    void link(String deviceId, SignIn signIn, Instant at);

    List<SignIn> signIns(String deviceId);

    void unlinkAll(String deviceId);

    /** Deletes devices not seen since {@code cutoff}, with their sign-ins; returns how many. */
    int deleteNotSeenSince(Instant cutoff);
}
