package dev.blackmarlin.devices;

import java.util.Locale;

/** What happens when an account signs in on a device it hasn't used: {@code marlin.devices.new-device}. */
public enum NewDevicePolicy {
    /** Sign in as usual. */
    ALLOW,
    /** Sign in, and tell the account's owner: an email with marlin-mail, otherwise a {@code device.new} audit event. */
    NOTIFY,
    /** Ask for a second factor: the account's own, or a code by email when it has none. */
    STEP_UP,
    /** Refuse the sign-in. */
    BLOCK;

    static NewDevicePolicy parse(String value) {
        try {
            return valueOf(value.strip().toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("marlin.devices.new-device is " + value + ", but it must be allow, notify, step-up"
                + " or block.");
        }
    }
}
