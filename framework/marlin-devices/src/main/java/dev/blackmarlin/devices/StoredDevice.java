package dev.blackmarlin.devices;

import java.time.Instant;

/**
 * A row of {@code marlin_devices}: one device of one account.
 *
 * @param id           the device's id, which apps and the client see
 * @param accountId    the account
 * @param keyHash      the SHA-256 hash of the key the client holds, never the key
 * @param name         such as {@code Chrome on macOS}
 * @param details      what the client declared
 * @param firstSeen    its first sign-in
 * @param lastSeen     its latest request, to within {@code marlin.devices.touch-every}
 * @param trustedUntil when "remember this device" runs out, or null
 * @param signedOutAt  when it was signed out from another device, or null
 */
public record StoredDevice(String id, String accountId, String keyHash, String name, DeviceDetails details, Instant firstSeen,
                           Instant lastSeen, Instant trustedUntil, Instant signedOutAt) {

    public StoredDevice {
        details = details == null ? DeviceDetails.NONE : details;
    }

    StoredDevice seen(Instant at) {
        return new StoredDevice(id, accountId, keyHash, name, details, firstSeen, at, trustedUntil, signedOutAt);
    }

    StoredDevice withDetails(DeviceDetails declared) {
        return new StoredDevice(id, accountId, keyHash, name, declared, firstSeen, lastSeen, trustedUntil, signedOutAt);
    }

    StoredDevice named(String newName) {
        return new StoredDevice(id, accountId, keyHash, newName, details, firstSeen, lastSeen, trustedUntil, signedOutAt);
    }

    StoredDevice trusted(Instant until) {
        return new StoredDevice(id, accountId, keyHash, name, details, firstSeen, lastSeen, until, signedOutAt);
    }

    StoredDevice signedOut(Instant at) {
        return new StoredDevice(id, accountId, keyHash, name, details, firstSeen, lastSeen, at == null ? trustedUntil : null, at);
    }

    boolean isTrusted(Instant now) {
        return signedOutAt == null && trustedUntil != null && now.isBefore(trustedUntil);
    }
}
