package dev.blackmarlin.core.client;

import java.time.Instant;

/**
 * What the app knows about the caller's device (ADR 0059), from marlin-devices. Text is null when
 * unknown; {@link #NONE} when nothing is known, such as outside a request or without marlin-devices.
 *
 * @param id           the device's id in the app (not the key the client holds), or null
 * @param name         such as {@code "Chrome on macOS"}, which the user can change
 * @param platform     {@code web}, {@code ios}, {@code android}, or what the client declared
 * @param osVersion    declared
 * @param appVersion   declared
 * @param model        declared, by native apps
 * @param manufacturer declared, by native apps
 * @param timezone     declared, such as {@code Africa/Lagos}
 * @param language     declared, such as {@code en-NG}
 * @param isNew        the account first signed in on it within marlin.devices.new-for, its first device included
 * @param trusted      after a second factor and "remember this device", until it expires
 * @param revoked      signed out from another device; its sign-ins no longer work
 * @param emulator     whether it's an emulator: declared, or attested in a later phase
 * @param rooted       whether it's rooted or jailbroken: declared, or attested in a later phase
 * @param firstSeen    the account's first sign-in from it
 * @param lastSeen     its latest request, to within a few minutes
 */
public record Device(String id, String name, String platform, String osVersion, String appVersion, String model,
                     String manufacturer, String timezone, String language, boolean isNew, boolean trusted, boolean revoked,
                     Flag emulator, Flag rooted, Instant firstSeen, Instant lastSeen) {

    /** Nothing known. */
    public static final Device NONE = new Device(null, null, null, null, null, null, null, null, null, false, false, false,
        Flag.UNKNOWN, Flag.UNKNOWN, null, null);

    public Device {
        emulator = emulator == null ? Flag.UNKNOWN : emulator;
        rooted = rooted == null ? Flag.UNKNOWN : rooted;
    }

    /** Whether the device is known to the app. */
    public boolean known() {
        return id != null;
    }
}
