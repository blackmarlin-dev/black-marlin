package dev.blackmarlin.devices;

import dev.blackmarlin.accounts.Account;

/**
 * Tells an account's owner it was signed in to on a new device, with {@code marlin.devices.new-device: notify}.
 * With marlin-mail it's an email; provide one of these to send something else, such as a push
 * notification.
 */
@FunctionalInterface
public interface NewDeviceNotice {

    /**
     * @param account the account signed in to
     * @param device  the new device
     * @param ip      the address it signed in from
     */
    void newDevice(Account account, AccountDevice device, String ip);
}
