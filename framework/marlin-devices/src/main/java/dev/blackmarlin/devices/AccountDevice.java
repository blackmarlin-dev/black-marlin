package dev.blackmarlin.devices;

import java.time.Instant;

/**
 * A device as its account's owner sees it, for a "Your devices" screen.
 *
 * @param id           pass it back to rename or sign out the device
 * @param name         such as {@code Chrome on macOS}
 * @param platform     declared, such as {@code web} or {@code ios}
 * @param browser      declared
 * @param os           declared, with {@code osVersion}
 * @param osVersion    declared
 * @param appVersion   declared
 * @param model        declared, by native apps
 * @param current      the device this request comes from
 * @param trusted      skips the second factor at sign-in until {@code trustedUntil}
 * @param trustedUntil when trust runs out, or null
 * @param signedOut    signed out from another device; signing in again brings it back
 * @param firstSeen    its first sign-in
 * @param lastSeen     its latest request, to within a few minutes
 */
public record AccountDevice(String id, String name, String platform, String browser, String os, String osVersion,
                            String appVersion, String model, boolean current, boolean trusted, Instant trustedUntil,
                            boolean signedOut, Instant firstSeen, Instant lastSeen) {

    static AccountDevice of(StoredDevice d, boolean current, Instant now) {
        DeviceDetails x = d.details();
        return new AccountDevice(d.id(), d.name(), x.platform(), x.browser(), x.os(), x.osVersion(), x.appVersion(), x.model(),
            current, d.isTrusted(now), d.isTrusted(now) ? d.trustedUntil() : null, d.signedOutAt() != null, d.firstSeen(),
            d.lastSeen());
    }
}
