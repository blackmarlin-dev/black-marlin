package dev.blackmarlin.devices.app;

import dev.blackmarlin.accounts.Account;
import dev.blackmarlin.devices.AccountDevice;
import dev.blackmarlin.devices.NewDeviceNotice;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Keeps new-device notices, instead of emailing them. */
public final class Notices implements NewDeviceNotice {

    public final List<String> sent = new CopyOnWriteArrayList<>();

    @Override
    public void newDevice(Account account, AccountDevice device, String ip) {
        sent.add(account.email() + " " + device.name());
    }
}
