package dev.blackmarlin.devices;

import dev.blackmarlin.accounts.Account;
import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.mail.Email;
import dev.blackmarlin.mail.Mailer;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Optional;

/** The new-device email, through marlin-mail: queued when the mailer has a queue, otherwise sent at once. Loaded only with marlin-mail. */
final class MailNotice implements NewDeviceNotice {

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d MMMM yyyy, HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private final Mailer mailer;
    private final String app;

    private MailNotice(Mailer mailer, String app) {
        this.mailer = mailer;
        this.app = app;
    }

    static Optional<NewDeviceNotice> from(MarlinApp app) {
        return DevicesFeature.provided(app, Mailer.class).stream().findFirst()
            .map(m -> new MailNotice(m, app.config().getString("app.name", "your account")));
    }

    @Override
    public void newDevice(Account account, AccountDevice device, String ip) {
        Instant at = device.firstSeen() == null ? Instant.now() : device.lastSeen();
        Email email = Email.to(account.email()).subject("New sign-in to " + app)
            .text("Your " + app + " account was just signed in to on a new device:\n\n"
                + "  " + device.name() + "\n"
                + "  " + WHEN.format(at) + "\n"
                + (ip == null || ip.isEmpty() ? "" : "  from " + ip + "\n")
                + "\nIf this was you, there's nothing to do.\n\n"
                + "If it wasn't, change your password now, and sign that device out from your account's list of devices.\n");
        if (mailer.queueName().isPresent()) {
            mailer.queue(email);
        } else {
            mailer.send(email);
        }
    }
}
